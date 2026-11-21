package dev.parthd.android.cloud

import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

sealed interface CloudState<out T> {
    /** Not asked yet, or the account changed since the last answer. */
    data object Loading : CloudState<Nothing>

    /** Nothing has loaded, and the last ask failed. */
    data object Failed : CloudState<Nothing>

    /** The latest answer. A later failed ask keeps it. */
    data class Loaded<T>(val value: T) : CloudState<T>
}

private data class Core<T>(
    val version: Long = 0L,
    val shown: Int = 0,
    val signedIn: Boolean = true,
    val requestCount: Long = 0L,
    val refreshedBy: Long = 0L,
    val pass: Job? = null,
    val state: CloudState<T> = CloudState.Loading,
    val refreshing: Boolean = false,
)

private object Unset

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class LiveStateFlow<T>(
    private val tick: StateFlow<Long>,
    private val read: () -> T,
) : StateFlow<T> {
    override val replayCache: List<T> get() = listOf(value)
    override val value: T get() = read()

    override suspend fun collect(collector: FlowCollector<T>): Nothing = coroutineScope {
        val local = MutableSharedFlow<T>(replay = 0, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val forwarder = launch(start = CoroutineStart.UNDISPATCHED) {
            local.subscriptionCount.first { it > 0 }
            var last: Any? = Unset
            tick.collect {
                val current = read()
                if (last === Unset || last != current) {
                    last = current
                    local.tryEmit(current)
                }
            }
        }
        try {
            local.collect(collector)
        } finally {
            forwarder.cancel()
        }
    }
}

/**
 * One read from Factory's REST API with the signed-in credential, asked every [interval] while
 * any caller is between [show] and its matching hide, and at once on [show] and [refresh].
 * Hiding the last caller or a change of account at [credentials] ends the load in flight before
 * that call returns. From then on that load admits no new logical call and publishes nothing.
 * A logical call it had already admitted is cancelled best effort, but it may still reach the server.
 */
open class CloudFeed<T>(
    private val scope: CoroutineScope,
    private val credentials: CredentialSource,
    private val client: OkHttpClient,
    private val baseUrl: String,
    private val debug: DebugLog,
    private val interval: Duration,
    private val what: String,
    private val load: suspend (FactoryRest) -> T,
) {
    // Leaf lock. Never emit to flows, cancel, or start coroutines while holding it.
    private val lock = Any()

    /** Single committed state, mutated only under [lock] so pass invalidation and visible state move atomically. */
    private val core = AtomicReference<Core<T>>(Core())

    /** Monotonic version tick that wakes collectors outside [lock] to read the live [core]. */
    private val tick = MutableStateFlow(0L)

    val state: StateFlow<CloudState<T>> = LiveStateFlow(tick) { core.get().state }

    /** True from a [refresh] while loading until an ask started after it has answered or the feed stops loading. */
    val refreshing: StateFlow<Boolean> = LiveStateFlow(tick) { core.get().refreshing }

    /** Wakes a waiting pass after [show] or [refresh]. Published monotonically outside [lock]. */
    private val requests = MutableStateFlow(0L)

    init {
        credentials.onAccountChanged(::accountChanged)
    }

    /** Asks at once, then every [interval] until every caller has called the result. Calling a result again does nothing. */
    fun show(): () -> Unit {
        val (req, started) = synchronized(lock) {
            val current = core.get()
            val nextReq = current.requestCount + 1
            val nextShown = current.shown + 1
            val fresh = if (nextShown == 1 && current.signedIn) newPass() else null
            commit(current.copy(requestCount = nextReq, shown = nextShown, pass = fresh ?: current.pass))
            nextReq to fresh
        }
        publishRequests(req)
        started?.start()
        val hidden = AtomicBoolean(false)
        return { if (hidden.compareAndSet(false, true)) hide() }
    }

    private fun hide() {
        val (stopped, lastHide) = synchronized(lock) {
            val current = core.get()
            val nextShown = current.shown - 1
            if (nextShown == 0) {
                val old = current.pass
                commit(current.copy(shown = 0, pass = null, refreshing = false))
                old to true
            } else {
                commit(current.copy(shown = nextShown))
                null to false
            }
        }
        stopped?.cancel()
        if (lastHide) notifyObservers()
    }

    fun refresh() {
        val (req, startedRefreshing) = synchronized(lock) {
            val current = core.get()
            val nextReq = current.requestCount + 1
            val active = current.pass != null
            commit(
                current.copy(
                    requestCount = nextReq,
                    refreshedBy = nextReq,
                    refreshing = if (active) true else current.refreshing,
                ),
            )
            nextReq to active
        }
        if (startedRefreshing) notifyObservers()
        publishRequests(req)
    }

    /** Ends the pass and clears the answer at every change of account, so one account's list never reaches the next. */
    private fun accountChanged(signedIn: Boolean) {
        val (stopped, started) = synchronized(lock) {
            val current = core.get()
            val old = current.pass
            val fresh = if (signedIn && current.shown > 0) newPass() else null
            commit(
                current.copy(
                    signedIn = signedIn,
                    pass = fresh,
                    state = CloudState.Loading,
                    refreshing = false,
                ),
            )
            old to fresh
        }
        stopped?.cancel()
        notifyObservers()
        started?.start()
    }

    /** The caller starts it after releasing [lock], since a dispatcher may run it on the spot. */
    private fun newPass(): Job = scope.launch(start = CoroutineStart.LAZY) { poll(coroutineContext.job) }

    private fun commit(next: Core<T>): Core<T> = next.copy(version = next.version + 1).also { core.set(it) }

    private fun notifyObservers() {
        val latest = core.get().version
        tick.update { current -> maxOf(current, latest) }
    }

    private fun publishRequests(count: Long) {
        requests.update { current -> maxOf(current, count) }
    }

    private suspend fun poll(me: Job) {
        // Application interceptor checked per logical call under [lock], so a stop admits no later call even if cancellation is ignored.
        val admitted = client.newBuilder().addInterceptor { chain ->
            if (synchronized(lock) { core.get().pass !== me }) throw IOException("$what load stopped")
            chain.proceed(chain.request())
        }.build()
        while (true) {
            // A request from before this pass is answered by it, so it must not wake the wait below.
            val seen = core.get().requestCount
            val answer = attempt(admitted)
            synchronized(lock) {
                val current = core.get()
                if (current.pass !== me) return
                val nextState = when {
                    answer.isSuccess -> CloudState.Loaded(answer.getOrThrow())
                    current.state !is CloudState.Loaded -> CloudState.Failed
                    else -> current.state
                }
                val nextRefreshing = if (seen >= current.refreshedBy) false else current.refreshing
                commit(current.copy(state = nextState, refreshing = nextRefreshing))
            }
            notifyObservers()
            withTimeoutOrNull(interval) { requests.first { it > seen } }
        }
    }

    private suspend fun attempt(client: OkHttpClient): Result<T> = try {
        val credential = credentials.freshCredential(forceRefresh = false) ?: throw IOException("Not signed in.")
        Result.success(load(FactoryRest(credential.bearer, client, baseUrl)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        debug.record(Category.Sessions, "$what failed", data = buildJsonObject { put("message", e.message ?: e.javaClass.name) }, error = e)
        Result.failure(e)
    }
}
