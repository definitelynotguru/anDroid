package dev.parthd.android.chat

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.PermissionAnswer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private const val SESSION = "s1"

/**
 * Answers load_session with [transcript] plus [loadExtra] result fields, [failing] methods and the
 * first [failLoads] loads with an error, everything else with `{}`, and lets the test push frames.
 */
private class ScriptedDaemon(
    private val transcript: String,
    private val loadExtra: String = "",
    private val failing: Set<String> = emptySet(),
    @Volatile private var failLoads: Int = 0,
) : WebSocketListener() {
    val calls = ConcurrentLinkedQueue<Pair<String, JsonObject>>()
    val responses = LinkedBlockingQueue<JsonObject>()

    @Volatile
    var socket: WebSocket? = null

    /** Runs on the socket thread before load_session is answered, so its frames land during the load. */
    @Volatile
    var beforeLoad: () -> Unit = {}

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
        calls += method to (frame["params"]?.jsonObject ?: JsonObject(emptyMap()))
        if (method == "daemon.load_session") beforeLoad()
        if (method in failing || (method == "daemon.load_session" && failLoads-- > 0)) {
            webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","error":{"code":-32000,"message":"$method refused"}}""")
            return
        }
        val result = when (method) {
            "daemon.load_session" -> """{"session":{"messages":$transcript,"title":"Fix the build"},"settings":{"modelId":"m1","reasoningEffort":"high","autonomyLevel":"low"}$loadExtra}"""
            "daemon.list_models" -> """{"models":[{"id":"m1","displayName":"Model One"},{"id":"m2","displayName":"Off","disabled":true}]}"""
            else -> "{}"
        }
        webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","result":$result}""")
    }

    fun notify(notification: String) {
        checkNotNull(socket).send(
            """{"jsonrpc":"2.0","type":"notification","method":"daemon.session_notification","params":{"sessionId":"$SESSION","notification":$notification}}""",
        )
    }

    fun request(id: String, method: String, params: String) {
        checkNotNull(socket).send("""{"jsonrpc":"2.0","type":"request","id":"$id","method":"$method","params":$params}""")
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(code, null)
    }
}

class ChatControllerTest {
    private val servers = mutableListOf<MockWebServer>()
    private val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val client = OkHttpClient()
    private val broker = ApprovalsBroker()
    private val credentials = CredentialSource { Credential.ApiKey("synthetic-key") }

    @After
    fun tearDown() {
        chatScope.cancel()
        connectionScope.cancel()
        servers.forEach { it.close() }
    }

    private suspend fun connect(daemon: ScriptedDaemon): DaemonConnection {
        val server = MockWebServer().also { servers += it }
        server.enqueue(MockResponse.Builder().webSocketUpgrade(daemon).build())
        server.start()
        val connection = DaemonConnection(
            Endpoint.Direct("ws://127.0.0.1:${server.port}"),
            DaemonCredential.ApiKey("synthetic-key"),
            client,
            broker.handlersFor("box"),
            connectionScope,
        )
        connection.connect()
        withTimeout(5_000) { connection.state.first { it is ConnectionState.Ready } }
        return connection
    }

    private suspend fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T = withTimeout(5_000) { first(predicate) }

