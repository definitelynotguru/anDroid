package dev.parthd.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

enum class FrameDirection { Up, Down }

/** A call was rejected before writing to the wire because the connection or stretch is not ready. */
class NotConnectedException(val state: ConnectionState, message: String = "not connected: $state") : IOException(message)

class CallTimeoutException(method: String, timeout: Duration) : IOException("$method got no response within $timeout")

/** A [DaemonConnection.callMarked] result and the request id its [SessionEvent.ResponseMark] carries. */
class Marked<R>(val result: R, val requestId: String)

/**
 * One contiguous stretch of [connection] being [ConnectionState.Ready]. Each transition into Ready
 * creates a new instance (identity equality) whose [scope] is cancelled the moment the socket
 * leaves Ready, so stretch-bound work cannot outlive the socket or touch the next stretch.
 */
class ReadyStretch internal constructor(
    val connection: DaemonConnection,
    private val gen: Int,
    parentScope: CoroutineScope,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private val endLock = Any()
    @Volatile private var ending = false
    private var endedAt: ComparableTimeMark? = null
    private val onEndCallbacks = mutableListOf<() -> Unit>()
    private val ended = Job(parentScope.coroutineContext[Job])
    private val job = SupervisorJob(parentScope.coroutineContext[Job])

    init {
        ended.invokeOnCompletion { end() }
    }

    /** Cancelled the instant [connection] leaves this Ready stretch. */
    val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + job)

    val isActive: Boolean get() = !ending && ended.isActive && job.isActive

    /** Monotonic timer clamped to this stretch's active lifetime so offline time after [markEnding] is never charged. */
    inner class ActiveTimer internal constructor(private val started: ComparableTimeMark) {
        fun elapsed(): Duration {
            val end = synchronized(endLock) { endedAt ?: timeSource.markNow() }
            return (end - started).coerceAtLeast(Duration.ZERO)
        }
    }

    fun startTimer(): ActiveTimer = ActiveTimer(synchronized(endLock) { endedAt ?: timeSource.markNow() })

    internal fun markEnding(): List<() -> Unit> = synchronized(endLock) {
        if (ending) return emptyList()
        endedAt = timeSource.markNow()
        ending = true
        onEndCallbacks.toList().also { onEndCallbacks.clear() }
    }

    internal fun finishEnd(callbacks: List<() -> Unit>) {
        callbacks.forEach { it() }
        ended.cancel(StretchEnded())
        job.cancel(StretchEnded())
    }

    internal fun end() {
        finishEnd(markEnding())
    }

    /**
     * Runs [block] serialized with [end], so termination cannot begin until [block] returns.
     * Returns null without running [block] if this stretch has already ended or begun ending.
     * When [onEnd] is provided and [block] completes normally, it is registered atomically before
     * [end] can proceed and runs synchronously when this stretch ends unless disposed first.
     */
    fun runWhileActive(
        onEnd: (() -> Unit)? = null,
        block: () -> Unit,
    ): kotlinx.coroutines.DisposableHandle? {
        val entry = synchronized(endLock) {
            if (!isActive) return null
            block()
            onEnd?.also { onEndCallbacks += it }
        }
        return kotlinx.coroutines.DisposableHandle {
            if (entry != null) {
                synchronized(endLock) { onEndCallbacks.remove(entry) }
            }
        }
    }

    /**
     * Runs [block] bound to both the caller's cancellation and this stretch's lifetime. Cancels
     * [block] and its children the instant this stretch ends and returns null; caller cancellation propagates.
     */
    suspend fun <T : Any> whileActive(block: suspend CoroutineScope.() -> T): T? {
        if (!isActive) return null
        return try {
            coroutineScope {
                val child = coroutineContext.job
                val handle = ended.invokeOnCompletion { child.cancel(StretchEnded()) }
                child.invokeOnCompletion { handle.dispose() }
                if (!isActive) throw StretchEnded()
                val value = block()
                if (!isActive) throw StretchEnded()
                value
            }
        } catch (e: CancellationException) {
            if (!isActive && currentCoroutineContext().isActive) null else throw e
        }
    }

    /** Sends [method] only on this Ready stretch; never waits for or sends on a later stretch. */
    suspend fun <P, R> call(
        method: DaemonMethod<P, R>,
        params: P,
        timeout: Duration = DaemonConnection.DEFAULT_CALL_TIMEOUT,
        requestId: String = UUID.randomUUID().toString(),
    ): R = connection.callOnStretch(this, gen, method, params, timeout, requestId, markSession = null)

    /** [call] with a [SessionEvent.ResponseMark] for [sessionId] in wire order. */
    suspend fun <P, R> callMarked(
        method: DaemonMethod<P, R>,
        params: P,
        sessionId: String,
        timeout: Duration = DaemonConnection.DEFAULT_CALL_TIMEOUT,
        requestId: String = UUID.randomUUID().toString(),
    ): Marked<R> = Marked(connection.callOnStretch(this, gen, method, params, timeout, requestId, markSession = sessionId), requestId)

    private class StretchEnded : CancellationException("connection left ready stretch")
}

