package dev.parthd.android.chat

import dev.parthd.android.MachineId
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.Screen
import dev.parthd.android.SessionKey
import dev.parthd.android.reconcileArchivedSessions
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.SessionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.hours

class ChatSessionsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
    private var turns = 0
    private val sessions = ChatSessions(scope, connections, syntheticCredentials, broker, onTurnStarted = { turns++ })

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun ScriptedDaemon.initializeCalls() = calls.filter { it.first == "daemon.initialize_session" }.map { it.second }

    private suspend fun created() = checkNotNull(sessions.created.await { it != null })

    private suspend fun failure() = (sessions.turns.await { turns -> turns.lastOrNull()?.phase is FirstTurnPhase.Failed }.last().phase as FirstTurnPhase.Failed).reason

    @Test
    fun theFolderIsTrimmedAndTheNewSessionIsCreated() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "  /home/me/project \n", firstMessage = PROMPT)
        val created = created()
        val params = daemon.initializeCalls().single()
        assertEquals("/home/me/project", params.getValue("cwd").jsonPrimitive.content)
        assertEquals(SessionKey(MachineId("box"), params.getValue("sessionId").jsonPrimitive.content), created)
    }

    @Test
    fun aBlankFolderFailsAtOnceWithoutACall() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "   ", firstMessage = PROMPT)
        assertEquals(FirstTurnPhase.Failed("Choose a folder for the session."), sessions.turns.value.single().phase)
        delay(200)
        assertEquals(emptyList<Any>(), daemon.initializeCalls())
    }

    @Test
    fun eachCreateIsItsOwnTryUnderItsOwnSessionId() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "/a", firstMessage = "First")
        sessions.create("box", "/b", firstMessage = "Second")
        daemon.awaitCalls("daemon.add_user_message", 2)
        assertEquals(listOf("/a", "/b"), daemon.initializeCalls().map { it.getValue("cwd").jsonPrimitive.content }.sorted())
        assertEquals(2, daemon.initializeCalls().map { it.getValue("sessionId").jsonPrimitive.content }.toSet().size)
    }

    @Test
    fun aStartThatAnswersAfterASignOutLeavesNothingForTheNextAccount() = runBlocking {
        val answer = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.beforeAnswer = { method -> if (method == "daemon.initialize_session") answer.await(5, TimeUnit.SECONDS) }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        sessions.create("box", "/a", firstMessage = PROMPT)
        delay(200)
        sessions.close(purge = true)
        delay(200)
        answer.countDown()
        delay(300)
        assertEquals(null, sessions.created.value)
        assertEquals(emptyList<FirstTurn>(), sessions.turns.value)
    }

    @Test
    fun aDaemonFailureKeepsTheMessageAsFailedUntilRetried() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.initialize_session"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "/a", firstMessage = PROMPT)
        assertEquals("daemon.initialize_session refused", failure())
        val failedAttempt = sessions.turns.value.single().attempt

        daemon.failing = emptySet()
        sessions.create("box", "/a", firstMessage = "$PROMPT\n\nAlso check the logout", retiringAttempt = failedAttempt)
        created()
        daemon.awaitCalls("daemon.add_user_message", 1)
        sessions.turns.await { it.isEmpty() }
        assertEquals(2, daemon.initializeCalls().size)
    }

    @Test
    fun aFolderThatIsNotOnTheMachineSaysSo() = runBlocking {
        val daemon = ScriptedDaemon("[]", errors = mapOf("daemon.initialize_session" to """{"code":-32602,"message":"Directory not found"}"""))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", " /home/me/gone ", firstMessage = PROMPT)
        assertEquals("/home/me/gone is not on this machine. Choose another folder.", failure())
    }

    @Test
    fun thePickedSettingsGoToInitializeSession() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.loadDefaults(MachineId("box"))
        val defaults = sessions.defaults.await { MachineId("box") in it }.getValue(MachineId("box"))
        assertEquals("m1", defaults.settings.modelId)
        assertEquals(listOf("m1", "m3"), defaults.models.map { it.id })

        sessions.create("box", "/a", defaults.settings.copy(modelId = "m3", reasoningEffort = "low", interactionMode = MODE_SPEC, autonomyLevel = "off"), PROMPT)
        created()
        val params = daemon.initializeCalls().single()
        assertEquals(
            mapOf("modelId" to "m3", "reasoningEffort" to "low", "interactionMode" to "spec", "autonomyLevel" to "off"),
            listOf("modelId", "reasoningEffort", "interactionMode", "autonomyLevel").associateWith { params.getValue(it).jsonPrimitive.content },
        )
    }

    @Test
    fun anEmptyEffortIsLeftOutOfInitializeSession() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "/a", SessionSettings("m1", "", interactionMode = MODE_NORMAL, autonomyLevel = "high"), PROMPT)
        created()
        val params = daemon.initializeCalls().single()
        assertEquals("m1", params.getValue("modelId").jsonPrimitive.content)
        assertFalse(params.containsKey("reasoningEffort"))
    }

    private suspend fun ScriptedDaemon.awaitCalls(method: String, count: Int) = withTimeout(5_000) {
        while (calls.count { it.first == method } < count) delay(10)
    }

    @Test
    fun theFirstMessageGoesToTheNewSessionOnceItLoadsUnderItsTrysId() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "/a", firstMessage = PROMPT)
        val attempt = sessions.turns.value.single().attempt
        val created = created()
        daemon.awaitCalls("daemon.add_user_message", 1)
        val sent = daemon.calls.single { it.first == "daemon.add_user_message" }.second
        assertEquals(created.sessionId, sent.getValue("sessionId").jsonPrimitive.content)
        assertEquals(PROMPT, sent.getValue("text").jsonPrimitive.content)
        assertEquals(attempt, sent.getValue("messageId").jsonPrimitive.content)
        assertEquals("a message the daemon took leaves no record", emptyList<FirstTurn>(), sessions.turns.await { it.isEmpty() })
    }

    @Test
    fun backBeforeTheNewSessionLoadsStillSendsItsFirstMessageOnce() = runBlocking {
        val load = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.beforeAnswer = { method -> if (method == "daemon.load_session") load.await(5, TimeUnit.SECONDS) }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "/a", firstMessage = PROMPT)
        val created = created()
        val chat = sessions.open("box", created.sessionId)
        daemon.awaitCalls("daemon.load_session", 1)
        sessions.close("box", created.sessionId)
        load.countDown()

        daemon.awaitCalls("daemon.add_user_message", 1)
        delay(300)
        val sent = daemon.calls.filter { it.first == "daemon.add_user_message" }.map { it.second }
        assertEquals(listOf(PROMPT), sent.map { it.getValue("text").jsonPrimitive.content })
        assertEquals(listOf(created.sessionId), sent.map { it.getValue("sessionId").jsonPrimitive.content })
        assertNotSame("the chat closes once its first message is in", chat, sessions.open("box", created.sessionId))
    }

    @Test
    fun aFailedStartSendsNoFirstMessage() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.initialize_session"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "/a", firstMessage = PROMPT)
        failure()
        delay(300)
        assertEquals(0, daemon.calls.count { it.first == "daemon.add_user_message" })
    }

    @Test
    fun aFailedModelListIsNotCachedSoTheNextOpenRetries() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.list_models"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.loadDefaults(MachineId("box"))
        daemon.awaitCalls("daemon.list_models", 1)
        delay(200)
        assertFalse(MachineId("box") in sessions.defaults.value)

        daemon.failing = emptySet()
        sessions.loadDefaults(MachineId("box"))
        assertEquals(listOf("m1", "m3"), sessions.defaults.await { MachineId("box") in it }.getValue(MachineId("box")).models.map { it.id })
    }

    @Test
    fun eachOpenRefetchesTheDefaultsAndKeepsTheCachedOnesUntilTheyAnswer() = runBlocking<Unit> {
        val answer = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        sessions.loadDefaults(MachineId("box"))
        assertEquals("high", sessions.defaults.await { MachineId("box") in it }.getValue(MachineId("box")).settings.autonomyLevel)

        daemon.defaultSettings = """{"modelId":"m1","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"off"}"""
        daemon.beforeAnswer = { method -> if (method == "daemon.get_default_settings") answer.await(5, TimeUnit.SECONDS) }
        sessions.loadDefaults(MachineId("box"))
        daemon.awaitCalls("daemon.get_default_settings", 2)
        assertEquals("high", sessions.defaults.value.getValue(MachineId("box")).settings.autonomyLevel)
        answer.countDown()
        sessions.defaults.await { it[MachineId("box")]?.settings?.autonomyLevel == "off" }
    }

    @Test
    fun aSendCountsAsATurnStartedBeforeItGoesOut() = runBlocking {
        connections.value = mapOf(MachineId("box") to daemons.connect(ScriptedDaemon("[]")))
        val chat = sessions.open("box", SESSION)
        chat.status.await { it == ChatStatus.Ready }

        assertFalse(chat.send("   "))
        assertEquals(0, turns)
        assertTrue(chat.send("Fix it"))
        assertEquals(1, turns)
    }

    @Test
    fun aBackgroundChatClosesOnReleaseUnlessTheScreenOpenedIt() {
        val unclaimed = sessions.openInBackground("box", "a")
        sessions.release("box", "a")
        assertNotSame(unclaimed, sessions.open("box", "a"))

        val claimed = sessions.openInBackground("box", "b")
        assertSame(claimed, sessions.open("box", "b"))
        sessions.release("box", "b")
        assertSame(claimed, sessions.open("box", "b"))

        val onScreen = sessions.open("box", "c")
        assertSame(onScreen, sessions.openInBackground("box", "c"))
        sessions.release("box", "c")
        assertSame(onScreen, sessions.open("box", "c"))
    }

    @Test
    fun signingOutForgetsEveryMachinesDefaults() = runBlocking<Unit> {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        sessions.loadDefaults(MachineId("box"))
        sessions.defaults.await { MachineId("box") in it }

        connections.value = emptyMap()
        sessions.defaults.await { it.isEmpty() }
    }

    @Test
    fun aRenameOrArchiveThatSucceedsIsReportedWithItsMachineAndSession() = runBlocking {
        val renamed = ConcurrentLinkedQueue<Pair<SessionKey, String>>()
        val archived = ConcurrentLinkedQueue<Pair<SessionKey, String>>()
        val reporting = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            onRenamed = { key, title -> renamed += key to title },
            onArchived = { key, archivedAt -> archived += key to archivedAt },
        )
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.rename_session" to """{"success":true}""",
                "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
            ),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val chat = reporting.open("box", SESSION)
        chat.status.await { it == ChatStatus.Ready }

        chat.rename("New title")
        chat.archive()
        withTimeout(5_000) { while (renamed.isEmpty() || archived.isEmpty()) delay(10) }
        assertEquals(listOf(SessionKey(MachineId("box"), SESSION) to "New title"), renamed.toList())
        assertEquals(listOf(SessionKey(MachineId("box"), SESSION) to "2026-10-21T06:00:00Z"), archived.toList())
    }

    @Test
    fun aRefusedRenameOrArchiveIsNotReported() = runBlocking {
        val reports = ConcurrentLinkedQueue<String>()
        val reporting = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            onRenamed = { _, title -> reports += title },
            onArchived = { _, archivedAt -> reports += archivedAt },
        )
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.rename_session", "daemon.archive_session"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val chat = reporting.open("box", SESSION)
        chat.status.await { it == ChatStatus.Ready }

        chat.rename("New title")
        chat.archive()
        chat.state.await { state -> state.items.count { it is TranscriptItem.Error } == 2 }
        delay(200)
        assertEquals(emptyList<String>(), reports.toList())
    }

    @Test
    fun closingAChatReportsLeavingOnlyWhileItsTurnRuns() = runBlocking {
        val left = ConcurrentLinkedQueue<SessionKey>()
        val reporting = ChatSessions(scope, connections, syntheticCredentials, broker, onLeftWorking = { key -> left += key })
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        val idle = reporting.open("box", SESSION)
        idle.status.await { it == ChatStatus.Ready }
        reporting.close("box", SESSION)
        assertEquals(emptyList<SessionKey>(), left.toList())

        val running = reporting.open("box", SESSION)
        running.status.await { it == ChatStatus.Ready }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        running.state.await { it.working }
        reporting.close("box", SESSION)
        assertEquals(listOf(SessionKey(MachineId("box"), SESSION)), left.toList())
    }

    @Test
    fun releasingABackgroundChatWhileItsTurnRunsReportsNoLeaving() = runBlocking {
        val left = ConcurrentLinkedQueue<SessionKey>()
        val reporting = ChatSessions(scope, connections, syntheticCredentials, broker, onLeftWorking = { key -> left += key })
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        val background = reporting.openInBackground("box", SESSION)
        background.status.await { it == ChatStatus.Ready }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        background.state.await { it.working }
        reporting.release("box", SESSION)
        assertEquals(emptyList<SessionKey>(), left.toList())
        assertNotSame(background, reporting.open("box", SESSION))
    }

    @Test
    fun aForkShowsOnTheSessionListUnderItsChosenTitleWithoutWaitingForThePoll() = runBlocking {
        val forked = AtomicBoolean(false)
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, _ ->
            val fork = """{"sessionId":"s-fork","updatedAt":1700000200,"title":"[Fork] Fix the build","cwd":"/work/alpha"}"""
            val source = """{"sessionId":"$SESSION","updatedAt":1700000100,"title":"Fix the build","cwd":"/work/alpha"}"""
            when (method) {
                "daemon.fork_session" -> """{"newSessionId":"s-fork"}""".also { forked.set(true) }
                "daemon.list_available_sessions" -> """{"sessions":[${if (forked.get()) "$fork," else ""}$source],"hasMore":false}"""
                // The opened list carries no title (measured, droid 1.5.0 and 1.7.0).
                "daemon.list_opened_sessions" -> if (forked.get()) """{"sessions":[{"sessionId":"s-fork","updatedAt":1700000200,"workingState":"idle","cwd":"/work/alpha"}]}""" else """{"sessions":[]}"""
                else -> null
            }
        }
        val listScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        try {
            val list = SessionsRepository(listScope, connections, MutableStateFlow(mapOf(MachineId("box") to "Box")), openedInterval = 1.hours, availableInterval = 1.hours)
            val forking = ChatSessions(
                scope,
                connections,
                syntheticCredentials,
                broker,
                onForked = { key, title, cwd ->
                    list.markForked(key, title, cwd)
                    list.refresh()
                },
            )
            connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
            list.state.await { it is SessionsState.Loaded && it.groups.isNotEmpty() }
            val chat = forking.open("box", SESSION)
            chat.status.await { it == ChatStatus.Ready }

            chat.fork("[Fork] Fix the build")
            val shown = list.state.await { state -> state is SessionsState.Loaded && state.groups.any { g -> g.sessions.any { it.id == "s-fork" } } }
            assertEquals("[Fork] Fix the build", (shown as SessionsState.Loaded).groups.flatMap { it.sessions }.single { it.id == "s-fork" }.title)
        } finally {
            listScope.cancel()
        }
    }

    @Test
    fun partialSettingsOmitUnpickedModelIdOnInitialize() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.create("box", "/a", SessionSettings("", "", interactionMode = MODE_SPEC), firstMessage = PROMPT)
        created()
        val params = daemon.initializeCalls().single()
        assertEquals(MODE_SPEC, params.getValue("interactionMode").jsonPrimitive.content)
        assertNull(params["modelId"])
        assertNull(params["reasoningEffort"])
        assertNull(params["autonomyLevel"])
    }

    @Test
    fun archivedSessionsAndActionErrorsSurviveRotationAndReconcileMultipleTasks() = runBlocking {
        val archivedKey = SessionKey(MachineId("box"), "s-buried")
        val failedKey = SessionKey(MachineId("box"), "s-fail")
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, params ->
            when {
                method == "daemon.archive_session" && params["sessionId"]?.jsonPrimitive?.content == "s-buried" ->
                    """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}"""
                method == "daemon.archive_session" && params["sessionId"]?.jsonPrimitive?.content == "s-fail" ->
                    """{"success":false,"archivedAt":""}"""
                else -> null
            }
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.archiveSession(archivedKey)
        sessions.archiveSession(failedKey)
        sessions.awaitWorkIdle()

        assertTrue(archivedKey in sessions.archivedSessions.value)
        val error = sessions.actionErrors.value.single() as SessionActionError.Failed
        assertEquals(ChatController.FAILED_TO_ARCHIVE, error.message)
        assertFalse(sessions.acknowledgeActionError(error.id + 99))
        assertEquals(listOf(error), sessions.actionErrors.value)
        assertTrue(sessions.acknowledgeActionError(error.id))
        assertTrue(sessions.actionErrors.value.isEmpty())

        val closedOne = mutableListOf<String>()
        val routerOne = NavRouter(
            initial = NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), "s-buried", "Buried")), Screen.Settings)),
            closeChat = { m, s -> closedOne += "${m.value}:$s" },
        )
        val closedTwo = mutableListOf<String>()
        val routerTwo = NavRouter(
            initial = NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), "s-buried", "Buried")))),
            closeChat = { m, s -> closedTwo += "${m.value}:$s" },
        )

        reconcileArchivedSessions(sessions.archivedSessions.value, routerOne)
        reconcileArchivedSessions(sessions.archivedSessions.value, routerOne)
        reconcileArchivedSessions(sessions.archivedSessions.value, routerTwo)
        assertEquals(NavStack(listOf(Screen.Settings)), routerOne.stack)
        assertEquals(listOf("box:s-buried"), closedOne)
        assertEquals(NavStack(), routerTwo.stack)
        assertEquals(listOf("box:s-buried"), closedTwo)

        daemon.notifyEvent("daemon.session.archive_state_changed", """{"sessionId":"s-buried","archivedAt":null}""")
        withTimeout(5_000) { sessions.archivedSessions.first { archivedKey !in it } }

        sessions.close(purge = false)
        assertTrue(sessions.archivedSessions.value.isEmpty())
        assertTrue(sessions.actionErrors.value.isEmpty())
    }

    @Test
    fun controllerArchiveSurvivesClosingTheControllerAfterNavigation() = runBlocking {
        val archiveStarted = CountDownLatch(1)
        val releaseArchive = CountDownLatch(1)
        val reported = ConcurrentLinkedQueue<Pair<SessionKey, String>>()
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, _ ->
            if (method == "daemon.archive_session") {
                archiveStarted.countDown()
                releaseArchive.await(5, TimeUnit.SECONDS)
                """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}"""
            } else {
                null
            }
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val account = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            onArchived = { key, archivedAt -> reported += key to archivedAt },
        )
        val chat = account.open("box", SESSION)
        chat.status.await { it == ChatStatus.Ready }

        chat.archive()
        assertTrue("archive RPC must reach daemon", archiveStarted.await(5, TimeUnit.SECONDS))
        account.close("box", SESSION)
        releaseArchive.countDown()
        account.awaitWorkIdle()

        val key = SessionKey(MachineId("box"), SESSION)
        assertTrue(key in account.archivedSessions.value)
        assertEquals(listOf(key to "2026-10-21T06:00:00Z"), reported.toList())
        assertEquals(1, daemon.calls.count { it.first == "daemon.archive_session" })
    }

    @Test
    fun controllerArchiveFailureAfterNavigationSurfacesThroughActionError() = runBlocking {
        val archiveStarted = CountDownLatch(1)
        val releaseArchive = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, _ ->
            if (method == "daemon.archive_session") {
                archiveStarted.countDown()
                releaseArchive.await(5, TimeUnit.SECONDS)
                """{"success":false,"archivedAt":""}"""
            } else {
                null
            }
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val chat = sessions.open("box", SESSION)
        chat.status.await { it == ChatStatus.Ready }

        chat.archive()
        assertTrue(archiveStarted.await(5, TimeUnit.SECONDS))
        sessions.close("box", SESSION)
        releaseArchive.countDown()
        sessions.awaitWorkIdle()

        val error = sessions.actionErrors.value.single() as SessionActionError.Failed
        assertEquals(ChatController.FAILED_TO_ARCHIVE, error.message)
        assertTrue(sessions.archivedSessions.value.isEmpty())
    }

    @Test
    fun concurrentRenamesPerSessionSerializeAndFenceSupersededAttempts() = runBlocking {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, params ->
            when (method) {
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                "daemon.list_available_sessions" -> """{"sessions":[{"sessionId":"$SESSION","updatedAt":1700000100,"title":"Start","cwd":"/repo"}],"hasMore":false}"""
                "daemon.search_sessions" -> """{"query":"start","sessions":[{"sessionId":"$SESSION","title":"Start","updatedAt":1000,"hits":[{"docId":"d","kind":"message_text","messageRole":"user","snippets":["<mark>start</mark>"]}]}]}"""
                "daemon.rename_session" -> {
                    val requested = params.getValue("title").jsonPrimitive.content
                    if (requested == "First") {
                        firstStarted.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                    }
                    """{"success":true}"""
                }
                else -> null
            }
        }
        val listScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        try {
            connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
            val repo = SessionsRepository(listScope, connections, MutableStateFlow(emptyMap()), openedInterval = 1.hours, availableInterval = 1.hours)
            val search = SessionSearch(scope, connections)
            val synced = ChatSessions(
                scope,
                connections,
                syntheticCredentials,
                broker,
                onRenamed = { key, title ->
                    repo.markRenamed(key, title)
                    search.renamed(key, title)
                },
            )
            repo.state.await { (it as? SessionsState.Loaded)?.groups?.isNotEmpty() == true }
            search.search("start", setOf(MachineId("box")))
            search.state.await { (it as? SearchState.Results)?.matches?.isNotEmpty() == true }
            val chat = synced.open("box", SESSION)
            chat.status.await { it == ChatStatus.Ready }
            val key = SessionKey(MachineId("box"), SESSION)

            synced.renameSession(key, "First")
            assertTrue("First rename must reach daemon", firstStarted.await(5, TimeUnit.SECONDS))

            // Fire two newer renames while "First" is still blocked on the daemon.
            synced.renameSession(key, "Second")
            synced.renameSession(key, "Third")
            delay(100)
            assertEquals(listOf("First"), daemon.calls.filter { it.first == "daemon.rename_session" }.map { it.second.getValue("title").jsonPrimitive.content })

            releaseFirst.countDown()
            synced.awaitWorkIdle()

            // "Second" was superseded before sending; "First" ran strictly before "Third".
            assertEquals(
                listOf("First", "Third"),
                daemon.calls.filter { it.first == "daemon.rename_session" }.map { it.second.getValue("title").jsonPrimitive.content },
            )
            assertEquals("Third", chat.state.value.title)
            val listed = repo.state.await { (it as? SessionsState.Loaded)?.groups?.flatMap { g -> g.sessions }?.single()?.title == "Third" }
            assertEquals("Third", (listed as SessionsState.Loaded).groups.flatMap { it.sessions }.single().title)
            val matched = search.state.await { (it as? SearchState.Results)?.matches?.single()?.title == "Third" }
            assertEquals("Third", (matched as SearchState.Results).matches.single().title)

            // A failing in-flight rename superseded by a newer rename does not emit a stale failure event.
            val failStarted = CountDownLatch(1)
            val releaseFail = CountDownLatch(1)
            daemon.answerFor = { method, params ->
                if (method == "daemon.rename_session") {
                    val requested = params.getValue("title").jsonPrimitive.content
                    if (requested == "WillFail") {
                        failStarted.countDown()
                        releaseFail.await(5, TimeUnit.SECONDS)
                        """{"success":false}"""
                    } else {
                        """{"success":true}"""
                    }
                } else {
                    null
                }
            }
            synced.renameSession(key, "WillFail")
            assertTrue(failStarted.await(5, TimeUnit.SECONDS))
            synced.renameSession(key, "Fourth")
            releaseFail.countDown()
            synced.awaitWorkIdle()
            assertEquals("Fourth", chat.state.value.title)
            assertTrue("superseded failed rename must not emit stale failure", synced.actionErrors.value.isEmpty())
        } finally {
            listScope.cancel()
        }
    }

    @Test
    fun cancellingAQueuedNewerRenameDoesNotSuppressEarlierFailureAndCleansUpSequencerMap() = runBlocking {
        val sequencer = RenameSequencer()
        val key = SessionKey(MachineId("box"), "s-seq")
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        var firstSawCurrent = false

        val t1 = sequencer.nextTicket(key)
        val j1 = launch(Dispatchers.Default) {
            sequencer.run(t1, Unit) { isCurrent ->
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                firstSawCurrent = isCurrent()
            }
        }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

        val t2 = sequencer.nextTicket(key)
        val j2 = launch(Dispatchers.Default) {
            sequencer.run(t2, Unit) { _ -> error("cancelled ticket must not run") }
        }
        delay(50)
        j2.cancel()
        j2.join()

        releaseFirst.countDown()
        j1.join()

        assertTrue("cancelling queued newer rename must restore earlier ticket as current", firstSawCurrent)
        assertEquals("sequencer map must clean up after completion", 0, sequencer.trackedKeyCount())

        val stale = sequencer.nextTicket(key)
        val newer = sequencer.nextTicket(key)
        var staleRan = false
        val newerResult = sequencer.run(newer, "superseded") { "ran-newer" }
        val staleResult = sequencer.run(stale, "superseded") {
            staleRan = true
            "ran-stale"
        }
        assertEquals("ran-newer", newerResult)
        assertEquals("superseded", staleResult)
        assertFalse("older ticket must stay superseded after newer ticket runs first", staleRan)
        assertEquals("sequencer map must clean up after out-of-order completion", 0, sequencer.trackedKeyCount())

        val failStarted = CountDownLatch(1)
        val releaseFail = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, params ->
            if (method == "daemon.rename_session" && params["title"]?.jsonPrimitive?.content == "RowFail") {
                failStarted.countDown()
                releaseFail.await(5, TimeUnit.SECONDS)
                """{"success":false}"""
            } else {
                null
            }
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val chat = sessions.open("box", SESSION)
        chat.status.await { it == ChatStatus.Ready }
        val sessionKey = SessionKey(MachineId("box"), SESSION)

        sessions.renameSession(sessionKey, "RowFail")
        assertTrue(failStarted.await(5, TimeUnit.SECONDS))

        chat.rename("CancelledControllerRename")
        delay(50)
        sessions.close("box", SESSION)

        releaseFail.countDown()
        sessions.awaitWorkIdle()

        val error = sessions.actionErrors.value.single() as SessionActionError.Failed
        assertEquals(ChatController.FAILED_TO_RENAME, error.message)
    }

    @Test
    fun reconnectingWithFreshSnapshotClearsStaleArchiveTombstoneWithoutDroppingConcurrentLocalArchive() = runBlocking {
        val listScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val machineId = MachineId("box")
        val remoteUnarchived = SessionKey(machineId, "s-remote-unarchived")
        val concurrentLocal = SessionKey(machineId, "s-concurrent-local")
        val firstDaemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.list_opened_sessions" to """{"sessions":[]}""",
                "daemon.list_available_sessions" to """{"sessions":[{"sessionId":"s-remote-unarchived","updatedAt":1700000100,"title":"Remote","cwd":"/repo"},{"sessionId":"s-concurrent-local","updatedAt":1700000050,"title":"Local","cwd":"/repo"}],"hasMore":false}""",
                "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
            ),
        )
        try {
            val firstConn = daemons.connect(firstDaemon)
            connections.value = mapOf(machineId to firstConn)
            val repo = SessionsRepository(
                scope = listScope,
                connections = connections,
                machineNames = MutableStateFlow(mapOf(machineId to "Box")),
                openedInterval = 1.hours,
                availableInterval = 1.hours,
                beforeSnapshot = sessions::archiveRevision,
                onActiveSessions = sessions::reconcileActive,
            )
            repo.state.await { (it as? SessionsState.Loaded)?.groups?.flatMap { g -> g.sessions }?.size == 2 }

            sessions.archiveSession(remoteUnarchived)
            sessions.awaitWorkIdle()
            assertTrue(remoteUnarchived in sessions.archivedSessions.value)

            connections.value = emptyMap()
            firstConn.connection.close()

            val snapshotStarted = CountDownLatch(1)
            val releaseSnapshot = CountDownLatch(1)
            val reconnectedDaemon = ScriptedDaemon("[]")
            reconnectedDaemon.answerFor = { method, _ ->
                when (method) {
                    "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                    "daemon.list_available_sessions" -> {
                        snapshotStarted.countDown()
                        releaseSnapshot.await(5, TimeUnit.SECONDS)
                        """{"sessions":[{"sessionId":"s-remote-unarchived","updatedAt":1700000200,"title":"Remote","cwd":"/repo"},{"sessionId":"s-concurrent-local","updatedAt":1700000050,"title":"Local","cwd":"/repo"}],"hasMore":false}"""
                    }
                    "daemon.archive_session" -> """{"success":true,"archivedAt":"2026-10-21T07:00:00Z"}"""
                    else -> null
                }
            }
            connections.value = mapOf(machineId to daemons.connect(reconnectedDaemon))
            assertTrue("reconnect snapshot must begin", snapshotStarted.await(5, TimeUnit.SECONDS))

            sessions.archiveSession(concurrentLocal)
            sessions.awaitWorkIdle()
            assertTrue(concurrentLocal in sessions.archivedSessions.value)

            releaseSnapshot.countDown()
            withTimeout(5_000) { sessions.archivedSessions.first { remoteUnarchived !in it } }

            assertFalse("fresh snapshot must clear stale tombstone", remoteUnarchived in sessions.archivedSessions.value)
            assertTrue("stale in-flight snapshot must not clear newer local archive", concurrentLocal in sessions.archivedSessions.value)

            val router = NavRouter(
                initial = NavStack(listOf(Screen.Session(OpenSession(machineId, "s-remote-unarchived", "Remote")))),
            )
            reconcileArchivedSessions(sessions.archivedSessions.value, router)
            assertEquals("reopened unarchived session must stay open", 1, router.screens.size)
        } finally {
            listScope.cancel()
        }
    }

    @Test
    fun concurrentActionFailuresQueueInFifoOrderWithoutOverwriting() = runBlocking {
        val firstKey = SessionKey(MachineId("box"), "s-first")
        val secondKey = SessionKey(MachineId("box"), "s-second")
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, params ->
            when {
                method == "daemon.rename_session" && params["sessionId"]?.jsonPrimitive?.content == "s-first" -> {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    """{"success":false}"""
                }
                method == "daemon.archive_session" && params["sessionId"]?.jsonPrimitive?.content == "s-second" ->
                    """{"success":false,"archivedAt":""}"""
                else -> null
            }
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        sessions.renameSession(firstKey, "Bad rename")
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        releaseFirst.countDown()
        withTimeout(5_000) { sessions.actionErrors.first { it.size == 1 } }

        sessions.archiveSession(secondKey)
        sessions.awaitWorkIdle()

        val errors = sessions.actionErrors.value
        assertEquals("both unacknowledged failures must remain queued", 2, errors.size)
        val first = errors[0] as SessionActionError.Failed
        val second = errors[1] as SessionActionError.Failed
        assertEquals(ChatController.FAILED_TO_RENAME, first.message)
        assertEquals(ChatController.FAILED_TO_ARCHIVE, second.message)
        assertTrue(first.id < second.id)

        assertTrue(sessions.acknowledgeActionError(first.id))
        assertFalse(sessions.acknowledgeActionError(first.id))
        assertEquals(listOf(second), sessions.actionErrors.value)
        assertTrue(sessions.acknowledgeActionError(second.id))
        assertTrue(sessions.actionErrors.value.isEmpty())
    }

    private companion object {
        const val PROMPT = "Fix the login race"
    }
}
