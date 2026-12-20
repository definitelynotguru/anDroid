package dev.parthd.android.chat.changes

import dev.parthd.android.Fenced
import dev.parthd.android.LatestQuery
import dev.parthd.android.Loadable
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
import dev.parthd.android.chat.diff.FileDiff
import dev.parthd.android.chat.diff.parseUnifiedDiff
import dev.parthd.android.dataOrNull
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.errorOrNull
import dev.parthd.android.isLoading
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethod
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.GetGitDiffParams
import dev.parthd.protocol.GitCommitParams
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.PullRequestLookup
import dev.parthd.protocol.PullRequestStatusResult
import dev.parthd.protocol.PullRequestSubject
import dev.parthd.protocol.ResolvePullRequestStatusesParams
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.runRpcOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicReference

/** Desktop's diff sources, in its selector order. */
enum class DiffScope { Uncommitted, Local, Committed, Branch }

data class ScopeChanges(val files: List<GitDiffFile>, val additions: Int, val deletions: Int, val diffs: List<FileDiff>)

sealed interface DiffContent {
    data class Available(
        val diff: GitDiff,
        /** Parsed once per fetch, off the main thread. Empty after a stats-only fetch. */
        val scopes: Map<DiffScope, ScopeChanges> = emptyMap(),
    ) : DiffContent

    /** `missing_session_cwd`, `not_git_repository`, `git_not_available`, or `unknown`. */
    data class Unavailable(
        val reason: String? = null,
        val message: String? = null,
    ) : DiffContent
}

data class ChangesState(
    val body: Loadable<DiffContent> = Loadable.Loading,
    val committing: Boolean = false,
    val commitError: String? = null,
) {
    val diff: GitDiff? get() = (body.dataOrNull as? DiffContent.Available)?.diff
    val scopes: Map<DiffScope, ScopeChanges> get() = (body.dataOrNull as? DiffContent.Available)?.scopes.orEmpty()
    val loading: Boolean get() = body.isLoading
    val unavailableReason: String? get() = (body.dataOrNull as? DiffContent.Unavailable)?.reason
    val error: String? get() = body.errorOrNull
    val unavailable: Boolean get() = body.dataOrNull is DiffContent.Unavailable
}

private data class CommitSlice(val committing: Boolean = false, val commitError: String? = null)

internal fun scopesOf(diff: GitDiff): Map<DiffScope, ScopeChanges> = mapOf(
    DiffScope.Uncommitted to ScopeChanges(diff.unstagedFiles, diff.unstagedTotalAdditions, diff.unstagedTotalDeletions, parseUnifiedDiff(diff.unstagedDiff)),
    DiffScope.Local to ScopeChanges(diff.localFiles, diff.localTotalAdditions, diff.localTotalDeletions, parseUnifiedDiff(diff.localDiff)),
    DiffScope.Committed to ScopeChanges(diff.committedFiles, diff.committedTotalAdditions, diff.committedTotalDeletions, parseUnifiedDiff(diff.committedDiff)),
    DiffScope.Branch to ScopeChanges(diff.files, diff.totalAdditions, diff.totalDeletions, parseUnifiedDiff(diff.diff)),
)

