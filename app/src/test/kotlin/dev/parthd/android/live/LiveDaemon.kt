package dev.parthd.android.live

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.parthd.android.MachineId
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.screens.screenshot
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.BackoffPolicy
import dev.parthd.protocol.ConnectionReducer
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.ConnectionTrace
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.InitializeSessionResult
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

const val LIVE_MACHINE = "live"
val LIVE_MACHINE_ID = MachineId(LIVE_MACHINE)
const val LIVE_MODEL = "claude-haiku-5-5"

val AUTH_RETRY_BACKOFF = listOf(5.seconds, 15.seconds)

private const val AUTH_UNAVAILABLE = "Authentication service is temporarily unavailable"

/**
 * Runs [attempt] once, then once more after each wait in [backoff] while it fails only because the
 * daemon could not reach the authentication service. That outage passes on its own, unlike any other
 * failure, which is thrown at once.
 */
internal fun <T> retryWhileAuthUnavailable(
    backoff: List<Duration> = AUTH_RETRY_BACKOFF,
    sleep: (Duration) -> Unit = { Thread.sleep(it.inWholeMilliseconds) },
    attempt: () -> T,
): T {
    for ((index, wait) in backoff.withIndex()) {
        try {
            return attempt()
        } catch (failure: AssertionError) {
            if (AUTH_UNAVAILABLE !in failure.message.orEmpty()) throw failure
            println("LIVE auth retry ${index + 1} in $wait: ${failure.message}")
            sleep(wait)
        }
    }
    return attempt()
}

/** True when a live daemon and an API key are both configured, the condition every live lane needs. */
val liveConfigured: Boolean
    get() = !System.getenv("LIVE_DAEMON").isNullOrBlank() && !System.getenv("FACTORY_API_KEY").isNullOrBlank()

/**
 * A real `droid daemon` at `LIVE_DAEMON`, reached with the `FACTORY_API_KEY` API key over a real
 * WebSocket. The test is skipped when either is missing, so the gate never needs a daemon. Files go
 * under `LANE_DIR`, which `scripts/live-lanes.sh` sets per lane: sessions in a `work-<uuid>` folder
 * that [close] archives and deletes, and screenshots in `shots`.
 */
