package dev.parthd.android.chat.changes

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.screens.saveShot
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp")
class ChangesPaneTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun onTheDefaultBranchCommittedAndBranchSayThereIsNoBaseToCompare() {
        show(onMaster)
        for (scope in listOf("Committed", "Branch")) {
            compose.onNodeWithText(scope).performClick()
            compose.onNodeWithText("On master, so there is no base branch to compare.").assertIsDisplayed()
            compose.onAllNodesWithText("Comparing master to master").assertCountEquals(0)
        }
        compose.saveShot("110-committed")
    }

    @Test
    fun theCommitBoxSaysWhichCommitUsesItsMessage() {
        show(onMaster)
        compose.onNodeWithText("Commit uses this message. The button below asks Droid, which writes its own.").assertIsDisplayed()
        compose.saveShot("110-uncommitted")
    }

    @Test
    fun aRefreshThatFailsOverADiffShowsTheErrorAboveTheDiffWithRetry() {
        var refreshes = 0
        show(onMaster, error = "Connection lost", onRefresh = { refreshes++ })
        compose.onNodeWithText("Connection lost").assertIsDisplayed()
        compose.onNodeWithText("README.md").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, refreshes)
    }

    private fun show(diff: GitDiff, error: String? = null, onRefresh: () -> Unit = {}) = compose.setContent {
        FactoryTheme {
            Box(Modifier.height(800.dp)) {
                ChangesPane(ChangesState(diff = diff, scopes = scopesOf(diff), error = error), working = false, onRefresh = onRefresh, onCommit = { _, _ -> }, onAction = {}, onOpenMenu = {})
            }
        }
    }
}

private val readme = """
diff --git a/README.md b/README.md
--- a/README.md
+++ b/README.md
@@ -1,1 +1,2 @@
 # Pocket ledger
+A tiny command-line budget tracker.
""".trimStart()

/** The QA repo: work left uncommitted on master, the default branch, with no remote. */
private val onMaster = GitDiff(
    diff = readme,
    branch = "master",
    baseBranch = "master",
    defaultBranch = "master",
    files = listOf(GitDiffFile("README.md", 1, 0, "modified")),
    totalAdditions = 1,
    unstagedDiff = readme,
    unstagedFiles = listOf(GitDiffFile("README.md", 1, 0, "modified")),
    unstagedTotalAdditions = 1,
)
