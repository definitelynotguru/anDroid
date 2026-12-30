package dev.parthd.android.missions

import androidx.compose.runtime.CompositionLocalProvider
import dev.parthd.android.LocalSidebarToggle
import dev.parthd.android.MachineId

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.Loadable
import dev.parthd.android.chat.changes.ChangesPane
import dev.parthd.android.chat.changes.ChangesState
import dev.parthd.android.chat.changes.DiffContent
import dev.parthd.android.chat.changes.scopesOf
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.NonBlankString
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
    private var tab by mutableStateOf(MissionTab.Mission)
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
        // The disabled button and the status strip both read Resuming (uppercase in the strip).
        assertEquals(2, compose.onAllNodesWithText("Resuming", ignoreCase = true).fetchSemanticsNodes().size)
        compose.onNodeWithText("Resuming").performClick()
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
        assertEquals(0, compose.onAllNodesWithText("TIME").fetchSemanticsNodes().size)
        listed = MissionRow("o1", MachineId("box"), "Workstation", "Checkout", MissionState.Paused, "shop", 0, 0, 0, 0, elapsedMs = 35 * 60_000L)
        compose.onNodeWithText("TIME").assertIsDisplayed()
        compose.onNodeWithText("35m").assertIsDisplayed()
        listed = listed?.copy(elapsedMs = 0)
        compose.onNodeWithText("0s").assertIsDisplayed()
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
        compose.onNodeWithText("TIME").assertIsDisplayed()
        compose.onNodeWithText("35m").assertIsDisplayed()
    }

    @Test
    fun theHeaderShowsTheListedTimeWhenTheLogOnlyStartedARun() {
        mission = MissionSnapshot(MissionState.Completed, progressLog = listOf(MissionProgressEntry.MissionRunStarted("1970-01-01T00:00:00Z")))
        listed = MissionRow("o1", MachineId("box"), "Workstation", "Checkout", MissionState.Completed, "shop", 0, 0, 0, 0, elapsedMs = 60_000L)
        showMission()
        compose.onNodeWithText("1m").assertIsDisplayed()
    }

    @Test
    fun theHeaderShowsZeroWhenTheLogOnlyStartedARunAndNothingIsListed() {
        mission = MissionSnapshot(MissionState.Completed, progressLog = listOf(MissionProgressEntry.MissionRunStarted("1970-01-01T00:00:00Z")))
        showMission()
        compose.onNodeWithText("0s").assertIsDisplayed()
    }

    @Test
    fun theHeaderCountsTheListedTimeOnOnlyWhileTheMissionRuns() {
        mission = MissionSnapshot(MissionState.Running)
        listed = MissionRow("o1", MachineId("box"), "Workstation", "Checkout", MissionState.Running, "shop", 0, 0, 0, 0, elapsedMs = 59_000L, fetchedAtMs = -5_000L)
        showMission()
        compose.onNodeWithText("1m").assertIsDisplayed()
        mission = MissionSnapshot(MissionState.Paused)
        compose.onNodeWithText("59s").assertIsDisplayed()
    }

    @Test
    fun theLiveStateWinsOverTheListedOne() {
        listed = MissionRow("o1", MachineId("box"), "Workstation", "Checkout", MissionState.Paused, "shop", 0, 0, 0, 0, null)
        showMission()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Paused", ignoreCase = true).fetchSemanticsNodes().size)
    }

    @Test
    fun featuresShowTheirMilestonesAndAnEmptyPlanSaysSo() {
        showMission()
        compose.onNodeWithText("No features defined yet").assertIsDisplayed()

        mission = mission.copy(features = listOf(MissionFeature("cart-api", status = "completed", milestone = NonBlankString("core-api"))))
        compose.onNodeWithText("Milestone 1 · Core Api").assertIsDisplayed()
        compose.onNodeWithText("Cart api").assertIsDisplayed()
        assertEquals(2, compose.onAllNodesWithText("1/1").fetchSemanticsNodes().size)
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
                MissionProgressEntry.WorkerFailed(t, "w2", "s2", exitCode = 0, reason = NonBlankString("Worker process exited unexpectedly")),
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
            MissionRow("o1", MachineId("box"), "Workstation", "Checkout", MissionState.Running, "shop", 2, 5, 0, 0, null),
            MissionRow("o2", MachineId("box"), "Workstation", "Search", MissionState.Completed, "search", 4, 4, 0, 0, null),
        )
        var state by mutableStateOf<MissionsState>(MissionsState.Loaded(emptyList()))
        val opened = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionsScreen(state, onMission = { opened += it.sessionId }, onNewMission = {}, canStart = true)
                }
            }
        }
        compose.onNodeWithText("No missions yet").assertIsDisplayed()
        compose.onNodeWithText("All").assertIsDisplayed()

        state = MissionsState.Loaded(rows)
        compose.onNodeWithText("Search").assertIsDisplayed()
        listOf("All", "Running", "Paused", "Completed").forEach { compose.onNode(isSelectable() and hasText(it)).assertIsDisplayed() }
        compose.onNode(isSelectable() and hasText("Running")).performClick()
        assertEquals(0, compose.onAllNodesWithText("Search").fetchSemanticsNodes().size)
        compose.onNodeWithText("Checkout").performClick()
        compose.onNode(isSelectable() and hasText("Paused")).performClick()
        compose.onNodeWithText("No paused missions").assertIsDisplayed()
        assertEquals(listOf("o1"), opened)
    }

    @Test
    fun missionOverviewPaneRendersRoleModelsAndProgressLogIncludingEmptyCopy() {
        var snapshot by mutableStateOf(
            MissionSnapshot(
                state = MissionState.Running,
                features = listOf(MissionFeature("f1", "Auth flow", "m1", NonBlankString("completed"))),
                progressLog = listOf(MissionProgressEntry.MissionAccepted("2025-06-01T10:00:00Z", "x")),
            ),
        )
        val models = listOf(
            ModelInfo("m1", NonBlankString("Claude Opus"), NonBlankString("Opus"), supportedReasoningEfforts = listOf("low", "high")),
            ModelInfo("m2", NonBlankString("GPT-5"), NonBlankString("GPT-5"), supportedReasoningEfforts = listOf("medium")),
        )
        val settings = SessionSettings(
            modelId = "m1",
            reasoningEffort = "high",
            missionSettings = MissionSettings(
                workerModel = NonBlankString("m2"),
                workerReasoningEffort = "medium",
                validationWorkerModel = NonBlankString("m1"),
                validationWorkerReasoningEffort = "low",
            ),
        )
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionContent(
                        orchestratorId = "o1",
                        title = "Checkout",
                        mission = snapshot,
                        listed = null,
                        status = ChatStatus.Ready,
                        nowMs = 0,
                        tab = MissionTab.Mission,
                        onTab = {},
                        waitOf = { null },
                        onBack = {},
                        onRetry = {},
                        onPause = {},
                        onResume = { true },
                        onOpenWorker = {},
                        chat = {},
                        models = models,
                        sessionSettings = settings,
                    )
                }
            }
        }
        val list = compose.onNode(hasScrollToNodeAction())
        compose.onNodeWithText("Orchestrator").assertIsDisplayed()
        compose.onNodeWithText("Worker").assertIsDisplayed()
        list.performScrollToNode(hasText("Validator"))
        compose.onNodeWithText("Validator").assertIsDisplayed()
        list.performScrollToNode(hasText("Mission accepted"))
        compose.onNodeWithText("Mission accepted").assertIsDisplayed()

        snapshot = snapshot.copy(progressLog = emptyList())
        list.performScrollToNode(hasText("No progress entries yet"))
        compose.onNodeWithText("No progress entries yet").assertIsDisplayed()
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w412dp-h915dp")
    fun missionRowsRenderShortPathFormattedTimestampAndRelativeAgeFallback() {
        val realTimeSec = 1_700_000_500L
        val rows = listOf(
            MissionRow("o1", MachineId("box"), "Workstation", "Checkout", MissionState.Running, "shop", 2, 5, 1_700_000_000L, realTimeSec, null, workingDirectory = "/home/dev/projects/shop"),
            MissionRow("o2", MachineId("box"), "Workstation", "Fresh", MissionState.Paused, "app", 0, 0, 0L, 0L, null, workingDirectory = "/work/app"),
        )
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionsScreen(MissionsState.Loaded(rows), onMission = {}, onNewMission = {}, canStart = true)
                }
            }
        }
        compose.onNodeWithText("~/projects/shop · Workstation").assertIsDisplayed()
        compose.onNodeWithText(missionTimestamp(realTimeSec)).assertIsDisplayed()
        compose.onNodeWithText("/work/app · Workstation").assertIsDisplayed()
        compose.onNodeWithText("–").assertIsDisplayed()
    }

    @Test
    fun missionTabsExposeSelectableGroupRoleTabAnd44dpMinimumHeight() {
        tab = MissionTab.Mission
        showMission()
        val roleTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        val tabGroup = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))
        tabGroup.assertExists()
        val labels = listOf("Chat", "Mission", "Changes", "Files", "Workers")
        labels.forEach { label ->
            val node = compose.onNode(roleTab and isSelectable() and hasText(label))
            node.assertHeightIsAtLeast(44.dp)
            if (label == "Mission") node.assertIsSelected() else node.assertIsNotSelected()
        }
        compose.onNode(roleTab and hasText("Files")).performClick()
        compose.onNode(roleTab and hasText("Files")).assertIsSelected()
        compose.onNode(roleTab and hasText("Mission")).assertIsNotSelected()
    }

    @Test
    fun chatDraftSurvivesSwitchingToChangesFilesAndBackToChat() {
        var activeTab by mutableStateOf(MissionTab.Chat)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionContent(
                        orchestratorId = "o1",
                        title = "Checkout",
                        mission = mission,
                        listed = null,
                        status = ChatStatus.Ready,
                        nowMs = 0,
                        tab = activeTab,
                        onTab = { activeTab = it },
                        waitOf = { null },
                        onBack = {},
                        onRetry = {},
                        onPause = {},
                        onResume = { true },
                        onOpenWorker = {},
                        chat = {
                            val draft = rememberTextFieldState()
                            BasicTextField(state = draft, modifier = Modifier.testTag("mission-chat-draft"))
                        },
                    )
                }
            }
        }
        val roleTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        compose.onNodeWithTag("mission-chat-draft").performTextInput("keep this draft")
        compose.onNodeWithTag("mission-chat-draft").assertTextEquals("keep this draft")

        compose.onNode(roleTab and hasText("Changes")).performClick()
        compose.onNode(roleTab and hasText("Files")).performClick()
        compose.onNode(roleTab and hasText("Mission")).performClick()
        compose.onNode(roleTab and hasText("Chat")).performClick()

        compose.onNodeWithTag("mission-chat-draft").assertTextEquals("keep this draft")
    }

    @Test
    fun commitCompletingWhileAwayFromChangesTabDoesNotResurrectDraft() {
        val patch = """
            diff --git a/README.md b/README.md
            --- a/README.md
            +++ b/README.md
            @@ -1,1 +1,2 @@
             # Pocket ledger
            +A tiny command-line budget tracker.
        """.trimIndent() + "\n"
        val diff = GitDiff(
            diff = patch,
            branch = "master",
            baseBranch = "master",
            defaultBranch = NonBlankString("master"),
            files = listOf(GitDiffFile("README.md", 1, 0, "modified")),
            totalAdditions = 1,
            unstagedDiff = patch,
            unstagedFiles = listOf(GitDiffFile("README.md", 1, 0, "modified")),
            unstagedTotalAdditions = 1,
        )
        var activeTab by mutableStateOf(MissionTab.Changes)
        var committing by mutableStateOf(false)
        var finishCommit: (() -> Unit)? = null
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionContent(
                        orchestratorId = "o1",
                        title = "Checkout",
                        mission = mission,
                        listed = null,
                        status = ChatStatus.Ready,
                        nowMs = 0,
                        tab = activeTab,
                        onTab = { activeTab = it },
                        waitOf = { null },
                        onBack = {},
                        onRetry = {},
                        onPause = {},
                        onResume = { true },
                        onOpenWorker = {},
                        chat = {},
                        changes = {
                            ChangesPane(
                                state = ChangesState(body = Loadable.Content(DiffContent.Available(diff, scopesOf(diff))), committing = committing),
                                working = false,
                                onRefresh = {},
                                onCommit = { _, onDone ->
                                    committing = true
                                    finishCommit = {
                                        committing = false
                                        onDone()
                                    }
                                },
                                onAction = {},
                                onOpenMenu = {},
                            )
                        },
                    )
                }
            }
        }
        val roleTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("ship mission fix")
        compose.onAllNodesWithText("Commit")[1].performClick()
        compose.waitForIdle()

        compose.onNode(roleTab and hasText("Mission")).performClick()
        compose.waitForIdle()

        checkNotNull(finishCommit).invoke()
        compose.waitForIdle()

        compose.onNode(roleTab and hasText("Changes")).performClick()
        compose.waitForIdle()

        compose.onAllNodesWithText("ship mission fix").assertCountEquals(0)
        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onAllNodesWithText("ship mission fix").assertCountEquals(0)
    }

    @Test
    fun orchestratorModelRowIsNonClickableWhileWorkerAndValidatorOpenMissionSettings() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controls = MissionControls(MachineId("box"), "o1", MutableStateFlow(emptyMap()), scope)
            val models = listOf(
                ModelInfo("m1", NonBlankString("Claude Opus"), NonBlankString("Opus"), supportedReasoningEfforts = listOf("low", "high")),
                ModelInfo("m2", NonBlankString("GPT-5"), NonBlankString("GPT-5"), supportedReasoningEfforts = listOf("medium")),
            )
            val settings = SessionSettings(
                modelId = "m1",
                reasoningEffort = "high",
                missionSettings = MissionSettings(
                    workerModel = NonBlankString("m2"),
                    workerReasoningEffort = "medium",
                    validationWorkerModel = NonBlankString("m1"),
                    validationWorkerReasoningEffort = "low",
                ),
            )
            compose.setContent {
                FactoryTheme {
                    Box(Modifier.size(400.dp, 800.dp)) {
                        MissionContent(
                            orchestratorId = "o1",
                            title = "Checkout",
                            mission = mission,
                            listed = null,
                            status = ChatStatus.Ready,
                            nowMs = 0,
                            tab = MissionTab.Mission,
                            onTab = {},
                            waitOf = { null },
                            onBack = {},
                            onRetry = {},
                            onPause = {},
                            onResume = { true },
                            onOpenWorker = {},
                            chat = {},
                            controls = controls,
                            models = models,
                            sessionSettings = settings,
                        )
                    }
                }
            }
            compose.onNodeWithText("Orchestrator").assert(hasClickAction().not())
            compose.onNodeWithText("Orchestrator").performClick()
            assertEquals(0, compose.onAllNodesWithText("Mission settings").fetchSemanticsNodes().size)

            compose.onNodeWithText("Worker").assert(hasClickAction())
            compose.onNodeWithText("Validator").assert(hasClickAction())

            compose.onNodeWithText("Worker").performClick()
            compose.onNodeWithText("Mission settings").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun missionsScreenUsesSidebarToggleWhenProvidedAndOmitsItWhenDocked() {
        var toggled = 0
        var toggle: (() -> Unit)? by mutableStateOf({ toggled++ })
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(LocalSidebarToggle provides toggle) {
                    Box(Modifier.size(400.dp, 800.dp)) {
                        MissionsScreen(MissionsState.Loaded(emptyList()), onMission = {}, onNewMission = {}, canStart = true)
                    }
                }
            }
        }
        compose.onNodeWithContentDescription("Toggle sidebar").assertIsDisplayed().performClick()
        assertEquals(1, toggled)
        assertEquals(0, compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Back")).fetchSemanticsNodes().size)

        toggle = null
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Toggle sidebar")).fetchSemanticsNodes().size)
    }
}
