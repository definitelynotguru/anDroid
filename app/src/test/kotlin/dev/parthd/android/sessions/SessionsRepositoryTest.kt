package dev.parthd.android.sessions

import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.RecordingDebugLog
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ServerRequestHandlers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A daemon on a direct socket. [methods] answers each request by name with a result object, or
 * null for an error response.
 */
private class FakeDaemon(private val methods: (String, JsonObject) -> String?) : WebSocketListener() {
    val calls = ConcurrentLinkedQueue<Pair<String, JsonObject>>()

    @Volatile
    var socket: WebSocket? = null

    fun notify(method: String, params: String) {
        checkNotNull(socket).send("""{"jsonrpc":"2.0","type":"notification","method":"$method","params":$params}""")
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
        val id = frame["id"]?.jsonPrimitive?.content ?: return
        val method = frame["method"]?.jsonPrimitive?.content ?: return
        val params = frame["params"]?.jsonObject ?: JsonObject(emptyMap())
        if (method == "daemon.authenticate") {
            socket = webSocket
            webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","result":{"userId":"user_1","orgId":"org_1"}}""")
            return
        }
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
class SessionsRepositoryTest {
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

    private suspend fun SessionsRepository.awaitLoaded(predicate: (List<ProjectGroup>) -> Boolean) = withTimeout(5_000) {
        (state.first { it is SessionsState.Loaded && predicate(it.groups) } as SessionsState.Loaded).groups
    }

    @Test
    fun pagesAreFollowedOpenedSessionsRefreshAndAFailingMachineLeavesTheOtherAlone() = runBlocking {
        val openedPolls = AtomicInteger()
        val box = FakeDaemon { method, params ->
            when (method) {
                "daemon.list_available_sessions" -> when (params["endBefore"]?.jsonPrimitive?.longOrNull) {
                    null -> """{"sessions":[
                        {"sessionId":"s1","updatedAt":1700000900,"title":"First page","cwd":"/work/alpha"},
                        {"sessionId":"s1-child","updatedAt":1700000950,"title":"Child","cwd":"/work/alpha","callingSessionId":"s1"}
                        ],"hasMore":true,"nextCursor":1700000800}"""
                    1700000800L -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000700,"title":"Second page","cwd":"/work/beta"}],"hasMore":false,"nextCursor":null}"""
                    else -> null
                }
                "daemon.list_opened_sessions" -> if (openedPolls.incrementAndGet() == 1) {
                    """{"sessions":[]}"""
                } else {
                    """{"sessions":[{"sessionId":"s2","updatedAt":1700001000,"workingState":"waiting_for_tool_confirmation","title":"Second page","cwd":"/work/beta","pendingPermissionRequestCount":1}]}"""
                }
                else -> null
            }
        }
        val broken = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"b1","updatedAt":1700000500,"workingState":"thinking","title":"Live only","cwd":"/srv/gamma"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val debug = RecordingDebugLog()
        val repository = SessionsRepository(
            scope = repoScope,
            connections = connections,
            machineNames = MutableStateFlow(mapOf(MachineId("box") to "Box", MachineId("broken") to "Broken")),
            debug = debug,
            openedInterval = 200.milliseconds,
        )
        assertEquals(SessionsState.NoMachine, repository.state.value)

        connections.value = mapOf(MachineId("box") to connect(box), MachineId("broken") to connect(broken))

        val groups = repository.awaitLoaded { groups ->
            groups.any { it.machineId == MachineId("broken") } && groups.any { g -> g.sessions.any { it.status == SessionStatus.WaitingForYou } }
        }
        assertEquals(
            listOf(
                ProjectGroup(MachineId("box"), "Box", "/work/beta", "beta", listOf(SessionSummary("s2", MachineId("box"), "Second page", SessionStatus.WaitingForYou, "/work/beta", 1700001000))),
                ProjectGroup(MachineId("box"), "Box", "/work/alpha", "alpha", listOf(SessionSummary("s1", MachineId("box"), "First page", SessionStatus.Idle, "/work/alpha", 1700000900))),
                ProjectGroup(MachineId("broken"), "Broken", "/srv/gamma", "gamma", listOf(SessionSummary("b1", MachineId("broken"), "Live only", SessionStatus.Working, "/srv/gamma", 1700000500))),
            ),
            groups,
        )
        // Available is fetched once per Ready, in two pages; opened keeps polling.
        assertEquals(2, box.calls.count { it.first == "daemon.list_available_sessions" })
        assertTrue(openedPolls.get() >= 2)
        val failure = debug.entries.first { it.category == Category.Sessions && it.message == "available failed" }
        assertEquals("Broken", failure.machine)

        connections.value = connections.value - MachineId("box")
        val away = repository.awaitLoaded { groups -> groups.filter { it.machineId == MachineId("box") }.flatMap { it.sessions }.all { it.status == SessionStatus.Offline } }
        assertEquals(
            listOf(MachineId("box") to SessionStatus.Offline, MachineId("box") to SessionStatus.Offline, MachineId("broken") to SessionStatus.Working),
            away.flatMap { g -> g.sessions.map { it.machineId to it.status } },
        )
    }

    @Test
    fun aReconnectedMachineShowsItsKeptListOfflineUntilTheNewConnectionLists() = runBlocking {
        val first = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Running","cwd":"/work/alpha"}],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"workingState":"thinking","title":"Running","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(repoScope, connections, MutableStateFlow(mapOf(MachineId("box") to "Box")), openedInterval = 100.milliseconds)
        connections.value = mapOf(MachineId("box") to connect(first))
        repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.any { it.status == SessionStatus.Working } }
        connections.value = emptyMap()
        repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.all { it.status == SessionStatus.Offline } }

        connections.value = mapOf(MachineId("box") to connect(FakeDaemon { _, _ -> null }))
        delay(500)
        val shown = (repository.state.value as SessionsState.Loaded).groups.flatMap { it.sessions }
        assertEquals(listOf("s2" to SessionStatus.Offline), shown.map { it.id to it.status })
    }

    @Test
    fun aReconnectWhoseListingsBothFailKeepsTheOpenedOnlySessions() = runBlocking {
        val first = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Old","cwd":"/work/alpha"}],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s3","updatedAt":1700000300,"workingState":"idle","title":"Just made","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(repoScope, connections, MutableStateFlow(mapOf(MachineId("box") to "Box")), openedInterval = 100.milliseconds)
        connections.value = mapOf(MachineId("box") to connect(first))
        repository.awaitLoaded { groups -> ids(groups).toSet() == setOf("s1", "s3") }
        connections.value = emptyMap()
        repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.all { it.status == SessionStatus.Offline } }

        val failing = FakeDaemon { _, _ -> null }
        connections.value = mapOf(MachineId("box") to connect(failing))
        withTimeout(5_000) { while (failing.calls.count { it.first == "daemon.list_opened_sessions" } < 3) delay(10) }
        val shown = (repository.state.value as SessionsState.Loaded).groups.flatMap { it.sessions }
        assertEquals(setOf("s1" to SessionStatus.Offline, "s3" to SessionStatus.Offline), shown.map { it.id to it.status }.toSet())
    }

    @Test
    fun aReconnectWhoseOpenedListingFailsKeepsTheOpenedOnlySessionsPastItsFirstPage() = runBlocking {
        val first = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Old","cwd":"/work/alpha"}],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s3","updatedAt":1700000300,"workingState":"idle","title":"Just made","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(repoScope, connections, MutableStateFlow(mapOf(MachineId("box") to "Box")), openedInterval = 100.milliseconds)
        connections.value = mapOf(MachineId("box") to connect(first))
        repository.awaitLoaded { groups -> ids(groups).toSet() == setOf("s1", "s3") }
        connections.value = emptyMap()
        repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.all { it.status == SessionStatus.Offline } }

        val openedFails = FakeDaemon { method, _ ->
            if (method == "daemon.list_available_sessions") """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Old","cwd":"/work/alpha"}],"hasMore":false}""" else null
        }
        connections.value = mapOf(MachineId("box") to connect(openedFails))
        withTimeout(5_000) { while (openedFails.calls.count { it.first == "daemon.list_opened_sessions" } < 3) delay(10) }
        val shown = (repository.state.value as SessionsState.Loaded).groups.flatMap { it.sessions }
        assertEquals(setOf("s1" to SessionStatus.Offline, "s3" to SessionStatus.Offline), shown.map { it.id to it.status }.toSet())
    }

