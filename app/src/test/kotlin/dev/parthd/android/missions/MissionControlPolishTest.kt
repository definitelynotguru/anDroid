package dev.parthd.android.missions

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.MachineId
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.PANEL_DRAFTS_DIR
import dev.parthd.android.chat.PanelDraftSpills
import dev.parthd.android.chat.files.FileView
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import java.io.File

/** Mission Control's scroll on return and a mission's header. */
@RunWith(RobolectricTestRunner::class)
class MissionControlPolishTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    private val chats = mutableListOf<ChatController>()

    @After
    fun tearDown() {
        chats.forEach { it.close() }
        scope.cancel()
        daemons.close()
    }

    private fun row(n: Int, title: String = "Mission %02d".format(n)) =
        MissionRow("o$n", MachineId("box"), "Workstation", title, MissionState.Running, "shop", 0, 0, 1_000L - n, 0, null)

    private var missions by mutableStateOf<MissionsState>(MissionsState.Loaded((1..30).map { row(it) }))
    private var shown by mutableStateOf(true)
    private var entry by mutableIntStateOf(0)

    private fun openMissionControl(restoration: StateRestorationTester? = null) {
        val content: @Composable () -> Unit = {
            val saved = rememberSaveableStateHolder()
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    if (shown) {
                        saved.SaveableStateProvider("missions") {
                            MissionsScreen(missions, onBack = {}, onMission = {}, onNewMission = {}, canStart = true, entry = entry)
                        }
                    }
                }
            }
        }
        if (restoration != null) restoration.setContent(content) else compose.setContent(content)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(29)
        assertEquals(false, newestShown())
    }

    private fun newestShown() = compose.onAllNodesWithText("Mission 01").fetchSemanticsNodes().isNotEmpty()

    private fun leaveAndReturn(reopened: Boolean) {
        shown = false
        compose.waitForIdle()
        if (reopened) entry++
        shown = true
        compose.waitForIdle()
    }

    @Test
    fun comingBackToMissionControlStartsAtTheNewestMission() {
        openMissionControl()
        leaveAndReturn(reopened = true)
        compose.onNodeWithText("Mission 01").assertIsDisplayed()
    }

    @Test
    fun aMissionListedAfterTheResetShowsAtTheTop() {
        openMissionControl()
        entry++
        compose.waitForIdle()
        compose.onNodeWithText("Mission 01").assertIsDisplayed()
        missions = MissionsState.Loaded(listOf(row(0, title = "Just started")) + (1..30).map { row(it) })
        compose.waitForIdle()
        val started = compose.onNodeWithText("Just started").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val next = compose.onNodeWithText("Mission 01").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(started.top < next.top)
    }

    @Test
    fun aNewerMissionLeavesAScrolledListInPlace() {
        openMissionControl()
        missions = MissionsState.Loaded(listOf(row(0, title = "Just started")) + (1..30).map { row(it) })
        compose.waitForIdle()
        compose.onNodeWithText("Mission 30").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Just started").fetchSemanticsNodes().size)
    }

    @Test
    fun backFromAMissionKeepsTheListsPlace() {
        openMissionControl()
        leaveAndReturn(reopened = false)
        assertEquals(false, newestShown())
    }

    @Test
    fun anotherFilterStartsAtTheNewestMission() {
        openMissionControl()
        compose.onNode(isSelectable() and hasText("Running")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Mission 01").assertIsDisplayed()
    }

    @Test
    fun rotationKeepsTheListsPlace() {
        val restoration = StateRestorationTester(compose)
        openMissionControl(restoration)
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals(false, newestShown())
    }

    @Test
    fun aListedPlaceholderDoesNotHideTheSessionsTitle() {
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(ScriptedDaemon("[]")) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
        runBlocking { chat.state.await { it.title != null } }
        val listed = row(1, title = "Mission").copy(sessionId = SESSION, untitled = true)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) { MissionScreen(chat, listed, null, { null }, {}, {}, controls) }
            }
        }
        compose.onNodeWithText("Fix the build").assertIsDisplayed()
        chat.close()
    }

    private fun showMission(listed: MissionRow, load: String? = null, fallbackTitle: String? = null) {
        val daemon = if (load == null) ScriptedDaemon("[]") else ScriptedDaemon("[]", answers = mapOf("daemon.load_session" to load))
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        chats += chat
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
        runBlocking { chat.state.await { it.settings != null } }
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) { MissionScreen(chat, listed.copy(sessionId = SESSION), fallbackTitle, { null }, {}, {}, controls) }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun aMissionNamedMissionKeepsItsName() {
        showMission(row(1, title = "Mission"))
        compose.onNode(isHeading() and hasText("Mission")).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Fix the build").fetchSemanticsNodes().size)
    }

    @Test
    fun aListedTitleIsNotDecodedTwice() {
        showMission(row(1, title = "R&amp;D"))
        compose.onNodeWithText("R&amp;D").assertIsDisplayed()
    }

    @Test
    fun anUntitledMissionWithNoOtherTitleReadsMission() {
        val load = """{"session":{"messages":[]},"settings":{"modelId":"m1","reasoningEffort":"high","autonomyLevel":"low"}}"""
        showMission(row(1, title = "Mission").copy(untitled = true), load)
        compose.onNode(isHeading() and hasText("Mission")).assertIsDisplayed()
    }

    @Test
    fun anUntitledMissionWithOnlyAFallbackReadsTheFallback() {
        val load = """{"session":{"messages":[]},"settings":{"modelId":"m1","reasoningEffort":"high","autonomyLevel":"low"}}"""
        showMission(row(1, title = "Mission").copy(untitled = true), load, fallbackTitle = "Pocket Ledger")
        compose.onNode(isHeading() and hasText("Pocket Ledger")).assertIsDisplayed()
        assertEquals(0, compose.onAllNodes(isHeading() and hasText("Mission")).fetchSemanticsNodes().size)
    }

    @Test
    fun runningMissionLoadsContextUsageImmediatelyAndRefreshesWhenTurnEnds() {
        val breakdown = """{"modelId":"m1","modelDisplayName":"Opus","contextBudget":100000,"usedTokens":42000,"freeTokens":58000}"""
        val daemon = ScriptedDaemon(
            "[]",
            loadExtra = ""","workingState":"streaming","mission":{"state":"running","title":"Active Run"}""",
            answers = mapOf("daemon.get_context_breakdown" to breakdown),
        )
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        chats += chat
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        assertTrue("mission must start in working=true state", chat.state.value.working)

        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    MissionScreen(chat, row(1, title = "Active Run").copy(sessionId = SESSION), null, { null }, {}, {}, controls)
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("42%").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("42%").assertIsDisplayed()
        assertEquals(1, daemon.calls.count { it.first == "daemon.get_context_breakdown" })

        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        compose.waitUntil(5_000) { daemon.calls.count { it.first == "daemon.get_context_breakdown" } >= 2 }
    }

    @Test
    fun missionFilesTabSpillsUnsavedEditAndRestoresAcrossActivityRecreation() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val spillDir = File(app.noBackupFilesDir, PANEL_DRAFTS_DIR).apply { deleteRecursively(); mkdirs() }
        try {
            val daemon = ScriptedDaemon(
                "[]",
                loadExtra = ""","mission":{"state":"paused","title":"Spill Mission"}""",
                answers = mapOf(
                    "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                    "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                ),
            )
            val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
            val controls = MissionControls(MachineId("box"), SESSION, connections, scope)
            val chat1 = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
            chats += chat1
            runBlocking { chat1.status.await { it == ChatStatus.Ready } }

            val act1 = Robolectric.buildActivity(ComponentActivity::class.java).create().start().resume().visible()
            val taskId = act1.get().taskId.coerceAtLeast(0)
            act1.get().setContent {
                FactoryTheme {
                    MissionScreen(chat1, row(1, title = "Spill Mission").copy(sessionId = SESSION), null, { null }, {}, {}, controls)
                }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val files1 = chat1.filesFor(taskId)
            files1.show(true)
            files1.open("app/Main.kt")
            val deadline1 = System.currentTimeMillis() + 5_000
            while (files1.state.value.open?.view !is FileView.Text && System.currentTimeMillis() < deadline1) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue("file must load as FileView.Text", files1.state.value.open?.view is FileView.Text)
            files1.edit()
            assertTrue("file must enter editing mode", files1.state.value.open?.editing == true)
            files1.editor.edit { replace(0, length, "MISSION_UNSAVED_EDIT\nval x = 1\n") }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val savedState = Bundle()
            act1.saveInstanceState(savedState)
            val deadline2 = System.currentTimeMillis() + 5_000
            while (
                (spillDir.listFiles().orEmpty().none { it.name.endsWith(".json") } || PanelDraftSpills.inFlightWrites.isNotEmpty()) &&
                System.currentTimeMillis() < deadline2
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val spillFiles = spillDir.listFiles().orEmpty().filter { it.name.endsWith(".json") }
            assertEquals("MissionScreen must spill its unsaved Files edit", 1, spillFiles.size)
            assertTrue(spillFiles.single().readText().contains("MISSION_UNSAVED_EDIT"))
            act1.destroy()
            chat1.close()

            val chat2 = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
            chats += chat2
            runBlocking { chat2.status.await { it == ChatStatus.Ready } }
            val act2 = Robolectric.buildActivity(ComponentActivity::class.java).create(savedState).start().resume().visible()
            try {
                act2.get().setContent {
                    FactoryTheme {
                        MissionScreen(chat2, row(1, title = "Spill Mission").copy(sessionId = SESSION), null, { null }, {}, {}, controls)
                    }
                }
                val files2 = chat2.filesFor(act2.get().taskId.coerceAtLeast(0))
                val deadline3 = System.currentTimeMillis() + 5_000
                while (
                    (files2.state.value.open?.editing != true || files2.state.value.open?.restoring == true || !files2.editor.text.toString().contains("MISSION_UNSAVED_EDIT")) &&
                    System.currentTimeMillis() < deadline3
                ) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }
                assertEquals("MISSION_UNSAVED_EDIT\nval x = 1\n", files2.editor.text.toString())
            } finally {
                act2.get().finish()
                act2.destroy()
            }
        } finally {
            spillDir.deleteRecursively()
        }
    }
}
