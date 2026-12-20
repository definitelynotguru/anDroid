package dev.parthd.android.automations

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeDown
import java.util.concurrent.atomic.AtomicInteger
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.android.workstreams.collectShown
import dev.parthd.android.workstreams.json
import dev.parthd.protocol.Automation
import dev.parthd.protocol.CiJob
import dev.parthd.protocol.CiWorkflow
import dev.parthd.protocol.GithubAuthor
import dev.parthd.protocol.NonBlankString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h915dp")
class AutomationsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val sampleLists = AutomationLists(
        automations = listOf(
            Automation(
                id = "a1",
                name = "Nightly gate on main",
                description = NonBlankString("Checks every module nightly"),
                prompt = "Run the full test suite on main and summarize failures.",
                triggerType = "schedule",
                schedule = NonBlankString("0 2 * * *"),
                status = "active",
                privacyLevel = "private",
                model = NonBlankString("claude-sonnet-4-5"),
                reasoningEffort = "high",
                computerName = NonBlankString("build-runner"),
                runCount = 42,
                lastRunStatus = "success",
            ),
            Automation(
                id = "a2",
                name = "Triage new GitHub issues",
                description = NonBlankString("issue opened"),
                triggerType = "ci",
                status = "paused",
                privacyLevel = "private",
            ),
            Automation(
                id = "a3",
                name = "Org digest",
                description = NonBlankString("Weekly engineering summary"),
                triggerType = "slack",
                status = "active",
                privacyLevel = "organization",
                lastRunStatus = "failed",
            ),
        ),
        ciWorkflows = listOf(
            CiWorkflow(
                repoFullName = "example-org/example-repo",
                filePath = ".github/workflows/droid-review.yml",
                workflowName = "Droid Review",
                triggerEvents = listOf("pull_request_target"),
                githubUrl = NonBlankString("https://github.com/example-org/example-repo/blob/main/.github/workflows/droid-review.yml"),
                authoredBy = GithubAuthor(login = NonBlankString("example-author"), name = NonBlankString("Example Author")),
                userPermission = "write",
            ),
        ),
        ciJobs = listOf(
            CiJob(
                id = "j1",
                repoFullName = "example-org/example-repo",
                filePath = ".github/workflows/droid-review.yml",
                action = "update",
                status = "ready",
                prUrl = NonBlankString("https://github.com/example-org/example-repo/pull/7"),
                updatedAt = 1_700_000_000_000L,
            ),
        ),
        githubConnected = true,
    )

    @Test
    fun tabsSearchFilterAndDetailSheetsWorkAcrossPrivateAndShared() {
        val openedUrls = mutableListOf<String>()
        var refreshes = 0
        compose.setContent {
            FactoryTheme {
                AutomationsScreen(
                    state = CloudState.Loaded(sampleLists),
                    onRefresh = { refreshes++ },
                    onOpenWeb = { openedUrls += it },
                    clock = { 1_700_000_060_000L },
                )
            }
        }

        // Private tab is active by default with 2 items; Shared shows count 2 (1 shared automation + 1 CI workflow).
        compose.onNodeWithTag(AUTOMATIONS_TAB_PRIVATE_TAG).assertIsSelected()
        compose.onNode(
            hasTestTag(AUTOMATIONS_TAB_PRIVATE_TAG) and hasAnyDescendant(hasText("2")),
            useUnmergedTree = true,
        ).assertExists()
        compose.onNode(
            hasTestTag(AUTOMATIONS_TAB_SHARED_TAG) and hasAnyDescendant(hasText("2")),
            useUnmergedTree = true,
        ).assertExists()
        compose.onNodeWithText("Nightly gate on main").assertIsDisplayed()
        compose.onNodeWithText("Schedule · every day 02:00").assertIsDisplayed()
        compose.onNodeWithText("build-runner").assertIsDisplayed()
        compose.onNodeWithText("Triage new GitHub issues").assertIsDisplayed()
        compose.onNodeWithText("Cloud").assertIsDisplayed()
        compose.onNodeWithText("Paused").assertIsDisplayed()

        // Refresh button invokes callback.
        compose.onNodeWithTag(AUTOMATIONS_REFRESH_TAG).performClick()
        assertEquals(1, refreshes)

        // Open managed automation detail sheet and tap Open on web.
        compose.onNodeWithTag(automationRowTag("automation:a1")).performClick()
        compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Run the full test suite on main and summarize failures.").assertIsDisplayed()
        compose.onNodeWithText("claude-sonnet-4-5 · high").assertIsDisplayed()
        compose.onNodeWithText("Open on Factory web").performScrollTo().performClick()
        assertEquals(listOf("https://app.factory.ai/automations/a1"), openedUrls)

        // Dismiss detail sheet via Back.
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true).assertDoesNotExist()

        // Search retains its accessible label even when non-empty text hides the placeholder.
        compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG).assert(hasContentDescription("Search automations"))
        compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG).performTextInput("Triage")
        compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG).assert(hasContentDescription("Search automations"))
        compose.onNodeWithContentDescription("Search automations").assertIsDisplayed()
        compose.onNodeWithText("Triage new GitHub issues").assertIsDisplayed()
        compose.onNodeWithText("Nightly gate on main").assertDoesNotExist()
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithText("Nightly gate on main").assertIsDisplayed()

        // Filter sheet filters by trigger and status and resets cleanly.
        compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
        compose.onNodeWithTag(AUTOMATIONS_FILTER_SHEET_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasText("Scheduled") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .performScrollTo()
            .performClick()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Nightly gate on main").assertIsDisplayed()
        compose.onNodeWithText("Triage new GitHub issues").assertDoesNotExist()
        compose.onNodeWithText("Clear filters").performClick()
        compose.onNodeWithText("Triage new GitHub issues").assertIsDisplayed()

        compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
        compose.onNode(hasText("Paused") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .performScrollTo()
            .performClick()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Triage new GitHub issues").assertIsDisplayed()
        compose.onNodeWithText("Nightly gate on main").assertDoesNotExist()
        compose.onNodeWithText("Clear filters").performClick()
        compose.onNodeWithText("Nightly gate on main").assertIsDisplayed()

        // Switch to Shared tab: an active automation whose last run failed stays Active (matches Active filter,
        // excluded from Degraded filter) while still surfacing Last run failed in the row and Last run: Failed in detail.
        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).performClick()
        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).assertIsSelected()
        compose.onNodeWithText("Org digest").assertIsDisplayed()
        compose.onNodeWithText("Last run failed").assertIsDisplayed()
        compose.onNodeWithText("Degraded").assertDoesNotExist()

        compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
        compose.onNode(hasText("Active") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .performScrollTo()
            .performClick()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Org digest").assertIsDisplayed()

        compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
        compose.onNode(hasText("Degraded") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .performScrollTo()
            .performClick()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Org digest").assertDoesNotExist()
        compose.onAllNodesWithText("Clear filters")[0].performClick()
        compose.onNodeWithText("Org digest").assertIsDisplayed()

        compose.onNodeWithTag(automationRowTag("automation:a3")).performClick()
        compose.onNodeWithText("Active · Shared with organization").assertIsDisplayed()
        compose.onNodeWithText("Last run").assertIsDisplayed()
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()

        // Inspect CI workflow detail with recent job + PR link.
        compose.onNodeWithText("Droid Review").assertIsDisplayed()
        compose.onNodeWithText("example-org/example-repo").assertIsDisplayed()
        compose.onNodeWithTag(automationRowTag("workflow:example-org/example-repo:.github/workflows/droid-review.yml")).performClick()
        compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(".github/workflows/droid-review.yml").assertIsDisplayed()
        compose.onNodeWithText("Example Author").assertIsDisplayed()
        compose.onNodeWithText("View pull request").performScrollTo().performClick()
        compose.onNodeWithText("View on GitHub").performScrollTo().performClick()
        assertEquals(
            listOf(
                "https://app.factory.ai/automations/a1",
                "https://github.com/example-org/example-repo/pull/7",
                "https://github.com/example-org/example-repo/blob/main/.github/workflows/droid-review.yml",
            ),
            openedUrls,
        )
    }

    @Test
    fun unsafeWorkflowAndJobUrlsNeverReachOnOpenWeb() {
        val openedUrls = mutableListOf<String>()
        val lists = AutomationLists(
            automations = emptyList(),
            ciWorkflows = listOf(
                CiWorkflow(
                    repoFullName = "example-org/example-repo",
                    filePath = ".github/workflows/ci.yml",
                    workflowName = "Hostile links",
                    githubUrl = NonBlankString("javascript:alert(1)"),
                ),
                CiWorkflow(
                    repoFullName = "example-org/example-repo",
                    filePath = ".github/workflows/spoof.yml",
                    workflowName = "Spoofed host",
                    githubUrl = NonBlankString("https://github.com@evil.example/example-org/example-repo/blob/main/.github/workflows/spoof.yml"),
                ),
            ),
            ciJobs = listOf(
                CiJob(
                    id = "j-bad",
                    repoFullName = "example-org/example-repo",
                    filePath = ".github/workflows/ci.yml",
                    action = "update",
                    status = "ready",
                    prUrl = NonBlankString("http://example.com/pull/1"),
                ),
            ),
            githubConnected = true,
        )
        compose.setContent {
            FactoryTheme {
                AutomationsScreen(
                    state = CloudState.Loaded(lists),
                    onOpenWeb = { openedUrls += it },
                )
            }
        }

        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).performClick()
        compose.onNodeWithTag(automationRowTag("workflow:example-org/example-repo:.github/workflows/ci.yml")).performClick()
        compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("View on GitHub").assertDoesNotExist()
        compose.onNodeWithText("View pull request").assertDoesNotExist()
        compose.onNodeWithText("Open on Factory web").performScrollTo().performClick()
        assertEquals(listOf("https://app.factory.ai/automations"), openedUrls)

        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithTag(automationRowTag("workflow:example-org/example-repo:.github/workflows/spoof.yml")).performClick()
        compose.onNodeWithText("View on GitHub").assertDoesNotExist()
        compose.onNodeWithText("Open on Factory web").performScrollTo().performClick()
        assertEquals(listOf("https://app.factory.ai/automations", "https://app.factory.ai/automations"), openedUrls)
    }

    @Test
    fun openingSheetHidesCoveredContentFromAccessibilityAndBlocksSearchFocusUntilDismissed() {
        compose.setContent {
            FactoryTheme {
                AutomationsScreen(state = CloudState.Loaded(sampleLists))
            }
        }

        val search = compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG)
        val unmergedSearch = compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG, useUnmergedTree = true)
        search.performClick()
        search.assertIsFocused()
        search.performTextInput("Nightly")

        // Filter sheet hides underlying controls from merged accessibility semantics while staying accessible itself.
        compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(AUTOMATIONS_FILTER_SHEET_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Filter automations").assertIsDisplayed()
        compose.onNodeWithText("Scheduled").assertIsDisplayed()
        assertTrue(
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
                .fetchSemanticsNodes()
                .isNotEmpty(),
        )
        compose.onNodeWithTag(AUTOMATIONS_TAB_PRIVATE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG).assertDoesNotExist()
        compose.onNodeWithTag(automationRowTag("automation:a1")).assertDoesNotExist()
        unmergedSearch.assertIsNotFocused()

        // Focus cannot re-enter the covered search field while the sheet is open.
        unmergedSearch.requestFocus()
        compose.waitForIdle()
        unmergedSearch.assertIsNotFocused()

        // Dismissing restores underlying accessibility semantics and focus.
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertTrue(
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        compose.onNodeWithTag(AUTOMATIONS_TAB_PRIVATE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(automationRowTag("automation:a1")).assertIsDisplayed()
        search.requestFocus()
        compose.waitForIdle()
        search.assertIsFocused()

        // Detail sheet also hides underlying controls from accessibility semantics and blocks search focus until dismissed.
        compose.onNodeWithTag(automationRowTag("automation:a1")).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Run the full test suite on main and summarize failures.").assertIsDisplayed()
        assertTrue(
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
                .fetchSemanticsNodes()
                .isNotEmpty(),
        )
        compose.onNodeWithTag(AUTOMATIONS_TAB_PRIVATE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG).assertDoesNotExist()
        compose.onNodeWithTag(automationRowTag("automation:a1")).assertDoesNotExist()
        unmergedSearch.assertIsNotFocused()
        unmergedSearch.requestFocus()
        compose.waitForIdle()
        unmergedSearch.assertIsNotFocused()

        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertTrue(
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        compose.onNodeWithTag(AUTOMATIONS_TAB_PRIVATE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(automationRowTag("automation:a1")).assertIsDisplayed()
        search.requestFocus()
        compose.waitForIdle()
        search.assertIsFocused()
    }

    @Test
    fun switchingTabsAndFiltersResetsListScrollToTop() {
        val privateItems = (0 until 25).map { i ->
            Automation(
                id = "p$i",
                name = "Private automation $i",
                triggerType = "schedule",
                status = if (i % 2 == 0) "paused" else "active",
                privacyLevel = "private",
            )
        }
        val sharedItems = (0 until 25).map { i ->
            Automation(
                id = "s$i",
                name = "Shared automation $i",
                triggerType = "slack",
                status = if (i % 2 == 0) "paused" else "active",
                privacyLevel = "organization",
            )
        }
        compose.setContent {
            FactoryTheme {
                AutomationsScreen(
                    state = CloudState.Loaded(
                        AutomationLists(
                            automations = privateItems + sharedItems,
                            ciWorkflows = emptyList(),
                            ciJobs = emptyList(),
                            githubConnected = true,
                        ),
                    ),
                )
            }
        }

        // Scroll past the top of Private, then switch to Shared: list must reset to Shared item 0.
        compose.onNodeWithText("Private automation 0").assertIsDisplayed()
        compose.onNodeWithTag(AUTOMATIONS_LIST_TAG).performScrollToIndex(20)
        compose.waitForIdle()
        compose.onNodeWithText("Private automation 0").assertDoesNotExist()

        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Shared automation 0").assertIsDisplayed()

        // Scroll past the top of Shared, then apply a status filter: list must reset to the first matching item.
        compose.onNodeWithTag(AUTOMATIONS_LIST_TAG).performScrollToIndex(20)
        compose.waitForIdle()
        compose.onNodeWithText("Shared automation 0").assertDoesNotExist()

        compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
        compose.onNode(hasText("Paused") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .performScrollTo()
            .performClick()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Shared automation 0").assertIsDisplayed()
    }

    @Test
    fun managedAutomationWithComputerIdAndBlankNameShowsComputerNotCloud() {
        val lists = AutomationLists(
            automations = listOf(
                Automation(
                    id = "c1",
                    name = "Runner check",
                    triggerType = "schedule",
                    status = "active",
                    privacyLevel = "private",
                    computerId = NonBlankString("comp-99"),
                    computerName = null,
                ),
            ),
            ciWorkflows = emptyList(),
            ciJobs = emptyList(),
            githubConnected = true,
        )
        compose.setContent {
            FactoryTheme {
                AutomationsScreen(state = CloudState.Loaded(lists))
            }
        }

        compose.onNodeWithText("Computer").assertIsDisplayed()
        compose.onNodeWithText("Cloud").assertDoesNotExist()
        compose.onNodeWithTag(automationRowTag("automation:c1")).performClick()
        compose.onNodeWithText("Computer").assertIsDisplayed()
    }

    @Test
    fun removedDetailItemClearsSelectionAndDoesNotReopenWhenItemReturns() {
        var state by mutableStateOf<CloudState<AutomationLists>>(CloudState.Loaded(sampleLists))
        compose.setContent {
            FactoryTheme {
                AutomationsScreen(state = state)
            }
        }

        compose.onNodeWithTag(automationRowTag("automation:a1")).performClick()
        compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true).assertIsDisplayed()

        // Refresh removes a1; detail sheet closes and clears selectedKey.
        state = CloudState.Loaded(sampleLists.copy(automations = sampleLists.automations.filterNot { it.id == "a1" }))
        compose.waitForIdle()
        compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true).assertDoesNotExist()

        // Later poll returning a1 must not spontaneously reopen the detail sheet.
        state = CloudState.Loaded(sampleLists)
        compose.waitForIdle()
        compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun pullingTheListDownRefreshes() {
        var refreshes = 0
        compose.setContent {
            FactoryTheme {
                AutomationsScreen(
                    state = CloudState.Loaded(sampleLists),
                    onRefresh = { refreshes++ },
                )
            }
        }

        compose.onNodeWithTag(automationRowTag("automation:a1")).performTouchInput {
            swipeDown(startY = top, endY = top + 400f)
        }
        compose.waitForIdle()
        assertEquals(1, refreshes)
    }

    @Test
    fun loadingErrorRetrySignedOutAndEmptyStatesRenderCleanly() {
        var state by mutableStateOf<CloudState<AutomationLists>?>(null)
        var retries = 0
        compose.setContent {
            FactoryTheme {
                AutomationsScreen(state = state, onRefresh = { retries++ })
            }
        }

        compose.onNodeWithText("Sign in to view automations.").assertIsDisplayed()

        state = CloudState.Loading
        compose.waitForIdle()
        compose.onNodeWithText("Loading automations").assertIsDisplayed()

        state = CloudState.Failed
        compose.waitForIdle()
        compose.onNodeWithText("Couldn't load automations").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retries)

        state = CloudState.Loaded(AutomationLists(emptyList(), emptyList(), emptyList(), githubConnected = false))
        compose.waitForIdle()
        compose.onNodeWithText("No private automations yet.").assertIsDisplayed()
        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).performClick()
        compose.onNodeWithText("No shared automations yet. Connect GitHub on Factory web to scan CI workflows.").assertIsDisplayed()

        // Connected GitHub empty state and filtered empty state with Clear filters button.
        state = CloudState.Loaded(AutomationLists(emptyList(), emptyList(), emptyList(), githubConnected = true))
        compose.waitForIdle()
        compose.onNodeWithText("No shared automations yet.").assertIsDisplayed()

        compose.onNodeWithTag(AUTOMATIONS_TAB_PRIVATE_TAG).performClick()
        compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG).performTextInput("zzz")
        compose.onNodeWithText("No automations match the current filters.").assertIsDisplayed()
        compose.onNodeWithText("Clear filters").performClick()
        compose.onNodeWithText("No private automations yet.").assertIsDisplayed()
    }

    @Test
    fun returningToAutomationsPreservesSavedScrollPositionUntilFiltersChange() {
        val many = AutomationLists(
            automations = (0 until 30).map { i ->
                Automation(
                    id = "p$i",
                    name = "Private automation $i",
                    prompt = "Run task $i",
                    triggerType = "schedule",
                    schedule = NonBlankString("0 2 * * *"),
                    status = "active",
                    privacyLevel = "private",
                )
            },
            ciWorkflows = emptyList(),
            ciJobs = emptyList(),
            githubConnected = true,
        )
        var shown by mutableStateOf(true)
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            FactoryTheme {
                if (shown) {
                    holder.SaveableStateProvider("automations") {
                        AutomationsScreen(state = CloudState.Loaded(many), onRefresh = {})
                    }
                }
            }
        }
        compose.onNodeWithTag(AUTOMATIONS_LIST_TAG).performScrollToIndex(25)
        compose.waitForIdle()
        compose.onNodeWithText("Private automation 25").assertIsDisplayed()

        shown = false
        compose.waitForIdle()
        shown = true
        compose.waitForIdle()
        compose.onNodeWithText("Private automation 25").assertIsDisplayed()

        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(AUTOMATIONS_TAB_PRIVATE_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Private automation 0").assertIsDisplayed()
    }

    @Test
    fun refreshButtonRefetchesAllThreeEndpointsWithoutWaitingForPoll() = withLiveAutomationsRepo(30.seconds) { server, _, _, _, repo ->
        compose.setContent {
            FactoryTheme {
                val state = repo.collectShown()
                val refreshing by repo.refreshing.collectAsStateWithLifecycle(repo.isRefreshing)
                AutomationsScreen(state = state, refreshing = refreshing, onRefresh = repo::refresh)
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTextSafe("Live scheduled check") }
        compose.onNodeWithText("Live scheduled check").assertIsDisplayed()
        val beforeRefresh = server.requestCount
        assertTrue(beforeRefresh >= 3)

        // With a 30s poll interval, only a working refresh click can trigger three more requests within 5s.
        compose.onNodeWithTag(AUTOMATIONS_REFRESH_TAG).performClick()
        compose.waitUntil(5_000) { server.requestCount >= beforeRefresh + 3 }
    }

    @Test
    fun leavingScreenHidesFeedAndStopsPeriodicPolling() = withLiveAutomationsRepo(200.milliseconds) { server, client, inFlight, admitted, repo ->
        var shown by mutableStateOf(true)
        compose.setContent {
            FactoryTheme {
                if (shown) {
                    val state = repo.collectShown()
                    val refreshing by repo.refreshing.collectAsStateWithLifecycle(repo.isRefreshing)
                    AutomationsScreen(state = state, refreshing = refreshing, onRefresh = repo::refresh)
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTextSafe("Live scheduled check") }
        // Observe at least one periodic poll (initial 3 + periodic 3) before hiding.
        compose.waitUntil(5_000) { server.requestCount >= 6 && admitted.get() >= 6 }

        shown = false
        compose.waitForIdle()
        // Drain any call that passed the ticket interceptor right before hide().
        compose.waitUntil(5_000) {
            client.dispatcher.runningCallsCount() == 0 &&
                client.dispatcher.queuedCallsCount() == 0 &&
                inFlight.get() == 0
        }
        val afterHide = server.requestCount
        val admittedAfterHide = admitted.get()
        Thread.sleep(600)
        assertEquals(admittedAfterHide, admitted.get())
        assertEquals(afterHide, server.requestCount)
    }

    private fun withLiveAutomationsRepo(
        interval: Duration,
        block: (MockWebServer, OkHttpClient, AtomicInteger, AtomicInteger, AutomationsRepository) -> Unit,
    ) {
        val inFlight = AtomicInteger(0)
        val admitted = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                inFlight.incrementAndGet()
                return try {
                    when (request.target) {
                        "/api/v0/automations" -> json(
                            """{"automations":[{"id":"live1","name":"Live scheduled check","triggerType":"schedule","schedule":"0 2 * * *","status":"active","privacyLevel":"private"}]}""",
                        )
                        "/api/v0/automations/ci/scan" -> json("""{"workflows":[],"integration":{"connected":true}}""")
                        "/api/v0/automations/ci/jobs" -> json("""{"jobs":[]}""")
                        else -> json("{}", code = 404)
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        server.start()
        val client = OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                admitted.incrementAndGet()
                chain.proceed(chain.request())
            }
            .build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val repo = AutomationsRepository(
            scope = scope,
            credentials = CredentialSource { Credential.ApiKey("k") },
            client = client,
            baseUrl = server.url("/").toString().removeSuffix("/"),
            interval = interval,
        )
        try {
            block(server, client, inFlight, admitted, repo)
        } finally {
            repo.close()
            scope.cancel()
            server.close()
        }
    }

    @Test
    fun sidebarShowsAutomationsRowBetweenNewSessionAndSearch() {
        var clicked = 0
        compose.setContent {
            FactoryTheme {
                Sidebar(
                    sessions = SessionsState.Loaded(emptyList()),
                    account = Account("user@example.com"),
                    connection = Connection.One("workstation-01"),
                    inboxCount = 0,
                    onToggle = {},
                    onNewSession = {},
                    onSearch = {},
                    onMissions = {},
                    onInbox = {},
                    onSession = {},
                    onAccount = {},
                    onSettings = {},
                    onAutomations = { clicked++ },
                    selectedAutomations = true,
                )
            }
        }
        val newSessionBounds = compose.onNodeWithText("New Session").fetchSemanticsNode().boundsInRoot
        val automationsNode = compose.onNodeWithText("Automations")
        val automationsBounds = automationsNode.fetchSemanticsNode().boundsInRoot
        val searchBounds = compose.onNodeWithText("Search").fetchSemanticsNode().boundsInRoot

        assertTrue("Automations must sit below New Session", automationsBounds.top >= newSessionBounds.bottom)
        assertTrue("Automations must sit above Search", automationsBounds.bottom <= searchBounds.top)
        automationsNode.assertIsSelected()
        automationsNode.performClick()
        assertEquals(1, clicked)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextSafe(text: String): Boolean =
        runCatching { onNodeWithText(text).fetchSemanticsNode(); true }.getOrDefault(false)
}
