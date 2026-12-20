package dev.parthd.protocol

import kotlinx.serialization.Serializable

@Serializable
data class GetGitDiffParams(
    val sessionId: String,
    val baseBranch: String? = null,
    /** Omits the diff text, keeping the per-file stats. */
    val statsOnly: Boolean? = null,
)

@Serializable
data class GetGitDiffResult(
    val success: Boolean,
    val data: GitDiff? = null,
    val unavailableReason: NullableNonBlankString = null,
    val unavailableMessage: NullableNonBlankString = null,
)

@Serializable
data class GitDiff(
    val diff: String,
    val branch: String,
    val baseBranch: String,
    val files: List<GitDiffFile> = emptyList(),
    val totalAdditions: Int = 0,
    val totalDeletions: Int = 0,
    val remoteUrl: NullableNonBlankString = null,
    val commits: List<GitCommit> = emptyList(),
    val committedDiff: String = "",
    val committedFiles: List<GitDiffFile> = emptyList(),
    val committedTotalAdditions: Int = 0,
    val committedTotalDeletions: Int = 0,
    val localDiff: String = "",
    val localFiles: List<GitDiffFile> = emptyList(),
    val localTotalAdditions: Int = 0,
    val localTotalDeletions: Int = 0,
    val unstagedDiff: String = "",
    val unstagedFiles: List<GitDiffFile> = emptyList(),
    val unstagedTotalAdditions: Int = 0,
    val unstagedTotalDeletions: Int = 0,
    val pushableCommitCount: Int? = null,
    val isDetachedHead: Boolean? = null,
    val defaultBranch: NullableNonBlankString = null,
    val pullRequestStatus: PullRequestStatus? = null,
    /** `github` or `gitlab`, for remotes on hosts other than github.com and gitlab.com. */
    val pullRequestProvider: String? = null,
    val baseBranchExistsOnRemote: Boolean? = null,
)

@Serializable
data class GitDiffFile(
    val path: String,
    val additions: Int,
    val deletions: Int,
    /** `added`, `modified`, `deleted`, ... */
    val status: String,
)

@Serializable
data class GitCommit(val hash: String, val message: String)

@Serializable
data class ListGitBranchesParams(val cwd: String, val includeOriginBranches: Boolean? = null)

@Serializable
data class GitBranches(
    val isGitRepository: Boolean,
    val branches: List<String> = emptyList(),
    val originBranches: List<String> = emptyList(),
    val currentBranch: NullableNonBlankString = null,
    val defaultBranch: NullableNonBlankString = null,
    val checkedOutBranches: List<CheckedOutBranch> = emptyList(),
)

@Serializable
data class CheckedOutBranch(val branch: String, val path: String)

@Serializable
data class GetGitBranchDivergenceParams(val cwd: String, val branch: String)

@Serializable
data class BranchDivergence(
    /** `tracked`, `no_remote`, or `unavailable`. Counts are set only for `tracked`. */
    val status: String,
    val ahead: Int? = null,
    val behind: Int? = null,
)

@Serializable
data class GitCommitParams(val sessionId: String, val message: String)

@Serializable
data class CreatePrParams(
    val sessionId: String,
    val title: String,
    val baseBranch: String,
    val body: String? = null,
    val draft: Boolean? = null,
    val linkedTicketIds: List<String>? = null,
    val linkedTicketUrls: List<String>? = null,
)

@Serializable
data class CreatePrResult(
    val number: Int,
    val title: String,
    val url: String,
    val state: String,
    val draft: Boolean,
)

@Serializable
data class ResolvePullRequestStatusesParams(
    /** At most 20 per call. */
    val lookups: List<PullRequestLookup>,
)

@Serializable
data class PullRequestLookup(
    val subject: PullRequestSubject,
    /** The daemon caches answers. This discards the cached one first. */
    val invalidate: Boolean? = null,
    /** Desktop's `branch_resolved`, `git_action_completed`, `manual_refresh`, or `transcript_link`. */
    val reason: String? = null,
)

@Serializable
data class PullRequestSubject(val sessionId: String, val kind: String = "branch")

@Serializable
data class ResolvePullRequestStatusesResult(val statuses: List<PullRequestStatusResult>)

@Serializable
data class PullRequestStatusResult(
    val subject: PullRequestSubject,
    val branch: NullableNonBlankString = null,
    val status: PullRequestStatus? = null,
    val resolvedAt: WireTimestamp,
    val staleAfterMs: WireTimestamp,
    val provider: String? = null,
    val remoteUrl: NullableNonBlankString = null,
)

@Serializable
data class PullRequestStatus(
    /** `open`, `none`, or `unavailable`. */
    val state: String,
    val url: NullableNonBlankString = null,
    val title: NullableNonBlankString = null,
    val reason: NullableNonBlankString = null,
)
