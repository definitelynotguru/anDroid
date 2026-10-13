package dev.parthd.android.machines

import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class FolderChecks(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, DaemonConnection>>,
    private val debug: DebugLog = DebugLog.None,
) {
    private val _known = MutableStateFlow<Map<Pair<String, String>, Boolean>>(emptyMap())
    val known: StateFlow<Map<Pair<String, String>, Boolean>> = _known.asStateFlow()

    fun check(machineId: String, paths: List<String>) = Unit
}
