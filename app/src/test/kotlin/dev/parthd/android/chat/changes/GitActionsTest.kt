package dev.parthd.android.chat.changes

import dev.parthd.protocol.GitCommit
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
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
        remoteUrl = remote,
        unstagedFiles = if (unstaged) listOf(file) else emptyList(),
        commits = if (commits) listOf(GitCommit("abc1234", "msg")) else emptyList(),
        pushableCommitCount = pushable,
        pullRequestStatus = pr?.let { PullRequestStatus(it, url = if (it == "open") "https://github.com/owner/repo/pull/7" else null) },
        defaultBranch = defaultBranch,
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
    fun inlineCodeEscapesBackticks() {
        assertEquals("`` a`b ``", code("a`b"))
        assertEquals("`a b`", code("a\n b"))
    }
}
