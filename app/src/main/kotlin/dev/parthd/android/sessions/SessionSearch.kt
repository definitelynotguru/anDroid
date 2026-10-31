package dev.parthd.android.sessions

import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethods
import dev.parthd.android.machines.Machine
import dev.parthd.protocol.SearchSessionsParams
import dev.parthd.protocol.SearchSessionsResult
import dev.parthd.protocol.SessionHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One session `daemon.search_sessions` matched, with its first snippet. */
data class SearchMatch(
    val machineId: String,
    val sessionId: String,
    val title: String?,
    /** Unix epoch milliseconds. */
    val updatedAt: Long?,
    val snippet: String?,
)

/** Factory's hosted search, for the machines with no Ready connection. */
interface HostedSessionSearch {
    suspend fun search(query: String, limit: Int): SearchSessionsResult

    suspend fun hostOf(sessionId: String): SessionHost
}

sealed interface SearchState {
    data object Idle : SearchState

    /** Machine ids throughout. [asked] is empty when no Ready machine was in scope. */
    data class Results(
        val query: String,
        val matches: List<SearchMatch> = emptyList(),
        val asked: Set<String> = emptySet(),
        val searching: Set<String> = emptySet(),
        val failed: Set<String> = emptySet(),
        /** Answered [SessionSearch.LIMIT_SESSIONS] sessions, so more may match. */
        val capped: Set<String> = emptySet(),
    ) : SearchState
}

/**
 * Full-text search across the ready machines, one `daemon.search_sessions` each, at once. Each
 * machine's matches land as it answers, newest first. While a query is shown, a machine that
 * becomes Ready or reconnects is searched too. A new query cancels the one still running.
 */
