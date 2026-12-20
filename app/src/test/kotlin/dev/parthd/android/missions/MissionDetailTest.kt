package dev.parthd.android.missions

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.MissionMemory
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionState
import dev.parthd.android.chat.await
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.missionSettingsTurn
import dev.parthd.android.chat.owedMissionSettings
import dev.parthd.android.chat.reduce
import dev.parthd.android.chat.sessionGone
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkerState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

class MissionDetailTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun snapshot(state: String, features: String = "[]", workers: String = "[]") =
        ""","mission":{"state":"$state","title":"Checkout","features":$features,"progressLog":[{"type":"mission_accepted","timestamp":"2025-06-01T10:00:00Z","title":"Checkout"}],"workerSessionIds":$workers}"""

    @Test
    fun eachMissionEventUpdatesTheSnapshot() {
        val start = SessionState(mission = MissionSnapshot(MissionState.Planning, title = NonBlankString("Checkout"), workerStates = mapOf("w1" to WorkerState("t0"))))
        val feature = MissionFeature("cart-api", status = "in_progress", milestone = NonBlankString("core"))
        val entry = MissionProgressEntry.MissionRunStarted("t1")

        val running = reduce(start, SessionEvent.MissionStateChanged(SESSION, MissionState.Running, updatedAt = "t1"))
        assertEquals(MissionState.Running, running.mission?.state)
        assertEquals("t1", running.mission?.updatedAt)
        assertEquals(MissionState.Running, reduce(running, SessionEvent.MissionStateChanged(SESSION, MissionState.Unknown)).mission?.state)
        val unknownLater = reduce(running, SessionEvent.MissionStateChanged(SESSION, MissionState.Unknown, updatedAt = "t2")).mission
        assertEquals(MissionState.Running, unknownLater?.state)
        assertEquals("t2", unknownLater?.updatedAt)

        val featured = reduce(running, SessionEvent.MissionFeaturesChanged(SESSION, listOf(feature)))
        assertEquals(listOf(feature), featured.mission?.features)

        val logged = reduce(featured, SessionEvent.MissionProgressChanged(SESSION, listOf(entry)))
        assertEquals(listOf<MissionProgressEntry>(entry), logged.mission?.progressLog)

        val started = reduce(reduce(logged, SessionEvent.MissionWorkerStarted(SESSION, "w1")), SessionEvent.MissionWorkerStarted(SESSION, "w1"))
        assertEquals(listOf("w1"), started.mission?.workerSessionIds)

        val done = reduce(started, SessionEvent.MissionWorkerCompleted(SESSION, "w1", exitCode = 0))
        assertEquals(WorkerState("t0", exitCode = 0), done.mission?.workerStates?.get("w1"))
        assertEquals(done, reduce(done, SessionEvent.MissionHeartbeat(SESSION, "t2")))
        assertEquals("Checkout", done.mission?.title?.value)
    }

    @Test
    fun aWorkerThatCompletesBeforeItWasSeenStartingIsAdded() {
        val start = SessionState(mission = MissionSnapshot(MissionState.Running, workerSessionIds = listOf("w1")))
        val done = reduce(start, SessionEvent.MissionWorkerCompleted(SESSION, "w9", exitCode = 1))
        assertEquals(listOf("w1", "w9"), done.mission?.workerSessionIds)
        assertEquals(WorkerState(startedAt = "", exitCode = 1), done.mission?.workerStates?.get("w9"))
    }

    @Test
    fun anEventBeforeAnySnapshotStartsOne() {
        val state = reduce(SessionState(), SessionEvent.MissionWorkerStarted(SESSION, "w9"))
        assertEquals(MissionSnapshot(MissionState.Unknown, workerSessionIds = listOf("w9")), state.mission)
    }

    @Test
    fun theSnapshotLoadsThenFollowsEventsAndAReconnectReloadsIt() = runBlocking {
        val first = ScriptedDaemon("[]", loadExtra = snapshot("planning"))
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(first)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)

        val loaded = chat.state.await { it.mission != null }.mission!!
        assertEquals(MissionState.Planning, loaded.state)
        assertEquals(listOf("Mission accepted"), loaded.progressLog.map { logLine(it, loaded, SESSION) })
        chat.status.await { it == ChatStatus.Ready }

        first.notify("""{"type":"mission_state_changed","state":"running"}""")
        first.notify("""{"type":"mission_features_changed","features":[{"id":"cart-api","status":"in_progress","milestone":"core"}]}""")
        first.notify("""{"type":"mission_worker_started","workerSessionId":"w1"}""")
        val live = chat.state.await { it.mission?.workerSessionIds == listOf("w1") }.mission!!
        assertEquals(MissionState.Running, live.state)
        assertEquals(listOf("cart-api"), live.features.map { it.id })

        // Offline for most of the run: the next connection's snapshot replaces what the events built.
        val second = ScriptedDaemon(
            "[]",
            loadExtra = snapshot("paused", features = """[{"id":"cart-api","status":"completed"},{"id":"ui","status":"pending"}]""", workers = """["w1","w2"]"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(second))
        val reloaded = chat.state.await { it.mission?.state == MissionState.Paused }.mission!!
        assertEquals(listOf("w1", "w2"), reloaded.workerSessionIds)
        assertEquals(listOf("completed", "pending"), reloaded.features.map { it.status })
        chat.close()
    }

    @Test
    fun eachResumeChecksTheMissionFolderAndOnlyGoesOutWhileItIsThere() = runBlocking {
        val gone = mapOf(VALIDATE to """{"isValid":false,"error":"Directory not found"}""")
        val daemon = ScriptedDaemon(
            "[]",
            loadExtra = ""","cwd":"/home/p","mission":{"state":"paused","workingDirectory":"/home/p/f1"}""",
            answers = gone,
        )
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        assertEquals("/home/p/f1", chat.missingFolder.await { it != null })
        chat.status.await { it == ChatStatus.Ready }
        val refusals = java.util.concurrent.LinkedBlockingQueue<String>()

        assertEquals(true, chat.resume(MISSION_RESUME_TEXT) { refusals += it })
        assertEquals("", withTimeout(5_000) { while (refusals.isEmpty()) delay(10); refusals.poll() })
        assertEquals(listOf("/home/p/f1", "/home/p/f1"), daemon.validated())

        daemon.answers = mapOf(VALIDATE to """{"isValid":true}""")
        assertEquals(true, chat.resume(MISSION_RESUME_TEXT) { refusals += it })
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        assertEquals(null, chat.missingFolder.value)
        assertEquals("[resume the mission]", daemon.calls.first { it.first == "daemon.add_user_message" }.second.string("text"))

        daemon.answers = gone
        assertEquals(true, chat.resume(MISSION_RESUME_TEXT) { refusals += it })
        assertEquals("", withTimeout(5_000) { while (refusals.isEmpty()) delay(10); refusals.poll() })
        assertEquals("/home/p/f1", chat.missingFolder.value)
        assertEquals(1, daemon.calls.count { it.first == "daemon.add_user_message" })
        assertEquals(4, daemon.validated().size)
        chat.close()
    }

    @Test
    fun resumeTakesTheHoldBeforeItChecksTheFolder() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            loadExtra = ""","cwd":"/home/p","mission":{"state":"paused","workingDirectory":"/home/p/f1"}""",
            answers = mapOf(VALIDATE to """{"isValid":true}"""),
        )
        // The folder checks already made when each hold was taken.
        val holds = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, onTurnStarted = { holds += daemon.validated().size })
        chat.status.await { it == ChatStatus.Ready }
        withTimeout(5_000) { while (daemon.validated().isEmpty()) delay(10) }
        delay(200)
        val checking = CountDownLatch(1)
        daemon.beforeAnswer = { method -> if (method == VALIDATE) checking.await(5, TimeUnit.SECONDS) }

        assertEquals(true, chat.resume(MISSION_RESUME_TEXT) {})
        assertEquals(listOf(1), holds.toList())
        checking.countDown()
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        chat.close()
    }

    @Test
    fun aMissionFolderTheMachineCannotReadDoesNotBlockResume() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            loadExtra = ""","cwd":"/home/p/f1"""" + snapshot("paused"),
            answers = mapOf(VALIDATE to """{"isValid":false,"error":"Permission denied"}"""),
        )
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        chat.status.await { it == ChatStatus.Ready }
        withTimeout(5_000) { while (daemon.validated().isEmpty()) delay(10) }
        delay(80)
        assertEquals(null, chat.missingFolder.value)
        assertEquals(true, chat.resume(MISSION_RESUME_TEXT) {})
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        chat.close()
    }

    @Test
    fun withoutAMissionFolderTheSessionFolderIsChecked() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            loadExtra = ""","cwd":"/home/p/f1","mission":{"state":"paused"}""",
            answers = mapOf(VALIDATE to """{"isValid":false,"error":"Directory not found"}"""),
        )
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)

        assertEquals("/home/p/f1", chat.missingFolder.await { it != null })
        chat.close()
    }

    @Test
    fun aFolderThatExistsOrCannotBeCheckedReportsNothingAndAPlainSessionIsNotChecked() = runBlocking {
        val mission = ""","cwd":"/home/p/f1"""" + snapshot("paused")
        val present = ScriptedDaemon("[]", loadExtra = mission, answers = mapOf(VALIDATE to """{"isValid":true}"""))
        val broken = ScriptedDaemon("[]", loadExtra = mission, errors = mapOf(VALIDATE to """{"code":-32601,"message":"Method not found"}"""))
        val plain = ScriptedDaemon("[]", loadExtra = ""","cwd":"/home/p/f1"""")
        val chats = listOf(present, broken, plain).map { daemon ->
            ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        }
        chats.forEach { it.status.await { status -> status == ChatStatus.Ready } }
        withTimeout(5_000) { while (present.validated().isEmpty() || broken.validated().isEmpty()) delay(10) }
        delay(80)

        assertEquals(listOf(null, null, null), chats.map { it.missingFolder.value })
        assertEquals(emptyList<String>(), plain.validated())

        assertEquals(true, chats[1].resume(MISSION_RESUME_TEXT) {})
        withTimeout(5_000) { while (broken.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        assertEquals(2, broken.validated().size)
        chats.forEach { it.close() }
    }

    private fun ScriptedDaemon.validated() = calls.filter { it.first == VALIDATE }.map { it.second.string("workingDirectory") }

    @Test
    fun pauseInterruptsTheOrchestratorAndResumeSendsDesktopsText() = runBlocking {
        val daemon = ScriptedDaemon("[]", loadExtra = snapshot("running"))
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        chat.status.await { it == ChatStatus.Ready }

        chat.stop()
        chat.send(MISSION_RESUME_TEXT)
        val calls = withTimeout(5_000) {
            while (daemon.calls.none { it.first == "daemon.add_user_message" } || daemon.calls.none { it.first == "daemon.interrupt_session" }) delay(10)
            daemon.calls.toList()
        }
        assertEquals(SESSION, calls.first { it.first == "daemon.interrupt_session" }.second.string("sessionId"))
        val resume = calls.first { it.first == "daemon.add_user_message" }.second
        assertEquals(SESSION, resume.string("sessionId"))
        assertEquals("[resume the mission]", resume.string("text"))
        chat.close()
    }

    @Test
    fun stopSendsKillWorkerSessionForTheOrchestratorAndTheRowsWorker() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), scope, readRetry = TEST_READ_RETRY)

        controls.stopWorker("w1")
        controls.stopWorker("w1")
        withTimeout(5_000) { while (daemon.calls.none { it.first == KILL }) delay(10) }
        delay(200)

        val kills = daemon.calls.filter { it.first == KILL }.map { it.second }
        assertEquals(1, kills.size)
        assertEquals(SESSION, kills.single().string("sessionId"))
        assertEquals("w1", kills.single().string("workerSessionId"))
        assertEquals(setOf(SessionKey(MachineId("box"), "w1")), controls.stopping.value)
        assertEquals(emptyMap<SessionKey, String>(), controls.stopFailures.value)
    }

    @Test
    fun anAcceptedStopWhoseWorkerKeepsRunningCanBeTriedAgain() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), scope, stopSettle = 50.milliseconds, readRetry = TEST_READ_RETRY)

        controls.stopWorker("w1")
        assertEquals(setOf(SessionKey(MachineId("box"), "w1")), controls.stopping.value)
        controls.stopping.await { it.isEmpty() }
        controls.stopWorker("w1")
        withTimeout(5_000) { while (daemon.calls.count { it.first == KILL } < 2) delay(10) }

        assertEquals(emptyMap<SessionKey, String>(), controls.stopFailures.value)
    }

    @Test
    fun aRefusedOrUnsentStopSaysWhyAndCanBeTriedAgain() = runBlocking {
        val daemon = ScriptedDaemon("[]", errors = mapOf(KILL to """{"code":-32603,"message":"Kill worker session request failed"}"""))
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)

        controls.stopWorker("w1")
        assertEquals(mapOf(SessionKey(MachineId("box"), "w1") to "Kill worker session request failed"), controls.stopFailures.await { it.isNotEmpty() })
        assertEquals(emptySet<SessionKey>(), controls.stopping.value)

        connections.value = emptyMap()
        controls.stopWorker("w1")
        assertEquals("The machine is not connected.", controls.stopFailures.await { it[SessionKey(MachineId("box"), "w1")] == "The machine is not connected." }[SessionKey(MachineId("box"), "w1")])
        assertEquals(1, daemon.calls.count { it.first == KILL })
    }

    @Test
    fun aCancelledStopClearsTheStoppingFlag() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).apply { cancel() }
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), cancelledScope, readRetry = TEST_READ_RETRY)

        controls.stopWorker("w1")
        assertEquals(emptySet<SessionKey>(), controls.stopping.value)
    }

    @Test
    fun settingsShowTheDefaultsUntilTheSessionsEchoArrives() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        val echoed = CompletableDeferred<Unit>()
        daemon.beforeAnswer = { method -> if (method == UPDATE) scope.launch { echoed.await(); daemon.notify(echo(SESSION_VALUES)) } }
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }

        assertEquals(MissionSettings(workerModel = NonBlankString("m1"), workerReasoningEffort = "high", skipScrutiny = true), controls.settings.await { it.settings != null }.settings)
        echoed.complete(Unit)
        val session = controls.settings.await { it.settings?.workerModel?.value == "m3" }.settings
        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "none", skipScrutiny = false), session)
        val read = daemon.calls.first { it.first == UPDATE }.second
        assertEquals(setOf("sessionId", "missionSettings"), read.keys)
        assertEquals(JsonObject(emptyMap()), read.getValue("missionSettings"))
        following.cancel()
    }

    @Test
    fun aChangeShowsAtOnceSendsOnlyItsFieldAndARefusalRestoresTheOldValue() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.echoOnRead(SESSION_VALUES)
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.fromSession }

        controls.change(MissionSettings(workerReasoningEffort = "low"))
        assertEquals("low", controls.settings.value.settings?.workerReasoningEffort)
        withTimeout(5_000) { while (daemon.calls.count { it.first == UPDATE } < 2) delay(10) }
        delay(200)
        assertEquals("low", controls.settings.value.settings?.workerReasoningEffort)

        daemon.errors = mapOf(UPDATE to """{"code":-32603,"message":"No active session found for ID"}""")
        controls.change(MissionSettings(skipScrutiny = true))
        assertEquals(true, controls.settings.value.settings?.skipScrutiny)
        val refused = controls.settings.await { it.refused != null }
        assertEquals("No active session found for ID", refused.refused)
        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "low", skipScrutiny = false), refused.settings)

        val sent = daemon.calls.filter { it.first == UPDATE }.map { it.second.getValue("missionSettings").jsonObject }
        assertEquals(listOf(emptySet(), setOf("workerReasoningEffort"), setOf("skipScrutiny")), sent.map { it.keys })
        following.cancel()
    }

    @Test
    fun noChangeGoesOutWhileOnlyTheDefaultsAreKnown() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        val echoed = CompletableDeferred<Unit>()
        daemon.beforeAnswer = { method -> if (method == UPDATE) scope.launch { echoed.await(); daemon.notify(echo(SESSION_VALUES)) } }
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        assertEquals(false, controls.settings.await { it.settings != null }.fromSession)
        daemon.awaitCalls(UPDATE, 1)

        assertEquals(false, controls.change(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "none")))
        assertEquals("m1", controls.settings.value.settings?.workerModel?.value)
        echoed.complete(Unit)
        controls.settings.await { it.fromSession }
        assertEquals(true, controls.change(MissionSettings(skipScrutiny = true)))
        daemon.awaitCalls(UPDATE, 2)
        assertEquals(listOf(emptySet(), setOf("skipScrutiny")), daemon.sentSettings().map { it.keys })
        following.cancel()
    }

    @Test
    fun aRefusedReadIsTriedAgainUntilTheSessionAnswers() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf(UPDATE), defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.beforeAnswer = { method ->
            if (method == UPDATE && daemon.calls.count { it.first == UPDATE } == 2) {
                daemon.failing = emptySet()
                daemon.notify(echo(SESSION_VALUES))
            }
        }
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        assertEquals(false, controls.settings.await { it.settings != null }.fromSession)

        val session = withTimeout(10_000) { controls.settings.first { it.fromSession } }
        assertEquals("m3", session.settings?.workerModel?.value)
        assertEquals(listOf(emptySet<String>(), emptySet()), daemon.sentSettings().map { it.keys })
        following.cancel()
    }

    @Test
    fun twoQuickChangesSendInTapOrderAndARefusedSecondKeepsTheFirst() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.beforeAnswer = { method ->
            val updates = daemon.calls.count { it.first == UPDATE }
            if (method == UPDATE && updates == 1) daemon.notify(echo(SESSION_VALUES))
            if (method == UPDATE && updates == 3) daemon.errors = mapOf(UPDATE to """{"code":-32602,"message":"Invalid option"}""")
        }
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.fromSession }

        controls.change(MissionSettings(workerReasoningEffort = "low"))
        controls.change(MissionSettings(skipScrutiny = true))
        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "low", skipScrutiny = true), controls.settings.value.settings)
        val refused = controls.settings.await { it.refused != null }
        assertEquals("Invalid option", refused.refused)
        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "low", skipScrutiny = false), refused.settings)
        assertEquals(listOf(emptySet(), setOf("workerReasoningEffort"), setOf("skipScrutiny")), daemon.sentSettings().map { it.keys })
        following.cancel()
    }

    @Test
    fun aRefusedFirstOfTwoQuickChangesKeepsTheSecond() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.beforeAnswer = { method ->
            val updates = daemon.calls.count { it.first == UPDATE }
            if (method == UPDATE && updates == 1) daemon.notify(echo(SESSION_VALUES))
            if (method == UPDATE && updates == 2) daemon.errors = mapOf(UPDATE to """{"code":-32602,"message":"Invalid option"}""")
            if (method == UPDATE && updates == 3) daemon.errors = emptyMap()
        }
        val controls = MissionControls(MachineId("box"), SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.fromSession }

        controls.change(MissionSettings(workerReasoningEffort = "low"))
        controls.change(MissionSettings(skipScrutiny = true))
        daemon.awaitCalls(UPDATE, 3)
        withTimeout(5_000) { while (controls.busy) delay(10) }
        assertEquals("Invalid option", controls.settings.value.refused)
        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "none", skipScrutiny = true), controls.settings.value.settings)
        assertEquals(listOf(emptySet(), setOf("workerReasoningEffort"), setOf("skipScrutiny")), daemon.sentSettings().map { it.keys })
        following.cancel()
    }

    @Test
    fun aReconnectDuringAChangeKeepsTheChangeShown() = runBlocking {
        val first = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        val release = CountDownLatch(1)
        first.beforeAnswer = { method ->
            val updates = first.calls.count { it.first == UPDATE }
            if (method == UPDATE && updates == 1) first.notify(echo(SESSION_VALUES))
            // Holds the change's answer, as a slow daemon would.
            if (method == UPDATE && updates == 2) release.await(5, TimeUnit.SECONDS)
        }
        val second = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        second.echoOnRead(SESSION_VALUES)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(first)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.fromSession }

        controls.change(MissionSettings(workerReasoningEffort = "low"))
        first.awaitCalls(UPDATE, 2)
        connections.value = mapOf(MachineId("box") to daemons.connect(second))
        second.awaitCalls(UPDATE, 1)
        delay(80)
        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "low", skipScrutiny = false), controls.settings.value.settings)
        assertEquals(null, controls.settings.value.refused)
        release.countDown()
        following.cancel()
    }

    @Test
    fun aWorkerModelPickedBeforeAcceptanceSurvivesAReconnect() = runBlocking {
        val memory = MissionMemory(DEFAULTS)
        val first = ScriptedDaemon("[]", mission = memory)
        val picked = CountDownLatch(1)
        first.holdLoadAfterItsEcho(memory, picked)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(first)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        // The sheet follows before the load goes out, so the load's echo reaches it.
        first.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.fromSession }

        assertEquals(true, controls.change(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "none")))
        delay(80)
        picked.countDown()
        chat.status.await { it == ChatStatus.Ready }
        memory.await { it.string("workerModel") == "m3" }
        val second = ScriptedDaemon("[]", mission = memory)
        connections.value = mapOf(MachineId("box") to daemons.connect(second))
        memory.awaitLoads(2)

        assertEquals("m3", memory.await { it.string("workerModel") == "m3" }.string("workerModel"))
        assertEquals("none", memory.values.string("workerReasoningEffort"))
        assertEquals(NonBlankString("m3"), controls.settings.await { it.settings?.workerModel?.value == "m3" }.settings?.workerModel)
        following.cancel()
        chat.close()
    }

    @Test
    fun aPickDuringAReconnectsLoadWinsOverItsPutBack() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val first = ScriptedDaemon("[]", mission = memory)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(first)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        chat.status.await { it == ChatStatus.Ready }
        controls.settings.await { it.fromSession }
        withTimeout(5_000) { while (first.sentSettings().none { it.isNotEmpty() }) delay(10) }

        val second = ScriptedDaemon("[]", mission = memory)
        val picked = CountDownLatch(1)
        second.holdLoadAfterItsEcho(memory, picked)
        connections.value = mapOf(MachineId("box") to daemons.connect(second))
        second.awaitCalls(LOAD, 1)
        assertEquals(true, controls.change(MissionSettings(workerReasoningEffort = "low")))
        delay(80)
        picked.countDown()
        withTimeout(5_000) { while (second.sentSettings().count { it.isNotEmpty() } < 2 || controls.busy) delay(10) }
        delay(80)

        assertEquals("low", memory.values.string("workerReasoningEffort"))
        assertEquals("m3", memory.values.string("workerModel"))
        assertEquals("low", controls.settings.value.settings?.workerReasoningEffort)
        following.cancel()
        chat.close()
    }

    @Test
    fun aChangeHeldThroughASocketReconnectGoesOutBeforeTheNextLoad() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", mission = memory)
        val stretch = daemons.connect(daemon, sockets = 2)
        // As in MachinesRepository, each ready stretch enters the map and leaves while its socket is down.
        val connections = daemons.follow(scope, "box", stretch.connection)
        val firstLoad = CountDownLatch(1)
        daemon.holdLoadAfterItsEcho(memory, firstLoad)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.fromSession }

        // The change waits behind the first load, then holds the turn through the reconnect.
        assertEquals(true, controls.change(MissionSettings(workerReasoningEffort = "low")))
        val change = CountDownLatch(1)
        daemon.beforeAnswer = {}
        daemon.deferUntil = { method, params ->
            change.takeIf { method == UPDATE && params["missionSettings"]?.jsonObject?.containsKey("workerReasoningEffort") == true }
        }
        checkNotNull(daemon.socket).close(1001, null)
        firstLoad.countDown()
        withTimeout(10_000) { stretch.connection.state.first { it !is ConnectionState.Ready } }
        withTimeout(10_000) { stretch.connection.state.first { it is ConnectionState.Ready } }
        withTimeoutOrNull(1_000) { while (memory.loads < 2) delay(10) }
        change.countDown()
        withTimeout(5_000) { while (memory.loads < 2 || daemon.sentSettings().count { it.isNotEmpty() } < 2 || controls.busy) delay(10) }
        delay(80)

        assertEquals("low", memory.values.string("workerReasoningEffort"))
        assertEquals("low", controls.settings.value.settings?.workerReasoningEffort)
        following.cancel()
        chat.close()
    }

    @Test
    fun readsRefusedBeforeTheLoadGoOnUntilItFindsNoSessionThenStop() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", errors = goneErrors)
        val release = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> release.takeIf { method == LOAD } }
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        daemon.awaitCalls(UPDATE, 2)
        // A session whose load has not landed is refused the same way, so the refusal decides nothing.
        assertEquals(null, controls.settings.value.gone)

        release.countDown()
        assertEquals("Session not found: $SESSION", controls.settings.await { it.gone != null }.gone)
        val reads = daemon.calls.count { it.first == UPDATE }
        delay(TEST_READ_RETRY * 4)
        assertEquals(reads, daemon.calls.count { it.first == UPDATE })
        assertEquals(false, controls.change(MissionSettings(skipScrutiny = true)))
        following.cancel()
        chat.close()
    }

    @Test
    fun aRetriedLoadThatFindsTheSessionStartsReadingAgain() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", errors = goneErrors)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        assertEquals(true, (chat.status.await { it is ChatStatus.Failed } as ChatStatus.Failed).gone)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.gone != null }
        assertEquals(0, daemon.calls.count { it.first == UPDATE })

        daemon.errors = emptyMap()
        daemon.echoOnRead(SESSION_VALUES)
        chat.retry()
        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "none", skipScrutiny = false), controls.settings.await { it.fromSession }.settings)
        assertEquals(null, controls.settings.value.gone)
        assertEquals(ChatStatus.Ready, chat.status.value)
        following.cancel()
        chat.close()
    }

    @Test
    fun aGoneSessionLeavesOtherSessionsAndConnectionsAlone() = runBlocking {
        val connection = daemons.connect(ScriptedDaemon("[]")).connection
        sessionGone(connection, SessionKey(MachineId("box"), SESSION)).value = "Session not found: $SESSION"
        assertEquals(null, sessionGone(connection, SessionKey(MachineId("box"), "other")).value)
        assertEquals(null, sessionGone(daemons.connect(ScriptedDaemon("[]")).connection, SessionKey(MachineId("box"), SESSION)).value)
    }

    @Test
    fun aRetriedLoadThatFailsAnotherWayNoLongerCallsTheSessionGone() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", errors = goneErrors)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.gone != null }

        daemon.errors = goneErrors + (LOAD to """{"code":-32603,"message":"Internal error"}""")
        chat.retry()
        chat.status.await { it is ChatStatus.Failed && !it.gone }
        controls.settings.await { it.gone == null }
        daemon.awaitCalls(UPDATE, 1)
        following.cancel()
        chat.close()
    }

    @Test
    fun aChangeAfterAFailedLoadStillGoesOut() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", failLoads = 1, mission = memory)
        daemon.echoOnRead(SESSION_VALUES)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.fromSession }
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        chat.status.await { it is ChatStatus.Failed }

        // Same connection, so the change waits on the turn the failed load took.
        assertEquals(true, controls.change(MissionSettings(workerReasoningEffort = "low")))
        withTimeout(5_000) { while (memory.values.string("workerReasoningEffort") != "low" || controls.busy) delay(10) }

        assertEquals(null, controls.settings.value.refused)
        following.cancel()
        chat.close()
    }

    @Test
    fun twoPicksDuringALoadGoOutAfterItsPutBackInTapOrder() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", mission = memory)
        val loaded = CountDownLatch(1)
        daemon.holdLoadAfterItsEcho(memory, loaded)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.fromSession }

        assertEquals(true, controls.change(MissionSettings(workerReasoningEffort = "low")))
        assertEquals(true, controls.change(MissionSettings(skipScrutiny = true)))
        delay(80)
        loaded.countDown()
        withTimeout(5_000) { while (daemon.sentSettings().count { it.isNotEmpty() } < 3 || controls.busy) delay(10) }

        assertEquals(
            listOf(SESSION_VALUES, """{"workerReasoningEffort":"low"}""", """{"skipScrutiny":true}""").map { FrameCodec.json.parseToJsonElement(it).jsonObject },
            daemon.sentSettings().filter { it.isNotEmpty() },
        )
        assertEquals(FrameCodec.json.parseToJsonElement("""{"workerModel":"m3","workerReasoningEffort":"low","skipScrutiny":true}"""), memory.values)
        following.cancel()
        chat.close()
    }

    @Test
    fun aRefusedPickDuringALoadLetsThePutBackAndTheNextPickLand() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", mission = memory)
        val loaded = CountDownLatch(1)
        daemon.holdLoadAfterItsEcho(memory, loaded)
        val hold = daemon.beforeAnswer
        val refusedPick = FrameCodec.json.parseToJsonElement("""{"workerReasoningEffort":"low"}""")
        daemon.beforeAnswer = { method ->
            hold(method)
            // Requests are answered one at a time on the socket thread, so the last call is this one.
            val refuse = method == UPDATE && daemon.calls.last().second["missionSettings"] == refusedPick
            daemon.errors = if (refuse) mapOf(UPDATE to """{"code":-32602,"message":"Invalid option"}""") else emptyMap()
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.fromSession }

        assertEquals(true, controls.change(MissionSettings(workerReasoningEffort = "low")))
        assertEquals(true, controls.change(MissionSettings(skipScrutiny = true)))
        delay(80)
        loaded.countDown()
        withTimeout(5_000) { while (daemon.sentSettings().count { it.isNotEmpty() } < 3 || controls.busy) delay(10) }

        assertEquals("Invalid option", controls.settings.value.refused)
        assertEquals(FrameCodec.json.parseToJsonElement("""{"workerModel":"m3","workerReasoningEffort":"none","skipScrutiny":true}"""), memory.values)
        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "none", skipScrutiny = true), controls.settings.value.settings)
        following.cancel()
        chat.close()
    }

    @Test
    fun anotherSessionsTurnDoesNotHoldAChange() = runBlocking {
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""")
        daemon.echoOnRead(SESSION_VALUES)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.fromSession }
        val other = missionSettingsTurn(connections, SessionKey(MachineId("box"), "s2")).apply { lock() }

        assertEquals(true, controls.change(MissionSettings(workerReasoningEffort = "low")))
        withTimeout(5_000) { while (controls.busy) delay(10) }

        assertEquals(listOf(emptySet(), setOf("workerReasoningEffort")), daemon.sentSettings().map { it.keys })
        other.unlock()
        following.cancel()
    }

    @Test
    fun aPutBackRefusedOnceGoesOutAgainAndLands() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(1)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        chat.status.await { it == ChatStatus.Ready }
        memory.awaitLoads(1)
        val values = memory.await { it == json(SESSION_VALUES) }
        delay(80)

        assertEquals(json(SESSION_VALUES), values)
        assertEquals(settingsOf(values), controls.settings.value.settings)
        assertEquals(null, controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aPutBackThatNeverLandsShowsTheDefaultsTheSessionFellBackTo() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(Int.MAX_VALUE)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        chat.status.await { it == ChatStatus.Ready }
        controls.settings.await { it.fromSession }
        withTimeoutOrNull(5_000) { while (daemon.sentSettings().count { it.isNotEmpty() } < 3) delay(10) }
        delay(80)

        assertEquals(json(DEFAULTS), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals("Internal error", controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aPutBackCutOffByASocketDropGoesOutAfterTheNextLoad() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        val stretch = daemons.connect(daemon, sockets = 2)
        // As in MachinesRepository, each ready stretch enters the map and leaves while its socket is down.
        val connections = daemons.follow(scope, "box", stretch.connection)
        var cut = false
        daemon.beforeAnswer = { method ->
            val putBack = method == UPDATE && daemon.calls.last().second["missionSettings"]?.jsonObject?.isNotEmpty() == true
            if (putBack && !cut) {
                cut = true
                daemon.errors = mapOf(UPDATE to """{"code":-32603,"message":"unsent"}""")
                checkNotNull(daemon.socket).close(1001, null)
            } else {
                daemon.errors = emptyMap()
            }
        }
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        memory.awaitLoads(1)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        val values = memory.await { it == json(SESSION_VALUES) }
        delay(80)

        assertEquals(json(SESSION_VALUES), values)
        assertEquals(settingsOf(values), controls.settings.value.settings)
        assertEquals(null, controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }
    @Test
    fun aChangeAfterAGivenUpPutBackGoesOutOnTheDefaultsAndClearsTheNotice() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(ChatController.PUT_BACK_TRIES)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.notRestored != null }

        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        withTimeout(5_000) { while (controls.busy) delay(10) }
        delay(80)

        assertEquals(JsonObject(json(DEFAULTS) + json("""{"skipUserTesting":true}""")), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals(null, controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aChangeTappedBetweenPutBackTriesGoesOutAfterThePutBackLands() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(2)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.fromSession }
        withTimeout(5_000) { while (daemon.sentSettings().none { it.isNotEmpty() }) delay(10) }

        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        withTimeout(5_000) { while (daemon.sentSettings().count { it.isNotEmpty() } < 4 || controls.busy) delay(10) }
        delay(80)

        val patch = json("""{"skipUserTesting":true}""")
        assertEquals(listOf(json(SESSION_VALUES), json(SESSION_VALUES), json(SESSION_VALUES), patch), daemon.sentSettings().filter { it.isNotEmpty() })
        assertEquals(JsonObject(json(SESSION_VALUES) + patch), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals(null, controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aPutBackGivenUpBeforeTheDefaultsArriveShowsThemOnceTheyDo() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(Int.MAX_VALUE)
        val defaults = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> defaults.takeIf { method == DEFAULTS_METHOD } }
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.notRestored != null }

        defaults.countDown()
        withTimeoutOrNull(2_000) { controls.settings.first { it.settings == settingsOf(memory.values) } }

        assertEquals(json(DEFAULTS), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals(true, controls.settings.value.fromSession)
        assertEquals("Internal error", controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aChangeBeforeTheDefaultsArriveAfterAGiveUpShowsWhatItsEchoCarries() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(ChatController.PUT_BACK_TRIES)
        val defaults = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> defaults.takeIf { method == DEFAULTS_METHOD } }
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.notRestored != null }

        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        withTimeout(5_000) { while (controls.busy) delay(10) }
        defaults.countDown()
        withTimeout(5_000) { while (daemon.calls.none { it.first == DEFAULTS_METHOD }) delay(10) }
        delay(80)

        val wanted = JsonObject(json(DEFAULTS) + json("""{"skipUserTesting":true}"""))
        assertEquals(wanted, memory.values)
        assertEquals(settingsOf(wanted), controls.settings.value.settings)
        assertEquals(true, controls.settings.value.fromSession)
        assertEquals(null, controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aRefusedChangeAfterAGiveUpKeepsTheNotice() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(ChatController.PUT_BACK_TRIES + 1)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.notRestored != null }

        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        withTimeout(5_000) { while (controls.busy) delay(10) }
        delay(80)

        assertEquals(json(DEFAULTS), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals("Internal error", controls.settings.value.refused)
        assertEquals("Internal error", controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun valuesACutOffPutBackOwesReachAChatOpenedAfterTheFirstCloses() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = whileReady(connection)
        val first = CompletableDeferred<ChatController>()
        val cut = CountDownLatch(1)
        daemon.beforeAnswer = { method ->
            val putBack = method == UPDATE && daemon.calls.last().second["missionSettings"]?.jsonObject?.isNotEmpty() == true
            if (putBack && cut.count > 0) {
                // Closed before the reconnect, as when the user leaves the chat while the socket is down.
                runBlocking { first.await() }.close()
                daemon.errors = mapOf(UPDATE to """{"code":-32603,"message":"unsent"}""")
                checkNotNull(daemon.socket).close(1001, null)
                cut.countDown()
            } else {
                daemon.errors = emptyMap()
            }
        }
        first.complete(ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY))
        withTimeout(5_000) { while (cut.count > 0) delay(10) }
        val second = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        withTimeoutOrNull(5_000) { while (memory.values != json(SESSION_VALUES)) delay(10) }
        delay(80)

        assertEquals(json(SESSION_VALUES), memory.values)
        second.close()
    }

    @Test
    fun aChangeHeldThroughTheReconnectAfterACutOffPutBackLandsWithTheOwedValues() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = whileReady(connection)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        var cut = false
        var queued = false
        daemon.beforeAnswer = { method ->
            val putBack = method == UPDATE && daemon.calls.last().second["missionSettings"]?.jsonObject?.isNotEmpty() == true
            if (putBack && !cut) {
                cut = true
                val deadline = System.nanoTime() + 2_000_000_000
                while (!controls.settings.value.fromSession && System.nanoTime() < deadline) Thread.sleep(5)
                // Queued behind the put back's turn, so it goes out on the reconnected socket before the next load.
                queued = controls.change(MissionSettings(skipUserTesting = true))
                daemon.errors = mapOf(UPDATE to """{"code":-32603,"message":"unsent"}""")
                checkNotNull(daemon.socket).close(1001, null)
            } else {
                daemon.errors = emptyMap()
            }
        }
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        val wanted = JsonObject(json(SESSION_VALUES) + json("""{"skipUserTesting":true}"""))
        withTimeoutOrNull(5_000) { while (memory.values != wanted || controls.busy) delay(10) }
        delay(80)

        assertEquals(true, queued)
        assertEquals(wanted, memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        following.cancel()
        chat.close()
    }

    @Test
    fun aLoadThatKeepsItsSettingsSendsNoOwedValuesBack() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = whileReady(connection)
        var cut = false
        daemon.beforeAnswer = { method ->
            val putBack = method == UPDATE && daemon.calls.last().second["missionSettings"]?.jsonObject?.isNotEmpty() == true
            if (putBack && !cut) {
                cut = true
                // Accepted while the socket is down, so the next load answers with the settings and drops nothing.
                memory.accepted = true
                daemon.errors = mapOf(UPDATE to """{"code":-32603,"message":"unsent"}""")
                checkNotNull(daemon.socket).close(1001, null)
            } else {
                daemon.errors = emptyMap()
            }
        }
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        delay(TEST_PUT_BACK_RETRY + 120.milliseconds)

        assertEquals(listOf(json(SESSION_VALUES)), daemon.sentSettings().filter { it.isNotEmpty() })
        assertEquals(json(DEFAULTS), memory.values)
        following.cancel()
        chat.close()
    }

    @Test
    fun aPutBackThatLandsAfterAGivenUpOneClearsTheNotice() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(ChatController.PUT_BACK_TRIES)
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = whileReady(connection)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.notRestored != null }

        checkNotNull(daemon.socket).close(1001, null)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        withTimeoutOrNull(5_000) { controls.settings.first { it.notRestored == null } }

        assertEquals(json(DEFAULTS), memory.values)
        assertEquals(null, controls.settings.value.notRestored)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        following.cancel()
        chat.close()
    }

    @Test
    fun aChatClosedBetweenPutBackTriesLeavesTheValuesOwed() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(1)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val first = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = 200.milliseconds)
        withTimeout(5_000) { while (daemon.sentSettings().none { it.isNotEmpty() }) delay(10) }
        delay(20)
        first.close()
        delay(300)
        assertEquals(1, daemon.sentSettings().count { it.isNotEmpty() })
        assertEquals(json(DEFAULTS), memory.values)

        val second = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        withTimeoutOrNull(5_000) { while (memory.values != json(SESSION_VALUES)) delay(10) }
        delay(80)

        assertEquals(json(SESSION_VALUES), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals(null, controls.settings.value.notRestored)
        following.cancel()
        second.close()
    }

    @Test
    fun aDropOnTheLastPutBackTryKeepsTheValuesOwed() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = whileReady(connection)
        var tries = 0
        daemon.beforeAnswer = { method ->
            val putBack = method == UPDATE && daemon.calls.last().second["missionSettings"]?.jsonObject?.isNotEmpty() == true
            if (putBack && tries < ChatController.PUT_BACK_TRIES) {
                tries++
                if (tries == ChatController.PUT_BACK_TRIES) {
                    daemon.errors = mapOf(UPDATE to """{"code":-32603,"message":"unsent"}""")
                    checkNotNull(daemon.socket).close(1001, null)
                } else {
                    daemon.errors = mapOf(UPDATE to """{"code":-32603,"message":"Internal error"}""")
                }
            } else {
                daemon.errors = emptyMap()
            }
        }
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        withTimeoutOrNull(5_000) { while (memory.values != json(SESSION_VALUES)) delay(10) }
        delay(80)

        assertEquals(ChatController.PUT_BACK_TRIES, tries)
        assertEquals(json(SESSION_VALUES), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals(null, controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aChangeAcceptedAfterTheChatClosesWhileValuesAreOwedSurvivesANewConnection() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(1)
        val first = daemons.connect(daemon)
        val connections = MutableStateFlow(mapOf(MachineId("box") to first))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val firstChat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.fromSession }
        withTimeout(5_000) { while (daemon.sentSettings().none { it.isNotEmpty() }) delay(10) }

        // Queued behind the put back's turn, which the close releases before the next try.
        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        firstChat.close()
        withTimeout(5_000) { while (controls.busy) delay(10) }
        val patch = json("""{"skipUserTesting":true}""")
        assertEquals(JsonObject(json(DEFAULTS) + patch), memory.values)

        // As backgrounding does, the old connection goes away and a new object takes its place.
        first.connection.close()
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        val wanted = JsonObject(json(SESSION_VALUES) + patch)
        withTimeoutOrNull(5_000) { while (memory.values != wanted) delay(10) }
        delay(80)

        assertEquals(wanted, memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals(null, controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aChangeQueuedBehindALoadThatClosesSurvivesTheReopen() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        val released = CountDownLatch(1)
        daemon.holdLoadAfterItsEcho(memory, released)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        val first = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        daemon.awaitCalls(LOAD, 1)
        controls.settings.await { it.fromSession }

        // Queued behind the load's turn, then the chat closes before the load answers.
        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        first.close()
        delay(80)
        released.countDown()
        withTimeout(5_000) { while (controls.busy) delay(10) }
        val wanted = JsonObject(json(DEFAULTS) + json("""{"skipUserTesting":true}"""))
        assertEquals(wanted, memory.values)

        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        withTimeoutOrNull(5_000) { while (daemon.sentSettings().count { it == wanted } < 1) delay(10) }
        delay(80)

        assertEquals(wanted, memory.values)
        assertEquals(null, owedMissionSettings(connections, SessionKey(MachineId("box"), SESSION)))
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        following.cancel()
        chat.close()
    }

    @Test
    fun aChangeAnsweredAfterANewConnectionsLoadStartsStillReachesItsPutBack() = runBlocking {        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        daemon.refusePutBacks(1)
        val first = daemons.connect(daemon)
        val connections = MutableStateFlow(mapOf(MachineId("box") to first))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val firstChat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.fromSession }
        withTimeout(5_000) { while (daemon.sentSettings().none { it.isNotEmpty() }) delay(10) }
        firstChat.close()
        delay(TEST_PUT_BACK_RETRY + 100.milliseconds)
        assertEquals(json(SESSION_VALUES), owedMissionSettings(connections, SessionKey(MachineId("box"), SESSION))?.let { FrameCodec.json.encodeToJsonElement(MissionSettings.serializer(), it) })

        // The daemon applies the change at once, but its answer reaches the old connection only once released.
        val patch = json("""{"skipUserTesting":true}""")
        val answered = CountDownLatch(1)
        var expired = false
        daemon.answerFor = { method, params ->
            if (method == UPDATE && params["missionSettings"]?.jsonObject == patch && !answered.await(10, TimeUnit.SECONDS)) expired = true
            null
        }
        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        withTimeout(5_000) { while (memory.values != JsonObject(json(DEFAULTS) + patch)) delay(10) }

        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        // Long enough for the new connection's load and put back to go out, unless they wait for the change.
        withTimeoutOrNull(3_000) { while (daemon.sentSettings().count { it == json(SESSION_VALUES) } < 2) delay(10) }
        answered.countDown()
        withTimeout(5_000) { while (controls.busy) delay(10) }
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        val wanted = JsonObject(json(SESSION_VALUES) + patch)
        withTimeoutOrNull(5_000) { while (memory.values != wanted) delay(10) }
        delay(80)

        assertEquals(false, expired)
        assertEquals(wanted, memory.values)
        assertEquals(null, owedMissionSettings(connections, SessionKey(MachineId("box"), SESSION)))
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        following.cancel()
        chat.close()
        first.connection.close()
    }

    @Test
    fun aGiveUpAfterAReconnectShowsTheDefaultsThatReconnectReads() = runBlocking {        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = whileReady(connection)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        controls.settings.await { it.settings == settingsOf(json(DEFAULTS)) }

        // The user changed their defaults while the phone was away, and the reconnect's read of them is slow.
        val changed = """{"workerModel":"m3","workerReasoningEffort":"low","skipScrutiny":true}"""
        daemon.refusePutBacks(Int.MAX_VALUE)
        val defaults = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> defaults.takeIf { method == DEFAULTS_METHOD } }
        daemon.defaultSettings = """{"modelId":"m1","missionSettings":$changed}"""
        memory.defaults = changed
        checkNotNull(daemon.socket).close(1001, null)
        withTimeout(10_000) { while (daemon.calls.count { it.first == DEFAULTS_METHOD } < 2) delay(10) }
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.notRestored != null }

        defaults.countDown()
        withTimeoutOrNull(2_000) { controls.settings.first { it.settings == settingsOf(json(changed)) } }

        assertEquals(json(changed), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals("Internal error", controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    @Test
    fun aSecondGiveUpAfterALandedChangeShowsTheNoticeAgain() = runBlocking {
        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        // Refuses every put back, which carries the full values, and lets a one field change through.
        daemon.beforeAnswer = { method ->
            val sent = daemon.calls.last().second["missionSettings"]?.jsonObject
            daemon.errors = if (method == UPDATE && sent != null && sent.size > 1) mapOf(UPDATE to """{"code":-32603,"message":"Internal error"}""") else emptyMap()
        }
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = whileReady(connection)
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        controls.settings.await { it.notRestored != null }
        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        withTimeout(5_000) { while (controls.busy) delay(10) }
        assertEquals(null, controls.settings.value.notRestored)

        checkNotNull(daemon.socket).close(1001, null)
        withTimeout(10_000) { while (memory.loads < 2) delay(10) }
        withTimeoutOrNull(5_000) { controls.settings.first { it.notRestored != null } }

        assertEquals(json(DEFAULTS), memory.values)
        assertEquals(settingsOf(memory.values), controls.settings.value.settings)
        assertEquals("Internal error", controls.settings.value.notRestored)
        following.cancel()
        chat.close()
    }

    /** As in MachinesRepository, each ready stretch enters the map and leaves while its socket is down. */
    private fun whileReady(stretch: ReadyStretch) = daemons.follow(scope, "box", stretch.connection)

    @Test
    fun openingAMissionBeforeAcceptanceKeepsWhatAnotherClientChose() = runBlocking {        val memory = MissionMemory(DEFAULTS).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", mission = memory)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        chat.status.await { it == ChatStatus.Ready }
        memory.awaitLoads(1)

        val desktops = FrameCodec.json.parseToJsonElement(SESSION_VALUES).jsonObject
        assertEquals(desktops, memory.await { it == desktops })
        chat.close()
    }

    @Test
    fun anAcceptedMissionsLoadSendsNothingBack() = runBlocking {
        val memory = MissionMemory(DEFAULTS, accepted = true).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", mission = memory)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        chat.status.await { it == ChatStatus.Ready }
        memory.awaitLoads(1)
        delay(80)

        assertEquals(0, daemon.calls.count { it.first == UPDATE })
        assertEquals("m3", memory.values.string("workerModel"))
        chat.close()
    }

    @Test
    fun aSheetOpenedBeforeThisConnectionsLoadTurnsEditableWithTheSessionsValues() = runBlocking {
        val memory = MissionMemory(DEFAULTS, accepted = true).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m1","missionSettings":$DEFAULTS}""", mission = memory)
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        val controls = MissionControls(MachineId("box"), SESSION, connections, scope, readRetry = TEST_READ_RETRY)
        val following = scope.launch { controls.followSettings() }
        daemon.awaitCalls(UPDATE, 1)
        assertEquals(false, controls.settings.await { it.settings != null }.fromSession)

        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope, putBackRetry = TEST_PUT_BACK_RETRY)
        chat.status.await { it == ChatStatus.Ready }
        val session = withTimeout(10_000) { controls.settings.first { it.fromSession } }

        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "none", skipScrutiny = false), session.settings)
        assertEquals(true, controls.change(MissionSettings(skipUserTesting = true)))
        following.cancel()
        chat.close()
    }

    @Test
    fun aPlainChatsLoadSendsNoMissionSettingsBack() = runBlocking {
        val memory = MissionMemory(DEFAULTS, orchestrator = false).apply { change(SESSION_VALUES) }
        val daemon = ScriptedDaemon("[]", mission = memory)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        chat.status.await { it == ChatStatus.Ready }
        memory.awaitLoads(1)
        delay(80)

        assertEquals(0, daemon.calls.count { it.first == UPDATE })
        chat.close()
    }

    @Test
    fun aModelWithoutTheCurrentLevelAlsoSendsItsDefault() {
        val models = listOf(
            ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "medium"),
            ModelInfo("m3", NonBlankString("Model Three"), supportedReasoningEfforts = listOf("none", "low"), defaultReasoningEffort = "none"),
        )
        val current = MissionSettings(workerModel = NonBlankString("m1"), workerReasoningEffort = "high", validationWorkerModel = NonBlankString("m1"), validationWorkerReasoningEffort = "low")

        assertEquals(MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "none"), modelPick(MissionRole.Worker, current, models[1]))
        assertEquals(MissionSettings(validationWorkerModel = NonBlankString("m3")), modelPick(MissionRole.Validator, current, models[1]))
        assertEquals(listOf("none", "low"), effortsFor("m3", models))
        assertEquals(emptyList<String>(), effortsFor("custom:unknown", models))
        assertEquals(
            MissionSettings(workerModel = NonBlankString("m3"), workerReasoningEffort = "high", validationWorkerModel = NonBlankString("m1"), validationWorkerReasoningEffort = "low", skipScrutiny = true),
            current.overlaid(MissionSettings(workerModel = NonBlankString("m3"), skipScrutiny = true)),
        )
    }

    @Test
    fun onlyARunningWorkerCanBeStopped() {
        assertEquals(true, canStop(WorkerRow("w1", "Worker #1", WorkerStatus.Running, null)))
        assertEquals(false, canStop(WorkerRow("w1", "Worker #1", WorkerStatus.Done, null)))
        assertEquals(false, canStop(WorkerRow("w1", "Worker #1", WorkerStatus.Failed(1), null)))
    }

    private fun echo(values: String) = """{"type":"settings_updated","settings":{"missionSettings":$values}}"""

    /** What droid 0.245.0 answers for a session whose files are gone, before and after its load. */
    private val goneErrors = mapOf(
        LOAD to """{"code":-32004,"message":"Session not found: $SESSION"}""",
        UPDATE to """{"code":-32603,"message":"No active session found for ID"}""",
    )

    /** Echoes [values] before answering the first settings update, as the daemon echoes before it answers. */
    private fun ScriptedDaemon.echoOnRead(values: String) {
        beforeAnswer = { method -> if (method == UPDATE && calls.count { it.first == UPDATE } == 1) notify(echo(values)) }
    }

    /** Echoes the session's values when load_session arrives, then holds its answer until [released], as a long load does. */
    private fun ScriptedDaemon.holdLoadAfterItsEcho(memory: MissionMemory, released: CountDownLatch) {
        beforeAnswer = { method ->
            if (method == LOAD) {
                notify(echo(memory.values.toString()))
                released.await(5, TimeUnit.SECONDS)
            }
        }
    }

    /** Refuses the first [times] updates that carry mission settings, as a daemon refusing the load's put back would. */
    private fun ScriptedDaemon.refusePutBacks(times: Int) {
        var left = times
        beforeAnswer = { method ->
            val putBack = method == UPDATE && calls.last().second["missionSettings"]?.jsonObject?.isNotEmpty() == true
            errors = if (putBack && left-- > 0) mapOf(UPDATE to """{"code":-32603,"message":"Internal error"}""") else emptyMap()
        }
    }

    private fun json(text: String) = FrameCodec.json.parseToJsonElement(text).jsonObject

    private fun settingsOf(values: JsonObject) = FrameCodec.json.decodeFromJsonElement(MissionSettings.serializer(), values)

    private fun ScriptedDaemon.sentSettings() = calls.filter { it.first == UPDATE }.map { it.second.getValue("missionSettings").jsonObject }

    private suspend fun ScriptedDaemon.awaitCalls(method: String, count: Int) = withTimeout(5_000) {
        while (calls.count { it.first == method } < count) delay(10)
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private suspend fun MissionMemory.awaitLoads(count: Int) = withTimeout(5_000) {
        while (loads < count) delay(10)
    }

    /** The daemon's values once [predicate] holds, or the last ones after 2 s. */
    private suspend fun MissionMemory.await(predicate: (JsonObject) -> Boolean): JsonObject {
        withTimeoutOrNull(2_000) { while (!predicate(values)) delay(10) }
        return values
    }

    private companion object {
        val TEST_READ_RETRY = 50.milliseconds
        val TEST_PUT_BACK_RETRY = 50.milliseconds
        const val VALIDATE = "daemon.validate_working_directory"
        const val KILL = "daemon.kill_worker_session"
        const val UPDATE = "daemon.update_session_settings"
        const val LOAD = "daemon.load_session"
        const val DEFAULTS_METHOD = "daemon.get_default_settings"
        const val DEFAULTS = """{"workerModel":"m1","workerReasoningEffort":"high","skipScrutiny":true}"""
        const val SESSION_VALUES = """{"workerModel":"m3","workerReasoningEffort":"none","skipScrutiny":false}"""
    }
}
