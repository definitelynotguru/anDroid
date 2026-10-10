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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
) {
    private val _state = MutableStateFlow(ChangesState())
    val state: StateFlow<ChangesState> = _state.asStateFlow()

    private var fetch: Job? = null

    /** A newer refresh replaces one in flight, so the last answer always wins. */
    fun refresh(statsOnly: Boolean = false) {
        fetch?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        fetch = scope.launch {
            try {
                val result = connection().call(DaemonMethods.GetGitDiff, GetGitDiffParams(sessionId, statsOnly = statsOnly.takeIf { it }))
                val data = result.data
                if (!result.success || data == null) {
                    _state.update {
                        it.copy(loading = false, diff = null, scopes = emptyMap(), unavailableReason = result.unavailableReason ?: "unknown", unavailableMessage = result.unavailableMessage)
                    }
                    return@launch
                }
                // A stats-only answer carries no diff text. Old hunks would no longer match the new
                // counts, so they are dropped; opening the pane fetches a full diff again.
                val parsed = if (statsOnly) emptyMap() else withContext(Dispatchers.Default) { scopesOf(data) }
                _state.update {
                    it.copy(
                        loading = false,
                        diff = data,
                        scopes = parsed,
                        unavailableReason = null,
                        unavailableMessage = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "get_git_diff failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                _state.update { it.copy(loading = false, error = describe(e)) }
            }
        }
    }

    /** `daemon.git_commit` with the user's own message, then a fresh diff. */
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
                refresh()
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
    }
}
