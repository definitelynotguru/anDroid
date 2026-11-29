package dev.parthd.android.settings

import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.describe
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethod
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.ListModelsParams
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NoParams
import dev.parthd.protocol.UpdateSessionDefaultsParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

enum class DefaultField { Model, Reasoning, Autonomy }

/** [keepLegacy] also acknowledges the legacy model [value], as desktop's Keep using legacy does. */
data class DefaultsWrite(val field: DefaultField, val value: String, val keepLegacy: Boolean = false)

/** Why the last pick was not saved, shown until the next pick. */
sealed interface Refusal {
    val field: DefaultField

    data class Refused(override val field: DefaultField, val message: String) : Refusal

    /** The connection the pick was made on went before the pick could be sent. */
    data class Disconnected(override val field: DefaultField) : Refusal
}

/**
 * One account's one connection to a computer, for one stretch of that connection being ready. Only the source that read the values
 * on screen may change them, and only while its account is still signed in and its connection is still the computer's and has not
 * dropped since. [id] is new for every source, so a picker restored from saved state never opens over values another source read.
 */
class Source internal constructor(internal val machineId: String, internal val account: Long, internal val connection: DaemonConnection) {
    val id: String = UUID.randomUUID().toString()
    internal val stretch: Int = connection.readyStretch.value
}

sealed interface MachineDefaults {
    data object Loading : MachineDefaults

    data class Failed(val message: String, internal val source: Source? = null) : MachineDefaults

    /**
     * [live] while [source] still holds, the only time a pick can be sent. [saving] is a pick the daemon has not answered yet.
     * [refused] is the last pick that was not saved, until the next one. [refreshFailed] is why the last read could not replace
     * these values.
     */
    data class Loaded(
        val settings: DefaultSettings,
        val models: List<ModelInfo>,
        val source: Source,
        val live: Boolean,
        val saving: DefaultsWrite? = null,
        val refused: Refusal? = null,
        val refreshFailed: String? = null,
    ) : MachineDefaults {
        fun value(field: DefaultField): String? = saving?.takeIf { it.field == field }?.value ?: when (field) {
            DefaultField.Model -> settings.modelId
            DefaultField.Reasoning -> settings.reasoningEffort
            DefaultField.Autonomy -> settings.autonomyLevel
        }

        fun managed(field: DefaultField): Boolean = when (field) {
            DefaultField.Model -> settings.management?.modelId
            DefaultField.Reasoning -> settings.management?.reasoningEffort
            DefaultField.Autonomy -> settings.management?.autonomyLevel
        }?.disabled == true
    }
}

