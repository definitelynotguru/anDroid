package dev.parthd.protocol

import java.io.IOException
import java.util.UUID
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/** Discriminated outcome of a daemon RPC or Factory REST call. */
enum class NotFoundKind { Entity, Directory }

sealed interface RpcOutcome<out T> {
    data class Ok<T>(val value: T) : RpcOutcome<T>
    data class NotFound(val detail: String? = null, val kind: NotFoundKind = NotFoundKind.Entity) : RpcOutcome<Nothing>
    data class AuthRejected(val detail: String? = null) : RpcOutcome<Nothing>
    data class Refused(val code: Int? = null, val detail: String? = null) : RpcOutcome<Nothing>
    data class Transient(val cause: Throwable) : RpcOutcome<Nothing>
}

fun classifyDaemonFailure(t: Throwable): RpcOutcome<Nothing> {
    if (t is CancellationException && t !is TimeoutCancellationException) throw t
    return when (t) {
        is DaemonError -> when {
            t.code == DaemonError.ENTITY_NOT_FOUND -> RpcOutcome.NotFound(t.message, NotFoundKind.Entity)
            t.code == DaemonError.INVALID_PARAMS && t.message.contains(DaemonError.DIRECTORY_NOT_FOUND, ignoreCase = true) ->
                RpcOutcome.NotFound(t.message, NotFoundKind.Directory)
            t.code == DaemonError.AUTHENTICATION_ERROR -> RpcOutcome.AuthRejected(t.message)
            else -> RpcOutcome.Refused(t.code, t.message)
        }
        is FactoryRestException -> when (t.status) {
            401, 403 -> RpcOutcome.AuthRejected(t.message)
            404 -> RpcOutcome.NotFound(t.message, NotFoundKind.Entity)
            else -> RpcOutcome.Refused(t.status, t.message)
        }
        is NotConnectedException,
        is ConnectionLostException,
        is CallTimeoutException,
        is TimeoutCancellationException,
        is IOException,
        -> RpcOutcome.Transient(t)
        else -> RpcOutcome.Refused(code = null, detail = t.message)
    }
}

fun RpcOutcome<*>.describeFailure(): String = when (this) {
    is RpcOutcome.Ok -> ""
    is RpcOutcome.NotFound -> detail?.takeIf { it.isNotBlank() } ?: "not found"
    is RpcOutcome.AuthRejected -> detail?.takeIf { it.isNotBlank() } ?: "authentication rejected"
    is RpcOutcome.Refused -> when {
        code != null && !detail.isNullOrBlank() -> "$code $detail"
        !detail.isNullOrBlank() -> detail
        code != null -> "refused ($code)"
        else -> "refused"
    }
    is RpcOutcome.Transient -> cause.message?.takeIf { it.isNotBlank() } ?: cause.javaClass.simpleName
}

suspend fun <T> runRpcOutcome(block: suspend () -> T): RpcOutcome<T> = try {
    RpcOutcome.Ok(block())
} catch (e: Exception) {
    classifyDaemonFailure(e)
}

suspend fun <P, R> ReadyStretch.callOutcome(
    method: DaemonMethod<P, R>,
    params: P,
    timeout: Duration = DaemonConnection.DEFAULT_CALL_TIMEOUT,
    requestId: String = UUID.randomUUID().toString(),
): RpcOutcome<R> = runRpcOutcome { call(method, params, timeout, requestId) }

suspend fun <P, R> ReadyStretch.callMarkedOutcome(
    method: DaemonMethod<P, R>,
    params: P,
    sessionId: String,
    timeout: Duration = DaemonConnection.DEFAULT_CALL_TIMEOUT,
    requestId: String = UUID.randomUUID().toString(),
): RpcOutcome<Marked<R>> = runRpcOutcome { callMarked(method, params, sessionId, timeout, requestId) }

suspend fun <P, R> DaemonConnection.callOutcome(
    method: DaemonMethod<P, R>,
    params: P,
    timeout: Duration = DaemonConnection.DEFAULT_CALL_TIMEOUT,
    requestId: String = UUID.randomUUID().toString(),
): RpcOutcome<R> = runRpcOutcome { call(method, params, timeout, requestId) }