    @Test
    fun aRenameOnAKeptListLeavesItsRowsOffline() = runBlocking {
        val first = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Running","cwd":"/work/alpha"}],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"workingState":"thinking","title":"Running","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(repoScope, connections, MutableStateFlow(mapOf(MachineId("box") to "Box")), openedInterval = 100.milliseconds)
        connections.value = mapOf(MachineId("box") to connect(first))
        repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.any { it.status == SessionStatus.Working } }
        connections.value = emptyMap()
        repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.all { it.status == SessionStatus.Offline } }
        val failing = FakeDaemon { _, _ -> null }
        connections.value = mapOf(MachineId("box") to connect(failing))
        withTimeout(5_000) { while (failing.calls.count { it.first == "daemon.list_opened_sessions" } < 2) delay(10) }

        repository.markRenamed(SessionKey(MachineId("box"), "s2"), "Renamed")

        val shown = repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.any { it.title == "Renamed" } }.flatMap { it.sessions }
        assertEquals(listOf("s2" to SessionStatus.Offline), shown.map { it.id to it.status })
    }

    @Test
    fun aSessionListedOnlyAsOpenedStaysWhenItsMachineDrops() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Old","cwd":"/work/alpha"}],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s3","updatedAt":1700000300,"workingState":"idle","title":"Just made","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(repoScope, connections, MutableStateFlow(mapOf(MachineId("box") to "Box")), openedInterval = 100.milliseconds)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { groups -> ids(groups).toSet() == setOf("s1", "s3") }

        connections.value = emptyMap()
        val kept = repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.all { it.status == SessionStatus.Offline } }
        assertEquals(setOf("s1", "s3"), ids(kept).toSet())
    }

    @Test
    fun aSignOutThatClearsTheAccountBeforeTheLinksKeepsNoListForTheNextSignIn() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Old","cwd":"/work/alpha"}],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val names = MutableStateFlow(mapOf(MachineId("box") to "Box"))
        val repository = SessionsRepository(repoScope, connections, names, openedInterval = 100.milliseconds)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { groups -> ids(groups) == listOf("s1") }

        names.value = emptyMap()
        delay(100)
        connections.value = emptyMap()
        delay(100)
        names.value = mapOf(MachineId("box") to "Box")
        delay(300)
        assertEquals(SessionsState.NoMachine, repository.state.value)
    }

    @Test
    fun aMachineThatDropsKeepsItsLastListUntilItLeavesTheAccount() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[
                    {"sessionId":"s1","updatedAt":1700000100,"title":"Stopwatch test","cwd":"/work/alpha"},
                    {"sessionId":"s2","updatedAt":1700000200,"title":"Running","cwd":"/work/alpha"}
                    ],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"workingState":"thinking","title":"Running","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val names = MutableStateFlow(mapOf(MachineId("box") to "Box"))
        val repository = SessionsRepository(repoScope, connections, names, openedInterval = 100.milliseconds)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.any { it.status == SessionStatus.Working } }

        connections.value = emptyMap()
        val kept = repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.none { it.status == SessionStatus.Working } }
        assertEquals(listOf("s2" to SessionStatus.Offline, "s1" to SessionStatus.Offline), kept.flatMap { g -> g.sessions.map { it.id to it.status } })

        names.value = emptyMap()
        assertEquals(SessionsState.NoMachine, withTimeout(5_000) { repository.state.first { it == SessionsState.NoMachine } })
    }

    @Test
    fun storedSessionsRefreshWhileTheMachineStaysReady() = runBlocking {
        val availableCalls = AtomicInteger()
        val openedCalls = AtomicInteger()
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> if (availableCalls.incrementAndGet() == 1) {
                    """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Old","cwd":"/work/alpha"}],"hasMore":false}"""
                } else {
                    """{"sessions":[
                        {"sessionId":"s3","updatedAt":1700000300,"title":"Started in the terminal","cwd":"/work/alpha"},
                        {"sessionId":"s2","updatedAt":1700000200,"title":"Was open","cwd":"/work/alpha"},
                        {"sessionId":"s1","updatedAt":1700000100,"title":"Renamed","cwd":"/work/alpha"}
                        ],"hasMore":false}"""
                }
                "daemon.list_opened_sessions" -> if (openedCalls.incrementAndGet() == 1) {
                    """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"workingState":"thinking","title":"Was open","cwd":"/work/alpha"}]}"""
                } else {
                    """{"sessions":[]}"""
                }
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(
            repoScope,
            connections,
            MutableStateFlow(emptyMap()),
            openedInterval = 100.milliseconds,
            availableInterval = 60.seconds,
        )
        val seen = ConcurrentLinkedQueue<SessionsState>()
        val recorder = repoScope.launch { repository.state.collect { seen += it } }
        connections.value = mapOf(MachineId("box") to connect(daemon))

        val groups = repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.size == 3 }
        recorder.cancel()
        val shownIds = seen.filterIsInstance<SessionsState.Loaded>().map { state -> state.groups.flatMap { g -> g.sessions.map { it.id } }.toSet() }
        // The opened-only session never blinks out between leaving the opened list and the stored refresh.
        assertTrue(shownIds.toString(), shownIds.dropWhile { "s2" !in it }.all { "s2" in it })
        assertEquals(
            listOf(
                SessionSummary("s3", MachineId("box"), "Started in the terminal", SessionStatus.Idle, "/work/alpha", 1700000300),
                SessionSummary("s2", MachineId("box"), "Was open", SessionStatus.Idle, "/work/alpha", 1700000200),
                SessionSummary("s1", MachineId("box"), "Renamed", SessionStatus.Idle, "/work/alpha", 1700000100),
            ),
            groups.single().sessions,
        )
    }

    @Test
    fun theFirstPageShowsWhileLaterPagesLoad() = runBlocking {
        val secondPage = CountDownLatch(1)
        val daemon = FakeDaemon { method, params ->
            when (method) {
                "daemon.list_available_sessions" -> if (params["endBefore"] == null) {
                    """{"sessions":[{"sessionId":"s1","updatedAt":1700000900,"title":"First page","cwd":"/work/alpha"}],"hasMore":true,"nextCursor":1700000800}"""
                } else {
                    secondPage.await(5, TimeUnit.SECONDS)
                    """{"sessions":[{"sessionId":"s2","updatedAt":1700000700,"title":"Second page","cwd":"/work/beta"}],"hasMore":false,"nextCursor":null}"""
                }
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(repoScope, connections, MutableStateFlow(emptyMap()))
        connections.value = mapOf(MachineId("box") to connect(daemon))

        val first = repository.awaitLoaded { it.isNotEmpty() }
        assertEquals(listOf("s1"), first.flatMap { g -> g.sessions.map { it.id } })
        secondPage.countDown()
        val all = repository.awaitLoaded { groups -> groups.size == 2 }
        assertEquals(listOf("s1", "s2"), all.flatMap { g -> g.sessions.map { it.id } })
    }

    @Test
    fun refreshFetchesBothListsAtOnceAndStampsTheUpdate() = runBlocking {
        val availableCalls = AtomicInteger()
        val openedCalls = AtomicInteger()
        val box = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> {
                    availableCalls.incrementAndGet()
                    """{"sessions":[{"sessionId":"s1","updatedAt":1700000900,"title":"One","cwd":"/work/alpha"}],"hasMore":false,"nextCursor":null}"""
                }
                "daemon.list_opened_sessions" -> {
                    openedCalls.incrementAndGet()
                    """{"sessions":[]}"""
                }
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(
            scope = repoScope,
            connections = connections,
            machineNames = MutableStateFlow(mapOf(MachineId("box") to "Box")),
            openedInterval = 1_000.seconds,
            availableInterval = 1_000.seconds,
            clock = { 42_000L },
        )
        repository.refresh()
        assertEquals(false, repository.refreshing.value)

        connections.value = mapOf(MachineId("box") to connect(box))
        repository.awaitLoaded { it.isNotEmpty() }
        assertEquals(42_000L, withTimeout(5_000) { repository.updatedAt.first { it != null } })
        val opened = openedCalls.get()
        val available = availableCalls.get()

        repository.refresh()
        assertTrue(repository.refreshing.value)
        withTimeout(5_000) { repository.refreshing.first { !it } }
        assertEquals(opened + 1, openedCalls.get())
        assertEquals(available + 1, availableCalls.get())

        connections.value = emptyMap()
        assertEquals(null, withTimeout(5_000) { repository.updatedAt.first { it == null } })
    }

    @Test
    fun refreshingWaitsForTheSlowestMachine() = runBlocking {
        val held = CountDownLatch(1)
        val holdSlow = AtomicBoolean(false)
        val fastAvailable = AtomicInteger()
        fun daemon(onOpened: () -> Unit, onAvailable: () -> Unit = {}) = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> {
                    onAvailable()
                    """{"sessions":[],"hasMore":false,"nextCursor":null}"""
                }
                "daemon.list_opened_sessions" -> {
                    onOpened()
                    """{"sessions":[]}"""
                }
                else -> null
            }
        }
        val fast = daemon(onOpened = {}, onAvailable = { fastAvailable.incrementAndGet() })
        val slow = daemon(onOpened = { if (holdSlow.get()) held.await(10, TimeUnit.SECONDS) })
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(
            scope = repoScope,
            connections = connections,
            machineNames = MutableStateFlow(emptyMap()),
            openedInterval = 1_000.seconds,
            availableInterval = 1_000.seconds,
        )
        connections.value = mapOf(MachineId("fast") to connect(fast), MachineId("slow") to connect(slow))
        repository.awaitLoaded { true }
        withTimeout(5_000) { while (fastAvailable.get() < 1 || slow.calls.none { it.first == "daemon.list_available_sessions" }) delay(10) }
        delay(100)

        holdSlow.set(true)
        repository.refresh()
        withTimeout(5_000) { while (fastAvailable.get() < 2) delay(10) }
        delay(200)
        assertTrue("the slow machine has not answered yet", repository.refreshing.value)

        held.countDown()
        withTimeout(5_000) { repository.refreshing.first { !it } }
        Unit
    }

    @Test
    fun aFailedRefreshStillEndsAndLeavesTheStampAlone() = runBlocking {
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(
            scope = repoScope,
            connections = connections,
            machineNames = MutableStateFlow(emptyMap()),
            openedInterval = 1_000.seconds,
            availableInterval = 1_000.seconds,
        )
        repository.refresh()
        assertEquals(false, repository.refreshing.value)

        val broken = FakeDaemon { method, _ ->
            if (method == "daemon.list_available_sessions") """{"sessions":[],"hasMore":false,"nextCursor":null}""" else null
        }
        connections.value = mapOf(MachineId("box") to connect(broken))
        repository.awaitLoaded { true }
        repository.refresh()
        assertTrue(repository.refreshing.value)
        withTimeout(5_000) { repository.refreshing.first { !it } }
        assertEquals(null, repository.updatedAt.value)
        assertTrue(broken.calls.count { it.first == "daemon.list_opened_sessions" } >= 2)
    }

    /** s1 and s2 at first; every later page holds only s2, as when s1 has fallen past the newest page. */
    private fun pagesThatDropS1(availableCalls: AtomicInteger) = FakeDaemon { method, _ ->
        when (method) {
            "daemon.list_available_sessions" -> if (availableCalls.incrementAndGet() == 1) {
                """{"sessions":[
                    {"sessionId":"s2","updatedAt":1700000200,"title":"Kept","cwd":"/work/alpha"},
                    {"sessionId":"s1","updatedAt":1700000100,"title":"Archived","cwd":"/work/alpha"}
                    ],"hasMore":false}"""
            } else {
                """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Kept","cwd":"/work/alpha"}],"hasMore":true,"nextCursor":1700000200}"""
            }
            "daemon.list_opened_sessions" -> """{"sessions":[]}"""
            else -> null
        }
    }

    private fun quietRepository(connections: MutableStateFlow<Map<MachineId, ReadyStretch>>) = SessionsRepository(
        scope = repoScope,
        connections = connections,
        machineNames = MutableStateFlow(emptyMap()),
        openedInterval = 1_000.seconds,
        availableInterval = 1_000.seconds,
    )

    private fun ids(groups: List<ProjectGroup>) = groups.flatMap { g -> g.sessions.map { it.id } }

    private fun SessionsRepository.shownIds() = ids((state.value as SessionsState.Loaded).groups)

    private suspend fun SessionsRepository.refreshAndWait() {
        refresh()
        withTimeout(5_000) { refreshing.first { !it } }
        delay(100)
    }

    @Test
    fun anArchivedSessionLeftOutOfTheNextPageStaysOffHome() = runBlocking {
        val availableCalls = AtomicInteger()
        val daemon = pagesThatDropS1(availableCalls)
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s2", "s1") }

        repository.markArchived(SessionKey(MachineId("elsewhere"), "s1"), "2026-10-26T15:00:00Z")
        delay(100)
        assertEquals(listOf("s2", "s1"), repository.shownIds())

        repository.markArchived(SessionKey(MachineId("box"), "s1"), "2026-10-26T15:00:00Z")
        repository.awaitLoaded { ids(it) == listOf("s2") }
        repository.refreshAndWait()
        repository.refreshAndWait()
        assertEquals(3, availableCalls.get())
        assertEquals(listOf("s2"), repository.shownIds())
    }

    @Test
    fun eachArchiveEventIsPassedOnWithItsMachine() = runBlocking {
        val changes = ConcurrentLinkedQueue<Pair<SessionKey, String?>>()
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(
            scope = repoScope,
            connections = connections,
            machineNames = MutableStateFlow(emptyMap()),
            openedInterval = 1_000.seconds,
            availableInterval = 1_000.seconds,
            onArchiveChanged = { key, archivedAt -> changes += key to archivedAt },
        )
        val daemon = pagesThatDropS1(AtomicInteger())
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s2", "s1") }

        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s1","archivedAt":"2026-10-26T15:00:00Z"}""")
        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s1"}""")
        withTimeout(5_000) { while (changes.size < 2) delay(10) }
        assertEquals(listOf(SessionKey(MachineId("box"), "s1") to "2026-10-26T15:00:00Z", SessionKey(MachineId("box"), "s1") to null), changes.toList())
    }

    @Test
    fun theArchiveEventAloneTakesTheSessionOffHomeAndAnUnarchiveBringsItBack() = runBlocking {
        val availableCalls = AtomicInteger()
        val daemon = pagesThatDropS1(availableCalls)
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s2", "s1") }

        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s1","archivedAt":"2026-10-26T15:00:00Z"}""")
        repository.awaitLoaded { ids(it) == listOf("s2") }
        repository.refreshAndWait()
        assertEquals(2, availableCalls.get())
        assertEquals(listOf("s2"), repository.shownIds())

        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s1"}""")
        assertEquals(listOf("s2", "s1"), ids(repository.awaitLoaded { ids(it) == listOf("s2", "s1") }))
    }

    @Test
    fun aRenameOrArchiveWhileAPageIsFetchedOutlivesTheStalePage() = runBlocking {
        val availableCalls = AtomicInteger()
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> {
                    if (availableCalls.incrementAndGet() > 1) {
                        asked.countDown()
                        answer.await(5, TimeUnit.SECONDS)
                    }
                    """{"sessions":[
                        {"sessionId":"s2","updatedAt":1700000200,"title":"Archived meanwhile","cwd":"/work/alpha"},
                        {"sessionId":"s1","updatedAt":1700000100,"title":"Old","cwd":"/work/alpha"}
                        ],"hasMore":false}"""
                }
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"workingState":"idle","title":"Old","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s2", "s1") }

        repository.refresh()
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        repository.markRenamed(SessionKey(MachineId("box"), "s1"), "New")
        repository.markArchived(SessionKey(MachineId("box"), "s2"), "2026-10-26T15:00:00Z")
        repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.map { it.title } == listOf("New") }
        answer.countDown()
        withTimeout(5_000) { repository.refreshing.first { !it } }
        delay(100)
        assertEquals(listOf("New"), (repository.state.value as SessionsState.Loaded).groups.flatMap { g -> g.sessions.map { it.title } })
    }

    @Test
    fun aRenameOrArchiveWhileTheFirstPagesLoadHoldsOnceTheLastPageLands() = runBlocking {
        val availableCalls = AtomicInteger()
        val secondAsked = CountDownLatch(1)
        val secondAnswer = CountDownLatch(1)
        val daemonTitle = AtomicReference("Old open")
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> when (availableCalls.incrementAndGet()) {
                    1 -> """{"sessions":[
                        {"sessionId":"s3","updatedAt":1700000400,"title":"Old open","cwd":"/work/alpha"},
                        {"sessionId":"s1","updatedAt":1700000300,"title":"Archived meanwhile","cwd":"/work/alpha"}
                        ],"hasMore":true,"nextCursor":1700000300}"""
                    2 -> {
                        secondAsked.countDown()
                        secondAnswer.await(5, TimeUnit.SECONDS)
                        """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Second page","cwd":"/work/alpha"}],"hasMore":false}"""
                    }
                    else -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Second page","cwd":"/work/alpha"}],"hasMore":true,"nextCursor":1700000200}"""
                }
                "daemon.list_opened_sessions" ->
                    """{"sessions":[{"sessionId":"s3","updatedAt":1700000400,"workingState":"idle","title":"${daemonTitle.get()}","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s3", "s1") }
        assertTrue(secondAsked.await(5, TimeUnit.SECONDS))

        daemonTitle.set("New open")
        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s1","archivedAt":"2026-10-26T15:00:00Z"}""")
        repository.markRenamed(SessionKey(MachineId("box"), "s3"), "New open")
        repository.awaitLoaded { groups -> titles(groups) == listOf("s3" to "New open") }
        secondAnswer.countDown()
        repository.awaitLoaded { ids(it).contains("s2") }
        delay(100)
        assertEquals(listOf("s3" to "New open", "s2" to "Second page"), titles(repository.loadedGroups()))

        repository.refreshAndWait()
        repository.refreshAndWait()
        assertEquals(4, availableCalls.get())
        assertEquals(listOf("s3" to "New open", "s2" to "Second page"), titles(repository.loadedGroups()))
    }

    @Test
    fun aRenameOfAStoredSessionWhileTheFirstPagesLoadHoldsOnceTheLastPageLands() = runBlocking {
        val availableCalls = AtomicInteger()
        val secondAsked = CountDownLatch(1)
        val secondAnswer = CountDownLatch(1)
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> when (availableCalls.incrementAndGet()) {
                    1 -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000300,"title":"Old stored","cwd":"/work/alpha"}],"hasMore":true,"nextCursor":1700000300}"""
                    2 -> {
                        secondAsked.countDown()
                        secondAnswer.await(5, TimeUnit.SECONDS)
                        """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Second page","cwd":"/work/alpha"}],"hasMore":false}"""
                    }
                    else -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Second page","cwd":"/work/alpha"}],"hasMore":true,"nextCursor":1700000200}"""
                }
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s1") }
        assertTrue(secondAsked.await(5, TimeUnit.SECONDS))

        repository.markRenamed(SessionKey(MachineId("box"), "s1"), "New stored")
        repository.awaitLoaded { groups -> titles(groups) == listOf("s1" to "New stored") }
        secondAnswer.countDown()
        repository.awaitLoaded { ids(it).contains("s2") }
        delay(100)
        assertEquals(listOf("s1" to "New stored", "s2" to "Second page"), titles(repository.loadedGroups()))

        repository.refreshAndWait()
        repository.refreshAndWait()
        assertEquals(4, availableCalls.get())
        assertEquals(listOf("s1" to "New stored", "s2" to "Second page"), titles(repository.loadedGroups()))
    }

    @Test
    fun anArchiveWhileTheFirstPagesLoadHoldsWhenTheLastPageFailsAndTheRetryLeavesItOut() = runBlocking {
        val availableCalls = AtomicInteger()
        val secondAsked = CountDownLatch(1)
        val secondAnswer = CountDownLatch(1)
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> when (availableCalls.incrementAndGet()) {
                    1 -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000300,"title":"Archived meanwhile","cwd":"/work/alpha"}],"hasMore":true,"nextCursor":1700000300}"""
                    2 -> {
                        secondAsked.countDown()
                        secondAnswer.await(5, TimeUnit.SECONDS)
                        null
                    }
                    3 -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Kept","cwd":"/work/alpha"}],"hasMore":false}"""
                    else -> """{"sessions":[{"sessionId":"s2","updatedAt":1700000200,"title":"Kept","cwd":"/work/alpha"}],"hasMore":true,"nextCursor":1700000200}"""
                }
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000300,"workingState":"idle","title":"Archived meanwhile","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s1") }
        assertTrue(secondAsked.await(5, TimeUnit.SECONDS))

        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s1","archivedAt":"2026-10-26T15:00:00Z"}""")
        repository.awaitLoaded { it.isEmpty() }
        secondAnswer.countDown()
        delay(200)
        assertEquals(emptyList<String>(), repository.shownIds())

        repository.refreshAndWait()
        assertEquals(3, availableCalls.get())
        assertEquals(listOf("s2"), repository.shownIds())
        repository.refreshAndWait()
        assertEquals(4, availableCalls.get())
        assertEquals(listOf("s2"), repository.shownIds())
    }

    @Test
    fun anArchiveAndARenameBeforeTheFirstAnswerHoldWhenTheFirstListingFailsAndAfterTheRetry() = runBlocking {
        val availableCalls = AtomicInteger()
        val firstAsked = CountDownLatch(1)
        val firstAnswer = CountDownLatch(1)
        val openTitle = AtomicReference("Old open")
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> when (availableCalls.incrementAndGet()) {
                    1 -> {
                        firstAsked.countDown()
                        firstAnswer.await(5, TimeUnit.SECONDS)
                        null
                    }
                    2 -> """{"sessions":[
                        {"sessionId":"s3","updatedAt":1700000400,"title":"New open","cwd":"/work/alpha"},
                        {"sessionId":"s2","updatedAt":1700000200,"title":"Kept","cwd":"/work/alpha"}
                        ],"hasMore":false}"""
                    else -> """{"sessions":[
                        {"sessionId":"s3","updatedAt":1700000400,"title":"New open","cwd":"/work/alpha"},
                        {"sessionId":"s2","updatedAt":1700000200,"title":"Kept","cwd":"/work/alpha"}
                        ],"hasMore":true,"nextCursor":1700000200}"""
                }
                "daemon.list_opened_sessions" -> """{"sessions":[
                    {"sessionId":"s3","updatedAt":1700000400,"workingState":"idle","title":"${openTitle.get()}","cwd":"/work/alpha"},
                    {"sessionId":"s1","updatedAt":1700000300,"workingState":"idle","title":"Archived early","cwd":"/work/alpha"}
                    ]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        assertTrue(firstAsked.await(5, TimeUnit.SECONDS))

        openTitle.set("New open")
        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s1","archivedAt":"2026-10-26T15:00:00Z"}""")
        repository.markRenamed(SessionKey(MachineId("box"), "s3"), "New open")
        delay(200)
        firstAnswer.countDown()
        repository.awaitLoaded { true }
        delay(100)
        assertEquals(listOf("s3" to "New open"), titles(repository.loadedGroups()))

        repository.refreshAndWait()
        assertEquals(2, availableCalls.get())
        assertEquals(listOf("s3" to "New open", "s2" to "Kept"), titles(repository.loadedGroups()))
        repository.refreshAndWait()
        assertEquals(3, availableCalls.get())
        assertEquals(listOf("s3" to "New open", "s2" to "Kept"), titles(repository.loadedGroups()))
    }

    @Test
    fun fractionalNextCursorIsSentVerbatimAsEndBeforeOnTheNextPage() = runBlocking {
        val daemon = FakeDaemon { method, params ->
            when (method) {
                "daemon.list_available_sessions" -> when (val endBefore = params["endBefore"]) {
                    null -> """{"sessions":[{"sessionId":"s1","updatedAt":101,"title":"First page","cwd":"/work/alpha"}],"hasMore":true,"nextCursor":100.8}"""
                    else -> if (!endBefore.jsonPrimitive.isString && endBefore.jsonPrimitive.content == "100.8") {
                        """{"sessions":[{"sessionId":"s2","updatedAt":100,"title":"Between fractional cursor","cwd":"/work/alpha"}],"hasMore":false,"nextCursor":null}"""
                    } else {
                        null
                    }
                }
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))

        val groups = repository.awaitLoaded { ids(it) == listOf("s1", "s2") }
        assertEquals(listOf("s1", "s2"), ids(groups))
        val endBefores = daemon.calls
            .filter { it.first == "daemon.list_available_sessions" }
            .map { it.second["endBefore"] }
        assertEquals(2, endBefores.size)
        assertEquals(null, endBefores[0])
        assertEquals(false, endBefores[1]!!.jsonPrimitive.isString)
        assertEquals("100.8", endBefores[1]!!.jsonPrimitive.content)
    }

    private fun titles(groups: List<ProjectGroup>) = groups.flatMap { g -> g.sessions.map { it.id to it.title } }

    private fun SessionsRepository.loadedGroups() = (state.value as SessionsState.Loaded).groups

    @Test
    fun anArchiveEventForAnUnknownSessionChangesNothing() = runBlocking {
        val availableCalls = AtomicInteger()
        val daemon = pagesThatDropS1(availableCalls)
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s2", "s1") }

        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s-unknown","archivedAt":"2026-10-26T15:00:00Z"}""")
        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s-unknown"}""")
        delay(200)
        assertEquals(listOf("s2", "s1"), repository.shownIds())
        daemon.notify("daemon.session.archive_state_changed", """{"sessionId":"s1","archivedAt":"2026-10-26T15:00:00Z"}""")
        assertEquals(listOf("s2"), ids(repository.awaitLoaded { ids(it) == listOf("s2") }))
    }

    @Test
    fun archivingASessionKnownOnlyFromTheOpenedListHidesItWhileItStaysOpened() = runBlocking {
        val openedCalls = AtomicInteger()
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[],"hasMore":false}"""
                "daemon.list_opened_sessions" -> {
                    openedCalls.incrementAndGet()
                    """{"sessions":[{"sessionId":"s9","updatedAt":1700000900,"workingState":"idle","title":"Just started","cwd":"/work/alpha"}]}"""
                }
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(repoScope, connections, MutableStateFlow(emptyMap()), openedInterval = 50.milliseconds, availableInterval = 1_000.seconds)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s9") }

        repository.markArchived(SessionKey(MachineId("box"), "s9"), "2026-10-26T15:00:00Z")
        repository.awaitLoaded { it.isEmpty() }
        val polls = openedCalls.get()
        withTimeout(5_000) { while (openedCalls.get() < polls + 3) delay(10) }
        assertEquals(emptyList<String>(), repository.shownIds())

        repository.markArchived(SessionKey(MachineId("box"), "s9"), null)
        val back = repository.awaitLoaded { ids(it) == listOf("s9") }.single().sessions.single()
        assertEquals(SessionSummary("s9", MachineId("box"), "Just started", SessionStatus.Idle, "/work/alpha", 1700000900), back)
    }

    @Test
    fun aRenameShowsAtOnceForStoredAndOpenedSessions() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[
                    {"sessionId":"s2","updatedAt":1700000200,"title":"Old stored","cwd":"/work/alpha"},
                    {"sessionId":"s1","updatedAt":1700000100,"title":"Old open","cwd":"/work/alpha"}
                    ],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"workingState":"idle","title":"Old open","cwd":"/work/alpha"}]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = quietRepository(connections)
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s2", "s1") }

        repository.markRenamed(SessionKey(MachineId("box"), "s1"), "New open")
        repository.markRenamed(SessionKey(MachineId("box"), "s2"), "New stored")
        val titles = repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.none { it.title.startsWith("Old") } }
        assertEquals(listOf("New stored", "New open"), titles.flatMap { g -> g.sessions.map { it.title } })
    }

    @Test
    fun markForkedShowsTheCopyAtTheTopImmediatelyAndSurvivesAnInFlightPoll() = runBlocking {
        val availableCalls = AtomicInteger()
        val stalePoll = CountDownLatch(1)
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> when (availableCalls.incrementAndGet()) {
                    1 -> """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Original","cwd":"/work/alpha"}],"hasMore":false}"""
                    2 -> {
                        stalePoll.await(5, TimeUnit.SECONDS)
                        """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Original","cwd":"/work/alpha"}],"hasMore":false}"""
                    }
                    else -> """{"sessions":[
                        {"sessionId":"s-fork","updatedAt":1700000500,"title":"[Fork] Original","cwd":"/work/alpha"},
                        {"sessionId":"s1","updatedAt":1700000100,"title":"Original","cwd":"/work/alpha"}
                        ],"hasMore":false}"""
                }
                "daemon.list_opened_sessions" -> """{"sessions":[]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(
            repoScope,
            connections,
            MutableStateFlow(emptyMap()),
            openedInterval = 1_000.seconds,
            availableInterval = 1_000.seconds,
            clock = { 1700000400_000L },
        )
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s1") }

        repository.refresh()
        withTimeout(5_000) { while (availableCalls.get() < 2) delay(10) }

        repository.markForked(SessionKey(MachineId("box"), "s-fork"), "[Fork] Original", "/work/alpha")
        val optimistic = repository.awaitLoaded { ids(it) == listOf("s-fork", "s1") }
        assertEquals(listOf("s-fork" to "[Fork] Original", "s1" to "Original"), titles(optimistic))

        stalePoll.countDown()
        withTimeout(5_000) { repository.refreshing.first { !it } }
        assertEquals(listOf("s-fork" to "[Fork] Original", "s1" to "Original"), titles(repository.loadedGroups()))

        repository.refreshAndWait()
        assertEquals(listOf("s-fork" to "[Fork] Original", "s1" to "Original"), titles(repository.loadedGroups()))
    }

    @Test
    fun markForkedAppliesChosenTitleToOpenedOverlayNullCwdAndDeduplicatesExistingPollEntry() = runBlocking {
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_available_sessions" -> """{"sessions":[
                    {"sessionId":"s-existing","updatedAt":1700000100,"title":"Old title","cwd":"/work/alpha"}
                ],"hasMore":false}"""
                "daemon.list_opened_sessions" -> """{"sessions":[
                    {"sessionId":"s-existing","updatedAt":1700000100,"title":"Old open title","workingState":"idle","cwd":null}
                ]}"""
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(
            repoScope,
            connections,
            MutableStateFlow(emptyMap()),
            openedInterval = 1_000.seconds,
            availableInterval = 1_000.seconds,
            clock = { 1700000400_000L },
        )
        connections.value = mapOf(MachineId("box") to connect(daemon))
        repository.awaitLoaded { ids(it) == listOf("s-existing") }

        repository.markForked(SessionKey(MachineId("box"), "s-existing"), "[Fork] Chosen", "/work/alpha")
        val updated = repository.awaitLoaded { groups ->
            groups.flatMap { it.sessions }.singleOrNull { it.id == "s-existing" }?.title == "[Fork] Chosen"
        }
        assertEquals(listOf("s-existing" to "[Fork] Chosen"), titles(updated))

        repository.markForked(SessionKey(MachineId("box"), "s-null-cwd"), "[Fork] No folder", null)
        val withNullCwd = repository.awaitLoaded { groups -> groups.flatMap { it.sessions }.any { it.id == "s-null-cwd" } }
        val nullRow = withNullCwd.flatMap { it.sessions }.single { it.id == "s-null-cwd" }
        assertEquals("[Fork] No folder", nullRow.title)
        assertNull(nullRow.cwd)
        repository.refreshAndWait()
        val afterPoll = repository.loadedGroups().flatMap { it.sessions }.single { it.id == "s-null-cwd" }
        assertEquals("[Fork] No folder", afterPoll.title)
        assertNull(afterPoll.cwd)
    }

    @Test
    fun markForkedShowsTheCopyImmediatelyWhileFirstListingIsHeld() = runBlocking {
        val firstListingHeld = CountDownLatch(1)
        val openedStarted = CountDownLatch(1)
        val daemon = FakeDaemon { method, _ ->
            when (method) {
                "daemon.list_opened_sessions" -> {
                    openedStarted.countDown()
                    firstListingHeld.await(5, TimeUnit.SECONDS)
                    """{"sessions":[]}"""
                }
                "daemon.list_available_sessions" -> {
                    firstListingHeld.await(5, TimeUnit.SECONDS)
                    """{"sessions":[{"sessionId":"s1","updatedAt":1700000100,"title":"Existing","cwd":"/work/alpha"}],"hasMore":false}"""
                }
                else -> null
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val repository = SessionsRepository(
            repoScope,
            connections,
            MutableStateFlow(mapOf(MachineId("box") to "Workstation")),
            openedInterval = 1_000.seconds,
            availableInterval = 1_000.seconds,
            clock = { 1700000400_000L },
        )
        try {
            connections.value = mapOf(MachineId("box") to connect(daemon))
            assertTrue(openedStarted.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { repository.state.first { it == SessionsState.Loading } }

            repository.markForked(SessionKey(MachineId("box"), "s-fork"), "[Fork] Cold open", "/work/alpha")
            val seeded = repository.awaitLoaded { ids(it) == listOf("s-fork") }
            assertEquals(listOf("s-fork" to "[Fork] Cold open"), titles(seeded))

            firstListingHeld.countDown()
            val full = repository.awaitLoaded { ids(it).containsAll(listOf("s-fork", "s1")) }
            assertEquals(listOf("s-fork" to "[Fork] Cold open", "s1" to "Existing"), titles(full))
        } finally {
            firstListingHeld.countDown()
        }
    }
}
