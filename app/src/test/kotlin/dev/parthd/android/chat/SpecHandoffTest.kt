package dev.parthd.android.chat

import dev.parthd.android.Hold
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import kotlinx.coroutines.job
import java.util.concurrent.atomic.AtomicBoolean

import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.PermissionAnswer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A spec approved in a new chat, as droid 0.245.0 runs it: the answer asks the client to start the
 * session, the daemon names it in `spec_handoff_session_created`, and the phone sends its first message.
 */
class SpecHandoffTest {
    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        chatScope.cancel()
        daemons.close()
    }

    private fun ready(daemon: ScriptedDaemon): ChatController = runBlocking {
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat
    }

    private fun askSpec(daemon: ScriptedDaemon, chat: ChatController) = runBlocking {
        daemon.request(
            "req-1",
            "daemon.request_permission",
            """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t1","name":"ExitSpecMode","input":{}},"confirmationType":"exit_spec_mode",
                "details":{"type":"exit_spec_mode","plan":"## Plan","supportsClientStartedHandoff":true,"contextSavingsPercent":40}}],
                "options":[{"label":"","value":"proceed_once"},{"label":"","value":"proceed_new_session_medium"},{"label":"","value":"cancel"}]}""",
        )
        chat.state.await { it.pendingPermissions.isNotEmpty() }
    }

    private fun reply(daemon: ScriptedDaemon): JsonObject = daemon.responses.poll(5, TimeUnit.SECONDS)!!.getValue("result").jsonObject

    private fun created(newSessionId: String, handoffId: String?) =
        """{"type":"spec_handoff_session_created","newSessionId":"$newSessionId","initialPrompt":"Implement the approved spec","timestamp":1${
            handoffId?.let { ""","specHandoffId":"$it"""" }.orEmpty()
        }}"""

    @Test
    fun theDaemonsNewSessionOpensWithItsFirstMessageWhenTheIdIsOurs() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ready(daemon)
        askSpec(daemon, chat)

        assertTrue(chat.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true)))
        val result = reply(daemon)
        assertEquals("proceed_new_session_medium", result.getValue("selectedOption").jsonPrimitive.content)
        assertEquals("true", result.getValue("clientStartsHandoffSession").jsonPrimitive.content)
        val handoffId = result.getValue("specHandoffId").jsonPrimitive.content
        assertTrue(chat.startingNewChat.await { it })

        daemon.notify(created("s-new", handoffId))
        val handoff = withTimeout(5_000) { chat.handoffs.first() }
        assertEquals(SpecHandoff("s-new", "Implement the approved spec"), handoff)
        assertFalse(chat.startingNewChat.await { !it })
    }

    @Test
    fun aHandoffWithAnotherIdOpensWithoutSending() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ready(daemon)
        askSpec(daemon, chat)
        chat.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true))
        reply(daemon)

        daemon.notify(created("s-new", "someone-else"))
        assertEquals(SpecHandoff("s-new", null), withTimeout(5_000) { chat.handoffs.first() })
    }

    @Test
    fun aHandoffThisPhoneDidNotAskForIsLeftAlone() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ready(daemon)
        askSpec(daemon, chat)
        chat.answer("req-1", PermissionAnswer("proceed_once"))
        val result = reply(daemon)
        assertNull(result["clientStartsHandoffSession"])
        assertNull(result["specHandoffId"])

        daemon.notify(created("s-new", "from-desktop"))
        assertNull(withTimeoutOrNull(300) { chat.handoffs.first() })
    }

    @Test
    fun theFirstMessageWaitsForTheLoad() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        chat.sendWhenReady("Implement the approved spec")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        val sent = daemon.calls.single { it.first == "daemon.add_user_message" }.second
        assertEquals("Implement the approved spec", sent.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun sendWhenReadyClosesItsHoldWhenCancelledBeforeSettling() = runBlocking {
        val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val released = AtomicBoolean(false)
        val settled = AtomicBoolean(false)
        try {
            val chat = ChatController(
                "box",
                SESSION,
                MutableStateFlow(emptyMap()),
                syntheticCredentials,
                broker,
                parentScope,
            )
            chat.sendWhenReady("Implement the approved spec", Hold.once { released.set(true) }) {
                settled.set(true)
            }
            parentScope.cancel()
            parentScope.coroutineContext.job.join()
            assertTrue(released.get())
            assertFalse(settled.get())
        } finally {
            parentScope.cancel()
        }
    }

    @Test
    fun aHandoffWhileItsChatIsOpenOpensTheNewSessionAndStartsItOnce() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chats = ChatSessions(chatScope, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker)
        val source = chats.open("box", SESSION)
        source.status.await { it == ChatStatus.Ready }
        askSpec(daemon, source)
        source.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true))
        val handoffId = reply(daemon).getValue("specHandoffId").jsonPrimitive.content

        daemon.notify(created("s-new", handoffId))

        assertEquals(SpecHandoff("s-new", "Implement the approved spec"), withTimeout(5_000) { source.handoffs.first() })
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        delay(300)
        val sent = daemon.calls.single { it.first == "daemon.add_user_message" }.second
        assertEquals("s-new", sent.getValue("sessionId").jsonPrimitive.content)
        assertEquals("Implement the approved spec", sent.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun aRefusedHandoffKeepsItsChatOpenWithItsFirstMessageInTheComposer() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val chats = ChatSessions(chatScope, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker)
        val handoffId = handoffAsked(daemon, chats)

        daemon.notify(created("s-new", handoffId))
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        @Suppress("UNCHECKED_CAST")
        val openMap = ChatSessions::class.java.getDeclaredField("open").apply { isAccessible = true }.get(chats) as Map<SessionKey, ChatController>
        @Suppress("UNCHECKED_CAST")
        val holdsMap = ChatSessions::class.java.getDeclaredField("holds").apply { isAccessible = true }.get(chats) as Map<SessionKey, Int>
        val handoffKey = SessionKey(MachineId("box"), "s-new")
        withTimeout(5_000) { while (synchronized(openMap) { handoffKey in holdsMap }) delay(10) }
        val keptOpen = synchronized(openMap) { openMap[handoffKey] }
        assertNotNull("refused handoff chat must stay open after its hold releases", keptOpen)

        val loadsBeforeOpen = daemon.calls.count {
            it.first == "daemon.load_session" && it.second["sessionId"]?.jsonPrimitive?.content == "s-new"
        }
        assertEquals(1, loadsBeforeOpen)

        val opened = chats.open("box", "s-new")
        assertSame(keptOpen, opened)
        assertEquals(ChatStatus.Ready, opened.status.value)
        assertEquals("Implement the approved spec", withTimeout(5_000) { opened.restoredDrafts.first { it.isNotEmpty() }.first().text })
        delay(300)
        val loadsAfterOpen = daemon.calls.count {
            it.first == "daemon.load_session" && it.second["sessionId"]?.jsonPrimitive?.content == "s-new"
        }
        assertEquals(1, loadsAfterOpen)
    }

    @Test
    fun aNewSessionThatFailsToLoadKeepsTheFirstMessageInItsComposer() = runBlocking {
        val daemon = ScriptedDaemon("[]", failLoads = 1)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, chatScope)
        chat.sendWhenReady("Implement the approved spec")

        assertEquals("Implement the approved spec", withTimeout(5_000) { chat.restoredDrafts.first { it.isNotEmpty() }.first().text })
        chat.retry()
        chat.status.await { it == ChatStatus.Ready }
        delay(300)
        assertEquals(0, daemon.calls.count { it.first == "daemon.add_user_message" })
    }

    @Test
    fun aHandoffAnnouncedWhileAReconnectLoadsStillOpensTheNewSession() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connection = daemons.connect(daemon)
        val connections = MutableStateFlow(mapOf(MachineId("box") to connection))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        askSpec(daemon, chat)
        chat.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true))
        val handoffId = reply(daemon).getValue("specHandoffId").jsonPrimitive.content
        val handoff = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { chat.handoffs.first() } }

        daemon.beforeAnswer = { method -> if (method == "daemon.load_session") daemon.notify(created("s-new", handoffId)) }
        connections.value = emptyMap()
        chat.status.await { it != ChatStatus.Ready }
        connections.value = mapOf(MachineId("box") to connection)

        assertEquals(SpecHandoff("s-new", "Implement the approved spec"), handoff.await())
        assertFalse(chat.startingNewChat.await { !it })
    }

    @Test
    fun aTurnThatEndsWithoutTheHandoffStopsStartingANewChat() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ready(daemon)
        askSpec(daemon, chat)
        chat.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true))
        reply(daemon)
        assertTrue(chat.startingNewChat.await { it })

        daemon.notify("""{"type":"agent_turn_completed","reason":"error"}""")

        assertFalse(chat.startingNewChat.await { !it })
    }

    @Test
    fun aHandoffLostWithItsSocketStopsStartingANewChatOnceTheReloadFindsTheTurnOver() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connection = daemons.connect(daemon)
        val connections = MutableStateFlow(mapOf(MachineId("box") to connection))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        askSpec(daemon, chat)
        chat.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true))
        reply(daemon)
        assertTrue(chat.startingNewChat.await { it })

        // The handoff and the end of the turn went out while the socket was down, so neither arrives.
        connections.value = emptyMap()
        chat.status.await { it != ChatStatus.Ready }
        connections.value = mapOf(MachineId("box") to connection)
        chat.status.await { it == ChatStatus.Ready }

        assertFalse(chat.startingNewChat.await { !it })
    }

    private suspend fun handoffAsked(daemon: ScriptedDaemon, chats: ChatSessions): String {
        val source = chats.open("box", SESSION)
        source.status.await { it == ChatStatus.Ready }
        askSpec(daemon, source)
        source.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true))
        return reply(daemon).getValue("specHandoffId").jsonPrimitive.content
    }

    @Test
    fun signingOutClosesAHandoffChatNoScreenShowsSoTheNextSignInLoadsNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val chats = ChatSessions(chatScope, connections, syntheticCredentials, broker)
        val handoffId = handoffAsked(daemon, chats)
        chats.close("box", SESSION)
        daemon.notify(created("s-new", handoffId))
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }

        chats.close(purge = true)
        connections.value = emptyMap()
        delay(300)
        val next = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(next))
        delay(500)
        assertEquals(emptyList<String>(), next.calls.filter { it.first == "daemon.load_session" }.map { it.second.toString() })
    }

    /** Holds every handoff [chats] takes, after it is taken and before its chat starts, until [release]. */
    private fun holdHandoffStarts(chats: ChatSessions, taken: CountDownLatch, release: CountDownLatch) {
        val handoffs = ChatSessions::class.java.getDeclaredField("handoffs").apply { isAccessible = true }.get(chats)
        val field = SpecHandoffs::class.java.getDeclaredField("start").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val start = field.get(handoffs) as (MachineId, SpecHandoff) -> Unit
        field.set(handoffs, { machineId: MachineId, handoff: SpecHandoff ->
            taken.countDown()
            release.await(5, TimeUnit.SECONDS)
            start(machineId, handoff)
        })
    }

    @Test
    fun aHandoffTakenAsSignOutClosesTheChatsStartsNoChatTheNextSignInLoads() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val chats = ChatSessions(chatScope, connections, syntheticCredentials, broker)
        val handoffId = handoffAsked(daemon, chats)
        chats.close("box", SESSION)
        val taken = CountDownLatch(1)
        val release = CountDownLatch(1)
        holdHandoffStarts(chats, taken, release)
        try {
            daemon.notify(created("s-new", handoffId))
            assertTrue("the handoff was taken", taken.await(5, TimeUnit.SECONDS))
            val closeError = AtomicReference<Throwable?>(null)
            val closeStarted = CountDownLatch(1)
            val closeThread = Thread({
                closeStarted.countDown()
                try {
                    chats.close(purge = true)
                } catch (t: Throwable) {
                    closeError.set(t)
                }
            }, "spec-handoff-close").apply { start() }
            assertTrue("close thread started", closeStarted.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                while (closeThread.isAlive && closeThread.state != Thread.State.BLOCKED) {
                    delay(1)
                }
            }
            closeError.get()?.let { throw it }
            assertEquals("close reached the contested handoff lock", Thread.State.BLOCKED, closeThread.state)
            release.countDown()
            closeThread.join(5_000)
            closeError.get()?.let { throw it }
            assertFalse("close finished after handoff released", closeThread.isAlive)
            connections.value = emptyMap()
            delay(100)
        } finally {
            release.countDown()
        }
        delay(100)

        val next = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(next))
        delay(150)
        assertEquals(emptyList<String>(), next.calls.filter { it.first == "daemon.load_session" }.map { it.second.toString() })
    }

    @Test
    fun aHandoffNamedAfterSignOutStartsNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chats = ChatSessions(chatScope, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker)
        val handoffId = handoffAsked(daemon, chats)

        chats.close(purge = true)
        delay(300)
        daemon.notify(created("s-new", handoffId))
        delay(500)
        assertEquals(0, daemon.calls.count { it.first == "daemon.add_user_message" })
    }

    @Test
    fun aHandoffFinishesAfterItsChatIsLeft() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chats = ChatSessions(chatScope, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker)
        val source = chats.open("box", SESSION)
        source.status.await { it == ChatStatus.Ready }
        askSpec(daemon, source)
        source.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true))
        val handoffId = reply(daemon).getValue("specHandoffId").jsonPrimitive.content

        chats.close("box", SESSION)
        daemon.notify(created("s-new", handoffId))

        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        val sent = daemon.calls.single { it.first == "daemon.add_user_message" }.second
        assertEquals("s-new", sent.getValue("sessionId").jsonPrimitive.content)
        assertEquals("Implement the approved spec", sent.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun anIdleSnapshotFinishingAfterApprovalStillOpensTheHandoff() = runBlocking {
        val holdLoad = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> holdLoad.takeIf { method == "daemon.load_session" } }
        val connection = daemons.connect(daemon)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, chatScope)
        try {
            withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.load_session" }) delay(10) }
            askSpec(daemon, chat)

            assertTrue(chat.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true)))
            val handoffId = reply(daemon).getValue("specHandoffId").jsonPrimitive.content
            assertTrue(chat.startingNewChat.await { it })

            holdLoad.countDown()
            chat.status.await { it == ChatStatus.Ready }
            daemon.notify("""{"type":"session_title_updated","title":"After idle snapshot"}""")
            chat.state.await { it.title == "After idle snapshot" }

            assertTrue("idle snapshot must not clear a handoff asked after load started", chat.startingNewChat.value)
            daemon.notify(created("s-new", handoffId))
            val handoff = withTimeoutOrNull(2_000) { chat.handoffs.first() }
            assertEquals(SpecHandoff("s-new", "Implement the approved spec"), handoff)
            assertFalse(chat.startingNewChat.await { !it })
        } finally {
            holdLoad.countDown()
        }
    }

    @Test
    fun aStalePreLoadHandoffDoesNotClearANewerApprovalAskedDuringLoad() = runBlocking {
        val holdSecondLoad = CountDownLatch(1)
        val loads = java.util.concurrent.atomic.AtomicInteger()
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.load_session" && loads.incrementAndGet() == 2) holdSecondLoad else null
        }
        val connection = daemons.connect(daemon)
        val connections = MutableStateFlow(mapOf(MachineId("box") to connection))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        try {
            chat.status.await { it == ChatStatus.Ready }
            askSpec(daemon, chat)
            assertTrue(chat.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true)))
            reply(daemon)
            assertTrue(chat.startingNewChat.await { it })

            connections.value = emptyMap()
            chat.status.await { it != ChatStatus.Ready }
            connections.value = mapOf(MachineId("box") to connection)
            withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.load_session" } < 2) delay(10) }

            daemon.request(
                "req-2",
                "daemon.request_permission",
                """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t2","name":"ExitSpecMode","input":{}},"confirmationType":"exit_spec_mode",
                    "details":{"type":"exit_spec_mode","plan":"## Plan 2","supportsClientStartedHandoff":true,"contextSavingsPercent":40}}],
                    "options":[{"label":"","value":"proceed_once"},{"label":"","value":"proceed_new_session_medium"},{"label":"","value":"cancel"}]}""",
            )
            chat.state.await { state -> state.pendingPermissions.any { it.requestId == "req-2" } }
            assertTrue(chat.answer("req-2", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true)))
            val secondId = reply(daemon).getValue("specHandoffId").jsonPrimitive.content

            holdSecondLoad.countDown()
            chat.status.await { it == ChatStatus.Ready }
            daemon.notify("""{"type":"session_title_updated","title":"After stale reload"}""")
            chat.state.await { it.title == "After stale reload" }

            assertTrue("forgetting a stale pre-load handoff must leave a newer approval pending", chat.startingNewChat.value)
            daemon.notify(created("s-new-2", secondId))
            val handoff = withTimeoutOrNull(2_000) { chat.handoffs.first() }
            assertEquals(SpecHandoff("s-new-2", "Implement the approved spec"), handoff)
            assertFalse(chat.startingNewChat.await { !it })
        } finally {
            holdSecondLoad.countDown()
        }
    }
}
