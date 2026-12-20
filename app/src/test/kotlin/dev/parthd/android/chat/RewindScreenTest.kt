package dev.parthd.android.chat

import dev.parthd.android.SessionKey

import dev.parthd.android.MachineId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.groupProjects
import dev.parthd.android.sessions.mergeSessions
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch

// Native graphics, so text has its real width.
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class RewindScreenTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val opened = mutableListOf<ChatController>()
    private val rewound = mutableListOf<Rewound>()
    private val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
    private val listScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    @After
    fun tearDown() {
        opened.forEach { it.close() }
        listScope.cancel()
        daemons.close()
        scope.cancel()
    }

    /** The app's session lists, answered once the returned latch opens, with this session [asSubagent] or plain. */
    private fun heldLists(daemon: ScriptedDaemon, asSubagent: Boolean): Pair<SessionsRepository, CountDownLatch> {
        val held = CountDownLatch(1)
        val calling = if (asSubagent) ""","callingSessionId":"parent"""" else ""
        daemon.answers += mapOf(
            "daemon.list_opened_sessions" to """{"sessions":[{"sessionId":"$SESSION","updatedAt":2,"workingState":"idle"$calling}]}""",
            "daemon.list_available_sessions" to """{"sessions":[{"sessionId":"$SESSION","updatedAt":1$calling}],"hasMore":false}""",
        )
        daemon.deferUntil = { method, _ -> held.takeIf { method in LISTS } }
        return SessionsRepository(listScope, connections, MutableStateFlow(emptyMap())) to held
    }

    private fun daemon(loadExtra: String = "", settings: String = "", failing: Set<String> = emptySet()) = ScriptedDaemon(
        TWO_TURNS,
        failing = failing,
        answers = mapOf(
            REWIND to """{"newSessionId":"s-rewound"}""",
            "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-30T12:00:00Z"}""",
            "daemon.load_session" to """{"session":{"messages":$TWO_TURNS,"title":"Fix the build"},"settings":{"modelId":"m1","reasoningEffort":"high"$settings}$loadExtra}""",
        ),
    )

    /** [sessions] are the lists the rewind gate reads, as MainActivity's; without them the gate is open. */
    private fun show(daemon: ScriptedDaemon, fontScale: Float = 1f, offerRewind: Boolean = true, sessions: StateFlow<SessionsState>? = null): ChatController {
        connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.items.isNotEmpty() && it.settings != null }
        }
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                val gate = sessions?.let {
                    val listed by it.collectAsState()
                    rewindGate(listed, SessionKey(MachineId("box"), SESSION))
                } ?: RewindGate.On
                FactoryTheme { ChatScreen(chat, "Fix the build", onBack = {}, onRewound = if (offerRewind) ({ rewound += it }) else null, rewindGate = gate) }
            }
        }
        compose.waitForIdle()
        return chat
    }

    private fun longPress(text: String) {
        compose.onNodeWithText(text).performTouchInput { longClick() }
        compose.waitForIdle()
    }

    private fun openSheet() {
        longPress(SECOND)
        compose.onNodeWithText(ITEM).performClick()
        compose.waitForIdle()
    }

    @Test
    fun longPressOffersRewindAndTheSheetConfirmsBeforeItRuns() {
        val daemon = daemon()
        show(daemon)

        longPress(SECOND)
        compose.onNodeWithText("Copy message").assertExists()
        compose.onNodeWithText(ITEM).assertIsEnabled().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Rewind Conversation").assertExists()
        compose.onNodeWithText(CONFIRM).assertExists()
        compose.onNodeWithTag("rewind preview", useUnmergedTree = true).assert(hasText(SECOND))
        assertTrue(daemon.calls.none { it.first == REWIND })

        compose.onNodeWithText("Rewind").performClick()
        compose.waitUntil(5_000) { rewound.isNotEmpty() }
        assertEquals(listOf(Rewound("s-rewound", SECOND)), rewound)
        assertEquals("u2", daemon.calls.single { it.first == REWIND }.second["messageId"].toString().trim('"'))
    }

    @Test
    fun cancelClosesTheSheetWithoutARewind() {
        val daemon = daemon()
        show(daemon)

        openSheet()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Rewind Conversation").assertDoesNotExist()
        assertTrue(daemon.calls.none { it.first == REWIND })
    }

    @Test
    fun aScreenThatCannotOpenTheNewSessionOffersNoRewind() {
        show(daemon(), offerRewind = false)
        longPress(SECOND)
        compose.onNodeWithText("Copy message").assertExists()
        compose.onNodeWithText(ITEM).assertDoesNotExist()
    }

    @Test
    fun aMissionOrchestratorOffersNoRewind() {
        show(daemon(loadExtra = ""","cwd":"/repo","mission":{"state":"paused"}"""))
        longPress(SECOND)
        compose.onNodeWithText("Copy message").assertExists()
        compose.onNodeWithText(ITEM).assertDoesNotExist()
    }

    @Test
    fun aMissionWorkerOffersNoRewind() {
        show(daemon(settings = ""","tags":[{"name":"mission-session","metadata":{"role":"worker","missionId":"m1"}}]"""))
        longPress(SECOND)
        compose.onNodeWithText("Copy message").assertExists()
        compose.onNodeWithText(ITEM).assertDoesNotExist()
    }

    @Test
    fun aRewoundSessionCanRewindAgain() {
        show(daemon(settings = ""","tags":[{"name":"rewind","metadata":{"rewoundFromSessionId":"s0"}}]"""))
        longPress(SECOND)
        compose.onNodeWithText(ITEM).assertIsEnabled()
    }

    @Test
    fun whileTheDroidWorksTheItemSaysWhyAndDoesNothing() {
        val daemon = daemon(loadExtra = ""","isAgentLoopInProgress":true,"workingState":"executing_tool"""")
        show(daemon)

        longPress(SECOND)
        compose.onNodeWithText("Rewind is only available while Droid is idle.").assertExists()
        compose.onNodeWithText(ITEM).assertIsNotEnabled()
        compose.onNodeWithText("Rewind Conversation").assertDoesNotExist()
    }

    @Test
    fun aRefusedRewindStaysInTheSheetAndSaysWhy() {
        show(daemon(failing = setOf(REWIND)))

        openSheet()
        compose.onNodeWithText("Rewind").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Failed to rewind conversation", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Failed to rewind conversation. daemon.execute_rewind refused").assertExists()
        compose.onNodeWithText("Rewind Conversation").assertExists()
        compose.onNodeWithText("Rewind").assertIsEnabled()
        assertTrue(rewound.isEmpty())
    }

    @Test
    fun aFailureClosedWithTheSheetDoesNotShowOnTheNextOne() {
        show(daemon(failing = setOf(REWIND)))

        openSheet()
        compose.onNodeWithText("Rewind").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Failed to rewind conversation", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Rewind Conversation").fetchSemanticsNodes().isEmpty() }

        longPress("First question")
        compose.onNodeWithText(ITEM).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(REWIND_PREVIEW_TAG, useUnmergedTree = true).assert(hasText("First question"))
        compose.onAllNodes(hasText("Failed to rewind conversation", substring = true)).assertCountEquals(0)
    }

    @Test
    fun aTurnThatStartsWhileTheSheetIsOpenDimsRewindAndSaysWhy() {
        val daemon = daemon()
        show(daemon)
        openSheet()

        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        compose.waitUntil(5_000) { compose.onAllNodesWithText(IDLE_ONLY).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Rewind").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsEnabled()

        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        compose.waitUntil(5_000) { compose.onAllNodesWithText(IDLE_ONLY).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Rewind").assertIsEnabled()
    }

    @Test
    fun rewindStaysDimUntilTheListsShowAPlainSession() {
        val daemon = daemon()
        val (lists, held) = heldLists(daemon, asSubagent = false)
        show(daemon, sessions = lists.state)

        longPress(SECOND)
        compose.onNodeWithText(NOT_READY).assertExists()
        compose.onNodeWithText(ITEM).assertIsNotEnabled()
        held.countDown()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(ITEM) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(NOT_READY).assertDoesNotExist()
    }

    @Test
    fun aSubagentTheListsShowLateNeverOffersRewind() {
        val daemon = daemon()
        val (lists, held) = heldLists(daemon, asSubagent = true)
        show(daemon, sessions = lists.state)

        longPress(SECOND)
        compose.onNodeWithText(NOT_READY).assertExists()
        compose.onNodeWithText(ITEM).assertIsNotEnabled()
        held.countDown()
        compose.waitUntil(5_000) { lists.state.value is SessionsState.Loaded && compose.onAllNodesWithText(ITEM).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Copy message").assertExists()
        assertTrue(daemon.calls.none { it.first == REWIND })
    }

    @Test
    fun theSheetClosesWhenTheListsShowASubagent() {
        val daemon = daemon()
        val sessions = MutableStateFlow(PLAIN)
        show(daemon, sessions = sessions)
        openSheet()

        sessions.value = SessionsState.Loaded(emptyList(), subagents = setOf(SessionKey(MachineId("box"), SESSION)))
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Rewind Conversation").fetchSemanticsNodes().isEmpty() }
        assertTrue(daemon.calls.none { it.first == REWIND })
    }

    @Test
    fun theSheetDimsRewindWhileTheListsReload() {
        val sessions = MutableStateFlow(PLAIN)
        show(daemon(), sessions = sessions)
        openSheet()

        sessions.value = SessionsState.Loading
        compose.waitUntil(5_000) { compose.onAllNodesWithText(NOT_READY).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Rewind").assertIsNotEnabled()
        sessions.value = PLAIN
        compose.waitUntil(5_000) { compose.onAllNodesWithText(NOT_READY).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Rewind").assertIsEnabled()
    }

    @Test
    fun whileTheRewindRunsBothButtonsAreDim() {
        val held = CountDownLatch(1)
        val daemon = daemon().apply { deferUntil = { method, _ -> held.takeIf { method == REWIND } } }
        show(daemon)

        openSheet()
        compose.onNodeWithText("Rewind").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Rewinding\u2026")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Rewinding\u2026").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        held.countDown()
        compose.waitUntil(5_000) { rewound.isNotEmpty() }
    }

    @Test
    fun aMessageTheDaemonHasNotEchoedOffersNoRewind() {
        var starts = 0
        compose.setContent {
            FactoryTheme { TranscriptRow(TranscriptItem.UserMessage("u1", "Not echoed yet", pending = true), RewindOffer(blocked = null) { starts++ }) }
        }
        compose.waitForIdle()

        longPress("Not echoed yet")
        compose.onNodeWithText("Copy message").assertExists()
        compose.onNodeWithText(ITEM).assertDoesNotExist()
        assertEquals(0, starts)
    }

    @Test
    fun aRewindRunningWhenTheListsShowASubagentStillOpensItsSession() {
        val held = CountDownLatch(1)
        val daemon = daemon().apply { deferUntil = { method, _ -> held.takeIf { method == REWIND } } }
        val sessions = MutableStateFlow(PLAIN)
        show(daemon, sessions = sessions)
        openSheet()

        compose.onNodeWithText("Rewind").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Rewinding\u2026")).fetchSemanticsNodes().isNotEmpty() }
        sessions.value = SessionsState.Loaded(emptyList(), subagents = setOf(SessionKey(MachineId("box"), SESSION)))
        compose.waitForIdle()
        compose.onNodeWithText("Rewinding\u2026").assertExists()
        held.countDown()
        compose.waitUntil(5_000) { rewound.isNotEmpty() }
        assertEquals(listOf(Rewound("s-rewound", SECOND)), rewound)
    }

    @Test
    fun theComposerStartsWithPrefilledText() {
        val chat = show(daemon())
        chat.prefill(SECOND)
        compose.waitUntil(5_000) { compose.onAllNodes(hasSetTextAction() and hasText(SECOND)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun assertSheetFits(screen: Dp) {
        val cancel = compose.onNodeWithText("Cancel").getBoundsInRoot()
        val rewind = compose.onNodeWithText("Rewind").getBoundsInRoot()
        listOf(cancel, rewind).forEach {
            assertTrue("$it starts on screen", it.left >= 0.dp)
            assertTrue("$it ends on screen", it.right <= screen)
        }
        val apart = cancel.right <= rewind.left || cancel.bottom <= rewind.top || rewind.bottom <= cancel.top
        assertTrue("$cancel and $rewind overlap", apart)
        compose.onNodeWithText(CONFIRM).getBoundsInRoot().let { assertTrue("$it ends on screen", it.right <= screen) }
    }

    @Test
    fun theSheetFitsAt360dpWithLargeText() {
        show(daemon(), fontScale = 1.3f)
        openSheet()
        assertSheetFits(360.dp)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun theSheetFitsAt320dpWithLargeText() {
        show(daemon(), fontScale = 1.3f)
        openSheet()
        assertSheetFits(320.dp)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun theSheetAndTheMenuFitAt320dpWithDoubleText() {
        show(daemon(), fontScale = 2f)
        longPress(SECOND)
        val item = compose.onNodeWithText(ITEM).fetchSemanticsNode()
        with(compose.density) { assertTrue("menu is ${item.size.width.toDp()} wide", item.size.width.toDp() <= 320.dp) }
        compose.onNodeWithText(ITEM).performClick()
        compose.waitForIdle()
        assertSheetFits(320.dp)
    }

    private companion object {
        const val REWIND = "daemon.execute_rewind"
        const val IDLE_ONLY = "Rewind is only available while Droid is idle."
        const val NOT_READY = "Available once the session loads"
        val LISTS = setOf("daemon.list_opened_sessions", "daemon.list_available_sessions")
        val PLAIN: SessionsState = SessionsState.Loaded(groupProjects(mergeSessions(MachineId("box"), listOf(AvailableSession(sessionId = SESSION, updatedAt = 1)), emptyList()), emptyMap()))
        const val ITEM = "Rewind conversation to this message"
        const val CONFIRM = "Are you sure you want to rewind to this message? Changed files will not be reverted."
        const val SECOND = "Second question"
        const val TWO_TURNS = """[{"id":"u1","role":"user","content":[{"type":"text","text":"First question"}]},
            {"id":"a1","role":"assistant","content":[{"type":"text","text":"First answer"}]},
            {"id":"u2","role":"user","content":[{"type":"text","text":"Second question"}]},
            {"id":"a2","role":"assistant","content":[{"type":"text","text":"Second answer"}]}]"""
    }
}
