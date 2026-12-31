package dev.parthd.android.chat

import dev.parthd.android.MachineId
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.protocol.BackoffPolicy
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.time.TimeSource

internal const val SESSION = "s1"

/**
 * Answers load_session with [transcript] plus [loadExtra] result fields, get_git_diff with [gitDiff], get_default_settings with
 * [defaultSettings], list_skills with [skills], [failing] methods and the first [failLoads] loads with an error, any method in
 * [errors] with that error object, any method in [answers] with its result, everything else with `{}`, and lets the test push frames.
 * [answerFor] goes first, for answers that depend on the params. [mission] keeps a mission's settings as [MissionMemory] describes.
 */
internal class ScriptedDaemon(
    private val transcript: String,
    private val loadExtra: String = "",
    @Volatile var failing: Set<String> = emptySet(),
    @Volatile private var failLoads: Int = 0,
    @Volatile var gitDiff: String = """{"success":false,"unavailableReason":"not_git_repository"}""",
    @Volatile var defaultSettings: String =
        """{"modelId":"m1","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]}""",
    @Volatile var skills: String = "[]",
    @Volatile var answers: Map<String, String> = emptyMap(),
    @Volatile var errors: Map<String, String> = emptyMap(),
    @Volatile var answerFor: (method: String, params: JsonObject) -> String? = { _, _ -> null },
    private val mission: MissionMemory? = null,
) : WebSocketListener() {
    val calls = ConcurrentLinkedQueue<Pair<String, JsonObject>>()

    /** Each call's method and JSON-RPC id, in arrival order. */
    val requestIds = ConcurrentLinkedQueue<Pair<String, String>>()
    val responses = LinkedBlockingQueue<JsonObject>()

    @Volatile
    var socket: WebSocket? = null

    @Volatile
    private var loaded = false

    /** Runs on the socket thread before [method] is answered, so its frames land before the answer. */
    @Volatile
    var beforeAnswer: (method: String) -> Unit = {}

    /** Runs on the socket thread after [method] is answered, so its frames land after the answer. */
    @Volatile
    var afterAnswer: (method: String) -> Unit = {}

    /**
     * A latch a request waits for on its own thread before it is handled, so the requests after it are handled first.
     * The reply waits as long as the latch does, however slow the run, and [DaemonHarness.close] releases any still held
     * or held after it.
     */
    @Volatile
    var deferUntil: (method: String, params: JsonObject) -> CountDownLatch? = { _, _ -> null }

    private val held = mutableSetOf<CountDownLatch>()
    private var released = false

    fun releaseHeld() = synchronized(held) {
        released = true
        held.forEach { it.countDown() }
    }

    private fun hold(latch: CountDownLatch) = synchronized(held) {
        held += latch
        if (released) latch.countDown()
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
        val id = frame["id"]?.jsonPrimitive?.content ?: return
        val method = frame["method"]?.jsonPrimitive?.content
        if (method == null) {
            responses += frame
            return
        }
        if (method == "daemon.authenticate") {
            socket = webSocket
            webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","result":{"userId":"user_1","orgId":"org_1"}}""")
            return
        }
        val params = frame["params"]?.jsonObject ?: JsonObject(emptyMap())
        val deferred = deferUntil(method, params)
        // Held before it is listed, so a test that sees the call and then closes the harness releases it.
        deferred?.let(::hold)
        requestIds += method to id
        calls += method to params
        if (deferred == null) {
            answer(webSocket, frame, id, method, params)
        } else {
            thread(isDaemon = true) {
                deferred.await()
                answer(webSocket, frame, id, method, params)
            }
        }
    }

    private fun answer(webSocket: WebSocket, frame: JsonObject, id: String, method: String, params: JsonObject) {
        beforeAnswer(method)
        if (method in failing || (method == "daemon.load_session" && failLoads-- > 0)) {
            webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","error":{"code":-32000,"message":"$method refused"}}""")
            return
        }
        errors[method]?.let {
            webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","error":$it}""")
            return
        }
        if (mission != null && method == "daemon.update_session_settings") {
            params["missionSettings"]?.jsonObject?.let { patch -> mission.change(patch).also { if (loaded) notify(missionEcho(it)) } }
        }
        if (mission != null && method == "daemon.load_session") {
            loaded = true
            if (!mission.accepted) notify(missionEcho(mission.values))
        }
        val result = answerFor(method, params) ?: answers[method] ?: when (method) {
            "daemon.load_session" -> {
                val missionSettings = mission?.takeIf { it.accepted }?.let { ""","missionSettings":${it.values}""" }.orEmpty()
                val mode = mission?.let { ""","interactionMode":"${if (it.orchestrator) "mission" else "auto"}"""" }.orEmpty()
                """{"session":{"messages":$transcript,"title":"Fix the build"},"settings":{"modelId":"m1","reasoningEffort":"high","autonomyLevel":"low"$mode$missionSettings}$loadExtra}"""
            }
            "daemon.initialize_session" -> {
                val params = frame.getValue("params").jsonObject
                val sessionId = params.getValue("sessionId").jsonPrimitive.content
                // The session reports back the mode it was started in.
                val mode = params["interactionMode"]?.jsonPrimitive?.content?.let { ""","interactionMode":"$it"""" }.orEmpty()
                """{"sessionId":"$sessionId","settings":{"modelId":"m1","reasoningEffort":"high"$mode}}"""
            }
            "daemon.get_git_diff" -> gitDiff
            "daemon.git_commit" -> """{"success":true}"""
            "daemon.list_models" ->
                """{"models":[{"id":"m1","displayName":"Model One","supportedReasoningEfforts":["low","medium","high"],"defaultReasoningEffort":"medium"},""" +
                    """{"id":"m2","displayName":"Off","disabled":true},{"id":"m3","displayName":"Model Three","supportedReasoningEfforts":["none","low"],"defaultReasoningEffort":"none"}]}"""
            "daemon.get_default_settings" -> defaultSettings
            "daemon.list_skills" -> """{"skills":$skills}"""
            else -> "{}"
        }
        webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","result":$result}""")
        afterAnswer(method)
        if (method == "daemon.load_session") mission?.drop()
    }

    private fun missionEcho(values: JsonObject) = """{"type":"settings_updated","settings":{"missionSettings":$values}}"""

    fun notify(notification: String) {
        checkNotNull(socket).send(
            """{"jsonrpc":"2.0","type":"notification","method":"daemon.session_notification","params":{"sessionId":"$SESSION","notification":$notification}}""",
        )
    }

    fun notifyEvent(method: String, params: String) {
        checkNotNull(socket).send("""{"jsonrpc":"2.0","type":"notification","method":"$method","params":$params}""")
    }

    fun request(id: String, method: String, params: String) {
        checkNotNull(socket).send("""{"jsonrpc":"2.0","type":"request","id":"$id","method":"$method","params":$params}""")
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(code, null)
    }
}