class SessionSearch(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, DaemonConnection>>,
    private val debug: DebugLog = DebugLog.None,
    private val timeout: Duration = SEARCH_TIMEOUT,
    private val machines: StateFlow<List<Machine>> = MutableStateFlow(emptyList()),
    private val hosted: HostedSessionSearch? = null,
) {
    private val _state = MutableStateFlow<SearchState>(SearchState.Idle)
    val state: StateFlow<SearchState> = _state.asStateFlow()

    private var running: Job? = null
    private val lock = Any()

    /** Counts the searches started, so a replaced search's watcher, still running until it sees its cancel, asks nothing. Guarded by [lock]. */
    private var generation = 0L

    /** Each machine's latest request, so an answer to an older one, even on the same connection, is dropped. Guarded by [lock]. */
    private val askedOn = HashMap<String, Ask>()

    private class Ask(val connection: DaemonConnection)

    /** Machine and session ids archived this sign-in. Guarded by [lock]. */
    private val hidden = HashSet<Pair<String, String>>()

    /** The query and machines of the search shown now, so coming back to the screen does not ask again. */
    private var asked: Pair<String, Set<String>?>? = null

    /** [machineIds] limits the search to those machines; null searches every ready one. Main thread. */
    fun search(query: String, machineIds: Set<String>? = null) {
        val text = query.trim()
        if (text.isEmpty()) {
            clear()
            return
        }
        if (_state.value != SearchState.Idle && asked == (text to machineIds)) return
        start(text, machineIds)
    }

    /** Asks every machine again for the query shown now. Main thread. */
    fun retry() {
        val (text, machineIds) = asked ?: return
        start(text, machineIds)
    }

    /** Clears the search each time [signedIn] is false, so one account's query and matches never reach the next. Collect on the main thread. */
    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {
        signedIn.collect {
            if (it) return@collect
            clear()
            synchronized(lock) { hidden.clear() }
        }
    }

    /** Shows [title] on the session's match now. Any thread. */
    fun renamed(machineId: String, sessionId: String, title: String) = synchronized(lock) {
        update { results -> results.copy(matches = results.matches.map { if (it.machineId == machineId && it.sessionId == sessionId) it.copy(title = title) else it }) }
    }

    /**
     * Drops the session's match and keeps it out of later answers, since `search_sessions` still
     * returns an archived session. A null [archivedAt] unarchives it. Any thread.
     */
    fun archived(machineId: String, sessionId: String, archivedAt: String?) = synchronized(lock) {
        val key = machineId to sessionId
        if (archivedAt == null) {
            hidden -= key
            return@synchronized
        }
        hidden += key
        update { results -> results.copy(matches = results.matches.filter { (it.machineId to it.sessionId) != key }) }
    }

    fun clear() {
        running?.cancel()
        asked = null
        synchronized(lock) {
            generation++
            askedOn.clear()
            _state.value = SearchState.Idle
        }
    }

    private fun start(text: String, machineIds: Set<String>?) {
        running?.cancel()
        asked = text to machineIds
        val mine = synchronized(lock) {
            askedOn.clear()
            _state.value = SearchState.Results(text)
            ++generation
        }
        // Undispatched, so the machines Ready now are marked searching before this returns.
        running = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val calls = HashMap<String, Job>()
            connections.collect { ready ->
                val lost = synchronized(lock) {
                    if (generation != mine) return@synchronized emptySet()
                    val lost = askedOn.keys - ready.keys
                    askedOn.keys.removeAll(lost)
                    update { it.copy(searching = it.searching - lost, failed = it.failed + (lost intersect it.searching)) }
                    lost
                }
                lost.forEach { calls.remove(it)?.cancel() }
                for ((machineId, connection) in ready) {
                    if (machineIds != null && machineId !in machineIds) continue
                    val ask = synchronized(lock) {
                        if (generation != mine || askedOn[machineId]?.connection === connection) return@synchronized null
                        update { it.copy(asked = it.asked + machineId, searching = it.searching + machineId) }
                        Ask(connection).also { askedOn[machineId] = it }
                    } ?: continue
                    calls.remove(machineId)?.cancel()
                    calls[machineId] = launch { land(machineId, ask, searchOne(machineId, connection, text)) }
                }
            }
        }
    }

    private fun land(machineId: String, ask: Ask, found: List<SearchMatch>?) = synchronized(lock) {
        if (askedOn[machineId] !== ask) return@synchronized
        update { results ->
            results.copy(
                matches = (results.matches.filter { it.machineId != machineId } + found.orEmpty().filter { (machineId to it.sessionId) !in hidden })
                    .sortedWith(compareByDescending<SearchMatch> { it.updatedAt ?: 0L }.thenBy { it.sessionId }),
                searching = results.searching - machineId,
                failed = if (found == null) results.failed + machineId else results.failed - machineId,
                capped = if (found != null && found.size >= LIMIT_SESSIONS) results.capped + machineId else results.capped - machineId,
            )
        }
    }

    private inline fun update(transform: (SearchState.Results) -> SearchState.Results) {
        val current = _state.value as? SearchState.Results ?: return
        _state.value = transform(current)
    }

    private suspend fun searchOne(machineId: String, connection: DaemonConnection, text: String): List<SearchMatch>? = try {
        val params = SearchSessionsParams(text, limitSessions = LIMIT_SESSIONS, limitHitsPerSession = 1, contextChars = CONTEXT_CHARS)
        val started = System.nanoTime()
        connection.call(DaemonMethods.SearchSessions, params, timeout).sessions.map { session ->
            SearchMatch(
                machineId = machineId,
                sessionId = session.sessionId,
                title = session.title?.takeIf { it.isNotBlank() },
                updatedAt = session.updatedAt?.toLong(),
                snippet = session.hits.firstNotNullOfOrNull { hit -> hit.snippets.firstOrNull { it.isNotBlank() } }?.replace(MARK, "")?.trim(),
            )
        }.also { found ->
            debug.record(Category.Sessions, "search_sessions ok", machine = machineId, data = buildJsonObject {
                put("sessions", found.size)
                put("ms", (System.nanoTime() - started) / 1_000_000)
            })
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        debug.record(Category.Sessions, "search_sessions failed", data = buildJsonObject { put("message", e.message ?: e.javaClass.simpleName) }, error = e)
        null
    }

    companion object {
        /** A cold search took 7.9 s on one machine, so this doubles the usual 30 s call timeout for room to spare. */
        val SEARCH_TIMEOUT = 60.seconds
        const val LIMIT_SESSIONS = 50
        const val CONTEXT_CHARS = 80
        private val MARK = Regex("</?mark>")
    }
}
