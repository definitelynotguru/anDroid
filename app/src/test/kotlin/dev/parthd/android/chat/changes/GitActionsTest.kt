package dev.parthd.android.chat.changes

import dev.parthd.protocol.GitCommit
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.PullRequestStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitActionsTest {
    private val file = GitDiffFile("a.kt", 1, 0, "modified")

    private fun diff(
        unstaged: Boolean = false,
        commits: Boolean = false,
        pushable: Int? = null,
        pr: String? = "none",
        remote: String? = "git@github.com:owner/repo.git",
        branch: String = "feature",
        defaultBranch: String? = "main",
    ) = GitDiff(
        diff = "",
        branch = branch,
        baseBranch = "main",
        remoteUrl = NonBlankString.of(remote),
        unstagedFiles = if (unstaged) listOf(file) else emptyList(),
        commits = if (commits) listOf(GitCommit("abc1234", "msg")) else emptyList(),
        pushableCommitCount = pushable,
        pullRequestStatus = pr?.let { PullRequestStatus(it, url = if (it == "open") NonBlankString("https://github.com/owner/repo/pull/7") else null) },
        defaultBranch = NonBlankString.of(defaultBranch),
    )

    @Test
    fun remotesResolveToProviderAndRepository() {
        assertEquals(Remote(Provider.GitHub, "github.com", "owner/repo"), remoteOf("git@github.com:owner/repo.git"))
        assertEquals(Remote(Provider.GitHub, "github.com", "owner/repo"), remoteOf("https://github.com/owner/repo"))
        assertEquals(Remote(Provider.GitLab, "gitlab.com", "group/sub/repo"), remoteOf("ssh://git@gitlab.com/group/sub/repo.git"))
        assertNull(remoteOf("https://github.com/owner/repo/extra"))
        assertNull(remoteOf("https://example.com/owner/repo"))
        assertEquals(Provider.GitLab, remoteOf("https://git.corp.dev/team/repo", Provider.GitLab)?.provider)
        assertNull(remoteOf("ftp://github.com/owner/repo"))
    }

    @Test
    fun uncommittedWorkLeadsWithCreatePr() {
        val availability = availabilityOf(diff(unstaged = true))
        assertTrue(availability.allows(GitAction.Commit))
        assertTrue(availability.allows(GitAction.CreatePullRequest))
        assertFalse(availability.allows(GitAction.Push))
        assertEquals(GitAction.CreatePullRequest, availability.primary)
    }

    @Test
    fun openPullRequestLeadsWithPushThenView() {
        val pushable = availabilityOf(diff(commits = true, pushable = 2, pr = "open"))
        assertEquals(GitAction.Push, pushable.primary)
        assertFalse(pushable.allows(GitAction.CreatePullRequest))
        assertTrue(GitAction.ViewPullRequest in pushable.menu)
        val clean = availabilityOf(diff(pr = "open"))
        assertEquals(GitAction.ViewPullRequest, clean.primary)
        assertEquals("https://github.com/owner/repo/pull/7", requestUrl(diff(pr = "open")))
    }

    @Test
    fun committedWithoutCountIsPushable() {
        assertTrue(availabilityOf(diff(commits = true)).allows(GitAction.Push))
        assertFalse(availabilityOf(diff(commits = true, pushable = 0)).allows(GitAction.Push))
    }

    @Test
    fun unknownRemoteBlocksPullRequests() {
        val availability = availabilityOf(diff(unstaged = true, remote = "https://example.com/a/b"))
        assertNull(availability.remote)
        assertFalse(availability.allows(GitAction.CreatePullRequest))
        assertTrue(availability.allows(GitAction.CommitAndPush))
        assertEquals(GitAction.CommitAndPush, availability.primary)
    }

    @Test
    fun noRemoteRepoLeadsWithCommitAndDisablesPushActions() {
        val dirty = availabilityOf(diff(unstaged = true, commits = true, pushable = 1, remote = null))
        assertNull(dirty.remote)
        assertTrue(dirty.allows(GitAction.Commit))
        assertFalse(dirty.allows(GitAction.CommitAndPush))
        assertFalse(dirty.allows(GitAction.Push))
        assertFalse(dirty.allows(GitAction.CreatePullRequest))
        assertEquals(GitAction.Commit, dirty.primary)

        val clean = availabilityOf(diff(unstaged = false, commits = true, pushable = 1, remote = null))
        assertFalse(clean.allows(GitAction.Push))
        assertEquals(GitAction.Commit, clean.primary)
    }

    @Test
    fun markerRoundTrips() {
        GitAction.entries.filter { it != GitAction.ViewPullRequest }.forEach { assertEquals(it, parseGitActionMarker(gitActionMarker(it))) }
        assertNull(parseGitActionMarker("<factory-git-action>\nnope\n</factory-git-action>"))
        assertNull(parseGitActionMarker("Commit please"))
    }

    @Test
    fun commitPromptMatchesDesktop() {
        val prompt = gitActionPrompt(GitAction.Commit, diff(unstaged = true), "/repo")
        val expected = """
            ## Overview
            Commit the changes in this session.

            ## Steps
            1. In the working directory below, inspect the Git status and diff before changing anything. Do not discard or overwrite any working tree changes.
            2. Stage only the changes that belong to this session and preserve unrelated changes.
            3. If there are staged changes, create one commit with a concise message that explains what changed and why. Follow any repository commit conventions. Never create an empty commit.
            4. Do not push any commits.
            5. Report the commit hash if a commit was created, whether anything was pushed, and any reason the action could not be completed.

            ## Rules
            Do not run destructive Git commands.

            ## Target
            Branch: `feature`
            Working directory: `/repo`
        """.trimIndent()
        assertEquals(expected, prompt)
    }

    @Test
    fun pushOnDefaultBranchAsksFirst() {
        val prompt = gitActionPrompt(GitAction.CommitAndPush, diff(unstaged = true, branch = "main"), null)!!
        assertTrue(prompt.contains("1. `main` is the repository's default branch. Before staging, committing, or pushing, use AskUser"))
        assertTrue(prompt.contains("Push the branch the user chose to its configured remote."))
        assertTrue(prompt.contains("Do not force push."))
        assertFalse(prompt.contains("Working directory"))
    }

    @Test
    fun draftPullRequestPromptUsesTheCli() {
        val prompt = gitActionPrompt(GitAction.CreateDraftPullRequest, diff(unstaged = true), "/repo")!!
        assertTrue(prompt.startsWith("## Overview\nCreate a draft pull request for the changes in this session."))
        assertTrue(prompt.contains("Open the draft pull request with `gh pr create --base=main --draft`."))
        assertTrue(prompt.contains("`gh pr list --head=feature --state open --json state,url --limit 1` lists it."))
        assertTrue(prompt.endsWith("Provider: `github.com`\nRepository: `owner/repo`\nBase branch: `main`\nBranch: `feature`\nWorking directory: `/repo`"))
    }

    @Test
    fun unknownOrMergedRequestStateBlocksCreateAndView() {
        listOf(null, "merged", "").forEach { state ->
            val availability = availabilityOf(diff(unstaged = true, pr = state))
            assertEquals(RequestState.Unknown, availability.requestState)
            assertFalse(availability.allows(GitAction.CreatePullRequest))
            assertFalse(availability.allows(GitAction.CreateDraftPullRequest))
            assertFalse(availability.allows(GitAction.ViewPullRequest))
        }
        val nothing = availabilityOf(null)
        assertTrue(GitAction.entries.none(nothing::allows))
        assertEquals(nothing.order.first(), nothing.primary)
    }

    private fun openAt(url: String?, state: String = "open", remote: String = "git@github.com:owner/repo.git") =
        diff(remote = remote).copy(pullRequestStatus = PullRequestStatus(state, url = NonBlankString.of(url)))

    @Test
    fun onlyAnHttpsLinkToTheRemotesOwnRequestIsTrusted() {
        assertEquals("https://github.com/owner/repo/pull/7", requestUrl(openAt("https://github.com/owner/repo/pull/7")))
        assertEquals(
            "https://gitlab.com/group/sub/repo/-/merge_requests/3",
            requestUrl(openAt("https://gitlab.com/group/sub/repo/-/merge_requests/3", remote = "git@gitlab.com:group/sub/repo.git")),
        )
        listOf(
            "http://github.com/owner/repo/pull/7",
            null,
            "https://github.com@evil.example/owner/repo/pull/7",
            "https://user@github.com/owner/repo/pull/7",
            "https://evil.example/owner/repo/pull/7",
            "https://github.com/owner/repo/issues/7",
            "javascript:alert(1)",
        ).forEach { url ->
            assertNull(url, requestUrl(openAt(url)))
            assertFalse(url, availabilityOf(openAt(url)).allows(GitAction.ViewPullRequest))
        }
        assertNull(requestUrl(openAt("https://github.com/owner/repo/pull/7", state = "merged")))
        assertNull(requestUrl(openAt("https://github.com/owner/repo/pull/7", state = "none")))
    }

    @Test
    fun detachedHeadCreatesABranchFirst() {
        val prompt = gitActionPrompt(GitAction.CommitAndPush, diff(unstaged = true).copy(branch = "abc1234", isDetachedHead = true), null)!!
        assertTrue(prompt.contains("## Steps\n1. HEAD is detached at `abc1234`, so no branch is checked out."))
        assertTrue(prompt.contains("Push the new branch to its configured remote."))
        assertTrue(prompt.endsWith("Detached HEAD at: `abc1234`"))
        assertTrue(gitActionPrompt(GitAction.Push, diff().copy(branch = "HEAD"), null)!!.contains("1. HEAD is detached at `HEAD`"))
    }

    @Test
    fun branchRefsLoseTheirPrefixes() {
        assertEquals("feature", shortBranch("refs/heads/feature"))
        assertEquals("feature", shortBranch("refs/remotes/origin/feature"))
        assertEquals("feature", shortBranch("origin/feature"))
        val prompt = gitActionPrompt(GitAction.Commit, diff(unstaged = true).copy(branch = "refs/heads/feature"), null)!!
        assertTrue(prompt.endsWith("Branch: `feature`"))
    }

    @Test
    fun theComparisonLabelKeepsTheRemoteOnTheBase() {
        assertEquals("main" to "origin/main", comparedBranches(diff().copy(branch = "main", baseBranch = "origin/main")))
        assertEquals("feature" to "origin/main", comparedBranches(diff().copy(branch = "refs/heads/feature", baseBranch = "refs/remotes/origin/main")))
        assertEquals("feature" to "main", comparedBranches(diff().copy(baseBranch = "refs/heads/main")))
        // The pull request base stays a bare branch name.
        val prompt = gitActionPrompt(GitAction.CreatePullRequest, diff(unstaged = true).copy(baseBranch = "origin/main"), null)!!
        assertTrue(prompt.contains("`gh pr create --base=main`"))
    }

    @Test
    fun aBranchThatIsItsOwnBaseAsksBeforeOpeningARequest() {
        val prompt = gitActionPrompt(GitAction.CreatePullRequest, diff(unstaged = true, defaultBranch = "trunk").copy(branch = "main"), null)!!
        assertTrue(prompt.contains("`main` is both the checked-out branch and the base of this comparison, so no pull request can be opened from it."))
        assertTrue(prompt.contains("use AskUser to ask the user to choose between"))
        // As on desktop: the user moves the work to a new branch, which then targets the one it left.
        assertTrue(prompt.contains("`gh pr create --base=main`"))
        assertFalse(prompt.contains("gh pr list"))
    }

    @Test
    fun aBaseMissingOnTheRemoteIsLeftOut() {
        val prompt = gitActionPrompt(GitAction.CreatePullRequest, diff(unstaged = true).copy(baseBranchExistsOnRemote = false), null)!!
        assertTrue(prompt.contains("`gh pr create`."))
        assertFalse(prompt.contains("--base"))
        assertFalse(prompt.contains("Base branch:"))
    }

    @Test
    fun gitLabUsesGlabSyntax() {
        val prompt = gitActionPrompt(GitAction.CreatePullRequest, diff(unstaged = true, remote = "git@gitlab.com:group/repo.git"), null)!!
        assertTrue(prompt.startsWith("## Overview\nCreate a merge request for the changes in this session."))
        assertTrue(prompt.contains("`glab mr create --target-branch=main`"))
        assertTrue(prompt.contains("`glab mr list --source-branch=feature --output json --per-page 1`"))
    }

    @Test
    fun viewAndUnknownRemotesHaveNoPrompt() {
        assertNull(gitActionPrompt(GitAction.ViewPullRequest, diff(pr = "open"), "/repo"))
        assertNull(gitActionPrompt(GitAction.CreatePullRequest, diff(unstaged = true, remote = "https://example.com/a/b"), "/repo"))
    }

    private fun action(wire: String) = requireNotNull(GitAction.fromWire(wire)) { "no git action for $wire" }
    private val stacked get() = action("create-stacked-pull-request")
    private val stackedDraft get() = action("create-stacked-draft-pull-request")

    @Test
    fun anOpenPrWithWorkOffersStackedPrsAfterView() {
        val dirty = availabilityOf(diff(unstaged = true, pr = "open"))
        assertEquals(
            listOf(GitAction.Commit, GitAction.CommitAndPush, GitAction.Push, GitAction.ViewPullRequest, stackedDraft, stacked),
            dirty.menu,
        )
        assertTrue(dirty.allows(stacked))
        assertTrue(dirty.allows(stackedDraft))
        assertEquals(GitAction.CommitAndPush, dirty.primary)
        val unpushed = availabilityOf(diff(commits = true, pushable = 2, pr = "open"))
        assertEquals(listOf(GitAction.Commit, GitAction.CommitAndPush, GitAction.Push, GitAction.ViewPullRequest, stackedDraft, stacked), unpushed.menu)
        assertEquals(GitAction.Push, unpushed.primary)
    }

    @Test
    fun stackedPrsAreHiddenWithoutWorkOrATrustedOpenPr() {
        val clean = availabilityOf(diff(commits = true, pushable = 0, pr = "open"))
        assertEquals(listOf(GitAction.Commit, GitAction.CommitAndPush, GitAction.Push, GitAction.ViewPullRequest), clean.menu)
        assertEquals(GitAction.ViewPullRequest, clean.primary)
        val none = availabilityOf(diff(unstaged = true, pr = "none"))
        assertEquals(listOf(GitAction.Commit, GitAction.CommitAndPush, GitAction.Push, GitAction.CreateDraftPullRequest, GitAction.CreatePullRequest), none.menu)
        assertFalse(none.allows(stacked))
        val untrusted = availabilityOf(openAt("https://evil.example/owner/repo/pull/7").copy(unstagedFiles = listOf(file)))
        assertEquals(listOf(GitAction.Commit, GitAction.CommitAndPush, GitAction.Push, GitAction.ViewPullRequest), untrusted.menu)
        assertFalse(availabilityOf(diff(unstaged = true, pr = "open", remote = "https://example.com/a/b")).allows(stackedDraft))
        assertNull(gitActionPrompt(stacked, openAt("https://evil.example/owner/repo/pull/7").copy(unstagedFiles = listOf(file)), "/repo"))
    }

    @Test
    fun stackedMarkersRoundTripWithDesktopsIds() {
        assertEquals(stacked, parseGitActionMarker("<factory-git-action>\ncreate-stacked-pull-request\n</factory-git-action>"))
        assertEquals(stackedDraft, parseGitActionMarker("<factory-git-action>\ncreate-stacked-draft-pull-request\n</factory-git-action>"))
        assertTrue(stacked.mutates)
        assertTrue(stackedDraft.aboutRequest)
    }

    @Test
    fun stackedDraftPromptMatchesDesktop() {
        val prompt = gitActionPrompt(stackedDraft, diff(unstaged = true, pr = "open").copy(branch = "refs/heads/feature"), "/repo")
        val expected = """
            ## Overview
            Create a draft stacked pull request on top of the existing pull request for `feature`.

            ## Steps
            1. Check the available skills for one that opens a pull request. If there is one, invoke it and follow it in place of the remaining steps, applying it to the target below. Continue with the remaining steps only when no such skill is available.
            2. In the working directory below, confirm that `feature` is checked out. If it is not checked out, stop and report what is checked out instead. Run `gh pr list --head=feature --state open --json state,url --limit 1` and verify that it still identifies the existing pull request URL below. If it does not, stop and report that the branch no longer has the expected pull request.
            3. Before staging, committing, or pushing anything, create and switch to a concise child branch from the current HEAD. Do not push or otherwise update `feature` as part of this workflow.
            4. Inspect the Git status and diff. Stage only the changes that belong to this session and preserve unrelated changes.
            5. If there are staged changes, commit them with a concise message that explains what changed and why. If there are none, continue only when the child branch already contains commits that the existing pull request does not. Never create an empty commit.
            6. Push the child branch and set its upstream.
            7. Open the draft stacked pull request with `gh pr create --base=feature --draft`. The base must be `feature`, not the repository root branch. Write a title and body that explain how this pull request builds on the existing pull request listed below. Follow the repository's pull request template if present.
            8. Report both the new pull request URL and the existing pull request URL when done.

            ## Rules
            Do not force push. If the remote has diverged, stop and report the problem instead of rewriting history.
            Do not run destructive Git commands.

            ## Target
            Provider: `github.com`
            Repository: `owner/repo`
            Existing pull request: `https://github.com/owner/repo/pull/7`
            Base branch: `feature`
            Working directory: `/repo`
        """.trimIndent()
        assertEquals(expected, prompt)
    }

    @Test
    fun aStackedMergeRequestUsesGlab() {
        val gitlab = openAt("https://gitlab.com/group/repo/-/merge_requests/3", remote = "git@gitlab.com:group/repo.git").copy(unstagedFiles = listOf(file))
        val prompt = gitActionPrompt(stacked, gitlab, null)!!
        assertTrue(prompt.startsWith("## Overview\nCreate a stacked merge request on top of the existing merge request for `feature`.\n"))
        assertTrue(prompt.contains("Run `glab mr list --source-branch=feature --output json --per-page 1` and verify"))
        assertTrue(prompt.contains("7. Open the stacked merge request with `glab mr create --target-branch=feature`. The base must be `feature`"))
        assertTrue(prompt.endsWith("Provider: `gitlab.com`\nRepository: `group/repo`\nExisting merge request: `https://gitlab.com/group/repo/-/merge_requests/3`\nBase branch: `feature`"))
    }

    @Test
    fun inlineCodeEscapesBackticks() {
        assertEquals("`` a`b ``", code("a`b"))
        assertEquals("`a b`", code("a\n b"))
    }
}
