package dev.parthd.android.missions

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import androidx.compose.ui.unit.dp
import dev.parthd.android.MachineId
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Workers tab's stop, the Mission settings sheet, and /fork from the mission chat, on a real socket to a scripted daemon. */
@RunWith(RobolectricTestRunner::class)
class MissionControlsScreenTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private val t = "2025-06-01T10:00:00Z"
    private val mission = MissionSnapshot(
        MissionState.Running,
        workerSessionIds = listOf("w1", "w2", "w3"),
        workerStates = mapOf("w1" to WorkerState(t, completedAt = t, exitCode = 0), "w2" to WorkerState(t, completedAt = t, exitCode = 1), "w3" to WorkerState(t)),
        progressLog = listOf(
            MissionProgressEntry.WorkerCompleted(t, "w1", "a", successState = "success", exitCode = 0),
            MissionProgressEntry.WorkerFailed(t, "w2", "s2", exitCode = 1, reason = NonBlankString("Killed by user")),
        ),
    )
    private val models = listOf(
        ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "medium"),
        ModelInfo("m3", NonBlankString("Model Three"), supportedReasoningEfforts = listOf("none", "low"), defaultReasoningEffort = "none"),
    )

    private fun show(daemon: ScriptedDaemon, tab: MissionTab = MissionTab.Workers): MissionControls {
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })), scope)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionContent(
                        orchestratorId = SESSION,
                        title = "Checkout",
                        mission = mission,
                        listed = null,
                        status = ChatStatus.Ready,
                        nowMs = 0,
                        tab = tab,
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
                    )
                }
            }
        }
        return controls
    }

    private fun ScriptedDaemon.sent(method: String) = calls.filter { it.first == method }.map { it.second }

    /** The session's values, which are the defaults here, echoed before the read is answered. */
    private fun ScriptedDaemon.echoOnRead() {
        beforeAnswer = { method ->
            if (method == UPDATE && calls.count { it.first == UPDATE } == 1) {
                notify("""{"type":"settings_updated","settings":{"missionSettings":$DEFAULTS}}""")
            }
        }
    }

    @Test
    fun aForkFromTheMissionChatOpensTheNewSession() {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.fork_session" to """{"newSessionId":"s9"}"""))
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
        var opened: String? = null
        compose.setContent { FactoryTheme { MissionScreen(chat, null, "Checkout", { null }, {}, {}, controls, onOpenSession = { opened = it.sessionId }) } }
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }
        compose.onNode(hasSetTextAction()).performTextReplacement("/fork")
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitUntil(5_000) { opened != null }
        assertEquals("s9", opened)
        chat.close()
    }

    @Test
    fun theDefaultsShowReadOnlyUntilTheSessionsValuesArrive() {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        val controls = show(daemon, MissionTab.Chat)
        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Model One").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Loading mission settings", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Skip scrutiny").assertIsNotEnabled()
        compose.onNodeWithText("Model One").performClick()
        compose.onNodeWithText("Skip scrutiny", useUnmergedTree = true).performScrollTo()
        compose.onNodeWithText("Skip scrutiny").performClick()
        compose.waitForIdle()
        // An expanded worker model list would add a second Model One row.
        compose.onNodeWithText("Loading mission settings", useUnmergedTree = true).assertExists()
        assertEquals(1, compose.onAllNodesWithText("Model One", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(false, controls.settings.value.fromSession)
        assertEquals(1, daemon.sent(UPDATE).size)

        daemon.notify("""{"type":"settings_updated","settings":{"missionSettings":$DEFAULTS}}""")
        compose.waitUntil(5_000) { controls.settings.value.fromSession }
        compose.onNodeWithText("Skip scrutiny").assertIsEnabled()
        assertEquals(0, compose.onAllNodesWithText("Loading mission settings", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun onlyTheRunningWorkerOffersStopAndCancelSendsNothing() {
        val daemon = ScriptedDaemon("[]")
        show(daemon)
        assertEquals(1, compose.onAllNodesWithText("Stop worker").fetchSemanticsNodes().size)

        compose.onNodeWithText("Stop worker").performClick()
        compose.onNodeWithText("Stop this worker?").assertIsDisplayed()
        compose.onNodeWithText(STOP_BODY).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Stop this worker?").fetchSemanticsNodes().size)
        Thread.sleep(200)
        assertEquals(emptyList<Any>(), daemon.sent(KILL))
    }

    @Test
    fun openingTheMissionSettingsSheetMarksTheChatCovered() {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.echoOnRead()
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })), scope)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionContent(
                        orchestratorId = SESSION,
                        title = "Checkout",
                        mission = mission,
                        listed = null,
                        status = ChatStatus.Ready,
                        nowMs = 0,
                        tab = MissionTab.Chat,
                        onTab = {},
                        waitOf = { null },
                        onBack = {},
                        onRetry = {},
                        onPause = {},
                        onResume = { true },
                        onOpenWorker = {},
                        chat = {
                            val covered = dev.parthd.android.ui.components.LocalSurfaceFocus.current.covered
                            androidx.compose.foundation.text.BasicText("covered=$covered")
                        },
                        controls = controls,
                        models = models,
                    )
                }
            }
        }
        compose.onNodeWithText("covered=false").assertExists()
        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.onNodeWithText("covered=true").assertExists()
    }

    @Test
    fun settingsSheetSurvivesStateRestoration() {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.echoOnRead()
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })), scope)
        val restorer = StateRestorationTester(compose)
        restorer.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionContent(
                        orchestratorId = SESSION,
                        title = "Checkout",
                        mission = mission,
                        listed = null,
                        status = ChatStatus.Ready,
                        nowMs = 0,
                        tab = MissionTab.Workers,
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
                    )
                }
            }
        }

        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Model One").fetchSemanticsNodes().isNotEmpty() }
        restorer.emulateSavedInstanceStateRestore()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Model One").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Model One").assertIsDisplayed()
    }

    @Test
    fun stopWorkerSheetSurvivesStateRestorationAndConfirmsStop() {
        val daemon = ScriptedDaemon("[]")
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })), scope)
        val restorer = StateRestorationTester(compose)
        restorer.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionContent(
                        orchestratorId = SESSION,
                        title = "Checkout",
                        mission = mission,
                        listed = null,
                        status = ChatStatus.Ready,
                        nowMs = 0,
                        tab = MissionTab.Workers,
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
                    )
                }
            }
        }

        compose.onNodeWithText("Stop worker").performClick()
        compose.onNodeWithText("Stop this worker?").assertIsDisplayed()
        restorer.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Stop this worker?").assertIsDisplayed()
        compose.onAllNodesWithText("Stop worker").onLast().performClick()
        compose.waitUntil(5_000) { daemon.sent(KILL).isNotEmpty() }
        assertEquals("w3", daemon.sent(KILL).single().getValue("workerSessionId").jsonPrimitive.content)
    }

    @Test
    fun confirmingTheStopSendsItForThatWorkerAndTheRowReadsStopping() {
        val daemon = ScriptedDaemon("[]")
        show(daemon)
        compose.onNodeWithText("Stop worker").performClick()
        compose.onAllNodesWithText("Stop worker").onLast().performClick()

        compose.waitUntil(5_000) { daemon.sent(KILL).isNotEmpty() }
        val kill = daemon.sent(KILL).single()
        assertEquals(SESSION, kill.getValue("sessionId").jsonPrimitive.content)
        assertEquals("w3", kill.getValue("workerSessionId").jsonPrimitive.content)
        compose.onNodeWithText("Stopping").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Stop worker").fetchSemanticsNodes().size)
    }

    @Test
    fun aRefusedStopSaysWhyAndTheRowStaysRunning() {
        val daemon = ScriptedDaemon("[]", errors = mapOf(KILL to """{"code":-32603,"message":"Kill worker session request failed"}"""))
        show(daemon)
        compose.onNodeWithText("Stop worker").performClick()
        compose.onAllNodesWithText("Stop worker").onLast().performClick()

        compose.waitUntil(5_000) { compose.onAllNodesWithText("Could not stop the worker. Kill worker session request failed").fetchSemanticsNodes().isNotEmpty() }
        // The status strip and the worker row both read Running (uppercase in the strip).
        assertEquals(2, compose.onAllNodesWithText("Running", ignoreCase = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Stopping").fetchSemanticsNodes().size)
        compose.onNodeWithText("Stop worker").assertIsDisplayed()
    }

    @Test
    fun theSheetShowsTheSessionsValuesAndARefusedChangeComesBack() {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.echoOnRead()
        show(daemon, MissionTab.Chat)
        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Model One").fetchSemanticsNodes().isNotEmpty() }
        listOf("Worker model", "Worker reasoning level", "Validator model", "Validator reasoning level", "Skip scrutiny", "Skip user testing").forEach {
            compose.onNodeWithText(it, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("Skip the scrutiny validation phase at milestone boundaries.", substring = true).assertExists()
        compose.onNodeWithText("Skip the user testing validation phase at milestone boundaries.", substring = true).assertExists()
        compose.onNodeWithText("Model Three", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Skip scrutiny").assertIsOn()
        compose.onNodeWithText("Skip user testing").assertIsOff()
        compose.waitUntil(5_000) { daemon.sent(UPDATE).isNotEmpty() }

        daemon.errors = mapOf(UPDATE to """{"code":-32603,"message":"No active session found for ID"}""")
        compose.onNodeWithText("Skip scrutiny").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Could not change the mission settings. No active session found for ID").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Skip scrutiny").assertIsOn()
        assertEquals(setOf("skipScrutiny"), daemon.sent(UPDATE).last().getValue("missionSettings").jsonObject.keys)
    }

    @Test
    fun pickingAModelSendsItWithItsDefaultLevelWhenTheOldOneIsMissing() {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.echoOnRead()
        show(daemon, MissionTab.Chat)
        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Model One").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) { daemon.sent(UPDATE).isNotEmpty() }

        compose.onNodeWithText("Model One").performClick()
        compose.onAllNodesWithText("Model Three").onFirst().performClick()
        compose.waitUntil(5_000) { daemon.sent(UPDATE).size >= 2 }
        val sent = daemon.sent(UPDATE).last().getValue("missionSettings").jsonObject
        assertEquals("m3", sent.getValue("workerModel").jsonPrimitive.content)
        assertEquals("none", sent.getValue("workerReasoningEffort").jsonPrimitive.content)
    }

    @Test
    fun aMissionWhoseSessionIsGoneSaysSoAndItsSheetShowsWhyWithoutReading() {
        val daemon = ScriptedDaemon(
            "[]",
            defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""",
            errors = mapOf(
                "daemon.load_session" to """{"code":-32004,"message":"Session not found: $SESSION"}""",
                UPDATE to """{"code":-32603,"message":"No active session found for ID"}""",
            ),
        )
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
        val listed = MissionRow(SESSION, MachineId("box"), "Workstation", "Checkout", MissionState.Paused, "shop", 1, 2, 0, 0, elapsedMs = null)
        compose.setContent { FactoryTheme { Box(Modifier.size(400.dp, 800.dp)) { MissionScreen(chat, listed, "Checkout", { null }, {}, {}, controls) } } }
        compose.waitUntil(5_000) { chat.status.value is ChatStatus.Failed }
        compose.onNodeWithText("This mission's session is gone from its machine, so it cannot resume.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Resume").fetchSemanticsNodes().size)

        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Could not load this mission's settings. Session not found: $SESSION").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, compose.onAllNodesWithText("Loading mission settings", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Skip scrutiny", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, daemon.sent(UPDATE).size)
        chat.close()
    }

    @Test
    fun changesAndFilesTabsDriveControllersShowPaneContentAndOpenGitActionSheet() {
        val diffJson = """{"success":true,"data":{"diff":"","unstagedDiff":"diff --git a/app/Queue.kt b/app/Queue.kt\n--- a/app/Queue.kt\n+++ b/app/Queue.kt\n@@ -1,1 +1,1 @@\n-old\n+new\n","branch":"feat/mission","baseBranch":"main","unstagedFiles":[{"path":"app/Queue.kt","additions":1,"deletions":1,"status":"modified"}],"unstagedTotalAdditions":1,"unstagedTotalDeletions":1}}"""
        val daemon = ScriptedDaemon(
            "[]",
            gitDiff = diffJson,
            answers = mapOf(
                "daemon.list_files" to """{"files":["README.md","app/Queue.kt"],"totalFiles":2,"truncated":false}""",
            ),
        )
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
        val listed = MissionRow(SESSION, MachineId("box"), "Workstation", "Checkout", MissionState.Running, "shop", 1, 2, 0, 0, elapsedMs = null)
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            FactoryTheme { Box(Modifier.fillMaxSize()) { MissionScreen(chat, listed, "Checkout", { null }, {}, {}, controls) } }
        }
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }

        fun awaitCondition(label: String, check: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!check()) {
                check(System.nanoTime() < deadline) { "timed out waiting for $label" }
                compose.waitForIdle()
                Thread.sleep(15)
            }
        }

        compose.onNodeWithText("Changes").performClick()
        awaitCondition("full daemon.get_git_diff") {
            daemon.calls.any { it.first == "daemon.get_git_diff" && it.second["statsOnly"]?.jsonPrimitive?.content != "true" }
        }
        awaitCondition("Queue.kt diff") { compose.onAllNodesWithText("Queue.kt", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Select Git action").performClick()
        awaitCondition("SELECT GIT ACTION sheet") { compose.onAllNodesWithText("SELECT GIT ACTION").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("SELECT GIT ACTION").assertIsDisplayed()
        compose.runOnUiThread { back?.onBackPressed() }
        awaitCondition("SELECT GIT ACTION dismissed") { compose.onAllNodesWithText("SELECT GIT ACTION").fetchSemanticsNodes().isEmpty() }

        compose.onNodeWithText("Files").performScrollTo().performClick()
        awaitCondition("daemon.list_files") { daemon.calls.any { it.first == "daemon.list_files" } }
        awaitCondition("README.md row") { compose.onAllNodesWithText("README.md").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("README.md").assertIsDisplayed()

        compose.onNodeWithText("Chat").performClick()
        compose.waitForIdle()
        chat.close()
    }

    @Test
    fun leavingEditedFileInMissionFilesTabPromptsBeforeDiscardingAndEmptyProgressShowsDash() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.list_files" to """{"files":["README.md"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"content":"hello\n","byteLength":6,"fingerprint":"fp1"}""",
                "daemon.get_context_breakdown" to """{"modelId":"m1","modelDisplayName":"Model One","contextBudget":200000,"usedTokens":84000,"freeTokens":116000,"categories":[{"name":"System prompt","tokens":84000,"colorKey":"system"}]}""",
            ),
        )
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
        val emptyMission = MissionRow(SESSION, MachineId("box"), "Workstation", "Empty mission", MissionState.Running, "shop", 0, 0, 0, 0, elapsedMs = null)
        var back: OnBackPressedDispatcher? = null
        var backed = 0
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            FactoryTheme { Box(Modifier.fillMaxSize()) { MissionScreen(chat, emptyMission, "Empty mission", { null }, { backed++ }, {}, controls) } }
        }
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }

        fun awaitCondition(label: String, check: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!check()) {
                check(System.nanoTime() < deadline) { "timed out waiting for $label" }
                compose.waitForIdle()
                Thread.sleep(15)
            }
        }

        // Mission with 0 features shows en dash instead of 0/0, and MissionScreen loads context usage for the USAGE metric.
        compose.onNodeWithText("–").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("0/0").fetchSemanticsNodes().size)
        awaitCondition("USAGE metric 42%") { compose.onAllNodesWithText("42%").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("42%").assertIsDisplayed()

        // Open README.md on the Files tab and make an unsaved edit.
        compose.onNodeWithText("Files").performScrollTo().performClick()
        awaitCondition("README.md row") { compose.onAllNodesWithText("README.md").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("README.md").performClick()
        awaitCondition("Edit button") { compose.onAllNodesWithText("Edit").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Edit").performClick()
        awaitCondition("Cancel button") { compose.onAllNodesWithText("Cancel").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput(" edited")
        compose.waitForIdle()

        // Tapping Cancel opens LeaveWithEditSheet instead of losing the edit.
        compose.onNodeWithText("Cancel").performClick()
        awaitCondition("Leave prompt after Cancel") { compose.onAllNodesWithText("Discard").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Discard").assertIsDisplayed()
        // Dismiss prompt by staying in the editor.
        compose.onAllNodesWithText("Cancel").onLast().performClick()
        awaitCondition("Leave prompt dismissed") { compose.onAllNodesWithText("Discard").fetchSemanticsNodes().isEmpty() }
        assertEquals(0, backed)

        // System Back while editing on Files tab also prompts rather than popping MissionScreen.
        compose.runOnUiThread { back?.onBackPressed() }
        awaitCondition("Leave prompt after Back") { compose.onAllNodesWithText("Discard").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Cancel").onLast().performClick()
        awaitCondition("Leave prompt dismissed again") { compose.onAllNodesWithText("Discard").fetchSemanticsNodes().isEmpty() }

        // Switching to the Chat tab with an unsaved edit still shows only MissionScreen's single prompt (no duplicate from embedded ChatScreen).
        compose.onNodeWithText("Chat").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").performClick()
        awaitCondition("Leave session prompt") { compose.onAllNodesWithText("Save changes before leaving this session?").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, compose.onAllNodesWithText("Discard").fetchSemanticsNodes().size)
        assertEquals(0, backed)
        compose.onNodeWithText("Discard").performClick()
        awaitCondition("onBack called after Discard") { backed == 1 }
        chat.close()
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w412dp-h915dp")
    fun embeddedMissionChatConnectionSettingsChangesRouteDrivesShowChanges() {
        val diffJson = """{"success":true,"data":{"diff":"","unstagedDiff":"diff --git a/app/Queue.kt b/app/Queue.kt\n--- a/app/Queue.kt\n+++ a/app/Queue.kt\n@@ -1,1 +1,1 @@\n-old\n+new\n","branch":"feat/mission","baseBranch":"main","unstagedFiles":[{"path":"app/Queue.kt","additions":1,"deletions":1,"status":"modified"}],"unstagedTotalAdditions":1,"unstagedTotalDeletions":1}}"""
        val never = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", gitDiff = diffJson)
        daemon.deferUntil = { method, _ -> if (method == "daemon.load_session") never else null }
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController(
            "box",
            SESSION,
            connections,
            syntheticCredentials,
            ApprovalsBroker(),
            scope,
            loadTimeout = 150.milliseconds,
        )
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
        val listed = MissionRow(SESSION, MachineId("box"), "Workstation", "Checkout", MissionState.Running, "shop", 1, 2, 0, 0, elapsedMs = null)
        try {
            compose.setContent { FactoryTheme { Box(Modifier.fillMaxSize()) { MissionScreen(chat, listed, "Checkout", { null }, {}, {}, controls) } } }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Connection settings").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Connection settings").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("SESSION ID").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.onNode(hasText("Changes") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .performScrollTo()
                .performClick()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (daemon.calls.none { it.first == "daemon.get_git_diff" && it.second["statsOnly"]?.jsonPrimitive?.content != "true" }) {
                check(System.nanoTime() < deadline) { "no get_git_diff; calls=${daemon.calls.map { it.first }}, changes=${chat.changes.state.value}, status=${chat.status.value}" }
                compose.waitForIdle()
                Thread.sleep(15)
            }
            while (compose.onAllNodesWithText("Queue.kt", substring = true).fetchSemanticsNodes().isEmpty()) {
                check(System.nanoTime() < deadline) { "no Queue.kt; changes=${chat.changes.state.value}" }
                compose.waitForIdle()
                Thread.sleep(15)
            }
            compose.onNodeWithText("Queue.kt", substring = true).assertIsDisplayed()
        } finally {
            never.countDown()
            chat.close()
        }
    }

    private companion object {
        const val KILL = "daemon.kill_worker_session"
        const val UPDATE = "daemon.update_session_settings"
        const val STOP_BODY = "It shows as failed and the mission pauses. Resume the mission to let the orchestrator decide what to do next."
        const val DEFAULTS = """{"workerModel":"m1","workerReasoningEffort":"high","validationWorkerModel":"m3","validationWorkerReasoningEffort":"none",""" +
            """"skipScrutiny":true,"skipUserTesting":false}"""
    }
}
