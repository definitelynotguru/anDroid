package dev.parthd.android.sessions

import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.SearchSessionsParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
 * Full-text search across the ready machines, one `daemon.search_sessions` each, at once. A new
 * query cancels the one still running. Newest match first.
 */
class SessionSearch(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, DaemonConnection>>,
    private val debug: DebugLog = DebugLog.None,
    private val timeout: Duration = SEARCH_TIMEOUT,
) {
    private val _state = MutableStateFlow<SearchState>(SearchState.Idle)
    val state: StateFlow<SearchState> = _state.asStateFlow()

    private var running: Job? = null
    private val lock = Any()

    /** Counts the searches started. An answer lands only while its search is the latest one. Guarded by [lock]. */
    private var generation = 0L

    /** The query and machines of the search shown now, so coming back to the screen does not ask again. */
    private var asked: Pair<String, Set<String>?>? = null

    /** [machineIds] limits the search to those machines; null searches every ready one. Main thread. */
    fun search(query: String, machineIds: Set<String>? = null) {
        val text = query.trim()
        if (_state.value != SearchState.Idle && asked == (text to machineIds)) return
        running?.cancel()
        if (text.isEmpty()) {
            clear()
            return
        }
        asked = text to machineIds
        val mine = synchronized(lock) {
            _state.value = SearchState.Results(text, searching = connections.value.keys)
            ++generation
        }
        running = scope.launch {
            val targets = connections.value.filterKeys { machineIds == null || it in machineIds }
            val answers = targets.map { (machineId, connection) -> async { machineId to searchOne(machineId, connection, text) } }.awaitAll()
            val matches = answers.flatMap { (_, found) -> found.orEmpty() }
                .sortedWith(compareByDescending<SearchMatch> { it.updatedAt ?: 0L }.thenBy { it.sessionId })
            val done = SearchState.Results(text, matches, targets.keys, emptySet(), answers.filter { it.second == null }.mapTo(HashSet()) { it.first })
            // A cancel cannot stop an answer that is already past awaitAll, so the newer query is checked here.
            synchronized(lock) { if (generation == mine) _state.value = done }
        }
    }

    fun retry() {}

    fun clear() {
        running?.cancel()
        asked = null
        synchronized(lock) {
            generation++
            _state.value = SearchState.Idle
        }
    }

    private suspend fun searchOne(machineId: String, connection: DaemonConnection, text: String): List<SearchMatch>? = try {
        val params = SearchSessionsParams(text, limitSessions = LIMIT_SESSIONS, limitHitsPerSession = 1, contextChars = CONTEXT_CHARS)
        connection.call(DaemonMethods.SearchSessions, params, timeout).sessions.map { session ->
            SearchMatch(
                machineId = machineId,
                sessionId = session.sessionId,
                title = session.title?.takeIf { it.isNotBlank() },
                updatedAt = session.updatedAt,
                snippet = session.hits.firstNotNullOfOrNull { hit -> hit.snippets.firstOrNull { it.isNotBlank() } }?.trim(),
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        debug.record(Category.Sessions, "search_sessions failed", data = buildJsonObject { put("message", e.message ?: e.javaClass.simpleName) }, error = e)
        null
    }

    companion object {
        /** A cold search took 7.9 s on one machine, so the usual 30 s is kept with room to spare. */
        val SEARCH_TIMEOUT = 60.seconds
        const val LIMIT_SESSIONS = 50
        const val CONTEXT_CHARS = 80
    }
}
