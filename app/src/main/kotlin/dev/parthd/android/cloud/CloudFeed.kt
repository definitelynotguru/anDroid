package dev.parthd.android.cloud

import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

sealed interface CloudState<out T> {
    /** Not asked yet, or signed out since the last answer. */
    data object Loading : CloudState<Nothing>

    /** Nothing has loaded, and the last ask failed. */
    data object Failed : CloudState<Nothing>

    /** The latest answer. A later failed ask keeps it. */
    data class Loaded<T>(val value: T) : CloudState<T>
}

/**
 * One read from Factory's REST API with the signed-in credential, asked every [interval] while
 * any caller is between [show] and its matching hide, and at once on [show] and [refresh].
 */
open class CloudFeed<T>(
    scope: CoroutineScope,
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

    /** True from a [refresh] while shown until an ask started after it has answered or nothing shows the feed. */
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val shown = MutableStateFlow(0)
    private val requests = MutableStateFlow(0)
    private val lock = Any()

    /** The request a pass must have seen to end [refreshing]. Guarded by [lock]. */
    private var refreshedBy = 0

    /** Counts sign-outs, so an answer asked for the last account is dropped. Guarded by [lock]. */
    private var signOuts = 0L

    init {
        scope.launch { poll() }
    }

    /** Asks at once, then every [interval] until every caller has called the result. Calling a result again does nothing. */
    fun show(): () -> Unit {
        shown.update { it + 1 }
        ask()
        val hidden = AtomicBoolean(false)
        return { if (hidden.compareAndSet(false, true)) hide() }
    }

    /** Nothing asks while hidden, so a refresh still waiting would spin forever. */
    private fun hide() = synchronized(lock) {
        if (shown.updateAndGet { it - 1 } == 0) _refreshing.value = false
    }

    fun refresh() = synchronized(lock) {
        refreshedBy = ask()
        if (shown.value > 0) _refreshing.value = true
    }

    /** Clears the answer each time [signedIn] is false, so one account's list never reaches the next, and asks again at the next sign-in. */
    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {
        var cleared = false
        signedIn.collect { now ->
            if (now) {
                if (cleared) ask()
            } else {
                synchronized(lock) {
                    signOuts++
                    _state.value = CloudState.Loading
                    _refreshing.value = false
                }
            }
            cleared = !now
        }
    }

    private fun ask(): Int = requests.updateAndGet { it + 1 }

    private suspend fun poll() {
        while (true) {
            shown.first { it > 0 }
            // A request from before this pass is answered by it, so it must not wake the wait below.
            val (seen, account) = synchronized(lock) { requests.value to signOuts }
            val answer = attempt()
            synchronized(lock) {
                if (signOuts != account) return@synchronized
                answer.onSuccess { _state.value = CloudState.Loaded(it) }
                if (answer.isFailure && _state.value !is CloudState.Loaded) _state.value = CloudState.Failed
                if (seen >= refreshedBy) _refreshing.value = false
            }
            withTimeoutOrNull(interval) { requests.first { it != seen } }
        }
    }

    private suspend fun attempt(): Result<T> = try {
        val credential = credentials.freshCredential(forceRefresh = false) ?: throw IOException("Not signed in.")
        Result.success(load(FactoryRest(credential.bearer, client, baseUrl)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        debug.record(Category.Sessions, "$what failed", data = buildJsonObject { put("message", e.message ?: e.javaClass.name) }, error = e)
        Result.failure(e)
    }
}
