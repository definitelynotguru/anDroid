package dev.parthd.android.chat

import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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

    private class TestSavedStateOwner(saved: Bundle?) : SavedStateRegistryOwner {
        val lifecycleRegistry = LifecycleRegistry(this)
        val controller = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = lifecycleRegistry
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

        init {
            controller.performAttach()
            controller.performRestore(saved)
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        }
    }

    @Test
    fun aComposerDraftComesBackThroughSessionDraftStoreAndNotComposeSaveable() {
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(ScriptedDaemon("[]")) }))
        val firstOwner = TestSavedStateOwner(null)
        val firstStore = SessionDraftStore("acct-a")
        var binding by mutableStateOf(firstStore to firstOwner.savedStateRegistry)
        var chat by mutableStateOf(ChatController("box", SESSION, connections, syntheticCredentials, broker, scope))
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val (store, registry) = binding
            FactoryTheme {
                BindSessionDrafts(store, registry)
                CompositionLocalProvider(LocalSessionDraftStore provides store) {
                    ChatScreen(chat, "Draft", onBack = {})
                }
            }
        }
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Half a thought")
        compose.waitForIdle()

        val savedBundle = Bundle()
        firstOwner.controller.performSave(savedBundle)

        // Same account restoring in a new process recovers the draft via SessionDraftStore.
        val secondOwner = TestSavedStateOwner(savedBundle)
        val restoredStore = SessionDraftStore("acct-a")
        chat.close()
        chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        binding = restoredStore to secondOwner.savedStateRegistry
        restoration.emulateSavedInstanceStateRestore()
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Half a thought")).fetchSemanticsNodes().size)

        // Different account restoring with Account A's Compose + Activity SavedState sees an empty composer.
        val otherOwner = TestSavedStateOwner(savedBundle)
        val otherStore = SessionDraftStore("acct-b")
        chat.close()
        chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        binding = otherStore to otherOwner.savedStateRegistry
        restoration.emulateSavedInstanceStateRestore()
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("")).fetchSemanticsNodes().size)
        chat.close()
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
    fun unsentDraftAndAttachmentsSurviveSessionNavigationAndClearOnSend() = runBlocking {
        val daemonA = ScriptedDaemon("[]")
        val daemonB = ScriptedDaemon("[]")
        val connA = daemons.connect(daemonA)
        val connB = daemons.connect(daemonB)
        val connections = MutableStateFlow(mapOf(MachineId("box-a") to connA, MachineId("box-b") to connB))
        val store = SessionDraftStore("acct-a")
        var active by mutableStateOf<ChatController?>(ChatController("box-a", "session-a", connections, syntheticCredentials, broker, scope))
        val chatA1 = active!!
        val chatB = ChatController("box-b", "session-b", connections, syntheticCredentials, broker, scope)
        var chatA2: ChatController? = null
        var chatA3: ChatController? = null
        try {
            compose.setContent {
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides store) {
                        active?.let { ChatScreen(it, it.sessionId, onBack = { active = null }) }
                    }
                }
            }
            chatA1.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Draft for session A")
            chatA1.attach(listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }))
            chatA1.draft.await { it.pending == 0 && it.items.size == 1 }
            compose.waitForIdle()
            compose.onNodeWithText("notes.txt").assertIsDisplayed()

            // Navigating away closes the controller; returning opens a fresh ChatController for the same session.
            active = null
            compose.waitForIdle()
            chatA1.close()

            active = chatB
            chatB.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("")).fetchSemanticsNodes().size)
            assertEquals(0, compose.onAllNodesWithText("notes.txt").fetchSemanticsNodes().size)
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Draft for session B")
            compose.waitForIdle()

            chatA2 = ChatController("box-a", "session-a", connections, syntheticCredentials, broker, scope)
            active = chatA2
            chatA2.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Draft for session A")).fetchSemanticsNodes().size)
            compose.onNodeWithText("notes.txt").assertIsDisplayed()

            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            withTimeout(5_000) { while (daemonA.calls.none { it.first == "daemon.add_user_message" }) delay(10) }

            active = null
            compose.waitForIdle()
            chatA2.close()
            chatA3 = ChatController("box-a", "session-a", connections, syntheticCredentials, broker, scope)
            active = chatA3
            chatA3.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("")).fetchSemanticsNodes().size)
            assertEquals(0, compose.onAllNodesWithText("notes.txt").fetchSemanticsNodes().size)

            active = chatB
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Draft for session B")).fetchSemanticsNodes().size)
        } finally {
            chatA1.close()
            chatA2?.close()
            chatA3?.close()
            chatB.close()
        }
    }

    @Test
    fun draftsDoNotLeakAcrossLogoutDisposalOrAccountSwitch() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val conn = daemons.connect(daemon)
        val connections = MutableStateFlow(mapOf(MachineId("box-a") to conn))
        val storeA = SessionDraftStore("acct-a")
        val storeB = SessionDraftStore("acct-b")
        var activeStore by mutableStateOf<SessionDraftStore?>(storeA)
        var activeChat by mutableStateOf<ChatController?>(ChatController("box-a", "shared-session", connections, syntheticCredentials, broker, scope))
        val chatA = activeChat!!
        var chatB: ChatController? = null
        try {
            compose.setContent {
                FactoryTheme {
                    val currentStore = activeStore
                    val currentChat = activeChat
                    if (currentStore != null && currentChat != null) {
                        CompositionLocalProvider(LocalSessionDraftStore provides currentStore) {
                            ChatScreen(currentChat, "Shared", onBack = {})
                        }
                    }
                }
            }
            chatA.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Account A private draft")
            chatA.attach(listOf(PickedFile("secret.txt", "text/plain", 6L) { "secret".toByteArray() }))
            chatA.draft.await { it.pending == 0 && it.items.size == 1 }
            compose.waitForIdle()

            // Sign out closes AccountSession synchronously before Compose disposes ChatScreen on the next frame.
            storeA.close()
            activeStore = null
            activeChat = null
            compose.waitForIdle()
            chatA.close()

            assertTrue("disposal during logout must not re-populate a closed store", storeA.get(SessionKey(MachineId("box-a"), "shared-session")).isEmpty)
            assertTrue("closed store must emit empty SavedState", storeA.saveState().isEmpty)

            // Account B signs in on the same Activity and opens the same SessionKey.
            chatB = ChatController("box-a", "shared-session", connections, syntheticCredentials, broker, scope)
            activeStore = storeB
            activeChat = chatB
            chatB.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("")).fetchSemanticsNodes().size)
            assertEquals(0, compose.onAllNodesWithText("secret.txt").fetchSemanticsNodes().size)
        } finally {
            chatA.close()
            chatB?.close()
        }
    }

    @Test
    fun sessionDraftStoreIsolatesAccountsEnforcesBudgetsAndBlocksWritesAfterClose() {
        val store = SessionDraftStore(accountId = "acct-a", maxEntries = 2, maxSavedChars = 10, maxAttachmentBytes = 10L)
        val a = SessionKey(MachineId("m:1"), "s:a")
        val b = SessionKey(MachineId("m:1"), "s:b")
        val c = SessionKey(MachineId("m:2"), "s:c")
        val docA = Attachment.Document("d1", "a.txt", DocumentKind.Text, ByteArray(6))
        val docC = Attachment.Document("d2", "c.txt", DocumentKind.Text, ByteArray(6))

        store.put(a, "123456", listOf(docA))
        store.put(b, "abcdef")
        assertEquals("123456", store.get(a).text)
        assertEquals(1, store.get(a).attachments.size)
        store.put(c, "xyz", listOf(docC))
        // Max entries evicted b; attachment budget evicted a's attachment while keeping a's text.
        assertEquals("", store.get(b).text)
        assertEquals("123456", store.get(a).text)
        assertEquals(0, store.get(a).attachments.size)
        assertEquals("xyz", store.get(c).text)
        assertEquals(1, store.get(c).attachments.size)

        val saved = store.saveState()
        // Same account restores text (and never attachment bytes).
        val restoredSame = SessionDraftStore(accountId = "acct-a", maxEntries = 2, maxSavedChars = 10)
        restoredSame.restoreState(saved)
        assertEquals("xyz", restoredSame.get(c).text)
        assertEquals(0, restoredSame.get(c).attachments.size)
        assertEquals("123456", restoredSame.get(a).text)

        // Different account ignores Account A's SavedState bundle.
        val restoredOther = SessionDraftStore(accountId = "acct-b", maxEntries = 2, maxSavedChars = 10)
        restoredOther.restoreState(saved)
        assertTrue(restoredOther.get(a).isEmpty)
        assertTrue(restoredOther.get(c).isEmpty)

        // Fresh interactive sign-in for the same account ignores stale SavedState bundles.
        val freshSame = SessionDraftStore(accountId = "acct-a", maxEntries = 2, maxSavedChars = 10)
        freshSame.disallowSavedStateRestore()
        freshSame.restoreState(saved)
        assertTrue(freshSame.get(a).isEmpty)
        assertTrue(freshSame.get(c).isEmpty)

        // Bundle char budget keeps newest entries first.
        val tight = SessionDraftStore(accountId = "acct-a", maxEntries = 2, maxSavedChars = 4)
        tight.put(a, "123456")
        tight.put(c, "xyz")
        val tightRestored = SessionDraftStore(accountId = "acct-a", maxEntries = 2, maxSavedChars = 4)
        tightRestored.restoreState(tight.saveState())
        assertEquals("xyz", tightRestored.get(c).text)
        assertEquals("", tightRestored.get(a).text)

        // Closing clears entries and rejects later writes.
        store.close()
        assertTrue(store.isClosed)
        assertTrue(store.get(c).isEmpty)
        store.put(c, "should not stick", listOf(docC))
        assertTrue(store.get(c).isEmpty)
        assertTrue(store.saveState().isEmpty)
    }

    @Test
    fun savedStatePreservesLruOrderAcrossRestore() {
        val store = SessionDraftStore(accountId = "acct-a", maxEntries = 3)
        val a = SessionKey(MachineId("box"), "s-a")
        val b = SessionKey(MachineId("box"), "s-b")
        val c = SessionKey(MachineId("box"), "s-c")
        val d = SessionKey(MachineId("box"), "s-d")

        store.put(a, "draft A")
        store.put(b, "draft B")
        store.put(c, "draft C")
        // Touching a makes b the eldest (LRU) and a the most recently used: [b, c, a].
        assertEquals("draft A", store.get(a).text)

        val saved = store.saveState()
        assertEquals(
            arrayListOf(SessionDraftStore.encodeKey(b), SessionDraftStore.encodeKey(c), SessionDraftStore.encodeKey(a)),
            saved.getStringArrayList("order"),
        )

        val restored = SessionDraftStore(accountId = "acct-a", maxEntries = 3)
        restored.restoreState(saved)
        restored.put(d, "draft D")
        assertEquals("", restored.get(b).text)
        assertEquals("draft C", restored.get(c).text)
        assertEquals("draft A", restored.get(a).text)
        assertEquals("draft D", restored.get(d).text)

        val smaller = SessionDraftStore(accountId = "acct-a", maxEntries = 2)
        smaller.restoreState(saved)
        assertEquals("", smaller.get(b).text)
        assertEquals("draft C", smaller.get(c).text)
        assertEquals("draft A", smaller.get(a).text)
    }

    @Test
    fun bindSessionDraftsRestoresMatchingAccountOnFrameZeroAndIgnoresOtherAccount() {

        val key = SessionKey(MachineId("box"), "session-1")
        val firstOwner = TestSavedStateOwner(null)
        val firstStore = SessionDraftStore("acct-a")
        firstStore.put(key, "Survives process death")
        var binding by mutableStateOf<Pair<SessionDraftStore, SavedStateRegistry>>(firstStore to firstOwner.savedStateRegistry)
        var observed = ""
        compose.setContent {
            val (store, registry) = binding
            BindSessionDrafts(store, registry)
            observed = store.get(key).text
        }
        compose.waitForIdle()

        val savedBundle = Bundle()
        firstOwner.controller.performSave(savedBundle)

        // Same account restored after process death sees its draft synchronously during composition.
        val sameOwner = TestSavedStateOwner(savedBundle)
        val restoredSame = SessionDraftStore("acct-a")
        binding = restoredSame to sameOwner.savedStateRegistry
        compose.waitForIdle()
        assertEquals("Survives process death", observed)

        // Different account opening with Account A's SavedState bundle sees nothing.
        val otherOwner = TestSavedStateOwner(savedBundle)
        val restoredOther = SessionDraftStore("acct-b")
        observed = "sentinel"
        binding = restoredOther to otherOwner.savedStateRegistry
        compose.waitForIdle()
        assertEquals("", observed)
    }

    @Test
    fun restoredRetryDraftSurvivesLeavingAndReturningToChat(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to firstConn))
        val store = SessionDraftStore("acct-a")
        var active by mutableStateOf<ChatController?>(ChatController("box", SESSION, connections, syntheticCredentials, broker, scope))
        val firstChat = active!!
        var reopened: ChatController? = null
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        try {
            compose.setContent {
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides store) {
                        active?.let { ChatScreen(it, "Retry", onBack = { active = null }) }
                    }
                }
            }
            firstChat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Retry after drop")
            firstChat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            firstChat.draft.await { it.pending == 0 && it.items.size == 1 }
            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            withTimeout(5_000) { while (dropping.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
            val lostId = dropping.calls.first { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content

            connections.value = emptyMap()
            firstConn.connection.close()
            held.countDown()
            compose.waitUntil(5_000) {
                firstChat.draft.value.items.size == 1 &&
                    compose.onAllNodes(hasSetTextAction() and hasText("Retry after drop")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()

            active = null
            compose.waitForIdle()
            firstChat.close()

            val after = ScriptedDaemon("[]")
            connections.value = mapOf(MachineId("box") to daemons.connect(after))
            reopened = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
            active = reopened
            reopened.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Retry after drop")).fetchSemanticsNodes().size)
            compose.onNodeWithText("notes.txt").assertIsDisplayed()

            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            withTimeout(5_000) { while (after.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
            val retriedId = after.calls.first { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content
            assertEquals("leaving and returning with a restored retry draft must preserve its retry messageId", lostId, retriedId)

            val savedKey = SessionKey(MachineId("box"), "s-retry-saved")
            val retry = RetryAttempt("msg-1", "fp-1")
            store.put(savedKey, "Text only retry", retry = retry)
            val attachKey = SessionKey(MachineId("box"), "s-retry-attach")
            val doc = Attachment.Document("d1", "a.txt", DocumentKind.Text, "hi".toByteArray())
            store.put(attachKey, "With attachment", listOf(doc), retry = RetryAttempt("msg-2", "fp-2"))
            val saved = store.saveState()

            val restoredSame = SessionDraftStore("acct-a")
            restoredSame.restoreState(saved)
            assertEquals(retry, restoredSame.get(savedKey).retry)
            assertEquals(null, restoredSame.get(attachKey).retry)
            assertEquals("With attachment", restoredSame.get(attachKey).text)

            val restoredOther = SessionDraftStore("acct-b")
            restoredOther.restoreState(saved)
            assertTrue(restoredOther.get(savedKey).isEmpty)
        } finally {
            firstChat.close()
            reopened?.close()
        }
    }

    @Test
    fun recreatingScreenWithSurvivingControllerPreservesRetryOnlyForMatchingAttachments(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to firstConn))
        val store = SessionDraftStore("acct-a")
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        var screenMounted by mutableStateOf(true)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        try {
            compose.setContent {
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides store) {
                        if (screenMounted) {
                            ChatScreen(chat, "Rotation retry", onBack = {})
                        }
                    }
                }
            }
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Retry across rotation")
            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            withTimeout(5_000) { while (dropping.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
            val lostId = dropping.calls.first { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content

            connections.value = emptyMap()
            firstConn.connection.close()
            held.countDown()
            compose.waitUntil(5_000) {
                chat.draft.value.items.size == 1 &&
                    compose.onAllNodes(hasSetTextAction() and hasText("Retry across rotation")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()

            // Emulate Activity recreation while ChatController survives with the same retry attachments.
            screenMounted = false
            compose.waitForIdle()
            val afterSame = ScriptedDaemon("[]")
            connections.value = mapOf(MachineId("box") to daemons.connect(afterSame))
            chat.status.await { it == ChatStatus.Ready }
            screenMounted = true
            compose.waitForIdle()

            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Retry across rotation")).fetchSemanticsNodes().size)
            compose.onNodeWithText("notes.txt").assertIsDisplayed()

            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            withTimeout(5_000) { while (afterSame.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
            val retriedId = afterSame.calls.first { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content
            assertEquals("recreating ChatScreen with matching live attachments must preserve retry messageId", lostId, retriedId)

            // Now repeat with a dropped send whose live attachments differ when ChatScreen recreates.
            val held2 = CountDownLatch(1)
            val dropping2 = ScriptedDaemon("[]")
            dropping2.deferUntil = { method, _ -> held2.takeIf { method == "daemon.add_user_message" } }
            val secondConn = daemons.connect(dropping2)
            connections.value = mapOf(MachineId("box") to secondConn)
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Retry with replaced attachment")
            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            withTimeout(5_000) { while (dropping2.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
            val lostId2 = dropping2.calls.first { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content

            connections.value = emptyMap()
            secondConn.connection.close()
            held2.countDown()
            compose.waitUntil(5_000) {
                chat.draft.value.items.size == 1 &&
                    compose.onAllNodes(hasSetTextAction() and hasText("Retry with replaced attachment")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            val originalAttachment = chat.draft.value.items.single()

            screenMounted = false
            compose.waitForIdle()
            // Replace the controller's attachment with a fresh instance (same bytes/fingerprint, new id) while unmounted.
            chat.removeAttachment(originalAttachment.id)
            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 && it.items.single().id != originalAttachment.id }

            val afterDiff = ScriptedDaemon("[]")
            connections.value = mapOf(MachineId("box") to daemons.connect(afterDiff))
            chat.status.await { it == ChatStatus.Ready }
            screenMounted = true
            compose.waitForIdle()

            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            withTimeout(5_000) { while (afterDiff.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
            val freshId = afterDiff.calls.first { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content
            assertNotEquals("recreating ChatScreen with differing live attachments must clear retry messageId", lostId2, freshId)
        } finally {
            chat.close()
        }
    }

    @Test
    fun rowArchiveClearsUnsentDraftAndComposerDisposalDoesNotResaveIt(): Unit = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
            ),
        )
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to daemons.connect(daemon)))
        val store = SessionDraftStore("acct-a")
        val chats = ChatSessions(
            scope = scope,
            connections = connections,
            credentials = syntheticCredentials,
            broker = broker,
            onArchived = { key, _ -> store.clear(key) },
        )
        val openKey = SessionKey(MachineId("box"), SESSION)
        val unopenedKey = SessionKey(MachineId("box"), "s-unopened")
        store.put(unopenedKey, "Saved draft on unopened row")

        val chat = chats.open("box", SESSION)
        var screenMounted by mutableStateOf(true)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        try {
            compose.setContent {
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides store) {
                        if (screenMounted) {
                            ChatScreen(chat, "Draft archive", onBack = {})
                        }
                    }
                }
            }
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Unsent composer text")
            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
            compose.waitUntil(5_000) {
                store.get(openKey).text == "Unsent composer text" && store.get(openKey).attachments.size == 1
            }

            chats.archiveSession(openKey)
            withTimeout(5_000) { chats.archiveEvents.first { events -> events.any { it.key == openKey } } }

            screenMounted = false
            compose.waitForIdle()
            assertTrue("composer disposal must not resurrect archived session draft", store.get(openKey).isEmpty)
            assertTrue("controller attachment draft must be cleared", chat.draft.value.items.isEmpty())

            chats.archiveSession(unopenedKey)
            withTimeout(5_000) { chats.archiveEvents.first { events -> events.any { it.key == unopenedKey } } }
            assertTrue("unopened archived session draft must be cleared", store.get(unopenedKey).isEmpty)
        } finally {
            chats.close(purge = false)
        }
    }

    @Test
    fun stayingInChatAfterArchiveClearsPreArchiveDraftOnceAndPreservesNewInput(): Unit = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
            ),
        )
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to daemons.connect(daemon)))
        val store = SessionDraftStore("acct-a")
        val chats = ChatSessions(
            scope = scope,
            connections = connections,
            credentials = syntheticCredentials,
            broker = broker,
            onArchived = { key, _ -> store.clear(key) },
        )
        val key = SessionKey(MachineId("box"), SESSION)
        val chat = chats.open("box", SESSION)
        var screenMounted by mutableStateOf(true)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        try {
            compose.setContent {
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides store) {
                        if (screenMounted) {
                            ChatScreen(chat, "Stay after archive", onBack = {}, onArchived = {})
                        }
                    }
                }
            }
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Pre-archive draft")
            compose.waitUntil(5_000) { store.get(key).text == "Pre-archive draft" }

            chats.archiveSession(key)
            withTimeout(5_000) { chats.archiveEvents.first { events -> events.any { it.key == key } } }
            compose.waitForIdle()

            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("")).fetchSemanticsNodes().size)
            assertTrue("pre-archive draft must be cleared once on archive", store.get(key).isEmpty)

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Post-archive continuation")
            compose.waitUntil(5_000) { store.get(key).text == "Post-archive continuation" }

            screenMounted = false
            compose.waitForIdle()
            assertEquals("new input typed after staying in chat must survive disposal", "Post-archive continuation", store.get(key).text)

            screenMounted = true
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Post-archive continuation")).fetchSemanticsNodes().size)
            assertEquals("recreation must not wipe post-archive input", "Post-archive continuation", store.get(key).text)
        } finally {
            chats.close(purge = false)
        }
    }

    @Test
    fun staleWindowResumingAfterArchiveClearsOwnComposerWithoutWipingNewerDraft(): Unit = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
            ),
        )
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to daemons.connect(daemon)))
        val store = SessionDraftStore("acct-a")
        val chats = ChatSessions(
            scope = scope,
            connections = connections,
            credentials = syntheticCredentials,
            broker = broker,
            onArchived = { key, _ -> store.clear(key) },
        )
        val key = SessionKey(MachineId("box"), SESSION)
        val chat = chats.open("box", SESSION)
        val windowBLifecycle = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        var showWindowA by mutableStateOf(true)
        var showWindowB by mutableStateOf(true)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        try {
            compose.setContent {
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides store) {
                        if (showWindowA) {
                            ChatScreen(chat, "Window A", onBack = {}, onArchived = {})
                        }
                        if (showWindowB) {
                            CompositionLocalProvider(LocalLifecycleOwner provides windowBLifecycle) {
                                ChatScreen(chat, "Window B", onBack = {}, onArchived = {})
                            }
                        }
                    }
                }
            }
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Pre-archive A")
            compose.onAllNodes(hasSetTextAction())[1].performTextInput("Pre-archive B")
            compose.waitUntil(5_000) { store.get(key).text == "Pre-archive B" }

            compose.runOnUiThread { windowBLifecycle.registry.currentState = Lifecycle.State.CREATED }
            compose.waitForIdle()

            chats.archiveSession(key)
            withTimeout(5_000) { chats.archiveEvents.first { events -> events.any { it.key == key } } }
            compose.waitForIdle()

            assertTrue("central archive callback must clear pre-archive draft", store.get(key).isEmpty)
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Newer draft from A")
            compose.waitUntil(5_000) { store.get(key).text == "Newer draft from A" }

            compose.runOnUiThread { windowBLifecycle.registry.currentState = Lifecycle.State.RESUMED }
            compose.waitForIdle()

            assertEquals("Window B must clear its own stale composer text", 1, compose.onAllNodes(hasSetTextAction() and hasText("")).fetchSemanticsNodes().size)
            assertEquals("Window B resuming must not wipe Window A's newer draft", "Newer draft from A", store.get(key).text)

            showWindowB = false
            compose.waitForIdle()
            assertEquals("Window B disposing must not wipe Window A's newer draft", "Newer draft from A", store.get(key).text)

            showWindowA = false
            compose.waitForIdle()
            assertEquals("Window A's newer draft must survive disposal", "Newer draft from A", store.get(key).text)
        } finally {
            chats.close(purge = false)
        }
    }

    @Test
    fun attachmentEditFromAnotherWindowDoesNotUnlockStaleEmptyComposerToOverwriteDraftStore(): Unit = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
            ),
        )
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to daemons.connect(daemon)))
        val store = SessionDraftStore("acct-a")
        val chats = ChatSessions(
            scope = scope,
            connections = connections,
            credentials = syntheticCredentials,
            broker = broker,
            onArchived = { key, _ -> store.clear(key) },
        )
        val key = SessionKey(MachineId("box"), SESSION)
        val chat = chats.open("box", SESSION)
        var showWindowA by mutableStateOf(true)
        var showWindowB by mutableStateOf(true)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        try {
            compose.setContent {
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides store) {
                        if (showWindowA) {
                            ChatScreen(chat, "Window A", onBack = {}, onArchived = {})
                        }
                        if (showWindowB) {
                            ChatScreen(chat, "Window B", onBack = {}, onArchived = {})
                        }
                    }
                }
            }
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Pre-archive A")
            compose.onAllNodes(hasSetTextAction())[1].performTextInput("Pre-archive B")
            compose.waitUntil(5_000) { store.get(key).text == "Pre-archive B" }

            chats.archiveSession(key)
            withTimeout(5_000) { chats.archiveEvents.first { events -> events.any { it.key == key } } }
            compose.waitForIdle()
            assertTrue("central archive callback must clear pre-archive draft", store.get(key).isEmpty)

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Newer draft from A")
            compose.waitUntil(5_000) { store.get(key).text == "Newer draft from A" }

            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            val attachedId = chat.draft.await { it.pending == 0 && it.items.size == 1 }.items.single().id
            compose.waitUntil(5_000) {
                store.get(key).text == "Newer draft from A" && store.get(key).attachments.size == 1
            }

            chat.removeAttachment(attachedId)
            chat.draft.await { it.items.isEmpty() }
            compose.waitForIdle()
            assertEquals("removing attachment from another window must not unlock Window B", "Newer draft from A", store.get(key).text)

            showWindowB = false
            compose.waitForIdle()
            assertEquals("Window B disposing after another window's attachment edit must not wipe Window A's draft", "Newer draft from A", store.get(key).text)

            showWindowA = false
            compose.waitForIdle()
            assertEquals("Window A's draft must survive disposal", "Newer draft from A", store.get(key).text)
        } finally {
            chats.close(purge = false)
        }
    }

    @Test
    fun failedAttachmentPickInStaleWindowDoesNotUnlockPostArchiveDraftGuard(): Unit = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
            ),
        )
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to daemons.connect(daemon)))
        val store = SessionDraftStore("acct-a")
        val chats = ChatSessions(
            scope = scope,
            connections = connections,
            credentials = syntheticCredentials,
            broker = broker,
            onArchived = { key, _ -> store.clear(key) },
        )
        val key = SessionKey(MachineId("box"), SESSION)
        val chat = chats.open("box", SESSION)
        val oversized = java.io.File.createTempFile("oversized-draft-", ".txt").apply {
            java.io.RandomAccessFile(this, "rw").use { it.setLength(MAX_ATTACHMENT_BYTES + 1024L) }
        }
        val pickerOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) {
                    @Suppress("UNCHECKED_CAST")
                    dispatchResult(requestCode, listOf(Uri.fromFile(oversized)) as O)
                }
            }
        }
        var showWindowA by mutableStateOf(true)
        var showWindowB by mutableStateOf(true)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        try {
            compose.setContent {
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides store) {
                        if (showWindowA) {
                            ChatScreen(chat, "Window A", onBack = {}, onArchived = {})
                        }
                        if (showWindowB) {
                            CompositionLocalProvider(LocalActivityResultRegistryOwner provides pickerOwner) {
                                ChatScreen(chat, "Window B", onBack = {}, onArchived = {})
                            }
                        }
                    }
                }
            }
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Pre-archive A")
            compose.onAllNodes(hasSetTextAction())[1].performTextInput("Pre-archive B")
            compose.waitUntil(5_000) { store.get(key).text == "Pre-archive B" }

            chats.archiveSession(key)
            withTimeout(5_000) { chats.archiveEvents.first { events -> events.any { it.key == key } } }
            compose.waitForIdle()
            assertTrue("central archive callback must clear pre-archive draft", store.get(key).isEmpty)

            compose.onAllNodes(hasSetTextAction())[0].performTextInput("Newer draft from A")
            compose.waitUntil(5_000) { store.get(key).text == "Newer draft from A" }

            compose.onAllNodes(hasContentDescription("Attach file"))[1].performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Add files").performClick()
            chat.draft.await { it.pending == 0 && it.skipped != null }
            compose.waitForIdle()

            assertTrue("oversized file must not attach", chat.draft.value.items.isEmpty())
            assertEquals("failed attachment pick in Window B must not wipe Window A's draft", "Newer draft from A", store.get(key).text)

            showWindowB = false
            compose.waitForIdle()
            assertEquals("Window B disposing after a failed attachment pick must not wipe Window A's draft", "Newer draft from A", store.get(key).text)

            showWindowA = false
            compose.waitForIdle()
            assertEquals("Window A's draft must survive disposal", "Newer draft from A", store.get(key).text)
        } finally {
            oversized.delete()
            chats.close(purge = false)
        }
    }
}
