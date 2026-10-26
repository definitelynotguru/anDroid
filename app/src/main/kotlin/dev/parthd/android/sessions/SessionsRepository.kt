package dev.parthd.android.sessions

import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.ListOpenedSessionsParams
import dev.parthd.protocol.OpenedSession
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Lists(val available: List<AvailableSession>?, val opened: List<OpenedSession>)

    private class Watch(val connection: DaemonConnection, val job: Job)

    private val lists = MutableStateFlow<Map<String, Lists>>(emptyMap())
    private val watches = mutableMapOf<String, Watch>()

    /** Each machine's stored sessions once fully listed, with archives and renames applied. Confined to [scope]. */
    private val stored = mutableMapOf<String, List<AvailableSession>>()
    private val names = machineNames.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    private val refreshRequests = MutableStateFlow(0)

    /** Machines that have not finished a pass since the last [refresh]. */
    private var owing: Set<String> = emptySet()
    private val owingLock = Any()

    private val _refreshing = MutableStateFlow(false)

    /** True from [refresh] until every machine Ready at the time has finished a pass. */
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _updatedAt = MutableStateFlow<Long?>(null)

    /** Epoch millis of the last opened-sessions answer from any machine. */
    val updatedAt: StateFlow<Long?> = _updatedAt.asStateFlow()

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
                updateOwing { it intersect ready.keys }
                for (id in watches.keys - ready.keys) {
                    watches.remove(id)?.job?.cancel()
                    stored.remove(id)
                    lists.update { it - id }
                }
                // No machine is left (sign-out, or every link down), so no list backs the stamp.
                if (ready.isEmpty()) _updatedAt.value = null
                for ((id, connection) in ready) {
                    if (watches[id]?.connection === connection) continue
                    watches.remove(id)?.job?.cancel()
                    stored.remove(id)
                    lists.update { it - id }
                    watches[id] = Watch(
                        connection,
                        scope.launch {
                            launch { applyArchiveEvents(id, connection) }
                            follow(id, connection)
                        },
                    )
                }
            }
        }
    }

    /** Asks every Ready machine for both lists now, instead of at its next tick. */
    fun refresh() {
        val ready = connections.value.keys
        if (ready.isEmpty()) return
        synchronized(owingLock) {
            updateOwing { ready }
            refreshRequests.update { it + 1 }
        }
    }

    /**
     * Marks [sessionId] on [machineId] archived at [archivedAt], or unarchived for null, in the cached
     * lists, so a later page that leaves it out cannot show it again. A session known only from the
     * opened list is stored from it, so polling the opened list cannot show it either.
     */
    fun markArchived(machineId: String, sessionId: String, archivedAt: String?) {
        scope.launch { archive(machineId, sessionId, archivedAt) }
    }

    /** Shows [title] for [sessionId] on [machineId] now, instead of at the next poll. */
    fun markRenamed(machineId: String, sessionId: String, title: String) {
        scope.launch { patch(machineId, sessionId, { it.copy(title = title) }, opened = { it.copy(title = title) }) }
    }

    private suspend fun applyArchiveEvents(id: String, connection: DaemonConnection) {
        connection.events.collect { event ->
            if (event is SessionEvent.ArchiveStateChanged) archive(id, event.sessionId, event.archivedAt)
        }
    }

    private fun archive(id: String, sessionId: String, archivedAt: String?) =
        patch(id, sessionId, { it.copy(archivedAt = archivedAt) }, onlyOpened = { open -> archivedAt?.let { open.archivedAt(it) } })

    private fun patch(
        id: String,
        sessionId: String,
        available: (AvailableSession) -> AvailableSession,
        opened: (OpenedSession) -> OpenedSession = { it },
        onlyOpened: (OpenedSession) -> AvailableSession? = { null },
    ) {
        val current = lists.value[id] ?: return
        fun List<AvailableSession>.patched(): List<AvailableSession> = when {
            any { it.sessionId == sessionId } -> map { if (it.sessionId == sessionId) available(it) else it }
            else -> this + listOfNotNull(current.opened.firstOrNull { it.sessionId == sessionId }?.let(onlyOpened))
        }
        stored[id]?.let { stored[id] = it.patched() }
        val shown = stored[id] ?: current.available?.patched()
        lists.update { it + (id to Lists(shown, current.opened.map { open -> if (open.sessionId == sessionId) opened(open) else open })) }
    }

    private fun OpenedSession.archivedAt(at: String) =
        AvailableSession(sessionId = sessionId, updatedAt = updatedAt, title = title, cwd = cwd, archivedAt = at, callingSessionId = callingSessionId)

    /** Called after each pass; [seenRequest] is the latest request the pass served. */
    private fun passed(id: String, seenRequest: Int) = synchronized(owingLock) {
        if (refreshRequests.value == seenRequest) updateOwing { it - id }
    }

    // refresh() runs on the caller's thread, so the set, the flag, and the request count change under one lock.
    private fun updateOwing(transform: (Set<String>) -> Set<String>) = synchronized(owingLock) {
        owing = transform(owing)
        _refreshing.value = owing.isNotEmpty()
    }

    /**
     * Opened sessions every [openedInterval], or at once after [refresh]. Stored sessions in full
     * once, then the newest page every [availableInterval] or on [refresh], so a session started
     * elsewhere shows up and renames land.
     */
    private suspend fun follow(id: String, connection: DaemonConnection) {
        var opened: List<OpenedSession> = emptyList()
        val ticksPerRefresh = (availableInterval / openedInterval).toInt().coerceAtLeast(1)
        var tick = 0
        var seenRequest = refreshRequests.value
        var forced = false
        while (true) {
            val before = opened
            attempt(id, "opened") { connection.call(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams()).sessions }?.let {
                opened = it
                _updatedAt.value = clock()
            }
            val known = stored[id]
            // A session known only from the opened list would blink out until the next refresh.
            val vanished = known != null && before.any { gone ->
                opened.none { it.sessionId == gone.sessionId } && known.none { it.sessionId == gone.sessionId }
            }
            if (known == null) {
                attempt(id, "available") {
                    listAvailable(connection) { soFar -> lists.update { it + (id to Lists(soFar, opened)) } }
                }?.let {
                    stored[id] = it
                    debug.record(Category.Sessions, "available ok", machine = nameOf(id), data = buildJsonObject { put("count", it.size) })
                }
            } else if (forced || vanished || tick % ticksPerRefresh == 0) {
                attempt(id, "available refresh") {
                    connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = PAGE_SIZE)).sessions
                }?.let { newest ->
                    val asked = known.associateBy { it.sessionId }
                    val now = stored[id].orEmpty()
                    // A row patched while the page was fetched is newer than the page's copy of it.
                    val patched = now.filter { asked[it.sessionId] !== it }.associateBy { it.sessionId }
                    val fresh = newest.map { it.sessionId }.toSet()
                    stored[id] = newest.map { patched[it.sessionId] ?: it } + now.filter { it.sessionId !in fresh }
                }
            }
            val shown = stored[id] ?: lists.value[id]?.available
            lists.update { it + (id to Lists(shown, opened)) }
            passed(id, seenRequest)
            tick++
            val request = withTimeoutOrNull(openedInterval) { refreshRequests.first { it != seenRequest } }
            forced = request != null
            if (request != null) seenRequest = request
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
    }
}
