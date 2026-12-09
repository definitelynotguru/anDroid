package dev.parthd.android.sessions

import dev.parthd.android.Fenced
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.machines.Machine
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.SearchSessionsParams
import dev.parthd.protocol.SearchSessionsResult
import dev.parthd.protocol.SessionHost
import dev.parthd.protocol.SessionSearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** One session a search matched, with its first snippet. */
data class SearchMatch(
    val machineId: String,
    val sessionId: String,
    val title: String?,
    /** Unix epoch milliseconds. */
    val updatedAt: Long?,
    val snippet: Snippet?,
)

/** A hit's text as one plain line, with the spans the daemon marked as matching the query. */
data class Snippet(val text: String, val marks: List<IntRange>)

/**
 * Reads a daemon snippet, whose matched words sit in `<mark>` tags inside raw markdown, as plain words on one line.
 * The text before the first match is cut to a short lead, so the match shows within the two lines a row gives it.
 */
internal fun snippetOf(raw: String): Snippet {
    val joined = raw.lines().filterNot { TABLE_RULE.matches(it) }.joinToString(" ") { it.replace(LINE_MARKER, "") }
    val text = StringBuilder()
    val marks = mutableListOf<IntRange>()
    var markStart = 0
    SNIPPET_TOKEN.findAll(joined).forEach { token ->
        when {
            token.value == "<mark>" -> markStart = text.length
            token.value == "</mark>" -> {
                // A match can end in a space, which the text loses when it is trimmed.
                val end = text.trimEnd().length
                if (end > markStart) marks += markStart until end
            }
            token.value.isBlank() || token.value == "|" -> if (text.isNotEmpty() && text.last() != ' ') text.append(' ')
            token.value in MARKDOWN -> Unit
            else -> text.append(token.value)
        }
    }
    val plain = text.trimEnd().toString()
    val first = marks.firstOrNull()?.first ?: return Snippet(plain, marks)
    if (first <= SNIPPET_LEAD) return Snippet(plain, marks)
    val cut = plain.lastIndexOf(' ', first - SNIPPET_LEAD).let { if (it < 0) first - SNIPPET_LEAD else it + 1 }
    val shift = 1 - cut
    return Snippet("…" + plain.substring(cut), marks.map { (it.first + shift)..(it.last + shift) })
}

private const val SNIPPET_LEAD = 24
private val TABLE_RULE = Regex("""^\s*\|?[\s:|-]*-[\s:|-]*$""")
private val LINE_MARKER = Regex("""^\s*(#+|>+|[*+-])\s+""")
private val SNIPPET_TOKEN = Regex("""</?mark>|\*\*|[*`|]|\s+|[^<*`|\s]+|<""")
private val MARKDOWN = setOf("**", "*", "`")

/** Factory's hosted search, for the machines with no Ready connection. */
interface HostedSessionSearch {
    suspend fun search(query: String, limit: Int): SearchSessionsResult

    suspend fun hostOf(sessionId: String): SessionHost
}

/** [HostedSessionSearch] through the REST API with the signed-in credential. */
class RestHostedSearch(
    private val credentials: CredentialSource,
    client: OkHttpClient,
    private val baseUrl: String = "https://api.factory.ai",
) : HostedSessionSearch {
    // OkHttp's 10 s default read timeout cut off a 13 s hosted search; SessionSearch's own timeout still bounds each call.
    private val client = client.newBuilder().readTimeout(SessionSearch.SEARCH_TIMEOUT.toJavaDuration()).build()

    private suspend fun rest(): FactoryRest = FactoryRest(credentials.freshCredential(forceRefresh = false)?.bearer ?: throw IOException("Not signed in."), client, baseUrl)

    override suspend fun search(query: String, limit: Int): SearchSessionsResult = rest().searchSessions(query, limit)

    override suspend fun hostOf(sessionId: String): SessionHost = rest().getSessionHost(sessionId)
}

sealed interface SearchState {
    data object Idle : SearchState