/**
 * Reads and writes each computer's session defaults. A write shows only as [MachineDefaults.Loaded.saving] until the daemon
 * answers, so a refused one leaves the daemon's value on screen. What was read is kept by machine until the account changes, so an
 * offline computer still shows its last defaults. Each call goes out through the [Source] it was made for, and neither a call nor
 * an answer gets past a source that no longer holds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionDefaultsEditor(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, DaemonConnection>>,
    credentials: CredentialSource,
    private val debug: DebugLog = DebugLog.None,
) {
    private val _state = MutableStateFlow<Map<String, MachineDefaults>>(emptyMap())
    val state: StateFlow<Map<String, MachineDefaults>> = _state.asStateFlow()

    /** Held until the answer is on screen, so a read sent before a write cannot show its old values after the write's. */
    private val calls = Mutex()

    /** Guards [account], [signedIn], [reading], and every change to [_state], so an account change cannot land between a check and what it allows. */
    private val lock = Any()

    /** Moves on at every sign-in and sign-out. */
    private var account = 0L

    /** True from the start, since a credential source that never changes never calls back. While false, nothing is read. */
    private var signedIn = true

    /** The source each computer's queued read goes through, so asking again on the same stretch sends nothing more. */
    private val reading = mutableMapOf<String, Source>()

    init {
        credentials.onAccountChanged { signedIn ->
            synchronized(lock) {
                account++
                this.signedIn = signedIn
                reading.clear()
                _state.value = emptyMap()
            }
        }
        scope.launch {
            connections.flatMapLatest { ready ->
                if (ready.isEmpty()) flowOf(Unit) else combine(ready.values.map { it.readyStretch }) {}
            }.collect { reconnected() }
        }
    }

    fun load(machineId: String) {
        val source = synchronized(lock) {
            // The old account's connections stay up until the machines list tears them down, so being connected is not enough.
            if (!signedIn) return
            val connection = connections.value[machineId] ?: return
            val shown = _state.value[machineId]
            // A write that is out answers with the defaults itself.
            if (shown is MachineDefaults.Loaded && shown.saving != null) return
            if (reading[machineId]?.let(::holds) == true) return
            val next = (shown as? MachineDefaults.Loaded)?.source?.takeIf(::holds) ?: Source(machineId, account, connection)
            reading[machineId] = next
            if (shown !is MachineDefaults.Loaded) _state.value += machineId to MachineDefaults.Loading
            next
        }
        scope.launch {
            calls.withLock {
                val read = try {
                    val settings = source.call(DaemonMethods.GetDefaultSettings, NoParams)
                    val models = source.call(DaemonMethods.ListModels, ListModelsParams()).models.filterNot { it.disabled }
                    MachineDefaults.Loaded(settings, models, source, live = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Gone) {
                    null
                } catch (e: Exception) {
                    MachineDefaults.Failed(failure("get_default_settings", e), source)
                }
                finish(source, completed = read != null, finishedRead = true) { shown ->
                    when {
                        read is MachineDefaults.Loaded && shown is MachineDefaults.Loaded -> read.copy(saving = shown.saving, refused = shown.refused)
                        read is MachineDefaults.Failed && shown is MachineDefaults.Loaded -> shown.copy(refreshFailed = read.message)
                        else -> read ?: shown
                    }
                }
            }
        }
    }

    /** [source] is the one that read the values the pick was made on. */
    fun write(source: Source, change: DefaultsWrite) {
        val machineId = source.machineId
        synchronized(lock) {
            val shown = _state.value[machineId] as? MachineDefaults.Loaded ?: return
            if (shown.saving != null || shown.managed(change.field)) return
            if (shown.source !== source || !holds(source)) {
                _state.value += machineId to shown.copy(refused = Refusal.Disconnected(change.field))
                return
            }
            _state.value += machineId to shown.copy(saving = change, refused = null)
        }
        scope.launch {
            calls.withLock {
                var sent = false
                var defaults: DefaultSettings? = null
                var refusal: Refusal? = null
                try {
                    if (change.keepLegacy) acknowledgeLegacy(source, change.value)
                    val params = when (change.field) {
                        DefaultField.Model -> UpdateSessionDefaultsParams(modelId = change.value)
                        DefaultField.Reasoning -> UpdateSessionDefaultsParams(reasoningEffort = change.value)
                        DefaultField.Autonomy -> UpdateSessionDefaultsParams(autonomyLevel = change.value)
                    }
                    val answer = source.call(DaemonMethods.UpdateSessionDefaults, params)
                    sent = true
                    defaults = answer.defaults ?: source.call(DaemonMethods.GetDefaultSettings, NoParams)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Gone) {
                    if (!sent) refusal = Refusal.Disconnected(change.field)
                } catch (e: Exception) {
                    refusal = Refusal.Refused(change.field, failure("update_session_defaults", e))
                }
                val saved = defaults
                val why = refusal
                // Stale values from a replaced stretch are dropped for the reload, while a failed write's refusal stays on this source.
                finish(
                    source,
                    gone = { shown ->
                        (shown as? MachineDefaults.Loaded)?.takeIf { it.source === source }
                            ?.copy(live = false, saving = null, refused = why)
                            ?: shown
                    },
                ) { shown ->
                    val loaded = shown as? MachineDefaults.Loaded ?: return@finish shown
                    if (saved != null) loaded.copy(settings = saved, saving = null) else loaded.copy(saving = null, refused = why)
                }
            }
        }
    }

    /**
     * The app's legacy list can disagree with the daemon's, which refuses a model it does not count as legacy, so a refusal here
     * still lets the model be saved, as the composer's keep does.
     */
    private suspend fun acknowledgeLegacy(source: Source, modelId: String) {
        try {
            source.call(DaemonMethods.UpdateSessionDefaults, UpdateSessionDefaultsParams(acknowledgeLegacyModelId = modelId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Gone) {
            throw e
        } catch (e: Exception) {
            failure("acknowledge legacy model", e)
        }
    }

    /**
     * Shows what [source]'s call came to, through [held] while the source still holds and [gone] once it does not, then reads
     * through the connection that replaced it, if one did. A changed account already cleared everything this could show.
     */
    private fun finish(
        source: Source,
        completed: Boolean = true,
        finishedRead: Boolean = false,
        gone: (MachineDefaults) -> MachineDefaults = { it },
        held: (MachineDefaults) -> MachineDefaults,
    ) {
        val replaced = synchronized(lock) {
            if (finishedRead && reading[source.machineId] === source) reading.remove(source.machineId)
            if (source.account != account) return
            val shown = _state.value[source.machineId] ?: return
            val holds = completed && holds(source)
            _state.value += source.machineId to if (holds) held(shown) else gone(shown)
            !holds && source.machineId in connections.value
        }
        if (replaced) load(source.machineId)
    }

    /** Marks each computer's values live or not, and reads again through a connection that replaced the one that read them. */
    private fun reconnected() {
        val replaced = synchronized(lock) {
            val all = _state.value
            _state.value = all.mapValues { (_, shown) -> if (shown is MachineDefaults.Loaded) shown.copy(live = holds(shown.source)) else shown }
            all.filter { (machineId, shown) ->
                machineId in connections.value && when (shown) {
                    MachineDefaults.Loading -> reading[machineId]?.let(::holds) != true
                    is MachineDefaults.Failed -> shown.source?.let(::holds) != true
                    is MachineDefaults.Loaded -> !holds(shown.source)
                }
            }.keys
        }
        replaced.forEach(::load)
    }

    /** Called under [lock]. */
    private fun holds(source: Source): Boolean =
        source.account == account && connections.value[source.machineId] === source.connection && source.connection.readyStretch.value == source.stretch

    /** Goes out only while this source holds, so nothing reaches a daemon for an account that has gone or over a replaced connection. */
    private suspend fun <P, R> Source.call(method: DaemonMethod<P, R>, params: P): R {
        if (!synchronized(lock) { holds(this) }) throw Gone()
        return connection.call(method, params)
    }

    /** The source a call was made for no longer holds, so the call did not go out. */
    private class Gone : Exception()

    private fun failure(what: String, e: Exception): String = describe(e).also { message ->
        debug.record(Category.Sessions, "$what failed", data = buildJsonObject { put("message", message) }, error = e)
    }
}
