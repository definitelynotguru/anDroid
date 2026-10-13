package dev.parthd.android.missions

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionState
import dev.parthd.android.chat.await
import dev.parthd.android.chat.reduce
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.WorkerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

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
        val start = SessionState(mission = MissionSnapshot(MissionState.Planning, title = "Checkout", workerStates = mapOf("w1" to WorkerState("t0"))))
        val feature = MissionFeature("cart-api", status = "in_progress", milestone = "core")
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
        assertEquals("Checkout", done.mission?.title)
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
        val connections = MutableStateFlow(mapOf("box" to daemons.connect(first)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)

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
        connections.value = mapOf("box" to daemons.connect(second))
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
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf("box" to daemons.connect(daemon))), syntheticCredentials, broker, scope)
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
    fun aMissionFolderTheMachineCannotReadDoesNotBlockResume() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            loadExtra = ""","cwd":"/home/p/f1"""" + snapshot("paused"),
            answers = mapOf(VALIDATE to """{"isValid":false,"error":"Permission denied"}"""),
        )
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf("box" to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        chat.status.await { it == ChatStatus.Ready }
        withTimeout(5_000) { while (daemon.validated().isEmpty()) delay(10) }
        delay(300)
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
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf("box" to daemons.connect(daemon))), syntheticCredentials, broker, scope)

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
            ChatController("box", SESSION, MutableStateFlow(mapOf("box" to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        }
        chats.forEach { it.status.await { status -> status == ChatStatus.Ready } }
        withTimeout(5_000) { while (present.validated().isEmpty() || broken.validated().isEmpty()) delay(10) }
        delay(300)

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
        val connections = MutableStateFlow(mapOf("box" to daemons.connect(daemon)))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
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

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private companion object {
        const val VALIDATE = "daemon.validate_working_directory"
    }
}
