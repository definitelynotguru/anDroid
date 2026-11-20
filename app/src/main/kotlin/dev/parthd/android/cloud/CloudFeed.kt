package dev.parthd.android.cloud

import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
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

/**
 * One read from Factory's REST API with the signed-in credential, asked every [interval] while
 * any caller is between [show] and its matching hide, and at once on [show] and [refresh].
 * Hiding the last caller or a change of account at [credentials] ends the load in flight before
 * that call returns. From then on that load starts no request and publishes nothing. A request it
 * had already started is cancelled, but it may still reach the server.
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
    private val _state = MutableStateFlow<CloudState<T>>(CloudState.Loading)
    val state: StateFlow<CloudState<T>> = _state.asStateFlow()

    private val _refreshing = MutableStateFlow(false)

    /** True from a [refresh] while loading until an ask started after it has answered or the feed stops loading. */
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val lock = Any()

    /** Counts [show] and [refresh] calls, so a waiting pass asks again. Changed under [lock]. */
    private val requests = MutableStateFlow(0)

    // Guarded by [lock].
    private var shown = 0
    private var signedIn = true

    /** The request a pass must have seen to end [refreshing]. */
    private var refreshedBy = 0

    /**
     * The one pass that may send a request or publish, or null while nothing should load.
     * A transition that ends a pass clears this and cancels the pass before it returns.
     */
    private var pass: Job? = null

    init {
        credentials.onAccountChanged(::accountChanged)
    }

    /** Asks at once, then every [interval] until every caller has called the result. Calling a result again does nothing. */
    fun show(): () -> Unit {
        val started = synchronized(lock) {
            requests.update { it + 1 }
            shown++
            if (shown == 1 && signedIn) newPass() else null
        }
        started?.start()
        val hidden = AtomicBoolean(false)
        return { if (hidden.compareAndSet(false, true)) hide() }
    }

    private fun hide() = synchronized(lock) {
        shown--
        if (shown == 0) endPass()
    }

    fun refresh() = synchronized(lock) {
        refreshedBy = requests.updateAndGet { it + 1 }
        if (pass != null) _refreshing.value = true
    }

    /** Ends the pass and clears the answer at every change of account, so one account's list never reaches the next. */
    private fun accountChanged(signedIn: Boolean) {
        val started = synchronized(lock) {
            this.signedIn = signedIn
            endPass()
            _state.value = CloudState.Loading
            if (signedIn && shown > 0) newPass() else null
        }
        started?.start()
    }

    /** The caller starts it after releasing [lock], since a dispatcher may run it on the spot. */
    private fun newPass(): Job = scope.launch(start = CoroutineStart.LAZY) { poll(coroutineContext.job) }.also { pass = it }

    private fun endPass() {
        pass?.cancel()
        pass = null
        _refreshing.value = false
    }

    private suspend fun poll(me: Job) {
        // Checked on OkHttp's thread just before it connects, so a stop admits no later request by this rule alone, whenever OkHttp notices the cancel.
        val admitted = client.newBuilder().addInterceptor { chain ->
            if (synchronized(lock) { pass !== me }) throw IOException("$what load stopped")
            chain.proceed(chain.request())
        }.build()
        while (true) {
            // A request from before this pass is answered by it, so it must not wake the wait below.
            val seen = requests.value
            val answer = attempt(admitted)
            synchronized(lock) {
                if (pass !== me) return
                answer.onSuccess { _state.value = CloudState.Loaded(it) }
                if (answer.isFailure && _state.value !is CloudState.Loaded) _state.value = CloudState.Failed
                if (seen >= refreshedBy) _refreshing.value = false
            }
            withTimeoutOrNull(interval) { requests.first { it != seen } }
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
