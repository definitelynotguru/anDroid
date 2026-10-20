package dev.parthd.android.chat

import dev.parthd.android.missions.overlaid
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.MissionSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import java.util.WeakHashMap

/** A load's put back that never landed while its connection stayed up. Compared by identity, so each give up counts once. */
internal class MissionSettingsLoss(val reason: String)

private class MissionSettingsLine {
    val turn = Mutex()
    val lost = MutableStateFlow<MissionSettingsLoss?>(null)

    // Read and written only while [turn] is held.
    var sent: MissionSettings? = null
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

// Kept per connections graph, then by machine and session, rather than by ChatController, so a chat
// closed while values are owed leaves them for the next one, and separate graphs, as each test builds, never share them.
private val owed = WeakHashMap<StateFlow<*>, MutableMap<Pair<String, String>, MissionSettings>>()

/** The mission settings a load dropped that no put back has landed yet. */
internal fun owedMissionSettings(connections: StateFlow<*>, machineId: String, sessionId: String): MissionSettings? = synchronized(owed) {
    owed[connections]?.get(machineId to sessionId)
}

internal fun oweMissionSettings(connections: StateFlow<*>, machineId: String, sessionId: String, values: MissionSettings?) = synchronized(owed) {
    val bySession = owed.getOrPut(connections) { mutableMapOf() }
    if (values == null) bySession.remove(machineId to sessionId) else bySession[machineId to sessionId] = values
}

/** Call with the turn held, after [patch] was accepted. */
internal fun missionSettingsSent(connection: DaemonConnection, sessionId: String, patch: MissionSettings) {
    val line = line(connection, sessionId)
    line.sent = line.sent?.overlaid(patch) ?: patch
}

/**
 * Takes the changes accepted since the last take. [ChatController] takes them at each load, with the
 * turn held. A change held through a reconnect lands on the defaults before the next load drops
 * them, so values a cut off put back still owes must carry it.
 */
internal fun takeMissionSettingsSent(connection: DaemonConnection, sessionId: String): MissionSettings? {
    val line = line(connection, sessionId)
    return line.sent.also { line.sent = null }
}
