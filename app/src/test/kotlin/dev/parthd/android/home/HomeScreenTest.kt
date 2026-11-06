package dev.parthd.android.home

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.parthd.android.ui.components.PullToRefresh
import dev.parthd.android.ui.components.PULL_INDICATOR_TAG
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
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
    private var inboxOpens = 0

    private fun session(id: String, title: String, updatedAt: Long) =
        SessionSummary(id, "box", title, SessionStatus.Idle, "/work/app", updatedAt)

    private fun showHome(
        sessions: SessionsState = SessionsState.Loading,
        updatedAt: Long? = null,
        inboxCount: Int = 0,
        inbox: StateFlow<List<PendingRequest>>? = null,
    ) = compose.setContent {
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
                    inboxCount = inbox?.collectAsState()?.value?.size ?: inboxCount,
                    onInbox = { inboxOpens++ },
                )
            }
        }
    }

    @Test
    fun theInboxRowCountsWaitingRequestsAndOpensTheInbox() {
        showHome(inboxCount = 2)
        compose.onNodeWithText("2 waiting").assertIsDisplayed()
        compose.onNodeWithText("Inbox").performClick()
        assertEquals(1, inboxOpens)
    }

    @Test
    fun theInboxCountFollowsWhatTheBrokerHolds() {
        val broker = ApprovalsBroker()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val request = PermissionRequest("s1", "r1", options = listOf(PermissionOption("Yes, allow", "proceed_once")))
            scope.async { broker.handlersFor("cachyos").onPermission(request) }
            val onAevum = scope.async { broker.handlersFor("aevum").onPermission(request) }
            showHome(inbox = broker.pending)
            compose.waitUntil(5_000) { compose.onAllNodesWithText("2 waiting").fetchSemanticsNodes().isNotEmpty() }

            broker.withdrawResolved("cachyos", SessionEvent.PermissionResolved("s1", "r1", selectedOption = "cancel"))
            compose.waitUntil(5_000) { compose.onAllNodesWithText("1 waiting").fetchSemanticsNodes().isNotEmpty() }

            onAevum.cancel()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("waiting", substring = true).fetchSemanticsNodes().isEmpty() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun anEmptyInboxShowsNoCount() {
        showHome()
        compose.onNodeWithText("Inbox").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("waiting", substring = true).fetchSemanticsNodes().size)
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
    fun anOfflineRowOnHomeReadsOfflineAndStillOpensItsSession() {
        val kept = session("s3", "Kept work", System.currentTimeMillis() / 1000).copy(status = SessionStatus.Offline)
        showHome(SessionsState.Loaded(listOf(ProjectGroup("box", null, "/work/app", "app", listOf(kept)))))
        compose.onAllNodesWithText("Offline")[0].assertIsDisplayed()
        compose.onAllNodesWithText("Kept work")[0].performClick()
        assertEquals(listOf("s3"), opened)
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

    @Test
    fun anEmptyListPinsNothingToResume() {
        showHome(SessionsState.Loaded(emptyList()))
        compose.onNodeWithText("RESUME").assertDoesNotExist()
    }

    @Test
    fun theUpdatedHintWaitsForAFirstAnswer() {
        var updatedAt by mutableStateOf<Long?>(null)
        val now = System.currentTimeMillis()
        val group = ProjectGroup("box", null, "/work/app", "app", listOf(session("s1", "Work", now / 1000)))
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    HomeScreen(
                        machines = emptyList(), loaded = true, notice = null, onMachine = {}, onWake = {}, onRetry = {},
                        exportState = ExportState.Idle, exportOpenUnhandled = false, onExport = {}, onShareExport = {},
                        onOpenExport = {}, onDismissExport = {}, onShareDiagnostics = {}, onLogOut = {},
                        sessions = SessionsState.Loaded(listOf(group)), onSession = {}, onNewSession = {},
                        sessionsUpdatedAt = updatedAt,
                    )
                }
            }
        }
        compose.onNodeWithText("Updated", substring = true).assertDoesNotExist()
        updatedAt = now
        compose.onNodeWithText("Updated just now").assertIsDisplayed()
    }

    @Test
    fun aShortPullDoesNotRefreshAndTheIndicatorCollapses() {
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    PullToRefresh(refreshing = false, onRefresh = { refreshes++ }, Modifier.testTag("pull")) {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth()) { items(3) { BasicText("Row $it", Modifier.height(48.dp)) } }
                    }
                }
            }
        }
        compose.onNodeWithTag("pull").performTouchInput {
            down(Offset(centerX, 100f))
            moveBy(Offset(0f, 40f))
            moveBy(Offset(0f, 40f))
        }
        compose.onNodeWithTag(PULL_INDICATOR_TAG).assertExists()
        compose.onNodeWithTag("pull").performTouchInput { up() }
        compose.waitForIdle()
        compose.onNodeWithTag(PULL_INDICATOR_TAG).assertDoesNotExist()
        assertEquals(0, refreshes)
    }
}
