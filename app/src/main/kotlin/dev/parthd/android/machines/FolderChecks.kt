package dev.parthd.android.machines

import dev.parthd.android.FolderKey
import dev.parthd.android.MachineId
import dev.parthd.android.chat.describe
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.WorkingDirectoryParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Whether suggested folders exist on their machine, from `daemon.validate_working_directory`.
 * A path not checked yet, or whose check failed, is unknown and absent from [known].
 */
class FolderChecks(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<MachineId, ReadyStretch>>,
    private val debug: DebugLog = DebugLog.None,
) {
    private val _known = MutableStateFlow<Map<FolderKey, Boolean>>(emptyMap())

    /** True when the folder exists, false when the machine reports it missing. */
    val known: StateFlow<Map<FolderKey, Boolean>> = _known.asStateFlow()

    private val inFlight = mutableSetOf<FolderKey>()
    private var closed = false

    fun close() {
        synchronized(inFlight) {
            closed = true
            inFlight.clear()
            _known.value = emptyMap()
        }
    }

    /**
     * Asks about each of [paths] not in flight already. Every opening asks again, as folders come
     * and go, and the last answer stands until the new one arrives.
     */
    fun check(machineId: MachineId, paths: List<String>) {
        val stretch = connections.value[machineId] ?: return
        val fresh = synchronized(inFlight) {
            if (closed) return
            paths.map { FolderKey(machineId, it) }.filter(inFlight::add)
        }
        if (fresh.isEmpty()) return
        scope.launch {
            try {
                for (key in fresh) {
                    // A daemon without the call fails every path the same way, so the rest wait for the next opening.
                    val exists = folderExists(stretch, key.path, debug) ?: break
                    // Released before the answer is published, so an opening that reacts to it can ask again.
                    synchronized(inFlight) {
                        inFlight.remove(key)
                        if (!closed) _known.update { it + (key to exists) }
                    }
                }
            } finally {
                synchronized(inFlight) { inFlight.removeAll(fresh.toSet()) }
            }
        }
    }
}

private const val DIRECTORY_NOT_FOUND = "Directory not found"

/**
 * False only when the machine reports the folder missing; a folder it cannot read is still there.
 * Null when the check could not run, as on a daemon without the call.
 */
internal suspend fun folderExists(stretch: ReadyStretch, path: String, debug: DebugLog): Boolean? = try {
    val check = stretch.call(DaemonMethods.ValidateWorkingDirectory, WorkingDirectoryParams(path))
    check.isValid || check.error?.value != DIRECTORY_NOT_FOUND
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    debug.record(Category.Sessions, "validate_working_directory failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
    null
}

/** The daemon's answer to a call made in a folder that is not on its machine. */
internal fun isMissingFolder(e: Exception): Boolean =
    e is DaemonError && e.code == DaemonError.INVALID_PARAMS && e.message == DIRECTORY_NOT_FOUND

internal fun missingFolderMessage(cwd: String) = "$cwd is not on this machine. Choose another folder."
