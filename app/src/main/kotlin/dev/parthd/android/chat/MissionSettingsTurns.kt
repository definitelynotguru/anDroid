package dev.parthd.android.chat

import dev.parthd.protocol.DaemonConnection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import java.util.WeakHashMap

/** A load's put back that never landed while its connection stayed up. Compared by identity, so each give up counts once. */
internal class MissionSettingsLoss(val reason: String)

private class MissionSettingsLine {
    val turn = Mutex()
    val lost = MutableStateFlow<MissionSettingsLoss?>(null)
}

private val lines = WeakHashMap<DaemonConnection, MutableMap<String, MissionSettingsLine>>()

private fun line(connection: DaemonConnection, sessionId: String): MissionSettingsLine = synchronized(lines) {
    lines.getOrPut(connection) { mutableMapOf() }.getOrPut(sessionId) { MissionSettingsLine() }
}

/**
 * Orders every write of [sessionId]'s mission settings on [connection], first come first served.
 * Before a mission's proposal is accepted, load_session drops those settings to the user's defaults,
 * so [ChatController] holds the turn from before its load until the put back is answered, and a
 * change made meanwhile goes out after both and wins.
 */
internal fun missionSettingsTurn(connection: DaemonConnection, sessionId: String): Mutex = line(connection, sessionId).turn

/** The last put back [ChatController] gave up on, set before it leaves the turn, and null again once a later one lands. */
internal fun missionSettingsLost(connection: DaemonConnection, sessionId: String): MutableStateFlow<MissionSettingsLoss?> = line(connection, sessionId).lost
