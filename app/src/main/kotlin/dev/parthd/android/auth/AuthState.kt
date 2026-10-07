package dev.parthd.android.auth

sealed interface AuthState {
    data object SignedOut : AuthState

    /** Polling WorkOS while the user approves [userCode] in the browser. */
    data class DeviceCode(
        val userCode: String,
        /** The address to open. It carries the user code when WorkOS provides one. */
        val verificationUri: String,
        val expiresAtMillis: Long,
        val intervalSeconds: Long,
    ) : AuthState

    /** Requesting a code, or checking a credential against the Factory API. */
    data object SigningIn : AuthState

    data class SignedIn(val credential: Credential) : AuthState

    data class Error(val message: String) : AuthState
}

sealed interface AuthEvent {
    data class Restored(val credential: Credential?) : AuthEvent

    data object Working : AuthEvent

    data class DeviceCodeIssued(val code: AuthState.DeviceCode) : AuthEvent

    data class IntervalChanged(val seconds: Long) : AuthEvent

    data class Succeeded(val credential: Credential) : AuthEvent

    data class Refreshed(val credential: Credential) : AuthEvent

    data class Failed(val message: String) : AuthEvent

    /** The saved session can no longer be refreshed. */
    data class Expired(val message: String) : AuthEvent

    data object Cancelled : AuthEvent

    data object SignedOut : AuthEvent
}

/** Every sign-in state change goes through here. Events that do not fit the state are ignored, so a late result from a cancelled attempt cannot sign anyone in. */
fun reduceAuth(state: AuthState, event: AuthEvent): AuthState = when (event) {
    is AuthEvent.Restored -> event.credential?.let { AuthState.SignedIn(it) } ?: AuthState.SignedOut
    AuthEvent.Working -> when (state) {
        AuthState.SignedOut, is AuthState.Error, is AuthState.DeviceCode -> AuthState.SigningIn
        else -> state
    }
    is AuthEvent.DeviceCodeIssued -> if (state == AuthState.SigningIn) event.code else state
    is AuthEvent.IntervalChanged -> if (state is AuthState.DeviceCode) state.copy(intervalSeconds = event.seconds) else state
    is AuthEvent.Succeeded -> if (state == AuthState.SigningIn) AuthState.SignedIn(event.credential) else state
    is AuthEvent.Refreshed -> if (state is AuthState.SignedIn) AuthState.SignedIn(event.credential) else state
    is AuthEvent.Failed -> when (state) {
        AuthState.SigningIn, is AuthState.DeviceCode -> AuthState.Error(event.message)
        else -> state
    }
    is AuthEvent.Expired -> if (state is AuthState.SignedIn) AuthState.Error(event.message) else state
    AuthEvent.Cancelled -> when (state) {
        AuthState.SigningIn, is AuthState.DeviceCode, is AuthState.Error -> AuthState.SignedOut
        else -> state
    }
    AuthEvent.SignedOut -> AuthState.SignedOut
}
