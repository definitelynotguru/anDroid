package dev.parthd.android.home

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HomeScreenTest {
    @get:Rule val compose = createComposeRule()

    private var exportState by mutableStateOf<ExportState>(ExportState.Idle)
    private var logOuts = 0
    private var refreshes = 0
    private val opened = mutableListOf<String>()

    private fun session(id: String, title: String, updatedAt: Long) =
        SessionSummary(id, "box", title, SessionStatus.Idle, "/work/app", updatedAt)

    private fun showHome(sessions: SessionsState = SessionsState.Loading, updatedAt: Long? = null) = compose.setContent {
        FactoryTheme {
            Box(Modifier.size(400.dp, 800.dp)) {
                HomeScreen(
                    machines = emptyList(),
                    loaded = true,
                    notice = null,
                    onMachine = {},
                    onWake = {},
                    onRetry = {},
                    exportState = exportState,
                    exportOpenUnhandled = false,
                    onExport = {},
                    onShareExport = {},
                    onOpenExport = {},
                    onDismissExport = { exportState = ExportState.Idle },
                    onShareDiagnostics = {},
                    onLogOut = { logOuts++ },
                    sessions = sessions,
                    onSession = { opened += it.id },
                    onNewSession = {},
                    sessionsUpdatedAt = updatedAt,
                    onRefresh = { refreshes++ },
                )
            }
        }
    }

    @Test
    fun logOutAsksBeforeSigningOut() {
        showHome()
        compose.onNodeWithText("Log out").performClick()
        assertEquals(0, logOuts)
        compose.onNodeWithText("Log out?").assertIsDisplayed()

        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(0, logOuts)

        compose.onNodeWithText("Log out").performClick()
        compose.onAllNodesWithText("Log out")[1].performClick()
        assertEquals(1, logOuts)
    }

    @Test
    fun theExportBannerDismissesItselfAfterFiveSeconds() {
        exportState = ExportState.Done("anDroid-logs.zip", Uri.parse("content://downloads/1"))
        compose.mainClock.autoAdvance = false
        showHome()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Saved to Download/anDroid/anDroid-logs.zip").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(4_000)
        compose.onNodeWithText("Saved to Download/anDroid/anDroid-logs.zip").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithText("Saved to Download/anDroid/anDroid-logs.zip").assertDoesNotExist()
    }

    @Test
    fun theNewestSessionIsPinnedToResumeAndTheListShowsItsAge() {
        val nowMillis = System.currentTimeMillis()
        val newest = session("s2", "Newest work", nowMillis / 1000)
        val older = session("s1", "Older work", nowMillis / 1000 - 600)
        showHome(SessionsState.Loaded(listOf(ProjectGroup("box", null, "/work/app", "app", listOf(newest, older)))), updatedAt = nowMillis - 120_000)
        compose.onNodeWithText("RESUME").assertIsDisplayed()
        compose.onNodeWithText("Updated 2m ago").assertIsDisplayed()
        compose.onAllNodesWithText("Newest work")[0].performClick()
        assertEquals(listOf("s2"), opened)
    }

    @Test
    fun pullingTheListDownRefreshes() {
        showHome(SessionsState.Loaded(emptyList()))
        compose.onNodeWithText("MACHINES").performTouchInput { swipeDown(startY = top, endY = top + 400f) }
        compose.waitForIdle()
        assertEquals(1, refreshes)
    }
}
