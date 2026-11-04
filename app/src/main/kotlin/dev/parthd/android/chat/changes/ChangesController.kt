package dev.parthd.android.chat.changes

import dev.parthd.android.chat.describe
import dev.parthd.android.chat.diff.FileDiff
import dev.parthd.android.chat.diff.parseUnifiedDiff
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.GetGitDiffParams
import dev.parthd.protocol.GitCommitParams
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.PullRequestLookup
import dev.parthd.protocol.PullRequestStatusResult
import dev.parthd.protocol.PullRequestSubject
import dev.parthd.protocol.ResolvePullRequestStatusesParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Desktop's diff sources, in its selector order. */
enum class DiffScope { Uncommitted, Local, Committed, Branch }

data class ScopeChanges(val files: List<GitDiffFile>, val additions: Int, val deletions: Int, val diffs: List<FileDiff>)

data class ChangesState(
    val diff: GitDiff? = null,
    /** Parsed once per fetch, off the main thread. Empty after a stats-only fetch. */
    val scopes: Map<DiffScope, ScopeChanges> = emptyMap(),
    val loading: Boolean = false,
    /** `missing_session_cwd`, `not_git_repository`, `git_not_available`, or `unknown`. */
    val unavailableReason: String? = null,
    val unavailableMessage: String? = null,
    val error: String? = null,
    val committing: Boolean = false,
    val commitError: String? = null,
) {
    val unavailable: Boolean get() = unavailableReason != null || unavailableMessage != null
}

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
    private val _state = MutableStateFlow(ChangesState())
    val state: StateFlow<ChangesState> = _state.asStateFlow()

    // Visibility and the fetch it decides change together under this lock, so a refresh can never
    // decide on a hidden pane and then replace the full diff the pane fetched as it opened.
    private val lock = Any()
    private var visible = false
    private var fetch: Job? = null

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

    private fun holding(diff: GitDiff) = unanswered?.let {
        it.branch == diff.branch && it.remote == diff.remoteUrl && clock() < it.at + UNANSWERED_HOLD_MS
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

    private fun start(statsOnly: Boolean) {
        fetch?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            // A cancelled fetch can still be running past its call when its successor starts.
            fun publish(change: (ChangesState) -> ChangesState) = synchronized(lock) {
                if (fetch === self) _state.update(change)
            }
            try {
                val result = connection().call(DaemonMethods.GetGitDiff, GetGitDiffParams(sessionId, statsOnly = statsOnly.takeIf { it }))
                val data = result.data
                if (!result.success || data == null) {
                    publish {
                        it.copy(loading = false, diff = null, scopes = emptyMap(), unavailableReason = result.unavailableReason ?: "unknown", unavailableMessage = result.unavailableMessage)
                    }
                    return@launch
                }
                // A stats-only answer carries no diff text. Old hunks would no longer match the new
                // counts, so they are dropped; opening the pane fetches a full diff again.
                val parsed = if (statsOnly) emptyMap() else withContext(Dispatchers.Default) { scopesOf(data) }
                publish {
                    it.copy(
                        loading = false,
                        diff = data,
                        scopes = parsed,
                        unavailableReason = null,
                        unavailableMessage = null,
                    )
                }
                val asking = invalidation?.takeIf { it.fresh || !holding(data) }
                if (data.remoteUrl != null && (asking != null || (data.pullRequestStatus == null && !holding(data)))) {
                    val resolved = resolvePullRequestStatus(data, asking) ?: return@launch
                    val withStatus = data.copy(pullRequestStatus = resolved.status, pullRequestProvider = resolved.provider ?: data.pullRequestProvider)
                    publish { state -> if (state.diff === data) state.copy(diff = withStatus) else state }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "get_git_diff failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                publish { it.copy(loading = false, error = describe(e)) }
            }
        }
        fetch = job
        job.start()
    }

    /** `daemon.git_commit` with the user's own message, then a fresh diff, with hunks only if the pane still shows. */
    /** The daemon's diff carries only a PR status it has already resolved, so desktop asks for it. */
    private suspend fun resolvePullRequestStatus(diff: GitDiff, asking: Invalidation?): PullRequestStatusResult? {
        val lookup = PullRequestLookup(PullRequestSubject(sessionId), invalidate = asking != null, reason = asking?.reason ?: BRANCH_RESOLVED)
        val result = try {
            connection().call(DaemonMethods.ResolvePullRequestStatuses, ResolvePullRequestStatusesParams(listOf(lookup))).also {
                synchronized(lock) { if (invalidation === asking) invalidation = null }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug.record(Category.Sessions, "resolve_pull_request_statuses failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            unanswered = Unanswered(diff.branch, diff.remoteUrl, clock())
            synchronized(lock) { if (asking != null && invalidation === asking) invalidation = asking.copy(fresh = false) }
            return null
        }
        val status = result.statuses.firstOrNull {
            it.subject.sessionId == sessionId && it.status != null && it.branch == diff.branch && (it.remoteUrl == null || it.remoteUrl == diff.remoteUrl)
        }
        unanswered = if (status == null) Unanswered(diff.branch, diff.remoteUrl, clock()) else null
        return status
    }

    fun commit(message: String, onDone: () -> Unit = {}) {
        val text = message.trim()
        if (text.isEmpty() || _state.value.committing) return
        _state.update { it.copy(committing = true, commitError = null) }
        scope.launch {
            try {
                val result = connection().call(DaemonMethods.GitCommit, GitCommitParams(sessionId, text))
                if (!result.success) throw IllegalStateException(FAILED_TO_COMMIT)
                _state.update { it.copy(committing = false) }
                onDone()
                refresh(statsOnly = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "git_commit failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                _state.update { it.copy(committing = false, commitError = describe(e)) }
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
