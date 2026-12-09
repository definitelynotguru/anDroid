package dev.parthd.protocol

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.Decoder
import kotlin.time.AbstractLongTimeSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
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
import kotlinx.coroutines.withTimeoutOrNull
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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
        /** Counts down once the client has answered a close, which it does only after reading every earlier frame. */
        val closeAnswered = CountDownLatch(1)
        private var socket: WebSocket? = null

        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            socket = webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received.add(FrameCodec.json.parseToJsonElement(text).jsonObject)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closeAnswered.countDown()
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

    @Test
    fun aConnectionBuiltWithoutAnIntervalPingsEvery30sOverTheCallersOwnInterval() {
        val connection = DaemonConnection(
            Endpoint.Direct("ws://127.0.0.1:1/"),
            DaemonCredential.ApiKey("test-key"),
            OkHttpClient.Builder().pingInterval(java.time.Duration.ofSeconds(5)).build(),
            handlers,
            scope,
        )

        assertEquals(30_000, connection.socketClient.pingIntervalMillis)
    }

    @Test
    fun aPathThatGoesSilentWithoutACloseLeavesReady() = runBlocking {
        server.start()
        val socket = ServerSocket()
        upgrade(socket)
        SilentProxy(server.hostName, server.port).use { proxy ->
            val connection = DaemonConnection(
                Endpoint.Direct("ws://127.0.0.1:${proxy.port}/"),
                DaemonCredential.ApiKey("test-key"),
                OkHttpClient(),
                handlers,
                scope,
                pingInterval = 200.milliseconds,
            )
            connection.connect()
            authenticate(connection, socket)

            proxy.goSilent()

            withTimeout(5_000) { connection.state.first { it !is ConnectionState.Ready } }
            Unit
        }
    }

    @Test
    fun aSilentPathReconnectsAndAuthenticatesOnANewSocket() = runBlocking {
        server.start()
        val first = ServerSocket()
        upgrade(first)
        val second = ServerSocket()
        upgrade(second)
        SilentProxy(server.hostName, server.port).use { proxy ->
            val connection = DaemonConnection(
                Endpoint.Direct("ws://127.0.0.1:${proxy.port}/"),
                DaemonCredential.ApiKey("test-key"),
                OkHttpClient(),
                handlers,
                scope,
                backoff = BackoffPolicy(baseMillis = 50, capMillis = 50),
                pingInterval = 200.milliseconds,
            )
            connection.connect()
            authenticate(connection, first)

            proxy.goSilent()

            withTimeout(5_000) { connection.state.first { it !is ConnectionState.Ready } }
            authenticate(connection, second)
            connection.close()
        }
    }

    /**
     * Forwards bytes both ways. [goSilent] drops the bytes of every connection open at that moment and keeps
     * its sockets open, as a network path that dies does. Connections made after it forward again.
     */
    private class SilentProxy(host: String, port: Int) : AutoCloseable {
        private val listener = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<java.net.Socket>()
        private val silenced = java.util.concurrent.CopyOnWriteArraySet<java.net.Socket>()

        val port: Int get() = listener.localPort

        init {
            kotlin.concurrent.thread(isDaemon = true) {
                while (true) {
                    val client = runCatching { listener.accept() }.getOrNull() ?: break
                    val upstream = java.net.Socket(host, port)
                    sockets += client
                    sockets += upstream
                    pump(client, upstream)
                    pump(upstream, client)
                }
            }
        }

        fun goSilent() {
            silenced += sockets
        }

        private fun pump(from: java.net.Socket, to: java.net.Socket) = kotlin.concurrent.thread(isDaemon = true) {
            val buffer = ByteArray(8192)
            runCatching {
                while (true) {
                    val read = from.getInputStream().read(buffer)
                    if (read < 0) break
                    if (from !in silenced) to.getOutputStream().apply { write(buffer, 0, read); flush() }
                }
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { runCatching { it.close() } }
        }
    }

    private fun upgrade(socket: ServerSocket) {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(socket).build())
    }

    private class FakeTimeSource : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
        @Volatile private var nowMs: Long = 0L

        override fun read(): Long = nowMs

        operator fun plusAssign(duration: Duration) {
            nowMs += duration.inWholeMilliseconds
        }
    }

    private fun connect(
        endpoint: Endpoint,
        socket: ServerSocket,
        scope: CoroutineScope = this.scope,
        backoff: BackoffPolicy = BackoffPolicy(),
        credential: DaemonCredential = DaemonCredential.ApiKey("test-key"),
        maxQueuedCharacters: Int = DaemonConnection.DEFAULT_MAX_QUEUED_CHARACTERS,
        timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
        trace: ((ConnectionTrace) -> Unit)? = null,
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
            maxQueuedCharacters = maxQueuedCharacters,
            trace = trace,
            timeSource = timeSource,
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
        assertEquals(ConnectionState.RelayAuth(), connection.state.value)
        socket.send(buildJsonObject {
            put("type", "relay.auth_ok")
            put("clientId", "client-1")
        })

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

        val permission = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000) { connection.events.filterIsInstance<PermissionRequest>().first() }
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

        val request = permission.await()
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
    fun tracerSeesThePathToReadyAndBothFrameDirections() = runBlocking {
        val socket = ServerSocket()
        // OkHttp can still trace "socket closing" after close() returns, while the assertions read the list.
        val traces = CopyOnWriteArrayList<ConnectionTrace>()
        val connection = connect(Endpoint.Direct(""), socket, trace = { traces += it })

        authenticate(connection, socket)
        connection.close()

        val lines = traces.filterIsInstance<ConnectionTrace.Line>().map { it.text }
        assertTrue(lines.any { it.startsWith("Connect : Idle -> Connecting") })
        assertTrue(lines.any { it.contains("-> Ready(userId=user_1, orgId=org_1)") })
        assertTrue(lines.any { it.startsWith("socket opened: HTTP 101") })
        val frames = traces.filterIsInstance<ConnectionTrace.Frame>()
        assertTrue(frames.any { it.direction == FrameDirection.Up && "daemon.authenticate" in it.text })
        assertTrue(frames.any { it.direction == FrameDirection.Down && "user_1" in it.text })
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
    fun whoeverSeesAConnectionReadyAlsoSeesItsNewStretch() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        // Unconfined runs the watcher inside the state change, before anything that follows it.
        val seen = CompletableDeferred<ReadyStretch?>()
        val watching = scope.launch(Dispatchers.Unconfined) {
            connection.state.first { it is ConnectionState.Ready }
            seen.complete(connection.readyStretch.value)
        }

        authenticate(connection, socket)

        val stretch = withTimeout(5_000) { seen.await() }
        assertNotNull(stretch)
        assertSame(connection, stretch!!.connection)
        assertTrue(stretch.isActive)
        watching.cancel()
        connection.close()
    }

    @Test
    fun leavingReadyCancelsStretchSynchronouslyAndBlocksStaleCallsAcrossReconnect() = runBlocking {
        val first = ServerSocket()
        val second = ServerSocket()
        val connection = connect(Endpoint.Direct(""), first, backoff = BackoffPolicy(baseMillis = 20, capMillis = 50))
        upgrade(second)
        authenticate(connection, first)
        val firstStretch = connection.readyStretch.value!!
        assertTrue(firstStretch.isActive)

        val activeOnDrop = CompletableDeferred<Boolean>()
        val stretchOnDrop = CompletableDeferred<ReadyStretch?>()
        val dropWatcher = scope.launch(Dispatchers.Unconfined) {
            connection.state.first { it !is ConnectionState.Ready }
            activeOnDrop.complete(firstStretch.isActive)
            stretchOnDrop.complete(connection.readyStretch.value)
        }

        val entered = CompletableDeferred<Unit>()
        val whileActiveResult = scope.async {
            firstStretch.whileActive {
                entered.complete(Unit)
                CompletableDeferred<String>().await()
            }
        }
        withTimeout(5_000) { entered.await() }

        first.close(1011, "drop")

        assertFalse("stretch scope must cancel synchronously before leaving Ready", withTimeout(5_000) { activeOnDrop.await() })
        assertNull("readyStretch must be null before state leaves Ready", withTimeout(5_000) { stretchOnDrop.await() })
        assertNull("whileActive must return null when stretch ends", withTimeout(5_000) { whileActiveResult.await() })
        dropWatcher.cancel()

        authenticate(connection, second)
        val secondStretch = withTimeout(5_000) { connection.readyStretch.first { it != null } }!!
        assertNotSame(firstStretch, secondStretch)
        assertTrue(secondStretch.isActive)
        assertFalse(firstStretch.isActive)

        var rejected = false
        try {
            firstStretch.call(DaemonMethods.GetDefaultSettings, NoParams)
        } catch (_: NotConnectedException) {
            rejected = true
        }
        assertTrue("ended ReadyStretch must reject pre-send calls with NotConnectedException even after reconnect", rejected)
        assertNull("ended ReadyStretch must not send any frame on the new socket", withTimeoutOrNull(150) { second.received.poll(100, TimeUnit.MILLISECONDS) })

        connection.close()
        assertFalse(secondStretch.isActive)
        assertNull(connection.readyStretch.value)
    }

    @Test
    fun reentrantCloseFromReadyStretchObserverLeavesConnectionIdleAndStretchCancelled() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        val observed = CompletableDeferred<ReadyStretch>()
        val observer = scope.launch(Dispatchers.Unconfined) {
            connection.readyStretch.collect { stretch ->
                if (stretch != null && observed.complete(stretch)) {
                    connection.close()
                }
            }
        }
        val auth = socket.take()
        socket.send(authenticateResponse(auth["id"]!!.jsonPrimitive.content))

        val stretch = withTimeout(5_000) { observed.await() }
        withTimeout(5_000) { connection.state.first { it == ConnectionState.Idle } }
        assertEquals(ConnectionState.Idle, connection.state.value)
        assertNull(connection.readyStretch.value)
        assertFalse(stretch.isActive)
        observer.cancel()
    }

    @Test
    fun reentrantCloseFromStretchCancellationCallbackRunsInOrder() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, backoff = BackoffPolicy(baseMillis = 50, capMillis = 50))
        authenticate(connection, socket)
        val stretch = connection.readyStretch.value!!
        val closedFromCallback = CompletableDeferred<Unit>()
        stretch.scope.coroutineContext[kotlinx.coroutines.Job]!!.invokeOnCompletion {
            connection.close()
            closedFromCallback.complete(Unit)
        }

        socket.close(1011, "drop")
        withTimeout(5_000) { closedFromCallback.await() }
        withTimeout(5_000) { connection.state.first { it == ConnectionState.Idle } }
        assertEquals(ConnectionState.Idle, connection.state.value)
        assertNull(connection.readyStretch.value)
        assertFalse(stretch.isActive)
    }

    @Test
    fun whileActiveCancelsLaunchedChildAfterBlockReturnsOnDrop() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val stretch = connection.readyStretch.value!!
        val childStarted = CompletableDeferred<Unit>()
        val childCancelled = CompletableDeferred<Unit>()

        val result = scope.async {
            stretch.whileActive {
                launch {
                    childStarted.complete(Unit)
                    try {
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        childCancelled.complete(Unit)
                    }
                }
                Unit
            }
        }
        withTimeout(5_000) { childStarted.await() }

        socket.close(1011, "drop")
        withTimeout(5_000) { childCancelled.await() }
        assertNull(withTimeout(5_000) { result.await() })
        connection.close()
    }

    @Test
    fun whileActiveCancelsImmediatelyEvenWhileStretchScopeRunsNonCancellable() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val stretch = connection.readyStretch.value!!
        val inNonCancellable = CompletableDeferred<Unit>()
        val holdNonCancellable = CompletableDeferred<Unit>()
        val blockEntered = CompletableDeferred<Unit>()

        val blocker = stretch.scope.launch {
            withContext(kotlinx.coroutines.NonCancellable) {
                inNonCancellable.complete(Unit)
                holdNonCancellable.await()
            }
        }
        val result = scope.async {
            stretch.whileActive {
                blockEntered.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        withTimeout(5_000) {
            inNonCancellable.await()
            blockEntered.await()
        }

        socket.close(1011, "drop")
        assertNull(withTimeout(2_000) { result.await() })
        holdNonCancellable.complete(Unit)
        withTimeout(5_000) { blocker.join() }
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
            val connection = connect(Endpoint.Direct(""), first, scope = connectionScope) { trace ->
                if (trace is ConnectionTrace.Frame && trace.direction == FrameDirection.Down && trace.text.contains("test.marker")) markerSeen.countDown()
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
        delay(250)
        assertEquals(1, server.requestCount)
        assertEquals(ConnectionState.Offline(OfflineReason.AuthRejected), connection.state.value)
    }

    private fun pendingCount(connection: DaemonConnection): Int {
        val field = DaemonConnection::class.java.getDeclaredField("pending").apply { isAccessible = true }
        val lock = DaemonConnection::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(connection)
        return synchronized(lock) { (field.get(connection) as Map<*, *>).size }
    }

    private fun listener(connection: DaemonConnection): WebSocketListener {
        val field = DaemonConnection::class.java.getDeclaredField("listener").apply { isAccessible = true }
        return field.get(connection) as WebSocketListener
    }

    @Test
    fun cancelledAndTimedOutCallsRemovePendingEntriesAndIgnoreLateResponses() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val cancelled = scope.async { connection.call(DaemonMethods.GetDefaultSettings, NoParams) }
        val cancelledId = socket.take()["id"]!!.jsonPrimitive.content
        assertEquals(1, pendingCount(connection))
        cancelled.cancelAndJoin()
        assertEquals(0, pendingCount(connection))
        val timedOut = scope.async {
            connection.call(DaemonMethods.GetDefaultSettings, NoParams, timeout = 100.milliseconds)
        }
        val timedOutId = socket.take()["id"]!!.jsonPrimitive.content
        try {
            timedOut.await()
            throw AssertionError("expected CallTimeoutException")
        } catch (_: CallTimeoutException) {
            assertEquals(0, pendingCount(connection))
        }
        val next = scope.async {
            connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams("/repo", "main"))
        }
        val nextId = socket.take()["id"]!!.jsonPrimitive.content
        socket.send(divergenceResponse(cancelledId, 99, 99))
        socket.send(divergenceResponse(timedOutId, 98, 98))
        socket.send(divergenceResponse(nextId, 2, 3))
        assertEquals(BranchDivergence("tracked", 2, 3), withTimeout(10_000) { next.await() })
        assertEquals(0, pendingCount(connection))
        connection.close()
    }

    @Test
    fun callWaitingForReadyTimesOutWithoutSendingARequest() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Relay("", "test-key"), socket)
        socket.take()
        try {
            connection.call(DaemonMethods.GetDefaultSettings, NoParams, timeout = 100.milliseconds)
            throw AssertionError("expected CallTimeoutException")
        } catch (_: CallTimeoutException) {
            assertEquals(ConnectionState.RelayAuth(), connection.state.value)
            assertEquals(0, pendingCount(connection))
            assertEquals(0, socket.received.size)
        }
        connection.close()
    }

    @Test
    fun callDuringBackoffTimesOutWithoutSendingARequest() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, backoff = BackoffPolicy(baseMillis = 60_000, capMillis = 60_000))
        authenticate(connection, socket)
        socket.close(1011, "restart")
        withTimeout(10_000) { connection.state.first { it is ConnectionState.Backoff } }
        try {
            connection.call(DaemonMethods.GetDefaultSettings, NoParams, timeout = 100.milliseconds)
            throw AssertionError("expected CallTimeoutException")
        } catch (_: CallTimeoutException) {
            assertTrue(connection.state.value is ConnectionState.Backoff)
            assertEquals(0, pendingCount(connection))
            assertEquals(0, socket.received.size)
        }
        connection.close()
    }

    @Test
    fun responsesWithoutAMatchingIdLeaveThePendingCallWaiting() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val result = scope.async {
            connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams(cwd = "/repo", branch = "main"))
        }
        val request = socket.take()
        socket.sendText("""{"type":"response","id":null,"result":{"status":"tracked","ahead":1,"behind":1}}""")
        socket.sendText("""{"type":"response","result":{"status":"tracked","ahead":2,"behind":2}}""")
        socket.send(divergenceResponse("not-a-pending-id", ahead = 3, behind = 3))
        delay(200)
        assertEquals(false, result.isCompleted)
        socket.send(divergenceResponse(request["id"]!!.jsonPrimitive.content, ahead = 7, behind = 3))
        assertEquals(BranchDivergence("tracked", ahead = 7, behind = 3), withTimeout(10_000) { result.await() })
        assertEquals(0, pendingCount(connection))
        connection.close()
    }

    @Test
    fun aPermissionAnsweredAfterAReconnectIsNotSentOnTheNewSocket() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        val waitingHandlers = object : ServerRequestHandlers {
            override suspend fun onPermission(request: PermissionRequest): PermissionAnswer {
                asked.complete(Unit)
                answered.await()
                return PermissionAnswer(selectedOption = "proceed_once")
            }

            override suspend fun onAskUser(request: AskUserRequest) = handlers.onAskUser(request)
        }
        val first = ServerSocket()
        server.start()
        upgrade(first)
        val url = server.url("/").toString().replace("http", "ws")
        val connection = DaemonConnection(
            endpoint = Endpoint.Direct(url),
            credential = DaemonCredential.ApiKey("test-key"),
            client = OkHttpClient(),
            handlers = waitingHandlers,
            scope = scope,
            backoff = BackoffPolicy(baseMillis = 50, capMillis = 50),
        )
        connection.connect()
        authenticate(connection, first)
        first.send(buildJsonObject {
            put("type", "request")
            put("id", "permission-old-socket")
            put("method", "daemon.request_permission")
            put("params", buildJsonObject {
                put("sessionId", "s-1")
                put("options", kotlinx.serialization.json.JsonArray(emptyList()))
            })
        })
        withTimeout(10_000) { asked.await() }

        val second = ServerSocket()
        upgrade(second)
        first.close(1011, "restart")
        authenticate(connection, second)
        answered.complete(Unit)
        delay(300)

        val result = scope.async {
            connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams(cwd = "/repo", branch = "main"))
        }
        val next = second.take()
        assertEquals(DaemonMethods.GetGitBranchDivergence.name, next["method"]?.jsonPrimitive?.content)
        second.send(divergenceResponse(next["id"]!!.jsonPrimitive.content, ahead = 1, behind = 2))
        assertEquals(BranchDivergence("tracked", ahead = 1, behind = 2), withTimeout(10_000) { result.await() })
        connection.close()
    }

    /** Runs [body] with a connection scope whose only thread is held until [body] releases it. */
    private fun withHeldThread(body: suspend CoroutineScope.(connectionScope: CoroutineScope, hold: suspend () -> Unit, release: () -> Unit) -> Unit) = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val connectionScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val released = CountDownLatch(1)
        try {
            val hold: suspend () -> Unit = {
                val blocked = CountDownLatch(1)
                connectionScope.launch { blocked.countDown(); released.await() }
                withContext(Dispatchers.IO) { assertTrue(blocked.await(10, TimeUnit.SECONDS)) }
            }
            body(connectionScope, hold) { released.countDown() }
        } finally {
            released.countDown()
            connectionScope.coroutineContext.job.cancelAndJoin()
            executor.shutdownNow()
        }
    }

    /** The daemon's answer when its own key check times out, as droid 0.244.0 sent it to a 1.201.1 client. */
    private fun timedOutKeyCheck(id: String) = FrameCodec.json.parseToJsonElement(
        """{"type":"response","jsonrpc":"2.0","factoryApiVersion":"1.0.0","factoryProtocolVersion":"1.269.0","id":"$id",""" +
            """"error":{"code":-32001,"message":"Internal error","data":{"protocolVersionMismatch":{"localFactoryProtocolVersion":"1.269.0",""" +
            """"peerFactoryProtocolVersion":"1.201.1","messageType":"request","method":"daemon.authenticate","requestId":"$id"}}}}""",
    ).jsonObject

    /** A key check the daemon refused with [reason], with the version mismatch it adds for a 1.201.1 client. */
    private fun authError(id: String, reason: String) = buildJsonObject {
        put("type", "response")
        put("id", id)
        put("error", buildJsonObject {
            put("code", DaemonError.AUTHENTICATION_ERROR)
            put("message", "Authentication service is temporarily unavailable. Please try again.")
            put("data", buildJsonObject {
                put("reason", reason)
                put("protocolVersionMismatch", buildJsonObject {
                    put("localFactoryProtocolVersion", "1.269.0")
                    put("peerFactoryProtocolVersion", "1.201.1")
                })
            })
        })
    }

    @Test
    fun aTimedOutKeyCheckIsRetriedInsteadOfRejectingTheKey() = runBlocking {
        val first = ServerSocket()
        val connection = connect(Endpoint.Direct(""), first, backoff = BackoffPolicy(baseMillis = 50, capMillis = 50))
        val second = ServerSocket()
        upgrade(second)
        val seen = Collections.synchronizedList(mutableListOf<ConnectionState>())
        val watcher = scope.launch { connection.state.collect { seen += it } }

        first.send(timedOutKeyCheck(first.take()["id"]!!.jsonPrimitive.content))
        authenticate(connection, second)

        watcher.cancel()
        assertEquals(emptyList<ConnectionState>(), seen.filterIsInstance<ConnectionState.Offline>())
        connection.close()
    }

    @Test
    fun aKeyRefusedFourTimesInARowGoesOfflineAsRejected() = runBlocking {
        val sockets = List(4) { ServerSocket() }
        val connection = connect(Endpoint.Direct(""), sockets.first(), backoff = BackoffPolicy(baseMillis = 50, capMillis = 50))
        sockets.drop(1).forEach(::upgrade)
        upgrade(ServerSocket())

        for (socket in sockets) socket.send(timedOutKeyCheck(socket.take()["id"]!!.jsonPrimitive.content))

        withTimeout(10_000) {
            assertEquals(ConnectionState.Offline(OfflineReason.AuthRejected), connection.state.first { it is ConnectionState.Offline })
        }
        delay(200)
        assertEquals(4, server.requestCount)
        connection.close()
    }

    @Test
    fun aKeyCheckTheDaemonCouldNotRunIsRetried() = runBlocking {
        val first = ServerSocket()
        val connection = connect(Endpoint.Direct(""), first, backoff = BackoffPolicy(baseMillis = 50, capMillis = 50))
        val second = ServerSocket()
        upgrade(second)

        first.send(authError(first.take()["id"]!!.jsonPrimitive.content, "verification_unavailable"))

        authenticate(connection, second)
        connection.close()
    }

    @Test
    fun aKeyForAnotherUserGoesOfflineWithoutRetrying() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, backoff = BackoffPolicy(baseMillis = 50, capMillis = 50))
        upgrade(ServerSocket())

        socket.send(authError(socket.take()["id"]!!.jsonPrimitive.content, "user_mismatch"))

        withTimeout(10_000) {
            assertEquals(ConnectionState.Offline(OfflineReason.AuthRejected), connection.state.first { it is ConnectionState.Offline })
        }
        delay(200)
        assertEquals(1, server.requestCount)
        connection.close()
    }

    @Test
    fun anAuthErrorReadBeforeACloseRejectsInsteadOfRetrying() = withHeldThread { connectionScope, hold, release ->
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, scope = connectionScope)
        val authenticate = socket.take()
        hold()
        socket.send(buildJsonObject {
            put("type", "response")
            put("id", authenticate["id"]!!.jsonPrimitive.content)
            put("error", buildJsonObject {
                put("code", DaemonError.AUTHENTICATION_ERROR)
                put("message", "This computer belongs to a different user.")
                put("data", buildJsonObject { put("reason", "user_mismatch") })
            })
        })
        socket.close(1000, "auth rejected")
        withContext(Dispatchers.IO) { assertTrue(socket.closeAnswered.await(10, TimeUnit.SECONDS)) }
        release()
        val settled = withTimeout(10_000) {
            connection.state.first { it is ConnectionState.Offline || it is ConnectionState.Backoff }
        }
        assertEquals(OfflineReason.AuthRejected, (settled as? ConnectionState.Offline)?.reason)
        connection.close()
    }

    @Test
    fun aResponseReadBeforeACloseStillReachesItsCall() = withHeldThread { connectionScope, hold, release ->
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, scope = connectionScope)
        authenticate(connection, socket)
        val result = scope.async {
            connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams(cwd = "/repo", branch = "main"))
        }
        val request = socket.take()
        hold()
        socket.send(divergenceResponse(request["id"]!!.jsonPrimitive.content, ahead = 4, behind = 1))
        socket.close(1001, "going away")
        withContext(Dispatchers.IO) { assertTrue(socket.closeAnswered.await(10, TimeUnit.SECONDS)) }
        release()
        assertEquals(BranchDivergence("tracked", ahead = 4, behind = 1), withTimeout(10_000) { result.await() })
        connection.close()
    }

    @Test
    fun aMalformedAuthenticateResultFailsTheHandshake() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        val authenticate = socket.take()
        socket.sendText("""{"type":"response","id":"${authenticate["id"]!!.jsonPrimitive.content}","result":{}}""")
        val settled = withTimeout(10_000) { connection.state.first { it !is ConnectionState.Authenticating } }
        assertEquals("daemon.authenticate returned an unreadable result", (settled as? ConnectionState.Backoff)?.cause)
        connection.close()
    }

    @Test
    fun closeCancelsServerRequestsStillWaitingOnTheUser() = runBlocking {
        val asked = CountDownLatch(3)
        val cancelled = CountDownLatch(3)
        val waitingHandlers = object : ServerRequestHandlers {
            override suspend fun onPermission(request: PermissionRequest): PermissionAnswer {
                asked.countDown()
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cancelled.countDown()
                }
            }

            override suspend fun onAskUser(request: AskUserRequest) = handlers.onAskUser(request)
        }
        val socket = ServerSocket()
        server.start()
        upgrade(socket)
        val connection = DaemonConnection(
            endpoint = Endpoint.Direct(server.url("/").toString().replace("http", "ws")),
            credential = DaemonCredential.ApiKey("test-key"),
            client = OkHttpClient(),
            handlers = waitingHandlers,
            scope = scope,
        )
        connection.connect()
        authenticate(connection, socket)
        repeat(3) { n ->
            socket.send(buildJsonObject {
                put("type", "request")
                put("id", "permission-$n")
                put("method", "daemon.request_permission")
                put("params", buildJsonObject {
                    put("sessionId", "s-1")
                    put("options", kotlinx.serialization.json.JsonArray(emptyList()))
                })
            })
        }
        withContext(Dispatchers.IO) { assertTrue(asked.await(10, TimeUnit.SECONDS)) }
        connection.close()
        withContext(Dispatchers.IO) { assertTrue("every waiting handler is cancelled", cancelled.await(5, TimeUnit.SECONDS)) }
        withTimeout(5_000) {
            while (scope.coroutineContext.job.children.any { it.isActive }) delay(10)
        }
    }

    @Test
    fun closeCancelsAuthenticateInsteadOfLeavingAHandshakeChild() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        socket.take()
        assertEquals(ConnectionState.Authenticating(), connection.state.value)
        val children = scope.coroutineContext.job.children.toList()
        connection.close()
        withTimeout(1_000) {
            while (scope.coroutineContext.job.children.any { it.isActive }) delay(10)
        }
        assertTrue("all socket children must be cancelled", children.all { it.isCancelled })
        assertEquals(0, pendingCount(connection))
        assertEquals(ConnectionState.Idle, connection.state.value)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun closeCancelsTheHandshakeDeadlineEvenBeforeItStarts() = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val connectionScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        try {
            val socket = ServerSocket()
            val connection = connect(Endpoint.Direct(""), socket, scope = connectionScope)
            withTimeout(10_000) { connection.state.first { it is ConnectionState.Authenticating } }
            assertEquals(0, pendingCount(connection))
            val children = connectionScope.coroutineContext.job.children.toList()
            connection.close()
            assertTrue("close must cancel even a deadline that has not started", children.all { it.isCancelled })
            scheduler.runCurrent()
            assertEquals(0, connectionScope.coroutineContext.job.children.count())
            assertEquals("daemon.authenticate", socket.take()["method"]?.jsonPrimitive?.content)
            assertEquals(0, socket.received.size)
            assertEquals(ConnectionState.Idle, connection.state.value)
        } finally {
            connectionScope.cancel()
        }
    }

    @Test
    fun aSlowEventCollectorDoesNotBlockResponsesOrPermissionHandlers() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val subscribed = CompletableDeferred<Unit>()
        val firstEvent = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val received = Collections.synchronizedList(mutableListOf<SessionEvent>())
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            connection.events.onSubscription { subscribed.complete(Unit) }.collect {
                received.add(it)
                firstEvent.complete(Unit)
                release.await()
            }
        }
        subscribed.await()
        socket.send(sessionNotification("s-0"))
        withTimeout(10_000) { firstEvent.await() }
        repeat(100) { batch ->
            repeat(20) { socket.send(sessionNotification("s-${batch * 20 + it + 1}")) }
            delay(2)
        }
        socket.send(buildJsonObject {
            put("type", "request")
            put("id", "permission-backpressure")
            put("method", "daemon.request_permission")
            put("params", buildJsonObject {
                put("sessionId", "s-1")
                put("options", kotlinx.serialization.json.JsonArray(emptyList()))
            })
        })
        val result = scope.async {
            connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams("/repo", "main"))
        }
        val frames = List(2) { socket.take() }
        assertEquals("permission-backpressure", frames.single { it["type"]?.jsonPrimitive?.content == "response" }["id"]?.jsonPrimitive?.content)
        val request = frames.single { it["type"]?.jsonPrimitive?.content == "request" }
        socket.send(divergenceResponse(request["id"]!!.jsonPrimitive.content, 4, 5))
        assertEquals(BranchDivergence("tracked", 4, 5), withTimeout(1_000) { result.await() })
        release.complete(Unit)
        withTimeout(10_000) { while (received.size < 2_002) delay(10) }
        assertEquals((0..2_000).map { "s-$it" }, received.filterIsInstance<SessionEvent.Unknown>().map { it.sessionId })
        collector.cancelAndJoin()
        connection.close()
    }

    @Test
    fun eventBacklogPastTheCharacterBudgetFailsPendingCallsInsteadOfDroppingSessionData() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, maxQueuedCharacters = 4_000)
        authenticate(connection, socket)
        val received = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            connection.events.collect { received.complete(Unit); release.await() }
        }
        val call = scope.async { connection.call(DaemonMethods.GetDefaultSettings, NoParams) }
        socket.take()
        socket.send(sessionNotification("s-first"))
        withTimeout(10_000) { received.await() }
        // Spaced out so the unblocked reader keeps up and only the event backlog grows.
        for (i in 0 until 400) {
            if (connection.state.value is ConnectionState.Backoff) break
            socket.send(sessionNotification("s-$i"))
            delay(5)
        }
        withTimeout(1_000) {
            assertEquals("session event inbox character limit exceeded", (connection.state.first { it is ConnectionState.Backoff } as ConnectionState.Backoff).cause)
        }
        try {
            withTimeout(1_000) { call.await() }
            throw AssertionError("expected ConnectionLostException")
        } catch (e: ConnectionLostException) {
            assertEquals("session event inbox character limit exceeded", e.message)
            assertEquals(0, pendingCount(connection))
        }
        collector.cancelAndJoin()
        connection.close()
    }

    @Test
    fun oldListenerCannotPublishOrCompleteANewCallAfterReconnect() = runBlocking {
        val first = ServerSocket()
        val connection = connect(Endpoint.Direct(""), first)
        authenticate(connection, first)
        val oldListener = listener(connection)
        connection.close()
        val second = ServerSocket()
        upgrade(second)
        connection.connect()
        authenticate(connection, second)
        val events = Collections.synchronizedList(mutableListOf<SessionEvent>())
        val subscribed = CompletableDeferred<Unit>()
        val collector = launch {
            connection.events.onSubscription { subscribed.complete(Unit) }.collect { events.add(it) }
        }
        subscribed.await()
        val result = scope.async {
            connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams("/repo", "main"))
        }
        val id = second.take()["id"]!!.jsonPrimitive.content
        val socketField = DaemonConnection::class.java.getDeclaredField("socket").apply { isAccessible = true }
        val currentSocket = socketField.get(connection) as WebSocket
        oldListener.onMessage(currentSocket, sessionNotification("s-old").toString())
        oldListener.onMessage(currentSocket, divergenceResponse(id, 99, 99).toString())
        second.send(sessionNotification("s-new"))
        second.send(divergenceResponse(id, 6, 7))
        assertEquals(BranchDivergence("tracked", 6, 7), withTimeout(10_000) { result.await() })
        withTimeout(10_000) { while (events.isEmpty()) delay(10) }
        assertEquals(listOf("s-new"), events.filterIsInstance<SessionEvent.Unknown>().map { it.sessionId })
        collector.cancelAndJoin()
        connection.close()
    }

    @Test
    fun aMarkedCallPublishesItsResponseMarkBetweenTheEventsAroundTheResponse() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val events = Collections.synchronizedList(mutableListOf<SessionEvent>())
        val subscribed = CompletableDeferred<Unit>()
        val collector = launch {
            connection.events.onSubscription { subscribed.complete(Unit) }.collect { events.add(it) }
        }
        subscribed.await()

        val plain = scope.async { connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams("/repo", "main")) }
        val plainId = socket.take()["id"]!!.jsonPrimitive.content
        socket.send(sessionNotification("plain-before"))
        socket.send(divergenceResponse(plainId, 1, 0))
        withTimeout(10_000) { plain.await() }

        val marked = scope.async {
            connection.callMarked(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams("/repo", "main"), sessionId = "s1")
        }
        val id = socket.take()["id"]!!.jsonPrimitive.content
        socket.send(sessionNotification("before"))
        socket.send(divergenceResponse(id, 2, 3))
        socket.send(sessionNotification("after"))

        val result = withTimeout(10_000) { marked.await() }
        assertEquals(BranchDivergence("tracked", 2, 3), result.result)
        assertEquals(id, result.requestId)
        withTimeout(10_000) { while (events.size < 4) delay(10) }
        assertEquals(
            listOf("event plain-before", "event before", "mark s1 $id", "event after"),
            events.map { if (it is SessionEvent.ResponseMark) "mark ${it.sessionId} ${it.requestId}" else "event ${it.sessionId}" },
        )
        collector.cancelAndJoin()
        connection.close()
    }

    @Test
    fun theSocketAfterAnEventBacklogOverflowStartsWithAnEmptyBacklog() = runBlocking {
        val first = ServerSocket()
        val connection = connect(Endpoint.Direct(""), first, backoff = BackoffPolicy(baseMillis = 50, capMillis = 50), maxQueuedCharacters = 4_000)
        val second = ServerSocket()
        upgrade(second)
        authenticate(connection, first)
        val received = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            connection.events.collect { received.complete(Unit); release.await() }
        }
        first.send(sessionNotification("s-first"))
        withTimeout(10_000) { received.await() }
        for (i in 0 until 400) {
            if (connection.state.value !is ConnectionState.Ready) break
            first.send(sessionNotification("s-$i"))
            delay(5)
        }
        authenticate(connection, second)

        val result = scope.async { connection.call(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams("/repo", "main")) }
        val id = second.take()["id"]!!.jsonPrimitive.content
        second.send(sessionNotification("s-after-the-overflow"))
        second.send(divergenceResponse(id, 1, 2))

        assertEquals(BranchDivergence("tracked", 1, 2), withTimeout(10_000) { result.await() })
        release.complete(Unit)
        collector.cancelAndJoin()
        connection.close()
    }

    @Test
    fun anEventBacklogOverflowDropsTheBacklogButKeepsEveryMarkInOrder() = runBlocking {
        val first = ServerSocket()
        val connection = connect(Endpoint.Direct(""), first, backoff = BackoffPolicy(baseMillis = 50, capMillis = 50), maxQueuedCharacters = 4_000)
        val second = ServerSocket()
        upgrade(second)
        authenticate(connection, first)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val subscribed = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.IO) {
            connection.events.onSubscription { subscribed.complete(Unit) }.collect {
                events.add(if (it is SessionEvent.ResponseMark) "mark ${it.requestId}" else "event ${it.sessionId}")
                if (it.sessionId == "held") {
                    held.complete(Unit)
                    release.await()
                }
            }
        }
        subscribed.await()
        val params = GetGitBranchDivergenceParams("/repo", "main")
        val answered = List(2) { scope.async { connection.callMarked(DaemonMethods.GetGitBranchDivergence, params, sessionId = "s1") } }
        val answeredIds = List(2) { first.take()["id"]!!.jsonPrimitive.content }
        val cutOff = scope.async { connection.callMarked(DaemonMethods.GetGitBranchDivergence, params, sessionId = "s1") }
        val cutOffId = first.take()["id"]!!.jsonPrimitive.content

        first.send(sessionNotification("held"))
        withTimeout(10_000) { held.await() }
        // At most one mark is out of the queue on its way to the held collector, so the other still waits in it.
        answeredIds.forEach { first.send(divergenceResponse(it, 1, 2)) }
        withTimeout(10_000) { answered.forEach { it.await() } }
        for (i in 0 until 400) {
            if (connection.state.value !is ConnectionState.Ready) break
            first.send(sessionNotification("s-$i"))
            delay(5)
        }
        try {
            withTimeout(10_000) { cutOff.await() }
            throw AssertionError("expected ConnectionLostException")
        } catch (_: ConnectionLostException) {
        }
        authenticate(connection, second)
        second.send(sessionNotification("s-after-the-overflow"))
        release.complete(Unit)

        withTimeoutOrNull(5_000) { while (events.lastOrNull() != "event s-after-the-overflow") delay(10) }
        val marks = answeredIds.map { "mark $it" }
        assertEquals(listOf("event held") + marks + listOf("mark $cutOffId", "event s-after-the-overflow"), events.toList())
        collector.cancelAndJoin()
        connection.close()
    }

    @Test
    fun eventsReadBeforeADropStillArriveAndADroppedMarkedCallMarksItsPlaceBehindThem() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val subscribed = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.IO) {
            connection.events.onSubscription { subscribed.complete(Unit) }.collect {
                events.add(if (it is SessionEvent.ResponseMark) "mark ${it.sessionId} ${it.requestId}" else "event ${it.sessionId}")
                if (it.sessionId == "held") {
                    held.complete(Unit)
                    release.await()
                }
            }
        }
        subscribed.await()
        val marked = scope.async {
            connection.callMarked(DaemonMethods.GetGitBranchDivergence, GetGitBranchDivergenceParams("/repo", "main"), sessionId = "s1")
        }
        val id = socket.take()["id"]!!.jsonPrimitive.content

        // The collector holds the first event, so the second waits to be published and the third waits behind it.
        socket.send(sessionNotification("held"))
        socket.send(sessionNotification("waiting"))
        socket.send(sessionNotification("queued"))
        withTimeout(10_000) { held.await() }
        socket.close(1000, "drop")
        try {
            withTimeout(10_000) { marked.await() }
            throw AssertionError("expected ConnectionLostException")
        } catch (_: ConnectionLostException) {
        }
        release.complete(Unit)

        withTimeoutOrNull(5_000) { while (events.size < 4) delay(10) }
        assertEquals(listOf("event held", "event waiting", "event queued", "mark s1 $id"), events.toList())
        collector.cancelAndJoin()
        connection.close()
    }

    @Test
    fun pendingRegistrationAndDisconnectCleanupCannotInterleave() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val registering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clearing = CountDownLatch(1)
        val pending = object : ConcurrentHashMap<String, CompletableDeferred<Frame.Response>>() {
            override fun put(key: String, value: CompletableDeferred<Frame.Response>): CompletableDeferred<Frame.Response>? {
                registering.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
                return super.put(key, value)
            }
            override fun clear() {
                clearing.countDown()
                super.clear()
            }
        }
        val field = DaemonConnection::class.java.getDeclaredField("pending").apply { isAccessible = true }
        field.set(connection, pending)
        val call = scope.async { connection.call(DaemonMethods.GetDefaultSettings, NoParams) }
        var closing: kotlinx.coroutines.Deferred<Unit>? = null
        try {
            withContext(Dispatchers.IO) { assertTrue(registering.await(10, TimeUnit.SECONDS)) }
            val closeStarted = CountDownLatch(1)
            closing = scope.async { closeStarted.countDown(); connection.close() }
            withContext(Dispatchers.IO) {
                assertTrue(closeStarted.await(10, TimeUnit.SECONDS))
                assertEquals("disconnect must wait for registration", false, clearing.await(100, TimeUnit.MILLISECONDS))
            }
        } finally {
            release.countDown()
            withTimeout(10_000) { closing?.await() }
            connection.close()
        }
        try {
            withTimeout(1_000) { call.await() }
            throw AssertionError("expected ConnectionLostException")
        } catch (_: ConnectionLostException) {
            assertEquals(0, pendingCount(connection))
        }
    }

    @Test
    fun closeAndReconnectDuringEncodingCannotSendAnOldCallOnTheNewSocket() = runBlocking {
        val first = ServerSocket()
        val connection = connect(Endpoint.Direct(""), first)
        authenticate(connection, first)
        val encoding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val serializer = object : KSerializer<GetGitBranchDivergenceParams> {
            private val delegate = GetGitBranchDivergenceParams.serializer()
            override val descriptor = delegate.descriptor
            override fun deserialize(decoder: Decoder) = delegate.deserialize(decoder)
            override fun serialize(encoder: Encoder, value: GetGitBranchDivergenceParams) {
                encoding.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
                delegate.serialize(encoder, value)
            }
        }
        val method = DaemonMethod("test.old_call", serializer, BranchDivergence.serializer())
        val call = scope.async { connection.call(method, GetGitBranchDivergenceParams("/repo", "main")) }
        try {
            withContext(Dispatchers.IO) { assertTrue(encoding.await(10, TimeUnit.SECONDS)) }
            connection.close()
            val second = ServerSocket()
            upgrade(second)
            connection.connect()
            authenticate(connection, second)
            release.countDown()
            try {
                withTimeout(1_000) { call.await() }
                throw AssertionError("expected ConnectionLostException")
            } catch (_: ConnectionLostException) {
                assertEquals(0, pendingCount(connection))
            }
            delay(100)
            assertEquals(0, second.received.size)
        } finally {
            release.countDown()
            connection.close()
        }
    }

    @Test
    fun unknownAndMalformedServerRequestsReplyWithErrorsWithoutEvents() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val received = Collections.synchronizedList(mutableListOf<SessionEvent>())
        val subscribed = CompletableDeferred<Unit>()
        val collector = launch {
            connection.events.onSubscription { subscribed.complete(Unit) }.collect { received.add(it) }
        }
        subscribed.await()
        for ((method, code, message) in listOf(
            Triple("test.unknown", -32601, "unsupported server request test.unknown"),
            Triple("daemon.request_permission", -32603, "bad permission request"),
            Triple("daemon.ask_user", -32603, "bad ask_user request"),
        )) {
            socket.send(buildJsonObject {
                put("type", "request")
                put("id", method)
                put("method", method)
                put("params", buildJsonObject {})
            })
            val reply = socket.take()
            assertEquals(method, reply["id"]?.jsonPrimitive?.content)
            assertEquals(code.toString(), reply["error"]!!.jsonObject["code"]?.jsonPrimitive?.content)
            assertEquals(message, reply["error"]!!.jsonObject["message"]?.jsonPrimitive?.content)
        }
        assertEquals(emptyList<SessionEvent>(), received.toList())
        assertEquals(ConnectionState.Ready("user_1", "org_1"), connection.state.value)
        collector.cancelAndJoin()
        connection.close()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun handshakeTimeoutsBackOffAndSuccessfulAuthenticationCancelsTheDeadline() = runBlocking {
        val testScheduler = TestCoroutineScheduler()
        fun runCurrent() = testScheduler.runCurrent()
        fun advanceTimeBy(millis: Long) = testScheduler.advanceTimeBy(millis)
        suspend fun awaitState(connection: DaemonConnection, predicate: (ConnectionState) -> Boolean) {
            withTimeout(10_000) {
                while (!predicate(connection.state.value)) {
                    runCurrent()
                    delay(10)
                }
            }
            // StateFlow publishes before dispatch schedules its effects on the virtual clock.
            val lock = DaemonConnection::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(connection)
            synchronized(lock) { }
            runCurrent()
        }
        val connectionScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val relay = ServerSocket()
            val connection = connect(Endpoint.Relay("", "test-key"), relay, scope = connectionScope)
            // Real socket callbacks schedule work on the virtual dispatcher.
            relay.take()
            awaitState(connection) { it is ConnectionState.RelayAuth }
            assertEquals(ConnectionState.RelayAuth(), connection.state.value)
            advanceTimeBy(19_999)
            runCurrent()
            assertEquals(ConnectionState.RelayAuth(), connection.state.value)
            advanceTimeBy(1)
            runCurrent()
            assertEquals("relay did not answer relay.authenticate", (connection.state.value as ConnectionState.Backoff).cause)
            assertEquals(1, (connection.state.value as ConnectionState.Backoff).attempt)
            connection.close()

            val direct = ServerSocket()
            upgrade(direct)
            connection.connect()
            // This connection is still a relay, so finish relay auth and leave daemon auth unanswered.
            direct.take()
            direct.send(buildJsonObject { put("type", "relay.auth_ok"); put("clientId", "c2") })
            awaitState(connection) { it is ConnectionState.Authenticating }
            runCurrent()
            direct.take()
            advanceTimeBy(20_000)
            runCurrent()
            assertEquals("daemon.authenticate timed out", (connection.state.value as ConnectionState.Backoff).cause)
            assertEquals(0, pendingCount(connection))
            connection.close()

            val ready = ServerSocket()
            upgrade(ready)
            connection.connect()
            ready.take()
            ready.send(buildJsonObject { put("type", "relay.auth_ok"); put("clientId", "c3") })
            awaitState(connection) { it is ConnectionState.Authenticating }
            runCurrent()
            val auth = ready.take()
            ready.send(authenticateResponse(auth["id"]!!.jsonPrimitive.content))
            awaitState(connection) { it is ConnectionState.Ready }
            assertEquals(ConnectionState.Ready("user_1", "org_1"), connection.state.value)
            advanceTimeBy(20_001)
            runCurrent()
            assertEquals(ConnectionState.Ready("user_1", "org_1"), connection.state.value)
            connection.close()
        } finally {
            connectionScope.cancel()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun retryFiresOnceAndCloseOrConnectCancelsItsDeadline() = runBlocking {
        val testScheduler = TestCoroutineScheduler()
        fun runCurrent() = testScheduler.runCurrent()
        fun advanceTimeBy(millis: Long) = testScheduler.advanceTimeBy(millis)
        suspend fun awaitState(connection: DaemonConnection, predicate: (ConnectionState) -> Boolean) {
            withTimeout(10_000) {
                while (!predicate(connection.state.value)) {
                    runCurrent()
                    delay(10)
                }
            }
            // StateFlow publishes before dispatch schedules its effects on the virtual clock.
            val lock = DaemonConnection::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(connection)
            synchronized(lock) { }
            runCurrent()
        }
        val connectionScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val first = ServerSocket()
            val connection = connect(Endpoint.Relay("", "test-key"), first, scope = connectionScope)
            first.take()
            awaitState(connection) { it is ConnectionState.RelayAuth }
            first.close(1001, "retry")
            awaitState(connection) { it is ConnectionState.Backoff }
            runCurrent()
            val second = ServerSocket()
            upgrade(second)
            advanceTimeBy(999)
            runCurrent()
            assertEquals(1, server.requestCount)
            advanceTimeBy(1)
            runCurrent()
            second.take()
            assertEquals(2, server.requestCount)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(2, server.requestCount)
            second.close(1001, "again")
            awaitState(connection) { it is ConnectionState.Backoff }
            runCurrent()
            assertEquals(2, (connection.state.value as ConnectionState.Backoff).attempt)
            val third = ServerSocket()
            upgrade(third)
            connection.connect()
            third.take()
            advanceTimeBy(2_001)
            runCurrent()
            assertEquals(3, server.requestCount)
            third.close(1001, "close")
            awaitState(connection) { it is ConnectionState.Backoff }
            runCurrent()
            connection.close()
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(ConnectionState.Idle, connection.state.value)
            assertEquals(3, server.requestCount)
        } finally {
            connectionScope.cancel()
        }
    }

    @Test
    fun anOversizedFrameFailsTheConnectionButABurstOfSmallFramesBehindABusyReaderDoesNot() = runBlocking {
        val first = ServerSocket()
        val connection = connect(Endpoint.Direct(""), first, maxQueuedCharacters = 1_000)
        authenticate(connection, first)
        first.sendText("x".repeat(1_001))
        withTimeout(1_000) {
            assertEquals("websocket frame exceeds 1000 characters", (connection.state.first { it is ConnectionState.Backoff } as ConnectionState.Backoff).cause)
        }
        connection.close()

        val executor = Executors.newSingleThreadExecutor()
        val connectionScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val release = CountDownLatch(1)
        try {
            val second = ServerSocket()
            upgrade(second)
            val url = server.url("/").toString().replace("http", "ws")
            val busy = DaemonConnection(Endpoint.Direct(url), DaemonCredential.ApiKey("test-key"), OkHttpClient(), handlers, connectionScope)
            busy.connect()
            authenticate(busy, second)
            val received = CountDownLatch(2_000)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { busy.events.collect { received.countDown() } }
            val blocked = CountDownLatch(1)
            connectionScope.launch { blocked.countDown(); release.await() }
            withContext(Dispatchers.IO) { assertTrue(blocked.await(10, TimeUnit.SECONDS)) }
            repeat(2_000) { second.send(sessionNotification("s-$it")) }
            delay(500)
            assertEquals(ConnectionState.Ready("user_1", "org_1"), busy.state.value)
            release.countDown()
            withContext(Dispatchers.IO) { assertTrue(received.await(10, TimeUnit.SECONDS)) }
            assertEquals(ConnectionState.Ready("user_1", "org_1"), busy.state.value)
            collector.cancelAndJoin()
            busy.close()
        } finally {
            release.countDown()
            connectionScope.coroutineContext.job.cancelAndJoin()
            executor.shutdownNow()
        }
    }

    @Test
    fun aFewLargeQueuedFramesHitTheCharacterBudget() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val connectionScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val release = CountDownLatch(1)
        try {
            val socket = ServerSocket()
            val connection = connect(Endpoint.Direct(""), socket, scope = connectionScope, maxQueuedCharacters = 1_000)
            authenticate(connection, socket)
            val blocked = CountDownLatch(1)
            connectionScope.launch { blocked.countDown(); release.await() }
            withContext(Dispatchers.IO) { assertTrue(blocked.await(10, TimeUnit.SECONDS)) }
            repeat(3) { socket.sendText("x".repeat(400)) }
            withTimeout(10_000) {
                assertEquals("websocket inbox character limit exceeded", (connection.state.first { it is ConnectionState.Backoff } as ConnectionState.Backoff).cause)
            }
            connection.close()
        } finally {
            release.countDown()
            connectionScope.coroutineContext.job.cancelAndJoin()
            executor.shutdownNow()
        }
    }

    @Test
    fun aFewLargeEventsHitTheCharacterBudgetWithoutBlockingTheReader() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, maxQueuedCharacters = 1_000)
        authenticate(connection, socket)
        val received = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            connection.events.collect { received.complete(Unit); release.await() }
        }
        socket.send(sessionNotification("s-first"))
        withTimeout(10_000) { received.await() }
        val large = buildJsonObject {
            put("type", "notification")
            put("method", "test.event")
            put("params", buildJsonObject {
                put("sessionId", "s-large")
                put("data", "x".repeat(600))
            })
        }
        socket.send(large)
        delay(100)
        socket.send(large)
        withTimeout(10_000) {
            assertEquals("session event inbox character limit exceeded", (connection.state.first { it is ConnectionState.Backoff } as ConnectionState.Backoff).cause)
        }
        collector.cancelAndJoin()
        connection.close()
    }

    @Test
    fun parentScopeCancellationCancelsWhileActiveImmediatelyEvenWhileStretchScopeRunsNonCancellable() = runBlocking {
        val socket = ServerSocket()
        val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stuck = CompletableDeferred<Unit>()
        val releaseStuck = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val connection = connect(Endpoint.Direct(""), socket, scope = parentScope)
        try {
            authenticate(connection, socket)
            val stretch = withTimeout(5_000) { connection.readyStretch.first { it != null }!! }
            stretch.scope.launch {
                withContext(kotlinx.coroutines.NonCancellable) {
                    stuck.complete(Unit)
                    releaseStuck.await()
                }
            }
            withTimeout(5_000) { stuck.await() }
            val result = callerScope.async {
                stretch.whileActive<Unit> {
                    entered.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
            }
            withTimeout(5_000) { entered.await() }

            parentScope.cancel()

            assertNull(withTimeout(2_000) { result.await() })
        } finally {
            releaseStuck.complete(Unit)
            callerScope.cancel()
            parentScope.cancel()
        }
    }

    @Test
    fun receivedResponseRemovedBeforeDisconnectCleanupStillCompletes() = runBlocking {
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket)
        authenticate(connection, socket)
        val stretch = withTimeout(5_000) { connection.readyStretch.first { it != null }!! }
        val reachedBoundary = CountDownLatch(1)
        val closeCompleted = CountDownLatch(1)
        connection.beforeCompleteResponseForTest = {
            reachedBoundary.countDown()
            assertTrue("close() on second thread did not complete in time", closeCompleted.await(5, TimeUnit.SECONDS))
        }
        val call = async { stretch.call(DaemonMethods.ListModels, ListModelsParams()) }
        val request = socket.take()
        val id = request["id"]!!.jsonPrimitive.content
        try {
            socket.send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("type", "response")
                put("id", id)
                put("result", buildJsonObject { put("models", kotlinx.serialization.json.buildJsonArray {}) })
            })
            assertTrue("reader did not reach response completion boundary", reachedBoundary.await(5, TimeUnit.SECONDS))
            // Run disconnect cleanup from another thread while the reader is paused before complete().
            val closer = Thread {
                connection.close()
                closeCompleted.countDown()
            }.also { it.start() }
            assertTrue("closer thread did not finish", closeCompleted.await(5, TimeUnit.SECONDS))
            closer.join(5_000)
            assertTrue(connection.state.value is ConnectionState.Idle)

            val result = withTimeout(5_000) { call.await() }
            assertEquals(emptyList<ModelInfo>(), result.models)
        } finally {
            closeCompleted.countDown()
            connection.close()
        }
    }

    @Test
    fun readyStretchTimerStopsAtStretchEndAndClampsPostEndMarksToZero() = runBlocking {
        val fakeTime = FakeTimeSource()
        val first = ServerSocket()
        val second = ServerSocket()
        val connection = connect(
            Endpoint.Direct(""),
            first,
            backoff = BackoffPolicy(baseMillis = 20, capMillis = 20),
            timeSource = fakeTime,
        )
        upgrade(second)
        try {
            authenticate(connection, first)
            val firstStretch = withTimeout(5_000) { connection.readyStretch.first { it != null }!! }

            val activeTimer = firstStretch.startTimer()
            fakeTime += 40.milliseconds
            assertEquals(40.milliseconds, activeTimer.elapsed())

            fakeTime += 25.milliseconds
            first.close(1011, "drop")
            withTimeout(5_000) { connection.readyStretch.first { it == null } }

            fakeTime += 5_000.milliseconds
            assertEquals(65.milliseconds, activeTimer.elapsed())

            val postEndTimer = firstStretch.startTimer()
            assertEquals(Duration.ZERO, postEndTimer.elapsed())
            fakeTime += 1_000.milliseconds
            assertEquals(Duration.ZERO, postEndTimer.elapsed())

            authenticate(connection, second)
            val secondStretch = withTimeout(5_000) { connection.readyStretch.first { it != null }!! }
            val secondTimer = secondStretch.startTimer()
            fakeTime += 90.milliseconds
            assertEquals(90.milliseconds, secondTimer.elapsed())
            assertEquals(65.milliseconds, activeTimer.elapsed())
        } finally {
            connection.close()
        }
    }

    @Test
    fun readyStretchTimerFreezesWhenParentScopeCancels() = runBlocking {
        val fakeTime = FakeTimeSource()
        val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, scope = parentScope, timeSource = fakeTime)
        try {
            authenticate(connection, socket)
            val stretch = withTimeout(5_000) { connection.readyStretch.first { it != null }!! }
            val timer = stretch.startTimer()

            fakeTime += 75.milliseconds
            parentScope.cancel()
            assertFalse(stretch.isActive)

            fakeTime += 3_000.milliseconds
            assertEquals(75.milliseconds, timer.elapsed())
            assertEquals(Duration.ZERO, stretch.startTimer().elapsed())
        } finally {
            parentScope.cancel()
            connection.close()
        }
    }

    @Test
    fun readyStretchTimerElapsedDoesNotCrossMarkEndingOrGoBackwards() = runBlocking {
        val readerEnteredMarkNow = CountDownLatch(1)
        val releaseReader = CountDownLatch(1)
        val readerThread = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
        val blockedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val blockingTime = object : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
            @Volatile var nowMs: Long = 0L

            override fun read(): Long {
                if (Thread.currentThread() === readerThread.get() && blockedOnce.compareAndSet(false, true)) {
                    readerEnteredMarkNow.countDown()
                    assertTrue(releaseReader.await(5, TimeUnit.SECONDS))
                }
                return nowMs
            }
        }
        val socket = ServerSocket()
        val connection = connect(Endpoint.Direct(""), socket, timeSource = blockingTime)
        try {
            authenticate(connection, socket)
            val stretch = withTimeout(5_000) { connection.readyStretch.first { it != null }!! }
            val timer = stretch.startTimer()

            blockingTime.nowMs = 10L
            val firstElapsed = CompletableDeferred<Duration>()
            val reader = kotlin.concurrent.thread(name = "timer-elapsed-reader") {
                readerThread.set(Thread.currentThread())
                try {
                    firstElapsed.complete(timer.elapsed())
                } catch (t: Throwable) {
                    firstElapsed.completeExceptionally(t)
                }
            }
            assertTrue("elapsed() must enter timeSource.markNow() while stretch is active", readerEnteredMarkNow.await(5, TimeUnit.SECONDS))

            val endFinished = CountDownLatch(1)
            val ender = kotlin.concurrent.thread(name = "stretch-ender") {
                connection.close()
                endFinished.countDown()
            }
            val endedWhileReading = endFinished.await(250, TimeUnit.MILLISECONDS)

            blockingTime.nowMs = 5_010L
            releaseReader.countDown()

            val duringEnd = withTimeout(5_000) { firstElapsed.await() }
            assertTrue("close must finish once elapsed() releases", endFinished.await(5, TimeUnit.SECONDS))
            reader.join(5_000)
            ender.join(5_000)

            blockingTime.nowMs = 6_010L
            val afterEnd = timer.elapsed()
            assertTrue(
                "elapsed() must never exceed the stretch's final duration or move backwards (got $duringEnd then $afterEnd)",
                duringEnd <= afterEnd,
            )
            assertEquals(afterEnd, duringEnd)
            assertFalse("markEnding must not finish while elapsed() is sampling the clock", endedWhileReading)
        } finally {
            releaseReader.countDown()
            connection.close()
        }
    }

}
