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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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

/** What callers want from a feed, in one value so a show and the request it makes are seen together. */
private data class Demand(
    val shown: Int = 0,
    val requests: Int = 0,
    val signedIn: Boolean = true,
    /** Counts sign-outs, so a load for the last account is cancelled and its answer dropped. */
    val account: Long = 0,
) {
    /** The account to load for, or null while nothing should load. */
    val loadFor: Long? get() = account.takeIf { shown > 0 && signedIn }
}

/**
 * One read from Factory's REST API with the signed-in credential, asked every [interval] while
 * any caller is between [show] and its matching hide, and at once on [show] and [refresh].
 * Hiding the last caller or signing out cancels the read in flight.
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

    /** True from a [refresh] while loading until an ask started after it has answered or the feed stops loading. */
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val demand = MutableStateFlow(Demand())
    private val lock = Any()

    /** The request a pass must have seen to end [refreshing]. Guarded by [lock]. */
    private var refreshedBy = 0

    init {
        scope.launch {
            demand.map { it.loadFor }.distinctUntilChanged().collectLatest { account -> if (account != null) poll(account) }
        }
    }

    /** Asks at once, then every [interval] until every caller has called the result. Calling a result again does nothing. */
    fun show(): () -> Unit {
        demand.update { it.copy(shown = it.shown + 1, requests = it.requests + 1) }
        val hidden = AtomicBoolean(false)
        return { if (hidden.compareAndSet(false, true)) hide() }
    }

    private fun hide() = synchronized(lock) {
        if (demand.updateAndGet { it.copy(shown = it.shown - 1) }.loadFor == null) _refreshing.value = false
    }

    fun refresh() = synchronized(lock) {
        val now = demand.updateAndGet { it.copy(requests = it.requests + 1) }
        refreshedBy = now.requests
        if (now.loadFor != null) _refreshing.value = true
    }

    /** Clears the answer each time [signedIn] is false, so one account's list never reaches the next, and loads again at the next sign-in. */
    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {
        signedIn.collect { now ->
            synchronized(lock) {
                if (now) {
                    demand.update { it.copy(signedIn = true) }
                } else {
                    demand.update { it.copy(signedIn = false, account = it.account + 1) }
                    _state.value = CloudState.Loading
                    _refreshing.value = false
                }
            }
        }
    }

    private suspend fun poll(account: Long) {
        while (true) {
            // A request from before this pass is answered by it, so it must not wake the wait below.
            val seen = demand.value.requests
            val answer = attempt()
            synchronized(lock) {
                // A sign-out that lands after the answer has not cancelled this pass yet.
                if (demand.value.account != account) return
                answer.onSuccess { _state.value = CloudState.Loaded(it) }
                if (answer.isFailure && _state.value !is CloudState.Loaded) _state.value = CloudState.Failed
                if (seen >= refreshedBy) _refreshing.value = false
            }
            withTimeoutOrNull(interval) { demand.first { it.requests != seen } }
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
