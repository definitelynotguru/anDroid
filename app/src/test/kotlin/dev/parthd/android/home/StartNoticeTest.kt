package dev.parthd.android.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.HomeSheet
import dev.parthd.android.StartNotice
import dev.parthd.android.chat.NewSessionState
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.missions.MissionDraft
import dev.parthd.android.missions.NewMissionState
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.startNotices
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StartNoticeTest {
    @get:Rule val compose = createComposeRule()

    private val draft = MissionDraft("box", "/work/shop", "Checkout", "Rebuild the checkout.")

    @Test
    fun aStartThatEndsWhileItsSheetIsClosedBecomesANotice() {
        val session = NewSessionState.Failed("The machine is not connected.")
        val mission = NewMissionState.Failed("You are signed out.")
        assertEquals(
            listOf(StartNotice.SessionFailed("The machine is not connected."), StartNotice.MissionFailed("You are signed out.")),
            startNotices(session, mission, open = null),
        )
        assertEquals(listOf(StartNotice.MissionNotReady), startNotices(NewSessionState.Idle, NewMissionState.NotReady(draft, "Not ready."), open = null))
    }

    @Test
    fun aStartThatEndsInItsOpenSheetIsNoNotice() {
        assertEquals(emptyList<StartNotice>(), startNotices(NewSessionState.Failed("Gone."), NewMissionState.Idle, open = HomeSheet.NewSession))
        assertEquals(emptyList<StartNotice>(), startNotices(NewSessionState.Idle, NewMissionState.Failed("Gone."), open = HomeSheet.NewMission))
        assertEquals(emptyList<StartNotice>(), startNotices(NewSessionState.Idle, NewMissionState.NotReady(draft, "Not ready."), open = HomeSheet.NewMission))
        assertEquals(emptyList<StartNotice>(), startNotices(NewSessionState.Creating, NewMissionState.Starting, open = null))
    }

    @Test
    fun homeShowsEachNoticeWithItsReasonAndOpen() {
        val opened = mutableListOf<StartNotice>()
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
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
                        sessions = SessionsState.Loading,
                        onSession = {},
                        onNewSession = {},
                        startNotices = listOf(StartNotice.SessionFailed("The machine is not connected."), StartNotice.MissionNotReady),
                        onOpenStart = { opened += it },
                    )
                }
            }
        }
        compose.onNodeWithText("Could not start the session. The machine is not connected.").assertIsDisplayed()
        compose.onNodeWithText("Repository not agent-ready").assertIsDisplayed()
        compose.onAllNodesWithText("Open")[1].performClick()
        assertEquals(listOf<StartNotice>(StartNotice.MissionNotReady), opened)
    }
}
