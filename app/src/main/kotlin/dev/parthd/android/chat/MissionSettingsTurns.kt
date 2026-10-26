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

private val losses = WeakHashMap<DaemonConnection, MutableMap<String, MutableStateFlow<MissionSettingsLoss?>>>()

private val turns = WeakHashMap<StateFlow<*>, MutableMap<Pair<String, String>, Mutex>>()

/**
 * Orders every write of [sessionId]'s mission settings on [machineId], first come first served, across
 * every connection [connections] hands out. Before a mission's proposal is accepted, load_session drops
 * those settings to the user's defaults, so [ChatController] holds the turn from before its load until
 * the put back is answered, and a change made meanwhile goes out after both and wins. A change still
 * waiting for its answer on a connection that was since replaced holds it too, so the new
 * connection's load waits and its put back carries the change.
 */
internal fun missionSettingsTurn(connections: StateFlow<*>, machineId: String, sessionId: String): Mutex = synchronized(turns) {
    turns.getOrPut(connections) { mutableMapOf() }.getOrPut(machineId to sessionId) { Mutex() }
}

/** The last put back [ChatController] gave up on, set before it leaves the turn, and null again once a later one lands. */
internal fun missionSettingsLost(connection: DaemonConnection, sessionId: String): MutableStateFlow<MissionSettingsLoss?> = synchronized(losses) {
    losses.getOrPut(connection) { mutableMapOf() }.getOrPut(sessionId) { MutableStateFlow(null) }
}

private val gone = WeakHashMap<DaemonConnection, MutableMap<String, MutableStateFlow<String?>>>()

/** Why [sessionId]'s last load on [connection] found no such session on the machine, and null once a later load lands or fails another way. */
internal fun sessionGone(connection: DaemonConnection, sessionId: String): MutableStateFlow<String?> = synchronized(gone) {
    gone.getOrPut(connection) { mutableMapOf() }.getOrPut(sessionId) { MutableStateFlow(null) }
}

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

/**
 * Call with the turn held, after [patch] was accepted. The next load drops it with everything else,
 * and its put back sends the owed values, so they carry it. That load may run on another connection.
 */
internal fun missionSettingsSent(connections: StateFlow<*>, machineId: String, sessionId: String, patch: MissionSettings) {
    synchronized(owed) { owed[connections]?.computeIfPresent(machineId to sessionId) { _, values -> values.overlaid(patch) } }
}
