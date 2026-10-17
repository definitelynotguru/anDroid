package dev.parthd.protocol

enum class OfflineReason {
    /** The relay closed with 4000: the daemon is off or the computer is paused. Offer Wake. */
    ComputerOffline,

    /** The relay or the daemon refused the credential. Retrying cannot help. */
    AuthRejected,
}

/**
 * [retries] counts the failed attempts before the current one, so a later failure knows which
 * backoff step comes next. [rejections] counts the attempts in a row since the last [Ready] that
 * the daemon refused with no reason, the answer a wrong key and a timed-out key check both get.
 */
sealed interface ConnectionState {
    data object Idle : ConnectionState

    data class Connecting(val retries: Int = 0, val rejections: Int = 0) : ConnectionState

    data class RelayAuth(val retries: Int = 0, val rejections: Int = 0) : ConnectionState

    data class Authenticating(val retries: Int = 0, val rejections: Int = 0) : ConnectionState

    data class Ready(val userId: String, val orgId: String) : ConnectionState

    data class Backoff(val attempt: Int, val retryAtMillis: Long, val cause: String, val rejections: Int = 0) : ConnectionState

    data class Offline(val reason: OfflineReason) : ConnectionState
}

sealed interface ConnectionInput {
    data object Connect : ConnectionInput

    data object Close : ConnectionInput

    data object RetryDue : ConnectionInput

    data object SocketOpened : ConnectionInput

    data object RelayAuthOk : ConnectionInput

    data class RelayAuthRejected(val message: String) : ConnectionInput

    data class Authenticated(val userId: String, val orgId: String) : ConnectionInput

    /** [reason] is the error's `data.reason`, absent for a wrong key and for a key check that timed out. */
    data class AuthFailed(val code: Int, val message: String, val reason: String? = null) : ConnectionInput

    data class SocketClosed(val code: Int, val reason: String) : ConnectionInput

    data class SocketFailed(val message: String) : ConnectionInput
}

sealed interface ConnectionEffect {
    data object OpenSocket : ConnectionEffect

    data object SendRelayAuth : ConnectionEffect

    data object SendAuthenticate : ConnectionEffect

    data object CloseSocket : ConnectionEffect

    data class FailPending(val reason: String) : ConnectionEffect

    data class ScheduleRetry(val delayMillis: Long) : ConnectionEffect

    data object CancelRetry : ConnectionEffect
}

data class Transition(val state: ConnectionState, val effects: List<ConnectionEffect> = emptyList())

/** Exponential backoff: [baseMillis] doubled per attempt, never above [capMillis]. */
data class BackoffPolicy(val baseMillis: Long = 1_000, val capMillis: Long = 30_000) {
    fun delayFor(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 30)
        return (baseMillis shl shift).coerceAtMost(capMillis)
    }
}

