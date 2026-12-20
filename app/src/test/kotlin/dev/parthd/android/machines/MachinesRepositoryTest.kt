package dev.parthd.android.machines

import dev.parthd.android.MachineId

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.protocol.BackoffPolicy
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import dev.parthd.android.chat.ApprovalsBroker
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val AEVUM = "c013dca0-a744-4950-9eaa-e1665d0a4a50"
private const val CACHYOS = "88546a50-5e70-468a-99db-dfd901f2ff2c"
private val MACHINE_1 = MachineId("88546a50-5e70-468a-99db-dfd901f2ff2c")
private val MACHINE_2 = MachineId("c013dca0-a744-4950-9eaa-e1665d0a4a50")
private val RECHECK = 80.milliseconds

private class MemoryPrefs(private val map: MutableMap<MachineId, MachinePrefs> = mutableMapOf()) : MachinePrefsStorage {
    override fun load(): Map<MachineId, MachinePrefs> = map.toMap()

    override fun save(machineId: MachineId, prefs: MachinePrefs) {
        map[machineId] = prefs
    }
}

/**
 * Plays the relay and the daemon behind it: answers `relay.authenticate`, then `daemon.authenticate`,
 * and sends [afterAuth] right behind that answer.
 */
private class FakeRelay(
    private val closeWith4000: Boolean,
    private val rejectToken: Boolean = false,
    private val afterAuth: List<String> = emptyList(),
) : WebSocketListener() {
    val received = ConcurrentLinkedQueue<String>()

    @Volatile
    var socket: WebSocket? = null

    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
        socket = webSocket
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        received += text
        val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
        when (frame["method"]?.jsonPrimitive?.content) {
            "relay.authenticate" -> if (closeWith4000) {
                webSocket.close(4000, "computer not connected")
            } else if (rejectToken) {
                webSocket.send("""{"type":"relay.auth_error","message":"token rejected"}""")
            } else {
                webSocket.send("""{"type":"relay.auth_ok","clientId":"client-1"}""")
            }
            "daemon.authenticate" -> {
                webSocket.send(
                    """{"jsonrpc":"2.0","type":"response","id":"${frame["id"]!!.jsonPrimitive.content}","result":{"userId":"user_1","orgId":"org_1"}}""",
                )
                afterAuth.forEach(webSocket::send)
            }
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(code, null)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MachinesRepositoryTest {
    private val server = MockWebServer()
    private val blackhole = ServerSocket(0)
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val relays = ConcurrentLinkedQueue<FakeRelay>()
    private val directs = ConcurrentLinkedQueue<FakeRelay>()
    private val aevumAttempts = AtomicInteger()
    private val restarts = AtomicInteger()
    private val activity = ConcurrentLinkedQueue<String>()

    @Volatile private var restartCode = 200
    @Volatile private var restartDelayMs = 0L

    /** How many relay attempts aevum answers with 4000 before its daemon is up. */
    @Volatile private var aevumPausedAttempts = 1

    /** aevum's relay refuses the upgrade, as when the phone has no route to it. */
    @Volatile private var aevumRelayDown = false
    @Volatile private var cachyosRelayDown = false
    private val cachyosRelayAttempts = AtomicInteger()
    private val directAttempts = AtomicInteger()

    /** The direct address refuses the upgrade, as when the phone has left the network it is on. */
    @Volatile private var directDown = false
    @Volatile private var computersCode = 200
    @Volatile private var rejectToken = false
    @Volatile private var cachyosOnly = false
    @Volatile private var cachyosOffRelay = false
    @Volatile private var afterAuth: List<String> = emptyList()

    /** Holds the machine list for this bearer until the latch opens; every other bearer gets an empty list. */
    @Volatile private var heldFor: Pair<String, CountDownLatch>? = null
    private val heldRequestArrived = CountDownLatch(1)
    private val loads = AtomicInteger()
    private lateinit var base: String
    private var repository: MachinesRepository? = null

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (val target = request.target) {
                "/api/v0/computers" -> {
                    loads.incrementAndGet()
                    val held = heldFor
                    when {
                        held == null -> if (computersCode == 200) json(computers()) else MockResponse.Builder().code(computersCode).body("unavailable").build()
                        request.headers["Authorization"] == "Bearer ${held.first}" -> {
                            heldRequestArrived.countDown()
                            held.second.await(15, TimeUnit.SECONDS)
                            json(computers())
                        }
                        else -> json("""{"computers":[]}""")
                    }
                }
                "/api/v0/computers/$AEVUM/restart" -> {
                    restarts.incrementAndGet()
                    if (restartCode == 200) {
                        json("""{"wasRestarted":true}""").newBuilder().headersDelay(restartDelayMs, TimeUnit.MILLISECONDS).build()
                    } else {
                        MockResponse.Builder().code(restartCode).body("unavailable").build()
                    }
                }
                "/api/v0/computers/$AEVUM/activity", "/api/v0/computers/$CACHYOS/activity" -> {
                    activity += target.removePrefix("/api/v0/computers/").removeSuffix("/activity")
                    json("""{"lastActiveAt":1791380050081}""")
                }
                else -> if (refused(target)) MockResponse.Builder().code(503).body("unavailable").build() else {
                    // aevum starts paused: its first relay attempt closes with 4000.
                    val paused = (target == "/relay/$AEVUM" && aevumAttempts.getAndIncrement() < aevumPausedAttempts) ||
                        (target == "/relay/$CACHYOS" && cachyosOffRelay)
                    val relay = FakeRelay(closeWith4000 = paused, rejectToken = rejectToken, afterAuth = afterAuth).also {
                        if (target == "/relay/$CACHYOS") relays += it
                        if (target == "/") directs += it
                    }
                    MockResponse.Builder().webSocketUpgrade(relay).build()
                }
            }
        }
        server.start()
        base = server.url("/").toString().removeSuffix("/")
    }

    @After
    fun tearDown() {
        heldFor?.second?.countDown()
        repository?.let { repo ->
            repo.close()
            runBlocking { withTimeout(5_000) { repo.machines.first { it.isEmpty() } } }
        }
        repoScope.cancel()
        server.close()
        blackhole.close()
    }

    private fun refused(target: String): Boolean {
        if (target == "/relay/$CACHYOS") cachyosRelayAttempts.incrementAndGet()
        if (target == "/") directAttempts.incrementAndGet()
        return target == "/relay/$CACHYOS" && cachyosRelayDown || target == "/relay/$AEVUM" && aevumRelayDown || target == "/" && directDown
    }

    private fun json(body: String) = MockResponse.Builder().body(body).addHeader("Content-Type", "application/json").build()

    private fun computers(): String {
        val ws = base.replace("http", "ws")
        if (cachyosOnly) {
            return """{"computers":[{"id":"$CACHYOS","name":"cachyos","providerType":"byom","status":"active","relayClientUrl":"$ws/relay/$CACHYOS","remoteUser":"parthd"}]}"""
        }
        return """{"computers":[
            |{"id":"$AEVUM","name":"aevum","providerType":"e2b","status":"active","relayClientUrl":"$ws/relay/$AEVUM","remoteUser":"factory-user"},
            |{"id":"$CACHYOS","name":"cachyos","providerType":"byom","status":"active","relayClientUrl":"$ws/relay/$CACHYOS","remoteUser":"parthd"}
            |]}""".trimMargin()
    }

    private fun repository(
        prefs: MachinePrefsStorage,
        credentials: CredentialSource = CredentialSource { Credential.ApiKey("test-key") },
        debug: dev.parthd.android.debug.DebugLog = dev.parthd.android.debug.DebugLog.None,
        recheckInterval: kotlin.time.Duration = MachinesRepository.RECHECK_INTERVAL,
        requests: ServerRequestBroker = ApprovalsBroker(),
        activityInterval: kotlin.time.Duration = MachinesRepository.ACTIVITY_INTERVAL,
        client: OkHttpClient = OkHttpClient(),
        wakeTimeout: kotlin.time.Duration = MachinesRepository.WAKE_TIMEOUT,
        backoff: BackoffPolicy = BackoffPolicy(baseMillis = 20, capMillis = 50),
    ): MachinesRepository {
        return MachinesRepository(
            scope = repoScope,
            client = client,
            credentials = credentials,
            prefsStorage = prefs,
            restFor = { dev.parthd.protocol.FactoryRest(it, client, base) },
            autoDirectTimeout = 100.milliseconds,
            recheckInterval = recheckInterval,
            wakeTimeout = wakeTimeout,
            activityInterval = activityInterval,
            debug = debug,
            requests = requests,
            wakeRetry = 50.milliseconds,
            backoff = backoff,
        ).also { repository = it }
    }

    private suspend fun MachinesRepository.awaitStatus(id: String, status: MachineStatus) = withTimeout(15_000) {
        machines.first { list -> list.any { it.machine.id.value == id && it.status == status } }
    }

    @Test
    fun autoFallsBackToTheRelayWhenTheDirectAddressHangs() = runBlocking {
        val prefs = MemoryPrefs(mutableMapOf(MACHINE_1 to MachinePrefs(ConnectionMode.AUTO, "ws://127.0.0.1:${blackhole.localPort}")))
        val repository = repository(prefs)

        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)

        assertEquals(Endpoint.Relay("${base.replace("http", "ws")}/relay/$CACHYOS", "test-key"), repository.endpointOf(MACHINE_1))
        val frames = relays.single().received.map { FrameCodec.json.parseToJsonElement(it).jsonObject }
        assertEquals("test-key", frames[0]["token"]?.jsonPrimitive?.content)
        assertEquals("test-key", frames[1]["params"]!!.jsonObject["apiKey"]?.jsonPrimitive?.content)
    }

    @Test
    fun aMachineOffTheRelayIsRecheckedUntilItsDaemonComesUp() = runBlocking {
        cachyosOnly = true
        cachyosOffRelay = true
        val repository = repository(MemoryPrefs(), recheckInterval = RECHECK)

        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Offline)
        val offlineAt = System.nanoTime()
        withTimeout(5_000) { while (relays.size < 3) delay(10) }
        val elapsed = (System.nanoTime() - offlineAt) / 1_000_000
        // One knock per interval: duplicated recheck loops would knock faster than this.
        assertTrue("3 attempts after ${elapsed} ms", elapsed >= 2 * RECHECK.inWholeMilliseconds - 50)

        cachyosOffRelay = false
        repository.awaitStatus(CACHYOS, MachineStatus.Online)
        val attempts = relays.size
        delay(4 * RECHECK.inWholeMilliseconds)
        assertEquals(attempts, relays.size)
        assertEquals(MachineStatus.Online, repository.machines.value.single().status)
    }

    @Test
    fun requestsResolvedRightAfterAuthenticationLeaveNoCards() = runBlocking {
        cachyosOnly = true
        fun notification(body: String) =
            """{"jsonrpc":"2.0","type":"notification","method":"daemon.session_notification","params":{"sessionId":"s1","notification":$body}}"""
        afterAuth = listOf(
            """{"jsonrpc":"2.0","type":"request","id":"r1","method":"daemon.request_permission","params":{"sessionId":"s1","options":[{"label":"Yes","value":"proceed_once"}]}}""",
            notification("""{"type":"permission_resolved","requestId":"r1","selectedOption":"proceed_once"}"""),
            """{"jsonrpc":"2.0","type":"request","id":"r2","method":"daemon.ask_user","params":{"sessionId":"s1","toolCallId":"tool-2","questions":[{"index":1,"question":"Which?","options":["A"]}]}}""",
            notification("""{"type":"tool_result","messageId":"a1","toolUseId":"tool-2","content":"A"}"""),
            """{"jsonrpc":"2.0","type":"request","id":"r3","method":"daemon.request_permission","params":{"sessionId":"s1","options":[{"label":"Yes","value":"proceed_once"}]}}""",
        )
        val broker = ApprovalsBroker()
        val repository = repository(MemoryPrefs(), requests = broker)

        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)
        withTimeout(5_000) { broker.pending.first { list -> list.any { it.requestId == "r3" } } }
        // Handlers start on their own coroutines, so a withdrawn request may show briefly first.
        delay(300)
        assertEquals(listOf("r3"), broker.pending.value.map { it.requestId })
    }

    @Test
    fun aWaitingRequestLeavesWithItsConnectionComesBackOnceOnReconnectAndLeavesOnSignOut() = runBlocking {
        cachyosOnly = true
        afterAuth = listOf(
            """{"jsonrpc":"2.0","type":"request","id":"r1","method":"daemon.request_permission","params":{"sessionId":"s1","options":[{"label":"Yes","value":"proceed_once"}]}}""",
        )
        val broker = ApprovalsBroker()
        val repository = repository(MemoryPrefs(), requests = broker)

        repository.setForeground(true)
        withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }

        repository.setForeground(false)
        withTimeout(5_000) { broker.pending.first { it.isEmpty() } }

        repository.setForeground(true)
        withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }
        delay(300)
        assertEquals(listOf(MACHINE_1 to "r1"), broker.pending.value.map { it.machineId to it.requestId })

        repository.close()
        withTimeout(5_000) { broker.pending.first { it.isEmpty() } }
        assertEquals(2, relays.size)
    }

    @Test
    fun recheckingStopsWhenTheSessionEnds() = runBlocking {
        cachyosOnly = true
        cachyosOffRelay = true
        val repository = repository(MemoryPrefs(), recheckInterval = RECHECK)

        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Offline)
        withTimeout(5_000) { while (relays.size < 2) delay(10) }
        repository.setForeground(false)
        withTimeout(5_000) { while (repository.endpointOf(MACHINE_1) != null) delay(10) }
        val attempts = relays.size

        cachyosOffRelay = false
        delay(5 * RECHECK.inWholeMilliseconds)
        assertEquals(attempts, relays.size)
        assertNull(repository.endpointOf(MACHINE_1))
    }

    @Test
    fun aPausedDroidComputerIsNotRecheckedSoItKeepsItsWakeButton() = runBlocking {
        val repository = repository(MemoryPrefs(), recheckInterval = RECHECK)

        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)
        delay(5 * RECHECK.inWholeMilliseconds)

        assertEquals(1, aevumAttempts.get())
        val aevum = repository.machines.value.single { it.machine.id == MACHINE_2 }
        assertEquals(MachineStatus.Paused, aevum.status)
        assertEquals(true, aevum.canWake)
    }

    @Test
    fun aPausedDroidComputerWakesAndComesOnline() = runBlocking {
        val repository = repository(MemoryPrefs())

        repository.setForeground(true)
        val paused = repository.awaitStatus(AEVUM, MachineStatus.Paused).single { it.machine.id == MACHINE_2 }
        assertEquals(true, paused.canWake)
        assertEquals(0, restarts.get())

        repository.wake(MACHINE_2)
        repository.awaitStatus(AEVUM, MachineStatus.Online)

        assertEquals(1, restarts.get())
        assertEquals(2, aevumAttempts.get())
        withTimeout(5_000) { repository.machines.first { list -> list.single { it.machine.id == MACHINE_2 }.waking.not() } }
        Unit
    }

    @Test
    fun aDroidComputerOnScreenReportsActivityOnlyWhileConnectedAndUntilTheScreenGoes() = runBlocking {
        val repository = repository(MemoryPrefs(), activityInterval = RECHECK)
        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)

        val stop = repository.keepAwake(MACHINE_2)
        // Paused: viewing a session must not keep a computer billed that is not running.
        delay(3 * RECHECK.inWholeMilliseconds)
        assertEquals(emptyList<String>(), activity.toList())

        repository.wake(MACHINE_2)
        repository.awaitStatus(AEVUM, MachineStatus.Online)
        withTimeout(5_000) { while (activity.size < 2) delay(10) }
        stop()
        val sent = activity.size
        delay(3 * RECHECK.inWholeMilliseconds)
        assertEquals(sent, activity.size)
        assertEquals(setOf(AEVUM), activity.toSet())
    }

    @Test
    fun aByomMachineGetsNoActivityCalls() = runBlocking {
        cachyosOnly = true
        val repository = repository(MemoryPrefs(), activityInterval = RECHECK)
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)

        val stop = repository.keepAwake(MACHINE_1)
        delay(3 * RECHECK.inWholeMilliseconds)
        stop()
        assertEquals(emptyList<String>(), activity.toList())
    }

    @Test
    fun aFailedWakeNamesTheMachineAndStillConnects() = runBlocking {
        restartCode = 503
        val repository = repository(MemoryPrefs())

        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)
        repository.wake(MACHINE_2)

        assertEquals("Could not wake aevum. Factory returned HTTP 503.", withTimeout(5_000) { repository.notice.first { it != null } })
        repository.awaitStatus(AEVUM, MachineStatus.Online)
        withTimeout(5_000) { repository.machines.first { list -> list.single { it.machine.id == MACHINE_2 }.waking.not() } }
        assertEquals(1, restarts.get())
        assertEquals(2, aevumAttempts.get())
        assertNull("the error clears once aevum is Connected", withTimeout(5_000) { repository.notice.first { it == null } })
    }

    @Test
    fun aWakeWhoseRestartCallTimesOutKeepsKnockingUntilConnectedAndShowsNoError() = runBlocking {
        // The restart goes on after the call stops waiting, as on Factory, and the daemon needs two more knocks.
        restartDelayMs = 1_500
        aevumPausedAttempts = 2
        val repository = repository(MemoryPrefs(), client = OkHttpClient.Builder().readTimeout(java.time.Duration.ofMillis(300)).build())

        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)
        repository.wake(MACHINE_2)

        repository.awaitStatus(AEVUM, MachineStatus.Online)
        assertNull(repository.notice.value)
        assertEquals(1, restarts.get())
        assertEquals(3, aevumAttempts.get())
    }

    @Test
    fun aWakeWhoseRestartCallTimesOutAndThatNeverConnectsSaysItCouldNotWake() = runBlocking {
        restartDelayMs = 1_500
        val repository = repository(
            MemoryPrefs(),
            client = OkHttpClient.Builder().readTimeout(java.time.Duration.ofMillis(300)).build(),
            wakeTimeout = 250.milliseconds,
        )

        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)
        // A phone that cannot reach Factory times out the restart and cannot reach the relay either.
        aevumRelayDown = true
        repository.wake(MACHINE_2)

        assertEquals("Could not wake aevum. Check your connection.", withTimeout(10_000) { repository.notice.first { it != null } })
    }

    @Test
    fun aWakeAfterAFailedWakeClearsTheErrorOnceTheComputerConnects() = runBlocking {
        restartCode = 503
        aevumPausedAttempts = 100
        val repository = repository(MemoryPrefs())

        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)
        repository.wake(MACHINE_2)
        assertEquals("Could not wake aevum. Factory returned HTTP 503.", withTimeout(5_000) { repository.notice.first { it != null } })
        withTimeout(5_000) { repository.machines.first { list -> list.single { it.machine.id == MACHINE_2 }.waking.not() } }

        restartCode = 200
        aevumPausedAttempts = aevumAttempts.get() + 1
        repository.wake(MACHINE_2)
        repository.awaitStatus(AEVUM, MachineStatus.Online)
        assertNull("the error clears once aevum is Connected", withTimeout(5_000) { repository.notice.first { it == null } })
    }

    @Test
    fun aFailedFirstLoadShowsANoticeUntilARetrySucceeds() = runBlocking {
        computersCode = 500
        val repository = repository(MemoryPrefs())

        repository.setForeground(true)

        assertEquals("Could not load machines. Factory returned HTTP 500.", withTimeout(5_000) { repository.notice.first { it != null } })
        assertEquals(false, repository.loaded.value)
        assertEquals(emptyList<MachineUi>(), repository.machines.value)

        computersCode = 401
        repository.refresh()
        assertEquals(
            "Could not load machines. Factory returned HTTP 401.",
            withTimeout(5_000) { repository.notice.first { it == "Could not load machines. Factory returned HTTP 401." } },
        )
        assertEquals(false, repository.loaded.value)
        assertEquals(emptyList<MachineUi>(), repository.machines.value)

        computersCode = 200
        repository.refresh()
        repository.awaitStatus(CACHYOS, MachineStatus.Online)

        assertEquals(true, repository.loaded.value)
        assertNull(repository.notice.value)
        assertEquals(listOf(MACHINE_1, MACHINE_2), repository.machines.value.map { it.machine.id })
        assertEquals(3, loads.get())
    }

    @Test
    fun aRefreshedTokenThatIsRejectedBeforeReadyDoesNotRefreshAgain() = runBlocking {
        rejectToken = true
        cachyosOnly = true
        val fresh = AtomicReference(Credential.WorkOs("old-access", "old-refresh", 1_790_003_600_000))
        val forcedRefreshes = AtomicInteger()
        val secondRefresh = CompletableDeferred<Unit>()
        val repository = repository(MemoryPrefs(), CredentialSource { force ->
            if (force) {
                if (forcedRefreshes.incrementAndGet() > 1) {
                    secondRefresh.complete(Unit)
                    // Bound a broken refresh loop without allowing a third connection.
                    awaitCancellation()
                }
                fresh.set(Credential.WorkOs("new-access", "new-refresh", 1_790_007_200_000))
            }
            fresh.get()
        })

        repository.setForeground(true)
        // Polled: the second rejection can leave the list equal to the first one, so it may not emit again.
        withTimeout(15_000) {
            while (repository.machines.value.singleOrNull()?.status != MachineStatus.AuthRejected ||
                repository.endpointOf(MACHINE_1) != Endpoint.Relay("${base.replace("http", "ws")}/relay/$CACHYOS", "new-access")
            ) {
                delay(10)
            }
        }
        assertNull(withTimeoutOrNull(250) { secondRefresh.await() })
        repoScope.launch {}.join()

        assertEquals(1, forcedRefreshes.get())
        assertEquals(2, relays.size)
        assertEquals(
            listOf("old-access", "new-access"),
            relays.map { relay ->
                FrameCodec.json.parseToJsonElement(relay.received.single()).jsonObject["token"]!!.jsonPrimitive.content
            },
        )
        assertEquals(MachineStatus.AuthRejected, repository.machines.value.single().status)
    }

    @Test
    fun switchingToDirectReconnectsToTheSavedAddress() = runBlocking {
        val prefs = MemoryPrefs()
        val repository = repository(prefs)
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)
        assertEquals(Endpoint.Relay("${base.replace("http", "ws")}/relay/$CACHYOS", "test-key"), repository.endpointOf(MACHINE_1))

        val address = "ws://127.0.0.1:${server.port}"
        repository.savePrefs(MACHINE_1, MachinePrefs(ConnectionMode.DIRECT, address))
        // Polled, not collected: the list shows DIRECT with the old relay link still Online before the new link opens,
        // and when the new link reaches Online the list can equal that earlier value and never emit again.
        withTimeout(15_000) {
            while (true) {
                val cachyos = repository.machines.value.single { it.machine.id == MACHINE_1 }
                if (cachyos.machine.mode == ConnectionMode.DIRECT && cachyos.status == MachineStatus.Online &&
                    directs.singleOrNull()?.received?.isNotEmpty() == true
                ) break
                delay(10)
            }
        }

        assertEquals(Endpoint.Direct(address), repository.endpointOf(MACHINE_1))
        assertEquals(MachinePrefs(ConnectionMode.DIRECT, address), prefs.load()[MACHINE_1])
        val frame = FrameCodec.json.parseToJsonElement(directs.single().received.first()).jsonObject
        assertEquals("daemon.authenticate", frame["method"]?.jsonPrimitive?.content)
        assertEquals("test-key", frame["params"]!!.jsonObject["apiKey"]?.jsonPrimitive?.content)
        assertEquals(1, relays.size)
    }

    @Test
    fun goingToTheBackgroundClosesEveryConnection() = runBlocking {
        val repository = repository(MemoryPrefs())

        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)
        repository.setForeground(false)

        val list = withTimeout(5_000) {
            repository.machines.first { list -> list.isNotEmpty() && list.all { it.status == MachineStatus.Connecting } }
        }
        assertEquals(listOf(MACHINE_1, MACHINE_2), list.map { it.machine.id })
        assertEquals(null, repository.endpointOf(MACHINE_1))
    }

    @Test
    fun aMachineListThatAnswersAfterLogoutIsDropped() = runBlocking {
        val release = CountDownLatch(1)
        heldFor = "key-a" to release
        val key = AtomicReference("key-a")
        val firstRepo = repository(MemoryPrefs(), CredentialSource { Credential.ApiKey(key.get()) })

        firstRepo.setForeground(true)
        assertEquals(true, heldRequestArrived.await(5, TimeUnit.SECONDS))
        firstRepo.close()
        key.set("key-b")
        val nextRepo = repository(MemoryPrefs(), CredentialSource { Credential.ApiKey(key.get()) })
        nextRepo.setForeground(true)
        withTimeout(5_000) { nextRepo.loaded.first { it } }
        release.countDown()

        assertNull(withTimeoutOrNull(250) { firstRepo.machines.first { it.isNotEmpty() } })
        assertEquals(emptyList<MachineUi>(), firstRepo.machines.value)
        assertEquals(emptyList<MachineUi>(), nextRepo.machines.value)
        assertEquals(0, relays.size)
        assertEquals(2, loads.get())
    }

    @Test
    fun aTokenRefreshThatEndsInTheBackgroundDoesNotReconnect() = runBlocking {
        rejectToken = true
        cachyosOnly = true
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshDone = CompletableDeferred<Unit>()
        val repository = repository(MemoryPrefs(), CredentialSource { force ->
            if (force) {
                refreshStarted.complete(Unit)
                refreshDone.await()
            }
            Credential.WorkOs("access", "refresh", 1_790_003_600_000)
        })

        repository.setForeground(true)
        withTimeout(15_000) { refreshStarted.await() }
        repository.setForeground(false)
        withTimeout(5_000) {
            while (repository.endpointOf(MACHINE_1) != null) delay(10)
        }
        refreshDone.complete(Unit)

        delay(250)
        repoScope.launch {}.join()
        assertNull(repository.endpointOf(MACHINE_1))
        assertEquals(1, relays.size)
    }

    @Test
    fun aFailureAlreadyOnItsWayWhenTheSessionEndsOpensNothing() = runBlocking {
        cachyosOnly = true
        val calls = AtomicInteger()
        val parked = CompletableDeferred<CancellableContinuation<Unit>>()
        val repository = repository(MemoryPrefs(), CredentialSource {
            // The second call is the connect. Like AuthController after a failed refresh, it swallows the error.
            if (calls.incrementAndGet() == 2) {
                try {
                    suspendCancellableCoroutine<Unit> { parked.complete(it) }
                } catch (_: IOException) {
                }
            }
            Credential.ApiKey("test-key")
        })

        repository.setForeground(true)
        val connect = withTimeout(5_000) { parked.await() }
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        repoScope.launch {
            holding.countDown()
            release.await()
        }
        assertEquals(true, holding.await(5, TimeUnit.SECONDS))
        repository.setForeground(false)
        connect.resumeWithException(IOException("refresh failed"))
        release.countDown()

        delay(250)
        repoScope.launch {}.join()
        assertNull(repository.endpointOf(MACHINE_1))
        assertEquals(0, relays.size)
    }

    @Test
    fun loadAndOpenAreJournaledAndTheEndpointRenderingCarriesNoToken() = runBlocking {
        val debug = dev.parthd.android.debug.RecordingDebugLog()
        val repository = repository(MemoryPrefs(), debug = debug)

        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)

        val machines = debug.entries.filter { it.category == dev.parthd.android.debug.Category.Machines }
        val loadOk = machines.single { it.message == "load ok" }
        assertEquals(2, loadOk.data?.get("machines")?.jsonPrimitive?.int)
        val open = machines.single { it.message == "open" && it.machine == "cachyos" }
        val endpoint = open.data?.get("endpoint")?.jsonPrimitive?.content
        assertTrue(endpoint!!.startsWith("relay "))
        assertTrue(endpoint.contains("/relay/$CACHYOS"))
        assertFalse(endpoint.contains("test-key"))
        // The connection trace flows under the machine name too.
        assertTrue(debug.entries.any { it.category == dev.parthd.android.debug.Category.Connection && it.machine == "cachyos" })
        val frames = debug.entries.filter { it.category == dev.parthd.android.debug.Category.Frame && it.machine == "cachyos" }
        assertTrue(frames.isNotEmpty())
        // Frames are journaled by shape only, so the relay token never reaches the journal, registered or not.
        frames.forEach { assertFalse("${it.message} ${it.data}", "${it.message} ${it.data}".contains("test-key")) }
        assertTrue(frames.any { it.message.contains("\"method\":\"daemon.authenticate\"") })
    }

    @Test
    fun aWakeCancelledBeforeItStartsLeavesTheMachineWakeable() = runBlocking {
        aevumPausedAttempts = 100
        val repository = repository(MemoryPrefs())
        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)

        // From one task on the repository's thread, so the session ends before the wake's job gets to run.
        repoScope.launch {
            repository.wake(MACHINE_2)
            repository.setForeground(false)
        }.join()
        assertEquals(0, restarts.get())
        repository.setForeground(true)

        // A tap while the cancelled job is still winding down is ignored, so keep tapping as a user would.
        withTimeout(5_000) {
            while (restarts.get() == 0) {
                repository.wake(MACHINE_2)
                delay(100)
            }
        }
        delay(300)
        assertEquals(1, restarts.get())
    }

    @Test
    fun aNetworkChangeQueuedJustBeforeAWakeLeavesTheWakeRunning() = runBlocking {
        directDown = true
        val repository = repository(MemoryPrefs(mutableMapOf(MACHINE_2 to MachinePrefs(ConnectionMode.AUTO, "ws://127.0.0.1:${server.port}"))))
        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)

        // From one task on the repository's thread, so the network change's reopen runs after the wake took the machine.
        repoScope.launch {
            repository.networkChanged()
            repository.wake(MACHINE_2)
        }.join()

        withTimeout(5_000) { while (restarts.get() == 0) delay(10) }
        Unit
    }

    @Test
    fun aPullToRefreshReconnectsAMachineThatSettledOffline() = runBlocking {
        cachyosOnly = true
        cachyosOffRelay = true
        val repository = repository(MemoryPrefs())
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Offline)

        cachyosOffRelay = false
        repository.refresh()

        repository.awaitStatus(CACHYOS, MachineStatus.Online)
        Unit
    }

    @Test
    fun aPullToRefreshRetriesAMachineWhoseKeyWasRejected() = runBlocking {
        cachyosOnly = true
        rejectToken = true
        val repository = repository(MemoryPrefs())
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.AuthRejected)

        rejectToken = false
        repository.refresh()

        repository.awaitStatus(CACHYOS, MachineStatus.Online)
        Unit
    }

    @Test
    fun aPullToRefreshReconnectsAMachineWaitingOutItsBackoff() = runBlocking {
        cachyosOnly = true
        cachyosRelayDown = true
        val repository = repository(MemoryPrefs(), backoff = BackoffPolicy(baseMillis = 60_000, capMillis = 60_000))
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Unreachable)

        cachyosRelayDown = false
        repository.refresh()

        withTimeout(2_000) { repository.machines.first { list -> list.any { it.machine.id == MACHINE_1 && it.status == MachineStatus.Online } } }
        Unit
    }

    @Test
    fun autoWithBothEndpointsDownBacksOffInsteadOfChoosingAgain() = runBlocking {
        cachyosOnly = true
        directDown = true
        cachyosRelayDown = true
        val repository = repository(
            MemoryPrefs(mutableMapOf(MACHINE_1 to MachinePrefs(ConnectionMode.AUTO, "ws://127.0.0.1:${server.port}"))),
            backoff = BackoffPolicy(baseMillis = 100, capMillis = 1_000),
        )
        repository.setForeground(true)

        // Backoff waits 100 ms, then 200 ms, so the relay gets at most 3 tries in 350 ms and the direct address only its first.
        delay(350)
        assertEquals(1, directAttempts.get())
        assertTrue("${cachyosRelayAttempts.get()} relay tries", cachyosRelayAttempts.get() in 1..3)
    }

    @Test
    fun returningToTheFrontReconnectsAtOnceInsteadOfWaitingOutTheBackoff() = runBlocking {
        cachyosOnly = true
        cachyosRelayDown = true
        val repository = repository(MemoryPrefs(), backoff = BackoffPolicy(baseMillis = 60_000, capMillis = 60_000))
        repository.setHeld(true)
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Unreachable)

        cachyosRelayDown = false
        repository.setForeground(false)
        repository.setForeground(true)

        withTimeout(2_000) { repository.machines.first { list -> list.any { it.machine.id == MACHINE_1 && it.status == MachineStatus.Online } } }
        Unit
    }

    @Test
    fun autoChoosesAgainWhenTheDirectAddressItPickedKeepsFailing() = runBlocking {
        val address = "ws://127.0.0.1:${server.port}"
        cachyosOnly = true
        val repository = repository(MemoryPrefs(mutableMapOf(MACHINE_1 to MachinePrefs(ConnectionMode.AUTO, address))))
        repository.setForeground(true)
        awaitOnline(repository, Endpoint.Direct(address))

        directDown = true
        checkNotNull(directs.last().socket).close(1001, "left the network")

        awaitOnline(repository, Endpoint.Relay("${base.replace("http", "ws")}/relay/$CACHYOS", "test-key"))
    }

    @Test
    fun autoChoosesAgainWhenThePhonesNetworkChanges() = runBlocking {
        val address = "ws://127.0.0.1:${server.port}"
        cachyosOnly = true
        directDown = true
        val repository = repository(MemoryPrefs(mutableMapOf(MACHINE_1 to MachinePrefs(ConnectionMode.AUTO, address))))
        repository.setForeground(true)
        awaitOnline(repository, Endpoint.Relay("${base.replace("http", "ws")}/relay/$CACHYOS", "test-key"))

        directDown = false
        repository.networkChanged()

        awaitOnline(repository, Endpoint.Direct(address))
    }

    /** Polled: the list can read Online on the old endpoint, then equal that value again on the new one. */
    private suspend fun awaitOnline(repository: MachinesRepository, endpoint: Endpoint) = withTimeout(15_000) {
        while (repository.endpointOf(MACHINE_1) != endpoint || repository.machines.value.singleOrNull { it.machine.id == MACHINE_1 }?.status != MachineStatus.Online) delay(10)
    }

    @Test
    fun probeTargetsListTheApiEveryRelayAndEveryValidSavedDirectAddress() = runBlocking {
        val prefs = MemoryPrefs(
            mutableMapOf(
                MACHINE_1 to MachinePrefs(ConnectionMode.RELAY, "ws://10.0.0.5:47125"),
                // Relay mode lets an address the sheet would reject sit in prefs unvalidated.
                MACHINE_2 to MachinePrefs(ConnectionMode.RELAY, "ws://10.0.0.6:47125?token=synthetic-query-secret-1"),
            ),
        )
        val repository = repository(prefs)

        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)

        val ws = base.replace("http", "ws")
        assertEquals(
            listOf(
                dev.parthd.android.debug.ProbeTarget("api", "https://api.factory.ai"),
                // BYOM machines sort before Droid Computers, so cachyos leads.
                dev.parthd.android.debug.ProbeTarget("relay cachyos", "$ws/relay/$CACHYOS"),
                dev.parthd.android.debug.ProbeTarget("relay aevum", "$ws/relay/$AEVUM"),
                dev.parthd.android.debug.ProbeTarget("direct cachyos", "ws://10.0.0.5:47125"),
            ),
            repository.probeTargets(),
        )
    }

    @Test
    fun aLoadThatAnswersAsTheRepositoryClosesLeavesLoadedNoticeAndMachinesEmpty() = runBlocking {
        val closedDuringLoad = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (chain.request().url.encodedPath == "/api/v0/computers") {
                    repository?.close()
                    closedDuringLoad.countDown()
                }
                response
            }
            .build()
        val repository = repository(MemoryPrefs(), client = client)

        repository.setForeground(true)
        assertTrue("load request never ran", closedDuringLoad.await(5, TimeUnit.SECONDS))
        delay(200)
        assertFalse(repository.loaded.value)
        assertNull(repository.notice.value)
        assertEquals(emptyList<MachineUi>(), repository.machines.value)
        assertEquals(emptyMap<String, dev.parthd.protocol.DaemonConnection>(), repository.readyConnections.value)
    }

    @Test
    fun reconnectReopensAnOfflineMachineImmediately(): Unit = runBlocking {
        cachyosOnly = true
        cachyosOffRelay = true
        val repository = repository(MemoryPrefs())
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Offline)

        cachyosOffRelay = false
        repository.reconnect(MACHINE_1)

        repository.awaitStatus(CACHYOS, MachineStatus.Online)
    }
}
