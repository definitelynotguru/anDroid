package dev.parthd.android.model

import dev.parthd.protocol.Machine

data class MachineUi(val machine: Machine)
data class SessionKey(val machineId: String, val sessionId: String)
data class MissionRow(val machineId: String, val sessionId: String)
class ChatController(val machineId: String, val sessionId: String)
sealed interface CloudState<out T> {
    data class Loaded<T>(val value: T) : CloudState<T>
}
enum class DefaultField { Model, Reasoning, Autonomy }
class FocusRequester {
    fun requestFocus() {}
}
