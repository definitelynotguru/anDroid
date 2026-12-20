package dev.parthd.android

@JvmInline
value class MachineId(val value: String) : Comparable<MachineId> {
    init {
        require(value.isNotEmpty()) { "machineId must not be empty" }
    }

    override fun compareTo(other: MachineId): Int = value.compareTo(other.value)
}

data class SessionKey(val machineId: MachineId, val sessionId: String)

data class RequestKey(val machineId: MachineId, val requestId: String)

data class FolderKey(val machineId: MachineId, val path: String)
