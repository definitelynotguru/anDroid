package dev.parthd.android.chat.changes

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.parthd.android.screens.saveShot
import dev.parthd.android.Loadable
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.PullRequestStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        val hint = "Commit uses this message. The button above asks Droid, which writes its own."
        show(onMaster)
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNodeWithText(hint).assertIsDisplayed()

        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Hide commit box").performClick()
        compose.onAllNodesWithText(hint).assertCountEquals(0)

        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("keep this draft")
        compose.onNodeWithText(hint).assertIsDisplayed()
        compose.onNodeWithText("keep this draft").assertIsDisplayed()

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
        compose.onAllNodesWithText("Commit")[1].performClick()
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
        compose.onAllNodesWithText("Commit")[1].performClick()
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

    @Test
    fun openingFileFilterRequestsFocusImmediately() {
        show(multiAndLong)
        compose.onNodeWithContentDescription("Filter changed files").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertIsFocused()
    }

    @Test
    fun noRemoteRepoLeadsWithCommitAndShowsAccurateDisabledReasonsInSheet() {
        val state = ChangesState(body = Loadable.Content(DiffContent.Available(onMaster, scopesOf(onMaster))))
        var sheetOpen by mutableStateOf(false)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.height(800.dp)) {
                    ChangesPane(state, working = false, onRefresh = {}, onCommit = { _, _ -> }, onAction = {}, onOpenMenu = { sheetOpen = true })
                    GitActionSheet(sheetOpen, state, working = false, onAction = {}, onDismiss = { sheetOpen = false })
                }
            }
        }
        compose.onNodeWithText("Commit").assertIsDisplayed()
        compose.onAllNodesWithText("Commit and push").assertCountEquals(0)

        compose.onNodeWithContentDescription("Select Git action").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Add a remote to open a PR").assertCountEquals(2)
        compose.onAllNodesWithText("Add a remote to push").assertCountEquals(2)
        compose.onAllNodesWithText("This remote does not support PRs").assertCountEquals(0)
    }

    @Test
    fun unsupportedRemoteStillExplainsThatRemoteDoesNotSupportPrs() {
        val unsupported = onMaster.copy(remoteUrl = NonBlankString("https://example.com/team/repo.git"))
        val state = ChangesState(body = Loadable.Content(DiffContent.Available(unsupported, scopesOf(unsupported))))
        compose.setContent {
            FactoryTheme {
                Box(Modifier.height(800.dp)) {
                    GitActionSheet(visible = true, state = state, working = false, onAction = {}, onDismiss = {})
                }
            }
        }
        compose.onAllNodesWithText("This remote does not support PRs").assertCountEquals(2)
        compose.onAllNodesWithText("Add a remote to open a PR").assertCountEquals(0)
    }

    @Test
    fun binaryFileHeaderShowsBinaryInsteadOfZeroDiffStat() {
        show(binaryDiff)
        compose.onNodeWithText("assets/logo.png").assertIsDisplayed()
        compose.onNodeWithText("Binary").assertIsDisplayed()
        compose.onAllNodesWithText("+0 -0").assertCountEquals(0)
    }

    @Test
    fun narrowPhonePrimaryCommitAndPushButtonDoesNotEllipsize() {
        assertCommitAndPushDoesNotEllipsize(width = 320.dp, fontScale = 1.0f)
    }

    @Test
    fun largeFontPrimaryCommitAndPushButtonDoesNotEllipsize() {
        assertCommitAndPushDoesNotEllipsize(width = 360.dp, fontScale = 2.0f)
    }

    @Test
    fun narrowLargeFontPrimaryCommitAndPushButtonWrapsWithoutEllipsis() {
        assertCommitAndPushDoesNotEllipsize(width = 320.dp, fontScale = 2.0f)
    }

    @Config(qualifiers = "w640dp-h900dp")
    @Test
    fun wideViewportKeepsBranchAndCommitAndPushOnOneRow() {
        val openPrDirty = onMaster.copy(
            branch = "feature/wide-single-row",
            baseBranch = "main",
            defaultBranch = NonBlankString("main"),
            remoteUrl = NonBlankString("git@github.com:owner/repo.git"),
            pullRequestStatus = PullRequestStatus("open", url = NonBlankString("https://github.com/owner/repo/pull/7")),
        )
        val state = ChangesState(body = Loadable.Content(DiffContent.Available(openPrDirty, scopesOf(openPrDirty))))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.0f)) {
                FactoryTheme {
                    Box(Modifier.width(600.dp).height(800.dp)) {
                        ChangesPane(state, working = false, onRefresh = {}, onCommit = { _, _ -> }, onAction = {}, onOpenMenu = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val branchBounds = compose.onNodeWithText("feature/wide-single-row").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val actionBounds = compose.onNodeWithText("Commit and push").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val branchCenterY = (branchBounds.top + branchBounds.bottom) / 2f
        val actionCenterY = (actionBounds.top + actionBounds.bottom) / 2f
        val tolerancePx = with(compose.density) { 4.dp.toPx() }
        assertTrue(
            "expected branch and action on one row: branch=$branchBounds action=$actionBounds",
            kotlin.math.abs(branchCenterY - actionCenterY) < tolerancePx,
        )
        assertTrue(
            "expected branch to the left of action on wide row: branch=$branchBounds action=$actionBounds",
            branchBounds.right <= actionBounds.left,
        )
    }

    @Test
    fun compactImeHeightStackedBranchActionsRemainVisibleAndReadable() {
        val openPrDirty = onMaster.copy(
            branch = "feature/compact-ime-stacked-branch",
            baseBranch = "main",
            defaultBranch = NonBlankString("main"),
            remoteUrl = NonBlankString("git@github.com:owner/repo.git"),
            pullRequestStatus = PullRequestStatus("open", url = NonBlankString("https://github.com/owner/repo/pull/7")),
        )
        val state = ChangesState(body = Loadable.Content(DiffContent.Available(openPrDirty, scopesOf(openPrDirty))))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.5f)) {
                FactoryTheme {
                    Box(Modifier.width(320.dp).height(360.dp)) {
                        ChangesPane(state, working = false, onRefresh = {}, onCommit = { _, _ -> }, onAction = {}, onOpenMenu = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val viewportHeightPx = with(compose.density) { 360.dp.toPx() }
        val branchBounds = compose.onNodeWithText("feature/compact-ime-stacked-branch").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val actionNode = compose.onNodeWithText("Commit and push").assertIsDisplayed().fetchSemanticsNode()
        val actionBounds = actionNode.boundsInRoot
        assertTrue(
            "expected action row stacked below branch row: branch=$branchBounds action=$actionBounds",
            actionBounds.top >= branchBounds.bottom - 1f,
        )
        assertTrue(
            "expected stacked action inside compact 360dp viewport: action=$actionBounds viewportHeightPx=$viewportHeightPx",
            actionBounds.bottom <= viewportHeightPx + 1f,
        )
        val layouts = mutableListOf<TextLayoutResult>()
        actionNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue("expected text layout result", layouts.isNotEmpty())
        val layout = layouts.first()
        for (line in 0 until layout.lineCount) {
            assertFalse("Commit and push ellipsized on line $line in compact IME height", layout.isLineEllipsized(line))
        }
        compose.onNodeWithText("README.md").assertIsDisplayed()
    }

    private fun assertCommitAndPushDoesNotEllipsize(width: Dp, fontScale: Float) {
        val label = "Commit and push"
        val openPrDirty = onMaster.copy(
            branch = "feature/narrow",
            baseBranch = "main",
            defaultBranch = NonBlankString("main"),
            remoteUrl = NonBlankString("git@github.com:owner/repo.git"),
            pullRequestStatus = PullRequestStatus("open", url = NonBlankString("https://github.com/owner/repo/pull/7")),
        )
        val state = ChangesState(body = Loadable.Content(DiffContent.Available(openPrDirty, scopesOf(openPrDirty))))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = fontScale)) {
                FactoryTheme {
                    Box(Modifier.width(width).height(800.dp)) {
                        ChangesPane(state, working = false, onRefresh = {}, onCommit = { _, _ -> }, onAction = {}, onOpenMenu = {})
                    }
                }
            }
        }
        compose.waitForIdle()
        val node = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue("expected text layout result", layouts.isNotEmpty())
        val layout = layouts.first()
        val ellipsized = (0 until layout.lineCount).map { layout.isLineEllipsized(it) }
        val info = "width=$width fontScale=$fontScale lines=${layout.lineCount} size=${layout.size} bounds=${node.boundsInRoot} ellipsized=$ellipsized"
        for (line in 0 until layout.lineCount) {
            assertFalse("Commit and push ellipsized on line $line: $info", layout.isLineEllipsized(line))
        }
        assertEquals("all characters of '$label' must be rendered: $info", label.length, layout.getLineEnd(layout.lineCount - 1))
    }

    private fun show(diff: GitDiff, error: String? = null, onRefresh: () -> Unit = {}) = compose.setContent {
        FactoryTheme {
            Box(Modifier.height(800.dp)) {
                ChangesPane(ChangesState(body = Loadable.Content(DiffContent.Available(diff, scopesOf(diff)), refreshError = error)), working = false, onRefresh = onRefresh, onCommit = { _, _ -> }, onAction = {}, onOpenMenu = {})
            }
        }
    }
}

private val binaryPatch = """
diff --git a/assets/logo.png b/assets/logo.png
new file mode 100644
index 0000000..1234567
Binary files /dev/null and b/assets/logo.png differ
""".trimStart()

private val binaryDiff = GitDiff(
    diff = binaryPatch,
    branch = "feature/icon",
    baseBranch = "main",
    defaultBranch = NonBlankString("main"),
    files = listOf(GitDiffFile("assets/logo.png", 0, 0, "added")),
    unstagedDiff = binaryPatch,
    unstagedFiles = listOf(GitDiffFile("assets/logo.png", 0, 0, "added")),
)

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
