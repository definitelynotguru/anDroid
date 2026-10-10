package dev.parthd.android.chat.changes

import dev.parthd.protocol.GitDiff
import java.net.URI

/** Desktop's git actions. [wire] is the id inside a `<factory-git-action>` marker message. */
enum class GitAction(val wire: String) {
    Commit("commit"),
    CommitAndPush("commit-and-push"),
    CreateDraftPullRequest("create-draft-pull-request"),
    CreatePullRequest("create-pull-request"),
    Push("push"),
    ViewPullRequest("view-pull-request"),
    ;

    val mutates: Boolean get() = this != ViewPullRequest
    val aboutRequest: Boolean get() = this == CreatePullRequest || this == CreateDraftPullRequest || this == ViewPullRequest

    companion object {
        fun fromWire(wire: String): GitAction? = entries.firstOrNull { it.wire == wire }
    }
}

enum class Provider(val wire: String, val cli: String, val abbreviation: String, val noun: String) {
    GitHub("github", "gh", "PR", "pull request"),
    GitLab("gitlab", "glab", "MR", "merge request"),
}

enum class RequestState { Unknown, Open, None, Unavailable }

data class Remote(val provider: Provider, val host: String, val repositoryPath: String)

data class GitAvailability(
    val hasCommitted: Boolean = false,
    val hasPushable: Boolean = false,
    val hasUncommitted: Boolean = false,
    val remote: Remote? = null,
    val requestState: RequestState = RequestState.Unknown,
) {
    val abbreviation: String get() = (remote?.provider ?: Provider.GitHub).abbreviation

    fun allows(action: GitAction): Boolean = when (action) {
        GitAction.Commit, GitAction.CommitAndPush -> hasUncommitted
        GitAction.Push -> hasPushable
        GitAction.CreatePullRequest, GitAction.CreateDraftPullRequest ->
            remote != null && (requestState == RequestState.None || requestState == RequestState.Unavailable) && (hasUncommitted || hasCommitted)
        GitAction.ViewPullRequest -> requestState == RequestState.Open
    }

    /** Desktop's split button: the first allowed action leads; with an open request, View replaces Create. */
    val order: List<GitAction>
        get() = if (allows(GitAction.ViewPullRequest)) {
            listOf(GitAction.CommitAndPush, GitAction.Push, GitAction.ViewPullRequest, GitAction.Commit)
        } else {
            listOf(GitAction.CreatePullRequest, GitAction.CommitAndPush, GitAction.Push, GitAction.Commit, GitAction.CreateDraftPullRequest)
        }

    val primary: GitAction get() = order.firstOrNull(::allows) ?: order.first()

    val menu: List<GitAction>
        get() = listOf(GitAction.Commit, GitAction.CommitAndPush, GitAction.Push) +
            if (requestState == RequestState.Open) listOf(GitAction.ViewPullRequest) else listOf(GitAction.CreateDraftPullRequest, GitAction.CreatePullRequest)
}

fun availabilityOf(diff: GitDiff?): GitAvailability {
    if (diff == null) return GitAvailability()
    val committed = diff.commits.isNotEmpty() || diff.committedFiles.isNotEmpty()
    return GitAvailability(
        hasCommitted = committed,
        hasPushable = diff.pushableCommitCount?.let { it > 0 } ?: committed,
        hasUncommitted = diff.unstagedFiles.isNotEmpty(),
        remote = remoteOf(diff.remoteUrl, Provider.entries.firstOrNull { it.wire == diff.pullRequestProvider }),
        requestState = when (diff.pullRequestStatus?.state) {
            "open" -> RequestState.Open
            "none" -> RequestState.None
            "unavailable" -> RequestState.Unavailable
            else -> RequestState.Unknown
        },
    )
}

private val schemeUrl = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)
private val scpUrl = Regex("^(?:[^/@:]+@)?([^/@:]+):(.+)$")
private val gitSchemes = setOf("git+ssh", "git", "http", "https", "ssh")
private val pathSegment = Regex("^[\\w.-]+$")
private val knownHosts = mapOf("github.com" to Provider.GitHub, "gitlab.com" to Provider.GitLab)

/** The provider and repository behind a remote URL, or null when no PR or MR can be opened there. */
fun remoteOf(url: String?, fallback: Provider? = null): Remote? {
    if (url.isNullOrBlank()) return null
    val (host, path) = if (schemeUrl.containsMatchIn(url)) {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in gitSchemes) return null
        (uri.host ?: return null) to (uri.path ?: "")
    } else {
        val match = scpUrl.matchEntire(url) ?: return null
        match.groupValues[1] to match.groupValues[2]
    }
    val lowerHost = host.lowercase()
    val provider = knownHosts[lowerHost] ?: fallback ?: return null
    val repository = path.trim('/').removeSuffix(".git")
    val segments = repository.split('/')
    val valid = segments.all(pathSegment::matches) && if (provider == Provider.GitHub) segments.size == 2 else segments.size >= 2
    return if (valid) Remote(provider, lowerHost, repository) else null
}

/** The https URL of the open PR or MR, when the daemon reported one. */
fun requestUrl(diff: GitDiff?): String? =
    diff?.pullRequestStatus?.takeIf { it.state == "open" }?.url?.takeIf { it.startsWith("https://") }

const val GIT_ACTION_OPEN = "<factory-git-action>"
const val GIT_ACTION_CLOSE = "</factory-git-action>"

/** The user-only message desktop records for an action, which the transcript draws as a git action row. */
fun gitActionMarker(action: GitAction): String = "$GIT_ACTION_OPEN\n${action.wire}\n$GIT_ACTION_CLOSE"

fun parseGitActionMarker(text: String): GitAction? {
    val trimmed = text.trim()
    if (!trimmed.startsWith(GIT_ACTION_OPEN) || !trimmed.endsWith(GIT_ACTION_CLOSE)) return null
    return GitAction.fromWire(trimmed.substring(GIT_ACTION_OPEN.length, trimmed.length - GIT_ACTION_CLOSE.length).trim())
        ?.takeIf { it != GitAction.ViewPullRequest }
}
