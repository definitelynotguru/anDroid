package dev.parthd.android.chat

import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import ru.noties.jlatexmath.JLatexMathAndroid

@RunWith(RobolectricTestRunner::class)
class DraftRestoreTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun aComposerDraftComesBackWhenANewProcessRestoresTheChat() {
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(ScriptedDaemon("[]")) }))
        var chat by mutableStateOf(ChatController("box", SESSION, connections, syntheticCredentials, broker, scope))
        val restoration = StateRestorationTester(compose)
        restoration.setContent { FactoryTheme { ChatScreen(chat, "Draft", onBack = {}) } }
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Half a thought")

        // A new process builds a new controller, so only the saved state can bring the draft back.
        chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        restoration.emulateSavedInstanceStateRestore()
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }

        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Half a thought")).fetchSemanticsNodes().size)
    }

    @Test
    fun removingAndReaddingSameRestoredAttachmentBeforeCollectorRunsUsesAFreshId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to firstConn))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        withTimeout(5_000) { while (dropping.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        val lostId = dropping.calls.first { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        compose.waitUntil(5_000) { chat.draft.value.items.size == 1 }
        val restoredAttachment = chat.draft.value.items.single()
        compose.waitForIdle()

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        // Under StandardTestDispatcher (as on AndroidUiDispatcher.Main), StateFlow conflates remove+add before a flow collector runs.
        chat.removeAttachment(restoredAttachment.id)
        chat.addAttachments(listOf(restoredAttachment))
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        withTimeout(5_000) { while (after.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        val freshId = after.calls.first { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content
        assertNotEquals("removing and re-adding a restored attachment must invalidate retry identity synchronously", lostId, freshId)
    }

    @Test
    fun unsentDraftSurvivesSessionNavigationAndClearsOnSend() = runBlocking {
        val daemonA = ScriptedDaemon("[]")
        val daemonB = ScriptedDaemon("[]")
        val connA = daemons.connect(daemonA)
        val connB = daemons.connect(daemonB)
        val connections = MutableStateFlow(mapOf(MachineId("box-a") to connA, MachineId("box-b") to connB))
        var active by mutableStateOf<ChatController?>(ChatController("box-a", "session-a", connections, syntheticCredentials, broker, scope))
        val chatA = active!!
        val chatB = ChatController("box-b", "session-b", connections, syntheticCredentials, broker, scope)
        try {
            compose.setContent {
                FactoryTheme {
                    active?.let { ChatScreen(it, it.sessionId, onBack = { active = null }) }
                }
            }
            chatA.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Draft for session A")
            compose.waitForIdle()

            active = null
            compose.waitForIdle()
            active = chatB
            chatB.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("")).fetchSemanticsNodes().size)
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Draft for session B")
            compose.waitForIdle()

            active = chatA
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Draft for session A")).fetchSemanticsNodes().size)

            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            withTimeout(5_000) { while (daemonA.calls.none { it.first == "daemon.add_user_message" }) delay(10) }

            active = null
            compose.waitForIdle()
            active = chatA
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("")).fetchSemanticsNodes().size)

            active = chatB
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Draft for session B")).fetchSemanticsNodes().size)
        } finally {
            chatA.close()
            chatB.close()
        }
    }

    @Test
    fun sessionDraftStoreEvictsOldestAndRespectsSavedBundleBudget() {
        val store = SessionDraftStore(maxEntries = 2, maxSavedChars = 10)
        val a = SessionKey(MachineId("m:1"), "s:a")
        val b = SessionKey(MachineId("m:1"), "s:b")
        val c = SessionKey(MachineId("m:2"), "s:c")
        store.put(a, "123456")
        store.put(b, "abcdef")
        assertEquals("123456", store.get(a))
        store.put(c, "xyz")
        assertEquals("", store.get(b))
        assertEquals("123456", store.get(a))
        assertEquals("xyz", store.get(c))

        val saved = store.saveState()
        val restored = SessionDraftStore(maxEntries = 2, maxSavedChars = 10)
        restored.restoreState(saved)
        assertEquals("xyz", restored.get(c))
        assertEquals("123456", restored.get(a))

        val tight = SessionDraftStore(maxEntries = 2, maxSavedChars = 4)
        tight.put(a, "123456")
        tight.put(c, "xyz")
        val tightRestored = SessionDraftStore(maxEntries = 2, maxSavedChars = 4)
        tightRestored.restoreState(tight.saveState())
        assertEquals("xyz", tightRestored.get(c))
        assertEquals("", tightRestored.get(a))
    }
}
