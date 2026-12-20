package dev.parthd.android.screens

import dev.parthd.android.MachineId
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.Screen
import dev.parthd.android.SidebarState
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.workstreams.Reach
import dev.parthd.android.workstreams.WorkstreamScreen
import dev.parthd.android.workstreams.workstreamTabTag
import dev.parthd.protocol.MachineTarget
import dev.parthd.protocol.SessionRef
import dev.parthd.protocol.Workstream
import dev.parthd.protocol.WorkstreamMachine
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkstreamSettings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The Workstreams sidebar section, the Workstream screen and the This workstream sheet at a phone's and a tablet's size,
 * written to build/screenshots/workstreams for comparison with artboards B, AA, AB and Tablet B.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkstreamsScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val nowMs = System.currentTimeMillis()
    private val now = nowMs / 1000
    private val day = 86_400_000L
    private val lighthouse = Workstream(
        SessionRef("o1", NonBlankString("Lighthouse"), "idle", computerId = "cloud-1", privacyLevel = "private", createdAt = nowMs - 6 * day, updatedAt = nowMs - 6 * day, factoryCredits = 150.0),
        listOf(SessionRef("a1", NonBlankString("Lighthouse codebase"), "running", computerId = "cloud-2", updatedAt = nowMs - 180_000, factoryCredits = 850.0)),
        WorkstreamSettings(
            symbol = "terminal",
            cloudSync = "on",
            agentModel = "Auto Model",
            agentReasoningEffort = "none",
            defaultMachineLabel = "dock-environment",
            machines = listOf(WorkstreamMachine("dock-environment", MachineTarget.Template("t1"))),
        ),
    )
    private val beacon = Workstream(
        SessionRef("o2", NonBlankString("Beacon"), "idle", hostId = "host-1", updatedAt = nowMs - 8 * day),
        listOf(SessionRef("a2", NonBlankString("Beacon docs"), "idle"), SessionRef("a3", NonBlankString("Beacon tests"), "idle"), SessionRef("a4", NonBlankString("Beacon release"), "idle")),
        WorkstreamSettings(symbol = "flask-conical"),
    )
    private val workstreams = CloudState.Loaded(listOf(lighthouse, beacon))
    private val sessions = SessionsState.Loaded(
        listOf(
            ProjectGroup(
                MachineId("box"), null, "/work/app", "app",
                listOf(
                    SessionSummary("s2", MachineId("box"), "Fix the login race", SessionStatus.Unread, "/work/app", now - 30),
                    SessionSummary("s1", MachineId("box"), "Add the Changes tab", SessionStatus.Idle, "/work/app", now - 7_200),
                ),
            ),
        ),
    )

    private fun reach(session: SessionRef): Reach = if (session.id == "a1") Reach.Ready(MachineId("box"), "Workstation") else Reach.NotListed

    private fun shot(name: String, width: Int, height: Int, dark: Boolean, sidebar: SidebarState, stack: NavStack, prepare: () -> Unit = {}) =
        compose.screenshot(name, dark = dark, dir = File("build/screenshots/workstreams"), width = width.dp, prepare = { prepare() }) {
            Box(Modifier.size(width.dp, height.dp)) {
                AdaptiveNav(
                    router = remember(stack) { NavRouter(stack) },
                    sidebarState = remember { sidebar },
                    sidebar = { toggle -> ShotSidebar(sessions, toggle, workstreams = workstreams, selectedWorkstream = (stack.top as? Screen.Workstream)?.id) },
                    home = {},
                    screen = {
                        WorkstreamScreen(workstreams, "o1", "Lighthouse", ::reach, chatMachine = null, onBack = {}, onOpen = {}, orchestratorChat = {})
                    },
                )
            }
        }

    private val open = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", null)))

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phoneSidebar() = shot("w412-sidebar-dark", 412, 915, true, SidebarState(drawerOpen = true), NavStack())

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phoneOrchestrator() = shot("w412-workstream-dark", 412, 915, true, SidebarState(), open)

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phoneAgent() = shot("w412-workstream-agent-dark", 412, 915, true, SidebarState(), open) {
        compose.onNodeWithTag(workstreamTabTag("a1")).performClick()
    }

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun phoneSheet() = shot("w412-this-workstream-dark", 412, 915, true, SidebarState(), open) {
        compose.onNodeWithContentDescription("This workstream").performClick()
    }

    @Test @Config(qualifiers = "w640dp-h400dp")
    fun landscapeSidebarWithMoreOpen() = shot("w640-sidebar-more-dark", 640, 400, true, SidebarState(drawerOpen = true), open) {
        compose.onNodeWithText("More").performClick()
    }

    @Test @Config(qualifiers = "w640dp-h400dp")
    fun landscapeSidebarScrolledToProjects() = shot("w640-sidebar-projects-dark", 640, 400, true, SidebarState(drawerOpen = true), open) {
        compose.onNodeWithText("More").performClick()
        compose.onNodeWithText("Add the Changes tab").performScrollTo()
    }

    @Test @Config(qualifiers = "w1280dp-h800dp")
    fun tabletSidebar() = shot("w1280-sidebar-light", 1280, 800, false, SidebarState(), open)

    @Test @Config(qualifiers = "w1280dp-h800dp")
    fun tabletSheet() = shot("w1280-this-workstream-light", 1280, 800, false, SidebarState(), open) {
        compose.onNodeWithContentDescription("This workstream").performClick()
    }
}
