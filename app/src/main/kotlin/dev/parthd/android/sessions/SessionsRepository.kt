package dev.parthd.android.sessions

import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.ListOpenedSessionsParams
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.OpenedSession
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.WireCursor
import dev.parthd.protocol.callOutcome
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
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
    /** [subagents] are the subagent sessions [groups] leaves out. */
    data class Loaded(val groups: List<ProjectGroup>, val subagents: Set<SessionKey> = emptySet()) : SessionsState
}

/**
 * The session list for every Ready machine in [connections]. [scope] must run on a single thread:
 * [watches] is confined to it. A machine that stops being Ready keeps its last stored list, shown
 * [SessionStatus.Offline], until it leaves [machineNames], the account's machines.
 */
class SessionsRepository(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<MachineId, ReadyStretch>>,
    machineNames: Flow<Map<MachineId, String>>,
    private val debug: DebugLog = DebugLog.None,
    private val openedInterval: Duration = OPENED_INTERVAL,
    private val availableInterval: Duration = AVAILABLE_INTERVAL,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onArchiveChanged: (key: SessionKey, archivedAt: String?) -> Unit = { _, _ -> },
) {
    /** [kept] is a list from a connection that is gone, shown [SessionStatus.Offline] until a live connection lists its first page and its opened sessions. */
    private class Lists(val available: List<AvailableSession>, val opened: List<OpenedSession>, val kept: Boolean = false)

    private sealed interface Edit {
        val sessionId: String

        data class Rename(override val sessionId: String, val title: String) : Edit

        data class Archive(override val sessionId: String, val archivedAt: String?) : Edit

        data class Fork(override val sessionId: String, val title: String, val cwd: String?, val updatedAt: Long) : Edit
    }

    /** [edits] holds the renames and archives made during [follow]'s current pass, and every one made since its last failed first listing. */
    private class Watch(val stretch: ReadyStretch, val edits: MutableList<Edit>, val job: Job)

    private val lists = MutableStateFlow<Map<MachineId, Lists>>(emptyMap())
    private val watches = mutableMapOf<MachineId, Watch>()

    /** Each machine's stored sessions once fully listed, with archives and renames applied. Confined to [scope]. */
    private val stored = mutableMapOf<MachineId, List<AvailableSession>>()
    private val names = machineNames.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    private val refreshRequests = MutableStateFlow(0)

    /** Machines that have not finished a pass since the last [refresh]. */
    private var owing: Set<MachineId> = emptySet()
    private val owingLock = Any()

    private val _refreshing = MutableStateFlow(false)

    /** True from [refresh] until every machine Ready at the time has finished a pass. */
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _updatedAt = MutableStateFlow<Long?>(null)

    /** Epoch millis of the last opened-sessions answer from any machine. */
    val updatedAt: StateFlow<Long?> = _updatedAt.asStateFlow()

    private val _state = MutableStateFlow<SessionsState>(SessionsState.NoMachine)
    val state: StateFlow<SessionsState> = _state.asStateFlow()

    @Volatile
    private var closed = false

    fun close() {
        closed = true
        _updatedAt.value = null
        synchronized(owingLock) {
            owing = emptySet()
            _refreshing.value = false
        }
        lists.value = emptyMap()
        _state.value = SessionsState.NoMachine
    }

    init {
        scope.launch {
            combine(connections, lists, names) { ready, known, names ->
                val answered = ready.keys.filter { known[it]?.kept == false }
                val away = known.keys.filter { (it !in ready || known.getValue(it).kept) && it in names }
                when {
                    answered.isEmpty() && away.isEmpty() -> if (ready.isEmpty()) SessionsState.NoMachine else SessionsState.Loading
                    else -> {
                        val sessions = answered.flatMap { id ->
                            val machine = known.getValue(id)
                            mergeSessions(id, machine.available, machine.opened)
                        } + away.flatMap { id -> known.getValue(id).let { mergeSessions(id, it.available, it.opened) }.map { it.copy(status = SessionStatus.Offline) } }
                        val subagents = (answered + away).flatMapTo(mutableSetOf()) { id -> known.getValue(id).let { subagentKeys(id, it.available, it.opened) } }
                        SessionsState.Loaded(groupProjects(sessions, names), subagents)
                    }
                }
            }.collect { next -> if (!closed) _state.value = next }
        }
        scope.launch { names.collect { account -> lists.update { all -> all.filterKeys { it in account || it in watches } } } }
        scope.launch {
            connections.collect { ready ->
                updateOwing { it intersect ready.keys }
                for (id in watches.keys - ready.keys) {
                    watches.remove(id)?.job?.cancel()
                    val last = stored.remove(id)
                    // A machine the account no longer lists, as after a sign-out, keeps nothing.
                    lists.update { all ->
                        if (id !in names.value) all - id else all[id]?.let { all + (id to Lists(last ?: it.available, it.opened, kept = true)) } ?: all
                    }
                }
                // No machine is left (sign-out, or every link down), so no list backs the stamp.
                if (ready.isEmpty()) _updatedAt.value = null
                for ((id, stretch) in ready) {
                    if (watches[id]?.stretch === stretch) continue
                    watches.remove(id)?.job?.cancel()
                    // The last list stays shown, offline, until the new stretch's first page replaces it.
                    stored.remove(id)
                    lists.update { all -> all[id]?.let { all + (id to Lists(it.available, it.opened, kept = true)) } ?: all }
                    val edits = mutableListOf<Edit>()
                    watches[id] = Watch(
                        stretch,
                        edits,
                        scope.launch {
                            launch { applyArchiveEvents(id, stretch.connection) }
                            follow(id, stretch, edits)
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
     * Marks [key] archived at [archivedAt], or unarchived for null, in the cached
     * lists, so a later page that leaves it out cannot show it again. A session known only from the
     * opened list is stored from it, so polling the opened list cannot show it either.
     */
    fun markArchived(key: SessionKey, archivedAt: String?) {
        scope.launch { patch(key.machineId, Edit.Archive(key.sessionId, archivedAt)) }
    }

    /** Shows [title] for [key] now, instead of at the next poll. */
    fun markRenamed(key: SessionKey, title: String) {
        scope.launch { patch(key.machineId, Edit.Rename(key.sessionId, title)) }
    }

    /** Adds a newly forked [key] under [title] now, so the sidebar does not wait for the next poll. */
    fun markForked(key: SessionKey, title: String, cwd: String?) {
        val now = clock() / 1000
        scope.launch { patch(key.machineId, Edit.Fork(key.sessionId, title, cwd, now)) }
    }

    private suspend fun applyArchiveEvents(id: MachineId, connection: DaemonConnection) {
        connection.events.collect { event ->
            if (event !is SessionEvent.ArchiveStateChanged) return@collect
            patch(id, Edit.Archive(event.sessionId, event.archivedAt))
            onArchiveChanged(SessionKey(id, event.sessionId), event.archivedAt)
        }
    }

    private fun patch(id: MachineId, edit: Edit) {
        watches[id]?.edits?.add(edit)
        val current = lists.value[id]
        if (current == null && edit !is Edit.Fork) return
        val base = current ?: Lists(emptyList(), emptyList(), kept = false)
        stored[id]?.let { stored[id] = it.with(listOf(edit), base.opened) }
        val shown = stored[id] ?: base.available.with(listOf(edit), base.opened)
        lists.update { it + (id to Lists(shown, base.opened.with(listOf(edit)), base.kept)) }
    }

    /** A session known only from [opened] gets an archived stored copy, so polling the opened list cannot show it. */
    private fun List<AvailableSession>.with(edits: List<Edit>, opened: List<OpenedSession>) = edits.fold(this) { sessions, edit ->
        when {
            sessions.any { it.sessionId == edit.sessionId } -> sessions.map { session ->
                if (session.sessionId != edit.sessionId) {
                    session
                } else {
                    when (edit) {
                        is Edit.Rename -> session.copy(title = NonBlankString.of(edit.title))
                        is Edit.Archive -> session.copy(archivedAt = edit.archivedAt)
                        is Edit.Fork -> session.copy(title = NonBlankString.of(edit.title), cwd = session.cwd ?: NonBlankString.of(edit.cwd))
                    }
                }
            }
            edit is Edit.Fork ->
                listOf(AvailableSession(sessionId = edit.sessionId, updatedAt = edit.updatedAt, title = NonBlankString.of(edit.title), cwd = NonBlankString.of(edit.cwd))) + sessions
            edit is Edit.Archive && edit.archivedAt != null ->
                sessions + listOfNotNull(opened.firstOrNull { it.sessionId == edit.sessionId }?.archivedAt(edit.archivedAt))
            else -> sessions
        }
    }

    private fun List<OpenedSession>.with(edits: List<Edit>) = edits.fold(this) { sessions, edit ->
        when (edit) {
            is Edit.Rename -> sessions.map { if (it.sessionId == edit.sessionId) it.copy(title = NonBlankString.of(edit.title)) else it }
            is Edit.Fork -> sessions.map { if (it.sessionId == edit.sessionId) it.copy(title = NonBlankString.of(edit.title), cwd = it.cwd ?: NonBlankString.of(edit.cwd)) else it }
            is Edit.Archive -> sessions
        }
    }

    private fun OpenedSession.archivedAt(at: String) =
        AvailableSession(sessionId = sessionId, updatedAt = updatedAt, title = title, cwd = cwd, archivedAt = at, callingSessionId = callingSessionId)

    /** Called after each pass; [seenRequest] is the latest request the pass served. */
    private fun passed(id: MachineId, seenRequest: Int) = synchronized(owingLock) {
        if (refreshRequests.value == seenRequest) updateOwing { it - id }
    }

    // refresh() runs on the caller's thread, so the set, the flag, and the request count change under one lock.
    private fun updateOwing(transform: (Set<MachineId>) -> Set<MachineId>) = synchronized(owingLock) {
        owing = transform(owing)
        _refreshing.value = owing.isNotEmpty()
    }

    /**
     * Opened sessions every [openedInterval], or at once after [refresh]. Stored sessions in full
     * once, then the newest page every [availableInterval] or on [refresh], so a session started
     * elsewhere shows up and renames land. Each answer replays [edits], since it may have been
     * asked for before them; an answer asked for after an edit already holds it.
     */
    private suspend fun follow(id: MachineId, stretch: ReadyStretch, edits: MutableList<Edit>) {
        var opened: List<OpenedSession> = emptyList()
        var openedListed = false
        val ticksPerRefresh = (availableInterval / openedInterval).toInt().coerceAtLeast(1)
        var tick = 0
        var seenRequest = refreshRequests.value
        var forced = false
        // A kept list stays until this connection lists both a first page and its opened sessions, or an opened-only row would vanish.
        fun show(available: List<AvailableSession>, paged: Boolean) = lists.update { all ->
            val kept = all[id]?.kept == true && !(paged && openedListed)
            all + (id to Lists(available, if (kept && !openedListed) all.getValue(id).opened else opened, kept))
        }
        while (true) {
            val before = opened
            when (val outcome = stretch.callOutcome(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams())) {
                is RpcOutcome.Ok -> {
                    opened = outcome.value.sessions
                    openedListed = true
                    _updatedAt.value = clock()
                }
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                    recordFailure(id, "opened", outcome)
            }
            val known = stored[id]
            // A session known only from the opened list would blink out until the next refresh.
            val vanished = known != null && before.any { gone ->
                opened.none { it.sessionId == gone.sessionId } && known.none { it.sessionId == gone.sessionId }
            }
            if (known == null) {
                val listed = listAvailable(stretch) { soFar ->
                    opened = opened.with(edits)
                    show(soFar.with(edits, opened), paged = true)
                }
                when (listed) {
                    is RpcOutcome.Ok -> {
                        stored[id] = listed.value.with(edits, opened)
                        debug.record(Category.Sessions, "available ok", machine = nameOf(id), data = buildJsonObject { put("count", listed.value.size) })
                    }
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                        recordFailure(id, "available", listed)
                }
            } else if (forced || vanished || tick % ticksPerRefresh == 0) {
                when (val outcome = stretch.callOutcome(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = PAGE_SIZE))) {
                    is RpcOutcome.Ok -> {
                        val page = outcome.value.sessions.with(edits, opened)
                        val fresh = page.map { it.sessionId }.toSet()
                        stored[id] = page + stored[id].orEmpty().filter { it.sessionId !in fresh }
                    }
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                        recordFailure(id, "available refresh", outcome)
                }
            }
            opened = opened.with(edits)
            show(stored[id] ?: lists.value[id]?.available.orEmpty().with(edits, opened), paged = stored[id] != null)
            // A failed first listing starts over, and its first page replaces the shown list.
            if (stored[id] != null) edits.clear()
            passed(id, seenRequest)
            tick++
            val request = withTimeoutOrNull(openedInterval) { refreshRequests.first { it != seenRequest } }
            forced = request != null
            if (request != null) seenRequest = request
        }
    }

    /** Every page up to [MAX_SESSIONS]. [onPage] gets the list so far, so the first page shows without waiting for the rest. */
    private suspend fun listAvailable(stretch: ReadyStretch, onPage: (List<AvailableSession>) -> Unit): RpcOutcome<List<AvailableSession>> {
        val all = mutableListOf<AvailableSession>()
        var cursor: WireCursor? = null
        while (true) {
            val page = when (
                val outcome = stretch.callOutcome(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = PAGE_SIZE, endBefore = cursor))
            ) {
                is RpcOutcome.Ok -> outcome.value
                is RpcOutcome.NotFound -> return outcome
                is RpcOutcome.AuthRejected -> return outcome
                is RpcOutcome.Refused -> return outcome
                is RpcOutcome.Transient -> return outcome
            }
            all += page.sessions
            onPage(all.toList())
            cursor = page.nextCursor
            if (!page.hasMore || cursor == null || page.sessions.isEmpty() || all.size >= MAX_SESSIONS) return RpcOutcome.Ok(all)
        }
    }

    private fun recordFailure(id: MachineId, what: String, outcome: RpcOutcome<Nothing>) {
        debug.record(
            Category.Sessions,
            "$what failed",
            machine = nameOf(id),
            data = buildJsonObject { put("message", outcome.describeFailure()) },
            error = outcome.causeOrNull(),
        )
    }

    private fun nameOf(id: MachineId): String = names.value[id] ?: id.value

    companion object {
        /** The daemon's measured page size. */
        const val PAGE_SIZE = 60
        const val MAX_SESSIONS = 300
        val OPENED_INTERVAL = 15.seconds
        val AVAILABLE_INTERVAL = 60.seconds
    }
}
