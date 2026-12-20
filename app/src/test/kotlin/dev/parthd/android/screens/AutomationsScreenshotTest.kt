package dev.parthd.android.screens

import dev.parthd.android.MachineId
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.Screen
import dev.parthd.android.SidebarState
import dev.parthd.android.automations.AUTOMATIONS_FILTER_TAG
import dev.parthd.android.automations.AUTOMATIONS_TAB_SHARED_TAG
import dev.parthd.android.automations.AutomationLists
import dev.parthd.android.automations.AutomationsScreen
import dev.parthd.android.automations.automationRowTag
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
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
import java.io.File

/**
 * Automations screen (artboard K) and Sidebar drawer with Automations row (artboard B) at 412x915
 * in dark and light themes, written to build/screenshots/automations for visual review.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AutomationsScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val dir = File("build/screenshots/automations")
    private val nowSeconds = System.currentTimeMillis() / 1000

    private val lists = AutomationLists(
        automations = listOf(
            Automation(
                id = "a1",
                name = "Nightly gate on main",
                description = NonBlankString("Runs the full test and lint gate overnight"),
                prompt = "Run the full verification gate on main and summarize any failures.",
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
                status = "active",
                privacyLevel = "private",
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
                updatedAt = (nowSeconds - 180) * 1000L,
            ),
        ),
        githubConnected = true,
    )

    private val sessions = SessionsState.Loaded(
        listOf(
            ProjectGroup(
                MachineId("box"),
                null,
                "/work/app",
                "app",
                listOf(
                    SessionSummary("s1", MachineId("box"), "Fix queued discard on Stop", SessionStatus.WaitingForYou, "/work/app", nowSeconds - 120),
                    SessionSummary("s2", MachineId("box"), "Add WebSocket pings", SessionStatus.Idle, "/work/app", nowSeconds - 7_200),
                ),
            ),
        ),
    )

    private fun shot(
        name: String,
        dark: Boolean,
        sidebar: SidebarState = SidebarState(),
        prepare: () -> Unit = {},
    ) = compose.screenshot(name, dark = dark, dir = dir, width = 412.dp, prepare = { prepare() }) {
        Box(Modifier.size(412.dp, 915.dp)) {
            val router = remember { NavRouter(NavStack(listOf(Screen.Automations))) }
            AdaptiveNav(
                router = router,
                sidebarState = sidebar,
                sidebar = { toggle ->
                    Sidebar(
                        sessions = sessions,
                        account = Account("Example User"),
                        connection = Connection.One("workstation-01"),
                        inboxCount = 0,
                        onToggle = toggle,
                        onNewSession = {},
                        onSearch = {},
                        onMissions = {},
                        onInbox = {},
                        onSession = {},
                        onAccount = {},
                        onSettings = {},
                        onAutomations = {},
                        selectedAutomations = true,
                    )
                },
                home = {},
                screen = {
                    AutomationsScreen(
                        state = CloudState.Loaded(lists),
                        onRefresh = {},
                        onOpenWeb = {},
                        clock = { nowSeconds * 1000L },
                    )
                },
            )
        }
    }

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phonePrivateDark() = shot("w412-automations-private-dark", dark = true)

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phonePrivateLight() = shot("w412-automations-private-light", dark = false)

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phoneSharedDark() = shot("w412-automations-shared-dark", dark = true) {
        compose.onNodeWithTag(AUTOMATIONS_TAB_SHARED_TAG).performClick()
    }

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phoneDetailDark() = shot("w412-automations-detail-dark", dark = true) {
        compose.onNodeWithTag(automationRowTag("automation:a1")).performClick()
    }

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phoneFilterDark() = shot("w412-automations-filter-dark", dark = true) {
        compose.onNodeWithTag(AUTOMATIONS_FILTER_TAG).performClick()
    }

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phoneSidebarDark() = shot("w412-sidebar-automations-dark", dark = true, sidebar = SidebarState(drawerOpen = true))
}
