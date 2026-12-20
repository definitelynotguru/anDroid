package dev.parthd.android.missions

import dev.parthd.android.Hold
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.ListOpenedSessionsParams
import dev.parthd.protocol.OpenedSession
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.SessionListFilter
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

/** What a worker waits on the user for. */
enum class WorkerWait { Approval, Question }

sealed interface MissionsState {
    data object NoMachine : MissionsState

    data object Loading : MissionsState

    /** Nothing to list, and a Ready machine was asked and has not answered yet. */
    data object Failed : MissionsState

    /** Newest first. May be empty. */
    data class Loaded(val missions: List<MissionRow>) : MissionsState
}

/**
 * Mission orchestrators on every Ready machine in [connections], from `list_available_sessions`
 * with mission metadata, plus each machine's opened sessions for the workers' pending approvals.
 * Machines are asked only between [show] and its matching hide.
 * [scope] must run on a single thread: [watches] is confined to it.
 */
class MissionsRepository(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<MachineId, ReadyStretch>>,
    machineNames: Flow<Map<MachineId, String>>,
    private val debug: DebugLog = DebugLog.None,
    private val interval: Duration = INTERVAL,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Lists(val missions: List<AvailableSession>?, val missionsAtMs: Long?, val opened: List<OpenedSession>)

    private class Watch(val stretch: ReadyStretch, val job: Job)

    private val lists = MutableStateFlow<Map<MachineId, Lists>>(emptyMap())
    private val watches = mutableMapOf<MachineId, Watch>()
    private val names = machineNames.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    private val refreshRequests = MutableStateFlow(0)
    private val shown = MutableStateFlow(0)

    /** Machines that have not finished a poll since the last [refresh]. */
    private val owing = MutableStateFlow<Set<MachineId>>(emptySet())

    /** True from [refresh] until every machine Ready at the time has finished a poll. */
    val refreshing: StateFlow<Boolean> = combine(owing, connections) { owing, ready -> owing.any { it in ready } }
        .stateIn(scope, SharingStarted.Eagerly, false)

    @Volatile
    private var closed = false
    private val _state = MutableStateFlow<MissionsState>(MissionsState.NoMachine)
    val state: StateFlow<MissionsState> = _state
    private val _waits = MutableStateFlow<Map<SessionKey, WorkerWait>>(emptyMap())

    /** What each session waits on the user for, from the opened sessions list. */
    val waits: StateFlow<Map<SessionKey, WorkerWait>> = _waits

    fun close() {
        closed = true
        synchronized(owing) { owing.value = emptySet() }
        synchronized(controls) { controls.clear() }
        lists.value = emptyMap()
        _state.value = MissionsState.NoMachine
        _waits.value = emptyMap()
    }

    init {
        scope.launch {
            combine(connections, lists, names) { ready, known, names ->
                val answered = ready.keys.filter { known[it]?.missions != null }
                val rows = answered
                    .flatMap { id -> known.getValue(id).let { missionRows(id.value, names[id] ?: id.value, it.missions.orEmpty(), it.missionsAtMs) } }
                    .sortedWith(compareByDescending<MissionRow> { it.updatedAt }.thenBy { it.sessionId })
                when {
                    ready.isEmpty() -> MissionsState.NoMachine
                    // Rows from answered machines show at once, but "No missions yet" waits for every machine's first poll.
                    rows.isEmpty() && ready.keys.any { it !in known } -> MissionsState.Loading
                    // A machine is known before it answers only when its poll failed, so "No missions yet" would not be true.
                    rows.isEmpty() && answered.size < ready.size -> MissionsState.Failed
                    else -> MissionsState.Loaded(rows)
                }
            }.collect { next -> if (!closed) _state.value = next }
        }
        scope.launch {
            combine(connections, lists) { ready, known ->
                ready.keys.flatMap { id ->
                    known[id]?.opened.orEmpty().mapNotNull { session ->
                        // The list has no request times, so an approval wins over a question since it blocks a tool run.
                        val wait = when {
                            session.pendingPermissionRequestCount > 0 -> WorkerWait.Approval
                            session.pendingAskUserRequestCount > 0 -> WorkerWait.Question
                            else -> null
                        }
                        wait?.let { SessionKey(id, session.sessionId) to it }
                    }
                }.toMap()
            }.collect { next -> if (!closed) _waits.value = next }
        }
        scope.launch {
            connections.collect { ready ->
                for (id in watches.keys - ready.keys) {
                    watches.remove(id)?.job?.cancel()
                    lists.update { it - id }
                }
                for ((id, stretch) in ready) {
                    if (watches[id]?.stretch === stretch) continue
                    watches.remove(id)?.job?.cancel()
                    lists.update { it - id }
                    watches[id] = Watch(stretch, scope.launch { follow(id, stretch) })
                }
            }
        }
    }

    /** Asks every Ready machine now, instead of at its next tick, and shows [refreshing] until each has answered. */
    fun refresh() = synchronized(owing) {
        owing.value = connections.value.keys
        ask()
    }

    private fun ask() = refreshRequests.update { it + 1 }

    private val controls = LinkedHashMap<SessionKey, MissionControls>(16, 0.75f, true)

    /**
     * Stop worker and Mission settings for the orchestrator [key]. One per
     * orchestrator, so reopening a mission while a change is still sending queues behind it
     * instead of racing it. Past the cap the least recently used are dropped, except those still
     * sending a change or stopping a worker.
     */
    fun controls(key: SessionKey): MissionControls = synchronized(controls) {
        val kept = controls.getOrPut(key) { MissionControls(key.machineId, key.sessionId, connections, scope, debug) }
        val oldestFirst = controls.values.iterator()
        while (controls.size > KEPT_CONTROLS && oldestFirst.hasNext()) {
            val next = oldestFirst.next()
            if (next !== kept && !next.busy) oldestFirst.remove()
        }
        kept
    }

    internal val keptControls: Int get() = synchronized(controls) { controls.size }

    /** Polls only while some caller is shown, asking at once. Call the result when it is hidden again. */
    fun show(): () -> Unit {
        ask()
        shown.update { it + 1 }
        return Hold.once { shown.update { it - 1 } }::close
    }

    private suspend fun follow(id: MachineId, stretch: ReadyStretch) {
        while (true) {
            shown.first { it > 0 }
            // A refresh from before this poll is answered by it, so it must not wake the wait below.
            val seenRequest = refreshRequests.value
            val missions = when (val outcome = listMissions(stretch)) {
                is RpcOutcome.Ok -> outcome.value
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    recordFailure(id, "missions", outcome)
                    null
                }
            }
            val missionsAtMs = clock()
            val opened = when (val outcome = stretch.callOutcome(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams())) {
                is RpcOutcome.Ok -> outcome.value.sessions
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    recordFailure(id, "opened", outcome)
                    null
                }
            }
            lists.update { known ->
                val last = known[id]
                known + (id to Lists(missions ?: last?.missions, if (missions != null) missionsAtMs else last?.missionsAtMs, opened ?: last?.opened.orEmpty()))
            }
            synchronized(owing) { if (refreshRequests.value == seenRequest) owing.update { it - id } }
            withTimeoutOrNull(interval) { refreshRequests.first { it != seenRequest } }
        }
    }

    /**
     * Every page, since workers share the mission filter and can push orchestrators past the first.
     * The filter keeps the set small, so there is no cap beyond a cursor that stops moving older.
     * An empty page can still have more behind it, so only the cursor ends the list.
     */
    private suspend fun listMissions(stretch: ReadyStretch): RpcOutcome<List<AvailableSession>> {
        val all = mutableListOf<AvailableSession>()
        var cursor: WireCursor? = null
        while (true) {
            val page = when (
                val outcome = stretch.callOutcome(
                    DaemonMethods.ListAvailableSessions,
                    ListAvailableSessionsParams(
                        limit = SessionsRepository.PAGE_SIZE,
                        endBefore = cursor,
                        includeMissionMetadata = true,
                        filter = SessionListFilter(missionSessions = true, missionVersion = "v1"),
                    ),
                )
            ) {
                is RpcOutcome.Ok -> outcome.value
                is RpcOutcome.NotFound -> return outcome
                is RpcOutcome.AuthRejected -> return outcome
                is RpcOutcome.Refused -> return outcome
                is RpcOutcome.Transient -> return outcome
            }
            all += page.sessions
            val next = page.nextCursor
            if (!page.hasMore || next == null || (cursor != null && next >= cursor)) return RpcOutcome.Ok(all)
            cursor = next
        }
    }

    private fun recordFailure(id: MachineId, what: String, outcome: RpcOutcome<Nothing>) {
        debug.record(
            Category.Sessions,
            "$what failed",
            machine = names.value[id] ?: id.value,
            data = buildJsonObject { put("message", outcome.describeFailure()) },
            error = outcome.causeOrNull(),
        )
    }

    companion object {
        val INTERVAL = 15.seconds
        private const val KEPT_CONTROLS = 8
    }
}
