package dev.parthd.android.machines

import android.content.Context
import androidx.core.content.edit
import dev.parthd.android.MachineId

interface MachinePrefsStorage {
    fun load(): Map<MachineId, MachinePrefs>

    fun save(machineId: MachineId, prefs: MachinePrefs)
}

/** Plain preferences: a mode and an address are not secret. */
class MachinePrefsStore(context: Context) : MachinePrefsStorage {
    private val prefs = context.getSharedPreferences("machines", Context.MODE_PRIVATE)

    override fun load(): Map<MachineId, MachinePrefs> = prefs.all.keys
        .filter { it.endsWith(MODE) }
        .mapNotNull { key ->
            val id = key.removeSuffix(MODE).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val mode = ConnectionMode.entries.firstOrNull { it.name == prefs.getString(key, null) } ?: ConnectionMode.RELAY
            MachineId(id) to MachinePrefs(mode, prefs.getString(id + DIRECT, null))
        }
        .toMap()

    override fun save(machineId: MachineId, prefs: MachinePrefs) {
        this.prefs.edit(commit = true) {
            putString(machineId.value + MODE, prefs.mode.name)
            putString(machineId.value + DIRECT, prefs.directUrl)
        }
    }

    private companion object {
        const val MODE = ".mode"
        const val DIRECT = ".direct"
    }
}
