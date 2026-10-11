package dev.parthd.android.missions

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
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MissionScreensTest {
    @get:Rule val compose = createComposeRule()

    private var mission by mutableStateOf(MissionSnapshot(MissionState.Running, workerSessionIds = listOf("w1", "w2")))
    private var tab by mutableStateOf(MissionTab.Features)
    private var waits by mutableStateOf(mapOf("w2" to WorkerWait.Approval))
    private val actions = mutableListOf<String>()

    private fun showMission() = compose.setContent {
        FactoryTheme {
            Box(Modifier.size(400.dp, 800.dp)) {
                MissionContent(
                    orchestratorId = "o1",
                    title = "Checkout",
                    mission = mission,
                    listed = null,
                    status = ChatStatus.Ready,
                    nowMs = 0,
                    tab = tab,
                    onTab = { tab = it },
                    waitOf = { waits[it] },
                    onBack = {},
                    onRetry = {},
                    onPause = { actions += "pause" },
                    onResume = { actions += "resume" },
                    onOpenWorker = { actions += "open ${it.sessionId}" },
                    chat = {},
                )
            }
        }
    }

    @Test
    fun pauseShowsWhileRunningAndResumeWhilePaused() {
        showMission()
        compose.onNodeWithText("Pause").performClick()
        assertEquals(0, compose.onAllNodesWithText("Resume").fetchSemanticsNodes().size)

        mission = mission.copy(state = MissionState.Paused)
        compose.onNodeWithText("Resume").performClick()
        assertEquals(0, compose.onAllNodesWithText("Pause").fetchSemanticsNodes().size)

        mission = mission.copy(state = MissionState.Completed)
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Resume").fetchSemanticsNodes().size)
        assertEquals(listOf("pause", "resume"), actions)
    }

    @Test
    fun featuresShowTheirMilestonesAndAnEmptyPlanSaysSo() {
        showMission()
        compose.onNodeWithText("No features defined yet").assertIsDisplayed()

        mission = mission.copy(features = listOf(MissionFeature("cart-api", status = "completed", milestone = "core-api")))
        compose.onNodeWithText("Milestone 1 · Core Api").assertIsDisplayed()
        compose.onNodeWithText("Cart api").assertIsDisplayed()
        compose.onNodeWithText("1/1 feature").assertIsDisplayed()
    }

    @Test
    fun aWorkerWaitingOnApprovalIsBadgedAndOpensOnTap() {
        showMission()
        compose.onNodeWithText("Workers").performClick()
        compose.onNodeWithText("Needs your approval").assertIsDisplayed()
        compose.onNodeWithText("Worker #2").performClick()
        assertEquals(listOf("open w2"), actions)
    }

    @Test
    fun aWorkerWaitingOnAQuestionSaysSo() {
        waits = mapOf("w1" to WorkerWait.Question, "w2" to WorkerWait.Approval)
        showMission()
        compose.onNodeWithText("Workers").performClick()
        compose.onNodeWithText("Has questions for you").assertIsDisplayed()
        compose.onNodeWithText("Needs your approval").assertIsDisplayed()
    }

    @Test
    fun theListFiltersByStateAndSaysWhenNothingMatches() {
        val rows = listOf(
            MissionRow("o1", "box", "Workstation", "Checkout", MissionState.Running, "shop", 2, 5, 0, 0, null),
            MissionRow("o2", "box", "Workstation", "Search", MissionState.Completed, "search", 4, 4, 0, 0, null),
        )
        var state by mutableStateOf<MissionsState>(MissionsState.Loaded(emptyList()))
        val opened = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionsScreen(state, onBack = {}, onMission = { opened += it.sessionId }, onNewMission = {}, canStart = true)
                }
            }
        }
        compose.onNodeWithText("No missions yet").assertIsDisplayed()

        state = MissionsState.Loaded(rows)
        compose.onNodeWithText("Search").assertIsDisplayed()
        // The filter chip comes before the row's state chip.
        compose.onAllNodesWithText("Running")[0].performClick()
        assertEquals(0, compose.onAllNodesWithText("Search").fetchSemanticsNodes().size)
        compose.onNodeWithText("Checkout").performClick()
        compose.onNodeWithText("Paused").performClick()
        compose.onNodeWithText("No paused missions").assertIsDisplayed()
        assertEquals(listOf("o1"), opened)
    }
}