/**
 * One WebSocket to one daemon, directly or through the relay. It authenticates, reconnects with
 * backoff, correlates calls with responses, answers server requests through [handlers], and
 * publishes session events.
 */
class DaemonConnection(
    private val endpoint: Endpoint,
    private val credential: DaemonCredential,
    private val client: OkHttpClient,
    private val handlers: ServerRequestHandlers,
    private val scope: CoroutineScope,
    backoff: BackoffPolicy = BackoffPolicy(),
    /** Caps each queue between the socket and its consumers. Past it the socket drops and reconnects. */
    private val maxQueuedCharacters: Int = DEFAULT_MAX_QUEUED_CHARACTERS,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Sees every frame as sent or received plus a rendered line per state change and socket
     * event. It may be invoked under the connection lock, so it must never block. Tests use it
     * to record fixtures; the app journals it with redaction.
     */
    private val trace: ((ConnectionTrace) -> Unit)? = null,
    /**
     * How often the socket pings. A path that dies without a close frame fails the socket once a
     * pong is missed, instead of staying Ready while every call times out. The relay and the
     * daemon both answer pings (measured 2026-11-11).
     */
    pingInterval: Duration = DEFAULT_PING_INTERVAL,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private val reducer = ConnectionReducer(relay = endpoint is Endpoint.Relay, backoff = backoff)

    /** Internal so tests can read the ping interval production connections get. */
    internal val socketClient = client.newBuilder().pingInterval(pingInterval.toJavaDuration()).build()

    private var currentState: ConnectionState = ConnectionState.Idle
    private var currentStretch: ReadyStretch? = null
    private val pendingInputs = ArrayDeque<Pair<Int?, ConnectionInput>>()
    private var dispatchingThread: Thread? = null

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _readyStretch = MutableStateFlow<ReadyStretch?>(null)

    /** The current [ConnectionState.Ready] stretch, or null while not Ready. New instance on every reconnect. */
    val readyStretch: StateFlow<ReadyStretch?> = _readyStretch.asStateFlow()

    private val _events = MutableSharedFlow<SessionEvent>()
    val events: SharedFlow<SessionEvent> = _events.asSharedFlow()

    private val _connectionStatus = MutableStateFlow<ConnectionStatus?>(null)
    val connectionStatus: StateFlow<ConnectionStatus?> = _connectionStatus.asStateFlow()

    private val lock = Any()
    private var socket: WebSocket? = null
    private var listener: Listener? = null
    private var eventQueue: EventQueue? = null

    @Volatile
    private var generation = 0
    private var retryJob: Job? = null
    private var handshakeJob: Job? = null
    private var authenticateId: String? = null

    private val pending = mutableMapOf<String, CompletableDeferred<Frame.Response>>()

    private val marks = mutableMapOf<String, String>()

    fun connect() = dispatch(ConnectionInput.Connect)

    fun close() = synchronized(lock) {
        dispatch(ConnectionInput.Close)
        eventQueue?.stop()
        eventQueue = null
    }

    /**
     * Sends [method] once the connection is [ConnectionState.Ready] and returns its result. Waits
     * through reconnects within [timeout]. Throws [DaemonError] for an error response,
     * [ConnectionLostException] when the socket drops first, [NotConnectedException] when the
     * connection is idle or offline, and [CallTimeoutException] when time runs out. The call goes
     * out as [requestId], the id the daemon names a queued message by when it drains it later.
     */
    suspend fun <P, R> call(
        method: DaemonMethod<P, R>,
        params: P,
        timeout: Duration = DEFAULT_CALL_TIMEOUT,
        requestId: String = UUID.randomUUID().toString(),
    ): R = exchange(method, params, timeout, requestId, markSession = null)

    /**
     * [call], and when its response arrives a [SessionEvent.ResponseMark] for [sessionId] goes into
     * [events] in wire order: every event before the mark reached the socket before the response.
     * A call that ends without its response, as when the socket drops, still publishes its mark,
     * behind every event read before it ended.
     */
    suspend fun <P, R> callMarked(
        method: DaemonMethod<P, R>,
        params: P,
        sessionId: String,
        timeout: Duration = DEFAULT_CALL_TIMEOUT,
        requestId: String = UUID.randomUUID().toString(),
    ): Marked<R> = Marked(exchange(method, params, timeout, requestId, markSession = sessionId), requestId)

    private suspend fun <P, R> exchange(method: DaemonMethod<P, R>, params: P, timeout: Duration, id: String, markSession: String?): R {
        if (markSession != null) synchronized(lock) { marks[id] = markSession }
        try {
            val box = withTimeoutOrNull(timeout) {
                val settled = state.first {
                    it is ConnectionState.Ready || it is ConnectionState.Idle || it is ConnectionState.Offline
                }
                if (settled !is ConnectionState.Ready) throw NotConnectedException(settled)
                val gen = synchronized(lock) {
                    if (currentState !is ConnectionState.Ready) throw ConnectionLostException("connection changed before sending")
                    generation
                }
                Box(request(method, params, gen, id, preSendNotConnected = false))
            }
            return box?.value ?: throw CallTimeoutException(method.name, timeout)
        } finally {
            if (markSession != null) synchronized(lock) { marks.remove(id)?.let { publish(SessionEvent.ResponseMark(it, id), characters = 0) } }
        }
    }

    internal suspend fun <P, R> callOnStretch(
        stretch: ReadyStretch,
        gen: Int,
        method: DaemonMethod<P, R>,
        params: P,
        timeout: Duration,
        id: String,
        markSession: String?,
    ): R {
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            if (currentStretch !== stretch || generation != gen) {
                throw NotConnectedException(currentState, "connection left ready stretch")
            }
            if (markSession != null) marks[id] = markSession
        }
        try {
            val box = withTimeoutOrNull(timeout) {
                Box(request(method, params, gen, id, preSendNotConnected = true))
            }
            return box?.value ?: throw CallTimeoutException(method.name, timeout)
        } finally {
            if (markSession != null) synchronized(lock) { marks.remove(id)?.let { publish(SessionEvent.ResponseMark(it, id), characters = 0) } }
        }
    }

    private class Box<T>(val value: T)

    private suspend fun <P, R> request(
        method: DaemonMethod<P, R>,
        params: P,
        gen: Int,
        id: String,
        preSendNotConnected: Boolean,
    ): R {
        val deferred = CompletableDeferred<Frame.Response>()
        val encodedParams = FrameCodec.json.encodeToJsonElement(method.params, params).jsonObject
        val text = FrameCodec.encode(Frame.Request(id, method.name, encodedParams))
        try {
            synchronized(lock) {
                if (gen != generation || socket == null) {
                    if (preSendNotConnected) throw NotConnectedException(currentState, "connection left ready stretch")
                    throw ConnectionLostException("connection changed before sending")
                }
                pending[id] = deferred
                onPendingRegisterForTest?.invoke()
                if (!send(text)) {
                    if (preSendNotConnected) throw NotConnectedException(currentState, "socket is not open")
                    throw ConnectionLostException("socket is not open")
                }
            }
            val response = deferred.await()
            response.error?.let { throw DaemonError(it.code, it.message, it.data) }
            return FrameCodec.json.decodeFromJsonElement(method.result, response.result ?: JsonObject(emptyMap()))
        } finally {
            synchronized(lock) { pending.remove(id) }
        }
    }

    private fun send(text: String): Boolean {
        val sent = synchronized(lock) { socket?.send(text) ?: false }
        if (sent) trace?.invoke(ConnectionTrace.Frame(FrameDirection.Up, text))
        return sent
    }

    internal var beforeCompleteResponseForTest: (() -> Unit)? = null
    internal var onPendingRegisterForTest: (() -> Unit)? = null
    internal var onPendingClearForTest: (() -> Unit)? = null
    internal var webSocketFactoryForTest: ((WebSocket.Factory) -> WebSocket.Factory)? = null
    internal val pendingCount: Int
        get() = synchronized(lock) { pending.size }

    internal fun awaitDispatchIdle() {
        val current = Thread.currentThread()
        synchronized(lock) {
            if (dispatchingThread === current) return
            while (dispatchingThread != null || pendingInputs.isNotEmpty()) {
                (lock as Object).wait()
            }
        }
    }

    private class PendingPublish(
        val state: ConnectionState,
        val entered: ReadyStretch?,
        val ended: ReadyStretch?,
        val endedCallbacks: List<() -> Unit>,
        val afterPublishEffects: List<ConnectionEffect>,
        val failedCalls: List<CompletableDeferred<Frame.Response>>,
        val failReason: String,
        val traceLine: ConnectionTrace.Line?,
    )

    private fun dispatch(input: ConnectionInput) {
        synchronized(lock) { pendingInputs.addLast(null to input) }
        drainPendingInputs()
    }

    private fun dispatchIfCurrent(gen: Int, input: ConnectionInput) {
        synchronized(lock) { pendingInputs.addLast(gen to input) }
        drainPendingInputs()
    }

    private fun enqueueLocked(expectedGen: Int?, input: ConnectionInput) {
        pendingInputs.addLast(expectedGen to input)
    }

    private fun drainPendingInputs() {
        val current = Thread.currentThread()
        synchronized(lock) {
            if (dispatchingThread === current) return
            while (dispatchingThread != null) {
                try {
                    (lock as Object).wait()
                } catch (_: InterruptedException) {
                    current.interrupt()
                    return
                }
            }
            if (pendingInputs.isEmpty()) return
            dispatchingThread = current
        }
        try {
            while (true) {
                var done = false
                val work = synchronized(lock) {
                    val next = pendingInputs.removeFirstOrNull()
                    if (next == null) {
                        dispatchingThread = null
                        (lock as Object).notifyAll()
                        done = true
                        return@synchronized null
                    }
                    val (expected, nextInput) = next
                    if (expected != null && expected != generation) return@synchronized null
                    val from = currentState
                    val reduced = reducer.reduce(from, nextInput, clock())
                    var entered: ReadyStretch? = null
                    var ended: ReadyStretch? = null
                    var endedCallbacks: List<() -> Unit> = emptyList()
                    when {
                        reduced.state is ConnectionState.Ready && from !is ConnectionState.Ready -> {
                            entered = ReadyStretch(this, generation, scope, timeSource)
                            currentStretch = entered
                        }
                        from is ConnectionState.Ready && reduced.state !is ConnectionState.Ready -> {
                            ended = currentStretch
                            currentStretch = null
                            // Atomically invalidate under endLock alongside currentStretch = null without invoking callbacks.
                            if (ended != null) endedCallbacks = ended.markEnding()
                        }
                    }
                    currentState = reduced.state
                    val traceLine = trace?.let { ConnectionTrace.Line(renderTransition(nextInput, from, reduced)) }
                    var failedCalls: List<CompletableDeferred<Frame.Response>> = emptyList()
                    var failReason = ""
                    val afterPublish = mutableListOf<ConnectionEffect>()
                    for (effect in reduced.effects) {
                        when (effect) {
                            is ConnectionEffect.FailPending -> {
                                failedCalls = pending.values.toList()
                                onPendingClearForTest?.invoke()
                                pending.clear()
                                failReason = effect.reason
                            }
                            ConnectionEffect.OpenSocket,
                            ConnectionEffect.SendRelayAuth,
                            ConnectionEffect.SendAuthenticate -> afterPublish += effect
                            else -> run(effect)
                        }
                    }
                    PendingPublish(reduced.state, entered, ended, endedCallbacks, afterPublish, failedCalls, failReason, traceLine)
                }
                if (done) return
                if (work == null) continue
                // Published outside lock while dispatchingThread stays set, so re-entrant observers
                // enqueue cleanly behind this transition and other threads wait for their inputs to drain.
                if (work.ended != null) {
                    work.ended.finishEnd(work.endedCallbacks)
                    _readyStretch.value = null
                } else if (work.entered != null) {
                    _readyStretch.value = work.entered
                }
                _state.value = work.state
                work.traceLine?.let { trace?.invoke(it) }
                if (work.afterPublishEffects.isNotEmpty()) {
                    synchronized(lock) { work.afterPublishEffects.forEach(::run) }
                }
                work.failedCalls.forEach { it.completeExceptionally(ConnectionLostException(work.failReason)) }
            }
        } finally {
            synchronized(lock) {
                if (dispatchingThread === current) {
                    dispatchingThread = null
                    (lock as Object).notifyAll()
                }
            }
        }
    }

    // Runs under [lock]. Every effect only enqueues work, so nothing here blocks.
    private fun run(effect: ConnectionEffect) {
        when (effect) {
            ConnectionEffect.OpenSocket -> {
                if (eventQueue == null) eventQueue = EventQueue()
                val listener = Listener(++generation)
                this.listener?.stop()
                this.listener = listener
                val factory = webSocketFactoryForTest?.invoke(socketClient) ?: socketClient
                socket = factory.newWebSocket(Request.Builder().url(endpoint.url).build(), listener)
            }
            ConnectionEffect.SendRelayAuth -> {
                val relay = endpoint as Endpoint.Relay
                val gen = generation
                send(FrameCodec.relayAuthenticate(relay.token))
                handshakeJob = scope.launch {
                    delay(HANDSHAKE_TIMEOUT)
                    dispatchIfCurrent(gen, ConnectionInput.SocketFailed("relay did not answer relay.authenticate"))
                }
            }
            ConnectionEffect.SendAuthenticate -> {
                handshakeJob?.cancel()
                val gen = generation
                val id = UUID.randomUUID().toString()
                authenticateId = id
                val connectionId = UUID.randomUUID().toString()
                val params = when (credential) {
                    is DaemonCredential.ApiKey -> AuthenticateParams(apiKey = credential.key, connectionId = connectionId)
                    is DaemonCredential.AccessToken -> AuthenticateParams(token = credential.token, connectionId = connectionId)
                }
                val encoded = FrameCodec.json.encodeToJsonElement(DaemonMethods.Authenticate.params, params).jsonObject
                send(FrameCodec.encode(Frame.Request(id, DaemonMethods.Authenticate.name, encoded)))
                handshakeJob = scope.launch {
                    delay(HANDSHAKE_TIMEOUT)
                    dispatchIfCurrent(gen, ConnectionInput.SocketFailed("daemon.authenticate timed out"))
                }
            }
            ConnectionEffect.CloseSocket -> {
                handshakeJob?.cancel()
                authenticateId = null
                socket?.let { if (!it.close(NORMAL_CLOSURE, null)) it.cancel() }
                socket = null
                listener?.stop()
                listener = null
                generation++
            }
            is ConnectionEffect.FailPending -> Unit // drained after publish in drainPendingInputs
            is ConnectionEffect.ScheduleRetry -> {
                retryJob?.cancel()
                val gen = generation
                retryJob = scope.launch {
                    delay(effect.delayMillis)
                    dispatchIfCurrent(gen, ConnectionInput.RetryDue)
                }
            }
            ConnectionEffect.CancelRetry -> retryJob?.cancel()
        }
    }

    // Runs on the reader under [lock], so the outcome lands before any close read after it.
    private fun handleAuthenticateResponse(frame: Frame.Response) {
        authenticateId = null
        handshakeJob?.cancel()
        frame.error?.let { return enqueueLocked(null, ConnectionInput.AuthFailed(it.code, it.message, (it.data as? JsonObject)?.string("reason"))) }
        val result = frame.result?.let { decodeOrNull(DaemonMethods.Authenticate.result, it) }
            ?: return enqueueLocked(null, ConnectionInput.SocketFailed("daemon.authenticate returned an unreadable result"))
        enqueueLocked(null, ConnectionInput.Authenticated(result.userId, result.orgId))
    }

    private fun handleText(gen: Int, text: String) {
        val frame = try {
            FrameCodec.decode(text)
        } catch (e: SerializationException) {
            trace?.invoke(ConnectionTrace.Line("inbound frame failed to decode: ${text.take(200)}"))
            return
        }
        var responseTarget: CompletableDeferred<Frame.Response>? = null
        synchronized(lock) {
            if (gen != generation) return
            when (frame) {
                is Frame.RelayAuthOk -> enqueueLocked(gen, ConnectionInput.RelayAuthOk)
                is Frame.RelayAuthError -> enqueueLocked(gen, ConnectionInput.RelayAuthRejected(frame.message))
                is Frame.Response -> when {
                    frame.id == null -> Unit
                    frame.id == authenticateId -> handleAuthenticateResponse(frame)
                    else -> {
                        // Through the event queue, so the mark lands between the notifications read before and after it.
                        marks.remove(frame.id)?.let { publish(SessionEvent.ResponseMark(it, frame.id), characters = 0) }
                        responseTarget = pending.remove(frame.id)
                    }
                }
                is Frame.Notification -> handleNotification(frame, text.length)
                is Frame.Request -> handleServerRequest(gen, frame, text.length)
            }
        }
        responseTarget?.let {
            beforeCompleteResponseForTest?.invoke()
            it.complete(frame as Frame.Response)
        }
        drainPendingInputs()
    }

    private fun handleNotification(frame: Frame.Notification, characters: Int) {
        if (frame.method == SessionEvent.CONNECTION_STATUS) {
            _connectionStatus.value = frame.params?.let { decodeOrNull(ConnectionStatus.serializer(), it) }
            return
        }
        SessionEvent.fromNotification(frame)?.let { publish(it, characters) }
    }

    private fun handleServerRequest(gen: Int, frame: Frame.Request, characters: Int) {
        val params = JsonObject(frame.params.orEmpty() + ("requestId" to JsonPrimitive(frame.id)))
        when (frame.method) {
            ServerMethods.REQUEST_PERMISSION -> {
                val request = decodeOrNull(PermissionRequest.serializer(), params) ?: return replyError(frame.id, "bad permission request")
                if (!publish(request, characters)) return
                reply(gen, frame.id) {
                    val answer = handlers.onPermission(request)
                    val response = PermissionResponse(
                        request.sessionId,
                        answer.selectedOption,
                        answer.comment,
                        answer.editedSpecContent,
                        answer.clientStartsHandoffSession,
                        answer.specHandoffId,
                    )
                    FrameCodec.json.encodeToJsonElement(PermissionResponse.serializer(), response)
                }
            }
            ServerMethods.ASK_USER -> {
                val request = decodeOrNull(AskUserRequest.serializer(), params) ?: return replyError(frame.id, "bad ask_user request")
                if (!publish(request, characters)) return
                reply(gen, frame.id) {
                    val answer = handlers.onAskUser(request)
                    val response = AskUserResponse(request.sessionId, answer.cancelled, answer.answers)
                    FrameCodec.json.encodeToJsonElement(AskUserResponse.serializer(), response)
                }
            }
            else -> send(
                FrameCodec.encode(
                    Frame.Response(frame.id, null, RpcError(DaemonError.METHOD_NOT_FOUND, "unsupported server request ${frame.method}")),
                ),
            )
        }
    }

    private fun publish(event: SessionEvent, characters: Int): Boolean {
        val queue = eventQueue ?: return false
        if (queue.offer(event, characters)) return true
        // The reload after the reconnect stands in for the dropped backlog, and dropping it gives the next socket room.
        // Its marks stay, so a Stop the daemon answered still comes off the chat's list.
        queue.dropBacklog()
        enqueueLocked(null, ConnectionInput.SocketFailed("session event inbox character limit exceeded"))
        return false
    }

    // Handlers can wait on the user for minutes, so each answer runs on its own coroutine. A request
    // id belongs to the socket it arrived on, so an answer that outlives that socket is dropped.
    private fun reply(gen: Int, id: String, answer: suspend () -> JsonElement) {
        val requests = listener?.requests ?: return
        scope.launch(requests) { sendAnswer(gen, id, answer) }
    }

    private suspend fun sendAnswer(gen: Int, id: String, answer: suspend () -> JsonElement) {
        val response = try {
            Frame.Response(id, answer(), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Frame.Response(id, null, RpcError(DaemonError.INTERNAL_ERROR, e.message ?: e.javaClass.simpleName))
        }
        val text = FrameCodec.encode(response)
        synchronized(lock) { if (gen == generation) send(text) }
    }

    private fun replyError(id: String, message: String) {
        send(FrameCodec.encode(Frame.Response(id, null, RpcError(DaemonError.INTERNAL_ERROR, message))))
    }

    private fun <T> decodeOrNull(serializer: KSerializer<T>, element: JsonElement): T? = try {
        FrameCodec.json.decodeFromJsonElement(serializer, element)
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    private sealed interface Inbound {
        class Text(val text: String) : Inbound
        class Closed(val code: Int, val reason: String) : Inbound
        class Failed(val message: String) : Inbound
    }

    /**
     * The session events of every socket from [connect] to [close], in the order they were read, so
     * an event read before a drop still reaches [events]. A slow collector must not stop the socket
     * reader from correlating responses.
     */
    private inner class EventQueue {
        private val queued = Channel<QueuedEvent>(Channel.UNLIMITED)
        private val characters = AtomicInteger()

        @Volatile
        private var drops = 0
        private val publisher = scope.launch {
            for (item in queued) {
                if (item.drops == drops || item.event is SessionEvent.ResponseMark) _events.emit(item.event)
                // Read again under the lock a drop holds, since a drop during the emit already took this event off the count.
                synchronized(lock) { if (item.drops == drops) characters.addAndGet(-item.size) }
            }
        }

        fun offer(event: SessionEvent, size: Int): Boolean {
            if (characters.addAndGet(size) > maxQueuedCharacters) {
                characters.addAndGet(-size)
                return false
            }
            queued.trySend(QueuedEvent(event, size, drops))
            return true
        }

        /**
         * Runs under [lock], as every [offer] does. The marks stay where they are, so each still
         * follows the events read before its response.
         */
        fun dropBacklog() {
            drops++
            characters.set(0)
        }

        fun stop() {
            queued.cancel()
            publisher.cancel()
        }
    }

    private class QueuedEvent(val event: SessionEvent, val size: Int, val drops: Int)

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        val requests = SupervisorJob(scope.coroutineContext[Job])

        // Bursts of small frames are normal while a session streams, so only total size is capped.
        private val inbox = Channel<Inbound>(Channel.UNLIMITED)
        private val queuedCharacters = AtomicInteger()
        private val reader = scope.launch {
            for (item in inbox) {
                when (item) {
                    is Inbound.Text -> {
                        queuedCharacters.addAndGet(-item.text.length)
                        handleText(gen, item.text)
                    }
                    is Inbound.Closed -> dispatchIfCurrent(gen, ConnectionInput.SocketClosed(item.code, item.reason))
                    is Inbound.Failed -> dispatchIfCurrent(gen, ConnectionInput.SocketFailed(item.message))
                }
            }
        }

        fun stop() {
            inbox.cancel()
            reader.cancel()
            requests.cancel()
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            trace?.invoke(ConnectionTrace.Line("socket opened: HTTP ${response.code}"))
            dispatchIfCurrent(gen, ConnectionInput.SocketOpened)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen != generation) return
            if (text.length > maxQueuedCharacters) {
                dispatchIfCurrent(gen, ConnectionInput.SocketFailed("websocket frame exceeds $maxQueuedCharacters characters"))
                return
            }
            if (queuedCharacters.addAndGet(text.length) > maxQueuedCharacters) {
                queuedCharacters.addAndGet(-text.length)
                dispatchIfCurrent(gen, ConnectionInput.SocketFailed("websocket inbox character limit exceeded"))
                return
            }
            trace?.invoke(ConnectionTrace.Frame(FrameDirection.Down, text))
            inbox.trySend(Inbound.Text(text))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            trace?.invoke(ConnectionTrace.Line("socket closing: code=$code reason=$reason"))
            webSocket.close(NORMAL_CLOSURE, null)
            inbox.trySend(Inbound.Closed(code, reason))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val http = response?.let { " (HTTP ${it.code})" } ?: ""
            trace?.invoke(ConnectionTrace.Line("socket failure: ${t.javaClass.simpleName}: ${t.message}$http"))
            inbox.trySend(Inbound.Failed(t.message ?: t.javaClass.simpleName))
        }
    }

    companion object {
        val DEFAULT_CALL_TIMEOUT = 30.seconds
        val DEFAULT_PING_INTERVAL = 30.seconds
        private val HANDSHAKE_TIMEOUT = 20.seconds
        const val DEFAULT_MAX_QUEUED_CHARACTERS = 32 * 1024 * 1024
        private const val NORMAL_CLOSURE = 1000
    }
}

