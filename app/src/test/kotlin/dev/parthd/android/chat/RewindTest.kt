package dev.parthd.android.chat

import dev.parthd.android.SessionKey

import dev.parthd.android.MachineId

import dev.parthd.android.missions.MISSION_TAG
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.missions.ROLE_WORKER
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.groupProjects
import dev.parthd.android.sessions.mergeSessions
import dev.parthd.android.sessions.subagentKeys
import dev.parthd.android.sessions.withUnread
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.OpenedSession
import dev.parthd.protocol.SessionTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RewindTest {
    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        chatScope.cancel()
        daemons.close()
    }

    private fun daemon(
        vararg answers: Pair<String, String>,
        failing: Set<String> = emptySet(),
        loadExtra: String = "",
        errors: Map<String, String> = emptyMap(),
    ) = ScriptedDaemon(
        TWO_TURNS,
        loadExtra = loadExtra,
        failing = failing,
        errors = errors,
        answers = mapOf(REWIND to REWOUND, ARCHIVE to ARCHIVED) + answers,
    )

    private fun ready(daemon: ScriptedDaemon, onArchived: (String) -> Unit = {}): ChatController = runBlocking {
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope, onArchived = onArchived)
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.items.isNotEmpty() }
        chat
    }

    private fun ChatController.second() = state.value.items.filterIsInstance<TranscriptItem.UserMessage>().single { it.key == "u2" }

    @Test
    fun rewindAsksForTheMessageWithNoFilesUnderTheSessionTitleThenArchivesTheSourceWithoutForce() = runBlocking {
        val daemon = daemon()
        val archived = mutableListOf<String>()
        val chat = ready(daemon, onArchived = { archived += it })

        assertTrue(chat.rewind(chat.second()))
        assertEquals(Rewound("s-rewound", "Second question"), withTimeout(5_000) { chat.rewinds.first() })
        val rewind = daemon.calls.single { it.first == REWIND }.second
        assertEquals(SESSION, rewind.getValue("sessionId").jsonPrimitive.content)
        assertEquals("u2", rewind.getValue("messageId").jsonPrimitive.content)
        assertEquals(0, rewind.getValue("filesToRestore").jsonArray.size)
        assertEquals(0, rewind.getValue("filesToDelete").jsonArray.size)
        assertEquals("Fix the build", rewind.getValue("forkTitle").jsonPrimitive.content)
        val methods = daemon.calls.map { it.first }
        assertTrue(methods.indexOf(REWIND) < methods.indexOf(ARCHIVE))
        val archive = daemon.calls.single { it.first == ARCHIVE }.second
        assertEquals(SESSION, archive.getValue("sessionId").jsonPrimitive.content)
        assertNull(archive["force"])
        assertEquals(listOf("2026-10-30T12:00:00Z"), archived)
        assertEquals(Rewind.Idle, chat.rewind.value)
    }

    @Test
    fun anUntitledSessionRewindsIntoUntitled() = runBlocking {
        val daemon = daemon(
            "daemon.load_session" to """{"session":{"messages":$TWO_TURNS},"settings":{"modelId":"m1","reasoningEffort":"high"}}""",
        )
        val chat = ready(daemon)

        assertTrue(chat.rewind(chat.second()))
        withTimeout(5_000) { chat.rewinds.first() }
        assertEquals("Untitled", daemon.calls.single { it.first == REWIND }.second.getValue("forkTitle").jsonPrimitive.content)
    }

    @Test
    fun aRefusedRewindKeepsTheSessionAndSaysWhy() = runBlocking {
        val daemon = daemon(failing = setOf(REWIND))
        val chat = ready(daemon)

        assertTrue(chat.rewind(chat.second()))
        assertEquals(Rewind.Failed("daemon.execute_rewind refused"), chat.rewind.await { it is Rewind.Failed })
        assertNull(withTimeoutOrNull(300) { chat.rewinds.first() })
        assertTrue(daemon.calls.none { it.first == ARCHIVE })
        assertTrue(chat.state.value.items.none { it is TranscriptItem.Error })

        chat.dismissRewindFailure()
        assertEquals(Rewind.Idle, chat.rewind.value)
    }

    @Test
    fun aRefusedArchiveStillOpensTheNewSession() = runBlocking {
        val daemon = daemon(failing = setOf(ARCHIVE))
        val archived = mutableListOf<String>()
        val chat = ready(daemon, onArchived = { archived += it })

        assertTrue(chat.rewind(chat.second()))
        assertEquals("s-rewound", withTimeout(5_000) { chat.rewinds.first() }.sessionId)
        assertTrue(archived.isEmpty())
        assertEquals(Rewind.Idle, chat.rewind.value)
    }

    @Test
    fun rewindWaitsForAnIdleLoadedSessionAndASentMessage() = runBlocking {
        val busy = daemon(loadExtra = ""","isAgentLoopInProgress":true,"workingState":"executing_tool"""")
        val working = ready(busy)
        assertFalse(working.rewind(working.second()))

        val offline = ChatController("box", SESSION, MutableStateFlow(emptyMap()), syntheticCredentials, broker, chatScope)
        assertFalse(offline.rewind(TranscriptItem.UserMessage("u2", "Second question")))

        val idle = daemon()
        val chat = ready(idle)
        assertFalse(chat.rewind(TranscriptItem.UserMessage("u9", "Not echoed yet", pending = true)))
        delay(200)
        assertTrue((busy.calls + idle.calls).none { it.first == REWIND })
    }

    @Test
    fun aSecondTapWhileTheFirstRunsSendsNothing() = runBlocking {
        val held = CountDownLatch(1)
        val daemon = daemon().apply { deferUntil = { method, _ -> held.takeIf { method == REWIND } } }
        val chat = ready(daemon)

        assertTrue(chat.rewind(chat.second()))
        assertEquals(Rewind.Running, chat.rewind.await { it == Rewind.Running })
        assertFalse(chat.rewind(chat.second()))
        held.countDown()
        withTimeout(5_000) { chat.rewinds.first() }
        assertEquals(1, daemon.calls.count { it.first == REWIND })
    }

    @Test
    fun aRewindRetriedAfterAFailureGoesOut() = runBlocking {
        val daemon = daemon(failing = setOf(REWIND))
        val chat = ready(daemon)
        assertTrue(chat.rewind(chat.second()))
        chat.rewind.await { it is Rewind.Failed }

        daemon.failing = emptySet()
        assertTrue(chat.rewind(chat.second()))
        assertEquals("s-rewound", withTimeout(5_000) { chat.rewinds.first() }.sessionId)
    }

    @Test
    fun theRewoundSessionOpensWithTheMessageInItsComposerAndTheSourceCloses() = runBlocking {
        val daemon = daemon()
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val chats = ChatSessions(chatScope, connections, syntheticCredentials, broker)
        val source = chats.open("box", SESSION)

        chats.rewound("box", SESSION, Rewound("s-rewound", "Second question"))
        assertTrue(chats.open("box", SESSION) !== source)
        assertEquals("Second question", withTimeout(5_000) { chats.open("box", "s-rewound").restoredDrafts.first { it.isNotEmpty() }.first().text })
    }

    @Test
    fun prefillHandsTheTextToTheComposer() = runBlocking {
        val chat = ChatController("box", SESSION, MutableStateFlow(emptyMap()), syntheticCredentials, broker, chatScope)
        chat.prefill("Second question")
        assertEquals("Second question", withTimeout(5_000) { chat.restoredDrafts.first { it.isNotEmpty() }.first().text })
    }

    @Test
    fun thePreviewCollapsesWhitespaceAndCutsAt160Characters() {
        assertEquals("Fix the build and run the tests", rewindPreview("  Fix the build\n\n  and\trun the tests  "))
        val long = "word ".repeat(40)
        val preview = rewindPreview(long)
        assertEquals(161, preview.length)
        assertEquals("word ".repeat(32).take(160) + "\u2026", preview)
        assertEquals("x".repeat(160), rewindPreview("x".repeat(160)))
    }

    @Test
    fun thePreviewCutNeverSplitsACharacter() {
        val preview = rewindPreview("x".repeat(159) + "\uD83D\uDE00 and more")
        assertEquals("x".repeat(159) + "\u2026", preview)
        assertEquals("x".repeat(158) + "\uD83D\uDE00\u2026", rewindPreview("x".repeat(158) + "\uD83D\uDE00 and more"))
    }

    @Test
    fun aRewindWaitsForAnInPlaceCompaction() = runBlocking {
        val daemon = daemon("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}""")
        val answering = CountDownLatch(1)
        daemon.beforeAnswer = { method -> if (method == "daemon.compact_session") answering.await(5, TimeUnit.SECONDS) }
        val chat = ready(daemon)

        assertEquals(Submitted.Sent, chat.submit("/compress"))
        chat.compaction.await { it == Compaction.Running }
        assertFalse(chat.rewind(chat.second()))
        answering.countDown()
        chat.compaction.await { it is Compaction.Done }
        assertTrue(daemon.calls.none { it.first == REWIND })
        assertEquals(Rewind.Idle, chat.rewind.value)
    }

    @Test
    fun aTurnThatStartsDuringTheRewindKeepsTheSourceAndStillOpensTheNewSession() = runBlocking {
        val held = CountDownLatch(1)
        val daemon = daemon(errors = mapOf(ARCHIVE to STILL_WORKING)).apply { deferUntil = { method, _ -> held.takeIf { method == REWIND } } }
        val archived = mutableListOf<String>()
        val chat = ready(daemon, onArchived = { archived += it })

        assertTrue(chat.rewind(chat.second()))
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        held.countDown()
        assertEquals(Rewound("s-rewound", "Second question"), withTimeout(5_000) { chat.rewinds.first() })
        assertNull(daemon.calls.single { it.first == ARCHIVE }.second["force"])
        assertTrue(archived.isEmpty())
        assertEquals(Rewind.Idle, chat.rewind.value)
    }

    @Test
    fun aPlainArchiveTheDaemonRefusesKeepsTheSourceListedAndStillOpensTheNewSession() = runBlocking {
        // A turn from another client the phone has not heard of yet: only the daemon knows the source is busy.
        val daemon = daemon(errors = mapOf(ARCHIVE to STILL_WORKING))
        val archived = mutableListOf<String>()
        val chat = ready(daemon, onArchived = { archived += it })

        assertTrue(chat.rewind(chat.second()))
        assertEquals(Rewound("s-rewound", "Second question"), withTimeout(5_000) { chat.rewinds.first() })
        val archive = daemon.calls.single { it.first == ARCHIVE }.second
        assertEquals(SESSION, archive.getValue("sessionId").jsonPrimitive.content)
        assertNull(archive["force"])
        assertTrue(archived.isEmpty())
        assertEquals(Rewind.Idle, chat.rewind.value)
        assertTrue(chat.state.value.items.none { it is TranscriptItem.Error })
    }

    @Test
    fun aTurnThatStartsWhileTheConnectionIsDownAfterTheRewindIsNeverForceArchived() = runBlocking {
        // The chat runs on one thread, held from the rewind answer until the phone has authenticated again,
        // so the archive goes out after the drop instead of failing on the closing socket.
        val chatThread = Executors.newSingleThreadExecutor()
        val heldScope = CoroutineScope(SupervisorJob() + chatThread.asCoroutineDispatcher())
        val reconnected = CountDownLatch(1)
        try {
            val dropped = AtomicBoolean(false)
            val archiveAsked = CountDownLatch(1)
            val daemon = daemon()
            val connection = daemons.connect(daemon, sockets = 2)
            val firstSocket = checkNotNull(daemon.socket)
            val archivedOnFirstSocket = AtomicBoolean(false)
            // As in MachinesRepository, the connection leaves the map while its socket is down and comes back.
            val connections = MutableStateFlow(mapOf(MachineId("box") to connection))
            daemon.beforeAnswer = { method -> if (method == REWIND && !dropped.get()) chatThread.execute { reconnected.await() } }
            daemon.afterAnswer = { method ->
                if (method == REWIND && dropped.compareAndSet(false, true)) {
                    // A desktop turn starts on the source while the phone is away.
                    daemon.errors = mapOf(ARCHIVE to STILL_WORKING)
                    connections.value = emptyMap()
                    firstSocket.close(1001, null)
                }
            }
            // The reload answers only after the archive is in, so the working state it brings cannot decide the archive.
            daemon.deferUntil = { method, _ ->
                if (method == ARCHIVE) {
                    archivedOnFirstSocket.set(daemon.socket === firstSocket)
                    archiveAsked.countDown()
                }
                archiveAsked.takeIf { method == LOAD && dropped.get() }
            }
            daemon.answerFor = { method, _ -> WORKING_LOAD.takeIf { method == LOAD && dropped.get() } }
            val archived = mutableListOf<String>()
            val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, heldScope, onArchived = { archived += it })
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.items.isNotEmpty() }

            assertTrue(chat.rewind(chat.second()))
            withTimeout(10_000) { while (daemon.socket === firstSocket) delay(10) }
            reconnected.countDown()
            chat.status.await { it == ChatStatus.Connecting }
            val nextStretch = connection.connection.readyStretch.await { it != null && it !== connection }!!
            connections.value = mapOf(MachineId("box") to nextStretch)

            assertEquals(Rewound("s-rewound", "Second question"), withTimeout(10_000) { chat.rewinds.first() })
            chat.state.await { it.working }
            val archives = daemon.calls.filter { it.first == ARCHIVE }.map { it.second }
            assertEquals("one archive without force: $archives", listOf<String?>(null), archives.map { it["force"]?.jsonPrimitive?.content })
            assertFalse("the archive went out on the socket the daemon closed", archivedOnFirstSocket.get())
            assertTrue(archived.isEmpty())
            assertEquals(Rewind.Idle, chat.rewind.value)
        } finally {
            reconnected.countDown()
            heldScope.cancel()
            chatThread.shutdownNow()
        }
    }

    @Test
    fun aCompactionThatStartsDuringTheRewindKeepsTheSource() = runBlocking<Unit> {
        val held = CountDownLatch(1)
        val compacting = CountDownLatch(1)
        val daemon = daemon("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}""").apply {
            deferUntil = { method, _ ->
                when (method) {
                    REWIND -> held
                    "daemon.compact_session" -> compacting
                    else -> null
                }
            }
        }
        val chat = ready(daemon)

        assertTrue(chat.rewind(chat.second()))
        assertEquals(Submitted.Sent, chat.submit("/compress"))
        chat.compaction.await { it == Compaction.Running }
        held.countDown()
        assertEquals("s-rewound", withTimeout(5_000) { chat.rewinds.first() }.sessionId)
        assertTrue(daemon.calls.none { it.first == ARCHIVE })
        compacting.countDown()
        chat.compaction.await { it is Compaction.Done }
    }

    @Test
    fun aCancelledRewindResetsRunningToIdle() = runBlocking {
        val held = CountDownLatch(1)
        val daemon = daemon().apply { deferUntil = { method, _ -> held.takeIf { method == REWIND } } }
        val dedicatedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
            val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, dedicatedScope)
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.items.isNotEmpty() }

            assertTrue(chat.rewind(chat.second()))
            assertEquals(Rewind.Running, chat.rewind.value)
            dedicatedScope.cancel()
            held.countDown()
            dedicatedScope.coroutineContext.job.join()
            assertEquals(Rewind.Idle, chat.rewind.value)
        } finally {
            held.countDown()
            dedicatedScope.cancel()
        }
    }

    @Test
    fun aSubagentsSessionOffersNoRewind() {
        val keys = subagentKeys(
            MachineId("box"),
            listOf(
                AvailableSession(sessionId = "child", updatedAt = 1, callingSessionId = "parent"),
                AvailableSession(sessionId = "plain", updatedAt = 1),
            ),
            listOf(OpenedSession(sessionId = "live child", updatedAt = 2, workingState = "executing_tool", callingSessionId = "parent")),
        )
        assertEquals(setOf(SessionKey(MachineId("box"), "child"), SessionKey(MachineId("box"), "live child")), keys)
        assertFalse(rewindOffered(listed = null, subagent = true))
        assertTrue(rewindOffered(listed = null, subagent = false))
    }

    @Test
    fun rewindWaitsForTheListsToShowAPlainSession() {
        val key = SessionKey(MachineId("box"), SESSION)
        fun loaded(available: List<AvailableSession>, opened: List<OpenedSession> = emptyList()) =
            SessionsState.Loaded(groupProjects(mergeSessions(MachineId("box"), available, opened), emptyMap()), subagentKeys(MachineId("box"), available, opened))
        val plain = loaded(listOf(AvailableSession(sessionId = SESSION, updatedAt = 1)))

        assertEquals(RewindGate.Unknown, rewindGate(SessionsState.NoMachine, key))
        assertEquals(RewindGate.Unknown, rewindGate(SessionsState.Loading, key))
        assertEquals(RewindGate.On, rewindGate(plain, key))
        assertEquals(RewindGate.On, rewindGate(loaded(emptyList(), listOf(OpenedSession(sessionId = SESSION, updatedAt = 2, workingState = "idle"))), key))
        assertEquals(RewindGate.Off, rewindGate(loaded(listOf(AvailableSession(sessionId = SESSION, updatedAt = 1, callingSessionId = "parent"))), key))
        assertEquals(
            RewindGate.Off,
            rewindGate(loaded(emptyList(), listOf(OpenedSession(sessionId = SESSION, updatedAt = 2, workingState = "idle", callingSessionId = "parent"))), key),
        )
        assertEquals(RewindGate.Off, rewindGate(loaded(listOf(AvailableSession(sessionId = SESSION, updatedAt = 1, decompSessionType = ROLE_WORKER))), key))
    }

    @Test
    fun aSessionTheListsLeaveOutRewindsOnceItsLoadShowsAPlainSession() {
        val key = SessionKey(MachineId("box"), SESSION)
        val others = SessionsState.Loaded(groupProjects(mergeSessions(MachineId("box"), listOf(AvailableSession(sessionId = "other", updatedAt = 1)), emptyList()), emptyMap()))
        assertEquals(RewindGate.On, rewindGate(others, key))
        assertTrue(rewindable(ready(daemon()).state.value))
    }

    @Test
    fun aSessionWhoseLoadNamesItsCallerOrItsMissionTypeOffersNoRewind() {
        assertFalse(rewindable(ready(daemon(loadExtra = ""","callingSessionId":"parent"""")).state.value))
        assertFalse(rewindable(ready(daemon(loadExtra = ""","decompSessionType":"worker"""")).state.value))
        assertFalse(rewindable(ready(daemon(loadExtra = ""","decompSessionType":"orchestrator"""")).state.value))
    }

    @Test
    fun aPlainSessionOpenedOverAMissionStillRewinds() {
        val key = SessionKey(MachineId("box"), SESSION)
        val plain = SessionsState.Loaded(groupProjects(mergeSessions(MachineId("box"), listOf(AvailableSession(sessionId = SESSION, updatedAt = 1)), emptyList()), emptyMap()))
        assertEquals(RewindGate.On, rewindGate(plain, key))
        assertEquals(RewindGate.Unknown, rewindGate(SessionsState.Loading, key))
    }

    @Test
    fun aSubagentStaysKnownWhileAnotherSessionIsUnread() {
        val loaded = SessionsState.Loaded(emptyList(), subagents = setOf(SessionKey(MachineId("box"), "child")))
        val shown = loaded.withUnread(setOf(SessionKey(MachineId("box"), "other")), viewing = null) as SessionsState.Loaded
        assertEquals(setOf(SessionKey(MachineId("box"), "child")), shown.subagents)
    }

    @Test
    fun aSessionTheListMarksAsAMissionsOffersNoRewind() {
        fun tag(role: String) = SessionTag(MISSION_TAG, mapOf("role" to role, "missionId" to "m"))
        val listed = mergeSessions(
            MachineId("box"),
            listOf(
                AvailableSession(sessionId = "worker", updatedAt = 1, tags = listOf(tag(ROLE_WORKER))),
                AvailableSession(sessionId = "orchestrator", updatedAt = 1, tags = listOf(tag(ROLE_ORCHESTRATOR))),
                AvailableSession(sessionId = "typed", updatedAt = 1, decompSessionType = ROLE_WORKER),
                AvailableSession(sessionId = "plain", updatedAt = 1),
            ),
            listOf(OpenedSession(sessionId = "live worker", updatedAt = 2, workingState = "idle", tags = listOf(tag(ROLE_WORKER)))),
        ).associateBy { it.id }
        assertFalse(rewindOffered(listed["worker"]))
        assertFalse(rewindOffered(listed["orchestrator"]))
        assertFalse(rewindOffered(listed["typed"]))
        assertFalse(rewindOffered(listed["live worker"]))
        assertTrue(rewindOffered(listed["plain"]))
        assertTrue(rewindOffered(null))
    }

    private companion object {
        const val REWIND = "daemon.execute_rewind"
        const val ARCHIVE = "daemon.archive_session"
        const val LOAD = "daemon.load_session"

        /** droid 1.1.0's answer to a plain archive_session on a session whose turn runs (measured). */
        const val STILL_WORKING = """{"code":-32006,"message":"Session is still working","data":{"sessionId":"$SESSION","value":"thinking"}}"""
        const val REWOUND = """{"newSessionId":"s-rewound","restoredCount":0,"deletedCount":0,"failedRestoreCount":0,"failedDeleteCount":0}"""
        const val ARCHIVED = """{"success":true,"archivedAt":"2026-10-30T12:00:00Z"}"""
        const val TWO_TURNS = """[{"id":"u1","role":"user","content":[{"type":"text","text":"First question"}]},
            {"id":"a1","role":"assistant","content":[{"type":"text","text":"First answer"}]},
            {"id":"u2","role":"user","content":[{"type":"text","text":"Second question"}]},
            {"id":"a2","role":"assistant","content":[{"type":"text","text":"Second answer"}]}]"""
        const val WORKING_LOAD = """{"session":{"messages":$TWO_TURNS,"title":"Fix the build"},"settings":{"modelId":"m1","reasoningEffort":"high"},""" +
            """"isAgentLoopInProgress":true,"workingState":"executing_tool"}"""
    }
}