    /** Machine ids throughout. [asked] is empty when no machine was in scope. */
    data class Results(
        val query: String,
        val matches: List<SearchMatch> = emptyList(),
        val asked: Set<String> = emptySet(),
        val searching: Set<String> = emptySet(),
        val failed: Set<String> = emptySet(),
        /** Answered [SessionSearch.LIMIT_SESSIONS] sessions, so more may match. */
        val capped: Set<String> = emptySet(),
        /** Covered by a hosted answer of [SessionSearch.HOSTED_LIMIT] sessions, which can leave out their older matches. */
        val cloudCapped: Set<String> = emptySet(),
        /** Shown from the hosted answer, since they have no Ready connection. */
        val onCloud: Set<String> = emptySet(),
    ) : SearchState
}

/**
 * Full-text search across the machines, at once. A Ready machine is asked with one
 * `daemon.search_sessions`, and every listed machine without a Ready connection shares one
 * [hosted] search. Each machine's matches land as it answers, newest first. While a query is
 * shown, a machine that becomes Ready or reconnects is searched on its daemon, and one that
 * stops being Ready shows the hosted matches. A new query cancels the one still running.
 */
class SessionSearch(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, ReadyStretch>>,
    private val debug: DebugLog = DebugLog.None,
    private val timeout: Duration = SEARCH_TIMEOUT,
    private val machines: StateFlow<List<Machine>> = MutableStateFlow(emptyList()),
    private val hosted: HostedSessionSearch? = null,
    private val lookupTimeout: Duration = LOOKUP_TIMEOUT,
) {
    private sealed interface Cloud {
        data object Off : Cloud

        data object Asking : Cloud

        data object Failed : Cloud

        class Answered(val found: List<Pair<SearchMatch, SessionHost>>, val capped: Boolean) : Cloud
    }

    private data class SearchCore(
        val state: SearchState = SearchState.Idle,
        val askedOn: Map<String, ReadyStretch> = emptyMap(),
        val cloud: Cloud = Cloud.Off,
        val closed: Boolean = false,
        val ticket: Fenced.Ticket? = null,
    )

    private val _state = MutableStateFlow<SearchState>(SearchState.Idle)
    val state: StateFlow<SearchState> = _state.asStateFlow()

    private val holder: Fenced<SearchCore> = Fenced(SearchCore()) { _state.update { holder.value.state } }

    private var running: Job? = null
    private val overlayLock = Any()

    /** A session never moves to another host, so each is looked up once. Guarded by [overlayLock]. */
    private val hosts = HashMap<String, SessionHost>()

    /**
     * Titles renamed this sign-in, by machine and session id, laid over hosted answers until one shows
     * the new title, since the cloud index lags a rename. Guarded by [overlayLock].
     */
    private val titles = HashMap<Pair<String, String>, String>()

    /** Machine and session ids archived this sign-in. Guarded by [overlayLock]. */
    private val hidden = HashSet<Pair<String, String>>()

    /** The query and machines of the search shown now, so coming back to the screen does not ask again. */
    private var asked: Pair<String, Set<String>?>? = null

    /** [machineIds] limits the search to those machines; null searches every one. Main thread. */
    fun search(query: String, machineIds: Set<String>? = null) {
        if (holder.value.closed) return
        val text = query.trim()
        if (text.isEmpty()) {
            clear()
            return
        }
        if (holder.value.state != SearchState.Idle && asked == (text to machineIds)) return
        start(text, machineIds)
    }

    /** Asks every machine again for the query shown now. Main thread. */
    fun retry() {
        if (holder.value.closed) return
        val (text, machineIds) = asked ?: return
        start(text, machineIds)
    }

    fun close() {
        val active = synchronized(overlayLock) {
            asked = null
            hidden.clear()
            hosts.clear()
            titles.clear()
            running.also { running = null }
        }
        holder.invalidate {
            SearchCore(state = SearchState.Idle, closed = true)
        }
        active?.cancel()
    }

    /** Shows [title] on the session's match now, and later when its machine shows the hosted answer again. Any thread. */
    fun renamed(machineId: String, sessionId: String, title: String) {
        synchronized(overlayLock) { titles[machineId to sessionId] = title }
        val ticket = holder.value.ticket ?: return
        holder.commit(ticket) { core ->
            core.updateResults { results ->
                results.copy(matches = results.matches.map { if (it.machineId == machineId && it.sessionId == sessionId) it.copy(title = title) else it })
            }
        }
    }

    /**
     * Drops the session's match and keeps it out of later answers, since `search_sessions` still
     * returns an archived session. A null [archivedAt] unarchives it. Any thread.
     */
    fun archived(machineId: String, sessionId: String, archivedAt: String?) {
        val key = machineId to sessionId
        synchronized(overlayLock) {
            if (archivedAt == null) {
                hidden -= key
                return
            }
            hidden += key
        }
        val ticket = holder.value.ticket ?: return
        holder.commit(ticket) { core ->
            core.updateResults { results ->
                results.copy(matches = results.matches.filter { (it.machineId to it.sessionId) != key })
            }
        }
    }

    fun clear() {
        val active = synchronized(overlayLock) {
            asked = null
            running.also { running = null }
        }
        holder.invalidate { core ->
            core.copy(state = SearchState.Idle, askedOn = emptyMap(), cloud = Cloud.Off, ticket = null)
        }
        active?.cancel()
    }

    private fun start(text: String, machineIds: Set<String>?) {
        val previous = synchronized(overlayLock) {
            asked = text to machineIds
            running.also { running = null }
        }
        previous?.cancel()
        val searchTicket = holder.beginIfWithTicket({ !it.closed }) { core, ticket ->
            core.copy(state = SearchState.Results(text), askedOn = emptyMap(), cloud = Cloud.Off, ticket = ticket)
        } ?: return
        // Undispatched, so the machines in scope now are marked searching before this returns.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val calls = HashMap<String, Job>()
            fun step(ready: Map<String, ReadyStretch>, listed: List<Machine>) {
                val lost = holder.value.askedOn.keys - ready.keys
                if (lost.isNotEmpty()) {
                    var dropped = emptySet<String>()
                    holder.invalidateKeys(searchTicket, lost) { core ->
                        dropped = core.askedOn.keys - ready.keys
                        if (dropped.isEmpty()) {
                            core
                        } else {
                            core.copy(askedOn = core.askedOn - dropped).updateResults {
                                it.copy(searching = it.searching - dropped, failed = it.failed + (dropped intersect it.searching))
                            }
                        }
                    }
                    dropped.forEach { calls.remove(it)?.cancel() }
                }
                for ((machineId, stretch) in ready) {
                    if (machineIds != null && machineId !in machineIds) continue
                    val machineTicket = holder.beginKeyIf(
                        parent = searchTicket,
                        key = machineId,
                        predicate = { it.askedOn[machineId] !== stretch },
                    ) { core ->
                        core.copy(askedOn = core.askedOn + (machineId to stretch)).updateResults {
                            it.copy(asked = it.asked + machineId, searching = it.searching + machineId, onCloud = it.onCloud - machineId)
                        }
                    } ?: continue
                    calls.remove(machineId)?.cancel()
                    calls[machineId] = launch { land(machineId, machineTicket, searchOne(machineId, stretch, text)) }
                }
                if (coverByCloud(searchTicket, text, machineIds, ready, listed)) launch { landCloud(searchTicket, askCloud(text)) }
            }
            step(connections.value, machines.value)
            combine(connections, machines, ::Pair).collect { (ready, listed) -> step(ready, listed) }
        }
        val keep = synchronized(overlayLock) {
            if (holder.isCurrent(searchTicket)) {
                running = job
                true
            } else {
                false
            }
        }
        if (!keep) job.cancel()
    }

    private fun land(machineId: String, machineTicket: Fenced.Ticket, found: List<SearchMatch>?) {
        holder.commit(machineTicket) { core ->
            val filtered = synchronized(overlayLock) {
                found.orEmpty().filter { (machineId to it.sessionId) !in hidden }
            }
            core.updateResults { results ->
                results.copy(
                    matches = replaced(results.matches, machineId, filtered),
                    searching = results.searching - machineId,
                    failed = if (found == null) results.failed + machineId else results.failed - machineId,
                    capped = if (found != null && found.size >= LIMIT_SESSIONS) results.capped + machineId else results.capped - machineId,
                    cloudCapped = results.cloudCapped - machineId,
                )
            }
        }
    }

    /** Hands the listed machines in scope that have no Ready connection to [cloud]. True when the hosted search should start now. */
    private fun coverByCloud(searchTicket: Fenced.Ticket, text: String, machineIds: Set<String>?, ready: Map<String, ReadyStretch>, listed: List<Machine>): Boolean {
        if (hosted == null || text.length < MIN_HOSTED_QUERY) return false
        var startCloud = false
        holder.commit(searchTicket) { core ->
            val currentOnCloud = (core.state as? SearchState.Results)?.onCloud.orEmpty()
            val uncovered = listed.map { it.id }.filter { it !in ready && it !in core.askedOn && it !in currentOnCloud && (machineIds == null || it in machineIds) }
            if (uncovered.isEmpty()) return@commit core
            val first = core.cloud == Cloud.Off
            startCloud = first
            val nextCloud = if (first) Cloud.Asking else core.cloud
            var next = core.copy(cloud = nextCloud).updateResults { it.copy(onCloud = it.onCloud + uncovered) }
            for (id in uncovered) {
                next = applyCloud(next, id, listed)
            }
            next
        }
        return startCloud
    }

    private fun landCloud(searchTicket: Fenced.Ticket, answer: Cloud) {
        holder.commit(searchTicket) { core ->
            val listed = machines.value
            val currentOnCloud = (core.state as? SearchState.Results)?.onCloud.orEmpty()
            var next = core.copy(cloud = answer)
            for (id in currentOnCloud) {
                next = applyCloud(next, id, listed)
            }
            next
        }
    }

    /** Shows [core.cloud]'s state as [machineId]'s. */
    private fun applyCloud(core: SearchCore, machineId: String, listed: List<Machine>): SearchCore = when (val answer = core.cloud) {
        Cloud.Off -> core
        Cloud.Asking -> core.updateResults {
            it.copy(
                asked = it.asked + machineId,
                searching = it.searching + machineId,
                failed = it.failed - machineId,
                capped = it.capped - machineId,
                cloudCapped = it.cloudCapped - machineId,
            )
        }
        Cloud.Failed -> core.updateResults {
            it.copy(
                asked = it.asked + machineId,
                searching = it.searching - machineId,
                failed = it.failed + machineId,
                capped = it.capped - machineId,
                cloudCapped = it.cloudCapped - machineId,
            )
        }
        is Cloud.Answered -> {
            val found = synchronized(overlayLock) {
                answer.found
                    .filter { (_, host) -> placed(host, listed) == machineId }
                    .map { (match, _) ->
                        val key = machineId to match.sessionId
                        val renamed = titles[key]
                        if (renamed == match.title) titles -= key
                        match.copy(machineId = machineId, title = renamed ?: match.title)
                    }
                    .filter { (machineId to it.sessionId) !in hidden }
            }
            core.updateResults {
                it.copy(
                    matches = replaced(it.matches, machineId, found),
                    asked = it.asked + machineId,
                    searching = it.searching - machineId,
                    failed = it.failed - machineId,
                    capped = it.capped - machineId,
                    cloudCapped = if (answer.capped) it.cloudCapped + machineId else it.cloudCapped - machineId,
                )
            }
        }
    }

    private inline fun SearchCore.updateResults(transform: (SearchState.Results) -> SearchState.Results): SearchCore {
        val current = state as? SearchState.Results ?: return this
        return copy(state = transform(current))
    }

    /** The listed machine a session ran on: by its computer id, else by its host id. */
    private fun placed(host: SessionHost, listed: List<Machine>): String? =
        listed.firstOrNull { it.id == host.computerId }?.id ?: host.hostId?.let { id -> listed.firstOrNull { it.hostId == id }?.id }

    private fun replaced(matches: List<SearchMatch>, machineId: String, found: List<SearchMatch>): List<SearchMatch> =
        (matches.filter { it.machineId != machineId } + found).sortedWith(compareByDescending<SearchMatch> { it.updatedAt ?: 0L }.thenBy { it.sessionId })

    private suspend fun searchOne(machineId: String, stretch: ReadyStretch, text: String): List<SearchMatch>? = try {
        val params = SearchSessionsParams(text, limitSessions = LIMIT_SESSIONS, limitHitsPerSession = 1, contextChars = CONTEXT_CHARS)
        val started = System.nanoTime()
        stretch.call(DaemonMethods.SearchSessions, params, timeout).sessions.map { match(machineId, it) }.also { found ->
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

    /**
     * The hosted answer names no machine, so each match's host is looked up. A lookup that fails or
     * runs past [lookupTimeout] drops its session, and the answer fails only when every lookup does.
     */
    private suspend fun askCloud(text: String): Cloud {
        val hosted = hosted ?: return Cloud.Failed
        val started = System.nanoTime()
        return try {
            val sessions = withTimeout(timeout) { hosted.search(text, HOSTED_LIMIT).sessions }
            val found = coroutineScope {
                sessions.map { session -> async { withTimeoutOrNull(lookupTimeout) { hostOf(hosted, session.sessionId) }?.let { match("", session) to it } } }.awaitAll()
            }.filterNotNull()
            if (sessions.isNotEmpty() && found.isEmpty()) throw IOException("Every host lookup failed.")
            Cloud.Answered(found, capped = sessions.size >= HOSTED_LIMIT).also { answer ->
                debug.record(Category.Sessions, "hosted search ok", data = buildJsonObject {
                    put("sessions", answer.found.size)
                    put("ms", (System.nanoTime() - started) / 1_000_000)
                })
            }
        } catch (e: TimeoutCancellationException) {
            debug.record(Category.Sessions, "hosted search failed", data = buildJsonObject { put("message", "timed out") }, error = e)
            Cloud.Failed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug.record(Category.Sessions, "hosted search failed", data = buildJsonObject { put("message", e.message ?: e.javaClass.simpleName) }, error = e)
            Cloud.Failed
        }
    }

    private suspend fun hostOf(hosted: HostedSessionSearch, sessionId: String): SessionHost? = try {
        val cached = synchronized(overlayLock) { if (holder.value.closed) return null else hosts[sessionId] }
        cached ?: hosted.hostOf(sessionId).also { synchronized(overlayLock) { if (!holder.value.closed) hosts[sessionId] = it } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        debug.record(Category.Sessions, "hosted lookup failed", data = buildJsonObject { put("message", e.message ?: e.javaClass.simpleName) }, error = e)
        null
    }

    private fun match(machineId: String, session: SessionSearchResult) = SearchMatch(
        machineId = machineId,
        sessionId = session.sessionId,
        title = session.title?.takeIf { it.isNotBlank() },
        updatedAt = session.updatedAt?.toLong(),
        snippet = session.hits
            .filter { it.kind == MESSAGE_TEXT && it.messageRole in SPOKEN }
            .firstNotNullOfOrNull { hit -> hit.snippets.firstOrNull { it.isNotBlank() } }
            ?.let(::snippetOf),
    )

    companion object {
        /** A hit in what the user or the droid wrote. `tool_use` and `tool_result` hits hold escaped JSON and raw tool output. */
        private const val MESSAGE_TEXT = "message_text"
        private val SPOKEN = setOf("user", "assistant")

        /** A cold search took 7.9 s on one machine, so this doubles the usual 30 s call timeout for room to spare. */
        val SEARCH_TIMEOUT = 60.seconds
        const val LIMIT_SESSIONS = 50
        const val CONTEXT_CHARS = 80

        /** The most the hosted search answers. */
        const val HOSTED_LIMIT = 100

        /** 94 lookups took 14.3 s at OkHttp's five per host, and 2 of 100 hung past 60 s. */
        val LOOKUP_TIMEOUT = 30.seconds

        /** Desktop's minimum for its cloud search; the API answers 400 below it. */
        const val MIN_HOSTED_QUERY = 3
    }
}
