package dev.parthd.android.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.HomeScreen
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class HomeScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun homeDark() = compose.screenshot("home-dark") {
        val now = System.currentTimeMillis() / 1000
        val sessions = listOf(
            SessionSummary("s2", "box", "Fix the login race", SessionStatus.Working, "/work/app", now - 30),
            SessionSummary("s1", "box", "Add the Changes tab", SessionStatus.Idle, "/work/app", now - 3_600),
        )
        Box(Modifier.height(700.dp)) {
            HomeScreen(
                machines = emptyList(),
                loaded = true,
                notice = null,
                onMachine = {},
                onWake = {},
                onRetry = {},
                exportState = ExportState.Idle,
                exportOpenUnhandled = false,
                onExport = {},
                onShareExport = {},
                onOpenExport = {},
                onDismissExport = {},
                onShareDiagnostics = {},
                onLogOut = {},
                sessions = SessionsState.Loaded(listOf(ProjectGroup("box", null, "/work/app", "app", sessions))),
                onSession = {},
                onNewSession = {},
                sessionsUpdatedAt = System.currentTimeMillis() - 120_000,
            )
        }
    }
}
