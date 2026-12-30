package dev.parthd.android.sessions

import dev.parthd.android.Fenced
import dev.parthd.android.FencedJob
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.machines.Machine
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.SearchSessionsParams
import dev.parthd.protocol.SearchSessionsResult
import dev.parthd.protocol.SessionHost
import dev.parthd.protocol.SessionSearchResult
import dev.parthd.protocol.callOutcome
import dev.parthd.protocol.codePointSafeStart
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
import dev.parthd.protocol.runRpcOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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

/** One session a search matched, with its first snippet and hit count. */
data class SearchMatch(
    val machineId: MachineId,
    val sessionId: String,
    val title: String?,
    /** Unix epoch milliseconds. */
    val updatedAt: Long?,
    val snippet: Snippet?,
    /** Exact occurrence count for this session when supplied by the backend, else null. */
    val matchCount: Int? = null,
) {
    val key: SessionKey get() = SessionKey(machineId, sessionId)
}

/** A hit's text as one plain line, with the spans the daemon marked as matching the query. */
data class Snippet(val text: String, val marks: List<IntRange>)

internal fun snippetOf(raw: String): Snippet {
    val joined = raw.lines().filterNot { TABLE_RULE.matches(it) }.joinToString(" ") { it.replace(LINE_MARKER, "") }
    val text = StringBuilder()
    val marks = mutableListOf<IntRange>()
    var markStart = 0
    SNIPPET_TOKEN.findAll(joined).forEach { token ->
        when {
            token.value == "<mark>" -> markStart = text.length
            token.value == "</mark>" -> {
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
    val rawCut = plain.lastIndexOf(' ', first - SNIPPET_LEAD).let { if (it < 0) first - SNIPPET_LEAD else it + 1 }
    val cut = plain.codePointSafeStart(rawCut)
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
        val asked: Set<MachineId> = emptySet(),
        val searching: Set<MachineId> = emptySet(),
        val failed: Set<MachineId> = emptySet(),
        /** Answered [SessionSearch.LIMIT_SESSIONS] sessions, so more may match. */
        val capped: Set<MachineId> = emptySet(),
        /** Covered by a hosted answer of [SessionSearch.HOSTED_LIMIT] sessions, which can leave out their older matches. */
        val cloudCapped: Set<MachineId> = emptySet(),
        /** Shown from the hosted answer, since they have no Ready connection. */
        val onCloud: Set<MachineId> = emptySet(),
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
    private val connections: StateFlow<Map<MachineId, ReadyStretch>>,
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

        class Answered(val found: List<Pair<HostedMatch, SessionHost>>, val capped: Boolean) : Cloud
    }

    private data class HostedMatch(
        val sessionId: String,
        val title: String?,
        val updatedAt: Long?,
        val snippet: Snippet?,
    ) {
        fun on(machineId: MachineId, title: String? = this.title): SearchMatch = SearchMatch(
            machineId = machineId,
            sessionId = sessionId,
            title = title,
            updatedAt = updatedAt,
            snippet = snippet,
        )
    }

    private data class AskedQuery(val text: String, val machineIds: Set<MachineId>?)

    private data class SearchCore(
        val state: SearchState = SearchState.Idle,
        val askedOn: Map<MachineId, ReadyStretch> = emptyMap(),
        val cloud: Cloud = Cloud.Off,
        val closed: Boolean = false,
        /** The query and machines of the search shown now, so coming back to the screen does not ask again. */
        val asked: AskedQuery? = null,
        /** A session never moves to another host, so each is looked up once. */
        val hosts: Map<String, SessionHost> = emptyMap(),
        /**
         * Titles renamed this sign-in, laid over hosted answers until one shows
         * the new title, since the cloud index lags a rename.
         */
        val titles: Map<SessionKey, String> = emptyMap(),
        /** Sessions archived while the current connection stretch was active. */
        val hidden: Set<SessionKey> = emptySet(),
        /** Latest ReadyStretch observed per machine, so reconnects clear stale hidden entries. */
        val seenStretches: Map<MachineId, ReadyStretch> = emptyMap(),
    )

    private val holder: Fenced<SearchCore> = Fenced(SearchCore(seenStretches = connections.value))
    val state: StateFlow<SearchState> = holder.live { it.state }

    private val running = FencedJob()
    private val connectionsJob: Job

    init {
        connectionsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connections.collect(::reconcileConnections)
        }
    }

    /** [machineIds] limits the search to those machines; null searches every one. Main thread. */
    fun search(query: String, machineIds: Set<MachineId>? = null) {
        val current = holder.value
        if (current.closed) return
        val text = query.trim()
        if (text.isEmpty()) {
            clear()
            return
        }
        if (current.state != SearchState.Idle && current.asked == AskedQuery(text, machineIds)) return
        start(text, machineIds)
    }

    /** Asks every machine again for the query shown now. Main thread. */
    fun retry() {
        val current = holder.value
        if (current.closed) return
        val asked = current.asked ?: return
        start(asked.text, asked.machineIds)
    }

    fun close() {
        connectionsJob.cancel()
        holder.invalidate {
            SearchCore(state = SearchState.Idle, closed = true)
        }
        running.cancelStale()
    }

    /** Shows [title] on the session's match now, and later when its machine shows the hosted answer again. Any thread. */
    fun renamed(key: SessionKey, title: String) {
        holder.updateIf({ !it.closed }) { core ->
            core.copy(titles = core.titles + (key to title)).updateResults { results ->
                results.copy(matches = results.matches.map { if (it.key == key) it.copy(title = title) else it })
            }
        }
    }

    /**
     * Drops the session's match and keeps it out of later answers, since `search_sessions` still
     * returns an archived session. A null [archivedAt] unarchives it. Any thread.
     */
    fun archived(key: SessionKey, archivedAt: String?) {
        holder.updateIf({ !it.closed }) { core ->
            if (archivedAt == null) {
                core.copy(hidden = core.hidden - key)
            } else {
                core.copy(hidden = core.hidden + key).updateResults { results ->
                    results.copy(matches = results.matches.filter { it.key != key })
                }
            }
        }
    }

    fun clear() {
        holder.invalidate { core ->
            core.copy(state = SearchState.Idle, askedOn = emptyMap(), cloud = Cloud.Off, asked = null)
        }
        running.cancelStale()
    }

    private fun start(text: String, machineIds: Set<MachineId>?) {
        val searchTicket = holder.beginIf({ !it.closed }) { core ->
            core.copy(
                state = SearchState.Results(text),
                askedOn = emptyMap(),
                cloud = Cloud.Off,
                asked = AskedQuery(text, machineIds),
            )
        } ?: return
        running.cancelStale()
        if (!searchTicket.isCurrent) return
        // Undispatched, so the machines in scope now are marked searching before this returns.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val calls = HashMap<MachineId, Job>()
            fun step(ready: Map<MachineId, ReadyStretch>, listed: List<Machine>) {
                reconcileConnections(ready)
                val lost = holder.value.askedOn.keys - ready.keys
                if (lost.isNotEmpty()) {
                    var dropped = emptySet<MachineId>()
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
                if (coverByCloud(searchTicket, text, machineIds, ready, listed)) launch { landCloud(searchTicket, askCloud(searchTicket, text)) }
            }
            step(connections.value, machines.value)
            combine(connections, machines, ::Pair).collect { (ready, listed) -> step(ready, listed) }
        }
        running.install(searchTicket, job)
    }

    private fun land(machineId: MachineId, machineTicket: Fenced.Ticket<SearchCore>, found: List<SearchMatch>?) {
        machineTicket.commit { core ->
            val filtered = found.orEmpty().filter { SessionKey(machineId, it.sessionId) !in core.hidden }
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

    private fun coverByCloud(searchTicket: Fenced.Ticket<SearchCore>, text: String, machineIds: Set<MachineId>?, ready: Map<MachineId, ReadyStretch>, listed: List<Machine>): Boolean {
        if (hosted == null || text.length < MIN_HOSTED_QUERY) return false
        var startCloud = false
        searchTicket.commit { core ->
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

    private fun landCloud(searchTicket: Fenced.Ticket<SearchCore>, answer: Cloud) {
        searchTicket.commit { core ->
            val listed = machines.value
            val currentOnCloud = (core.state as? SearchState.Results)?.onCloud.orEmpty()
            var next = core.copy(cloud = answer)
            for (id in currentOnCloud) {
                next = applyCloud(next, id, listed)
            }
            next
        }
    }

    private fun applyCloud(core: SearchCore, machineId: MachineId, listed: List<Machine>): SearchCore = when (val answer = core.cloud) {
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
            var nextTitles = core.titles
            val found = answer.found
                .filter { (_, host) -> placed(host, listed) == machineId }
                .map { (match, _) ->
                    val key = SessionKey(machineId, match.sessionId)
                    val renamed = nextTitles[key]
                    if (renamed == match.title) nextTitles = nextTitles - key
                    match.on(machineId, title = renamed ?: match.title)
                }
                .filter { it.key !in core.hidden }
            core.copy(titles = nextTitles).updateResults {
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

    private fun reconcileConnections(ready: Map<MachineId, ReadyStretch>) {
        holder.updateIf({ !it.closed }) { core ->
            var nextSeen = core.seenStretches
            var reconnected: MutableSet<MachineId>? = null
            for ((machineId, stretch) in ready) {
                val prev = nextSeen[machineId]
                if (prev !== stretch) {
                    nextSeen = nextSeen + (machineId to stretch)
                    if (prev != null) {
                        if (reconnected == null) reconnected = mutableSetOf()
                        reconnected += machineId
                    }
                }
            }
            if (nextSeen === core.seenStretches) {
                core
            } else {
                val nextHidden = if (reconnected == null) {
                    core.hidden
                } else {
                    core.hidden.filterNotTo(mutableSetOf()) { it.machineId in reconnected }
                }
                core.copy(seenStretches = nextSeen, hidden = nextHidden)
            }
        }
    }

    private inline fun SearchCore.updateResults(transform: (SearchState.Results) -> SearchState.Results): SearchCore {
        val current = state as? SearchState.Results ?: return this
        return copy(state = transform(current))
    }

    private fun placed(host: SessionHost, listed: List<Machine>): MachineId? {
        return listed.firstOrNull { it.id.value == host.computerId }?.id ?: host.hostId?.let { id -> listed.firstOrNull { it.hostId == id }?.id }
    }

    private fun replaced(matches: List<SearchMatch>, machineId: MachineId, found: List<SearchMatch>): List<SearchMatch> =
        (matches.filter { it.machineId != machineId } + found).sortedWith(compareByDescending<SearchMatch> { it.updatedAt ?: 0L }.thenBy { it.sessionId })

    private suspend fun searchOne(machineId: MachineId, stretch: ReadyStretch, text: String): List<SearchMatch>? {
        val params = SearchSessionsParams(text, limitSessions = LIMIT_SESSIONS, limitHitsPerSession = LIMIT_HITS_PER_SESSION, contextChars = CONTEXT_CHARS)
        val started = System.nanoTime()
        return when (val outcome = stretch.callOutcome(DaemonMethods.SearchSessions, params, timeout)) {
            is RpcOutcome.Ok -> outcome.value.sessions.map { match(machineId, it) }.also { found ->
                debug.record(Category.Sessions, "search_sessions ok", machine = machineId.value, data = buildJsonObject {
                    put("sessions", found.size)
                    put("ms", (System.nanoTime() - started) / 1_000_000)
                })
            }
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                debug.record(
                    Category.Sessions,
                    "search_sessions failed",
                    data = buildJsonObject { put("message", outcome.describeFailure()) },
                    error = outcome.causeOrNull(),
                )
                null
            }
        }
    }

    /**
     * The hosted answer names no machine, so each match's host is looked up. A lookup that fails or
     * runs past [lookupTimeout] drops its session, and the answer fails only when every lookup does.
     */
    private suspend fun askCloud(searchTicket: Fenced.Ticket<SearchCore>, text: String): Cloud {
        val hosted = hosted ?: return Cloud.Failed
        val started = System.nanoTime()
        val sessions = when (val outcome = runRpcOutcome { withTimeout(timeout) { hosted.search(text, HOSTED_LIMIT).sessions } }) {
            is RpcOutcome.Ok -> outcome.value
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                val timedOut = outcome is RpcOutcome.Transient && outcome.cause is TimeoutCancellationException
                debug.record(
                    Category.Sessions,
                    "hosted search failed",
                    data = buildJsonObject { put("message", if (timedOut) "timed out" else outcome.describeFailure()) },
                    error = outcome.causeOrNull(),
                )
                return Cloud.Failed
            }
        }
        val found = coroutineScope {
            sessions.map { session -> async { withTimeoutOrNull(lookupTimeout) { hostOf(searchTicket, hosted, session.sessionId) }?.let { hostedMatch(session) to it } } }.awaitAll()
        }.filterNotNull()
        if (sessions.isNotEmpty() && found.isEmpty()) {
            debug.record(Category.Sessions, "hosted search failed", data = buildJsonObject { put("message", "Every host lookup failed.") })
            return Cloud.Failed
        }
        return Cloud.Answered(found, capped = sessions.size >= HOSTED_LIMIT).also { answer ->
            debug.record(Category.Sessions, "hosted search ok", data = buildJsonObject {
                put("sessions", answer.found.size)
                put("ms", (System.nanoTime() - started) / 1_000_000)
            })
        }
    }

    private suspend fun hostOf(searchTicket: Fenced.Ticket<SearchCore>, hosted: HostedSessionSearch, sessionId: String): SessionHost? {
        val current = holder.value
        if (current.closed || !searchTicket.isCurrent) return null
        current.hosts[sessionId]?.let { return it }
        return when (val outcome = runRpcOutcome { hosted.hostOf(sessionId) }) {
            is RpcOutcome.Ok -> outcome.value.also { host ->
                searchTicket.commit { core -> if (core.closed) core else core.copy(hosts = core.hosts + (sessionId to host)) }
            }
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                debug.record(
                    Category.Sessions,
                    "hosted lookup failed",
                    data = buildJsonObject { put("message", outcome.describeFailure()) },
                    error = outcome.causeOrNull(),
                )
                null
            }
        }
    }

    private fun hostedMatch(session: SessionSearchResult): HostedMatch = HostedMatch(
        sessionId = session.sessionId,
        title = session.title?.value,
        updatedAt = session.updatedAt,
        snippet = session.hits
            .asSequence()
            .filter { it.kind == MESSAGE_TEXT && it.messageRole in SPOKEN }
            .flatMap { it.snippets.asSequence() }
            .firstOrNull { it.isNotBlank() }
            ?.let(::snippetOf),
    )

    private fun match(machineId: MachineId, session: SessionSearchResult): SearchMatch = hostedMatch(session).on(machineId)

    companion object {
        /** A hit in what the user or the droid wrote. `tool_use` and `tool_result` hits hold escaped JSON and raw tool output. */
        private const val MESSAGE_TEXT = "message_text"
        private val SPOKEN = setOf("user", "assistant")

        /** A cold search took 7.9 s on one machine, so this doubles the usual 30 s call timeout for room to spare. */
        val SEARCH_TIMEOUT = 60.seconds
        const val LIMIT_SESSIONS = 50
        const val LIMIT_HITS_PER_SESSION = 10
        const val CONTEXT_CHARS = 80

        /** The most the hosted search answers. */
        const val HOSTED_LIMIT = 100

        /** 94 lookups took 14.3 s at OkHttp's five per host, and 2 of 100 hung past 60 s. */
        val LOOKUP_TIMEOUT = 30.seconds

        /** Desktop's minimum for its cloud search; the API answers 400 below it. */
        const val MIN_HOSTED_QUERY = 3
    }
}