/** One session's working tree, from `daemon.get_git_diff`, plus the direct commit the Uncommitted view offers. */
class ChangesController(
    private val sessionId: String,
    private val connection: () -> DaemonConnection,
    private val scope: CoroutineScope,
    private val debug: DebugLog = DebugLog.None,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val fetch = LatestQuery<Loadable<DiffContent>>(scope, Loadable.Loading) { publish() }
    private val committing = AtomicReference(CommitSlice())

    private val _state = MutableStateFlow(ChangesState())
    val state: StateFlow<ChangesState> = _state.asStateFlow()

    // Visibility and the fetch it decides change together under this lock, so a refresh can never
    // decide on a hidden pane and then replace the full diff the pane fetched as it opened.
    private val lock = Any()
    private var visible = false

    /**
     * Desktop's reason for the next PR lookup to skip the daemon's cache, until a lookup answers. A [fresh] one asks at once.
     * One whose lookup failed is kept for the retry, which waits out the hold like any lookup the app makes on its own.
     */
    private data class Invalidation(val reason: String, val fresh: Boolean = true)

    @Volatile
    private var invalidation: Invalidation? = null

    /** When a lookup for this branch and remote last went unanswered, which holds the automatic ones after it. */
    private data class Unanswered(val branch: String?, val remote: String?, val at: Long)

    @Volatile
    private var unanswered: Unanswered? = null

    private fun publish() {
        _state.update {
            val c = committing.get()
            ChangesState(
                body = fetch.value,
                committing = c.committing,
                commitError = c.commitError,
            )
        }
    }

    private fun holding(diff: GitDiff) = unanswered?.let {
        it.branch == diff.branch && it.remote == diff.remoteUrl?.value && clock() < it.at + UNANSWERED_HOLD_MS
    } == true

    /** The pane fetches hunks as it opens; while it shows, every refresh fetches them. */
    fun show(shown: Boolean) = synchronized(lock) {
        val opened = shown && !visible
        visible = shown
        if (opened) start(statsOnly = false)
    }

    /**
     * A newer refresh replaces one in flight, so the last answer always wins. [statsOnly] asks for
     * counts alone and is ignored while the pane shows.
     */
    fun refresh(statsOnly: Boolean = false, manual: Boolean = false) = synchronized(lock) {
        if (manual) invalidation = Invalidation(MANUAL_REFRESH)
        start(statsOnly && !visible)
    }

    /**
     * The daemon keeps a PR answer for minutes, so a git action's turn, which may have opened a PR,
     * makes the next lookup skip that cache, as desktop does.
     */
    fun gitActionCompleted() = synchronized(lock) { invalidation = Invalidation(GIT_ACTION_COMPLETED) }

    /** A PR link the droid just wrote may be one it opened, so the next lookup skips the cache too. */
    fun transcriptLinked() = synchronized(lock) { invalidation = Invalidation(TRANSCRIPT_LINK) }

    private suspend fun <P, R> callOutcome(method: DaemonMethod<P, R>, params: P): RpcOutcome<R> =
        runRpcOutcome { connection().call(method, params) }

    private fun start(statsOnly: Boolean) {
        fetch.run(
            onStart = { current ->
                when (current) {
                    is Loadable.Content -> current.copy(refreshing = true, refreshError = null)
                    Loadable.Loading, is Loadable.Offline, is Loadable.Failed -> Loadable.Loading
                }
            },
        ) { ticket ->
            val outcome = runRpcOutcome {
                val result = connection().call(DaemonMethods.GetGitDiff, GetGitDiffParams(sessionId, statsOnly = statsOnly.takeIf { it }))
                val data = result.data
                if (!result.success || data == null) {
                    DiffContent.Unavailable(result.unavailableReason?.value ?: "unknown", result.unavailableMessage?.value)
                } else {
                    // A stats-only answer carries no diff text. Old hunks would no longer match the new
                    // counts, so they are dropped; opening the pane fetches a full diff again.
                    val parsed = if (statsOnly) emptyMap() else withContext(Dispatchers.Default) { scopesOf(data) }
                    DiffContent.Available(data, parsed)
                }
            }
            when (outcome) {
                is RpcOutcome.Ok -> {
                    val content = outcome.value
                    if (!ticket.commit { Loadable.Content(content) }) return@run
                    if (content is DiffContent.Available) {
                        val data = content.diff
                        val asking = invalidation?.takeIf { it.fresh || !holding(data) }
                        if (data.remoteUrl != null && (asking != null || (data.pullRequestStatus == null && !holding(data)))) {
                            val resolved = resolvePullRequestStatus(ticket, data, asking) ?: return@run
                            val withStatus = data.copy(pullRequestStatus = resolved.status, pullRequestProvider = resolved.provider ?: data.pullRequestProvider)
                            ticket.commit { current ->
                                if (current is Loadable.Content && current.data is DiffContent.Available) {
                                    current.copy(data = current.data.copy(diff = withStatus))
                                } else {
                                    current
                                }
                            }
                        }
                    }
                }
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    val message = outcome.describeFailure()
                    debug.record(
                        Category.Sessions,
                        "get_git_diff failed",
                        data = buildJsonObject { put("message", message) },
                        error = outcome.causeOrNull(),
                    )
                    ticket.commit { current ->
                        when (current) {
                            is Loadable.Content -> current.copy(refreshing = false, refreshError = message)
                            Loadable.Loading, is Loadable.Offline, is Loadable.Failed -> Loadable.Failed(message)
                        }
                    }
                }
            }
        }
    }

    /** The daemon's diff carries only a PR status it has already resolved, so desktop asks for it. */
    private suspend fun resolvePullRequestStatus(ticket: Fenced.Ticket<Loadable<DiffContent>>, diff: GitDiff, asking: Invalidation?): PullRequestStatusResult? {
        val lookup = PullRequestLookup(PullRequestSubject(sessionId), invalidate = asking != null, reason = asking?.reason ?: BRANCH_RESOLVED)
        val result = when (val outcome = callOutcome(DaemonMethods.ResolvePullRequestStatuses, ResolvePullRequestStatusesParams(listOf(lookup)))) {
            is RpcOutcome.Ok -> {
                synchronized(lock) { if (ticket.isCurrent && invalidation === asking) invalidation = null }
                outcome.value
            }
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                debug.record(
                    Category.Sessions,
                    "resolve_pull_request_statuses failed",
                    data = buildJsonObject { put("message", outcome.describeFailure()) },
                    error = outcome.causeOrNull(),
                )
                synchronized(lock) {
                    if (ticket.isCurrent) {
                        unanswered = Unanswered(diff.branch, diff.remoteUrl?.value, clock())
                        if (asking != null && invalidation === asking) invalidation = asking.copy(fresh = false)
                    }
                }
                return null
            }
        }
        val status = result.statuses.firstOrNull {
            it.subject.sessionId == sessionId && it.status != null && it.branch?.value == diff.branch && (it.remoteUrl == null || it.remoteUrl == diff.remoteUrl)
        }
        synchronized(lock) {
            if (ticket.isCurrent) {
                unanswered = if (status == null) Unanswered(diff.branch, diff.remoteUrl?.value, clock()) else null
            }
        }
        return status
    }

    /** `daemon.git_commit` with the user's own message, then a fresh diff, with hunks only if the pane still shows. */
    fun commit(message: String, onDone: () -> Unit = {}) {
        val text = message.trim()
        if (text.isEmpty() || committing.get().committing) return
        committing.updateAndGet { it.copy(committing = true, commitError = null) }
        publish()
        scope.launch {
            when (val outcome = callOutcome(DaemonMethods.GitCommit, GitCommitParams(sessionId, text))) {
                is RpcOutcome.Ok -> if (outcome.value.success) {
                    committing.updateAndGet { it.copy(committing = false) }
                    publish()
                    onDone()
                    refresh(statsOnly = true)
                } else {
                    debug.record(Category.Sessions, "git_commit failed", data = buildJsonObject { put("message", FAILED_TO_COMMIT) })
                    committing.updateAndGet { it.copy(committing = false, commitError = FAILED_TO_COMMIT) }
                    publish()
                }
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    val reason = outcome.describeFailure()
                    debug.record(
                        Category.Sessions,
                        "git_commit failed",
                        data = buildJsonObject { put("message", reason) },
                        error = outcome.causeOrNull(),
                    )
                    committing.updateAndGet { it.copy(committing = false, commitError = reason) }
                    publish()
                }
            }
        }
    }

    companion object {
        const val FAILED_TO_COMMIT = "Failed to commit changes"
        private const val BRANCH_RESOLVED = "branch_resolved"
        private const val GIT_ACTION_COMPLETED = "git_action_completed"
        private const val TRANSCRIPT_LINK = "transcript_link"
        private const val MANUAL_REFRESH = "manual_refresh"
        private const val UNANSWERED_HOLD_MS = 30_000L
    }
}
