package dev.parthd.android.sessions

import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.transcriptOf
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.GetSessionMessagesParams
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.ListOpenedSessionsParams
import dev.parthd.protocol.OpenedSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface SessionsState {
    /** No machine is connected, so there is nothing to list. */
    data object NoMachine : SessionsState

    /** A machine is connected and its first list has not answered yet. */
    data object Loading : SessionsState

    /** May be empty: connected machines with no sessions. */
    data class Loaded(val groups: List<ProjectGroup>) : SessionsState
}

/**
 * The session list for every Ready machine in [connections]. [scope] must run on a single thread:
 * [watches] is confined to it. Each machine's last good lists stay until it stops being Ready.
 */
class SessionsRepository(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, DaemonConnection>>,
    machineNames: Flow<Map<String, String>>,
    private val debug: DebugLog = DebugLog.None,
    private val openedInterval: Duration = OPENED_INTERVAL,
    private val availableInterval: Duration = AVAILABLE_INTERVAL,
) {
    private class Lists(val available: List<AvailableSession>?, val opened: List<OpenedSession>)

    private class Watch(val connection: DaemonConnection, val job: Job)

    private val lists = MutableStateFlow<Map<String, Lists>>(emptyMap())
    private val watches = mutableMapOf<String, Watch>()
    private val names = machineNames.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    val state: StateFlow<SessionsState> = combine(connections, lists, names) { ready, known, names ->
        val answered = ready.keys.filter { it in known }
        when {
            ready.isEmpty() -> SessionsState.NoMachine
            answered.isEmpty() -> SessionsState.Loading
            else -> {
                val sessions = answered.flatMap { id ->
                    val machine = known.getValue(id)
                    mergeSessions(id, machine.available.orEmpty(), machine.opened)
                }
                SessionsState.Loaded(groupProjects(sessions, names))
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly, SessionsState.NoMachine)

    init {
        scope.launch {
            connections.collect { ready ->
                for (id in watches.keys - ready.keys) {
                    watches.remove(id)?.job?.cancel()
                    lists.update { it - id }
                }
                for ((id, connection) in ready) {
                    if (watches[id]?.connection === connection) continue
                    watches.remove(id)?.job?.cancel()
                    lists.update { it - id }
                    watches[id] = Watch(connection, scope.launch { follow(id, connection) })
                }
            }
        }
    }

    /**
     * The newest [limit] messages, oldest first. `get_session_messages` reads the stored session
     * without opening it in the daemon (measured), so viewing history has no side effects.
     */
    suspend fun history(machineId: String, sessionId: String, limit: Int = HISTORY_LIMIT): List<TranscriptItem> {
        val connection = withTimeoutOrNull(CONNECT_WAIT) { connections.first { machineId in it } }?.get(machineId)
            ?: throw IOException("The machine is not connected.")
        val page = connection.call(DaemonMethods.GetSessionMessages, GetSessionMessagesParams(sessionId, limit = limit))
        return transcriptOf(page.messages.asReversed())
    }

    /**
     * Opened sessions every [openedInterval]. Stored sessions in full once, then the newest page
     * every [availableInterval], so a session started elsewhere shows up and renames land.
     */
    private suspend fun follow(id: String, connection: DaemonConnection) {
        var available: List<AvailableSession>? = null
        var opened: List<OpenedSession> = emptyList()
        val ticksPerRefresh = (availableInterval / openedInterval).toInt().coerceAtLeast(1)
        var tick = 0
        while (true) {
            val before = opened
            attempt(id, "opened") { connection.call(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams()).sessions }?.let { opened = it }
            val stored = available
            // A session known only from the opened list would blink out until the next refresh.
            val vanished = stored != null && before.any { gone ->
                opened.none { it.sessionId == gone.sessionId } && stored.none { it.sessionId == gone.sessionId }
            }
            if (stored == null) {
                available = attempt(id, "available") {
                    listAvailable(connection) { soFar -> lists.update { it + (id to Lists(soFar, opened)) } }
                }
                available?.let { debug.record(Category.Sessions, "available ok", machine = nameOf(id), data = buildJsonObject { put("count", it.size) }) }
            } else if (vanished || tick % ticksPerRefresh == 0) {
                attempt(id, "available refresh") {
                    connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = PAGE_SIZE)).sessions
                }?.let { newest ->
                    val fresh = newest.map { it.sessionId }.toSet()
                    available = newest + stored.filter { it.sessionId !in fresh }
                }
            }
            val shown = available ?: lists.value[id]?.available
            lists.update { it + (id to Lists(shown, opened)) }
            tick++
            delay(openedInterval)
        }
    }

    /** Every page up to [MAX_SESSIONS]. [onPage] gets the list so far, so the first page shows without waiting for the rest. */
    private suspend fun listAvailable(connection: DaemonConnection, onPage: (List<AvailableSession>) -> Unit): List<AvailableSession> {
        val all = mutableListOf<AvailableSession>()
        var cursor: Long? = null
        while (true) {
            val page = connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = PAGE_SIZE, endBefore = cursor))
            all += page.sessions
            onPage(all.toList())
            cursor = page.nextCursor
            if (!page.hasMore || cursor == null || page.sessions.isEmpty() || all.size >= MAX_SESSIONS) return all
        }
    }

    /** Null on failure, which is journaled. One machine failing leaves the others alone. */
    private suspend fun <T> attempt(id: String, what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val message = when (e) {
            is DaemonError -> "${e.code} ${e.message}"
            else -> e.message ?: e.javaClass.name
        }
        debug.record(Category.Sessions, "$what failed", machine = nameOf(id), data = buildJsonObject { put("message", message) }, error = e)
        null
    }

    private fun nameOf(id: String): String = names.value[id] ?: id

    companion object {
        /** The daemon's measured page size. */
        const val PAGE_SIZE = 60
        const val MAX_SESSIONS = 300
        val OPENED_INTERVAL = 15.seconds
        val AVAILABLE_INTERVAL = 60.seconds

        /** `get_session_messages` rejects a limit of 200 as invalid params; 100 is accepted (measured). */
        const val HISTORY_LIMIT = 100
        val CONNECT_WAIT = 30.seconds
    }
}
