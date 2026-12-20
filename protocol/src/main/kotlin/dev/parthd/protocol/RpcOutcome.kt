package dev.parthd.protocol

import java.io.IOException
import java.util.UUID
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Discriminated outcome of a daemon RPC or Factory REST call. */
enum class NotFoundKind { Entity, Directory }

sealed interface RpcOutcome<out T> {
    data class Ok<T>(val value: T) : RpcOutcome<T>
    data class NotFound(
        val detail: String? = null,
        val kind: NotFoundKind = NotFoundKind.Entity,
        val cause: Throwable? = null,
    ) : RpcOutcome<Nothing>
    data class AuthRejected(val detail: String? = null, val cause: Throwable? = null) : RpcOutcome<Nothing>
    data class Refused(val code: Int? = null, val detail: String? = null, val cause: Throwable? = null) : RpcOutcome<Nothing>
    data class Transient(val cause: Throwable) : RpcOutcome<Nothing>
}

fun RpcOutcome<*>.causeOrNull(): Throwable? = when (this) {
    is RpcOutcome.Ok -> null
    is RpcOutcome.NotFound -> cause
    is RpcOutcome.AuthRejected -> cause
    is RpcOutcome.Refused -> cause
    is RpcOutcome.Transient -> cause
}

fun classifyDaemonFailure(t: Throwable): RpcOutcome<Nothing> {
    if (t is CancellationException && t !is TimeoutCancellationException) throw t
    return when (t) {
        is DaemonError -> when {
            t.code == DaemonError.ENTITY_NOT_FOUND -> RpcOutcome.NotFound(t.message, NotFoundKind.Entity, t)
            t.code == DaemonError.INVALID_PARAMS && isDirectoryNotFoundMessage(t.message) ->
                RpcOutcome.NotFound(t.message, NotFoundKind.Directory, t)
            t.code == DaemonError.AUTHENTICATION_ERROR -> RpcOutcome.AuthRejected(t.message, t)
            else -> RpcOutcome.Refused(t.code, t.message, t)
        }
        is FactoryRestException -> when (t.status) {
            401, 403 -> RpcOutcome.AuthRejected(t.message, t)
            404 -> RpcOutcome.NotFound(t.message, NotFoundKind.Entity, t)
            else -> RpcOutcome.Refused(t.status, t.message, t)
        }
        is NotConnectedException,
        is ConnectionLostException,
        is CallTimeoutException,
        is TimeoutCancellationException,
        is IOException,
        -> RpcOutcome.Transient(t)
        else -> RpcOutcome.Refused(code = null, detail = t.message, cause = t)
    }
}

fun RpcOutcome<*>.describeFailure(): String = when (this) {
    is RpcOutcome.Ok -> ""
    is RpcOutcome.NotFound -> detail?.takeIf { it.isNotBlank() } ?: "Not found."
    is RpcOutcome.AuthRejected -> detail?.takeIf { it.isNotBlank() } ?: "Authentication rejected."
    is RpcOutcome.Refused -> when {
        !detail.isNullOrBlank() -> detail
        code != null -> "Request refused ($code)."
        cause != null -> cause.javaClass.simpleName
        else -> "Request refused."
    }
    is RpcOutcome.Transient -> when (val e = cause) {
        is DaemonError -> e.message.takeIf { it.isNotBlank() } ?: "Request refused."
        is ConnectionLostException -> "The connection was lost. Check your connection and try again."
        is NotConnectedException -> "The machine is not connected."
        is CallTimeoutException -> "The machine did not respond in time."
        is IOException -> if (e.javaClass == IOException::class.java) e.message?.takeIf { it.isNotBlank() } ?: "Check your connection." else "Check your connection."
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }
}

private fun isDirectoryNotFoundMessage(message: String): Boolean {
    val trimmed = message.trim()
    return trimmed.equals(DaemonError.DIRECTORY_NOT_FOUND, ignoreCase = true) ||
        trimmed.startsWith("${DaemonError.DIRECTORY_NOT_FOUND}:", ignoreCase = true) ||
        trimmed.startsWith("${DaemonError.DIRECTORY_NOT_FOUND} (", ignoreCase = true)
}

suspend fun <T> runRpcOutcome(block: suspend () -> T): RpcOutcome<T> = try {
    RpcOutcome.Ok(block())
} catch (e: TimeoutCancellationException) {
    currentCoroutineContext().ensureActive()
    classifyDaemonFailure(e)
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
