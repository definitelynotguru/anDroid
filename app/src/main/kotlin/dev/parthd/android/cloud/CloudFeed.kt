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
import kotlinx.coroutines.flow.FlowCollector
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
import kotlin.time.Duration

sealed interface CloudState<out T> {
    /** Not asked yet, or the account changed since the last answer. */
    data object Loading : CloudState<Nothing>

    /** Nothing has loaded, and the last ask failed. */
    data object Failed : CloudState<Nothing>

    /** The latest answer. A later failed ask keeps it. */
    data class Loaded<T>(val value: T) : CloudState<T>
}

private data class Published<T>(
    val version: Long,
    val state: CloudState<T>,
    val refreshing: Boolean,
)

private object Unset

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class ProjectedStateFlow<S, T>(
    private val source: StateFlow<S>,
    private val project: (S) -> T,
) : StateFlow<T> {
    override val replayCache: List<T> get() = listOf(value)
    override val value: T get() = project(source.value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        var last: Any? = Unset
        source.collect { next ->
            val projected = project(next)
            if (last === Unset || last != projected) {
                last = projected
                collector.emit(projected)
            }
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
    private val published = MutableStateFlow<Published<T>>(Published(0L, CloudState.Loading, false))
    val state: StateFlow<CloudState<T>> = ProjectedStateFlow(published) { it.state }

    /** True from a [refresh] while loading until an ask started after it has answered or the feed stops loading. */
    val refreshing: StateFlow<Boolean> = ProjectedStateFlow(published) { it.refreshing }

    // Leaf lock. Never emit to flows, cancel, or start coroutines while holding it.
    private val lock = Any()

    /** Wakes a waiting pass after [show] or [refresh]. Published monotonically outside [lock]. */
    private val requests = MutableStateFlow(0L)

    // Guarded by [lock].
    private var shown = 0
    private var signedIn = true
    private var requestCount = 0L

    /** The request a pass must have seen to end [refreshing]. */
    private var refreshedBy = 0L

    private var version = 0L
    private var currentState: CloudState<T> = CloudState.Loading
    private var currentRefreshing = false

    /**
     * The one pass that may admit a logical call or publish, or null while nothing should load.
     * A transition that ends a pass clears this and cancels the pass before it returns.
     */
    private var pass: Job? = null

    init {
        credentials.onAccountChanged(::accountChanged)
    }

    /** Asks at once, then every [interval] until every caller has called the result. Calling a result again does nothing. */
    fun show(): () -> Unit {
        val (req, started) = synchronized(lock) {
            requestCount++
            shown++
            requestCount to if (shown == 1 && signedIn) newPass() else null
        }
        publishRequests(req)
        started?.start()
        val hidden = AtomicBoolean(false)
        return { if (hidden.compareAndSet(false, true)) hide() }
    }

    private fun hide() {
        val (stopped, next) = synchronized(lock) {
            shown--
            if (shown == 0) endPass() to nextPublished() else null to null
        }
        stopped?.cancel()
        if (next != null) publish(next)
    }

    fun refresh() {
        val (req, next) = synchronized(lock) {
            requestCount++
            refreshedBy = requestCount
            val updated = if (pass != null) {
                currentRefreshing = true
                nextPublished()
            } else {
                null
            }
            requestCount to updated
        }
        if (next != null) publish(next)
        publishRequests(req)
    }

    /** Ends the pass and clears the answer at every change of account, so one account's list never reaches the next. */
    private fun accountChanged(signedIn: Boolean) {
        val (stopped, next, started) = synchronized(lock) {
            this.signedIn = signedIn
            val old = endPass()
            currentState = CloudState.Loading
            val cleared = nextPublished()
            val fresh = if (signedIn && shown > 0) newPass() else null
            Triple(old, cleared, fresh)
        }
        stopped?.cancel()
        publish(next)
        started?.start()
    }

    /** The caller starts it after releasing [lock], since a dispatcher may run it on the spot. */
    private fun newPass(): Job = scope.launch(start = CoroutineStart.LAZY) { poll(coroutineContext.job) }.also { pass = it }

    private fun endPass(): Job? {
        val stopped = pass
        pass = null
        currentRefreshing = false
        return stopped
    }

    private fun nextPublished(): Published<T> = Published(++version, currentState, currentRefreshing)

    private fun publish(next: Published<T>) {
        published.update { current -> if (next.version > current.version) next else current }
    }

    private fun publishRequests(count: Long) {
        requests.update { current -> maxOf(current, count) }
    }

    private suspend fun poll(me: Job) {
        // Application interceptor checked per logical call under [lock], so a stop admits no later call even if cancellation is ignored.
        val admitted = client.newBuilder().addInterceptor { chain ->
            if (synchronized(lock) { pass !== me }) throw IOException("$what load stopped")
            chain.proceed(chain.request())
        }.build()
        while (true) {
            // A request from before this pass is answered by it, so it must not wake the wait below.
            val seen = synchronized(lock) { requestCount }
            val answer = attempt(admitted)
            val next = synchronized(lock) {
                if (pass !== me) return
                answer.onSuccess { currentState = CloudState.Loaded(it) }
                if (answer.isFailure && currentState !is CloudState.Loaded) currentState = CloudState.Failed
                if (seen >= refreshedBy) currentRefreshing = false
                nextPublished()
            }
            publish(next)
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
