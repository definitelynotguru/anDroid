package dev.parthd.android

import androidx.compose.runtime.saveable.Saver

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

val MachineIdSaver: Saver<MachineId?, String> = Saver(
    save = { it?.value.orEmpty() },
    restore = { it.takeIf(String::isNotEmpty)?.let(::MachineId) },
)

val MachineIdSetSaver: Saver<Set<MachineId>, ArrayList<String>> = Saver(
    save = { ArrayList(it.map(MachineId::value)) },
    restore = { list -> list.filter(String::isNotEmpty).mapTo(linkedSetOf(), ::MachineId) },
)

val MachineStringMapSaver: Saver<Map<MachineId, String>, ArrayList<String>> = Saver(
    save = { map ->
        ArrayList<String>(map.size * 2).apply {
            map.forEach { (id, value) ->
                add(id.value)
                add(value)
            }
        }
    },
    restore = { list ->
        buildMap {
            var i = 0
            while (i + 1 < list.size) {
                val id = list[i]
                if (id.isNotEmpty()) put(MachineId(id), list[i + 1])
                i += 2
            }
        }
    },
)

val RequestKeySaver: Saver<RequestKey?, ArrayList<String>> = Saver(
    save = { it?.let { key -> arrayListOf(key.machineId.value, key.requestId) } ?: arrayListOf() },
    restore = { list -> if (list.size == 2 && list[0].isNotEmpty()) RequestKey(MachineId(list[0]), list[1]) else null },
)

val FolderKeySaver: Saver<FolderKey?, ArrayList<String>> = Saver(
    save = { it?.let { key -> arrayListOf(key.machineId.value, key.path) } ?: arrayListOf() },
    restore = { list -> if (list.size == 2 && list[0].isNotEmpty()) FolderKey(MachineId(list[0]), list[1]) else null },
)
