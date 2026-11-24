package dev.parthd.android.settings

import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.describe
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.ListModelsParams
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NoParams
import dev.parthd.protocol.UpdateSessionDefaultsParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class DefaultField { Model, Reasoning, Autonomy }

/** [keepLegacy] also acknowledges the legacy model [value], as desktop's Keep using legacy does. */
data class DefaultsWrite(val field: DefaultField, val value: String, val keepLegacy: Boolean = false)

data class Refusal(val field: DefaultField, val message: String)

sealed interface MachineDefaults {
    data object Loading : MachineDefaults

    data class Failed(val message: String) : MachineDefaults

    /** [saving] is a pick the daemon has not answered yet. [refused] is the last pick it refused, until the next one. */
    data class Loaded(
        val settings: DefaultSettings,
        val models: List<ModelInfo>,
        val saving: DefaultsWrite? = null,
        val refused: Refusal? = null,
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
 * answers, so a refused one leaves the daemon's value on screen. What was read is kept by machine until sign-out, so an offline
 * computer still shows its last defaults.
 */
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

    fun load(machineId: String) {
        val connection = connections.value[machineId] ?: return
        val current = _state.value[machineId]
        // A write that is out answers with the defaults itself.
        if (current is MachineDefaults.Loaded && current.saving != null) return
        if (current !is MachineDefaults.Loaded) _state.update { it + (machineId to MachineDefaults.Loading) }
        scope.launch {
            calls.withLock {
                val read = try {
                    val settings = connection.call(DaemonMethods.GetDefaultSettings, NoParams)
                    val models = connection.call(DaemonMethods.ListModels, ListModelsParams()).models.filterNot { it.disabled }
                    MachineDefaults.Loaded(settings, models)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MachineDefaults.Failed(failure("get_default_settings", e))
                }
                _state.update { all ->
                    val kept = all[machineId] ?: return@update all
                    all + (machineId to if (read is MachineDefaults.Loaded && kept is MachineDefaults.Loaded) read.copy(saving = kept.saving, refused = kept.refused) else read)
                }
            }
        }
    }

    fun write(machineId: String, change: DefaultsWrite) {
        val connection = connections.value[machineId] ?: return
        var start: MachineDefaults.Loaded? = null
        _state.update { all ->
            val loaded = all[machineId] as? MachineDefaults.Loaded
            if (loaded == null || loaded.saving != null || loaded.managed(change.field)) return@update all
            start = loaded
            all + (machineId to loaded.copy(saving = change, refused = null))
        }
        val before = start ?: return
        scope.launch {
            calls.withLock {
                var refusal: Refusal? = null
                val defaults = try {
                    if (change.keepLegacy) acknowledgeLegacy(connection, change.value)
                    val params = when (change.field) {
                        DefaultField.Model -> UpdateSessionDefaultsParams(modelId = change.value)
                        DefaultField.Reasoning -> UpdateSessionDefaultsParams(reasoningEffort = change.value)
                        DefaultField.Autonomy -> UpdateSessionDefaultsParams(autonomyLevel = change.value)
                    }
                    connection.call(DaemonMethods.UpdateSessionDefaults, params).defaults ?: connection.call(DaemonMethods.GetDefaultSettings, NoParams)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    refusal = Refusal(change.field, failure("update_session_defaults", e))
                    null
                }
                _state.update { all ->
                    // Gone after a sign-out, which this answer must not bring back.
                    if (machineId !in all) return@update all
                    val base = all[machineId] as? MachineDefaults.Loaded ?: before
                    all + (machineId to if (defaults != null) base.copy(settings = defaults, saving = null) else base.copy(saving = null, refused = refusal))
                }
            }
        }
    }

    /**
     * The app's legacy list can disagree with the daemon's, which refuses a model it does not count as legacy, so a refusal here
     * still lets the model be saved, as the composer's keep does.
     */
    private suspend fun acknowledgeLegacy(connection: DaemonConnection, modelId: String) {
        try {
            connection.call(DaemonMethods.UpdateSessionDefaults, UpdateSessionDefaultsParams(acknowledgeLegacyModelId = modelId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure("acknowledge legacy model", e)
        }
    }

    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {
        signedIn.collect { if (!it) _state.value = emptyMap() }
    }

    private fun failure(what: String, e: Exception): String = describe(e).also { message ->
        debug.record(Category.Sessions, "$what failed", data = buildJsonObject { put("message", message) }, error = e)
    }
}
