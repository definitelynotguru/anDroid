package dev.parthd.android.chat

import dev.parthd.android.Loadable
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.changes.ChangesController
import dev.parthd.android.chat.changes.DiffScope
import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.availabilityOf
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.FactoryRestException
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.SessionEvent
import java.util.Base64
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.jsonArray

class ChatControllerTest {
    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val credentials = syntheticCredentials

    @After
    fun tearDown() {
        chatScope.cancel()
        daemons.close()
    }

    private suspend fun connect(daemon: ScriptedDaemon): ReadyStretch = daemons.connect(daemon)

    // A LegacyOverrides on this scope launches each acknowledgement as a child of acknowledgements.
    private val acknowledgements = SupervisorJob(chatScope.coroutineContext.job)
    private val acknowledging = CoroutineScope(chatScope.coroutineContext + acknowledgements)

    private suspend fun acknowledged() = acknowledgements.children.toList().joinAll()

    /** As in MachinesRepository, each ready stretch enters the map and leaves while the socket is down. */
    private fun followed(stretch: ReadyStretch) = daemons.follow(chatScope, "box", stretch.connection)

    private fun messageIds(daemon: ScriptedDaemon) =
        daemon.calls.filter { it.first == "daemon.add_user_message" }.map { it.second.getValue("messageId").jsonPrimitive.content }

    /** Sends [text], then drops the socket before the daemon's answer, and waits for the reconnect's reload. */
    private suspend fun sendIntoADrop(daemon: ScriptedDaemon, chat: ChatController, text: String, attachments: List<Attachment> = emptyList()): RestoredDraft {
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val dropped = checkNotNull(daemon.socket)
        assertTrue(chat.send(text, attachments))
        withTimeout(5_000) { while (messageIds(daemon).isEmpty()) delay(10) }
        dropped.close(1001, "drop")
        val restored = withTimeout(5_000) { chat.restoredDrafts.first { it.isNotEmpty() }; checkNotNull(chat.takeRestoredDraft()) }
        assertEquals(text, restored.text)
        daemon.deferUntil = { _, _ -> null }
        withTimeout(5_000) { while (daemon.socket === dropped) delay(10) }
        chat.status.await { it == ChatStatus.Ready }
        return restored
    }

    @Test
    fun aReconnectTheConnectionListNeverShowedMissingStillReloadsTheChat() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val first = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow(mapOf(MachineId("box") to first))
        // A collector that stalls through the whole drop never sees the machine leave the map.
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val dropped = checkNotNull(daemon.socket)

