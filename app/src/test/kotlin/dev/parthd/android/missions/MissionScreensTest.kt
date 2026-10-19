package dev.parthd.android.missions

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.WorkerState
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
    private var listed by mutableStateOf<MissionRow?>(null)
    private var refuse: (String) -> Unit = {}
    private var missingFolder by mutableStateOf<String?>(null)
    private val actions = mutableListOf<String>()

    private fun showMission() = compose.setContent {
        FactoryTheme {
            Box(Modifier.size(400.dp, 800.dp)) {
                MissionContent(
                    orchestratorId = "o1",
                    title = "Checkout",
                    mission = mission,
                    listed = listed,
                    status = ChatStatus.Ready,
                    nowMs = 0,
                    tab = tab,
                    onTab = { tab = it },
                    waitOf = { waits[it] },
                    onBack = {},
                    onRetry = {},
                    onPause = { actions += "pause" },
                    onResume = { onRefused ->
                        actions += "resume"
                        refuse = onRefused
                        true
                    },
                    onOpenWorker = { actions += "open ${it.sessionId}" },
                    chat = {},
                    missingFolder = missingFolder,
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
    fun aMissionWhoseFolderIsGoneSaysSoAndResumeStillAsksAgain() {
        mission = mission.copy(state = MissionState.Paused)
        missingFolder = "/home/p/F1StuffTwo/f1-ai-advisor"
        showMission()
        compose.onNodeWithText("This mission's folder is gone, so it cannot resume: /home/p/F1StuffTwo/f1-ai-advisor").assertIsDisplayed()
        compose.onNodeWithText("Resume").assertIsEnabled().performClick()
        assertEquals(listOf("resume"), actions)

        missingFolder = null
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("This mission's folder is gone, so it cannot resume: /home/p/F1StuffTwo/f1-ai-advisor").fetchSemanticsNodes().size)
    }

    @Test
    fun resumeWaitsAsResumingUntilTheStateOrTheLastLogEntryChanges() {
        mission = mission.copy(state = MissionState.Paused)
        showMission()
        compose.onNodeWithText("Resume").performClick()
        // The disabled button and the header chip both read Resuming, as on desktop.
        assertEquals(2, compose.onAllNodesWithText("Resuming").fetchSemanticsNodes().size)
        compose.onAllNodesWithText("Resuming")[0].performClick()
        assertEquals(listOf("resume"), actions)

        mission = mission.copy(progressLog = listOf(MissionProgressEntry.MissionResumed("2025-06-01T10:00:00Z")))
        compose.onNodeWithText("Resume").performClick()
        assertEquals(listOf("resume", "resume"), actions)
    }

    @Test
    fun aRefusedResumeSaysWhyAndOffersResumeAgain() {
        mission = mission.copy(state = MissionState.Paused)
        showMission()
        compose.onNodeWithText("Resume").performClick()
        compose.runOnIdle { refuse("The session is gone.") }
        compose.onNodeWithText("Could not resume the mission. The session is gone.").assertIsDisplayed()
        compose.onNodeWithText("Resume").performClick()
        assertEquals(listOf("resume", "resume"), actions)
    }

    @Test
    fun aRefusalClearsOnceTheMissionMovesOn() {
        mission = mission.copy(state = MissionState.Paused)
        showMission()
        compose.onNodeWithText("Resume").performClick()
        compose.runOnIdle { refuse("The session is gone.") }
        compose.onNodeWithText("Could not resume the mission. The session is gone.").assertIsDisplayed()
        mission = mission.copy(state = MissionState.Running)
        compose.waitForIdle()
        mission = mission.copy(state = MissionState.Paused)
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Could not resume the mission. The session is gone.").fetchSemanticsNodes().size)
    }

    @Test
    fun aHoldEndsWhenTheMissionLeavesPausedEvenIfItReturnsToTheSameMark() {
        mission = mission.copy(state = MissionState.Paused)
        showMission()
        compose.onNodeWithText("Resume").performClick()
        mission = mission.copy(state = MissionState.Running)
        compose.waitForIdle()
        mission = mission.copy(state = MissionState.Paused)
        compose.onNodeWithText("Resume").performClick()
        assertEquals(listOf("resume", "resume"), actions)
    }

    @Test
    fun theHeaderShowsAKnownActiveTimeEvenAtZeroAndLeavesTheLineOutWhenItIsUnknown() {
        showMission()
        assertEquals(0, compose.onAllNodesWithText("Active time", substring = true).fetchSemanticsNodes().size)
        listed = MissionRow("o1", "box", "Workstation", "Checkout", MissionState.Paused, "shop", 0, 0, 0, 0, elapsedMs = 35 * 60_000L)
        compose.onNodeWithText("Active time: 35m").assertIsDisplayed()
        listed = listed?.copy(elapsedMs = 0)
        compose.onNodeWithText("Active time: 0s").assertIsDisplayed()
    }

    @Test
    fun theHeaderShowsTheLoggedActiveTimeWithoutAListedRow() {
        mission = MissionSnapshot(
            MissionState.Paused,
            progressLog = listOf(
                MissionProgressEntry.MissionRunStarted("1970-01-01T00:00:00Z"),
                MissionProgressEntry.MissionPaused("1970-01-01T00:35:00Z"),
            ),
        )
        showMission()
        compose.onNodeWithText("Active time: 35m").assertIsDisplayed()
    }

    @Test
    fun theHeaderShowsTheListedTimeWhenTheLogOnlyStartedARun() {
        mission = MissionSnapshot(MissionState.Completed, progressLog = listOf(MissionProgressEntry.MissionRunStarted("1970-01-01T00:00:00Z")))
        listed = MissionRow("o1", "box", "Workstation", "Checkout", MissionState.Completed, "shop", 0, 0, 0, 0, elapsedMs = 60_000L)
        showMission()
        compose.onNodeWithText("Active time: 1m").assertIsDisplayed()
    }

    @Test
    fun theHeaderShowsZeroWhenTheLogOnlyStartedARunAndNothingIsListed() {
        mission = MissionSnapshot(MissionState.Completed, progressLog = listOf(MissionProgressEntry.MissionRunStarted("1970-01-01T00:00:00Z")))
        showMission()
        compose.onNodeWithText("Active time: 0s").assertIsDisplayed()
    }

    @Test
    fun theHeaderCountsTheListedTimeOnOnlyWhileTheMissionRuns() {
        mission = MissionSnapshot(MissionState.Running)
        listed = MissionRow("o1", "box", "Workstation", "Checkout", MissionState.Running, "shop", 0, 0, 0, 0, elapsedMs = 59_000L, fetchedAtMs = -5_000L)
        showMission()
        compose.onNodeWithText("Active time: 1m").assertIsDisplayed()
        mission = MissionSnapshot(MissionState.Paused)
        compose.onNodeWithText("Active time: 59s").assertIsDisplayed()
    }

    @Test
    fun theLiveStateWinsOverTheListedOne() {
        listed = MissionRow("o1", "box", "Workstation", "Checkout", MissionState.Paused, "shop", 0, 0, 0, 0, null)
        showMission()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Paused").fetchSemanticsNodes().size)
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
    fun workersReadDoneOnlyWhenTheySucceededAndAFailureSaysWhy() {
        val t = "2025-06-01T10:00:00Z"
        waits = emptyMap()
        mission = MissionSnapshot(
            MissionState.Running,
            workerSessionIds = listOf("w1", "w2", "w3"),
            workerStates = mapOf("w1" to WorkerState(t, completedAt = t, exitCode = 0), "w2" to WorkerState(t, completedAt = t, exitCode = 0)),
            progressLog = listOf(
                MissionProgressEntry.WorkerCompleted(t, "w1", "a", successState = "success", exitCode = 0),
                MissionProgressEntry.WorkerFailed(t, "w2", "s2", exitCode = 0, reason = "Worker process exited unexpectedly"),
                MissionProgressEntry.WorkerCompleted(t, "w3", "c", successState = "partial", exitCode = 3),
            ),
        )
        showMission()
        compose.onNodeWithText("Workers").performClick()
        compose.onNodeWithText("Done").assertIsDisplayed()
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.onNodeWithText("Worker process exited unexpectedly").assertIsDisplayed()
        compose.onNodeWithText("Failed, exit 3").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Done, exit 0").fetchSemanticsNodes().size)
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
        compose.onNodeWithText("All (0)").assertIsDisplayed()

        state = MissionsState.Loaded(rows)
        compose.onNodeWithText("Search").assertIsDisplayed()
        listOf("All (2)", "Running (1)", "Paused (0)", "Completed (1)").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Running (1)").performClick()
        assertEquals(0, compose.onAllNodesWithText("Search").fetchSemanticsNodes().size)
        compose.onNodeWithText("Checkout").performClick()
        compose.onNodeWithText("Paused (0)").performClick()
        compose.onNodeWithText("No paused missions").assertIsDisplayed()
        assertEquals(listOf("o1"), opened)
    }
}
