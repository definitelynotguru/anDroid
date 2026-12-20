package dev.parthd.android.missions

import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ServerRequestHandlers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val UPDATE = "daemon.update_session_settings"
private const val KILL = "daemon.kill_worker_session"

/** Answers each request by method name and params, or with an error for null. */
private class FakeDaemon(private val methods: (String, JsonObject) -> String?) : WebSocketListener() {
    val calls = ConcurrentLinkedQueue<Pair<String, JsonObject>>()

    override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
        val id = frame["id"]?.jsonPrimitive?.content ?: return
        val method = frame["method"]?.jsonPrimitive?.content ?: return
        if (method == "daemon.authenticate") {
            webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","result":{"userId":"user_1","orgId":"org_1"}}""")
            return
        }
        val params = frame["params"]?.jsonObject ?: JsonObject(emptyMap())
        calls += method to params
        val result = methods(method, params)
        webSocket.send(
            if (result != null) {
                """{"jsonrpc":"2.0","type":"response","id":"$id","result":$result}"""
            } else {
                """{"jsonrpc":"2.0","type":"response","id":"$id","error":{"code":-32603,"message":"Internal error"}}"""
            },
        )
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(code, null)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MissionsRepositoryTest {
    private val servers = mutableListOf<MockWebServer>()
    private val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val client = OkHttpClient()

    private object NoAnswers : ServerRequestHandlers {
        override suspend fun onPermission(request: PermissionRequest) = awaitCancellation()

        override suspend fun onAskUser(request: AskUserRequest) = awaitCancellation()
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        connectionScope.cancel()
        servers.forEach { it.close() }
    }

    private suspend fun connect(daemon: FakeDaemon): ReadyStretch {
        val server = MockWebServer().also { servers += it }
        server.enqueue(MockResponse.Builder().webSocketUpgrade(daemon).build())
        server.start()
        val connection = DaemonConnection(Endpoint.Direct("ws://127.0.0.1:${server.port}"), DaemonCredential.ApiKey("synthetic-key"), client, NoAnswers, connectionScope)
        connection.connect()
        return withTimeout(5_000) { connection.readyStretch.first { it != null } }!!
    }

    private suspend fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T = withTimeout(5_000) { first(predicate) }

    private val missions = """{"sessions":[
        {"sessionId":"o1","updatedAt":1700000300,"tags":[{"name":"mission-session","metadata":{"role":"orchestrator","missionId":"o1"}}],
         "mission":{"state":"running","title":"Checkout","workingDirectory":"/work/shop","completedFeatures":2,"totalFeatures":5}},
        {"sessionId":"o2","updatedAt":1700000200,"mission":{"state":"paused","title":"Search","workingDirectory":"/work/search"}},
        {"sessionId":"o3","updatedAt":1700000100,"mission":{"state":"completed","title":"Billing"}},
        {"sessionId":"w1","updatedAt":1700000400,"tags":[{"name":"mission-session","metadata":{"role":"worker","missionId":"o1"}}]}
    ]}"""

    @Test
    fun eachOrchestratorKeepsOneSetOfControls() {
        val repo = MissionsRepository(repoScope, MutableStateFlow(emptyMap()), flowOf(emptyMap()))
        val first = repo.controls(SessionKey(MachineId("box"), "o1"))

        assertSame(first, repo.controls(SessionKey(MachineId("box"), "o1")))
        assertNotSame(first, repo.controls(SessionKey(MachineId("box"), "o2")))
        assertNotSame(first, repo.controls(SessionKey(MachineId("laptop"), "o1")))

        repeat(8) { repo.controls(SessionKey(MachineId("box"), "x$it")) }
        assertNotSame(first, repo.controls(SessionKey(MachineId("box"), "o1")))
    }

    @Test
    fun aReopenedMissionOutlastsTheCapAndTheNextOldestGoes() {
        val repo = MissionsRepository(repoScope, MutableStateFlow(emptyMap()), flowOf(emptyMap()))
        val opened = (1..8).map { repo.controls(SessionKey(MachineId("box"), "o$it")) }

        assertSame(opened[0], repo.controls(SessionKey(MachineId("box"), "o1")))
        repo.controls(SessionKey(MachineId("box"), "o9"))
        assertSame(opened[0], repo.controls(SessionKey(MachineId("box"), "o1")))
        assertNotSame(opened[1], repo.controls(SessionKey(MachineId("box"), "o2")))
        assertEquals(8, repo.keptControls)
    }

    @Test
    fun controlsWithAChangeStillSendingOutlastTheCap() = runBlocking {
        val release = CountDownLatch(1)
        val harness = DaemonHarness(ApprovalsBroker())
        try {
            val daemon = ScriptedDaemon("[]", defaultSettings = """{"missionSettings":{"skipScrutiny":false}}""")
            daemon.beforeAnswer = { method ->
                if (method == UPDATE) {
                    when (daemon.calls.count { it.first == UPDATE }) {
                        1 -> daemon.notify("""{"type":"settings_updated","settings":{"missionSettings":{"skipScrutiny":false}}}""")
                        2 -> release.await(10, TimeUnit.SECONDS)
                    }
                }
            }
            val repo = MissionsRepository(repoScope, MutableStateFlow(mapOf(MachineId("box") to harness.connect(daemon))), flowOf(emptyMap()))
            val first = repo.controls(SessionKey(MachineId("box"), SESSION))
            val follower = repoScope.launch { first.followSettings() }
            first.settings.await { it.fromSession }
            assertTrue(first.change(MissionSettings(skipScrutiny = true)))
            withTimeout(5_000) { while (daemon.calls.count { it.first == UPDATE } < 2) delay(10) }

            repeat(8) { repo.controls(SessionKey(MachineId("box"), "x$it")) }
            assertSame(first, repo.controls(SessionKey(MachineId("box"), SESSION)))
            assertEquals(true, first.settings.value.settings?.skipScrutiny)
            follower.cancel()
        } finally {
            release.countDown()
            harness.close()
        }
    }

    @Test
    fun aBusyEldestStillLetsTheCapDropTheOthers() = runBlocking {
        val release = CountDownLatch(1)
        val harness = DaemonHarness(ApprovalsBroker())
        try {
            val daemon = ScriptedDaemon("[]", defaultSettings = """{"missionSettings":{"skipScrutiny":false}}""")
            daemon.beforeAnswer = { method ->
                if (method == UPDATE) {
                    when (daemon.calls.count { it.first == UPDATE }) {
                        1 -> daemon.notify("""{"type":"settings_updated","settings":{"missionSettings":{"skipScrutiny":false}}}""")
                        2 -> release.await(10, TimeUnit.SECONDS)
                    }
                }
            }
            val repo = MissionsRepository(repoScope, MutableStateFlow(mapOf(MachineId("box") to harness.connect(daemon))), flowOf(emptyMap()))
            val first = repo.controls(SessionKey(MachineId("box"), SESSION))
            val follower = repoScope.launch { first.followSettings() }
            first.settings.await { it.fromSession }
            assertTrue(first.change(MissionSettings(skipScrutiny = true)))
            withTimeout(5_000) { while (daemon.calls.count { it.first == UPDATE } < 2) delay(10) }

            repeat(9) { repo.controls(SessionKey(MachineId("box"), "x$it")) }
            assertEquals(8, repo.keptControls)
            release.countDown()
            withTimeout(5_000) { while (first.busy) delay(10) }
            repo.controls(SessionKey(MachineId("box"), "y"))
            assertEquals(8, repo.keptControls)
            follower.cancel()
        } finally {
            release.countDown()
            harness.close()
        }
    }

    @Test
    fun controlsWithAStopInFlightOutlastTheCap() = runBlocking {
        val release = CountDownLatch(1)
        val harness = DaemonHarness(ApprovalsBroker())
        try {
            val daemon = ScriptedDaemon("[]")
            daemon.beforeAnswer = { method -> if (method == KILL) release.await(10, TimeUnit.SECONDS) }
            val repo = MissionsRepository(repoScope, MutableStateFlow(mapOf(MachineId("box") to harness.connect(daemon))), flowOf(emptyMap()))
            val first = repo.controls(SessionKey(MachineId("box"), SESSION))
            first.stopWorker("w1")
            withTimeout(5_000) { while (daemon.calls.none { it.first == KILL }) delay(10) }

            repeat(8) { repo.controls(SessionKey(MachineId("box"), "x$it")) }
            assertSame(first, repo.controls(SessionKey(MachineId("box"), SESSION)))
            assertEquals(setOf(SessionKey(MachineId("box"), "w1")), first.stopping.value)
        } finally {
            release.countDown()
            harness.close()
        }
    }

    @Test
    fun asksForMissionMetadataAndTheFiltersSplitTheRowsByState() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> missions
                "daemon.list_opened_sessions" ->
                    """{"sessions":[{"sessionId":"w1","updatedAt":1700000400,"workingState":"waiting_for_tool_confirmation","pendingPermissionRequestCount":1}]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(mapOf(MachineId("box") to "Workstation")), clock = { 42 })
        repo.show()

        val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
        val params = daemon.calls.first { it.first == "daemon.list_available_sessions" }.second
        assertEquals(true, params.getValue("includeMissionMetadata").jsonPrimitive.boolean)
        assertEquals(true, params.getValue("filter").jsonObject.getValue("missionSessions").jsonPrimitive.boolean)
        assertEquals("v1", params.getValue("filter").jsonObject.getValue("missionVersion").jsonPrimitive.content)

        assertEquals(listOf("o1", "o2", "o3"), rows.map { it.sessionId })
        assertEquals("Workstation", rows.first().machineName)
        assertEquals(42L, rows.first().fetchedAtMs)
        assertEquals(listOf("o1"), rows.filter { MissionFilter.Running.matches(it.state) }.map { it.sessionId })
        assertEquals(listOf("o2"), rows.filter { MissionFilter.Paused.matches(it.state) }.map { it.sessionId })
        assertEquals(listOf("o3"), rows.filter { MissionFilter.Completed.matches(it.state) }.map { it.sessionId })
        assertEquals(MissionState.Running, rows.first().state)
        assertEquals(mapOf(SessionKey(MachineId("box"), "w1") to WorkerWait.Approval), repo.waits.await { it.isNotEmpty() })
    }

    @Test
    fun theListFollowsTheCursorUntilEveryMissionIsLoaded() = runBlocking {
        // Workers fill the first page, so the second orchestrator only shows up on the next one.
        val first = (1..60).joinToString(",") { """{"sessionId":"w$it","updatedAt":${1700001000 - it},"tags":[{"name":"mission-session","metadata":{"role":"worker","missionId":"o1"}}]}""" }
        val daemon = FakeDaemon { method, params ->
            when (method) {
                "daemon.list_available_sessions" -> when (params["endBefore"]?.jsonPrimitive?.content) {
                    null -> """{"sessions":[{"sessionId":"o1","updatedAt":1700001000,"mission":{"state":"running","title":"Checkout"}},$first],"hasMore":true,"nextCursor":1700000900}"""
                    "1700000900" -> """{"sessions":[{"sessionId":"o2","updatedAt":1700000100,"mission":{"state":"paused","title":"Search"}}],"hasMore":false}"""
                    else -> null
                }
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()))
        repo.show()

        val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
        assertEquals(listOf("o1", "o2"), rows.map { it.sessionId })
        val pages = daemon.calls.filter { it.first == "daemon.list_available_sessions" }.take(2).map { it.second }
        assertEquals(listOf(null, "1700000900"), pages.map { it["endBefore"]?.jsonPrimitive?.content })
        assertEquals(true, pages[1].getValue("filter").jsonObject.getValue("missionSessions").jsonPrimitive.boolean)
    }

    @Test
    fun aCursorThatDoesNotMoveOlderEndsTheListWithTheRowsSoFar() = runBlocking {
        val daemon = FakeDaemon { method, params ->
            when (method) {
                "daemon.list_available_sessions" -> when (params["endBefore"]?.jsonPrimitive?.content) {
                    null -> """{"sessions":[{"sessionId":"o1","updatedAt":1700001000,"mission":{"state":"running","title":"Checkout"}}],"hasMore":true,"nextCursor":1700000900}"""
                    else -> """{"sessions":[],"hasMore":true,"nextCursor":1700000900}"""
                }
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
        assertEquals(listOf("o1"), rows.map { it.sessionId })
        delay(200)
        val pages = daemon.calls.filter { it.first == "daemon.list_available_sessions" }
        val polls = pages.count { it.second["endBefore"] == null }
        assertTrue("${pages.size} pages for $polls polls", pages.size <= 2 * polls)
    }

    @Test
    fun moreWithNoCursorEndsTheListAfterOnePage() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[{"sessionId":"o1","updatedAt":1700001000,"mission":{"state":"running","title":"Checkout"}}],"hasMore":true}"""
                else -> """{"sessions":[]}"""
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
        assertEquals(listOf("o1"), rows.map { it.sessionId })
        delay(200)
        assertEquals(listOf(null), daemon.calls.filter { it.first == "daemon.list_available_sessions" }.map { it.second["endBefore"] })
    }

    @Test
    fun aCursorThatMovesNewerEndsTheList() = runBlocking {
        val daemon = FakeDaemon { method, params ->
            when (method) {
                "daemon.list_available_sessions" -> when (params["endBefore"]?.jsonPrimitive?.content) {
                    null -> """{"sessions":[{"sessionId":"o1","updatedAt":1700001000,"mission":{"state":"running","title":"Checkout"}}],"hasMore":true,"nextCursor":1700000900}"""
                    "1700000900" -> """{"sessions":[{"sessionId":"o2","updatedAt":1700000800,"mission":{"state":"paused","title":"Search"}}],"hasMore":true,"nextCursor":1700000950}"""
                    else -> """{"sessions":[{"sessionId":"o3","updatedAt":1700000700,"mission":{"state":"paused","title":"Billing"}}],"hasMore":false}"""
                }
                else -> """{"sessions":[]}"""
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
        assertEquals(listOf("o1", "o2"), rows.map { it.sessionId })
        delay(200)
        val pages = daemon.calls.filter { it.first == "daemon.list_available_sessions" }.map { it.second["endBefore"]?.jsonPrimitive?.content }
        assertEquals(listOf(null, "1700000900"), pages)
    }

    @Test
    fun anEmptyPageWithMoreBehindItIsSkipped() = runBlocking {
        val daemon = FakeDaemon { method, params ->
            when (method) {
                "daemon.list_available_sessions" -> when (params["endBefore"]?.jsonPrimitive?.content) {
                    null -> """{"sessions":[],"hasMore":true,"nextCursor":1700000900}"""
                    "1700000900" -> """{"sessions":[{"sessionId":"o2","updatedAt":1700000100,"mission":{"state":"paused","title":"Search"}}],"hasMore":false}"""
                    else -> null
                }
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
        assertEquals(listOf("o2"), rows.map { it.sessionId })
    }

    @Test
    fun fractionalCursorsKeepMovingOlderAndSendExactEndBefore() = runBlocking {
        val daemon = FakeDaemon { method, params ->
            when (method) {
                "daemon.list_available_sessions" -> when (params["endBefore"]?.jsonPrimitive?.content) {
                    null -> """{"sessions":[{"sessionId":"o1","updatedAt":101,"mission":{"state":"running","title":"First"}}],"hasMore":true,"nextCursor":100.8}"""
                    "100.8" -> """{"sessions":[{"sessionId":"o2","updatedAt":100,"mission":{"state":"paused","title":"Second"}}],"hasMore":true,"nextCursor":100.5}"""
                    "100.5" -> """{"sessions":[{"sessionId":"o3","updatedAt":99,"mission":{"state":"completed","title":"Third"}}],"hasMore":false}"""
                    else -> null
                }
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
        assertEquals(listOf("o1", "o2", "o3"), rows.map { it.sessionId })
        val endBefores = daemon.calls
            .filter { it.first == "daemon.list_available_sessions" }
            .map { it.second["endBefore"] }
        assertEquals(listOf(null, "100.8", "100.5"), endBefores.map { it?.jsonPrimitive?.content })
        assertEquals(listOf(false, false), endBefores.drop(1).map { it!!.jsonPrimitive.isString })
    }

    @Test
    fun anEmptyMachineDoesNotShowAnEmptyListWhileAnotherIsStillLoading() = runBlocking {
        val empty = FakeDaemon { _, _ -> """{"sessions":[]}""" }
        val release = CountDownLatch(1)
        val slow = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> {
                    release.await()
                    missions
                }
                else -> """{"sessions":[]}"""
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("a") to connect(empty), MachineId("b") to connect(slow)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        withTimeout(5_000) { while (empty.calls.none { it.first == "daemon.list_opened_sessions" }) delay(10) }
        delay(200)
        assertEquals(MissionsState.Loading, repo.state.value)

        release.countDown()
        val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
        assertEquals(listOf("o1", "o2", "o3"), rows.map { it.sessionId })
    }

    @Test
    fun aMachineThatFailsBesideOneThatAnswersLeavesTheAnsweredRowsShowing() = runBlocking {
        val ok = FakeDaemon { method, _ -> if (method == "daemon.list_available_sessions") missions else """{"sessions":[]}""" }
        val failing = FakeDaemon { method, _ -> if (method == "daemon.list_available_sessions") null else """{"sessions":[]}""" }
        val repo = MissionsRepository(repoScope, MutableStateFlow(mapOf(MachineId("a") to connect(ok), MachineId("b") to connect(failing))), flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        withTimeout(5_000) { while (listOf(ok, failing).any { daemon -> daemon.calls.none { it.first == "daemon.list_opened_sessions" } }) delay(10) }
        delay(200)
        assertEquals(listOf("o1", "o2", "o3"), (repo.state.value as MissionsState.Loaded).missions.map { it.sessionId })
    }

    @Test
    fun anEmptyMachineBesideOneThatFailsShowsTheFailureInsteadOfNoMissions() = runBlocking {
        val empty = FakeDaemon { _, _ -> """{"sessions":[]}""" }
        val failing = FakeDaemon { method, _ -> if (method == "daemon.list_available_sessions") null else """{"sessions":[]}""" }
        val repo = MissionsRepository(repoScope, MutableStateFlow(mapOf(MachineId("a") to connect(empty), MachineId("b") to connect(failing))), flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        withTimeout(5_000) { while (listOf(empty, failing).any { daemon -> daemon.calls.none { it.first == "daemon.list_opened_sessions" } }) delay(10) }
        delay(200)
        assertEquals(MissionsState.Failed, repo.state.value)
    }

    @Test
    fun aWorkerWaitingOnAQuestionIsToldApartFromOneWaitingOnApproval() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> missions
                "daemon.list_opened_sessions" -> """{"sessions":[
                    {"sessionId":"w1","updatedAt":1,"workingState":"waiting_for_tool_confirmation","pendingPermissionRequestCount":1,"pendingAskUserRequestCount":1},
                    {"sessionId":"w2","updatedAt":1,"workingState":"waiting_for_tool_confirmation","pendingAskUserRequestCount":1},
                    {"sessionId":"w3","updatedAt":1,"workingState":"idle"}
                ]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)
        repo.show()

        assertEquals(mapOf(SessionKey(MachineId("box"), "w1") to WorkerWait.Approval, SessionKey(MachineId("box"), "w2") to WorkerWait.Question), repo.waits.await { it.isNotEmpty() })
    }

    @Test
    fun nothingIsAskedWhileNoMissionsScreenIsShown() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> missions
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 100.milliseconds)
        delay(400)
        assertEquals(emptyList<String>(), daemon.calls.map { it.first })

        val hide = repo.show()
        repo.state.await { it is MissionsState.Loaded }
        hide()
        delay(200)
        val asked = daemon.calls.size
        repo.refresh()
        delay(400)
        assertEquals(asked, daemon.calls.size)
    }

    @Test
    fun aFailedPollKeepsTheLastRowsAndRefreshAsksAgain() = runBlocking {
        val polls = AtomicInteger()
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> if (polls.incrementAndGet() == 2) null else missions
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)
        repo.show()
        repo.state.await { it is MissionsState.Loaded }

        repo.refresh()
        withTimeout(5_000) { while (polls.get() < 2) delay(10) }
        delay(100)
        assertEquals(3, (repo.state.value as MissionsState.Loaded).missions.size)

        connections.value = emptyMap()
        repo.state.await { it == MissionsState.NoMachine }
        Unit
    }

    @Test
    fun openingMissionControlPollsPageOneOnceEvenWhenFollowWakesImmediately() = runBlocking {
        val holdFirstPage = CountDownLatch(1)
        val askedFirstPage = CountDownLatch(1)
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> {
                    askedFirstPage.countDown()
                    holdFirstPage.await(5, TimeUnit.SECONDS)
                    """{"sessions":[{"sessionId":"o1","updatedAt":1700001000,"mission":{"state":"running","title":"Checkout"}}],"hasMore":true}"""
                }
                else -> """{"sessions":[]}"""
            }
        }
        val inline = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        }
        val immediateScope = CoroutineScope(SupervisorJob() + inline)
        try {
            val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
            val repo = MissionsRepository(immediateScope, connections, flowOf(emptyMap()), interval = 60.seconds)
            // Arm owing while hidden so refreshing turns false once the open poll has settled.
            repo.refresh()
            assertTrue(repo.refreshing.value)

            repo.show()
            assertTrue(askedFirstPage.await(5, TimeUnit.SECONDS))
            holdFirstPage.countDown()

            repo.refreshing.await { !it }
            val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
            assertEquals(listOf("o1"), rows.map { it.sessionId })
            assertEquals(
                listOf(null),
                daemon.calls.filter { it.first == "daemon.list_available_sessions" }.map { it.second["endBefore"] },
            )
        } finally {
            holdFirstPage.countDown()
            immediateScope.cancel()
        }
    }

    @Test
    fun aRefreshDuringShowsFirstPagePollTriggersASecondPoll() = runBlocking {
        val holdFirst = CountDownLatch(1)
        val firstAsked = CountDownLatch(1)
        val secondAsked = CountDownLatch(1)
        val polls = AtomicInteger()
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> {
                    when (polls.incrementAndGet()) {
                        1 -> {
                            firstAsked.countDown()
                            holdFirst.await(5, TimeUnit.SECONDS)
                        }
                        2 -> secondAsked.countDown()
                    }
                    """{"sessions":[{"sessionId":"o1","updatedAt":1700001000,"mission":{"state":"running","title":"Checkout"}}],"hasMore":false}"""
                }
                else -> """{"sessions":[]}"""
            }
        }
        val inline = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        }
        val immediateScope = CoroutineScope(SupervisorJob() + inline)
        try {
            val connections = MutableStateFlow(mapOf(MachineId("box") to connect(daemon)))
            val repo = MissionsRepository(immediateScope, connections, flowOf(emptyMap()), interval = 60.seconds)

            repo.show()
            assertTrue(firstAsked.await(5, TimeUnit.SECONDS))
            repo.refresh()
            assertTrue(repo.refreshing.value)
            holdFirst.countDown()

            assertTrue(secondAsked.await(5, TimeUnit.SECONDS))
            repo.refreshing.await { !it }
            val rows = (repo.state.await { it is MissionsState.Loaded } as MissionsState.Loaded).missions
            assertEquals(listOf("o1"), rows.map { it.sessionId })
            assertEquals(
                listOf(null, null),
                daemon.calls.filter { it.first == "daemon.list_available_sessions" }.map { it.second["endBefore"] },
            )
        } finally {
            holdFirst.countDown()
            immediateScope.cancel()
        }
    }

    @Test
    fun hidingAShowHandleTwiceDoesNotBlockALaterShow() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> missions
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> "{}"
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repo = MissionsRepository(repoScope, connections, flowOf(emptyMap()), interval = 60.seconds)

        val hide = repo.show()
        hide()
        hide()

        connections.value = mapOf(MachineId("box") to connect(daemon))
        val hideAgain = repo.show()
        try {
            val loaded = withTimeout(1_000) { repo.state.first { it is MissionsState.Loaded } } as MissionsState.Loaded
            assertEquals(3, loaded.missions.size)
        } finally {
            hideAgain()
        }
    }
}
