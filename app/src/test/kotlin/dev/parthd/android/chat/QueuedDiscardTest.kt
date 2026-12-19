package dev.parthd.android.chat

import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey

import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** What happens to the queued strip and the composer when the daemon drains or hands back queued messages. */
class QueuedDiscardTest {
    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        chatScope.cancel()
        daemons.close()
    }

    private val image = Attachment.Image("i1", byteArrayOf(1, 2, 3), 2048, 1536, byteArrayOf(9))

    @Test
    fun aStopFromThisPhoneGivesEveryDrainedMessageBackAndEmptiesTheStrip() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING + QUEUED_ELSEWHERE)
        val chat = ready(daemon)
        val phone = queue(daemon, chat, "Queued from the phone")
        daemon.beforeAnswer = { method ->
            if (method == "daemon.interrupt_session") {
                daemon.notify(discarded(listOf("r-desk", "r-loop", phone), listOf("r-desk" to "From desktop", phone to "Queued from the phone")))
                daemon.notify(IDLE)
            }
        }

        chat.stop()

        assertEquals("From desktop\n\nQueued from the phone", chat.takeNextRestored()?.text)
        chat.state.await { it.queued.isEmpty() }
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        chat.close()
    }

    @Test
    fun aStopThatDrainsTwoOfThisPhonesSendsBringsBackBothPhotosInQueueOrder() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val chat = ready(daemon)
        val second = Attachment.Image("i2", byteArrayOf(4, 5, 6), 2048, 1536, byteArrayOf(9))
        val first = queue(daemon, chat, "First")
        val next = queue(daemon, chat, "Second", second)
        daemon.beforeAnswer = { method ->
            if (method == "daemon.interrupt_session") daemon.notify(discarded(listOf(first, next), listOf(first to "First", next to "Second")))
        }

        chat.stop()

        assertEquals("First\n\nSecond", chat.takeNextRestored()?.text)
        assertEquals(listOf("i1", "i2"), chat.draft.await { it.items.size == 2 }.items.map { it.id })
        chat.close()
    }

    /** As the mission screen's Pause can do, on a session that is not working. */
    @Test
    fun aStopThatDrainedNothingLeavesALaterStopFromAnotherClientAlone() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING + QUEUED_ELSEWHERE)
        val chat = ready(daemon)
        daemon.afterAnswer = { method ->
            if (method == "daemon.interrupt_session") daemon.notify(discarded(listOf("r-desk"), listOf("r-desk" to "From desktop")))
        }

        chat.stop()

        chat.state.await { state -> state.queued.map { it.id } == listOf("d2") }
        assertNull(chat.takeNextRestored(300)?.text)
        chat.close()
    }

    @Test
    fun aStopFromAnotherClientEmptiesTheStripAndLeavesTheComposerAlone() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING + QUEUED_ELSEWHERE)
        val chat = ready(daemon)
        val phone = queue(daemon, chat, "Queued from the phone")

        daemon.notify(discarded(listOf("r-desk", "r-loop", phone), listOf("r-desk" to "From desktop", phone to "Queued from the phone")))

        chat.state.await { it.queued.isEmpty() }
        assertNull(chat.takeNextRestored(300)?.text)
        assertEquals(emptyList<Attachment>(), chat.draft.value.items)
        chat.close()
    }

    @Test
    fun aSendWhoseAttachmentsCannotBePreparedComesBackOnce() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val chat = ready(daemon)
        val phone = queue(daemon, chat, "Look at this")

        daemon.notify("""{"type":"queued_message_handed_back","requestId":"$phone","text":"Look at this"}""")
        daemon.notify("""{"type":"queued_messages_discarded","text":"Look at this","requestId":"$phone","drainedRequestIds":[],"messages":[]}""")

        assertEquals("Look at this", chat.takeNextRestored()?.text)
        chat.state.await { it.queued.isEmpty() }
        daemon.notify(IDLE)
        chat.state.await { !it.working }
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        assertNull(chat.takeNextRestored(300)?.text)
        chat.close()
    }

    @Test
    fun anotherClientsSendHandedBackLeavesTheStripAndTheComposerAlone() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING + QUEUED_ELSEWHERE)
        val chat = ready(daemon)

        daemon.notify("""{"type":"queued_message_handed_back","requestId":"r-desk","text":"From desktop"}""")

        chat.state.await { state -> state.queued.map { it.id } == listOf("d2") }
        assertNull(chat.takeNextRestored(300)?.text)
        chat.close()
    }

    @Test
    fun aSendQueuedBeforeAReconnectStillBringsItsPhotoBack() = runBlocking {
        val first = ScriptedDaemon("[]", loadExtra = WORKING)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(first)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val phone = queue(first, chat, "Queued from the phone")
        val messageId = chat.state.value.queued.single().id

        val second = ScriptedDaemon(
            "[]",
            loadExtra = WORKING + ""","queuedMessages":[{"messageId":"$messageId","requestId":"$phone","text":"Queued from the phone"}]""",
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(second))
        withTimeout(5_000) { while (second.calls.none { it.first == "daemon.load_session" }) delay(10) }
        chat.status.await { it == ChatStatus.Ready }
        second.beforeAnswer = { method ->
            if (method == "daemon.interrupt_session") second.notify(discarded(listOf(phone), listOf(phone to "Queued from the phone")))
        }

        chat.stop()

        assertEquals("Queued from the phone", chat.takeNextRestored()?.text)
        chat.state.await { it.queued.isEmpty() }
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        chat.close()
    }

    /** The phone has not seen the turn start yet, so its send shows as a pending bubble while the daemon queues it. */
    @Test
    fun aStopThatDrainsASendQueuedBeforeThePhoneSawTheTurnBringsItsPhotoBack() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ready(daemon)
        val phone = queue(daemon, chat, "Sent as the turn started", shown = pendingRow("Sent as the turn started"))
        daemon.beforeAnswer = { method ->
            if (method == "daemon.interrupt_session") daemon.notify(discarded(listOf(phone), listOf(phone to "Sent as the turn started")))
        }

        chat.stop()

        assertEquals("Sent as the turn started", chat.takeNextRestored()?.text)
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        chat.state.await { !pendingRow("Sent as the turn started")(it) }
        chat.close()
    }

    @Test
    fun aHandBackOfASendQueuedBeforeThePhoneSawTheTurnBringsItBack() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ready(daemon)
        val phone = queue(daemon, chat, "Look at this", shown = pendingRow("Look at this"))

        daemon.notify("""{"type":"queued_message_handed_back","requestId":"$phone","text":"Look at this"}""")

        assertEquals("Look at this", chat.takeNextRestored()?.text)
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        chat.state.await { !pendingRow("Look at this")(it) }
        chat.close()
    }

    @Test
    fun aHandBackDuringAReloadGivesBackThisPhonesSendBeforeTheLoadAnswered() = runBlocking {
        val first = ScriptedDaemon("[]", loadExtra = WORKING)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(first)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val phone = queue(first, chat, "Queued from the phone")
        val second = ScriptedDaemon("[]", loadExtra = WORKING)
        second.beforeAnswer = { method ->
            if (method == "daemon.load_session") second.notify("""{"type":"queued_message_handed_back","requestId":"$phone","text":"Queued from the phone"}""")
        }

        connections.value = mapOf(MachineId("box") to daemons.connect(second))

        assertEquals("Queued from the phone", chat.takeNextRestored()?.text)
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        chat.state.await { it.queued.isEmpty() }
        chat.close()
    }

    /** The daemon read the queue for its answer before another client drained it, and sent the drain first. */
    @Test
    fun aDrainBeforeTheLoadAnswerEmptiesTheStripEvenWhenTheSnapshotStillListsIt() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING + QUEUED_ELSEWHERE)
        daemon.beforeAnswer = { method ->
            if (method == "daemon.load_session") daemon.notify(discarded(listOf("r-desk"), listOf("r-desk" to "From desktop")))
        }
        val chat = ready(daemon)

        chat.state.await { state -> state.queued.map { it.id } == listOf("d2") }
        chat.close()
    }

    @Test
    fun aStopTheDaemonRefusesStillGivesBackWhatItDrained() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val chat = ready(daemon)
        val phone = queue(daemon, chat, "Queued from the phone")
        daemon.errors = mapOf("daemon.interrupt_session" to """{"code":-32000,"message":"cannot interrupt"}""")
        daemon.beforeAnswer = { method ->
            if (method == "daemon.interrupt_session") daemon.notify(discarded(listOf(phone), listOf(phone to "Queued from the phone")))
        }

        chat.stop()

        assertEquals("Queued from the phone", chat.takeNextRestored()?.text)
        chat.state.await { it.queued.isEmpty() }
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        chat.close()
    }

    @Test
    fun aDrainOnTheNextSocketIsNotThisPhonesUnansweredStop() = runBlocking {
        val first = ScriptedDaemon("[]", loadExtra = WORKING)
        val held = CountDownLatch(1)
        first.deferUntil = { method, _ -> held.takeIf { method == "daemon.interrupt_session" } }
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(first)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.stop()
        withTimeout(5_000) { while (first.calls.none { it.first == "daemon.interrupt_session" }) delay(10) }

        val second = ScriptedDaemon("[]", loadExtra = WORKING + QUEUED_ELSEWHERE)
        connections.value = mapOf(MachineId("box") to daemons.connect(second))
        withTimeout(5_000) { while (second.calls.none { it.first == "daemon.load_session" }) delay(10) }
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.queued.size == 2 }
        second.notify(discarded(listOf("r-desk"), listOf("r-desk" to "From desktop")))

        chat.state.await { state -> state.queued.map { it.id } == listOf("d2") }
        assertNull(chat.takeNextRestored(300)?.text)
        assertEquals(emptyList<Attachment>(), chat.draft.value.items)
        chat.close()
    }

    /**
     * The drain is already in the chat's own queue when the socket drops, and the failed Stop's catch
     * runs before the chat reads it. A spec handoff whose start waits holds the chat's event loop.
     */
    @Test
    fun aStopWhoseSocketDropsAfterItsDrainReachedTheChatStillGivesItBackOnce() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val unanswered = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> unanswered.takeIf { method == "daemon.interrupt_session" } }
        val reading = CountDownLatch(1)
        val handoffs = SpecHandoffs(start = { _, _ -> reading.await() })
        val connection = daemons.connect(daemon, sockets = 2)
        val chat = ChatController("box", SESSION, followed(connection), syntheticCredentials, broker, chatScope, specHandoffs = handoffs)
        chat.status.await { it == ChatStatus.Ready }
        val phone = queue(daemon, chat, "Queued from the phone")
        val seen = Channel<SessionEvent>(Channel.UNLIMITED)
        chatScope.launch(start = CoroutineStart.UNDISPATCHED) { connection.connection.events.collect { seen.send(it) } }
        val handoffId = handoffs.ask(SessionKey(MachineId("box"), SESSION))
        chat.stop()
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.interrupt_session" }) delay(10) }

        daemon.notify("""{"type":"spec_handoff_session_created","newSessionId":"s-new","initialPrompt":"Go","timestamp":1,"specHandoffId":"$handoffId"}""")
        daemon.notify(discarded(listOf(phone), listOf(phone to "Queued from the phone")))
        daemon.notify(IDLE)
        daemon.notify(IDLE)
        // The events flow has no buffer, so a second event after the drain reaching this collector means the chat's collector took the drain.
        withTimeout(5_000) {
            while (seen.receive() !is SessionEvent.QueuedMessagesDiscarded) Unit
            repeat(2) { seen.receive() }
        }
        checkNotNull(daemon.socket).close(1000, "drop")
        chat.state.await { state -> state.items.any { it.key.startsWith("error/interrupt/") } }
        reading.countDown()

        assertEquals("Queued from the phone", chat.takeNextRestored()?.text)
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        chat.state.await { it.queued.isEmpty() && !it.working }
        assertNull(chat.takeNextRestored(300)?.text)
        assertEquals(listOf(image), chat.draft.value.items)
        chat.close()
    }

    /** The socket comes back on the same connection, so the chat does not attach again. */
    @Test
    fun aStopWhoseSocketDropsBeforeItsAnswerLeavesALaterDrainFromAnotherClientAlone() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING + QUEUED_ELSEWHERE)
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.interrupt_session" } }
        val connection = daemons.connect(daemon, sockets = 2)
        val chat = ChatController("box", SESSION, followed(connection), syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val dropped = checkNotNull(daemon.socket)
        chat.stop()
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.interrupt_session" }) delay(10) }

        dropped.close(1000, "drop")
        chat.state.await { state -> state.items.any { it.key.startsWith("error/interrupt/") } }
        withTimeout(5_000) { while (daemon.socket === dropped) delay(10) }
        chat.status.await { it == ChatStatus.Ready }
        daemon.notify(discarded(listOf("r-desk"), listOf("r-desk" to "From desktop")))

        chat.state.await { state -> state.queued.map { it.id } == listOf("d2") }
        assertNull(chat.takeNextRestored(300)?.text)
        assertEquals(emptyList<Attachment>(), chat.draft.value.items)
        chat.close()
    }

    /** The map already lacks the machine when the Stop looks it up, in the moment before the chat hears it left. */
    @Test
    fun aStopThatFindsNoConnectionLeavesALaterDrainFromAnotherClientAlone() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val connections = Vanishing(MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val phone = queue(daemon, chat, "Queued from the phone")
        connections.gone = true

        chat.stop()
        chat.state.await { state -> state.items.any { it.key.startsWith("error/interrupt/") } }
        daemon.notify(discarded(listOf(phone), listOf(phone to "Queued from the phone")))

        chat.state.await { it.queued.isEmpty() }
        assertNull(chat.takeNextRestored(300)?.text)
        assertEquals(emptyList<Attachment>(), chat.draft.value.items)
        assertTrue(daemon.calls.none { it.first == "daemon.interrupt_session" })
        chat.close()
    }

    /** A slow collector of the connection's events holds the drain unread in the connection when the socket drops, as a busy screen can. */
    @Test
    fun aStopWhoseSocketDropsBeforeThePhoneReadItsDrainGivesItBackAfterTheReconnect() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val unanswered = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> unanswered.takeIf { method == "daemon.interrupt_session" } }
        val connection = daemons.connect(daemon, sockets = 2)
        val chat = ChatController("box", SESSION, followed(connection), syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val phone = queue(daemon, chat, "Queued from the phone")
        val release = CompletableDeferred<Unit>()
        val seen = holdEvents(connection, release)
        chat.stop()
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.interrupt_session" }) delay(10) }

        daemon.notify(HOLD)
        daemon.notify(FILLER)
        daemon.notify(discarded(listOf(phone), listOf(phone to "Queued from the phone")))
        withTimeout(5_000) { while ((seen.receive() as? SessionEvent.Unknown)?.type != "hold") Unit }
        val dropped = checkNotNull(daemon.socket)
        dropped.close(1000, "drop")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.load_session" } < 2) delay(10) }
        chat.status.await { it == ChatStatus.Ready }
        release.complete(Unit)

        assertEquals("Queued from the phone", chat.takeNextRestored()?.text)
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        assertNull(chat.takeNextRestored(300)?.text)
        assertEquals(2, daemon.calls.count { it.first == "daemon.load_session" })
        chat.close()
    }

    @Test
    fun aDrainThatReachedTheChatWhileADroppedSocketsReloadWaitedStillComesBackOnce() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val connection = daemons.connect(daemon, sockets = 3)
        val chat = ChatController("box", SESSION, followed(connection), syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val phone = queue(daemon, chat, "Queued from the phone")
        val unanswered = CountDownLatch(1)
        val loads = AtomicInteger()
        daemon.deferUntil = { method, _ ->
            when (method) {
                "daemon.interrupt_session" -> unanswered
                "daemon.load_session" -> unanswered.takeIf { loads.incrementAndGet() == 1 }
                else -> null
            }
        }
        val release = CompletableDeferred<Unit>()
        val seen = holdEvents(connection, release)
        chat.stop()
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.interrupt_session" }) delay(10) }
        daemon.notify(HOLD)
        daemon.notify(FILLER)
        daemon.notify(discarded(listOf(phone), listOf(phone to "Queued from the phone")))
        withTimeout(5_000) { while ((seen.receive() as? SessionEvent.Unknown)?.type != "hold") Unit }
        checkNotNull(daemon.socket).close(1000, "drop")
        withTimeout(5_000) { while (daemon.calls.count { it.first == "daemon.load_session" } < 2) delay(10) }

        release.complete(Unit)
        daemon.notify(FILLER)
        // The events flow has no buffer, so two events after the drain reaching this collector means the chat's collector took the drain.
        withTimeout(5_000) {
            while (seen.receive() !is SessionEvent.QueuedMessagesDiscarded) Unit
            repeat(2) { seen.receive() }
        }
        checkNotNull(daemon.socket).close(1000, "drop")

        assertEquals("Queued from the phone", chat.takeNextRestored()?.text)
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        assertNull(chat.takeNextRestored(300)?.text)
        chat.close()
    }

    @Test
    fun aHandBackWhileTheChatFailedToReloadStillGivesBackThisPhonesSend() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val chat = ready(daemon)
        val phone = queue(daemon, chat, "Look at this")
        daemon.failing = setOf("daemon.load_session")
        chat.retry()
        chat.status.await { it is ChatStatus.Failed }

        daemon.notify("""{"type":"queued_message_handed_back","requestId":"$phone","text":"Look at this"}""")

        assertEquals("Look at this", chat.takeNextRestored()?.text)
        assertEquals(listOf(image), chat.draft.await { it.items.isNotEmpty() }.items)
        chat.close()
    }

    @Test
    fun aStopThatDrainsASendWithOnlyAPhotoBringsThePhotoBackAndNoText() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING)
        val chat = ready(daemon)
        val phone = queue(daemon, chat, "")
        daemon.beforeAnswer = { method ->
            if (method == "daemon.interrupt_session") daemon.notify(discarded(listOf(phone), listOf(phone to "")))
        }

        chat.stop()

        val restored = checkNotNull(chat.takeNextRestored())
        assertEquals("", restored.text)
        assertEquals(listOf(image), chat.draft.value.items)
        chat.state.await { it.queued.isEmpty() }
        assertNull(chat.takeNextRestored(300))
        chat.close()
    }
    private suspend fun ChatController.takeNextRestored(timeoutMs: Long = 5_000): RestoredDraft? =
        withTimeoutOrNull(timeoutMs) {
            restoredDrafts.first { it.isNotEmpty() }
            takeRestoredDraft()
        }

    private suspend fun ready(daemon: ScriptedDaemon): ChatController {
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        return chat
    }

    /** Sends [text] with [photo], by default behind the running turn, and returns the JSON-RPC id its send went out with. */
    private suspend fun queue(
        daemon: ScriptedDaemon,
        chat: ChatController,
        text: String,
        photo: Attachment.Image = image,
        shown: (SessionState) -> Boolean = { state -> state.queued.any { it.text == text } },
    ): String {
        val before = daemon.requestIds.count { it.first == "daemon.add_user_message" }
        assertTrue(chat.send(text, listOf(photo)))
        chat.state.await(shown)
        return withTimeout(5_000) {
            while (daemon.requestIds.count { it.first == "daemon.add_user_message" } == before) delay(10)
            daemon.requestIds.last { it.first == "daemon.add_user_message" }.second
        }
    }

    /** Collectors still see the machine while [value] already lacks it once [gone] is set. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class Vanishing(private val shown: StateFlow<Map<MachineId, ReadyStretch>>) : StateFlow<Map<MachineId, ReadyStretch>> by shown {
        @Volatile var gone = false
        override val value get() = if (gone) emptyMap() else shown.value
    }

    /** As in MachinesRepository, the same connection leaves the map while its socket is down and comes back. */
    private fun followed(stretch: ReadyStretch) = daemons.follow(chatScope, "box", stretch.connection)

    /** Collects [stretch]'s connection events into the returned channel and holds the flow at the [HOLD] event until [release]. */
    private fun holdEvents(stretch: ReadyStretch, release: CompletableDeferred<Unit>): Channel<SessionEvent> {
        val seen = Channel<SessionEvent>(Channel.UNLIMITED)
        chatScope.launch(start = CoroutineStart.UNDISPATCHED) {
            stretch.connection.events.collect {
                seen.send(it)
                if ((it as? SessionEvent.Unknown)?.type == "hold") release.await()
            }
        }
        return seen
    }

    @Test
    fun aStopRejectedBeforeSendingOnStretchDropDoesNotClaimALaterDesktopStop() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = WORKING + QUEUED_ELSEWHERE)
        val first = daemons.connect(daemon, sockets = 2)
        val connections = followed(first)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { state -> state.queued.any { it.requestId == "r-desk" } }

        // Hold DaemonConnection.lock so chat.stop() passes readyStretch(), adds requestId to interrupts,
        // and blocks at callOnStretch's synchronized(lock) right before mark registration.
        val connLock = dev.parthd.protocol.DaemonConnection::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(first.connection)!!
        @Suppress("UNCHECKED_CAST")
        val interruptsSet = ChatController::class.java.getDeclaredField("interrupts").apply { isAccessible = true }.get(chat) as MutableSet<String>
        val dispatch = dev.parthd.protocol.DaemonConnection::class.java
            .getDeclaredMethod("dispatch", dev.parthd.protocol.ConnectionInput::class.java)
            .apply { isAccessible = true }
        val lockHeld = CountDownLatch(1)
        val readyToDrop = CountDownLatch(1)
        val holder = Thread {
            synchronized(connLock) {
                lockHeld.countDown()
                if (readyToDrop.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    // Re-enter dispatch on this thread while still holding connLock, so currentStretch is
                    // cleared and socket 1 is closed strictly before callOnStretch acquires connLock.
                    dispatch.invoke(first.connection, dev.parthd.protocol.ConnectionInput.SocketFailed("drop-before-mark"))
                }
            }
        }.also { it.start() }
        try {
            assertTrue(lockHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            chat.stop()
            withTimeout(5_000) { while (interruptsSet.isEmpty()) delay(5) }
            // Give callOnStretch a moment to enter wait on connLock; even if it enters later, stretch is already ended.
            readyToDrop.countDown()
        } finally {
            readyToDrop.countDown()
            holder.join(5_000)
        }

        // Wait for reconnect on the same DaemonConnection and reload.
        val second = first.connection.readyStretch.await { it != null && it !== first }!!
        connections.await { it[MachineId("box")] === second }
        chat.status.await { it == ChatStatus.Ready }
        withTimeout(5_000) { while (interruptsSet.isNotEmpty()) delay(10) }

        // A later desktop Stop on the reconnected socket must NOT drain into the phone's composer.
        daemon.notify(discarded(listOf("r-desk"), listOf("r-desk" to "From desktop")))
        chat.state.await { state -> state.queued.none { it.requestId == "r-desk" } }
        assertNull(chat.takeNextRestored(300)?.text)
        assertTrue(daemon.calls.none { it.first == "daemon.interrupt_session" })
        chat.close()
    }

    private fun pendingRow(text: String): (SessionState) -> Boolean =
        { state -> state.items.any { it is TranscriptItem.UserMessage && it.pending && it.text == text } }

    private fun discarded(drained: List<String>, messages: List<Pair<String, String>>): String {
        val ids = drained.joinToString(",") { "\"$it\"" }
        val listed = messages.joinToString(",") { (id, text) -> """{"requestId":"$id","text":"$text"}""" }
        return """{"type":"queued_messages_discarded","drainedRequestIds":[$ids],"messages":[$listed],"text":"${messages.joinToString("\\n\\n") { it.second }}"}"""
    }

    private companion object {
        const val WORKING = ""","isAgentLoopInProgress":true,"workingState":"executing_tool""""
        const val IDLE = """{"type":"droid_working_state_changed","newState":"idle"}"""
        const val HOLD = """{"type":"hold"}"""
        const val FILLER = """{"type":"filler"}"""

        /** Desktop's message, and an end-of-loop one a Stop drains without handing back. */
        const val QUEUED_ELSEWHERE = ""","queuedMessages":[{"messageId":"d1","requestId":"r-desk","text":"From desktop"},""" +
            """{"messageId":"d2","requestId":"r-loop","text":"After the loop","queuePlacement":"end_of_loop"}]"""
    }
}