class LiveDaemon(
    val url: String? = System.getenv("LIVE_DAEMON"),
    private val key: String? = System.getenv("FACTORY_API_KEY"),
    laneDir: File = File(System.getenv("LANE_DIR") ?: "/tmp/anDroid-live/manual"),
    private val authRetryBackoff: List<Duration> = AUTH_RETRY_BACKOFF,
    /** Sees the connection's frames, for a lane that records what the daemon sent. */
    private val trace: ((ConnectionTrace) -> Unit)? = null,
    private val configuredDaemonHome: File? = System.getenv("LANE_DAEMON_HOME")?.takeIf { it.isNotBlank() }?.let(::File),
    private val backoff: BackoffPolicy = BackoffPolicy(),
    private val rawAuthRetryDelay: Duration = 1.seconds,
) : AutoCloseable {
    init {
        assumeTrue("LIVE_DAEMON and FACTORY_API_KEY are not both set", !url.isNullOrBlank() && !key.isNullOrBlank())
    }

    private val apiKey = key!!
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient()
    val broker = ApprovalsBroker()
    val credentials = CredentialSource { Credential.ApiKey(apiKey) }
    private val created = mutableListOf<String>()
    val shots = File(laneDir, "shots")

    /** The isolated HOME of the running lane daemon, set by `scripts/live-lanes.sh` or `LANE_DAEMON_HOME`. */
    val daemonHome: File
        get() {
            val home = configuredDaemonHome
                ?: error("Live daemon HOME is not set; run through scripts/live-lanes.sh against a running lane or set LANE_DAEMON_HOME")
            val homePath = home.toPath()
            val factoryPath = homePath.resolve(".factory")
            check(Files.isDirectory(homePath, LinkOption.NOFOLLOW_LINKS)) { "Live daemon HOME ${home.path} is not a real directory" }
            check(Files.isDirectory(factoryPath, LinkOption.NOFOLLOW_LINKS)) { "Live daemon HOME ${home.path} has no real .factory directory" }
            val expectedOwner = System.getProperty("user.name")
            check(Files.getOwner(homePath, LinkOption.NOFOLLOW_LINKS).name == expectedOwner) { "Live daemon HOME ${home.path} is not owned by $expectedOwner" }
            check(Files.getOwner(factoryPath, LinkOption.NOFOLLOW_LINKS).name == expectedOwner) { "Live daemon .factory under ${home.path} is not owned by $expectedOwner" }
            val userHome = File(System.getProperty("user.home")).toPath().toRealPath()
            check(homePath.toRealPath() != userHome) { "Live daemon HOME must not be the caller's host HOME (${home.path})" }
            return home
        }

    val connection: DaemonConnection = try {
        retryWhileAuthUnavailable(authRetryBackoff, attempt = ::connect)
    } catch (failure: Throwable) {
        release()
        throw failure
    }

    private fun connect(): DaemonConnection {
        val connection = DaemonConnection(Endpoint.Direct(url!!), DaemonCredential.ApiKey(apiKey), client, broker.handlersFor(MachineId(LIVE_MACHINE)), scope, backoff = backoff, trace = trace)
        connection.connect()
        // A closed port only backs off and retries, so its first failure ends the wait at once. A
        // refused key check also backs off, and the connection retries it until it is confirmed.
        val settled = runBlocking {
            withTimeoutOrNull(CONNECT_TIMEOUT) {
                connection.state.first {
                    it is ConnectionState.Ready || it is ConnectionState.Offline || it is ConnectionState.Backoff && it.rejections == 0
                }
            }
        }
        if (settled is ConnectionState.Ready) return connection
        connection.close()
        fail(
            when (settled) {
                is ConnectionState.Backoff -> "Could not connect to the daemon at $url: ${settled.cause}"
                null -> "The daemon at $url did not get ready within $CONNECT_TIMEOUT"
                else -> "The daemon at $url refused the connection: $settled"
            },
        )
        error("unreachable")
    }

    /** Made only once the connection is ready, so a failed connect leaves nothing behind. */
    val folder: File = File(laneDir, "work-${UUID.randomUUID()}").apply { mkdirs() }

    val connections: StateFlow<Map<MachineId, ReadyStretch>> = connection.readyStretch
        .map { stretch -> if (stretch == null) emptyMap() else mapOf(MachineId(LIVE_MACHINE) to stretch) }
        .stateIn(scope, SharingStarted.Eagerly, mapOf(MachineId(LIVE_MACHINE) to checkNotNull(connection.readyStretch.value)))

    /** A new session in [folder] on [LIVE_MODEL] with reasoning and autonomy off, to keep real turns cheap. */
    fun newSession(title: String = "anDroid live harness"): InitializeSessionResult = runBlocking {
        connection.call(
            DaemonMethods.InitializeSession,
            InitializeSessionParams(
                cwd = folder.path,
                token = apiKey,
                autonomyLevel = "off",
                modelId = LIVE_MODEL,
                reasoningEffort = "off",
                title = title,
            ),
        )
    }.also { synchronized(created) { created += it.sessionId } }

    /** The app's own controller for [sessionId], as the chat route builds it. Closed with the scope on [close]. */
    fun chat(sessionId: String) = ChatController(LIVE_MACHINE, sessionId, connections, credentials, broker, scope)

    /**
     * One JSON-RPC call on a fresh socket, encoded by hand instead of through the app's codec, so
     * a lane can check what the app shows against what the daemon says.
     */
    fun raw(method: String, params: JsonObject = JsonObject(emptyMap())): JsonObject = runBlocking {
        val frames = Channel<JsonObject>(Channel.UNLIMITED)
        val opened = CompletableDeferred<WebSocket>()
        val socket = client.newWebSocket(
            Request.Builder().url(url!!).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.complete(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    frames.trySend(Json.parseToJsonElement(text).jsonObject)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    opened.completeExceptionally(t)
                    frames.close(t)
                }
            },
        )
        try {
            withTimeout(CONNECT_TIMEOUT + CALL_TIMEOUT) {
                opened.await()
                suspend fun exchange(method: String, params: JsonObject): JsonObject {
                    val id = UUID.randomUUID().toString()
                    val request = buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("factoryApiVersion", FrameCodec.FACTORY_API_VERSION)
                        put("factoryProtocolVersion", FrameCodec.FACTORY_PROTOCOL_VERSION)
                        put("type", "request")
                        put("id", id)
                        put("method", method)
                        put("params", params)
                    }
                    check(socket.send(request.toString())) { "$method could not be sent, the socket is closed" }
                    while (true) {
                        val frame = frames.receive()
                        if ((frame["id"] as? JsonPrimitive)?.content == id) return frame
                    }
                }
                suspend fun send(method: String, params: JsonObject): JsonObject {
                    val frame = exchange(method, params)
                    frame["error"]?.takeUnless { it is JsonNull }?.let { error("$method failed: $it") }
                    return frame["result"] as? JsonObject ?: error("$method replied without a result: $frame")
                }
                suspend fun authenticate() {
                    repeat(ConnectionReducer.REJECTIONS_TO_CONFIRM) { attempt ->
                        val refusal = exchange("daemon.authenticate", authenticateParams())["error"]?.takeUnless { it is JsonNull }?.jsonObject ?: return
                        val unconfirmed = refusal["code"]?.jsonPrimitive?.intOrNull == DaemonError.AUTHENTICATION_ERROR &&
                            (refusal["data"] as? JsonObject)?.get("reason") == null
                        if (!unconfirmed || attempt == ConnectionReducer.REJECTIONS_TO_CONFIRM - 1) error("daemon.authenticate failed: $refusal")
                        delay(rawAuthRetryDelay)
                    }
                }
                authenticate()
                send(method, params)
            }
        } finally {
            socket.close(1000, null)
        }
    }

    private fun authenticateParams() = buildJsonObject {
        put("apiKey", apiKey)
        put("connectionId", UUID.randomUUID().toString())
        put("caller", "sdk")
        putJsonObject("metadata") {
            putJsonObject("tracing") {
                put("app", "sdk")
                put("machineType", "local")
                put("daemonTransport", "ws_localhost")
            }
            putJsonObject("sdk") {
                put("language", "typescript")
                put("version", "0.9.1")
            }
        }
    }

    /** `daemon.load_session` through [raw], with this lane's key as the token the daemon requires. */
    fun rawLoadSession(sessionId: String): JsonObject = raw(
        "daemon.load_session",
        buildJsonObject {
            put("sessionId", sessionId)
            put("token", apiKey)
        },
    )

    /** Captures [content] through `screens/Screenshots.kt` straight into [shots] and returns the PNG. */
    fun screenshot(
        compose: ComposeContentTestRule,
        name: String,
        prepare: ComposeContentTestRule.() -> Unit = {},
        content: @Composable () -> Unit,
    ): File {
        compose.screenshot(name, dir = shots, prepare = prepare, content = content)
        return File(shots, "$name.png").also { println("LIVE screenshot ${it.absolutePath}") }
    }

    /** Archives every session this lane made and deletes [folder], then fails if any archive or the delete failed. */
    override fun close() {
        val failures = try {
            runBlocking {
                synchronized(created) { created.toList() }.mapNotNull { id ->
                    runCatching { connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true), CALL_TIMEOUT) }
                        .exceptionOrNull()?.let { "archive $id: ${it.message}" }
                }
            }
        } finally {
            connection.close()
            release()
        }
        val deleted = folder.deleteRecursively()
        val problems = failures + listOfNotNull("delete ${folder.path}".takeUnless { deleted })
        if (problems.isNotEmpty()) fail("Lane cleanup failed: ${problems.joinToString()}")
    }

    private fun release() {
        scope.cancel()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    companion object {
        /** Covers 3 key checks that each time out after 10 s, the backoff between them, and a 4th. */
        val CONNECT_TIMEOUT = 60.seconds
        val CALL_TIMEOUT = 30.seconds
    }
}
