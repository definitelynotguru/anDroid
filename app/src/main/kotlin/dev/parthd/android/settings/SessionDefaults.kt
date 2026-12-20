package dev.parthd.android.settings

import dev.parthd.android.Fenced
import dev.parthd.android.MachineId
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonMethod
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.ListModelsParams
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NoParams
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.UpdateSessionDefaultsParams
import dev.parthd.protocol.callOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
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
 * One connection to a computer, for one stretch of that connection being ready inside its account session. Only the source
 * that read the values on screen may change them, and only while the session is open and its connection is still the computer's
 * and has not dropped since. [id] is new for every source, so a picker restored from saved state never opens over values another source read.
 */
internal data class DefaultsCore(
    val entries: Map<MachineId, MachineDefaults> = emptyMap(),
    val reading: Map<MachineId, Source> = emptyMap(),
    val failedRefresh: Map<MachineId, ReadyStretch> = emptyMap(),
    val closed: Boolean = false,
)

class Source internal constructor(
    internal val machineId: MachineId,
    internal val stretch: ReadyStretch?,
    internal val ticket: Fenced.Ticket<DefaultsCore>? = null,
) {
    val id: String = UUID.randomUUID().toString()

    internal companion object {
        fun preview(machineId: MachineId) = Source(machineId, null, null)
    }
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
class SessionDefaultsEditor(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<MachineId, ReadyStretch>>,
    private val debug: DebugLog = DebugLog.None,
) {
    private val holder: Fenced<DefaultsCore> = Fenced(DefaultsCore())
    val state: StateFlow<Map<MachineId, MachineDefaults>> = holder.live { it.entries }

    /** Held until the answer is on screen, so a read sent before a write cannot show its old values after the write's. */
    private val calls = Mutex()

    init {
        scope.launch {
            connections.collect { reconnected() }
        }
    }

    fun close() {
        holder.invalidate { DefaultsCore(closed = true) }
    }

    fun load(machineId: MachineId) {
        startLoad(machineId, refreshLive = true)
    }

    private fun startLoad(machineId: MachineId, refreshLive: Boolean) {
        val current = holder.value
        if (current.closed) return
        val initialStretch = connections.value[machineId]?.takeIf(ReadyStretch::isActive)
        val shown = current.entries[machineId]
        // A write that is out answers with the defaults itself.
        if (shown is MachineDefaults.Loaded && shown.saving != null) return
        if (current.reading[machineId]?.let { holds(it, closed = false) } == true) return
        if (!refreshLive && (initialStretch == null || !needsAutoReload(current, machineId, initialStretch))) return
        val existing = if (refreshLive && initialStretch != null) (shown as? MachineDefaults.Loaded)?.source?.takeIf { holds(it, closed = false) } else null
        val source: Source = if (existing != null && existing.ticket != null) {
            var admitted = false
            existing.ticket.commit { core ->
                val curShown = core.entries[machineId]
                if (core.closed || !holds(existing, false) || (curShown is MachineDefaults.Loaded && curShown.saving != null) || core.reading[machineId]?.let { holds(it, false) } == true) {
                    core
                } else {
                    admitted = true
                    core.copy(reading = core.reading + (machineId to existing), failedRefresh = core.failedRefresh - machineId)
                }
            }
            if (!admitted) return
            existing
        } else {
            var created: Source? = null
            var chosen: ReadyStretch? = null
            holder.beginKeyIfWithTicket(
                key = machineId,
                predicate = { core ->
                    val active = connections.value[machineId]?.takeIf(ReadyStretch::isActive)
                    val curShown = core.entries[machineId]
                    val admit = !core.closed &&
                        (curShown !is MachineDefaults.Loaded || curShown.saving == null) &&
                        core.reading[machineId]?.let { holds(it, false) } != true &&
                        if (active != null) {
                            refreshLive || needsAutoReload(core, machineId, active)
                        } else {
                            refreshLive && curShown == null
                        }
                    if (admit) chosen = active
                    admit
                },
            ) { core, ticket ->
                val active = chosen
                val curShown = core.entries[machineId]
                val entries = if (curShown !is MachineDefaults.Loaded) core.entries + (machineId to MachineDefaults.Loading) else core.entries
                if (active == null) {
                    core.copy(entries = entries, failedRefresh = core.failedRefresh - machineId)
                } else {
                    val next = Source(machineId, active, ticket)
                    created = next
                    core.copy(
                        entries = entries,
                        reading = core.reading + (machineId to next),
                        failedRefresh = core.failedRefresh - machineId,
                    )
                }
            }
            created ?: return
        }
        scope.launch {
            calls.withLock {
                val read = when (val settingsOutcome = source.callOutcome(DaemonMethods.GetDefaultSettings, NoParams)) {
                    null -> null
                    is RpcOutcome.Ok -> when (val modelsOutcome = source.callOutcome(DaemonMethods.ListModels, ListModelsParams())) {
                        null -> null
                        is RpcOutcome.Ok -> MachineDefaults.Loaded(
                            settingsOutcome.value,
                            modelsOutcome.value.models.filterNot { it.disabled },
                            source,
                            live = true,
                        )
                        is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                            MachineDefaults.Failed(failure("get_default_settings", modelsOutcome), source)
                    }
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                        MachineDefaults.Failed(failure("get_default_settings", settingsOutcome), source)
                }
                finish(source, completed = read != null, finishedRead = true, recordFailedRefresh = read is MachineDefaults.Failed) { shown ->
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
        var accepted = false
        holder.updateIf({ !it.closed }) { core ->
            val shown = core.entries[machineId] as? MachineDefaults.Loaded ?: return@updateIf core
            if (shown.saving != null || shown.managed(change.field)) return@updateIf core
            val ticket = source.ticket
            if (shown.source !== source || ticket == null || !ticket.isCurrent || !holds(source, core.closed)) {
                core.copy(entries = core.entries + (machineId to shown.copy(refused = Refusal.Disconnected(change.field))))
            } else {
                accepted = true
                core.copy(entries = core.entries + (machineId to shown.copy(saving = change, refused = null)))
            }
        }
        if (!accepted) return
        scope.launch {
            calls.withLock {
                var defaults: DefaultSettings? = null
                var refusal: Refusal? = null
                val stillHeld = !change.keepLegacy || acknowledgeLegacy(source, change.value)
                if (!stillHeld) {
                    refusal = Refusal.Disconnected(change.field)
                } else {
                    val params = when (change.field) {
                        DefaultField.Model -> UpdateSessionDefaultsParams(modelId = change.value)
                        DefaultField.Reasoning -> UpdateSessionDefaultsParams(reasoningEffort = change.value)
                        DefaultField.Autonomy -> UpdateSessionDefaultsParams(autonomyLevel = change.value)
                    }
                    when (val answer = source.callOutcome(DaemonMethods.UpdateSessionDefaults, params)) {
                        null -> refusal = Refusal.Disconnected(change.field)
                        is RpcOutcome.Ok -> {
                            defaults = answer.value.defaults ?: when (val reread = source.callOutcome(DaemonMethods.GetDefaultSettings, NoParams)) {
                                null -> null
                                is RpcOutcome.Ok -> reread.value
                                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                                    refusal = Refusal.Refused(change.field, failure("update_session_defaults", reread))
                                    null
                                }
                            }
                        }
                        is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                            refusal = Refusal.Refused(change.field, failure("update_session_defaults", answer))
                    }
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
     * still lets the model be saved, as the composer's keep does. False when [source] went before the call could go out.
     */
    private suspend fun acknowledgeLegacy(source: Source, modelId: String): Boolean =
        when (val outcome = source.callOutcome(DaemonMethods.UpdateSessionDefaults, UpdateSessionDefaultsParams(acknowledgeLegacyModelId = modelId))) {
            null -> false
            is RpcOutcome.Ok -> true
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                failure("acknowledge legacy model", outcome)
                true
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
        recordFailedRefresh: Boolean = false,
        gone: (MachineDefaults) -> MachineDefaults = { it },
        held: (MachineDefaults) -> MachineDefaults,
    ) {
        val ticket = source.ticket ?: return
        var replaced = false
        ticket.commit { core ->
            val nextReading = if (finishedRead && core.reading[source.machineId] === source) core.reading - source.machineId else core.reading
            if (core.closed) return@commit core.copy(reading = nextReading)
            val shown = core.entries[source.machineId] ?: return@commit core.copy(reading = nextReading)
            val live = completed && holds(source, core.closed)
            replaced = !live && source.machineId in connections.value
            val nextFailedRefresh = when {
                live && recordFailedRefresh && shown is MachineDefaults.Loaded && source.stretch != null ->
                    core.failedRefresh + (source.machineId to source.stretch)
                live -> core.failedRefresh - source.machineId
                else -> core.failedRefresh
            }
            core.copy(
                entries = core.entries + (source.machineId to if (live) held(shown) else gone(shown)),
                reading = nextReading,
                failedRefresh = nextFailedRefresh,
            )
        }
        if (replaced) startLoad(source.machineId, refreshLive = false)
    }

    /** Marks each computer's values live or not, and reads again through a connection that replaced the one that read them. */
    private fun reconnected() {
        val replaced = mutableListOf<MachineId>()
        holder.updateIf({ !it.closed }) { core ->
            var entries = core.entries
            for ((machineId, shown) in core.entries) {
                if (shown is MachineDefaults.Loaded) {
                    val live = holds(shown.source, core.closed)
                    if (shown.live != live) {
                        entries = entries + (machineId to shown.copy(live = live))
                    }
                }
                val stretch = connections.value[machineId]?.takeIf(ReadyStretch::isActive)
                if (stretch != null && needsAutoReload(core, machineId, stretch)) {
                    replaced += machineId
                }
            }
            if (entries === core.entries) core else core.copy(entries = entries)
        }
        replaced.forEach { startLoad(it, refreshLive = false) }
    }

    private fun needsAutoReload(core: DefaultsCore, machineId: MachineId, stretch: ReadyStretch): Boolean {
        val shown = core.entries[machineId] ?: return false
        if (core.reading[machineId]?.let { holds(it, core.closed) } == true) return false
        return when (shown) {
            MachineDefaults.Loading -> true
            is MachineDefaults.Failed -> shown.source?.let { holds(it, core.closed) } != true
            is MachineDefaults.Loaded ->
                shown.saving == null &&
                    !holds(shown.source, core.closed) &&
                    core.failedRefresh[machineId] !== stretch
        }
    }

    private fun holds(source: Source, closed: Boolean): Boolean =
        !closed && source.stretch != null && connections.value[source.machineId] === source.stretch && source.stretch.isActive

    /** Goes out only while this source holds; null when the source has gone so nothing reaches a replaced stretch. */
    private suspend fun <P, R> Source.callOutcome(method: DaemonMethod<P, R>, params: P): RpcOutcome<R>? {
        val active = stretch ?: return null
        val t = ticket ?: return null
        if (!t.isCurrent || !holds(this, holder.value.closed)) return null
        return active.callOutcome(method, params)
    }

    private fun failure(what: String, outcome: RpcOutcome<Nothing>): String = outcome.describeFailure().also { message ->
        debug.record(
            Category.Sessions,
            "$what failed",
            data = buildJsonObject { put("message", message) },
            error = outcome.causeOrNull(),
        )
    }
}