        dropped.close(1001, "drop")
        val second = first.connection.readyStretch.await { it != null && it !== first }!!
        connections.value = mapOf(MachineId("box") to second)

        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.load_session" } < 2) delay(10) }
        chat.status.await { it == ChatStatus.Ready }
        Unit
    }

    @Test
    fun sessionFolderReachesFilesAndTaskFilesControllers() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = ""","cwd":"/work/repo"""")
        val stretch = connect(daemon)
        val chat = ChatController("box", SESSION, followed(stretch), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        assertEquals("/work/repo", chat.files.state.value.cwd)
        assertEquals("/work/repo", chat.filesFor(7).state.value.cwd)
    }

    @Test
    fun aDropAfterLoadSessionReturnsCannotPublishStaleReady() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val first = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow(mapOf(MachineId("box") to first))
        val secondLoadHeld = CountDownLatch(1)
        val firstLoadReturned = CountDownLatch(1)
        val holdFirstPublish = CountDownLatch(1)
        val gatedFirst = AtomicBoolean(false)
        val loads = AtomicInteger()
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.load_session" && loads.incrementAndGet() == 2) secondLoadHeld else null
        }

        val chat = ChatController(
            "box",
            SESSION,
            connections,
            credentials,
            broker,
            chatScope,
            beforeAttachPublish = {
                if (gatedFirst.compareAndSet(false, true)) {
                    firstLoadReturned.countDown()
                    holdFirstPublish.await(10, TimeUnit.SECONDS)
                }
            },
        )

        try {
            assertTrue(firstLoadReturned.await(5, TimeUnit.SECONDS))
            assertFalse(chat.status.value == ChatStatus.Ready)

            checkNotNull(daemon.socket).close(1001, "drop")
            val second = first.connection.readyStretch.await { it != null && it !== first }!!
            assertFalse(first.isActive)
            connections.value = mapOf(MachineId("box") to second)

            holdFirstPublish.countDown()
            delay(100)

            assertFalse("stale load_session must not publish Ready after drop", chat.status.value == ChatStatus.Ready)
            assertFalse("send must be rejected before the reconnected stretch finishes loading", chat.send("before reload"))
            assertEquals(0, daemon.calls.count { it.first == "daemon.add_user_message" })

            secondLoadHeld.countDown()
            chat.status.await { it == ChatStatus.Ready }
            assertTrue(chat.send("after reload"))
            withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.add_user_message" } < 1) delay(10) }
        } finally {
            holdFirstPublish.countDown()
            secondLoadHeld.countDown()
            chat.close()
        }
        Unit
    }

    @Test
    fun sendingAgainAMessageWhoseAnswerWasLostReusesItsMessageId() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ChatController("box", SESSION, followed(daemons.connect(daemon, sockets = 2)), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val restored = sendIntoADrop(daemon, chat, "Fix the build")
        val lostId = messageIds(daemon).single()

        assertTrue(chat.send("Fix the build"))
        withTimeout(5_000) { while (messageIds(daemon).size < 2) delay(10) }
        assertTrue("retyping the same text without a restored attempt must use a fresh id", messageIds(daemon)[1] != lostId)

        assertEquals(Submitted.Sent, chat.submit("Fix the build", retryAttempt = restored.retry))
        withTimeout(5_000) { while (messageIds(daemon).size < 3) delay(10) }
        assertEquals(lostId, messageIds(daemon)[2])
        chat.state.await { state -> state.items.none { it is TranscriptItem.Error } }
        Unit
    }

    @Test
    fun sendingAgainAMessageTheReloadShowsSendsNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, _ ->
            messageIds(daemon).firstOrNull()?.takeIf { method == "daemon.load_session" }?.let { id ->
                """{"session":{"messages":[{"id":"$id","role":"user","content":[{"type":"text","text":"Fix the build"}]}],"title":"Fix the build"},"settings":{"modelId":"m1","reasoningEffort":"high"}}"""
            }
        }
        val chat = ChatController("box", SESSION, followed(daemons.connect(daemon, sockets = 2)), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val restored = sendIntoADrop(daemon, chat, "Fix the build")
        val lostId = messageIds(daemon).single()
        chat.state.await { state -> state.items.any { it is TranscriptItem.UserMessage && !it.pending } }
        // The reload shows the message went through, so its error goes.
        chat.state.await { state -> state.items.none { it is TranscriptItem.Error } }

        assertTrue(chat.send("Fix the build"))
        withTimeout(5_000) { while (messageIds(daemon).size < 2) delay(10) }
        val secondId = messageIds(daemon)[1]
        assertTrue("retyping the same text after reload must send a new message with a fresh id", secondId != lostId)

        assertEquals(Submitted.Sent, chat.submit("Fix the build", retryAttempt = restored.retry))
        delay(300)
        assertEquals(2, messageIds(daemon).size)
        val state = chat.state.value
        assertTrue(state.items.none { it is TranscriptItem.Error })
    }

    @Test
    fun aLostSendThatALaterReloadShowsLosesItsErrorAfterAnotherSendCameBetween() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        // Only the reload after the second send shows the first one went through.
        daemon.answerFor = { method, _ ->
            messageIds(daemon).takeIf { method == "daemon.load_session" && it.size >= 2 }?.let { ids ->
                val messages = ids.zip(listOf("Fix the build", "Run the tests")).joinToString(",") { (id, text) ->
                    """{"id":"$id","role":"user","content":[{"type":"text","text":"$text"}]}"""
                }
                """{"session":{"messages":[$messages],"title":"Fix the build"},"settings":{"modelId":"m1","reasoningEffort":"high"}}"""
            }
        }
        val chat = ChatController("box", SESSION, followed(daemons.connect(daemon, sockets = 3)), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        sendIntoADrop(daemon, chat, "Fix the build")
        assertTrue(chat.send("Run the tests"))
        withTimeout(5_000) { while (messageIds(daemon).size < 2) delay(10) }

        checkNotNull(daemon.socket).close(1001, "drop")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.load_session" } < 3) delay(10) }
        chat.status.await { it == ChatStatus.Ready }

        val settled = chat.state.await { state -> state.items.count { it is TranscriptItem.UserMessage && !it.pending } == 2 }
        assertEquals(emptyList<TranscriptItem>(), settled.items.filterIsInstance<TranscriptItem.Error>())
    }

    @Test
    fun sendingAgainALostMessageWithItsFilePickedAgainReusesItsMessageId() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ChatController("box", SESSION, followed(daemons.connect(daemon, sockets = 2)), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        fun picked() = listOf(Attachment.Document("notes", "notes.txt", DocumentKind.Text, "Ship it".toByteArray()))
        val restored = sendIntoADrop(daemon, chat, "Fix the build", picked())
        val lostId = messageIds(daemon).single()

        assertTrue(chat.send("Fix the build", picked()))
        withTimeout(5_000) { while (messageIds(daemon).size < 2) delay(10) }
        assertTrue("re-picking the same file must use a fresh id", messageIds(daemon)[1] != lostId)

        assertEquals(1, chat.draft.value.items.size)
        assertEquals(Submitted.Sent, chat.submit("Fix the build", retryAttempt = restored.retry))
        withTimeout(5_000) { while (messageIds(daemon).size < 3) delay(10) }
        assertEquals(lostId, messageIds(daemon)[2])
    }

    @Test
    fun aDifferentSendAfterALostAnswerGetsItsOwnMessageIdAndEndsTheRetry() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ChatController("box", SESSION, followed(daemons.connect(daemon, sockets = 2)), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        sendIntoADrop(daemon, chat, "Fix the build")

        assertTrue(chat.send("Fix the build now"))
        withTimeout(5_000) { while (messageIds(daemon).size < 2) delay(10) }
        // Only the next send can be the retry, so the same text after another message is a new message.
        assertTrue(chat.send("Fix the build"))

        withTimeout(5_000) { while (messageIds(daemon).size < 3) delay(10) }
        assertEquals(3, messageIds(daemon).distinct().size)
    }

    @Test
    fun submittingEditedTextWithStaleRetryAttemptUsesAFreshId() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ChatController("box", SESSION, followed(daemons.connect(daemon, sockets = 2)), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val dropped = checkNotNull(daemon.socket)
        assertTrue(chat.send("Fix the build"))
        withTimeout(5_000) { while (messageIds(daemon).isEmpty()) delay(10) }
        val lostId = messageIds(daemon).single()
        dropped.close(1001, "drop")
        val restored = withTimeout(5_000) { chat.restoredDrafts.first { it.isNotEmpty() }; checkNotNull(chat.takeRestoredDraft()) }
        daemon.deferUntil = { _, _ -> null }
        withTimeout(5_000) { while (daemon.socket === dropped) delay(10) }
        chat.status.await { it == ChatStatus.Ready }

        assertEquals(Submitted.Sent, chat.submit("Fix the build now", retryAttempt = restored.retry))
        withTimeout(5_000) { while (messageIds(daemon).size < 2) delay(10) }
        assertEquals(2, messageIds(daemon).distinct().size)
        assertTrue(messageIds(daemon)[1] != lostId)
    }

    @Test
    fun sendingAgainAMessageTheDaemonRefusedGetsANewMessageId() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        assertTrue(chat.send("Fix the build"))
        assertEquals("Fix the build", withTimeout(5_000) { chat.restoredDrafts.first { it.isNotEmpty() }; chat.takeRestoredDraft()?.text })
        daemon.failing = emptySet()

        assertTrue(chat.send("Fix the build"))

        withTimeout(5_000) { while (messageIds(daemon).size < 2) delay(10) }
        assertEquals(2, messageIds(daemon).distinct().size)
    }

    @Test
    fun aRefusedAnswerLeavesNoneOfItsStreamedText() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }

        // What droid 1.10.0 sends when the model refuses: the partial answer, its retraction, a user-only note, then the turn's end.
        daemon.notify("""{"type":"droid_working_state_changed","newState":"streaming_assistant_message"}""")
        daemon.notify("""{"type":"assistant_text_delta","messageId":"a1","blockIndex":0,"textDelta":"Sure, here is"}""")
        chat.state.await { state -> state.items.any { it is TranscriptItem.AssistantText } }
        daemon.notify("""{"type":"assistant_message_retracted","messageId":"a1"}""")
        daemon.notify("""{"type":"agent_turn_completed","reason":"error"}""")
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")

        val settled = chat.state.await { !it.working }
        assertTrue(settled.items.none { it is TranscriptItem.AssistantText })
    }
    @Test
    fun aForkOfASessionWithAPlaceholderTitleIsNotNamedAfterThePlaceholder() {
        assertEquals("[Fork] Untitled", ChatController.forkTitle("New Session"))
        assertEquals("[Fork] Fix the build", ChatController.forkTitle("Fix the build"))
    }
    @Test
    fun loadsStreamsSendsAndReloadsOnANewConnection() = runBlocking {
        val first = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)

        chat.status.await { it == ChatStatus.Ready }
        val loaded = chat.state.await { it.items.isNotEmpty() }
        assertEquals(listOf(TranscriptItem.UserMessage("u1", "Hi")), loaded.items)
        assertEquals("Fix the build", loaded.title)
        assertEquals("synthetic-key", first.calls.first { it.first == "daemon.load_session" }.second.getValue("token").jsonPrimitive.content)
        assertEquals(listOf("m1", "m3"), chat.models.await { it.isNotEmpty() }.map { it.id })

        first.notify("""{"type":"droid_working_state_changed","newState":"streaming_assistant_message"}""")
        first.notify("""{"type":"assistant_text_delta","messageId":"a1","blockIndex":0,"textDelta":"Hel"}""")
        first.notify("""{"type":"assistant_text_delta","messageId":"a1","blockIndex":0,"textDelta":"lo"}""")
        val streamed = chat.state.await { state -> state.items.any { it is TranscriptItem.AssistantText && it.text == "Hello" } }
        assertTrue(streamed.working)

        chat.send("  Next  ")
        val sent = withTimeout(5_000) {
            while (first.calls.none { it.first == "daemon.add_user_message" }) delay(10)
            first.calls.first { it.first == "daemon.add_user_message" }.second
        }
        assertEquals("Next", sent.getValue("text").jsonPrimitive.content)
        val queued = chat.state.await { it.queued.isNotEmpty() }.queued.single()
        assertEquals("Next", queued.text)
        assertEquals(sent.getValue("messageId").jsonPrimitive.content, queued.id)

        val second = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]},{"id":"a1","role":"assistant","content":[{"type":"text","text":"Hello"}]}]""")
        connections.value = mapOf(MachineId("box") to connect(second))
        chat.state.await { state -> state.items.size == 2 && !state.working }
        assertEquals(1, second.calls.count { it.first == "daemon.load_session" })
        chat.close()
    }

    @Test
    fun aPermissionRequestShowsInItsSessionAndTheAnswerGoesBack() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        val other = ChatController("box", "s2", connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }

        daemon.request(
            "req-1",
            "daemon.request_permission",
            """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t1","name":"Execute","input":{"command":"ls"}},"confirmationType":"exec"}],
                "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}""",
        )
        val request = chat.state.await { it.pendingPermissions.isNotEmpty() }.pendingPermissions.single()
        assertEquals("req-1", request.requestId)
        assertTrue(other.state.value.pendingPermissions.isEmpty())

        assertTrue(chat.answer(request.requestId, PermissionAnswer("proceed_once")))
        val response = withTimeout(5_000) { daemon.responses.poll(5, TimeUnit.SECONDS) }
        assertEquals("req-1", response.getValue("id").jsonPrimitive.content)
        assertEquals("proceed_once", response.getValue("result").jsonObject.getValue("selectedOption").jsonPrimitive.content)
        chat.state.await { it.pendingPermissions.isEmpty() }
        chat.close()
        other.close()
    }

    @Test
    fun anOldTurnEndingDuringTheLoadDoesNotLeaveTheNewTurnsToolCancelled() = runBlocking {
        val daemon = ScriptedDaemon(
            """[{"id":"u2","role":"user","content":[{"type":"text","text":"Next"}]},
                {"id":"a2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"Execute","input":{"command":"ls"}}]}]""",
            loadExtra = ""","isAgentLoopInProgress":true,"workingState":"executing_tool"""",
        )
        daemon.beforeAnswer = { method ->
            if (method == "daemon.load_session") daemon.notify("""{"type":"agent_turn_completed","reason":"completed","turnId":"turn-old"}""")
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        fun tool() = chat.state.value.items.filterIsInstance<TranscriptItem.ToolRun>().single { it.key == "t2" }
        daemon.notify("""{"type":"session_title_updated","title":"after load"}""")
        chat.state.await { it.title == "after load" }
        assertEquals(ToolStatus.Running, tool().status)

        daemon.notify("""{"type":"tool_execution_phase_changed","toolUseId":"t2","toolName":"Execute","phase":"executing"}""")
        daemon.notify("""{"type":"session_title_updated","title":"after executing"}""")
        chat.state.await { it.title == "after executing" }
        assertEquals(ToolStatus.Running, tool().status)

        daemon.notify("""{"type":"tool_result","messageId":"a2","toolUseId":"t2","content":"build.gradle.kts"}""")
        chat.state.await { state -> state.items.any { it is TranscriptItem.ToolRun && it.result != null } }
        assertEquals(ToolStatus.Done, tool().status)
        assertEquals("build.gradle.kts", tool().result)
        chat.close()
    }

    @Test
    fun eventsBeforeTheLoadResponseAreDroppedAndTheStreamingBlockKeepsGrowing() = runBlocking {
        val daemon = ScriptedDaemon(
            """[{"id":"u1","role":"user","content":[{"type":"text","text":"Say hello"}]},
                {"id":"a1","role":"assistant","content":[{"type":"text","text":"Hel"}]}]""",
            loadExtra = ""","isAgentLoopInProgress":true,"workingState":"streaming_assistant_message"""",
        )
        daemon.beforeAnswer = { method ->
            if (method == "daemon.load_session") {
                daemon.notify("""{"type":"agent_turn_completed","reason":"completed","turnId":"turn-old"}""")
                daemon.notify("""{"type":"assistant_text_delta","messageId":"a1","blockIndex":0,"textDelta":"l"}""")
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }

        daemon.notify("""{"type":"assistant_text_delta","messageId":"a1","blockIndex":0,"textDelta":"lo"}""")
        daemon.notify("""{"type":"agent_turn_completed","reason":"cancelled","turnId":"turn-new"}""")
        val settled = chat.state.await { state -> state.items.lastOrNull() is TranscriptItem.Interrupted }
        assertEquals(
            listOf(
                TranscriptItem.UserMessage("u1", "Say hello"),
                TranscriptItem.AssistantText("a1/0", "a1", "Hello", streaming = false),
                TranscriptItem.Interrupted("interrupted/turn-new"),
            ),
            settled.items,
        )
        chat.close()
    }

    @Test
    fun aFailedLoadShowsFailedAndRetryLoadsAgain() = runBlocking {
        val daemon = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""", failLoads = 1)
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)

        assertEquals(ChatStatus.Failed("daemon.load_session refused"), chat.status.await { it is ChatStatus.Failed })
        chat.retry()
        chat.status.await { it == ChatStatus.Ready }
        assertEquals(2, daemon.calls.count { it.first == "daemon.load_session" })
        assertEquals(listOf(TranscriptItem.UserMessage("u1", "Hi")), chat.state.await { it.items.isNotEmpty() }.items)
        chat.close()
    }

    @Test
    fun aSendBeforeTheSessionIsReadyIsRefusedAndChangesNothing() = runBlocking {
        val loadAnswered = CountDownLatch(1)
        val daemon = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""")
        daemon.beforeAnswer = { method -> if (method == "daemon.load_session") loadAnswered.await(5, TimeUnit.SECONDS) }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)

        assertEquals(ChatStatus.Connecting, chat.status.value)
        assertFalse(chat.send("Hello"))
        assertEquals(SessionState(), chat.state.value)

        connections.value = mapOf(MachineId("box") to connect(daemon))
        chat.status.await { it == ChatStatus.Loading }
        assertFalse(chat.send("Hello"))
        assertEquals(SessionState(), chat.state.value)

        loadAnswered.countDown()
        chat.status.await { it == ChatStatus.Ready }
        assertEquals(listOf(TranscriptItem.UserMessage("u1", "Hi")), chat.state.await { it.items.isNotEmpty() }.items)
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun aBlankSendIsIgnored() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val before = chat.state.await { it.settings != null }

        assertFalse(chat.send(" \n\t "))
        delay(200)
        assertEquals(before, chat.state.value)
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun aRefusalWithItsOwnHandlerGetsTheReasonAndLeavesTheComposerAlone() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }

        val refused = kotlinx.coroutines.CompletableDeferred<Pair<String, String>>()
        assertTrue(chat.send(" [resume the mission] ") { text, reason -> refused.complete(text to reason) })
        assertEquals("[resume the mission]" to "daemon.add_user_message refused", withTimeout(5_000) { refused.await() })
        assertEquals(null, kotlinx.coroutines.withTimeoutOrNull(300) { chat.restoredDrafts.first { it.isNotEmpty() }.first().text })
        chat.close()
    }

    @Test
    fun aRefusedSendReplacesThePendingMessageWithAnErrorThatSurvivesAReload() = runBlocking {
        val first = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.settings != null }

        assertTrue(chat.send(" Hello "))
        assertEquals("Hello", withTimeout(5_000) { chat.restoredDrafts.first { it.isNotEmpty() }; chat.takeRestoredDraft()?.text })
        val failed = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }
        val id = first.calls.single { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content
        val error = TranscriptItem.Error("error/$id", "daemon.add_user_message refused")
        assertEquals(listOf(error), failed.items)

        val second = ScriptedDaemon("""[{"id":"u0","role":"user","content":[{"type":"text","text":"Earlier"}]}]""")
        connections.value = mapOf(MachineId("box") to connect(second))
        val reloaded = chat.state.await { state -> state.items.any { it.key == "u0" } }
        assertEquals(listOf(TranscriptItem.UserMessage("u0", "Earlier"), error), reloaded.items)
        chat.close()
    }

    private suspend fun ChatController.failedRename(): String {
        rename("Better title")
        return state.await { state -> state.items.any { it is TranscriptItem.Error } }.items.filterIsInstance<TranscriptItem.Error>().single().key
    }

    @Test
    fun aKeptErrorStaysWhereItHappenedAcrossAReload() = runBlocking {
        val hi = """{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}"""
        val reply = """{"id":"a1","role":"assistant","content":[{"type":"text","text":"Hello"}]}"""
        val first = ScriptedDaemon("[$hi]", failing = setOf("daemon.rename_session"))
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val error = chat.failedRename()
        first.notify("""{"type":"create_message","message":$reply}""")
        chat.state.await { state -> state.items.any { it.key == "a1/0" } }

        val later = """{"id":"u2","role":"user","content":[{"type":"text","text":"Later"}]}"""
        connections.value = mapOf(MachineId("box") to connect(ScriptedDaemon("[$hi,$reply,$later]")))
        val reloaded = chat.state.await { state -> state.items.any { it.key == "u2" } }
        assertEquals(listOf("u1", error, "a1/0", "u2"), reloaded.items.map { it.key })
        chat.close()
    }

    @Test
    fun aKeptErrorOlderThanTheLoadedMessagesIsDropped() = runBlocking {
        val first = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""", failing = setOf("daemon.rename_session"))
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.failedRename()

        val newer = ScriptedDaemon("""[{"id":"a9","role":"assistant","content":[{"type":"text","text":"Much later"}]}]""", loadExtra = ""","hasOlderMessages":true""")
        connections.value = mapOf(MachineId("box") to connect(newer))
        val reloaded = chat.state.await { state -> state.items.any { it.key == "a9/0" } }
        assertEquals(listOf("a9/0"), reloaded.items.map { it.key })
        chat.close()
    }

    @Test
    fun twoKeptErrorsWithNoShownRowBeforeThemSurviveAReloadOfTheSameHistory() = runBlocking {
        val hidden = """[{"id":"h1","role":"user","hiddenFromUserViews":true,"content":[{"type":"text","text":"Hidden"}]}]"""
        val partial = ""","hasOlderMessages":true"""
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(ScriptedDaemon(hidden, loadExtra = partial, failing = setOf("daemon.rename_session")))))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.rename("First")
        chat.state.await { state -> state.items.count { it is TranscriptItem.Error } == 1 }
        chat.rename("Second")
        val errors = chat.state.await { state -> state.items.count { it is TranscriptItem.Error } == 2 }.items.map { it.key }

        connections.value = emptyMap()
        chat.status.await { it == ChatStatus.Connecting }
        val reloaded = ScriptedDaemon(hidden, loadExtra = partial)
        connections.value = mapOf(MachineId("box") to connect(reloaded))
        chat.status.await { it == ChatStatus.Ready }
        reloaded.notify("""{"type":"session_title_updated","title":"Reloaded"}""")
        assertEquals(errors, chat.state.await { it.title == "Reloaded" }.items.map { it.key })
        chat.close()
    }

    @Test
    fun aKeptErrorAfterAnInterruptionStaysWhenTheLoadedMessagesStartAtTheInterruptionsSecondMessage() = runBlocking {
        val count = """{"id":"u1","role":"user","content":[{"type":"text","text":"Count"}]}"""
        val cancelled = """{"id":"c1","role":"system","parentId":"u1","content":[{"type":"text","text":"Request cancelled by user"}]}"""
        val interrupted = """{"id":"c2","role":"system","parentId":"c1","content":[{"type":"text","text":"Request interrupted by user"}]}"""
        val first = ScriptedDaemon("[$count]", failing = setOf("daemon.rename_session"))
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        first.notify("""{"type":"create_message","message":$cancelled}""")
        first.notify("""{"type":"create_message","message":$interrupted}""")
        first.notify("""{"type":"agent_turn_completed","reason":"cancelled","turnId":"u1"}""")
        first.notify("""{"type":"session_title_updated","title":"Settled"}""")
        chat.state.await { it.title == "Settled" }
        val error = chat.failedRename()

        val later = """{"id":"u2","role":"user","content":[{"type":"text","text":"Later"}]}"""
        connections.value = emptyMap()
        chat.status.await { it == ChatStatus.Connecting }
        val reloaded = ScriptedDaemon("[$interrupted,$later]", loadExtra = ""","hasOlderMessages":true""")
        connections.value = mapOf(MachineId("box") to connect(reloaded))
        chat.status.await { it == ChatStatus.Ready }
        reloaded.notify("""{"type":"session_title_updated","title":"Reloaded"}""")
        assertEquals(listOf("interrupted/c2", error, "u2"), chat.state.await { it.title == "Reloaded" }.items.map { it.key })
        chat.close()
    }

    @Test
    fun aGitActionRecordsAMarkerThenHandsTheDroidItsInstructions() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = ""","cwd":"/repo"""")
        daemon.gitDiff = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main","defaultBranch":"main",
            "remoteUrl":"git@github.com:owner/repo.git","unstagedFiles":[{"path":"a.kt","additions":1,"deletions":0,"status":"modified"}],
            "unstagedTotalAdditions":1,"pullRequestStatus":{"state":"none"}}}"""
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null }
        chat.state.await { it.cwd == "/repo" }

        assertTrue(chat.runGitAction(GitAction.Commit))
        val sent = withTimeout(5_000) {
            while (daemon.calls.count { it.first == "daemon.add_user_message" } < 2) delay(10)
            daemon.calls.filter { it.first == "daemon.add_user_message" }.map { it.second }
        }
        assertEquals("<factory-git-action>\ncommit\n</factory-git-action>", sent[0].getValue("text").jsonPrimitive.content)
        assertEquals("user_only", sent[0].getValue("visibility").jsonPrimitive.content)
        assertEquals("true", sent[0].getValue("skipAgentLoop").jsonPrimitive.content)
        assertEquals("llm_only", sent[1].getValue("visibility").jsonPrimitive.content)
        assertFalse(sent[1].containsKey("skipAgentLoop"))
        assertTrue(sent[1].getValue("text").jsonPrimitive.content.endsWith("Working directory: `/repo`"))
        chat.close()
    }

    private suspend fun withPreStartCancellation(
        daemon: ScriptedDaemon,
        prepare: suspend (ChatController) -> Unit = {},
        trigger: (ChatController) -> Unit,
        verify: suspend (ChatController) -> Unit,
    ) {
        val queueNew = AtomicBoolean(false)
        val queued = ConcurrentLinkedQueue<Runnable>()
        val switchable = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (queueNew.get()) queued.add(block) else Dispatchers.Default.dispatch(context, block)
            }
        }
        val parentScope = CoroutineScope(SupervisorJob() + switchable)
        try {
            val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, parentScope)
            chat.status.await { it == ChatStatus.Ready }
            prepare(chat)

            val chatJob = parentScope.coroutineContext.job.children.single()
            val before = chatJob.children.toSet()
            queueNew.set(true)
            trigger(chat)
            val launched = chatJob.children.toSet() - before
            assertTrue(launched.isNotEmpty())
            launched.forEach { it.cancel() }
            queueNew.set(false)
            while (true) {
                val next = queued.poll() ?: break
                next.run()
            }

            verify(chat)
            chat.close()
        } finally {
            queueNew.set(false)
            parentScope.cancel()
        }
    }

    @Test
    fun aGitActionCancelledBeforeItStartsLeavesGitActionsRunnable() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main","defaultBranch":"main",
            "remoteUrl":"git@github.com:owner/repo.git","unstagedFiles":[{"path":"a.kt","additions":1,"deletions":0,"status":"modified"}],
            "unstagedTotalAdditions":1,"pullRequestStatus":{"state":"none"}}}"""
        withPreStartCancellation(
            daemon = daemon,
            prepare = { chat -> chat.changes.state.await { it.diff != null } },
            trigger = { chat -> assertTrue(chat.runGitAction(GitAction.Commit)) },
            verify = { chat ->
                assertTrue(chat.runGitAction(GitAction.Commit))
                withTimeout(5_000) {
                    while (daemon.calls.count { it.first == "daemon.add_user_message" } < 2) delay(10)
                }
            },
        )
    }

    @Test
    fun aCompressCancelledBeforeItStartsReturnsCompactionToIdle() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}"""))
        withPreStartCancellation(
            daemon = daemon,
            trigger = { chat -> assertEquals(Submitted.Sent, chat.submit("/compress")) },
            verify = { chat -> assertEquals(Compaction.Idle, chat.compaction.value) },
        )
    }

    @Test
    fun aForkCancelledBeforeItStartsClearsForking() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.fork_session" to """{"newSessionId":"s-fork"}"""))
        withPreStartCancellation(
            daemon = daemon,
            trigger = { chat -> chat.fork("[Fork] First") },
            verify = { chat ->
                assertFalse(chat.forking.value)
                chat.fork("[Fork] Retry")
                assertEquals(Forked("s-fork", "[Fork] Retry"), withTimeout(5_000) { chat.forks.first() })
                assertFalse(chat.forking.await { !it })
            },
        )
    }

    private suspend fun gitReady(daemon: ScriptedDaemon, pullRequest: String = """{"state":"none"}""", remote: String = "git@github.com:owner/repo.git"): ChatController {
        daemon.gitDiff = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main","defaultBranch":"main",
            "remoteUrl":"$remote","unstagedFiles":[{"path":"a.kt","additions":1,"deletions":0,"status":"modified"}],
            "unstagedTotalAdditions":1,"pullRequestStatus":$pullRequest}}"""
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null }
        return chat
    }

    @Test
    fun aStatsOnlyRefreshDropsHunksThatNoLongerMatch() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = gitReady(daemon)
        chat.changes.refresh()
        chat.changes.state.await { it.scopes.isNotEmpty() && !it.loading }
        chat.changes.refresh(statsOnly = true)
        val after = chat.changes.state.await { !it.loading && it.scopes.isEmpty() }
        assertTrue(after.diff != null)
        chat.close()
    }

    // Both state changes can land before the settle watcher looks, so it must not need to see the turn running.
    @Test
    fun everyTurnRefreshesTheChangesHoweverQuicklyItEnds() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = gitReady(daemon)
        fun diffs() = daemon.calls.count { it.first == "daemon.get_git_diff" }
        repeat(20) { turn ->
            val before = diffs()
            daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
            daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
            val refreshed = withTimeoutOrNull(5_000) { while (diffs() == before) delay(10) }
            assertNotNull("turn ${turn + 1} ended without a diff refresh", refreshed)
        }
        chat.close()
    }

    @Test
    fun aStackedPullRequestHandsTheDroidDesktopsStackedInstructions() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = gitReady(daemon, """{"state":"open","url":"https://github.com/owner/repo/pull/7"}""")
        val stacked = requireNotNull(GitAction.fromWire("create-stacked-pull-request"))
        assertTrue(chat.runGitAction(stacked))
        val sent = withTimeout(5_000) {
            while (daemon.calls.count { it.first == "daemon.add_user_message" } < 2) delay(10)
            daemon.calls.filter { it.first == "daemon.add_user_message" }.map { it.second }
        }
        assertEquals("<factory-git-action>\ncreate-stacked-pull-request\n</factory-git-action>", sent[0].getValue("text").jsonPrimitive.content)
        val prompt = sent[1].getValue("text").jsonPrimitive.content
        assertTrue(prompt.startsWith("## Overview\nCreate a stacked pull request on top of the existing pull request for `feature`.\n"))
        assertTrue(prompt.endsWith("Existing pull request: `https://github.com/owner/repo/pull/7`\nBase branch: `feature`"))
        chat.close()
    }

    private fun resolved(branch: String, remote: String = "git@github.com:owner/repo.git") =
        """{"statuses":[{"subject":{"kind":"branch","sessionId":"$SESSION"},"branch":"$branch","status":{"state":"open","url":"https://github.com/owner/repo/pull/7"},""" +
            """"resolvedAt":1,"staleAfterMs":300000,"provider":"github","remoteUrl":"$remote"}]}"""

    @Test
    fun aDiffWithoutAPrStatusAsksTheDaemonForItAndOffersStackedPrs() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to resolved("feature")))
        val chat = gitReady(daemon, "null")
        val state = withTimeout(5_000) { chat.changes.state.await { it.diff?.pullRequestStatus != null } }
        assertEquals("https://github.com/owner/repo/pull/7", availabilityOf(state.diff).requestUrl)
        assertEquals(
            listOf(GitAction.Commit, GitAction.CommitAndPush, GitAction.Push, GitAction.ViewPullRequest, GitAction.CreateStackedDraftPullRequest, GitAction.CreateStackedPullRequest),
            availabilityOf(state.diff).menu,
        )
        val lookup = daemon.calls.first { it.first == "daemon.resolve_pull_request_statuses" }.second
        assertEquals("""{"lookups":[{"subject":{"sessionId":"$SESSION","kind":"branch"},"invalidate":false,"reason":"branch_resolved"}]}""", lookup.toString())
        chat.close()
    }

    @Test
    fun aResolvedStatusForAnotherBranchOrRemoteIsDropped() = runBlocking {
        listOf(resolved("other"), resolved("feature", remote = "git@github.com:someone/else.git")).forEach { answer ->
            val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to answer))
            val chat = gitReady(daemon, "null")
            withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.resolve_pull_request_statuses" }) delay(10) }
            delay(300)
            assertEquals(null, chat.changes.state.value.diff?.pullRequestStatus)
            chat.close()
        }
    }

    @Test
    fun aFinishedGitActionLooksUpThePrPastTheDaemonsCache() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to resolved("feature")))
        val chat = gitReady(daemon)
        assertTrue(chat.runGitAction(GitAction.CreatePullRequest))
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        val state = withTimeout(5_000) { chat.changes.state.await { it.diff?.pullRequestStatus?.state == "open" } }
        assertEquals("https://github.com/owner/repo/pull/7", availabilityOf(state.diff).requestUrl)
        val lookups = daemon.calls.filter { it.first == "daemon.resolve_pull_request_statuses" }.map { it.second.toString() }
        assertEquals(listOf("""{"lookups":[{"subject":{"sessionId":"$SESSION","kind":"branch"},"invalidate":true,"reason":"git_action_completed"}]}"""), lookups)

        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } < 3) delay(10) }
        delay(300)
        assertEquals(1, daemon.calls.count { it.first == "daemon.resolve_pull_request_statuses" })
        chat.close()
    }

    @Test
    fun aGitActionThatNeverStartedLeavesTheNextTurnsRefreshAlone() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"), answers = mapOf("daemon.resolve_pull_request_statuses" to resolved("feature")))
        val chat = gitReady(daemon)
        assertTrue(chat.runGitAction(GitAction.CreatePullRequest))
        chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }
        val fetches = daemon.calls.count { it.first == "daemon.get_git_diff" }

        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } <= fetches) delay(10) }
        delay(300)
        assertEquals(0, daemon.calls.count { it.first == "daemon.resolve_pull_request_statuses" })
        chat.close()
    }

    @Test
    fun aManualRefreshLooksUpThePrPastTheDaemonsCache() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to resolved("feature")))
        val chat = gitReady(daemon)
        chat.changes.refresh(manual = true)
        val state = withTimeout(5_000) { chat.changes.state.await { it.diff?.pullRequestStatus?.state == "open" } }
        assertTrue(availabilityOf(state.diff).allows(GitAction.CreateStackedPullRequest))
        val lookup = daemon.calls.single { it.first == "daemon.resolve_pull_request_statuses" }.second
        assertEquals("""{"lookups":[{"subject":{"sessionId":"$SESSION","kind":"branch"},"invalidate":true,"reason":"manual_refresh"}]}""", lookup.toString())
        chat.close()
    }

    @Test
    fun aSelfHostedRemoteTakesItsProviderFromTheResolvedAnswer() = runBlocking {
        val remote = "https://gitlab.example.com/group/repo.git"
        val answer = """{"statuses":[{"subject":{"kind":"branch","sessionId":"$SESSION"},"branch":"feature",""" +
            """"status":{"state":"open","url":"https://gitlab.example.com/group/repo/-/merge_requests/3"},"resolvedAt":1,"staleAfterMs":300000,"provider":"gitlab","remoteUrl":"$remote"}]}"""
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to answer))
        val chat = gitReady(daemon, "null", remote = remote)
        val state = withTimeout(5_000) { chat.changes.state.await { it.diff?.pullRequestStatus != null } }
        assertEquals("gitlab", state.diff?.pullRequestProvider)
        assertEquals("https://gitlab.example.com/group/repo/-/merge_requests/3", availabilityOf(state.diff).requestUrl)
        assertTrue(availabilityOf(state.diff).allows(GitAction.CreateStackedDraftPullRequest))
        chat.close()
    }

    @Test
    fun aFailedOrEmptyLookupKeepsTheDiffWithoutAnError() = runBlocking {
        listOf(
            ScriptedDaemon("[]", errors = mapOf("daemon.resolve_pull_request_statuses" to """{"code":-32000,"message":"boom"}""")),
            ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to """{"statuses":[]}""")),
        ).forEach { daemon ->
            val chat = gitReady(daemon, "null")
            withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.resolve_pull_request_statuses" }) delay(10) }
            delay(300)
            val state = chat.changes.state.value
            assertEquals(null, state.error)
            assertEquals("feature", state.diff?.branch)
            assertEquals(null, state.diff?.pullRequestStatus)
            assertFalse(availabilityOf(state.diff).allows(GitAction.CreateStackedPullRequest))
            chat.close()
        }
    }
    @Test
    fun aDiffThatCarriesAPrStatusAsksForNoOther() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = gitReady(daemon, """{"state":"none"}""")
        delay(300)
        assertEquals(0, daemon.calls.count { it.first == "daemon.resolve_pull_request_statuses" })
        chat.close()
    }

    @Test
    fun viewingAPullRequestSendsNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = gitReady(daemon, """{"state":"open","url":"https://github.com/owner/repo/pull/7"}""")
        assertFalse(chat.runGitAction(GitAction.ViewPullRequest))
        delay(100)
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun aSecondTapBeforeTheTurnStartsIsIgnored() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = gitReady(daemon)
        assertTrue(chat.runGitAction(GitAction.Commit))
        assertFalse(chat.runGitAction(GitAction.Commit))
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.add_user_message" } < 2) delay(10) }
        assertFalse(chat.runGitAction(GitAction.CommitAndPush))
        delay(100)
        assertEquals(2, daemon.calls.count { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun aPromptThatFailsAfterTheMarkerIsReportedAndFreesTheButton() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.beforeAnswer = { method ->
            if (method == "daemon.add_user_message" && daemon.calls.count { it.first == method } == 2) daemon.failing = setOf(method)
        }
        val chat = gitReady(daemon)
        assertTrue(chat.runGitAction(GitAction.Commit))
        val failed = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }
        val error = failed.items.filterIsInstance<TranscriptItem.Error>().single()
        assertTrue(error.message, error.message.startsWith(ChatController.GIT_ACTION_NOT_STARTED))
        daemon.failing = emptySet()
        withTimeout(5_000) { while (!chat.runGitAction(GitAction.Commit)) delay(10) }
        chat.close()
    }

    @Test
    fun aDirectCommitRefreshesOnlyTheStatsOfAHiddenPane() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main"}}"""
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null }
        val fetches = daemon.calls.count { it.first == "daemon.get_git_diff" }

        chat.changes.commit("  Fix it  ")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } <= fetches) delay(10) }
        assertEquals("Fix it", daemon.calls.single { it.first == "daemon.git_commit" }.second.getValue("message").jsonPrimitive.content)
        assertEquals("true", daemon.calls.last { it.first == "daemon.get_git_diff" }.second["statsOnly"]?.jsonPrimitive?.content)
        chat.close()
    }

    @Test
    fun aDirectCommitFromTheShownPaneReloadsItsHunks() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }
        chat.showChanges(true)
        chat.changes.state.await { it.scopes.isNotEmpty() && !it.loading }
        val fetches = daemon.calls.count { it.first == "daemon.get_git_diff" }

        chat.changes.commit("Fix it")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } <= fetches) delay(10) }
        val settled = chat.changes.state.await { !it.loading && !it.committing }

        assertEquals(null, daemon.calls.last { it.first == "daemon.get_git_diff" }.second["statsOnly"]?.jsonPrimitive?.content)
        assertEquals(listOf("a.kt"), settled.scopes.getValue(DiffScope.Uncommitted).diffs.map { it.path })
        chat.close()
    }

    @Test
    fun aFailedDiffRefreshKeepsThePreviousDiffWithRefreshError() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }
        chat.showChanges(true)
        chat.changes.state.await { it.scopes.isNotEmpty() && !it.loading }

        daemon.errors = mapOf("daemon.get_git_diff" to """{"code":-32000,"message":"diff refresh refused"}""")
        chat.changes.refresh()
        val after = chat.changes.state.await { !it.loading && it.error != null }

        assertTrue(after.body is Loadable.Content)
        assertEquals(listOf("a.kt"), after.scopes.getValue(DiffScope.Uncommitted).diffs.map { it.path })
        assertEquals("diff refresh refused", after.error)
        chat.close()
    }

    @Test
    fun aRefusedDirectGitCommitClearsCommittingAndSetsCommitError() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }

        daemon.errors = mapOf("daemon.git_commit" to """{"code":-32000,"message":"nothing to commit"}""")
        chat.changes.commit("Fix it")
        val after = chat.changes.state.await { !it.committing && it.commitError != null }

        assertEquals("nothing to commit", after.commitError)
        chat.close()
    }

    @Test
    fun aDirectCommitTheDaemonRefusesBySuccessClearsCommittingAndSetsCommitError() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        daemon.answers = mapOf("daemon.git_commit" to """{"success":false}""")
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }
        var done = 0

        chat.changes.commit("Fix it") { done++ }
        val after = chat.changes.state.await { !it.committing && it.commitError != null }

        assertEquals(ChangesController.FAILED_TO_COMMIT, after.commitError)
        assertEquals(0, done)
        assertEquals(1, daemon.calls.count { it.first == "daemon.get_git_diff" })
        chat.close()
    }

    @Test
    fun retryingChangesAfterInitialFailureReturnsToContent() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            errors = mapOf("daemon.get_git_diff" to """{"code":-32000,"message":"temporary diff failure"}"""),
        )
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val failed = chat.changes.state.await { it.body is Loadable.Failed }
        assertEquals("temporary diff failure", failed.error)

        daemon.errors = emptyMap()
        chat.changes.refresh(manual = true)
        val recovered = chat.changes.state.await { it.body is Loadable.Content && !it.loading }

        assertEquals(null, recovered.error)
        assertTrue(recovered.diff != null)
        chat.close()
    }

    @Test
    fun loadSessionDirectoryNotFoundDoesNotMarkSessionGoneWhileEntityNotFoundDoes() = runBlocking {
        val missingDirDaemon = ScriptedDaemon(
            "[]",
            errors = mapOf("daemon.load_session" to """{"code":-32602,"message":"Directory not found"}"""),
        )
        val dirStretch = connect(missingDirDaemon)
        val dirChat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to dirStretch)), credentials, broker, chatScope)
        val dirFailed = dirChat.status.await { it is ChatStatus.Failed } as ChatStatus.Failed
        assertFalse(dirFailed.gone)
        assertEquals(null, sessionGone(dirStretch.connection, SessionKey(MachineId("box"), SESSION)).value)
        dirChat.close()

        val goneDaemon = ScriptedDaemon(
            "[]",
            errors = mapOf("daemon.load_session" to """{"code":-32004,"message":"Session not found"}"""),
        )
        val goneStretch = connect(goneDaemon)
        val goneChat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to goneStretch)), credentials, broker, chatScope)
        val goneFailed = goneChat.status.await { it is ChatStatus.Failed } as ChatStatus.Failed
        assertTrue(goneFailed.gone)
        assertEquals("Session not found", sessionGone(goneStretch.connection, SessionKey(MachineId("box"), SESSION)).value)
        goneChat.close()
    }

    @Test
    fun aRepositoryWithoutGitIsUnavailable() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        val changes = chat.changes.state.await { it.unavailable }
        assertEquals("not_git_repository", changes.unavailableReason)
        assertFalse(chat.runGitAction(GitAction.Commit))
        chat.close()
    }

    @Test
    fun settingsTapsAndStopWhileTheMachineIsAwayAddNoErrorRow() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = ""","isAgentLoopInProgress":true,"workingState":"thinking"""")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.models.await { it.isNotEmpty() }
        val settings = chat.state.await { it.settings != null && it.working }.settings

        connections.value = emptyMap()
        chat.status.await { it == ChatStatus.Connecting }
        chat.setAutonomy("low")
        chat.setInteractionMode(MODE_SPEC)
        chat.cycleReasoningEffort()
        chat.stop()
        delay(300)

        assertEquals(settings, chat.state.value.settings)
        assertEquals(emptyList<TranscriptItem>(), chat.state.value.items.filterIsInstance<TranscriptItem.Error>())
        chat.close()
    }

    private suspend fun ScriptedDaemon.settingsCalls(count: Int) = withTimeout(5_000) {
        while (calls.count { it.first == "daemon.update_session_settings" } < count) delay(10)
        calls.filter { it.first == "daemon.update_session_settings" }.map { it.second }
    }

    private suspend fun readyWithModels(daemon: ScriptedDaemon): ChatController {
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        // The settings show a moment before Ready, and a tap before Ready sends nothing.
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.settings != null }
        chat.models.await { it.isNotEmpty() }
        return chat
    }

    @Test
    fun tappingTheMeterCyclesTheModelsEffortsAndShowsEachAtOnce() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyWithModels(daemon)

        chat.cycleReasoningEffort()
        chat.state.await { it.settings?.reasoningEffort == "low" }
        chat.cycleReasoningEffort()
        val sent = daemon.settingsCalls(2)
        assertEquals(listOf("low", "medium"), sent.map { it.getValue("reasoningEffort").jsonPrimitive.content })
        assertEquals(setOf("sessionId", "reasoningEffort"), sent.first().keys)
        chat.close()
    }

    @Test
    fun pickingAutonomyOffSendsItAndShowsIt() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyWithModels(daemon)

        chat.setAutonomy("off")
        val sent = daemon.settingsCalls(1).single()
        assertEquals(mapOf("sessionId" to SESSION, "autonomyLevel" to "off"), sent.mapValues { it.value.jsonPrimitive.content })
        chat.state.await { it.settings?.autonomyLevel == "off" }
        chat.close()
    }

    @Test
    fun specModeSendsTheInteractionModeAndARefusalRestoresIt() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyWithModels(daemon)

        chat.setInteractionMode(MODE_SPEC)
        val sent = daemon.settingsCalls(1).single()
        assertEquals("spec", sent.getValue("interactionMode").jsonPrimitive.content)
        assertEquals(setOf("sessionId", "interactionMode"), sent.keys)
        chat.state.await { it.settings?.interactionMode == MODE_SPEC }

        daemon.failing = setOf("daemon.update_session_settings")
        chat.setInteractionMode(MODE_NORMAL)
        chat.state.await { state -> state.settings?.interactionMode == MODE_SPEC && state.items.any { it is TranscriptItem.Error } }
        chat.close()
    }

    @Test
    fun twoRefusedTapsEndAtTheOriginalSettings() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.update_session_settings"))
        val chat = readyWithModels(daemon)
        val before = chat.state.value.settings

        chat.setAutonomy("medium")
        chat.setAutonomy("high")
        daemon.settingsCalls(2)
        chat.state.await { state -> state.items.count { it is TranscriptItem.Error } == 2 }
        assertEquals(before, chat.state.value.settings)
        chat.close()
    }

    @Test
    fun aRefusedTapKeepsTheNewerTapThatWasAccepted() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.update_session_settings"))
        daemon.beforeAnswer = { method ->
            if (method == "daemon.update_session_settings" && daemon.calls.count { it.first == method } == 2) daemon.failing = emptySet()
        }
        val chat = readyWithModels(daemon)

        chat.setAutonomy("medium")
        chat.setAutonomy("high")
        daemon.settingsCalls(2)
        chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }
        delay(200)
        assertEquals("high", chat.state.value.settings?.autonomyLevel)
        chat.close()
    }

    @Test
    fun aDaemonSettingsChangeDuringARefusedTapSurvivesTheRollback() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.update_session_settings"))
        daemon.beforeAnswer = { method ->
            if (method == "daemon.update_session_settings") {
                daemon.notify("""{"type":"settings_updated","settings":{"modelId":"m3"}}""")
                // Lets the controller reduce the event before the refusal lands.
                Thread.sleep(200)
            }
        }
        val chat = readyWithModels(daemon)

        chat.setAutonomy("medium")
        val settled = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }
        assertEquals("m3", settled.settings?.modelId)
        assertEquals("low", settled.settings?.autonomyLevel)
        chat.close()
    }

    @Test
    fun theModelsLoadWithoutWaitingForTheSession() = runBlocking {
        val daemon = ScriptedDaemon("[]", failLoads = 1)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it is ChatStatus.Failed }
        assertEquals(listOf("m1", "m3"), chat.models.await { it.isNotEmpty() }.map { it.id })
        chat.close()
    }

    @Test
    fun aModelWithoutTheCurrentEffortTakesItsDefault() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyWithModels(daemon)

        chat.setModel(chat.models.value.single { it.id == "m3" })
        val sent = daemon.settingsCalls(1).single()
        assertEquals("m3", sent.getValue("modelId").jsonPrimitive.content)
        assertEquals("none", sent.getValue("reasoningEffort").jsonPrimitive.content)
        chat.close()
    }

    @Test
    fun aModelThatSupportsTheCurrentEffortSendsOnlyTheModel() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyWithModels(daemon)

        chat.setModel(chat.models.value.single { it.id == "m1" })
        val sent = daemon.settingsCalls(1).single()
        assertEquals("m1", sent.getValue("modelId").jsonPrimitive.content)
        assertEquals(setOf("sessionId", "modelId"), sent.keys)
        chat.close()
    }

    @Test
    fun theKeptLegacyModelsLoadWithTheSession() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.defaultSettings = """{"modelId":"m1","legacyModelOverrides":["m3"]}"""
        val chat = readyWithModels(daemon)
        assertEquals(listOf("m3"), chat.legacyOverrides.await { it.isNotEmpty() })
        chat.close()
    }

    @Test
    fun keepingALegacyModelAcknowledgesItAndPicksIt() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyWithModels(daemon)

        chat.keepLegacy(chat.models.value.single { it.id == "m3" })
        assertEquals(listOf("m3"), chat.legacyOverrides.await { it.isNotEmpty() })
        assertEquals("m3", daemon.settingsCalls(1).single().getValue("modelId").jsonPrimitive.content)
        val ack = withTimeout(5_000) {
            while (daemon.calls.none { it.first == "daemon.update_session_defaults" }) delay(10)
            daemon.calls.single { it.first == "daemon.update_session_defaults" }.second
        }
        assertEquals(mapOf("acknowledgeLegacyModelId" to "m3"), ack.mapValues { it.value.jsonPrimitive.content })
        chat.close()
    }

    @Test
    fun aLoadThatLandsDuringAKeepDoesNotDropIt() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val held = CountDownLatch(1)
        val asked = CountDownLatch(1)
        daemon.beforeAnswer = { method ->
            if (method == "daemon.update_session_defaults") {
                asked.countDown()
                held.await(5, TimeUnit.SECONDS)
            }
        }
        val legacy = LegacyOverrides(chatScope)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope, legacy = legacy)
        chat.models.await { it.isNotEmpty() }
        chat.legacyOverrides.await { it.isEmpty() }

        chat.keepLegacy(chat.models.value.single { it.id == "m3" })
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        // A get_default_settings answer read before the acknowledgement was written.
        legacy.loaded(MachineId("box"), emptyList(), legacy.mark())
        assertEquals(listOf("m3"), legacy.byMachine.value[MachineId("box")])
        held.countDown()
        legacy.loaded(MachineId("box"), listOf("m3"), legacy.mark())
        assertEquals(listOf("m3"), legacy.byMachine.value[MachineId("box")])
        chat.close()
    }

    @Test
    fun aLoadAnsweredAfterAKeepIsAcknowledgedDoesNotDropIt() = runBlocking {
        val held = CountDownLatch(1)
        val asked = CountDownLatch(1)
        val reading = ScriptedDaemon("[]")
        reading.beforeAnswer = { method ->
            if (method == "daemon.get_default_settings") {
                asked.countDown()
                held.await(5, TimeUnit.SECONDS)
            }
        }
        val writing = ScriptedDaemon("[]")
        val legacy = LegacyOverrides(acknowledging)

        val load = chatScope.launch { legacy.load(MachineId("box"), connect(reading)) }
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        legacy.keep(MachineId("box"), connect(writing), "m3")
        acknowledged()
        held.countDown()
        load.join()
        assertEquals(listOf("m3"), legacy.byMachine.value[MachineId("box")])
    }

    @Test
    fun aRefusalFromBeforeASignOutLeavesTheNextKeepAlone() = runBlocking {
        val held = CountDownLatch(1)
        val asked = CountDownLatch(1)
        val old = ScriptedDaemon("[]", failing = setOf("daemon.update_session_defaults"))
        old.beforeAnswer = { method ->
            if (method == "daemon.update_session_defaults") {
                asked.countDown()
                held.await(5, TimeUnit.SECONDS)
            }
        }
        val next = ScriptedDaemon("[]")
        val legacy = LegacyOverrides(acknowledging)

        legacy.keep(MachineId("box"), connect(old), "m3")
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        legacy.clear()
        legacy.keep(MachineId("box"), connect(next), "m3")
        legacy.byMachine.await { state -> state.keeps.any { it.acknowledgedAt != null } }
        held.countDown()
        acknowledged()
        assertEquals(listOf("m3"), legacy.byMachine.value[MachineId("box")])
    }

    @Test
    fun aRefusedKeepLeavesAModelTheDaemonListsAsKept() = runBlocking {
        val held = CountDownLatch(1)
        val asked = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.update_session_defaults"))
        daemon.beforeAnswer = { method ->
            if (method == "daemon.update_session_defaults") {
                asked.countDown()
                held.await(5, TimeUnit.SECONDS)
            }
        }
        val legacy = LegacyOverrides(acknowledging)

        legacy.keep(MachineId("box"), connect(daemon), "m3")
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        // Another device kept it first, and a defaults answer says so.
        legacy.loaded(MachineId("box"), listOf("m3"), legacy.mark())
        held.countDown()
        acknowledged()
        assertEquals(listOf("m3"), legacy.byMachine.value[MachineId("box")])
    }

    @Test
    fun aKeepBetweenALoadsReadAndItsPublishIsNotDropped() = runBlocking {
        val held = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.beforeAnswer = { method -> if (method == "daemon.update_session_defaults") held.await(5, TimeUnit.SECONDS) }
        val connection = connect(daemon)
        val legacy = LegacyOverrides(chatScope)
        var kept = false
        // loaded() reads the daemon's list while it publishes, so the keep lands mid-publish.
        val listed = object : AbstractList<String>() {
            override val size: Int
                get() {
                    if (!kept) {
                        kept = true
                        legacy.keep(MachineId("box"), connection, "m3")
                    }
                    return 1
                }

            override fun get(index: Int) = "m1"
        }

        legacy.loaded(MachineId("box"), listed, legacy.mark())
        assertEquals(listOf("m1", "m3"), legacy.byMachine.value[MachineId("box")])
        held.countDown()
    }

    @Test
    fun aDefaultsAnswerFromBeforeASignOutIsDropped() {
        val legacy = LegacyOverrides(chatScope)
        val before = legacy.mark()
        legacy.clear()
        legacy.loaded(MachineId("box"), listOf("m3"), before)
        assertEquals(emptyList<String>(), legacy.byMachine.value[MachineId("box")])
        legacy.loaded(MachineId("box"), listOf("m3"), legacy.mark())
        assertEquals(listOf("m3"), legacy.byMachine.value[MachineId("box")])
    }

    @Test
    fun aSecondKeepTapSendsNoSecondAcknowledgement() = runBlocking {
        val held = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.beforeAnswer = { method -> if (method == "daemon.update_session_defaults") held.await(5, TimeUnit.SECONDS) }
        val connection = connect(daemon)
        val legacy = LegacyOverrides(acknowledging)

        legacy.keep(MachineId("box"), connection, "m3")
        legacy.keep(MachineId("box"), connection, "m3")
        held.countDown()
        acknowledged()
        assertEquals(1, daemon.calls.count { it.first == "daemon.update_session_defaults" })
        assertEquals(1, legacy.byMachine.value.keeps.size)
    }

    @Test
    fun aRefusedAcknowledgementAsksAgainNextTime() = runBlocking {
        val held = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.update_session_defaults"))
        daemon.beforeAnswer = { method -> if (method == "daemon.update_session_defaults") held.await(5, TimeUnit.SECONDS) }
        val legacy = LegacyOverrides(acknowledging)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope, legacy = legacy)
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.settings != null }
        chat.models.await { it.isNotEmpty() }

        chat.keepLegacy(chat.models.value.single { it.id == "m3" })
        assertEquals(listOf("m3"), chat.legacyOverrides.await { it.isNotEmpty() })
        held.countDown()
        acknowledged()
        assertEquals(emptyList<String>(), legacy.byMachine.value[MachineId("box")])
        chat.legacyOverrides.await { it.isEmpty() }
        assertEquals("m3", daemon.settingsCalls(1).single().getValue("modelId").jsonPrimitive.content)
        chat.close()
    }

    @Test
    fun mcpStatusShowsAndSurvivesAReload() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.state.await { it.settings != null }

        daemon.notify("""{"type":"mcp_status_changed","servers":[{"name":"linear","status":"connected"},{"name":"db","status":"failed"}]}""")
        val servers = chat.state.await { it.mcpServers != null }.mcpServers.orEmpty()
        assertEquals(listOf("linear", "db"), servers.map { it.name })

        val second = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to connect(second))
        withTimeout(5_000) { while (second.calls.none { it.first == "daemon.load_session" }) delay(10) }
        chat.status.await { it == ChatStatus.Ready }
        assertEquals(servers, chat.state.value.mcpServers)
        chat.close()
    }

    @Test
    fun mcpStatusThatArrivesDuringTheLoadIsKept() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.beforeAnswer = { method ->
            if (method == "daemon.load_session") daemon.notify("""{"type":"mcp_status_changed","servers":[{"name":"linear","status":"connected"}]}""")
        }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)

        val servers = chat.state.await { it.mcpServers != null }.mcpServers.orEmpty()
        assertEquals(listOf(SessionEvent.McpServer("linear", "connected")), servers)
        chat.close()
    }

    @Test
    fun mcpStatusThatArrivesWhileAReloadFailedStillShowsAfterTheNextLoad() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connection = connect(daemon)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        daemon.failing = setOf("daemon.load_session")
        chat.retry()
        chat.status.await { it is ChatStatus.Failed }
        val seen = Channel<SessionEvent>(Channel.UNLIMITED)
        chatScope.launch(start = CoroutineStart.UNDISPATCHED) { connection.connection.events.collect { seen.send(it) } }

        daemon.notify("""{"type":"mcp_status_changed","servers":[{"name":"linear","status":"connected"}]}""")
        daemon.notify("""{"type":"filler"}""")
        daemon.notify("""{"type":"filler"}""")
        // The events flow has no buffer, so two events after the status reaching this collector means the chat's collector took it.
        withTimeout(5_000) {
            while (seen.receive() !is SessionEvent.McpStatusChanged) Unit
            repeat(2) { seen.receive() }
        }
        daemon.failing = emptySet()
        chat.retry()
        chat.status.await { it == ChatStatus.Ready }

        assertEquals(listOf(SessionEvent.McpServer("linear", "connected")), chat.state.value.mcpServers)
        chat.close()
    }

    @Test
    fun aReconnectRefetchesTheSkills() = runBlocking {
        val first = ScriptedDaemon("[]", skills = """[{"name":"review"}]""")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        assertEquals(listOf("review"), chat.skills.await { it != null }.orEmpty().map { it.name })

        val second = ScriptedDaemon("[]", skills = """[{"name":"review"},{"name":"deploy"}]""")
        connections.value = mapOf(MachineId("box") to connect(second))
        chat.skills.await { it?.size == 2 }
        chat.close()
    }

    @Test
    fun aHiddenChangesTabOnlyEverFetchesStats() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main"}}"""
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.showChanges(false)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } < 2) delay(10) }
        fun statsOnly() = daemon.calls.filter { it.first == "daemon.get_git_diff" }.map { it.second["statsOnly"]?.jsonPrimitive?.content }
        assertEquals(listOf("true", "true"), statsOnly())

        chat.showChanges(true)
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } < 3) delay(10) }
        assertEquals(null, statsOnly().last())
        chat.close()
    }

    private suspend fun readyChat(daemon: ScriptedDaemon): ChatController {
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        return chat
    }

    private suspend fun ScriptedDaemon.call(method: String) = withTimeout(5_000) {
        while (calls.none { it.first == method }) delay(10)
        calls.first { it.first == method }.second
    }

    @Test
    fun aCompactTakesTheHoldBeforeItsCall() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}"""))
        val holds = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope, onTurnStarted = { holds += daemon.calls.count { it.first == "daemon.compact_session" } })
        chat.status.await { it == ChatStatus.Ready }

        assertEquals(Submitted.Sent, chat.submit("/compact"))
        assertEquals(listOf(0), holds.toList())
        chat.compaction.await { it is Compaction.Done }
        chat.close()
    }

    @Test
    fun compressCompactsTheSessionInPlaceWithTheInstructions() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}"""))
        val answering = CountDownLatch(1)
        daemon.beforeAnswer = { method -> if (method == "daemon.compact_session") answering.await(5, TimeUnit.SECONDS) }
        val chat = readyChat(daemon)

        assertEquals(Submitted.Sent, chat.submit("/compress keep the API notes"))
        chat.compaction.await { it == Compaction.Running }
        val params = daemon.call("daemon.compact_session")
        answering.countDown()
        assertEquals(SESSION, params.getValue("sessionId").jsonPrimitive.content)
        assertEquals("keep the API notes", params.getValue("customInstructions").jsonPrimitive.content)
        assertEquals(null, params["mode"])
        val done = chat.compaction.await { it is Compaction.Done } as Compaction.Done
        assertEquals(Compaction.Done(10), done)
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.acknowledgeCompaction(done)

        assertEquals(Submitted.Sent, chat.submit("/compact"))
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.compact_session" } < 2) delay(10) }
        assertEquals(null, daemon.calls.last { it.first == "daemon.compact_session" }.second["customInstructions"])
        chat.close()
    }

    @Test
    fun aSecondCompressWhileOneRunsIsNotSent() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}"""))
        val answering = CountDownLatch(1)
        daemon.beforeAnswer = { method -> if (method == "daemon.compact_session") answering.await(5, TimeUnit.SECONDS) }
        val chat = readyChat(daemon)
        assertEquals(Submitted.Sent, chat.submit("/compress"))
        chat.compaction.await { it == Compaction.Running }
        assertEquals(Submitted.NotSent, chat.submit("/compact"))
        answering.countDown()
        assertEquals(Compaction.Done(10), chat.compaction.await { it is Compaction.Done })
        assertEquals(1, daemon.calls.count { it.first == "daemon.compact_session" })
        chat.close()
    }

    @Test
    fun aCompressWaitsUntilTheScreenHasShownTheLastCount() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}"""))
        val chat = readyChat(daemon)
        assertEquals(Submitted.Sent, chat.submit("/compress"))
        val done = chat.compaction.await { it is Compaction.Done } as Compaction.Done
        assertEquals(Submitted.NotSent, chat.submit("/compress"))
        assertEquals(done, chat.compaction.value)
        assertEquals(1, daemon.calls.count { it.first == "daemon.compact_session" })
        chat.acknowledgeCompaction(done)
        assertEquals(Submitted.Sent, chat.submit("/compress"))
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.compact_session" } < 2) delay(10) }
        chat.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aCompressWaitsPastTheUsualCallTimeout() = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val virtualScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(scheduler))
        val release = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}"""))
        daemon.deferUntil = { method, _ -> release.takeIf { method == "daemon.compact_session" } }
        try {
            val connection = daemons.connect(daemon)
            val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, virtualScope)
            try {
                chat.status.await { it == ChatStatus.Ready }
                assertEquals(Submitted.Sent, chat.submit("/compress"))
                withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.compact_session" }) delay(10) }
                scheduler.advanceTimeBy(DaemonConnection.DEFAULT_CALL_TIMEOUT + 1.seconds)
                scheduler.runCurrent()
                assertEquals(Compaction.Running, chat.compaction.value)
                assertTrue(chat.state.value.items.none { it is TranscriptItem.Error })
                assertTrue(ChatController.COMPACT_TIMEOUT > DaemonConnection.DEFAULT_CALL_TIMEOUT)
                release.countDown()
                assertEquals(Compaction.Done(10), withTimeout(5_000) { chat.compaction.first { it is Compaction.Done } })
                assertTrue(chat.state.value.items.none { it is TranscriptItem.Error })
            } finally {
                chat.close()
            }
        } finally {
            release.countDown()
            virtualScope.cancel()
        }
    }

    @Test
    fun aBlankSubmitSendsNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        assertEquals(Submitted.NotSent, chat.submit(""))
        assertEquals(Submitted.NotSent, chat.submit("  \n "))
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun onlyTheLatestContextLoadLands() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, _ ->
            val call = daemon.calls.count { it.first == method }
            if (method == "daemon.get_context_breakdown") {
                """{"modelId":"m1","modelDisplayName":"Model One","contextBudget":200000,"usedTokens":$call,"freeTokens":0}"""
            } else {
                null
            }
        }
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        daemon.beforeAnswer = { method ->
            when (daemon.calls.count { it.first == "daemon.get_context_breakdown" }.takeIf { method == "daemon.get_context_breakdown" }) {
                1 -> first.await(5, TimeUnit.SECONDS)
                2 -> second.await(5, TimeUnit.SECONDS)
            }
        }
        val chat = readyChat(daemon)
        chat.loadContext()
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.get_context_breakdown" }) delay(10) }
        chat.loadContext()
        first.countDown()
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_context_breakdown" } < 2) delay(10) }
        // The first answer has gone out by now; a load that was not cancelled would publish it.
        delay(300)
        assertEquals(ContextUsage.Loading, chat.context.value)
        second.countDown()
        val loaded = chat.context.await { it is ContextUsage.Loaded } as ContextUsage.Loaded
        assertEquals(2L, loaded.breakdown.usedTokens)
        chat.close()
    }

    @Test
    fun aRefusedCompressShowsTheReasonAndEnds() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.compact_session"))
        val chat = readyChat(daemon)
        assertEquals(Submitted.Sent, chat.submit("/compress"))
        val error = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }.items.filterIsInstance<TranscriptItem.Error>().single()
        assertEquals("daemon.compact_session refused", error.message)
        chat.compaction.await { it == Compaction.Idle }
        chat.close()
    }

    @Test
    fun contextLoadsTheBreakdownForTheSheet() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.get_context_breakdown" to
                    """{"modelId":"m1","modelDisplayName":"Model One","contextBudget":200000,"usedTokens":12345,"freeTokens":187655,
                        "categories":[{"name":"System prompt","tokens":12345,"colorKey":"system"}]}""",
            ),
        )
        val chat = readyChat(daemon)
        assertEquals(Submitted.OpenContext, chat.submit("/context"))
        val loaded = chat.context.await { it is ContextUsage.Loaded } as ContextUsage.Loaded
        assertEquals(12_345L, loaded.breakdown.usedTokens)
        assertEquals(SESSION, daemon.call("daemon.get_context_breakdown").getValue("sessionId").jsonPrimitive.content)
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })

        daemon.failing = setOf("daemon.get_context_breakdown")
        chat.loadContext()
        chat.context.await { it == ContextUsage.Failed }
        chat.close()
    }

    @Test
    fun renameNeedsATitleAndThenRenamesTheSession() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.rename_session" to """{"success":true}"""))
        val chat = readyChat(daemon)
        assertEquals(Submitted.NeedsTitle, chat.submit("/rename"))
        assertEquals(Submitted.NeedsTitle, chat.submit("/rename   "))

        assertEquals(Submitted.Sent, chat.submit("/rename Probe title"))
        assertEquals("Probe title", daemon.call("daemon.rename_session").getValue("title").jsonPrimitive.content)
        chat.state.await { it.title == "Probe title" }
        assertEquals(1, daemon.calls.count { it.first == "daemon.rename_session" })
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun aRenameTheDaemonRejectsKeepsTheTitle() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.rename_session" to """{"success":false}"""))
        val chat = readyChat(daemon)
        val title = chat.state.await { it.title != null }.title
        assertEquals(Submitted.Sent, chat.submit("/rename Probe title"))
        val error = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }.items.filterIsInstance<TranscriptItem.Error>().single()
        assertEquals("Failed to rename session", error.message)
        assertEquals(title, chat.state.value.title)
        chat.close()
    }

    @Test
    fun forkOpensTheNewSessionTitledAsAFork() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.fork_session" to """{"newSessionId":"s9"}"""))
        val chat = readyChat(daemon)
        assertEquals(Submitted.Sent, chat.submit("/fork"))
        assertEquals(Forked("s9", "[Fork] Fix the build"), withTimeout(5_000) { chat.forks.first() })
        val params = daemon.call("daemon.fork_session")
        assertEquals(SESSION, params.getValue("sessionId").jsonPrimitive.content)
        assertEquals("[Fork] Fix the build", params.getValue("title").jsonPrimitive.content)
        chat.close()
    }

    @Test
    fun aRefusedForkShowsTheReasonAndOpensNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.fork_session"))
        val chat = readyChat(daemon)
        assertEquals(Submitted.Sent, chat.submit("/fork"))
        val error = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }.items.filterIsInstance<TranscriptItem.Error>().single()
        assertEquals("daemon.fork_session refused", error.message)
        assertNull(withTimeoutOrNull(300) { chat.forks.first() })
        chat.close()
    }

    @Test
    fun aCustomCommandOrSkillGoesToTheMachineAsPlainText() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        assertEquals(Submitted.Sent, chat.submit("/greet Bob"))
        assertEquals("/greet Bob", daemon.call("daemon.add_user_message").getValue("text").jsonPrimitive.content)
        assertTrue(daemon.calls.none { it.first in setOf("daemon.compact_session", "daemon.rename_session", "daemon.fork_session") })
        chat.close()
    }

    @Test
    fun nothingRunsBeforeTheSessionIsReady() = runBlocking {
        val chat = ChatController("box", SESSION, MutableStateFlow(emptyMap()), credentials, broker, chatScope)
        listOf("/compress", "/context", "/rename Title", "/fork", "/greet Bob").forEach { assertEquals(it, Submitted.NotSent, chat.submit(it)) }
        chat.close()
    }

    @Test
    fun theCommandsLoadOncePerSession() = runBlocking {
        val commands = mapOf("daemon.list_commands" to """{"commands":[{"name":"greet","description":"Say hi","argumentHint":"<name>"}]}""")
        val first = ScriptedDaemon("[]", answers = commands)
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        assertEquals(listOf("greet"), chat.commands.await { it != null }.orEmpty().map { it.name })
        assertEquals(SESSION, first.call("daemon.list_commands").getValue("sessionId").jsonPrimitive.content)

        val second = ScriptedDaemon("[]", answers = commands, skills = """[{"name":"review"}]""")
        connections.value = mapOf(MachineId("box") to connect(second))
        chat.skills.await { it?.size == 1 }
        assertEquals(0, second.calls.count { it.first == "daemon.list_commands" })
        chat.close()
    }

    @Test
    fun aRefusedCommandListLeavesTheBuiltIns() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.list_commands"))
        val chat = readyChat(daemon)
        assertEquals(emptyList<Any>(), chat.commands.await { it != null })
        chat.close()
    }

    @Test
    fun aStatsRefreshDecidedBeforeTheChangesTabOpensStillLeavesItsHunks() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }

        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        daemon.answerFor = { method, params ->
            if (method == "daemon.get_git_diff" && "statsOnly" !in params && opened.count == 1L) {
                opened.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            null
        }
        // The settle collector read the tab as hidden, then the tab opened before its refresh ran.
        chat.showChanges(true)
        assertTrue(opened.await(5, TimeUnit.SECONDS))
        chat.changes.refresh(statsOnly = true)
        release.countDown()
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } < 3) delay(10) }
        val settled = chat.changes.state.await { !it.loading }

        assertEquals(setOf(DiffScope.Uncommitted, DiffScope.Local, DiffScope.Committed, DiffScope.Branch), settled.scopes.keys)
        assertEquals(listOf("a.kt"), settled.scopes.getValue(DiffScope.Uncommitted).diffs.map { it.path })
        val statsOnly = daemon.calls.filter { it.first == "daemon.get_git_diff" }.map { it.second["statsOnly"]?.jsonPrimitive?.content }
        assertEquals(listOf("true", null, null), statsOnly)
        chat.close()
    }

    @Test
    fun aLosingFetchThatFailsLeavesTheWinnersHunks() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }

        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        daemon.answerFor = { method, params ->
            if (method == "daemon.get_git_diff" && "statsOnly" !in params && opened.count == 1L) {
                opened.countDown()
                release.await(5, TimeUnit.SECONDS)
                """{"success":false,"unavailableReason":"not_git_repository"}"""
            } else {
                null
            }
        }
        chat.showChanges(true)
        assertTrue(opened.await(5, TimeUnit.SECONDS))
        chat.changes.refresh()
        release.countDown()
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } < 3) delay(10) }
        val settled = chat.changes.state.await { !it.loading }

        assertEquals(null, settled.unavailableReason)
        assertEquals(null, settled.error)
        assertEquals(listOf("a.kt"), settled.scopes.getValue(DiffScope.Uncommitted).diffs.map { it.path })
        chat.close()
    }

    @Test
    fun leavingTheChangesTabThenSettlingFetchesOnlyStats() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }
        chat.showChanges(true)
        chat.changes.state.await { it.scopes.isNotEmpty() && !it.loading }

        chat.showChanges(false)
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } < 3) delay(10) }
        val settled = chat.changes.state.await { !it.loading && it.scopes.isEmpty() }

        assertEquals(1, settled.diff?.unstagedTotalAdditions)
        val statsOnly = daemon.calls.filter { it.first == "daemon.get_git_diff" }.map { it.second["statsOnly"]?.jsonPrimitive?.content }
        assertEquals(listOf("true", null, "true"), statsOnly)
        chat.close()
    }

    @Test
    fun openingChangesWhileASettleFetchesStatsEndsWithHunks() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }

        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        daemon.answerFor = { method, params ->
            if (method == "daemon.get_git_diff" && "statsOnly" in params && opened.count == 1L) {
                opened.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            null
        }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        assertTrue(opened.await(5, TimeUnit.SECONDS))
        chat.showChanges(true)
        release.countDown()
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } < 3) delay(10) }
        val settled = chat.changes.state.await { !it.loading }

        assertEquals(listOf("a.kt"), settled.scopes.getValue(DiffScope.Uncommitted).diffs.map { it.path })
        val statsOnly = daemon.calls.filter { it.first == "daemon.get_git_diff" }.map { it.second["statsOnly"]?.jsonPrimitive?.content }
        assertEquals(listOf("true", "true", null), statsOnly)
        chat.close()
    }

    @Test
    fun hidingThePaneDuringADirectCommitRefreshesOnlyStats() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }
        chat.showChanges(true)
        chat.changes.state.await { it.scopes.isNotEmpty() && !it.loading }
        val fetches = daemon.calls.count { it.first == "daemon.get_git_diff" }

        val committing = CountDownLatch(1)
        val release = CountDownLatch(1)
        daemon.beforeAnswer = { method ->
            if (method == "daemon.git_commit") {
                committing.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        chat.changes.commit("Fix it")
        assertTrue(committing.await(5, TimeUnit.SECONDS))
        chat.showChanges(false)
        release.countDown()
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.get_git_diff" } <= fetches) delay(10) }
        val settled = chat.changes.state.await { !it.loading && !it.committing }

        val afterCommit = daemon.calls.filter { it.first == "daemon.get_git_diff" }.drop(fetches)
        assertEquals(listOf("true"), afterCommit.map { it.second["statsOnly"]?.jsonPrimitive?.content })
        assertTrue(settled.scopes.isEmpty())
        chat.close()
    }

    @Test
    fun showingThePaneDuringADirectCommitReloadsItsHunks() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = HUNK_DIFF
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }
        val fetches = daemon.calls.count { it.first == "daemon.get_git_diff" }

        val committing = CountDownLatch(1)
        val release = CountDownLatch(1)
        daemon.beforeAnswer = { method ->
            if (method == "daemon.git_commit") {
                committing.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        chat.changes.commit("Fix it")
        assertTrue(committing.await(5, TimeUnit.SECONDS))
        chat.showChanges(true)
        release.countDown()
        chat.changes.state.await { !it.committing }
        // The commit's refresh can cancel the pane's own fetch before it goes out, so one or two diffs follow.
        delay(300)
        val settled = chat.changes.state.await { !it.loading }

        val afterCommit = daemon.calls.filter { it.first == "daemon.get_git_diff" }.drop(fetches)
        assertTrue(afterCommit.isNotEmpty())
        assertEquals(afterCommit.map { null }, afterCommit.map { it.second["statsOnly"]?.jsonPrimitive?.content })
        assertEquals(listOf("a.kt"), settled.scopes.getValue(DiffScope.Uncommitted).diffs.map { it.path })
        chat.close()
    }

    @Test
    fun mentionsListTheFolderThenSearchIt() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.list_files" to """{"files":["src/hello.kt","README.md"],"totalFiles":2,"truncated":false}""",
                "daemon.search_files" to """{"files":["src/hello.kt","src/help/"],"totalFiles":8}""",
            ),
        )
        val chat = readyChat(daemon)
        chat.mentions.query("")
        assertEquals(FileMatches("", listOf("src/hello.kt", "README.md"), searching = false), chat.mentions.matches.await { it?.searching == false })
        assertEquals(SESSION, daemon.call("daemon.list_files").getValue("sessionId").jsonPrimitive.content)
        chat.mentions.query("hel")
        assertEquals(listOf("src/hello.kt", "src/help/"), chat.mentions.matches.await { it?.query == "hel" && !it.searching }?.files)
        val search = daemon.call("daemon.search_files")
        assertEquals(SESSION, search.getValue("sessionId").jsonPrimitive.content)
        assertEquals("hel", search.getValue("query").jsonPrimitive.content)
        assertEquals("20", search.getValue("maxResults").jsonPrimitive.content)
        chat.close()
    }

    @Test
    fun refusedFileCallsFindNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.list_files", "daemon.search_files"))
        val chat = readyChat(daemon)
        chat.mentions.query("")
        assertEquals(FileMatches("", emptyList(), searching = false), chat.mentions.matches.await { it?.searching == false })
        chat.mentions.query("hel")
        assertEquals(FileMatches("hel", emptyList(), searching = false), chat.mentions.matches.await { it?.query == "hel" && !it.searching })
        assertTrue(daemon.calls.any { it.first == "daemon.search_files" })
        chat.close()
    }

    private companion object {        val HUNK_DIFF = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main",
            "unstagedDiff":"diff --git a/a.kt b/a.kt\n--- a/a.kt\n+++ b/a.kt\n@@ -1 +1 @@\n-old\n+new\n",
            "unstagedFiles":[{"path":"a.kt","additions":1,"deletions":1,"status":"modified"}],"unstagedTotalAdditions":1,"unstagedTotalDeletions":1}}"""
    }

    private fun image(id: String, vararg bytes: Byte) = Attachment.Image(id, bytes, 2048, 1536, byteArrayOf(9))

    private fun text(id: String, name: String, body: String) = Attachment.Document(id, name, DocumentKind.Text, body.toByteArray())

    private fun pdf(id: String, name: String) = Attachment.Document(id, name, DocumentKind.Pdf, "%PDF-1.1".toByteArray())

    @Test
    fun aSendWithAttachmentsCarriesThemAndShowsThem() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }

        assertTrue(chat.send("Look", listOf(image("i1", 1, 2, 3), text("t1", "notes.txt", "hello"), pdf("p1", "report.pdf"))))
        val params = daemon.call("daemon.add_user_message")
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        assertEquals("""[{"data":"$encoded","mediaType":"image/jpeg","type":"base64"}]""", params.getValue("images").toString())
        val pdfData = Base64.getEncoder().encodeToString("%PDF-1.1".toByteArray())
        assertEquals(
            """[{"type":"text","data":"hello","name":"notes.txt","mediaType":"text/plain"},{"type":"base64","data":"$pdfData","name":"report.pdf","mediaType":"application/pdf"}]""",
            params.getValue("files").toString(),
        )
        assertEquals(null, params["skipAgentLoop"])
        val shown = chat.state.value.items.filterIsInstance<TranscriptItem.UserMessage>().single()
        assertEquals(listOf(MessageImage(encoded, "image/jpeg")), shown.images)
        assertEquals(listOf(MessageFile("notes.txt", "text/plain"), MessageFile("report.pdf", "application/pdf")), shown.files)
        chat.close()
    }

    @Test
    fun aPhotoWithoutTextStillSends() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        chat.addAttachments(listOf(image("i1", 7)))

        assertEquals(Submitted.Sent, chat.submit("  "))
        val params = daemon.call("daemon.add_user_message")
        assertEquals("", params.getValue("text").jsonPrimitive.content)
        assertEquals(1, params.getValue("images").jsonArray.size)
        assertEquals(AttachmentDraft(), chat.draft.value)
        chat.close()
    }

    @Test
    fun aSubmitTakesTheDraftsAttachmentsAndClearsThem() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        chat.addAttachments(listOf(image("i1", 1), image("i2", 2), image("i3", 3)))
        chat.removeAttachment("i2")

        assertEquals(Submitted.Sent, chat.submit("Two of three"))
        val images = daemon.call("daemon.add_user_message").getValue("images").jsonArray.map { it.jsonObject.getValue("data").jsonPrimitive.content }
        assertEquals(listOf(byteArrayOf(1), byteArrayOf(3)).map { Base64.getEncoder().encodeToString(it) }, images)
        assertEquals(emptyList<Attachment>(), chat.draft.value.items)
        chat.close()
    }

    @Test
    fun aRefusedSendRestoresTheTextAndTheAttachments() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        val held = listOf(image("i1", 1), text("t1", "notes.txt", "hello"))
        chat.addAttachments(held)

        assertEquals(Submitted.Sent, chat.submit("Hello"))
        assertEquals("Hello", withTimeout(5_000) { chat.restoredDrafts.first { it.isNotEmpty() }; chat.takeRestoredDraft()?.text })
        val restored = chat.draft.await { it.items.isNotEmpty() }
        assertEquals(held, restored.items)
        chat.close()
    }

    @Test
    fun aCommandLeavesTheAttachmentsInTheDraft() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        val held = listOf(text("t1", "notes.txt", "hello"))
        chat.addAttachments(held)

        assertEquals(Submitted.OpenContext, chat.submit("/context"))
        assertEquals(held, chat.draft.value.items)
        chat.close()
    }

    @Test
    fun anUnreadableFileSkipsOnlyItself() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        val unreadable = PickedFile("gone.txt", "text/plain", null) { error("the provider failed") }
        val big = PickedFile("big.txt", "text/plain", null) { ByteArray((MAX_ATTACHMENT_BYTES + 1).toInt()) }
        val report = PickedFile("report.pdf", "application/pdf", 8) { "%PDF-1.1".toByteArray() }
        chat.attach(listOf(unreadable, big, report))

        val draft = chat.draft.await { it.pending == 0 && it.skipped != null }
        assertEquals(listOf("report.pdf"), draft.items.map { (it as Attachment.Document).name })
        assertEquals(Skipped(listOf(SkippedFile("gone.txt", SkipReason.Unsupported), SkippedFile("big.txt", SkipReason.TooLarge))), draft.skipped)
        chat.close()
    }

    @Test
    fun aSendWaitsForAPickStillBeingRead() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        val release = CountDownLatch(1)
        chat.attach(listOf(PickedFile("report.pdf", "application/pdf", 8) { release.await(5, TimeUnit.SECONDS); "%PDF-1.1".toByteArray() }))

        assertEquals(1, chat.draft.value.pending)
        assertEquals(Submitted.NotSent, chat.submit("Describe this"))
        release.countDown()
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, chat.submit("Describe this"))
        assertEquals(1, daemon.call("daemon.add_user_message").getValue("files").jsonArray.size)
        chat.close()
    }

    @Test
    fun aRefusalPutsBackNoMoreThanTheCap() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        val refused = List(12) { text("r$it", "r$it.txt", "refused") }
        val newer = List(10) { text("n$it", "n$it.txt", "newer") }
        chat.addAttachments(newer)

        assertTrue(chat.send("Twelve", refused))
        chat.restoredDrafts.await { it.isNotEmpty() }
        assertEquals(newer, chat.draft.value.items)
        assertNull(chat.takeRestoredDraft())

        newer.forEach { chat.removeAttachment(it.id) }
        assertEquals("Twelve", checkNotNull(chat.takeRestoredDraft()).text)
        val draft = chat.draft.value
        assertEquals(refused.take(MAX_ATTACHMENTS), draft.items)
        assertEquals(Skipped(listOf(SkippedFile("r10.txt", SkipReason.OverLimit), SkippedFile("r11.txt", SkipReason.OverLimit))), draft.skipped)
        chat.close()
    }

    @Test
    fun aPickPastTheFrameBudgetIsSkippedAsTooLarge() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        val bytes = ByteArray(MAX_ATTACHMENT_BYTES.toInt())
        chat.attach(List(3) { PickedFile("p$it.pdf", "application/pdf", bytes.size.toLong()) { bytes } })

        val draft = chat.draft.await { it.pending == 0 && it.skipped != null }
        assertEquals(listOf("p0.pdf"), draft.items.map { (it as Attachment.Document).name })
        assertEquals(Skipped(listOf("p1.pdf", "p2.pdf").map { SkippedFile(it, SkipReason.OverBudget) }), draft.skipped)
        chat.close()
    }

    @Test
    fun aFileTheBudgetDropsKeepsItsPlaceInTheNotice() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        val bytes = ByteArray(MAX_ATTACHMENT_BYTES.toInt())
        val pdfs = List(2) { PickedFile("p$it.pdf", "application/pdf", bytes.size.toLong()) { bytes } }
        chat.attach(pdfs + PickedFile("a.zip", "application/zip", 1) { byteArrayOf(0) })

        val draft = chat.draft.await { it.pending == 0 && it.skipped != null }
        assertEquals(Skipped(listOf(SkippedFile("p1.pdf", SkipReason.OverBudget), SkippedFile("a.zip", SkipReason.Unsupported))), draft.skipped)
        chat.close()
    }

    @Test
    fun aLargeFileOfUnknownSizeDoesNotTakeASmallFilesSlot() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        val big = List(MAX_ATTACHMENTS) { PickedFile("big$it.pdf", "application/pdf", null) { ByteArray((MAX_ATTACHMENT_BYTES + 1).toInt()) } }
        val small = PickedFile("small.pdf", "application/pdf", null) { "%PDF-1.1".toByteArray() }
        chat.attach(big + small)

        val draft = chat.draft.await { it.pending == 0 && it.skipped != null }
        assertEquals(listOf("small.pdf"), draft.items.map { (it as Attachment.Document).name })
        assertEquals(Skipped(List(MAX_ATTACHMENTS) { SkippedFile("big$it.pdf", SkipReason.TooLarge) }), draft.skipped)
        chat.close()
    }

    @Test
    fun aLongPromptThatWouldOverflowTheFrameIsNotSent() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        val held = List(2) { Attachment.Document("p$it", "p$it.pdf", DocumentKind.Pdf, ByteArray(4 * 1024 * 1024)) }
        chat.addAttachments(held)

        assertEquals(Submitted.NotSent, chat.submit("x".repeat(5 * 1024 * 1024)))
        assertEquals(held, chat.draft.value.items)
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun aRefusalKeepsWhatTheDraftAlreadySkipped() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        val newer = List(MAX_ATTACHMENTS) { PickedFile("n$it.txt", "text/plain", 5) { "newer".toByteArray() } }
        chat.attach(listOf(PickedFile("a.zip", "application/zip", 1) { byteArrayOf(0) }) + newer)
        chat.draft.await { it.pending == 0 && it.items.size == MAX_ATTACHMENTS }

        assertTrue(chat.send("One more", listOf(text("r", "r.txt", "refused"))))
        chat.restoredDrafts.await { it.isNotEmpty() }
        assertEquals(MAX_ATTACHMENTS, chat.draft.value.items.size)
        assertEquals(Skipped(listOf(SkippedFile("a.zip", SkipReason.Unsupported))), chat.draft.value.skipped)

        chat.draft.value.items.forEach { chat.removeAttachment(it.id) }
        assertEquals("One more", checkNotNull(chat.takeRestoredDraft()).text)
        assertEquals(listOf("r.txt"), chat.draft.value.items.map { (it as Attachment.Document).name })
        chat.close()
    }

    @Test
    fun removingAnAttachmentClearsTheSkipNotice() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.attach(listOf(PickedFile("a.zip", "application/zip", 1) { byteArrayOf(0) }, PickedFile("n.txt", "text/plain", 2) { "hi".toByteArray() }))
        val draft = chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Skipped("a.zip", SkipReason.Unsupported), draft.skipped)

        chat.removeAttachment(draft.items.single().id)
        assertEquals(AttachmentDraft(), chat.draft.value)
        chat.close()
    }

    @Test
    fun removingAnAttachmentThatIsGoneKeepsTheSkipNotice() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.attach(listOf(PickedFile("a.zip", "application/zip", 1) { byteArrayOf(0) }, PickedFile("n.txt", "text/plain", 2) { "hi".toByteArray() }))
        val draft = chat.draft.await { it.pending == 0 && it.items.size == 1 }

        chat.removeAttachment("gone")
        assertEquals(draft, chat.draft.value)
        chat.close()
    }

    @Test
    fun addingAnAttachmentClearsTheSkipNotice() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.attach(listOf(PickedFile("a.zip", "application/zip", 1) { byteArrayOf(0) }))
        chat.draft.await { it.pending == 0 && it.skipped != null }

        chat.addAttachments(listOf(text("t1", "notes.txt", "hello")))
        assertEquals(null, chat.draft.value.skipped)
        chat.close()
    }

    @Test
    fun aSentMessageClearsTheSkipNotice() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        chat.attach(listOf(PickedFile("a.zip", "application/zip", 1) { byteArrayOf(0) }))
        chat.draft.await { it.pending == 0 && it.skipped != null }

        assertEquals(Submitted.Sent, chat.submit("Hello"))
        assertEquals(AttachmentDraft(), chat.draft.value)
        chat.close()
    }

    @Test
    fun aPicksDetailsAreLookedUpOffTheCallersThread() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        val caller = Thread.currentThread()
        var resolvedOn: Thread? = null
        chat.attachLater {
            resolvedOn = Thread.currentThread()
            listOf(PickedFile("n.txt", "text/plain", 2) { "hi".toByteArray() })
        }

        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertTrue("resolved on ${resolvedOn?.name}", resolvedOn != null && resolvedOn !== caller)
        chat.close()
    }

    @Test
    fun picksJoinTheDraftInTheOrderTheyWereMade() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        // Runs the newest dispatched work first, the order a pool may start two quick picks in.
        val queued = ArrayDeque<Runnable>()
        val newestFirst = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = synchronized(queued) { queued.addLast(block) }
        }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connect(daemon))), credentials, broker, chatScope, attachContext = newestFirst)
        chat.attach(listOf(PickedFile("first.txt", "text/plain", 1) { "1".toByteArray() }))
        chat.attach(listOf(PickedFile("second.txt", "text/plain", 1) { "2".toByteArray() }))

        while (true) (synchronized(queued) { queued.removeLastOrNull() } ?: break).run()
        val draft = chat.draft.await { it.pending == 0 }
        assertEquals(listOf("first.txt", "second.txt"), draft.items.map { (it as Attachment.Document).name })
        chat.close()
    }

    @Test
    fun aPickThatFailsLeavesLaterPicksWorking() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.attachLater { error("the provider failed") }
        chat.attach(listOf(PickedFile("n.txt", "text/plain", 2) { "hi".toByteArray() }))

        val draft = chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(listOf("n.txt"), draft.items.map { (it as Attachment.Document).name })
        chat.close()
    }

    @Test
    fun aFileLabelledAPhotoThatIsNotOneIsSkippedAsUnsupported() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = readyChat(daemon)
        chat.attach(listOf(PickedFile("evil.pdf", "image/jpeg", 8) { "%PDF-1.1".toByteArray() }))

        val draft = chat.draft.await { it.pending == 0 && it.skipped != null }
        assertEquals(emptyList<Attachment>(), draft.items)
        assertEquals(Skipped("evil.pdf", SkipReason.Unsupported), draft.skipped)
        chat.close()
    }

    @Test
    fun aRefusedSendBringsBackItsSkipNotice() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val chat = readyChat(daemon)
        chat.state.await { it.settings != null }
        chat.attach(listOf(PickedFile("a.zip", "application/zip", 1) { byteArrayOf(0) }, PickedFile("n.txt", "text/plain", 2) { "hi".toByteArray() }))
        chat.draft.await { it.pending == 0 && it.items.size == 1 }

        assertEquals(Submitted.Sent, chat.submit("Hello"))
        assertEquals("Hello", withTimeout(5_000) { chat.restoredDrafts.first { it.isNotEmpty() }; chat.takeRestoredDraft()?.text })
        val restored = chat.draft.await { it.items.isNotEmpty() }
        assertEquals(Skipped("a.zip", SkipReason.Unsupported), restored.skipped)
        chat.close()
    }

    @Test
    fun aLoadThatAnswersBeforeTheControllerIsBuiltStillReachesReady() = runBlocking<Unit> {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val loading = CountDownLatch(1)
        val loaded = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val building = Thread.currentThread()
        val held = AtomicBoolean(false)
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val queued = java.util.concurrent.atomic.AtomicInteger()
        fun waitFor(what: String, done: () -> Boolean) {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done() && System.nanoTime() < until) Thread.sleep(1)
            if (!done()) failures += AssertionError("never $what")
        }
        // The controller's coroutines run on one worker. A dispatch from the building thread waits until the worker has
        // nothing left to run, and the one that started the load also waits until its answer is applied, as a building
        // thread descheduled on a loaded machine would.
        val stalling = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued.incrementAndGet()
                worker.execute {
                    try {
                        block.run()
                    } finally {
                        queued.decrementAndGet()
                    }
                }
                if (Thread.currentThread() != building || held.get()) return
                waitFor("idle") { queued.get() == 0 || loading.count == 0L }
                if (loading.count != 0L) return
                held.set(true)
                waitFor("applied the load") { loaded.count == 0L || failures.isNotEmpty() }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + stalling + CoroutineExceptionHandler { _, e -> failures += e })
        val counting = CredentialSource {
            loading.countDown()
            Credential.ApiKey("synthetic-key")
        }
        val debug = object : dev.parthd.android.debug.DebugLog by dev.parthd.android.debug.DebugLog.None {
            override fun record(category: dev.parthd.android.debug.Category, message: String, machine: String?, data: kotlinx.serialization.json.JsonObject?, error: Throwable?) {
                if (message == "load_session ok") loaded.countDown()
                if (message == "load_session failed") failures += AssertionError("load_session failed", error)
            }
        }
        try {
            val chat = ChatController("box", SESSION, connections, counting, broker, scope, debug = debug)
            assertTrue("the load answered while the controller was built", held.get())
            assertEquals(emptyList<Throwable>(), failures.toList())
            assertEquals(ChatStatus.Ready, chat.status.value)
        } finally {
            scope.cancel()
            worker.shutdownNow()
        }
    }

    @Test
    fun forkNotifiesBeforeEmittingSoImmediateCloseCannotDropIt() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.fork_session" to """{"newSessionId":"s-fork"}"""), loadExtra = ""","cwd":"/repo"""")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val order = ConcurrentLinkedQueue<String>()
        val chat = ChatController(
            "box",
            SESSION,
            connections,
            credentials,
            broker,
            chatScope,
            onForked = { id, title, cwd -> order += "onForked:$id:$title:$cwd" },
        )
        chat.status.await { it == ChatStatus.Ready }

        val received = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            val emitted = chat.forks.first()
            order += "emitted:${emitted.sessionId}:${emitted.title}"
            chat.close()
        }
        chat.fork("[Fork] Fix the build")
        withTimeout(5_000) { received.join() }

        assertEquals(
            "onForked must run before forks emits so navigation closing the source cannot cancel it",
            listOf("onForked:s-fork:[Fork] Fix the build:/repo", "emitted:s-fork:[Fork] Fix the build"),
            order.toList(),
        )
    }

    @Test
    fun forkGuardsDoubleTapAndClearsFlagAfterFailure() = runBlocking {
        val gate = CountDownLatch(1)
        val attempts = AtomicInteger()
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> gate.takeIf { method == "daemon.fork_session" && attempts.get() == 0 } }
        daemon.answerFor = { method, _ ->
            if (method == "daemon.fork_session") {
                if (attempts.incrementAndGet() == 1) """{"newSessionId":"s-first"}""" else """{"newSessionId":"s-retry"}"""
            } else null
        }
        val chat = readyChat(daemon)

        chat.fork("[Fork] First")
        chat.fork("[Fork] Duplicate")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.fork_session" } < 1) delay(10) }
        assertTrue(chat.forking.value)
        gate.countDown()

        assertEquals(Forked("s-first", "[Fork] First"), withTimeout(5_000) { chat.forks.first() })
        chat.forking.await { !it }
        assertEquals(1, daemon.calls.count { it.first == "daemon.fork_session" })

        daemon.failing = setOf("daemon.fork_session")
        chat.fork("[Fork] Fails")
        chat.state.await { state -> state.items.filterIsInstance<TranscriptItem.Error>().any { "daemon.fork_session refused" in it.message } }
        chat.forking.await { !it }

        daemon.failing = emptySet()
        chat.fork("[Fork] Retried")
        assertEquals(Forked("s-retry", "[Fork] Retried"), withTimeout(5_000) { chat.forks.first() })
        chat.forking.await { !it }
        assertEquals(3, daemon.calls.count { it.first == "daemon.fork_session" })
    }

    @Test
    fun noteUnverifiedReplacesExistingNoticeForSameMessageId() = runBlocking {
        val chat = readyChat(ScriptedDaemon("[]"))
        chat.noteUnverified("m-1", "First notice")
        chat.state.await { state -> state.items.filterIsInstance<TranscriptItem.Error>().any { it.message == "First notice" } }
        chat.noteUnverified("m-1", ChatSessions.NOT_VERIFIED)
        val updated = chat.state.await { state -> state.items.filterIsInstance<TranscriptItem.Error>().any { it.message == ChatSessions.NOT_VERIFIED } }
        val errors = updated.items.filterIsInstance<TranscriptItem.Error>()
        assertEquals(listOf("error/m-1" to ChatSessions.NOT_VERIFIED), errors.map { it.key to it.message })
    }

    @Test
    fun aRetryRejectedBeforeSendingRetainsItsOriginalMessageId() = runBlocking {
        val firstSendDeferred = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        val sends = AtomicInteger()
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.add_user_message" && sends.incrementAndGet() == 1) firstSendDeferred else null
        }
        val first = daemons.connect(daemon, sockets = 3)
        val connections = daemons.follow(chatScope, "box", first.connection)
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }

        assertTrue(chat.send("Original prompt"))
        withTimeout(5_000) { while (sends.get() < 1) delay(10) }
        val originalId = daemon.calls.first { it.first == "daemon.add_user_message" }.second["messageId"]!!.jsonPrimitive.content

        // Drop socket 1 while the first send is unanswered, creating a RetryAttempt.
        checkNotNull(daemon.socket).close(1001, "drop-1")
        val second = first.connection.readyStretch.await { it != null && it !== first }!!
        connections.await { it[MachineId("box")] === second }
        chat.status.await { it == ChatStatus.Ready }

        val restored = withTimeout(5_000) {
            while (chat.restoredDrafts.value.isEmpty()) delay(10)
            chat.takeRestoredDraft()!!
        }
        val retry = checkNotNull(restored.retry)
        assertEquals(originalId, retry.messageId)

        // Admit the retry on stretch 2, then drop stretch 2 inside beforeSend so stretch.call hits pre-send NotConnectedException.
        val beforeSendEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val dropDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        val retryDeferred = checkNotNull(
            chat.postOrdinary(
                restored.text,
                emptyList(),
                retry = retry,
                beforeSend = {
                    beforeSendEntered.complete(Unit)
                    runBlocking { dropDone.await() }
                    true
                },
            ),
        )
        withTimeout(5_000) { beforeSendEntered.await() }
        checkNotNull(daemon.socket).close(1001, "drop-2")
        val third = first.connection.readyStretch.await { it != null && it !== second }!!
        dropDone.complete(Unit)

        val outcome = withTimeout(5_000) { retryDeferred.await() }
        assertTrue("pre-send rejection of an uncertain retry must preserve RetryAttempt, got $outcome", outcome is SendOutcome.Unanswered)
        val preserved = (outcome as SendOutcome.Unanswered).retry
        assertEquals(originalId, preserved.messageId)

        // Wait for stretch 3 reload and resend with the preserved RetryAttempt: must reuse originalId.
        connections.await { it[MachineId("box")] === third }
        chat.status.await { it == ChatStatus.Ready }
        val finalOutcome = withTimeout(5_000) {
            checkNotNull(chat.postOrdinary(restored.text, emptyList(), retry = preserved, beforeSend = { true })).await()
        }
        assertEquals(SendOutcome.Delivered, finalOutcome)
        val sentIds = daemon.calls.filter { it.first == "daemon.add_user_message" }.map { it.second["messageId"]!!.jsonPrimitive.content }
        assertEquals("every attempt must carry the original messageId", listOf(originalId, originalId), sentIds)
        chat.close()
    }

    @Test
    fun aDropAfterActiveCheckDuringAttachPublicationNeverExposesStaleReady(): Unit = runBlocking {
        val secondLoadHeld = CountDownLatch(1)
        val loads = AtomicInteger()
        val daemon = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""")
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.load_session" && loads.incrementAndGet() == 2) secondLoadHeld else null
        }
        val first = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val dropTriggered = AtomicBoolean(false)
        val dropDone = CountDownLatch(1)
        val sawStaleReady = AtomicBoolean(false)
        val chat = ChatController(
            "box",
            SESSION,
            connections,
            credentials,
            broker,
            chatScope,
            beforeAttachReady = {
                if (dropTriggered.compareAndSet(false, true)) {
                    Thread {
                        checkNotNull(daemon.socket).close(1001, "drop-during-publish")
                    }.start()
                    runBlocking {
                        withTimeout(5_000) {
                            first.connection.readyStretch.first { it !== first && !first.isActive }
                        }
                    }
                    dropDone.countDown()
                }
            },
        )
        val statusWatcher = launch(Dispatchers.Unconfined) {
            chat.status.collect { status ->
                if (status == ChatStatus.Ready && connections.value[MachineId("box")] === first) {
                    sawStaleReady.set(true)
                }
            }
        }
        try {
            connections.value = mapOf(MachineId("box") to first)
            assertTrue(dropDone.await(5, TimeUnit.SECONDS))
            val second = first.connection.readyStretch.await { it != null && it !== first }!!
            assertFalse(first.isActive)
            chat.status.await { it == ChatStatus.Connecting }
            assertFalse("dropped first stretch must never publish stale Ready", sawStaleReady.get())
            assertEquals(ChatStatus.Connecting, chat.status.value)
            assertFalse(chat.send("must not send before reload"))

            connections.value = mapOf(MachineId("box") to second)
            withTimeout(5_000) { while (loads.get() < 2) delay(10) }
            assertTrue(chat.status.value != ChatStatus.Ready)
            assertFalse(chat.send("still loading on second stretch"))

            secondLoadHeld.countDown()
            chat.status.await { it == ChatStatus.Ready }
        } finally {
            secondLoadHeld.countDown()
            statusWatcher.cancel()
            chat.close()
        }
    }

    @Test
    fun aDisconnectInvalidatingStretchDuringAttachPublicationNeverCausesDeliverFirstToFailNotConnected(): Unit = runBlocking {
        val secondLoadHeld = CountDownLatch(1)
        val loads = AtomicInteger()
        val daemon = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""")
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.load_session" && loads.incrementAndGet() == 2) secondLoadHeld else null
        }
        val first = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val dropTriggered = AtomicBoolean(false)
        val dropStarted = CountDownLatch(1)
        val chat = ChatController(
            "box",
            SESSION,
            connections,
            credentials,
            broker,
            chatScope,
            beforeAttachReady = {
                if (dropTriggered.compareAndSet(false, true)) {
                    Thread {
                        checkNotNull(daemon.socket).close(1001, "drop-during-publish")
                    }.start()
                    runBlocking {
                        withTimeout(5_000) {
                            first.connection.readyStretch.first { it !== first && !first.isActive }
                        }
                    }
                    dropStarted.countDown()
                }
            },
        )
        try {
            val deliveryWaiting = CountDownLatch(1)
            val delivery = async(Dispatchers.Default) {
                chat.deliverFirst(
                    text = "First prompt",
                    messageId = "m-first",
                    wait = 5.seconds,
                    onSending = { DeliverGate.Proceed },
                    onWaiting = { deliveryWaiting.countDown() },
                )
            }
            assertTrue(deliveryWaiting.await(5, TimeUnit.SECONDS))
            connections.value = mapOf(MachineId("box") to first)
            assertTrue(dropStarted.await(5, TimeUnit.SECONDS))
            val second = first.connection.readyStretch.await { it != null && it !== first }!!
            assertFalse(first.isActive)
            delay(50)
            assertFalse("deliverFirst must not settle on an invalidated stretch", delivery.isCompleted)

            connections.value = mapOf(MachineId("box") to second)
            withTimeout(5_000) { while (loads.get() < 2) delay(10) }
            assertFalse("deliverFirst must wait until stretch 2 finishes loading", delivery.isCompleted)

            secondLoadHeld.countDown()
            assertEquals(SendOutcome.Delivered, withTimeout(5_000) { delivery.await() })
            assertEquals(
                listOf("m-first"),
                daemon.calls.filter { it.first == "daemon.add_user_message" }.map { it.second["messageId"]!!.jsonPrimitive.content },
            )
        } finally {
            secondLoadHeld.countDown()
            chat.close()
        }
    }

    @Test
    fun anUnconfinedStatusCollectorClosingConnectionDuringConcurrentDropDoesNotDeadlock(): Unit = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val first = daemons.connect(daemon, sockets = 2)
        val connections = daemons.follow(chatScope, "box", first.connection)
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)

        val closeTriggered = AtomicBoolean(false)
        val closeReturned = CountDownLatch(1)
        val dropReturned = CountDownLatch(1)
        val observer = launch(Dispatchers.Unconfined) {
            chat.status.collect { status ->
                if (status == ChatStatus.Ready && closeTriggered.compareAndSet(false, true)) {
                    // Trigger a concurrent disconnect on another thread while this unconfined collector closes the connection.
                    Thread {
                        daemon.socket?.close(1001, "concurrent-drop")
                        dropReturned.countDown()
                    }.start()
                    first.connection.close()
                    closeReturned.countDown()
                }
            }
        }
        try {
            assertTrue("unconfined collector close() deadlocked", closeReturned.await(5, TimeUnit.SECONDS))
            assertTrue("concurrent drop deadlocked", dropReturned.await(5, TimeUnit.SECONDS))
            first.connection.state.await { it is ConnectionState.Idle }
            chat.status.await { it == ChatStatus.Connecting }
            assertFalse(first.isActive)
        } finally {
            observer.cancel()
            chat.close()
        }
    }

    @Test
    fun loadSessionFailureClassifiesTransportTimeoutsAsUnreachableAndRefusalsOrSignOutAsReachable() = runBlocking {
        // 1) Transport timeout on load_session -> unreachable = true, gone = false.
        val never = CountDownLatch(1)
        val timeoutDaemon = ScriptedDaemon("[]")
        timeoutDaemon.deferUntil = { method, _ -> if (method == "daemon.load_session") never else null }
        val timeoutChat = ChatController(
            "box",
            SESSION,
            MutableStateFlow(mapOf(MachineId("box") to connect(timeoutDaemon))),
            credentials,
            broker,
            chatScope,
            loadTimeout = 150.milliseconds,
        )
        try {
            val failed = timeoutChat.status.await { it is ChatStatus.Failed } as ChatStatus.Failed
            assertTrue("transport timeout must be unreachable", failed.unreachable)
            assertFalse("transport timeout must not be gone", failed.gone)
        } finally {
            never.countDown()
            timeoutChat.close()
        }

        // 2) DaemonError refusal -> unreachable = false.
        val refusalDaemon = ScriptedDaemon("[]", failLoads = 1)
        val refusalChat = ChatController(
            "box",
            SESSION,
            MutableStateFlow(mapOf(MachineId("box") to connect(refusalDaemon))),
            credentials,
            broker,
            chatScope,
        )
        try {
            val failed = refusalChat.status.await { it is ChatStatus.Failed } as ChatStatus.Failed
            assertFalse("daemon refusal must not mark computer unreachable", failed.unreachable)
        } finally {
            refusalChat.close()
        }

        // 3) Signed-out credential source -> unreachable = false.
        val signedOutDaemon = ScriptedDaemon("[]")
        val signedOutChat = ChatController(
            "box",
            SESSION,
            MutableStateFlow(mapOf(MachineId("box") to connect(signedOutDaemon))),
            CredentialSource { null },
            broker,
            chatScope,
        )
        try {
            val failed = signedOutChat.status.await { it is ChatStatus.Failed } as ChatStatus.Failed
            assertFalse("signed-out failure must not mark computer unreachable", failed.unreachable)
        } finally {
            signedOutChat.close()
        }

        // 4) Malformed JSON (SerializationException) -> unreachable = false.
        val badJsonDaemon = ScriptedDaemon("[]", answers = mapOf("daemon.load_session" to """{"session":"not-an-object"}"""))
        val badJsonChat = ChatController(
            "box",
            SESSION,
            MutableStateFlow(mapOf(MachineId("box") to connect(badJsonDaemon))),
            credentials,
            broker,
            chatScope,
        )
        try {
            val failed = badJsonChat.status.await { it is ChatStatus.Failed } as ChatStatus.Failed
            assertFalse("serialization error must not mark computer unreachable", failed.unreachable)
            assertFalse("serialization error must not mark session gone", failed.gone)
        } finally {
            badJsonChat.close()
        }

        // 5) Direct classifier coverage for transport vs non-transport exceptions.
        assertTrue(ChatController.isUnreachableLoadError(java.io.IOException("connection reset")))
        assertFalse(ChatController.isUnreachableLoadError(java.io.IOException("You are signed out.")))
        assertFalse(ChatController.isUnreachableLoadError(FactoryRestException(500, "rest fail")))
        assertFalse(ChatController.isUnreachableLoadError(kotlinx.serialization.SerializationException("bad json")))
        assertFalse(ChatController.isUnreachableLoadError(IllegalStateException("bug")))
    }

    @Test
    fun reconnectDoesNotRestartCompletedThinkingOrCountDisconnectOutageAsDuration() = runBlocking {
        var now = 10_000L
        val first = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope, thinkingClock = { now })
        try {
            chat.status.await { it == ChatStatus.Ready }

            first.notify("""{"type":"thinking_text_delta","messageId":"a1","blockIndex":0,"textDelta":"Finished"}""")
            chat.state.await { s -> s.items.any { it.key == "a1/0" } }
            now = 14_000L
            first.notify("""{"type":"thinking_text_complete","messageId":"a1","blockIndex":0}""")
            val completed = chat.state.await { s ->
                (s.items.find { it.key == "a1/0" } as? TranscriptItem.Thinking)?.streaming == false
            }.items.find { it.key == "a1/0" } as TranscriptItem.Thinking
            assertEquals(4_000L, completed.durationMs)
            assertNull(completed.startedAtMs)

            connections.value = emptyMap()
            chat.status.await { it == ChatStatus.Connecting }
            now = 50_000L
            val reloadedActive = ScriptedDaemon(
                """[{"id":"a1","role":"assistant","content":[{"type":"thinking","thinking":"Finished"}]}]""",
                loadExtra = ""","isAgentLoopInProgress":true,"workingState":"executing_tool"""",
            )
            connections.value = mapOf(MachineId("box") to connect(reloadedActive))
            chat.status.await { it == ChatStatus.Ready }
            val afterActiveReload = chat.state.await { it.workingState == "executing_tool" }
                .items.find { it.key == "a1/0" } as TranscriptItem.Thinking
            assertFalse(afterActiveReload.streaming)
            assertEquals(4_000L, afterActiveReload.durationMs)
            assertNull(afterActiveReload.startedAtMs)

            now = 60_000L
            reloadedActive.notify("""{"type":"thinking_text_delta","messageId":"a2","blockIndex":0,"textDelta":"During outage"}""")
            chat.state.await { s -> s.items.any { it.key == "a2/0" } }

            connections.value = emptyMap()
            chat.status.await { it == ChatStatus.Connecting }
            now = 360_000L
            val reloadedIdle = ScriptedDaemon(
                """[{"id":"a2","role":"assistant","content":[{"type":"thinking","thinking":"During outage"},{"type":"text","text":"Done"}]}]""",
            )
            connections.value = mapOf(MachineId("box") to connect(reloadedIdle))
            chat.status.await { it == ChatStatus.Ready }
            val afterOutageReload = chat.state.await { s -> s.items.any { it.key == "a2/1" } }
                .items.find { it.key == "a2/0" } as TranscriptItem.Thinking
            assertFalse(afterOutageReload.streaming)
            assertNull(afterOutageReload.durationMs)
            assertNull(afterOutageReload.startedAtMs)

            now = 400_000L
            reloadedIdle.notify("""{"type":"thinking_text_delta","messageId":"a3","blockIndex":0,"textDelta":"Planning"}""")
            chat.state.await { s -> s.items.any { it.key == "a3/0" } }

            connections.value = emptyMap()
            chat.status.await { it == ChatStatus.Connecting }
            now = 750_000L
            val reloadedWithTool = ScriptedDaemon(
                """[{"id":"a3","role":"assistant","content":[{"type":"thinking","thinking":"Planning"},{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"ls"}}]}]""",
                loadExtra = ""","isAgentLoopInProgress":true,"workingState":"executing_tool"""",
            )
            connections.value = mapOf(MachineId("box") to connect(reloadedWithTool))
            chat.status.await { it == ChatStatus.Ready }
            val afterToolReloadState = chat.state.await { s -> s.items.any { it.key == "t1" } }
            val settledByTool = afterToolReloadState.items.find { it.key == "a3/0" } as TranscriptItem.Thinking
            assertFalse(settledByTool.streaming)
            assertNull(settledByTool.durationMs)
            assertNull(settledByTool.startedAtMs)
            assertEquals(ToolStatus.Running, (afterToolReloadState.items.find { it.key == "t1" } as TranscriptItem.ToolRun).status)

            now = 755_000L
            reloadedWithTool.notify("""{"type":"agent_turn_completed","reason":"completed"}""")
            val afterToolTurn = chat.state.await { s ->
                (s.items.find { it.key == "t1" } as? TranscriptItem.ToolRun)?.status == ToolStatus.Cancelled
            }.items.find { it.key == "a3/0" } as TranscriptItem.Thinking
            assertFalse(afterToolTurn.streaming)
            assertNull(afterToolTurn.durationMs)
            assertNull(afterToolTurn.startedAtMs)

            now = 800_000L
            reloadedWithTool.notify("""{"type":"thinking_text_delta","messageId":"a4","blockIndex":0,"textDelta":"Long"}""")
            chat.state.await { s -> s.items.any { it.key == "a4/0" } }

            connections.value = emptyMap()
            chat.status.await { it == ChatStatus.Connecting }
            now = 1_150_000L
            val reloadedStillThinking = ScriptedDaemon(
                """[{"id":"a4","role":"assistant","content":[{"type":"thinking","thinking":"Long"}]}]""",
                loadExtra = ""","isAgentLoopInProgress":true,"workingState":"thinking"""",
            )
            connections.value = mapOf(MachineId("box") to connect(reloadedStillThinking))
            chat.status.await { it == ChatStatus.Ready }
            val stillThinking = chat.state.await { it.workingState == "thinking" }
                .items.find { it.key == "a4/0" } as TranscriptItem.Thinking
            assertTrue(stillThinking.streaming)
            assertNull(stillThinking.startedAtMs)
            assertNull(stillThinking.durationMs)

            now = 1_152_000L
            reloadedStillThinking.notify("""{"type":"thinking_text_delta","messageId":"a4","blockIndex":0,"textDelta":" more"}""")
            chat.state.await { s -> (s.items.find { it.key == "a4/0" } as? TranscriptItem.Thinking)?.text == "Long more" }
            now = 1_155_000L
            reloadedStillThinking.notify("""{"type":"agent_turn_completed","reason":"completed"}""")
            val finishedAfterOutage = chat.state.await { s ->
                (s.items.find { it.key == "a4/0" } as? TranscriptItem.Thinking)?.streaming == false
            }.items.find { it.key == "a4/0" } as TranscriptItem.Thinking
            assertFalse(finishedAfterOutage.streaming)
            assertNull(finishedAfterOutage.durationMs)
            assertNull(finishedAfterOutage.startedAtMs)
        } finally {
            chat.close()
        }
    }
}
