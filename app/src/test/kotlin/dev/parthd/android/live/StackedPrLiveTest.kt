package dev.parthd.android.live

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.RequestState
import dev.parthd.android.chat.changes.availabilityOf
import dev.parthd.android.chat.changes.gitActionPrompt
import dev.parthd.android.chat.showPanel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID

/**
 * Stacked PRs against a real daemon, run with `scripts/live-lanes.sh run <port> '*StackedPrLiveTest*'`.
 * The lane repository points at this app's own GitHub repository, so the daemon's real PR lookup
 * runs. A lane never sends a stacked action, because that would open a real PR there. The open PR
 * lane stacks on `STACKED_PR_BRANCH`, else the branch of any open PR `gh` finds there, and skips
 * when there is none.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class StackedPrLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null

    @After
    fun tearDown() {
        opened?.close()
    }

    private fun repository(live: LiveDaemon, branch: String) {
        git(live.folder, "init", "-q", "-b", branch)
        File(live.folder, "README.md").writeText("# lane\n")
        git(live.folder, "add", "README.md")
        git(live.folder, "commit", "-q", "-m", "Start the lane repository")
        git(live.folder, "remote", "add", "origin", REMOTE)
        File(live.folder, "notes.txt").writeText("An uncommitted change\n")
    }

    private fun openMenu(live: LiveDaemon, chat: ChatController, name: String) = live.screenshot(compose, name, prepare = {
        waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        showPanel("Changes")
        waitUntil(LOOKUP_MS) { settled(chat) }
        onNodeWithContentDescription("Select Git action").performClick()
        waitForIdle()
    }) { ChatScreen(chat, "Live stacked PRs", onBack = {}) }

    @Test
    fun theOpenPrOfThisBranchOffersStackedPrsWithItsLink() {
        val live = LiveDaemon().also { opened = it }
        val branch = openPrBranch()
        repository(live, branch)
        val chat = live.chat(live.newSession("anDroid live stacked").sessionId)
        openMenu(live, chat, "s8-live-stacked-menu")
        val diff = checkNotNull(chat.changes.state.value.diff)
        println("LIVE pullRequestStatus=${diff.pullRequestStatus} provider=${diff.pullRequestProvider} pushable=${diff.pushableCommitCount} remote=${diff.remoteUrl}")
        val availability = availabilityOf(diff)
        assertEquals(RequestState.Open, availability.requestState)
        val url = checkNotNull(availability.requestUrl)
        assertTrue(url, url.startsWith("https://github.com/definitelynotguru/anDroid/pull/"))
        assertEquals(
            listOf(GitAction.Commit, GitAction.CommitAndPush, GitAction.Push, GitAction.ViewPullRequest, GitAction.CreateStackedDraftPullRequest, GitAction.CreateStackedPullRequest),
            availability.menu,
        )
        listOf("Create stacked draft PR", "Create stacked PR").forEach { compose.onNodeWithText(it).assertExists() }
        val prompt = checkNotNull(gitActionPrompt(GitAction.CreateStackedPullRequest, diff, chat.state.value.cwd))
        assertTrue(prompt.startsWith("## Overview\nCreate a stacked pull request on top of the existing pull request for `$branch`.\n"))
        assertTrue(prompt.contains("`gh pr create --base=$branch`"))
        assertTrue(prompt.contains("Existing pull request: `$url`\nBase branch: `$branch`\n"))
    }

    @Test
    fun aBranchWithoutAPrHidesStackedPrs() {
        val live = LiveDaemon().also { opened = it }
        repository(live, "s8-lane-${UUID.randomUUID()}")
        val chat = live.chat(live.newSession("anDroid live stacked none").sessionId)
        openMenu(live, chat, "s8-live-no-pr-menu")
        val diff = checkNotNull(chat.changes.state.value.diff)
        println("LIVE pullRequestStatus=${diff.pullRequestStatus} provider=${diff.pullRequestProvider}")
        assertEquals(RequestState.None, availabilityOf(diff).requestState)
        assertEquals(0, compose.count("Create stacked"))
        compose.onNodeWithText("Create draft PR").assertExists()
    }

    private fun settled(chat: ChatController) =
        availabilityOf(chat.changes.state.value.diff).requestState.let { it == RequestState.Open || it == RequestState.None }

    private fun ComposeContentTestRule.count(text: String) =
        onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun openPrBranch(): String {
        System.getenv("STACKED_PR_BRANCH")?.takeIf { it.isNotBlank() }?.let { return it }
        val jq = "[.[] | select(.isCrossRepository | not) | .headRefName] | first // empty"
        val process = ProcessBuilder("gh", "pr", "list", "--repo", REPO, "--state", "open", "--json", "headRefName,isCrossRepository", "--jq", jq)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        check(process.waitFor() == 0) { "gh pr list failed: $output" }
        assumeTrue("no open PR on $REPO to stack on", output.isNotEmpty())
        return output
    }

    private fun git(folder: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(folder).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    private companion object {
        const val LOAD_MS = 30_000L
        const val LOOKUP_MS = 60_000L
        const val REPO = "definitelynotguru/anDroid"
        const val REMOTE = "https://github.com/$REPO.git"
    }
}