/**
 * A session's mission settings as the daemon keeps them, shared by the daemons a test reconnects through.
 * Until [accepted] they live only in memory, and each load_session echoes them, answers without
 * them, then drops them to [defaults] without an echo, as droid 0.244.0 does. Once accepted, a load
 * answers with them and sends no echo. Echoes reach only daemons whose connection loaded the session.
 * A non-[orchestrator] is a plain chat that was sent mission settings, which loads the same way.
 */
internal class MissionMemory(
    @Volatile var defaults: String,
    @Volatile var accepted: Boolean = false,
    val orchestrator: Boolean = true,
) {
    @Volatile
    var values: JsonObject = json(defaults)
        private set

    fun change(patch: JsonObject): JsonObject = synchronized(this) { JsonObject(values + patch).also { values = it } }

    fun change(patch: String) = change(json(patch))

    /** How many load_session answers have gone out. */
    @Volatile
    var loads = 0
        private set

    fun drop() = synchronized(this) {
        if (!accepted) values = json(defaults)
        loads++
    }

    private fun json(text: String) = FrameCodec.json.parseToJsonElement(text).jsonObject
}

internal val syntheticCredentials = CredentialSource { Credential.ApiKey("synthetic-key") }

/** Serves each [ScriptedDaemon] from its own MockWebServer and connects to it as machine "box". */
internal class DaemonHarness(private val broker: ApprovalsBroker) : AutoCloseable {
    private val servers = mutableListOf<MockWebServer>()
    private val daemons = mutableListOf<ScriptedDaemon>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient()

    /** [sockets] is how many times the connection may open its socket, reconnects included. */
    suspend fun connect(
        daemon: ScriptedDaemon,
        sockets: Int = 1,
        backoff: BackoffPolicy = BackoffPolicy(baseMillis = 20, capMillis = 50),
        timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
        machineId: MachineId = MachineId("box"),
    ): ReadyStretch {
        val server = MockWebServer().also { servers += it }
        daemons += daemon
        repeat(sockets) { server.enqueue(MockResponse.Builder().webSocketUpgrade(daemon).build()) }
        server.start()
        val connection = DaemonConnection(
            Endpoint.Direct("ws://127.0.0.1:${server.port}"),
            DaemonCredential.ApiKey("synthetic-key"),
            client,
            broker.handlersFor(machineId),
            scope,
            backoff = backoff,
            timeSource = timeSource,
        )
        connection.connect()
        return withTimeout(5_000) { connection.readyStretch.filterNotNull().first() }
    }

    /** Tracks [connection]'s active [ReadyStretch] under [machineId], as [MachinesRepository] does. */
    fun follow(scope: CoroutineScope, machineId: String, connection: DaemonConnection): StateFlow<Map<MachineId, ReadyStretch>> {
        val id = MachineId(machineId)
        return connection.readyStretch
            .map { stretch -> if (stretch == null) emptyMap() else mapOf(id to stretch) }
            .stateIn(scope, SharingStarted.Eagerly, connection.readyStretch.value?.let { mapOf(id to it) }.orEmpty())
    }

    override fun close() {
        daemons.forEach { it.releaseHeld() }
        scope.cancel()
        servers.forEach { it.close() }
    }
}

internal suspend fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T = withTimeout(5_000) { first(predicate) }
