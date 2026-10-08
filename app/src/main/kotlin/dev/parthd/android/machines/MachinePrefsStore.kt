package dev.parthd.android.machines

import android.content.Context
import androidx.core.content.edit

interface MachinePrefsStorage {
    fun load(): Map<String, MachinePrefs>

    fun save(machineId: String, prefs: MachinePrefs)
}

/** Plain preferences: a mode and an address are not secret. */
class MachinePrefsStore(context: Context) : MachinePrefsStorage {
    private val prefs = context.getSharedPreferences("machines", Context.MODE_PRIVATE)

    override fun load(): Map<String, MachinePrefs> = prefs.all.keys
        .filter { it.endsWith(MODE) }
        .associate { key ->
            val id = key.removeSuffix(MODE)
            val mode = ConnectionMode.entries.firstOrNull { it.name == prefs.getString(key, null) } ?: ConnectionMode.RELAY
            id to MachinePrefs(mode, prefs.getString(id + DIRECT, null))
        }

    override fun save(machineId: String, prefs: MachinePrefs) {
        this.prefs.edit(commit = true) {
            putString(machineId + MODE, prefs.mode.name)
            putString(machineId + DIRECT, prefs.directUrl)
        }
    }

    private companion object {
        const val MODE = ".mode"
        const val DIRECT = ".direct"
    }
}