// The trace renderers below are explicit whitelists: a new input, state, or effect does not
// appear in a trace until it has a branch here, so a future field cannot leak a token by accident.

private fun renderTransition(input: ConnectionInput, from: ConnectionState, transition: Transition): String {
    val effects = transition.effects.joinToString(", ") { renderEffect(it) }.ifEmpty { "none" }
    return "${renderInput(input)} : ${renderState(from)} -> ${renderState(transition.state)} ; effects: $effects"
}

private fun renderInput(input: ConnectionInput): String = when (input) {
    ConnectionInput.Connect -> "Connect"
    ConnectionInput.Close -> "Close"
    ConnectionInput.RetryDue -> "RetryDue"
    ConnectionInput.SocketOpened -> "SocketOpened"
    ConnectionInput.RelayAuthOk -> "RelayAuthOk"
    is ConnectionInput.RelayAuthRejected -> "RelayAuthRejected(message=${input.message})"
    is ConnectionInput.Authenticated -> "Authenticated(userId=${input.userId}, orgId=${input.orgId})"
    is ConnectionInput.AuthFailed -> "AuthFailed(code=${input.code}, message=${input.message}, reason=${input.reason})"
    is ConnectionInput.SocketClosed -> "SocketClosed(code=${input.code}, reason=${input.reason})"
    is ConnectionInput.SocketFailed -> "SocketFailed(message=${input.message})"
}