    @Test
    fun loadsStreamsSendsAndReloadsOnANewConnection() = runBlocking {
        val first = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""")
        val connections = MutableStateFlow(mapOf("box" to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)

        chat.status.await { it == ChatStatus.Ready }
        val loaded = chat.state.await { it.items.isNotEmpty() }
        assertEquals(listOf(TranscriptItem.UserMessage("u1", "Hi")), loaded.items)
        assertEquals("Fix the build", loaded.title)
        assertEquals("synthetic-key", first.calls.first { it.first == "daemon.load_session" }.second.getValue("token").jsonPrimitive.content)
        assertEquals(listOf("m1"), chat.models.await { it.isNotEmpty() }.map { it.id })

        first.notify("""{"type":"droid_working_state_changed","newState":"streaming_assistant_message"}""")
        first.notify("""{"type":"assistant_text_delta","messageId":"a1","blockIndex":0,"textDelta":"Hel"}""")
        first.notify("""{"type":"assistant_text_delta","messageId":"a1","blockIndex":0,"textDelta":"lo"}""")
        val streamed = chat.state.await { state -> state.items.any { it is TranscriptItem.AssistantText && it.text == "Hello" } }
        assertTrue(streamed.working)

        chat.send("  Next  ")
        val sent = withTimeout(5_000) {
            while (first.calls.none { it.first == "daemon.add_user_message" }) delay(10)
            first.calls.first { it.first == "daemon.add_user_message" }.second
        }
        assertEquals("Next", sent.getValue("text").jsonPrimitive.content)
        val queued = chat.state.await { it.queued.isNotEmpty() }.queued.single()
        assertEquals("Next", queued.text)
        assertEquals(sent.getValue("messageId").jsonPrimitive.content, queued.id)

        val second = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]},{"id":"a1","role":"assistant","content":[{"type":"text","text":"Hello"}]}]""")
        connections.value = mapOf("box" to connect(second))
        chat.state.await { state -> state.items.size == 2 && !state.working }
        assertEquals(1, second.calls.count { it.first == "daemon.load_session" })
        chat.close()
    }

    @Test
    fun aPermissionRequestShowsInItsSessionAndTheAnswerGoesBack() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf("box" to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        val other = ChatController("box", "s2", connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }

        daemon.request(
            "req-1",
            "daemon.request_permission",
            """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t1","name":"Execute","input":{"command":"ls"}},"confirmationType":"exec"}],
                "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}""",
        )
        val request = chat.state.await { it.pendingPermissions.isNotEmpty() }.pendingPermissions.single()
        assertEquals("req-1", request.requestId)
        assertTrue(other.state.value.pendingPermissions.isEmpty())

        assertTrue(chat.answer(request.requestId, PermissionAnswer("proceed_once")))
        val response = withTimeout(5_000) { daemon.responses.poll(5, TimeUnit.SECONDS) }
        assertEquals("req-1", response.getValue("id").jsonPrimitive.content)
        assertEquals("proceed_once", response.getValue("result").jsonObject.getValue("selectedOption").jsonPrimitive.content)
        chat.state.await { it.pendingPermissions.isEmpty() }
        chat.close()
        other.close()
    }

    @Test
    fun anOldTurnEndingDuringTheLoadDoesNotLeaveTheNewTurnsToolCancelled() = runBlocking {
        val daemon = ScriptedDaemon(
            """[{"id":"u2","role":"user","content":[{"type":"text","text":"Next"}]},
                {"id":"a2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"Execute","input":{"command":"ls"}}]}]""",
            loadExtra = ""","isAgentLoopInProgress":true,"workingState":"executing_tool"""",
        )
        daemon.beforeLoad = { daemon.notify("""{"type":"agent_turn_completed","reason":"completed","turnId":"turn-old"}""") }
        val connections = MutableStateFlow(mapOf("box" to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        fun tool() = chat.state.value.items.filterIsInstance<TranscriptItem.ToolRun>().single { it.key == "t2" }

        daemon.notify("""{"type":"tool_execution_phase_changed","toolUseId":"t2","toolName":"Execute","phase":"executing"}""")
        daemon.notify("""{"type":"session_title_updated","title":"after executing"}""")
        chat.state.await { it.title == "after executing" }
        assertEquals(ToolStatus.Running, tool().status)

        daemon.notify("""{"type":"tool_result","messageId":"a2","toolUseId":"t2","content":"build.gradle.kts"}""")
        chat.state.await { state -> state.items.any { it is TranscriptItem.ToolRun && it.result != null } }
        assertEquals(ToolStatus.Done, tool().status)
        assertEquals("build.gradle.kts", tool().result)
        chat.close()
    }

    @Test
    fun aFailedLoadShowsFailedAndRetryLoadsAgain() = runBlocking {
        val daemon = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""", failLoads = 1)
        val connections = MutableStateFlow(mapOf("box" to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)

        assertEquals(ChatStatus.Failed("daemon.load_session refused"), chat.status.await { it is ChatStatus.Failed })
        chat.retry()
        chat.status.await { it == ChatStatus.Ready }
        assertEquals(2, daemon.calls.count { it.first == "daemon.load_session" })
        assertEquals(listOf(TranscriptItem.UserMessage("u1", "Hi")), chat.state.await { it.items.isNotEmpty() }.items)
        chat.close()
    }

    @Test
    fun aSendBeforeTheSessionIsReadyIsRefusedAndChangesNothing() = runBlocking {
        val loadAnswered = CountDownLatch(1)
        val daemon = ScriptedDaemon("""[{"id":"u1","role":"user","content":[{"type":"text","text":"Hi"}]}]""")
        daemon.beforeLoad = { loadAnswered.await(5, TimeUnit.SECONDS) }
        val connections = MutableStateFlow<Map<String, DaemonConnection>>(emptyMap())
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)

        assertEquals(ChatStatus.Connecting, chat.status.value)
        assertFalse(chat.send("Hello"))
        assertEquals(SessionState(), chat.state.value)

        connections.value = mapOf("box" to connect(daemon))
        chat.status.await { it == ChatStatus.Loading }
        assertFalse(chat.send("Hello"))
        assertEquals(SessionState(), chat.state.value)

        loadAnswered.countDown()
        chat.status.await { it == ChatStatus.Ready }
        assertEquals(listOf(TranscriptItem.UserMessage("u1", "Hi")), chat.state.await { it.items.isNotEmpty() }.items)
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun aBlankSendIsIgnored() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf("box" to connect(daemon)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        val before = chat.state.await { it.settings != null }

        assertFalse(chat.send(" \n\t "))
        delay(200)
        assertEquals(before, chat.state.value)
        assertTrue(daemon.calls.none { it.first == "daemon.add_user_message" })
        chat.close()
    }

    @Test
    fun aRefusedSendReplacesThePendingMessageWithAnErrorThatSurvivesAReload() = runBlocking {
        val first = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val connections = MutableStateFlow(mapOf("box" to connect(first)))
        val chat = ChatController("box", SESSION, connections, credentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.settings != null }

        assertTrue(chat.send("Hello"))
        val failed = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }
        val id = first.calls.single { it.first == "daemon.add_user_message" }.second.getValue("messageId").jsonPrimitive.content
        val error = TranscriptItem.Error("error/$id", "daemon.add_user_message refused")
        assertEquals(listOf(error), failed.items)

        val second = ScriptedDaemon("""[{"id":"u0","role":"user","content":[{"type":"text","text":"Earlier"}]}]""")
        connections.value = mapOf("box" to connect(second))
        val reloaded = chat.state.await { state -> state.items.any { it.key == "u0" } }
        assertEquals(listOf(TranscriptItem.UserMessage("u0", "Earlier"), error), reloaded.items)
        chat.close()
    }
}
