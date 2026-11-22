package dev.parthd.android.settings

import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.ModelInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class DefaultField { Model, Reasoning, Autonomy }

data class DefaultsWrite(val field: DefaultField, val value: String)

data class Refusal(val field: DefaultField, val message: String)

sealed interface MachineDefaults {
    data object Loading : MachineDefaults

    data class Failed(val message: String) : MachineDefaults

    data class Loaded(
        val settings: DefaultSettings,
        val models: List<ModelInfo>,
        val saving: DefaultsWrite? = null,
        val refused: Refusal? = null,
    ) : MachineDefaults
}

@Suppress("UnusedPrivateProperty")
class SessionDefaultsEditor(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, DaemonConnection>>,
    private val debug: DebugLog = DebugLog.None,
) {
    private val _state = MutableStateFlow<Map<String, MachineDefaults>>(emptyMap())
    val state: StateFlow<Map<String, MachineDefaults>> = _state.asStateFlow()

    fun load(machineId: String) {}

    fun write(machineId: String, change: DefaultsWrite) {}

    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {}
}
