package dev.parthd.android.live

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.screens.screenshot
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.InitializeSessionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.URI
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

const val LIVE_MACHINE = "live"
const val LIVE_MODEL = "claude-haiku-5-5"

/**
 * A real `droid daemon` at `LIVE_DAEMON`, reached with the `FACTORY_API_KEY` API key over a real
 * WebSocket. The test is skipped when either is missing, so the gate never needs a daemon. Sessions
 * it creates live in a throwaway folder under `/tmp/anDroid-live/<port>` and are archived on [close].
 */
class LiveDaemon(
    val url: String? = System.getenv("LIVE_DAEMON"),
    private val key: String? = System.getenv("FACTORY_API_KEY"),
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

    /** This lane's own folder, so lanes on other ports never share files or sessions. */
    val folder: File = File("/tmp/anDroid-live/${URI(url!!).port}/work-${UUID.randomUUID()}").apply { mkdirs() }

    val connection: DaemonConnection = DaemonConnection(
        Endpoint.Direct(url!!),
        DaemonCredential.ApiKey(apiKey),
        client,
        broker.handlersFor(LIVE_MACHINE),
        scope,
    ).also { connection ->
        connection.connect()
        // A closed port only backs off and retries, so its first failure ends the wait at once. The
        // longer timeout is for the daemon's authenticate, which has stalled past 10 s on its API call.
        val settled = runBlocking {
            withTimeoutOrNull(CONNECT_TIMEOUT) {
                connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Backoff || it is ConnectionState.Offline }
            }
        }
        if (settled !is ConnectionState.Ready) {
            connection.close()
            scope.cancel()
            fail(
                when (settled) {
                    is ConnectionState.Backoff -> "Could not connect to the daemon at $url: ${settled.cause}"
                    null -> "The daemon at $url did not get ready within $CONNECT_TIMEOUT"
                    else -> "The daemon at $url refused the connection: $settled"
                },
            )
        }
    }

    val connections: StateFlow<Map<String, DaemonConnection>> = MutableStateFlow(mapOf(LIVE_MACHINE to connection))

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
    fun raw(method: String, params: String = "{}"): JsonObject = runBlocking {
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
            withTimeout(CALL_TIMEOUT) {
                opened.await()
                suspend fun send(method: String, params: String): JsonObject {
                    val id = UUID.randomUUID().toString()
                    socket.send(
                        """{"jsonrpc":"2.0","factoryApiVersion":"${FrameCodec.FACTORY_API_VERSION}",""" +
                            """"factoryProtocolVersion":"${FrameCodec.FACTORY_PROTOCOL_VERSION}","type":"request","id":"$id","method":"$method","params":$params}""",
                    )
                    while (true) {
                        val frame = frames.receive()
                        if (frame["id"]?.jsonPrimitive?.content != id) continue
                        frame["error"]?.let { error("$method failed: $it") }
                        return frame.getValue("result").jsonObject
                    }
                }
                send(
                    "daemon.authenticate",
                    """{"apiKey":${Json.encodeToString(apiKey)},"connectionId":"${UUID.randomUUID()}","caller":"sdk",""" +
                        """"metadata":{"tracing":{"app":"sdk","machineType":"local","daemonTransport":"ws_localhost"},"sdk":{"language":"typescript","version":"0.9.1"}}}""",
                )
                send(method, params)
            }
        } finally {
            socket.close(1000, null)
        }
    }

    /**
     * Captures [content] through `screens/Screenshots.kt` and moves the PNG to `$LANE_OUT/<name>.png`,
     * or `build/screenshots/live/<name>.png` without `LANE_OUT`. Returns the file.
     */
    fun screenshot(
        compose: ComposeContentTestRule,
        name: String,
        prepare: ComposeContentTestRule.() -> Unit = {},
        content: @Composable () -> Unit,
    ): File {
        compose.screenshot(name, prepare = prepare, content = content)
        val dir = File(System.getenv("LANE_OUT") ?: "build/screenshots/live").apply { mkdirs() }
        val source = File("build/screenshots/$name.png")
        val target = source.copyTo(File(dir, "$name.png"), overwrite = true)
        source.delete()
        println("LIVE screenshot ${target.absolutePath}")
        return target
    }

    override fun close() {
        runBlocking {
            for (id in synchronized(created) { created.toList() }) {
                runCatching { connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true), CALL_TIMEOUT) }
                    .onFailure { println("LIVE could not archive $id: ${it.message}") }
            }
        }
        connection.close()
        scope.cancel()
    }

    companion object {
        val CONNECT_TIMEOUT = 30.seconds
        val CALL_TIMEOUT = 30.seconds
    }
}
