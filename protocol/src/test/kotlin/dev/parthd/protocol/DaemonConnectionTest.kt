package dev.parthd.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class DaemonConnectionTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    /** Receives the client's frames in order; the test drives what the server sends back. */
    private class ServerSocket : WebSocketListener() {
        val received = LinkedBlockingQueue<JsonObject>()
        private var socket: WebSocket? = null

        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            socket = webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received.add(FrameCodec.json.parseToJsonElement(text).jsonObject)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }

        // Blocking here would stall runBlocking's event loop and the coroutines under test with it.
        suspend fun take(): JsonObject = withContext(Dispatchers.IO) {
            received.poll(10, TimeUnit.SECONDS) ?: throw AssertionError("server got no frame within 10 s")
        }

        fun send(frame: JsonObject) = sendText(frame.toString())

        fun sendText(text: String) {
            socket?.send(text) ?: throw AssertionError("server socket is not open")
        }

        fun close(code: Int, reason: String) {
            socket?.close(code, reason) ?: throw AssertionError("server socket is not open")
        }
    }

    private val handlers = object : ServerRequestHandlers {
        override suspend fun onPermission(request: PermissionRequest) = PermissionAnswer(selectedOption = "proceed_once")

        override suspend fun onAskUser(request: AskUserRequest) =
            AskUserAnswer(request.questions.map { AskUserAnswer.Answer(it.index, it.question, it.options.first()) })
    }

    private fun upgrade(socket: ServerSocket) {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(socket).build())
    }

    private fun connect(
        endpoint: Endpoint,
        socket: ServerSocket,
        scope: CoroutineScope = this.scope,
        backoff: BackoffPolicy = BackoffPolicy(),
        credential: DaemonCredential = DaemonCredential.ApiKey("test-key"),
        onFrame: ((FrameDirection, String) -> Unit)? = null,
    ): DaemonConnection {
        server.start()
        upgrade(socket)
        val url = server.url("/").toString().replace("http", "ws")
        val connection = DaemonConnection(
            endpoint = when (endpoint) {
                is Endpoint.Relay -> Endpoint.Relay(url, endpoint.token)
                is Endpoint.Direct -> Endpoint.Direct(url)
            },
            credential = credential,
            client = OkHttpClient(),
            handlers = handlers,
            scope = scope,
            backoff = backoff,
            onFrame = onFrame,
        )
        connection.connect()
        return connection
    }

    /** Answers `daemon.authenticate` on a direct socket and waits for Ready. */
    private suspend fun authenticate(connection: DaemonConnection, socket: ServerSocket) {
        val authenticate = socket.take()
        assertEquals("daemon.authenticate", authenticate["method"]?.jsonPrimitive?.content)
        socket.send(authenticateResponse(authenticate["id"]!!.jsonPrimitive.content))
        withTimeout(10_000) {
            assertEquals(ConnectionState.Ready("user_1", "org_1"), connection.state.first { it is ConnectionState.Ready })
        }
    }

    private fun sessionNotification(sessionId: String) = buildJsonObject {
        put("type", "notification")
        put("method", "test.event")
        put("params", buildJsonObject { put("sessionId", sessionId) })
    }

    private fun divergenceResponse(id: String, ahead: Int, behind: Int) = buildJsonObject {
        put("type", "response")
        put("id", id)
        put("result", buildJsonObject {
            put("status", "tracked")
            put("ahead", ahead)
            put("behind", behind)
        })
    }

    private fun authenticateResponse(id: String) = buildJsonObject {
        put("type", "response")
        put("id", id)
        put("result", buildJsonObject {
            put("userId", "user_1")
            put("orgId", "org_1")
        })
    }

    @Test
    fun relayHandshakeAuthenticateAndPermission() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Relay("", "test-key"), socket)

        val relayAuth = socket.take()
        assertEquals("relay.authenticate", relayAuth["method"]?.jsonPrimitive?.content)
        assertEquals("test-key", relayAuth["token"]?.jsonPrimitive?.content)
        assertEquals(null, relayAuth["jsonrpc"])
        socket.send(buildJsonObject {
            put("type", "relay.auth_ok")
            put("clientId", "client-1")
        })
        assertEquals(ConnectionState.RelayAuth(), connection.state.value)

        val authenticate = socket.take()
        assertEquals("request", authenticate["type"]?.jsonPrimitive?.content)
        assertEquals("daemon.authenticate", authenticate["method"]?.jsonPrimitive?.content)
        assertEquals("2.0", authenticate["jsonrpc"]?.jsonPrimitive?.content)
        assertEquals("1.201.1", authenticate["factoryProtocolVersion"]?.jsonPrimitive?.content)
        val params = authenticate["params"]!!.jsonObject
        assertEquals("test-key", params["apiKey"]?.jsonPrimitive?.content)
        assertEquals("sdk", params["caller"]?.jsonPrimitive?.content)
        val sdk = params["metadata"]!!.jsonObject["sdk"]!!.jsonObject
        assertEquals("typescript", sdk["language"]?.jsonPrimitive?.content)

        socket.send(authenticateResponse(authenticate["id"]!!.jsonPrimitive.content))
        withTimeout(10_000) {
            assertEquals(ConnectionState.Ready("user_1", "org_1"), connection.state.first { it is ConnectionState.Ready })
        }

        socket.send(buildJsonObject {
            put("type", "request")
            put("id", "req-9")
            put("method", "daemon.request_permission")
            put("params", buildJsonObject {
                put("sessionId", "session-1")
                put("options", kotlinx.serialization.json.JsonArray(emptyList()))
            })
        })

        val request = withTimeout(10_000) {
            connection.events.filterIsInstance<PermissionRequest>().first()
        }
        assertEquals("session-1", request.sessionId)
        assertEquals("req-9", request.requestId)

        val answer = socket.take()
        assertEquals("response", answer["type"]?.jsonPrimitive?.content)
        assertEquals("req-9", answer["id"]?.jsonPrimitive?.content)
        assertEquals(
            JsonObject(mapOf("sessionId" to JsonPrimitive("session-1"), "selectedOption" to JsonPrimitive("proceed_once"))),
            answer["result"],
        )

        connection.close()
        assertEquals(ConnectionState.Idle, connection.state.value)
        connection.close()
    }

    @Test
    fun accessTokenAuthenticatesWithTokenNotApiKey() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, credential = DaemonCredential.AccessToken("workos-access-token"))

        val params = socket.take()["params"]!!.jsonObject
        assertEquals("workos-access-token", params["token"]?.jsonPrimitive?.content)
        assertEquals(null, params["apiKey"])
        connection.close()
    }

    @Test
    fun directCallRoundTripsAndMapsErrors() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)

        val authenticate = socket.take()
        assertEquals("daemon.authenticate", authenticate["method"]?.jsonPrimitive?.content)
        socket.send(authenticateResponse(authenticate["id"]!!.jsonPrimitive.content))
        withTimeout(10_000) { connection.state.first { it is ConnectionState.Ready } }

        val result = scope.async {
            connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams(cwd = "/repo", branch = "main"))
        }
        val divergence = socket.take()
        assertEquals("daemon.get_git_branch_divergence", divergence["method"]?.jsonPrimitive?.content)
        assertEquals(
            JsonObject(mapOf("cwd" to JsonPrimitive("/repo"), "branch" to JsonPrimitive("main"))),
            divergence["params"],
        )
        socket.send(buildJsonObject {
            put("type", "response")
            put("id", divergence["id"]!!.jsonPrimitive.content)
            put("result", buildJsonObject {
                put("status", "tracked")
                put("ahead", 2)
                put("behind", 0)
            })
        })
        assertEquals(BranchDivergence("tracked", ahead = 2, behind = 0), withTimeout(10_000) { result.await() })

        val failing = scope.async {
            connection.call(DaemonMethods.GetDefaultSettings, NoParams)
        }
        val settings = socket.take()
        socket.send(buildJsonObject {
            put("type", "response")
            put("id", settings["id"]!!.jsonPrimitive.content)
            put("error", buildJsonObject {
                put("code", -32006)
                put("message", "File changed since the edit started")
            })
        })
        val error = try {
            withTimeout(10_000) { failing.await() }
            throw AssertionError("expected DaemonError")
        } catch (e: DaemonError) {
            e
        }
        assertEquals(DaemonError.CONFLICT, error.code)
        assertEquals("File changed since the edit started", error.message)

        connection.close()
    }

    @Test
    fun close4000ReportsComputerOfflineAndFailsPendingCalls() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Relay("", "test-key"), socket)
        socket.take()
        socket.send(buildJsonObject {
            put("type", "relay.auth_ok")
            put("clientId", "client-1")
        })
        val authenticate = socket.take()
        socket.send(authenticateResponse(authenticate["id"]!!.jsonPrimitive.content))
        withTimeout(10_000) { connection.state.first { it is ConnectionState.Ready } }

        val stuck = scope.async {
            connection.call(DaemonMethods.GetDefaultSettings, NoParams)
        }
        socket.take()
        socket.close(4000, "computer not connected")

        withTimeout(10_000) {
            assertEquals(
                ConnectionState.Offline(OfflineReason.ComputerOffline),
                connection.state.first { it is ConnectionState.Offline },
            )
        }
        try {
            withTimeout(10_000) { stuck.await() }
            throw AssertionError("expected ConnectionLostException")
        } catch (e: ConnectionLostException) {
            assertTrue(e.message!!.contains("computer not connected"))
        }

        try {
            connection.call(DaemonMethods.GetDefaultSettings, NoParams, timeout = kotlin.time.Duration.parse("5s"))
            throw AssertionError("expected NotConnectedException")
        } catch (e: NotConnectedException) {
            assertEquals(ConnectionState.Offline(OfflineReason.ComputerOffline), e.state)
        }
    }

    @Test
    fun closeDropsQueuedFramesStopsTheReaderAndCanReconnect() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val connectionScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val markerSeen = CountDownLatch(1)
            val first = ServerSocket()
            val connection = connect(Endpoint.Direct(""), first, scope = connectionScope) { direction, text ->
                if (direction == FrameDirection.Down && text.contains("test.marker")) markerSeen.countDown()
            }
            authenticate(connection, first)

            val received = Collections.synchronizedList(mutableListOf<SessionEvent>())
            val subscribed = CompletableDeferred<Unit>()
            val collector = launch(Dispatchers.IO) {
                connection.events.onSubscription { subscribed.complete(Unit) }.collect { received.add(it) }
            }
            subscribed.await()

            // Holds the connection's only thread so the frames below queue up unread.
            val blocked = CountDownLatch(1)
            val release = CountDownLatch(1)
            connectionScope.launch {
                blocked.countDown()
                release.await()
            }
            withContext(Dispatchers.IO) { assertTrue(blocked.await(10, TimeUnit.SECONDS)) }
            first.send(sessionNotification("s-old"))
            // OkHttp delivers one socket's frames in order, so seeing the marker means the notification is queued.
            first.send(buildJsonObject {
                put("type", "notification")
                put("method", "test.marker")
            })
            withContext(Dispatchers.IO) { assertTrue(markerSeen.await(10, TimeUnit.SECONDS)) }

            connection.close()
            assertEquals(ConnectionState.Idle, connection.state.value)
            release.countDown()

            delay(300)
            assertEquals(emptyList<SessionEvent>(), received.toList())
            withTimeout(5_000) {
                while (connectionScope.coroutineContext.job.children.any { it.isActive }) delay(10)
            }

            val second = ServerSocket()
            upgrade(second)
            connection.connect()
            authenticate(connection, second)
            second.send(sessionNotification("s-new"))
            withTimeout(10_000) {
                while (received.isEmpty()) delay(10)
            }
            assertEquals(
                listOf("s-new" to "test.event"),
                received.toList().map { (it as SessionEvent.Unknown).sessionId to it.type },
            )

            collector.cancel()
            connection.close()
        } finally {
            connectionScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun malformedFramesAreDroppedAndCallsStillWork() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)

        MALFORMED_FRAMES.forEach(socket::sendText)

        val result = scope.async {
            connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams(cwd = "/repo", branch = "main"))
        }
        val request = socket.take()
        socket.send(divergenceResponse(request["id"]!!.jsonPrimitive.content, ahead = 7, behind = 3))
        assertEquals(BranchDivergence("tracked", ahead = 7, behind = 3), withTimeout(10_000) { result.await() })
        assertEquals(ConnectionState.Ready("user_1", "org_1"), connection.state.value)

        connection.close()
    }

    @Test
    fun concurrentCallsGetTheirOwnResponses() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)

        val calls = listOf("b0", "b1", "b2", "b3", "b4").map { branch ->
            scope.async {
                connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams(cwd = "/repo", branch = branch))
            }
        }
        val requests = List(5) { socket.take() }
        assertEquals(5, requests.map { it["id"]!!.jsonPrimitive.content }.toSet().size)
        for (request in requests.reversed()) {
            val branch = request["params"]!!.jsonObject["branch"]!!.jsonPrimitive.content
            val index = branch.removePrefix("b").toInt()
            socket.send(divergenceResponse(request["id"]!!.jsonPrimitive.content, ahead = index + 1, behind = index * 10))
        }

        assertEquals(
            listOf(
                BranchDivergence("tracked", ahead = 1, behind = 0),
                BranchDivergence("tracked", ahead = 2, behind = 10),
                BranchDivergence("tracked", ahead = 3, behind = 20),
                BranchDivergence("tracked", ahead = 4, behind = 30),
                BranchDivergence("tracked", ahead = 5, behind = 40),
            ),
            withTimeout(10_000) { calls.awaitAll() },
        )

        connection.close()
    }

    @Test
    fun relayAuthErrorGoesOfflineWithoutRetrying() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Relay("", "bad-token"), socket, backoff = BackoffPolicy(baseMillis = 50, capMillis = 50))
        // A retry would connect here, so the request count below would show it.
        upgrade(ServerSocket())

        assertEquals("relay.authenticate", socket.take()["method"]?.jsonPrimitive?.content)
        socket.send(buildJsonObject {
            put("type", "relay.auth_error")
            put("message", "bad token")
        })

        withTimeout(10_000) {
            assertEquals(
                ConnectionState.Offline(OfflineReason.AuthRejected),
                connection.state.first { it is ConnectionState.Offline },
            )
        }
        delay(1_500)
        assertEquals(1, server.requestCount)
        assertEquals(ConnectionState.Offline(OfflineReason.AuthRejected), connection.state.value)
    }
}
