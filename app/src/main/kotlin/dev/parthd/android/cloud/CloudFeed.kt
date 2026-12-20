package dev.parthd.android.cloud

import dev.parthd.android.Fenced
import dev.parthd.android.Hold
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
import dev.parthd.protocol.runRpcOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.time.Duration

sealed interface CloudState<out T> {
    /** Not asked yet, or the account changed since the last answer. */
    data object Loading : CloudState<Nothing>

    /** Nothing has loaded, and the last ask failed. */
    data object Failed : CloudState<Nothing>

    /** The latest answer. A later failed ask keeps it. */
    data class Loaded<T>(val value: T) : CloudState<T>
}

private class Pass<T>(val ticket: Fenced.Ticket<CloudCore<T>>, val job: Job)

private data class CloudCore<T>(
    val shown: Int = 0,
    val closed: Boolean = false,
    val requestCount: Long = 0L,
    val refreshedBy: Long = 0L,
    val pass: Pass<T>? = null,
    val state: CloudState<T> = CloudState.Loading,
    val refreshing: Boolean = false,
)

/**
 * One read from Factory's REST API with the account session's credential, asked every [interval] while
 * any caller is between [show] and its matching hide, and at once on [show] and [refresh].
 * Hiding the last caller or calling [close] ends the load in flight before that call returns.
 * From then on that load admits no new logical call and publishes nothing.
 * A logical call it had already admitted is cancelled best effort, but it may still reach the server.
 * A load publishes an answer through [holder] with its ticket. [state] and [refreshing] wake collectors
 * to read the latest committed state on their own turn.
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
    private val holder = Fenced(CloudCore<T>())

    /** The state committed now. */
    val value: CloudState<T> get() = holder.value.state

    /**
     * [value] as read on each collector's own turn, never a copy queued for it, so no collector gets a state a
     * later commit such as a sign-out has replaced. A collector that falls behind skips to the latest state and
     * never gets the one it last got again.
     */
    val state: Flow<CloudState<T>> = holder.live { it.state }

    /** True from a [refresh] while loading until an ask started after it has answered or the feed stops loading. */
    val isRefreshing: Boolean get() = holder.value.refreshing

    /** [isRefreshing], read on each collector's own turn like [state]. */
    val refreshing: Flow<Boolean> = holder.live { it.refreshing }

    /** Wakes a waiting pass after [show] or [refresh]. Published monotonically outside the holder lock. */
    private val requests = MutableStateFlow(0L)

    /** Asks at once, then every [interval] until every caller has called the result. Calling a result again does nothing. */
    fun show(): () -> Unit {
        while (true) {
            val current = holder.value
            if (current.closed) return {}
            val active = current.pass
            if (active == null) {
                var req = 0L
                var started: Job? = null
                val ticket = holder.beginIfWithTicket({ !it.closed && it.pass == null }) { c, t ->
                    req = c.requestCount + 1
                    val job = newPass(t)
                    started = job
                    c.copy(requestCount = req, shown = c.shown + 1, pass = Pass(t, job))
                }
                if (ticket != null) {
                    publishRequests(req)
                    started!!.start()
                    break
                }
            } else {
                var req = 0L
                var closedNow = false
                val committed = active.ticket.commit { c ->
                    if (c.closed) {
                        closedNow = true
                        c
                    } else {
                        req = c.requestCount + 1
                        c.copy(requestCount = req, shown = c.shown + 1)
                    }
                }
                if (committed) {
                    if (closedNow) return {}
                    publishRequests(req)
                    break
                }
            }
        }
        return Hold.once(::hide)::close
    }

    private fun hide() {
        while (true) {
            val current = holder.value
            if (current.closed || current.shown == 0) return
            val active = current.pass
            if (current.shown == 1) {
                var stopped: Job? = null
                if (holder.invalidateIf({ !it.closed && it.shown == 1 }) { c ->
                        stopped = c.pass?.job
                        c.copy(shown = 0, pass = null, refreshing = false)
                    }
                ) {
                    stopped?.cancel()
                    return
                }
            } else {
                if (active == null) return
                var decremented = false
                active.ticket.commit { c ->
                    if (c.closed || c.shown <= 1) {
                        c
                    } else {
                        decremented = true
                        c.copy(shown = c.shown - 1)
                    }
                }
                if (decremented) return
            }
        }
    }

    fun refresh() {
        while (true) {
            val current = holder.value
            if (current.closed) return
            val active = current.pass
            if (active == null) {
                var req = 0L
                val ticket = holder.beginIf({ !it.closed && it.pass == null }) { c ->
                    req = c.requestCount + 1
                    c.copy(requestCount = req, refreshedBy = req)
                }
                if (ticket != null) {
                    publishRequests(req)
                    return
                }
            } else {
                var req = 0L
                var updated = false
                active.ticket.commit { c ->
                    if (c.closed) {
                        c
                    } else {
                        req = c.requestCount + 1
                        updated = true
                        c.copy(requestCount = req, refreshedBy = req, refreshing = true)
                    }
                }
                if (updated) {
                    publishRequests(req)
                    return
                }
            }
        }
    }

    fun close() {
        var stopped: Job? = null
        holder.invalidateIf({ !it.closed }) { c ->
            stopped = c.pass?.job
            c.copy(closed = true, pass = null, state = CloudState.Loading, refreshing = false)
        }
        stopped?.cancel()
    }

    /** The caller starts it after releasing the holder lock, since a dispatcher may run it on the spot. */
    private fun newPass(ticket: Fenced.Ticket<CloudCore<T>>): Job = scope.launch(start = CoroutineStart.LAZY) { poll(ticket) }

    private fun publishRequests(count: Long) {
        requests.update { current -> maxOf(current, count) }
    }

    private suspend fun poll(ticket: Fenced.Ticket<CloudCore<T>>) {
        // Application interceptor checked per logical call against the ticket, so a stop admits no later call even if cancellation is ignored.
        val admitted = client.newBuilder().addInterceptor { chain ->
            if (!ticket.isCurrent) throw IOException("$what load stopped")
            chain.proceed(chain.request())
        }.build()
        while (true) {
            // A request from before this pass is answered by it, so it must not wake the wait below.
            val seen = holder.value.requestCount
            val answer = attempt(admitted)
            if (answer !is RpcOutcome.Ok) {
                debug.record(
                    Category.Sessions,
                    "$what failed",
                    data = buildJsonObject { put("message", answer.describeFailure()) },
                    error = answer.causeOrNull(),
                )
            }
            val kept = ticket.commit { current ->
                val nextState = when (answer) {
                    is RpcOutcome.Ok -> CloudState.Loaded(answer.value)
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                        if (current.state !is CloudState.Loaded) CloudState.Failed else current.state
                }
                val nextRefreshing = if (seen >= current.refreshedBy) false else current.refreshing
                current.copy(state = nextState, refreshing = nextRefreshing)
            }
            if (!kept) return
            withTimeoutOrNull(interval) { requests.first { it > seen } }
        }
    }

    private suspend fun attempt(client: OkHttpClient): RpcOutcome<T> = runRpcOutcome {
        val credential = credentials.freshCredential(forceRefresh = false) ?: throw IOException("Not signed in.")
        load(FactoryRest(credential.bearer, client, baseUrl))
    }
}
