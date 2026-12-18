package dev.parthd.android.automations

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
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
import kotlin.time.Duration.Companion.hours

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h915dp")
class AutomationsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val sampleLists = AutomationLists(
        automations = listOf(
            Automation(
                id = "a1",
                name = "Nightly gate on main",
                description = "Checks every module nightly",
                prompt = "Run the full test suite on main and summarize failures.",
                triggerType = "schedule",
                schedule = "0 2 * * *",
                status = "active",
                privacyLevel = "private",
                model = "claude-sonnet-4-5",
                reasoningEffort = "high",
                computerName = "build-runner",
                runCount = 42,
                lastRunStatus = "success",
            ),
            Automation(
                id = "a2",
                name = "Triage new GitHub issues",
                description = "issue opened",
                triggerType = "ci",
                status = "paused",
                privacyLevel = "private",
            ),
            Automation(
                id = "a3",
                name = "Org digest",
                description = "Weekly engineering summary",
                triggerType = "slack",
                status = "degraded",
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
                githubUrl = "https://github.com/example-org/example-repo/blob/main/.github/workflows/droid-review.yml",
                authoredBy = GithubAuthor(login = "example-author", name = "Example Author"),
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
                prUrl = "https://github.com/example-org/example-repo/pull/7",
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

        // Search filters private rows and clear restores them.
        compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG).performTextInput("Triage")
        compose.onNodeWithText("Triage new GitHub issues").assertIsDisplayed()
        compose.onNodeWithText("Nightly gate on main").assertDoesNotExist()
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithText("Nightly gate on main").assertIsDisplayed()

        // Filter sheet filters by status and resets cleanly.
        compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
        compose.onNodeWithTag(AUTOMATIONS_FILTER_SHEET_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasText("Paused") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performScrollTo().performClick()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Triage new GitHub issues").assertIsDisplayed()
        compose.onNodeWithText("Nightly gate on main").assertDoesNotExist()
        compose.onNodeWithText("Clear filters").performClick()
        compose.onNodeWithText("Nightly gate on main").assertIsDisplayed()

        // Switch to Shared tab and inspect CI workflow detail with recent job + PR link.
        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).performClick()
        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).assertIsSelected()
        compose.onNodeWithText("Org digest").assertIsDisplayed()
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
    }

    @Test
    fun repositoryLifecycleShowsHidesAndRefreshesThroughCollectShown() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
                "/api/v0/automations" -> json(
                    """{"automations":[{"id":"live1","name":"Live scheduled check","triggerType":"schedule","schedule":"0 2 * * *","status":"active","privacyLevel":"private"}]}""",
                )
                "/api/v0/automations/ci/scan" -> json("""{"workflows":[],"integration":{"connected":true}}""")
                "/api/v0/automations/ci/jobs" -> json("""{"jobs":[]}""")
                else -> json("{}", code = 404)
            }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val repo = AutomationsRepository(
            scope = scope,
            credentials = CredentialSource { Credential.ApiKey("k") },
            client = OkHttpClient(),
            baseUrl = server.url("/").toString().removeSuffix("/"),
            interval = 1.hours,
        )
        var shown by mutableStateOf(true)
        try {
            compose.setContent {
                FactoryTheme {
                    if (shown) {
                        val state = repo.collectShown()
                        val refreshing by repo.refreshing.collectAsStateWithLifecycle(repo.isRefreshing)
                        AutomationsScreen(state = state, refreshing = refreshing, onRefresh = repo::refresh)
                    }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTextSafe("Live scheduled check")
            }
            compose.onNodeWithText("Live scheduled check").assertIsDisplayed()
            assertTrue(server.requestCount >= 3)

            shown = false
            compose.waitForIdle()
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