private fun renderState(state: ConnectionState): String = when (state) {
    ConnectionState.Idle -> "Idle"
    is ConnectionState.Connecting -> "Connecting(retries=${state.retries}, rejections=${state.rejections})"
    is ConnectionState.RelayAuth -> "RelayAuth(retries=${state.retries}, rejections=${state.rejections})"
    is ConnectionState.Authenticating -> "Authenticating(retries=${state.retries}, rejections=${state.rejections})"
    is ConnectionState.Ready -> "Ready(userId=${state.userId}, orgId=${state.orgId})"
    is ConnectionState.Backoff -> "Backoff(attempt=${state.attempt}, retryAtMillis=${state.retryAtMillis}, cause=${state.cause}, rejections=${state.rejections})"
    is ConnectionState.Offline -> "Offline(reason=${state.reason})"
}

private fun renderEffect(effect: ConnectionEffect): String = when (effect) {
    ConnectionEffect.OpenSocket -> "OpenSocket"
    ConnectionEffect.SendRelayAuth -> "SendRelayAuth"
    ConnectionEffect.SendAuthenticate -> "SendAuthenticate"
    ConnectionEffect.CloseSocket -> "CloseSocket"
    is ConnectionEffect.FailPending -> "FailPending(reason=${effect.reason})"
    is ConnectionEffect.ScheduleRetry -> "ScheduleRetry(delayMillis=${effect.delayMillis})"
    ConnectionEffect.CancelRetry -> "CancelRetry"
}
