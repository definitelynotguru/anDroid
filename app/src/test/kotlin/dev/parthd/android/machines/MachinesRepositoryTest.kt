package dev.parthd.android.machines

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

private const val AEVUM = "c013dca0-a744-4950-9eaa-e1665d0a4a50"
private const val CACHYOS = "88546a50-5e70-468a-99db-dfd901f2ff2c"

private class MemoryPrefs(private val map: MutableMap<String, MachinePrefs> = mutableMapOf()) : MachinePrefsStorage {
    override fun load(): Map<String, MachinePrefs> = map.toMap()

    override fun save(machineId: String, prefs: MachinePrefs) {
        map[machineId] = prefs
    }
}

/** Plays the relay and the daemon behind it: answers `relay.authenticate`, then `daemon.authenticate`. */
private class FakeRelay(private val closeWith4000: Boolean) : WebSocketListener() {
    val received = ConcurrentLinkedQueue<String>()

    override fun onMessage(webSocket: WebSocket, text: String) {
        received += text
        val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
        when (frame["method"]?.jsonPrimitive?.content) {
            "relay.authenticate" -> if (closeWith4000) {
                webSocket.close(4000, "computer not connected")
            } else {
                webSocket.send("""{"type":"relay.auth_ok","clientId":"client-1"}""")
            }
            "daemon.authenticate" -> webSocket.send(
                """{"jsonrpc":"2.0","type":"response","id":"${frame["id"]!!.jsonPrimitive.content}","result":{"userId":"user_1","orgId":"org_1"}}""",
            )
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
    private val aevumAttempts = AtomicInteger()
    private val restarts = AtomicInteger()

    @Volatile private var restartCode = 200
    private lateinit var base: String
    private var repository: MachinesRepository? = null

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (val target = request.target) {
                "/api/v0/computers" -> json(computers())
                "/api/v0/computers/$AEVUM/restart" -> {
                    restarts.incrementAndGet()
                    if (restartCode == 200) json("""{"wasRestarted":true}""") else MockResponse.Builder().code(restartCode).body("unavailable").build()
                }
                else -> {
                    // aevum starts paused: its first relay attempt closes with 4000.
                    val paused = target == "/relay/$AEVUM" && aevumAttempts.getAndIncrement() == 0
                    val relay = FakeRelay(closeWith4000 = paused).also { if (target == "/relay/$CACHYOS") relays += it }
                    MockResponse.Builder().webSocketUpgrade(relay).build()
                }
            }
        }
        server.start()
        base = server.url("/").toString().removeSuffix("/")
    }

    @After
    fun tearDown() {
        repository?.let { repo ->
            repo.setSignedIn(false)
            runBlocking { withTimeout(5_000) { repo.machines.first { it.isEmpty() } } }
        }
        repoScope.cancel()
        server.close()
        blackhole.close()
    }

    private fun json(body: String) = MockResponse.Builder().body(body).addHeader("Content-Type", "application/json").build()

    private fun computers(): String {
        val ws = base.replace("http", "ws")
        return """{"computers":[
            |{"id":"$AEVUM","name":"aevum","providerType":"e2b","status":"active","relayClientUrl":"$ws/relay/$AEVUM","remoteUser":"factory-user"},
            |{"id":"$CACHYOS","name":"cachyos","providerType":"byom","status":"active","relayClientUrl":"$ws/relay/$CACHYOS","remoteUser":"parthd"}
            |]}""".trimMargin()
    }

    private fun repository(prefs: MachinePrefsStorage): MachinesRepository {
        val client = OkHttpClient()
        return MachinesRepository(
            scope = repoScope,
            client = client,
            credentials = CredentialSource { Credential.ApiKey("test-key") },
            prefsStorage = prefs,
            restFor = { dev.parthd.protocol.FactoryRest(it, client, base) },
            autoDirectTimeout = 500.milliseconds,
        ).also { repository = it }
    }

    private suspend fun MachinesRepository.awaitStatus(id: String, status: MachineStatus) = withTimeout(15_000) {
        machines.first { list -> list.any { it.machine.id == id && it.status == status } }
    }

    @Test
    fun autoFallsBackToTheRelayWhenTheDirectAddressHangs() = runBlocking {
        val prefs = MemoryPrefs(mutableMapOf(CACHYOS to MachinePrefs(ConnectionMode.AUTO, "ws://127.0.0.1:${blackhole.localPort}")))
        val repository = repository(prefs)

        repository.setSignedIn(true)
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)

        assertEquals(Endpoint.Relay("${base.replace("http", "ws")}/relay/$CACHYOS", "test-key"), repository.endpointOf(CACHYOS))
        val frames = relays.single().received.map { FrameCodec.json.parseToJsonElement(it).jsonObject }
        assertEquals("test-key", frames[0]["token"]?.jsonPrimitive?.content)
        assertEquals("test-key", frames[1]["params"]!!.jsonObject["apiKey"]?.jsonPrimitive?.content)
    }

    @Test
    fun aPausedDroidComputerWakesAndComesOnline() = runBlocking {
        val repository = repository(MemoryPrefs())

        repository.setSignedIn(true)
        repository.setForeground(true)
        val paused = repository.awaitStatus(AEVUM, MachineStatus.Paused).single { it.machine.id == AEVUM }
        assertEquals(true, paused.canWake)
        assertEquals(0, restarts.get())

        repository.wake(AEVUM)
        repository.awaitStatus(AEVUM, MachineStatus.Online)

        assertEquals(1, restarts.get())
        assertEquals(2, aevumAttempts.get())
        withTimeout(5_000) { repository.machines.first { list -> list.single { it.machine.id == AEVUM }.waking.not() } }
        Unit
    }

    @Test
    fun aFailedWakeNamesTheMachineAndStillConnects() = runBlocking {
        restartCode = 503
        val repository = repository(MemoryPrefs())

        repository.setSignedIn(true)
        repository.setForeground(true)
        repository.awaitStatus(AEVUM, MachineStatus.Paused)
        repository.wake(AEVUM)

        assertEquals("Could not wake aevum. Factory returned HTTP 503.", withTimeout(5_000) { repository.notice.first { it != null } })
        repository.awaitStatus(AEVUM, MachineStatus.Online)
        withTimeout(5_000) { repository.machines.first { list -> list.single { it.machine.id == AEVUM }.waking.not() } }
        assertEquals(1, restarts.get())
        assertEquals(2, aevumAttempts.get())
    }

    @Test
    fun goingToTheBackgroundClosesEveryConnection() = runBlocking {
        val repository = repository(MemoryPrefs())

        repository.setSignedIn(true)
        repository.setForeground(true)
        repository.awaitStatus(CACHYOS, MachineStatus.Online)
        repository.setForeground(false)

        val list = withTimeout(5_000) {
            repository.machines.first { list -> list.isNotEmpty() && list.all { it.status == MachineStatus.Connecting } }
        }
        assertEquals(listOf(CACHYOS, AEVUM), list.map { it.machine.id })
        assertEquals(null, repository.endpointOf(CACHYOS))
    }
}
