package dev.parthd.android.chat.changes

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.Loadable
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.TranscriptRow
import dev.parthd.android.screens.screenshot
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.PullRequestStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class StackedPrSheetTest {
    @get:Rule val compose = createComposeRule()

    private val edit = GitDiffFile("app/Auth.kt", 3, 1, "modified")

    private fun openPr(dirty: Boolean) = GitDiff(
        diff = "",
        branch = "fix/login-race",
        baseBranch = "main",
        defaultBranch = NonBlankString("main"),
        remoteUrl = NonBlankString("git@github.com:factory/app.git"),
        unstagedFiles = if (dirty) listOf(edit) else emptyList(),
        pushableCommitCount = 0,
        pullRequestStatus = PullRequestStatus("open", url = NonBlankString("https://github.com/factory/app/pull/42")),
    )

    private fun showSheet(diff: GitDiff, name: String, picked: MutableList<GitAction>) {
        val state = ChangesState(body = Loadable.Content(DiffContent.Available(diff, scopesOf(diff))))
        compose.screenshot(name, width = 360.dp, prepare = {
            onNodeWithContentDescription("Select Git action").performClick()
            waitForIdle()
        }) {
            var open by remember { mutableStateOf(false) }
            Box(Modifier.height(760.dp)) {
                ChangesPane(state, working = false, onRefresh = {}, onCommit = { _, _ -> }, onAction = { picked += it }, onOpenMenu = { open = true })
                GitActionSheet(open, state, working = false, onAction = { picked += it }, onDismiss = { open = false })
            }
        }
    }

    private fun top(label: String) = compose.onNodeWithText(label).getUnclippedBoundsInRoot().top

    @Test
    fun anOpenPrWithUncommittedWorkOffersBothStackedPrsAfterViewPr() {
        val picked = mutableListOf<GitAction>()
        showSheet(openPr(dirty = true), "s8-stacked-sheet-dark", picked)
        val labels = listOf("Push", "View PR", "Create stacked draft PR", "Create stacked PR")
        val tops = labels.map(::top)
        assertEquals(tops.sorted(), tops)
        compose.onNodeWithText("Create PR").assertDoesNotExist()
        compose.onNodeWithText("Create draft PR").assertDoesNotExist()
        compose.onNodeWithText("Create stacked PR").performClick()
        compose.waitForIdle()
        assertEquals(listOf(GitAction.fromWire("create-stacked-pull-request")), picked)
    }

    @Test
    fun aCleanBranchWithAnOpenPrHidesTheStackedPrs() {
        val picked = mutableListOf<GitAction>()
        showSheet(openPr(dirty = false), "s8-stacked-sheet-clean", picked)
        compose.onAllNodesWithText("View PR").assertCountEquals(2)
        compose.onNodeWithText("Create stacked PR").assertDoesNotExist()
        compose.onNodeWithText("Create stacked draft PR").assertDoesNotExist()
        assertTrue(picked.isEmpty())
    }

    @Test
    fun theTranscriptNamesAStackedDraftPr() {
        val action = requireNotNull(GitAction.fromWire("create-stacked-draft-pull-request"))
        compose.screenshot("s8-stacked-transcript", width = 360.dp, prepare = {
            onNodeWithText("Creating stacked draft pull request").performClick()
            waitForIdle()
        }) { TranscriptRow(TranscriptItem.GitActionRow("g1", action)) }
        compose.onNodeWithText("Creating a draft pull request stacked on top of the pull request this branch already has.").assertExists()
    }
}
