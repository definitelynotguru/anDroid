package dev.parthd.android.screens

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.LocalSidebarToggle
import dev.parthd.android.automations.AUTOMATIONS_DETAIL_SHEET_TAG
import dev.parthd.android.automations.AUTOMATIONS_FILTER_SHEET_TAG
import dev.parthd.android.automations.AUTOMATIONS_FILTER_TAG
import dev.parthd.android.automations.AUTOMATIONS_REFRESH_TAG
import dev.parthd.android.automations.AUTOMATIONS_SEARCH_TAG
import dev.parthd.android.automations.AUTOMATIONS_TAB_PRIVATE_TAG
import dev.parthd.android.automations.AUTOMATIONS_TAB_SHARED_TAG
import dev.parthd.android.automations.AutomationLists
import dev.parthd.android.automations.AutomationsScreen
import dev.parthd.android.automations.automationRowTag
import dev.parthd.android.cloud.CloudState
import dev.parthd.protocol.Automation
import dev.parthd.protocol.CiJob
import dev.parthd.protocol.CiWorkflow
import dev.parthd.protocol.GithubAuthor
import dev.parthd.protocol.NonBlankString
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w640dp-h640dp-xxhdpi")
class AutomationsLayoutGauntletTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val lists = AutomationLists(
        automations = listOf(
            Automation(
                id = "a1",
                name = "Nightly gate on main with long descriptive title for wrapping checks",
                description = NonBlankString("Runs the full verification suite overnight"),
                prompt = "Run all build, lint, and unit test gates and report regressions.",
                triggerType = "schedule",
                schedule = NonBlankString("0 2 * * *"),
                status = "active",
                privacyLevel = "private",
                model = NonBlankString("claude-sonnet-4-5"),
                reasoningEffort = "high",
                computerName = NonBlankString("build-runner-01"),
                runCount = 19,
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
                name = "Organization release readiness check",
                description = NonBlankString("Runs before release cut"),
                triggerType = "webhook",
                status = "degraded",
                privacyLevel = "organization",
                lastRunStatus = "failed",
            ),
        ),
        ciWorkflows = listOf(
            CiWorkflow(
                repoFullName = "example-organization/very-long-service-repository-name",
                filePath = ".github/workflows/droid-review.yml",
                workflowName = "Droid Review",
                triggerEvents = listOf("pull_request_target"),
                githubUrl = NonBlankString("https://github.com/example-organization/very-long-service-repository-name/blob/main/.github/workflows/droid-review.yml"),
                authoredBy = GithubAuthor(login = NonBlankString("example-author"), name = NonBlankString("Example Author")),
                userPermission = "write",
            ),
        ),
        ciJobs = listOf(
            CiJob(
                id = "j1",
                repoFullName = "example-organization/very-long-service-repository-name",
                filePath = ".github/workflows/droid-review.yml",
                action = "update",
                status = "ready",
                prUrl = NonBlankString("https://github.com/example-organization/very-long-service-repository-name/pull/42"),
                updatedAt = 1_700_000_000_000L,
            ),
        ),
        githubConnected = true,
    )

    @Test
    fun loadedPrivateSharedFilterAndDetailSheetPassGauntlet() {
        compose.runLayoutGauntlet(
            profiles = LayoutProfile.Standard,
            content = {
                CompositionLocalProvider(LocalSidebarToggle provides {}) {
                    AutomationsScreen(
                        state = CloudState.Loaded(lists),
                        onRefresh = {},
                        onOpenWeb = {},
                        clock = { 1_700_000_060_000L },
                    )
                }
            },
        ) {
            val header = listOf(
                control("Automations title", compose.onNodeWithText("Automations"), minWidth = 48.dp, minHeight = 20.dp),
                control("Refresh button", compose.onNodeWithTag(AUTOMATIONS_REFRESH_TAG), minWidth = 44.dp, minHeight = 44.dp),
            )
            assertNoRowOverlap(header)

            val tabs = listOf(
                control("Private tab", compose.onNodeWithTag(AUTOMATIONS_TAB_PRIVATE_TAG), minWidth = 44.dp, minHeight = 44.dp),
                control("Shared tab", compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG), minWidth = 44.dp, minHeight = 44.dp),
            )
            assertNoRowOverlap(tabs)

            val searchRow = listOf(
                control("Search field", compose.onNodeWithTag(AUTOMATIONS_SEARCH_TAG), minWidth = 100.dp, minHeight = 44.dp),
                control("Filter button", compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG), minWidth = 44.dp, minHeight = 44.dp),
            )
            assertNoRowOverlap(searchRow)

            assertHorizontallyInViewport("Private row 1", compose.onNodeWithTag(automationRowTag("automation:a1")), minWidth = 200.dp, minHeight = 48.dp)

            // Open detail sheet on Private row and verify bounds inside viewport.
            compose.onNodeWithTag(automationRowTag("automation:a1")).performClick()
            compose.waitForIdle()
            assertHorizontallyInViewport("Detail sheet", compose.onNodeWithTag(AUTOMATIONS_DETAIL_SHEET_TAG, useUnmergedTree = true), minWidth = 200.dp, minHeight = 100.dp)
            control("Open on web", compose.onNodeWithText("Open on Factory web"), minWidth = 80.dp, minHeight = 36.dp, scrollTo = true)
            this@AutomationsLayoutGauntletTest.compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()

            // Open filter sheet and verify bounds inside viewport.
            compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
            compose.waitForIdle()
            assertHorizontallyInViewport("Filter sheet", compose.onNodeWithTag(AUTOMATIONS_FILTER_SHEET_TAG, useUnmergedTree = true), minWidth = 200.dp, minHeight = 100.dp)
            control("Filter sheet title", compose.onNodeWithText("Filter automations"), minWidth = 80.dp, minHeight = 18.dp, scrollTo = true)
            this@AutomationsLayoutGauntletTest.compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()

            // Switch to Shared tab and verify long repo name stays inside viewport without overlap.
            compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).performClick()
            compose.waitForIdle()
            assertHorizontallyInViewport(
                "Shared workflow row",
                compose.onNodeWithTag(automationRowTag("workflow:example-organization/very-long-service-repository-name:.github/workflows/droid-review.yml")),
                minWidth = 200.dp,
                minHeight = 48.dp,
            )
        }
    }

    @Test
    fun emptyAndErrorStatesPassGauntlet() {
        compose.runLayoutGauntlet(
            profiles = LayoutProfile.Standard,
            content = {
                CompositionLocalProvider(LocalSidebarToggle provides {}) {
                    AutomationsScreen(state = CloudState.Failed, onRefresh = {})
                }
            },
        ) {
            control("Error text", compose.onNodeWithText("Couldn't load automations"), minWidth = 80.dp, minHeight = 16.dp)
            control("Retry button", compose.onNodeWithText("Retry"), minWidth = 48.dp, minHeight = 44.dp)
        }
    }

    @Test
    fun emptyLoadedStatePassesGauntlet() {
        compose.runLayoutGauntlet(
            profiles = LayoutProfile.Standard,
            content = {
                CompositionLocalProvider(LocalSidebarToggle provides {}) {
                    AutomationsScreen(
                        state = CloudState.Loaded(AutomationLists(emptyList(), emptyList(), emptyList(), githubConnected = true)),
                        onRefresh = {},
                    )
                }
            },
        ) {
            control("Empty private text", compose.onNodeWithText("No private automations yet."), minWidth = 80.dp, minHeight = 16.dp)
        }
    }
}
