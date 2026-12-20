package dev.parthd.android.chat.changes

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import dev.parthd.android.screens.saveShot
import dev.parthd.android.Loadable
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.NonBlankString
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
            compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList)).performClick()
            compose.onNodeWithText(scope).performClick()
            compose.onNodeWithText("On master, so there is no base branch to compare.").assertIsDisplayed()
            compose.onAllNodesWithText("Comparing master to master").assertCountEquals(0)
        }
        compose.saveShot("110-committed")
    }

    @Test
    fun theCommitBoxSaysWhichCommitUsesItsMessage() {
        show(onMaster)
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNodeWithText("Commit uses this message. The button above asks Droid, which writes its own.").assertIsDisplayed()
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

    @Test
    fun aFailedBodyShowsTheFailureNoticeFallbackAndRetry() {
        var refreshes = 0
        var body by mutableStateOf<Loadable<DiffContent>>(Loadable.Failed("temporary diff failure"))
        compose.setContent {
            FactoryTheme {
                Box(Modifier.height(800.dp)) {
                    ChangesPane(
                        ChangesState(body = body),
                        working = false,
                        onRefresh = { refreshes++ },
                        onCommit = { _, _ -> },
                        onAction = {},
                        onOpenMenu = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Git diff unavailable").assertIsDisplayed()
        compose.onNodeWithText("temporary diff failure").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, refreshes)

        compose.runOnIdle { body = Loadable.Failed(null) }
        compose.onNodeWithText("Git diff is unavailable for this session.").assertIsDisplayed()
    }

    @Test
    fun fileFilterNarrowsVisibleDiffsAndLongFilesExpandOnDemand() {
        show(multiAndLong)
        compose.onNodeWithText("Show 8 more lines").assertIsDisplayed()
        compose.onNodeWithText("Show 8 more lines").performClick()
        compose.onAllNodesWithText("Show 8 more lines").assertCountEquals(0)

        compose.onNodeWithContentDescription("Filter changed files").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("notes")
        compose.onNodeWithText("notes.md").assertIsDisplayed()
        compose.onAllNodesWithText("Long.kt").assertCountEquals(0)

        compose.onNodeWithContentDescription("Clear filter").performClick()
        compose.onNodeWithText("Long.kt").assertIsDisplayed()
    }

    @Test
    fun commitBoxToggleHidesWhenEmptyAndStaysPinnedWithADraft() {
        show(onMaster)
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNodeWithText("Commit").assertIsDisplayed()

        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Hide commit box").performClick()
        compose.onAllNodesWithText("Commit").assertCountEquals(0)

        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("keep this draft")
        compose.onNodeWithText("Commit").assertIsDisplayed()
        compose.onNodeWithText("keep this draft").assertIsDisplayed()

        // While a draft pins the commit box open, the menu does not offer a no-op hide action.
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onAllNodesWithText("Hide commit box").assertCountEquals(0)
        compose.onNodeWithText("Refresh").assertIsDisplayed()
    }

    @Test
    fun fileFilterWithZeroMatchesShowsEmptyFilterNotice() {
        show(multiAndLong)
        compose.onNodeWithContentDescription("Filter changed files").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("nomatch")
        compose.onNodeWithText("No matching files.").assertIsDisplayed()
        compose.onAllNodesWithText("Long.kt").assertCountEquals(0)
        compose.onAllNodesWithText("notes.md").assertCountEquals(0)
    }

    @Test
    fun collapseAllAndExpandAllOperateOnVisibleDiffs() {
        show(multiAndLong)
        compose.onNodeWithText("val line1 = 1").assertIsDisplayed()
        compose.onNodeWithText("Remember to verify the diff filter.").assertIsDisplayed()

        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Collapse all diffs").performClick()
        compose.onAllNodesWithText("val line1 = 1").assertCountEquals(0)
        compose.onAllNodesWithText("Remember to verify the diff filter.").assertCountEquals(0)

        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Expand all diffs").performClick()
        compose.onNodeWithText("val line1 = 1").assertIsDisplayed()
        compose.onNodeWithText("Remember to verify the diff filter.").assertIsDisplayed()

        // With a filter active, collapse-all tracks and toggles only the visible filtered files.
        compose.onNodeWithContentDescription("Filter changed files").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("notes")
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Collapse all diffs").performClick()
        compose.onAllNodesWithText("Remember to verify the diff filter.").assertCountEquals(0)
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Expand all diffs").assertIsDisplayed()
        compose.onNodeWithText("Refresh").performClick()

        compose.onNodeWithContentDescription("Clear filter").performClick()
        compose.onNodeWithText("val line1 = 1").assertIsDisplayed()
        compose.onAllNodesWithText("Remember to verify the diff filter.").assertCountEquals(0)
    }

    @Test
    fun commitErrorAndCommittingPinTheBoxOpenAndSuccessfulCommitHidesIt() {
        var committing by mutableStateOf(false)
        var commitError by mutableStateOf<String?>("Failed to commit changes")
        compose.setContent {
            FactoryTheme {
                Box(Modifier.height(800.dp)) {
                    ChangesPane(
                        ChangesState(body = Loadable.Content(DiffContent.Available(onMaster, scopesOf(onMaster))), committing = committing, commitError = commitError),
                        working = false,
                        onRefresh = {},
                        onCommit = { _, done -> done() },
                        onAction = {},
                        onOpenMenu = {},
                    )
                }
            }
        }
        val hint = "Commit uses this message. The button above asks Droid, which writes its own."
        compose.onNodeWithText("Failed to commit changes").assertIsDisplayed()
        compose.onNodeWithText(hint).assertIsDisplayed()

        commitError = null
        committing = true
        compose.waitForIdle()
        compose.onNodeWithText(hint).assertIsDisplayed()

        committing = false
        compose.waitForIdle()
        compose.onAllNodesWithText(hint).assertCountEquals(0)

        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("ship changes")
        compose.onNodeWithText("Commit").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("ship changes").assertCountEquals(0)
        compose.onAllNodesWithText(hint).assertCountEquals(0)
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").assertIsDisplayed()
    }

    @Test
    fun fileFilterDoesNotClaimNoMatchesWhileScopeDiffsAreUnloaded() {
        compose.setContent {
            FactoryTheme {
                Box(Modifier.height(800.dp)) {
                    ChangesPane(
                        ChangesState(body = Loadable.Content(DiffContent.Available(multiAndLong, emptyMap()))),
                        working = false,
                        onRefresh = {},
                        onCommit = { _, _ -> },
                        onAction = {},
                        onOpenMenu = {},
                    )
                }
            }
        }
        compose.onNodeWithContentDescription("Filter changed files").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("nomatch")
        compose.onAllNodesWithText("No matching files.").assertCountEquals(0)
    }

    @Test
    fun failedCommitWithoutOnDoneKeepsDraftAndBoxOpen() {
        show(onMaster)
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("keep me")
        compose.onNodeWithText("Commit").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("keep me").assertIsDisplayed()
        compose.onNodeWithText("Commit uses this message. The button above asks Droid, which writes its own.").assertIsDisplayed()
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onAllNodesWithText("Hide commit box").assertCountEquals(0)
    }

    @Test
    fun unavailableDiffNoticeExposesRefreshAction() {
        var refreshes = 0
        compose.setContent {
            FactoryTheme {
                Box(Modifier.height(800.dp)) {
                    ChangesPane(
                        ChangesState(body = Loadable.Content(DiffContent.Unavailable(reason = "not_git_repository"))),
                        working = false,
                        onRefresh = { refreshes++ },
                        onCommit = { _, _ -> },
                        onAction = {},
                        onOpenMenu = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Git diff unavailable").assertIsDisplayed()
        compose.onNodeWithText("This session working directory is not a Git repository.").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, refreshes)
    }

    private fun show(diff: GitDiff, error: String? = null, onRefresh: () -> Unit = {}) = compose.setContent {
        FactoryTheme {
            Box(Modifier.height(800.dp)) {
                ChangesPane(ChangesState(body = Loadable.Content(DiffContent.Available(diff, scopesOf(diff)), refreshError = error)), working = false, onRefresh = onRefresh, onCommit = { _, _ -> }, onAction = {}, onOpenMenu = {})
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

private val longFilePatch = buildString {
    appendLine("diff --git a/Long.kt b/Long.kt")
    appendLine("--- a/Long.kt")
    appendLine("+++ b/Long.kt")
    appendLine("@@ -1,1 +1,28 @@")
    for (i in 1..27) appendLine("+val line$i = $i")
    appendLine("diff --git a/notes.md b/notes.md")
    appendLine("--- a/notes.md")
    appendLine("+++ b/notes.md")
    appendLine("@@ -0,0 +1,1 @@")
    appendLine("+Remember to verify the diff filter.")
}

/** The QA repo: work left uncommitted on master, the default branch, with no remote. */
private val onMaster = GitDiff(
    diff = readme,
    branch = "master",
    baseBranch = "master",
    defaultBranch = NonBlankString("master"),
    files = listOf(GitDiffFile("README.md", 1, 0, "modified")),
    totalAdditions = 1,
    unstagedDiff = readme,
    unstagedFiles = listOf(GitDiffFile("README.md", 1, 0, "modified")),
    unstagedTotalAdditions = 1,
)

private val multiAndLong = GitDiff(
    diff = longFilePatch,
    branch = "feature/filter",
    baseBranch = "main",
    defaultBranch = NonBlankString("main"),
    files = listOf(GitDiffFile("Long.kt", 27, 0, "modified"), GitDiffFile("notes.md", 1, 0, "added")),
    totalAdditions = 28,
    unstagedDiff = longFilePatch,
    unstagedFiles = listOf(GitDiffFile("Long.kt", 27, 0, "modified"), GitDiffFile("notes.md", 1, 0, "added")),
    unstagedTotalAdditions = 28,
)
