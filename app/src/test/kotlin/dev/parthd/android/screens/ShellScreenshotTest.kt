package dev.parthd.android.screens

import dev.parthd.android.MachineId
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavRouter
import dev.parthd.android.SidebarState
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The shell at the four window classes, in dark and light, written to build/screenshots/shell for comparison with the
 * Paper artboards: the New session screen as it opens, then with the drawer open below 840dp or the sidebar collapsed above.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShellScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val now = System.currentTimeMillis() / 1000
    private val sessions = SessionsState.Loaded(
        listOf(
            ProjectGroup(
                MachineId("box"), null, "/work/app", "app",
                listOf(
                    SessionSummary("s2", MachineId("box"), "Fix the login race", SessionStatus.Working, "/work/app", now - 30),
                    SessionSummary("s1", MachineId("box"), "Add the Changes tab", SessionStatus.Unread, "/work/app", now - 3_600),
                    SessionSummary("s3", MachineId("box"), "Tidy the settings store", SessionStatus.Idle, "/work/app", now - 86_400),
                ),
            ),
            ProjectGroup(
                MachineId("box"), null, "/work/site", "site",
                listOf(SessionSummary("s4", MachineId("box"), "Ship the pricing page", SessionStatus.Idle, "/work/site", now - 172_800)),
            ),
        ),
    )
    private val machine = MachineUi(Machine(MachineId("box"), "Workstation", Kind.BYOM, "", "", listOf("/work/app"), null, ConnectionMode.RELAY), MachineStatus.Online)

    private fun shot(size: String, width: Int, height: Int, state: String, dark: Boolean, sidebar: SidebarState) =
        compose.screenshot("$size-$state-${if (dark) "dark" else "light"}", dark = dark, dir = File("build/screenshots/shell"), width = width.dp) {
            Box(Modifier.size(width.dp, height.dp)) {
                AdaptiveNav(
                    router = remember { NavRouter() },
                    sidebarState = remember { sidebar },
                    sidebar = { toggle -> ShotSidebar(sessions, toggle) },
                    home = { ShotNewSession(machine) },
                    screen = {},
                )
            }
        }

    @Test @Config(qualifiers = "w412dp-h915dp") fun compactDark() = shot("w412", 412, 915, "new-session", true, SidebarState())
    @Test @Config(qualifiers = "w412dp-h915dp") fun compactLight() = shot("w412", 412, 915, "new-session", false, SidebarState())
    @Test @Config(qualifiers = "w412dp-h915dp") fun compactDrawerDark() = shot("w412", 412, 915, "sidebar-open", true, SidebarState(drawerOpen = true))
    @Test @Config(qualifiers = "w412dp-h915dp") fun compactDrawerLight() = shot("w412", 412, 915, "sidebar-open", false, SidebarState(drawerOpen = true))

    @Test @Config(qualifiers = "w673dp-h841dp") fun mediumDark() = shot("w673", 673, 841, "new-session", true, SidebarState())
    @Test @Config(qualifiers = "w673dp-h841dp") fun mediumLight() = shot("w673", 673, 841, "new-session", false, SidebarState())
    @Test @Config(qualifiers = "w673dp-h841dp") fun mediumDrawerDark() = shot("w673", 673, 841, "sidebar-open", true, SidebarState(drawerOpen = true))
    @Test @Config(qualifiers = "w673dp-h841dp") fun mediumDrawerLight() = shot("w673", 673, 841, "sidebar-open", false, SidebarState(drawerOpen = true))

    @Test @Config(qualifiers = "w841dp-h673dp") fun expandedDark() = shot("w841", 841, 673, "sidebar-open", true, SidebarState())
    @Test @Config(qualifiers = "w841dp-h673dp") fun expandedLight() = shot("w841", 841, 673, "sidebar-open", false, SidebarState())
    @Test @Config(qualifiers = "w841dp-h673dp") fun expandedCollapsedDark() = shot("w841", 841, 673, "new-session", true, SidebarState(collapsed = true))
    @Test @Config(qualifiers = "w841dp-h673dp") fun expandedCollapsedLight() = shot("w841", 841, 673, "new-session", false, SidebarState(collapsed = true))

    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeDark() = shot("w1280", 1280, 800, "sidebar-open", true, SidebarState())
    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeLight() = shot("w1280", 1280, 800, "sidebar-open", false, SidebarState())
    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeCollapsedDark() = shot("w1280", 1280, 800, "new-session", true, SidebarState(collapsed = true))
    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeCollapsedLight() = shot("w1280", 1280, 800, "new-session", false, SidebarState(collapsed = true))
}
