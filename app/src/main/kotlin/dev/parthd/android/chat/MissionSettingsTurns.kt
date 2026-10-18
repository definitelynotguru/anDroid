package dev.parthd.android.chat

import dev.parthd.protocol.DaemonConnection
import kotlinx.coroutines.sync.Mutex
import java.util.WeakHashMap

private val turns = WeakHashMap<DaemonConnection, MutableMap<String, Mutex>>()

/**
 * Orders every write of [sessionId]'s mission settings on [connection], first come first served.
 * Before a mission's proposal is accepted, load_session drops those settings to the user's defaults,
 * so [ChatController] holds the turn from before its load until the put back is answered, and a
 * change made meanwhile goes out after both and wins.
 */
internal fun missionSettingsTurn(connection: DaemonConnection, sessionId: String): Mutex = synchronized(turns) {
    turns.getOrPut(connection) { mutableMapOf() }.getOrPut(sessionId) { Mutex() }
}