/** Every connection state change goes through [reduce]. It does no I/O. */
class ConnectionReducer(
    private val relay: Boolean,
    private val backoff: BackoffPolicy = BackoffPolicy(),
) {
    fun reduce(state: ConnectionState, input: ConnectionInput, nowMillis: Long): Transition {
        val unchanged = Transition(state)
        return when (input) {
            ConnectionInput.Connect -> when (state) {
                ConnectionState.Idle, is ConnectionState.Offline ->
                    Transition(ConnectionState.Connecting(), listOf(ConnectionEffect.CancelRetry, ConnectionEffect.OpenSocket))
                is ConnectionState.Backoff -> Transition(
                    ConnectionState.Connecting(state.attempt, state.rejections),
                    listOf(ConnectionEffect.CancelRetry, ConnectionEffect.OpenSocket),
                )
                else -> unchanged
            }

            ConnectionInput.RetryDue -> when (state) {
                is ConnectionState.Backoff -> Transition(ConnectionState.Connecting(state.attempt, state.rejections), listOf(ConnectionEffect.OpenSocket))
                else -> unchanged
            }

            ConnectionInput.SocketOpened -> when (state) {
                is ConnectionState.Connecting -> if (relay) {
                    Transition(ConnectionState.RelayAuth(state.retries, state.rejections), listOf(ConnectionEffect.SendRelayAuth))
                } else {
                    Transition(ConnectionState.Authenticating(state.retries, state.rejections), listOf(ConnectionEffect.SendAuthenticate))
                }
                else -> unchanged
            }

            ConnectionInput.RelayAuthOk -> when (state) {
                is ConnectionState.RelayAuth ->
                    Transition(ConnectionState.Authenticating(state.retries, state.rejections), listOf(ConnectionEffect.SendAuthenticate))
                else -> unchanged
            }

            is ConnectionInput.RelayAuthRejected -> when (state) {
                is ConnectionState.RelayAuth -> offline(OfflineReason.AuthRejected, "relay rejected the key: ${input.message}")
                else -> unchanged
            }

            is ConnectionInput.Authenticated -> when (state) {
                is ConnectionState.Authenticating -> Transition(ConnectionState.Ready(input.userId, input.orgId))
                else -> unchanged
            }

            is ConnectionInput.AuthFailed -> when (state) {
                is ConnectionState.Authenticating -> when {
                    input.code != DaemonError.AUTHENTICATION_ERROR ->
                        drop(state, "authenticate failed: ${input.code} ${input.message}", nowMillis)
                    input.reason == VERIFICATION_UNAVAILABLE ->
                        drop(state, "daemon could not check the key: ${input.message}", nowMillis)
                    input.reason == null && state.rejections + 1 < REJECTIONS_TO_CONFIRM ->
                        drop(state, "daemon refused the key: ${input.message}", nowMillis, rejections = state.rejections + 1)
                    else -> offline(OfflineReason.AuthRejected, "daemon rejected the key: ${input.message}")
                }
                else -> unchanged
            }

            is ConnectionInput.SocketClosed -> when {
                !state.isActive() -> unchanged
                input.code == COMPUTER_NOT_CONNECTED -> offline(OfflineReason.ComputerOffline, "computer not connected")
                else -> drop(state, "socket closed: ${input.code} ${input.reason}".trim(), nowMillis)
            }

            is ConnectionInput.SocketFailed -> when {
                !state.isActive() -> unchanged
                else -> drop(state, input.message, nowMillis)
            }

            ConnectionInput.Close -> when (state) {
                ConnectionState.Idle -> unchanged
                else -> Transition(
                    ConnectionState.Idle,
                    listOf(ConnectionEffect.CancelRetry, ConnectionEffect.CloseSocket, ConnectionEffect.FailPending("connection closed")),
                )
            }
        }
    }

    private fun offline(reason: OfflineReason, message: String) = Transition(
        ConnectionState.Offline(reason),
        listOf(ConnectionEffect.CloseSocket, ConnectionEffect.FailPending(message)),
    )

    private fun drop(state: ConnectionState, cause: String, nowMillis: Long, rejections: Int = state.rejections()): Transition {
        val attempt = state.retries() + 1
        val delay = backoff.delayFor(attempt)
        return Transition(
            ConnectionState.Backoff(attempt, nowMillis + delay, cause, rejections),
            listOf(ConnectionEffect.CloseSocket, ConnectionEffect.FailPending(cause), ConnectionEffect.ScheduleRetry(delay)),
        )
    }

    private fun ConnectionState.isActive(): Boolean = when (this) {
        is ConnectionState.Connecting, is ConnectionState.RelayAuth, is ConnectionState.Authenticating, is ConnectionState.Ready -> true
        ConnectionState.Idle, is ConnectionState.Backoff, is ConnectionState.Offline -> false
    }

    private fun ConnectionState.retries(): Int = when (this) {
        is ConnectionState.Connecting -> retries
        is ConnectionState.RelayAuth -> retries
        is ConnectionState.Authenticating -> retries
        else -> 0
    }

    private fun ConnectionState.rejections(): Int = when (this) {
        is ConnectionState.Connecting -> rejections
        is ConnectionState.RelayAuth -> rejections
        is ConnectionState.Authenticating -> rejections
        else -> 0
    }

    companion object {
        /** The relay's close code for a computer whose daemon is not connected. */
        const val COMPUTER_NOT_CONNECTED = 4000

        /**
         * Droid 0.244.0 answers a key check that timed out on its own Factory API call with the same
         * reasonless -32001 as a wrong key, up to 3 in a row, so only a 4th in a row rejects the key.
         */
        const val REJECTIONS_TO_CONFIRM = 4

        private const val VERIFICATION_UNAVAILABLE = "verification_unavailable"
    }
}
