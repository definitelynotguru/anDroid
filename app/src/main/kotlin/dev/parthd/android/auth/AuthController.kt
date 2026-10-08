package dev.parthd.android.auth

import dev.parthd.protocol.FactoryRestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** Hands out a credential that is good to use right now, refreshing a WorkOS token near expiry. */
fun interface CredentialSource {
    suspend fun freshCredential(forceRefresh: Boolean): Credential?
}

/**
 * The single owner of [AuthState]. [validate] proves a credential works before it is saved; the
 * app passes a `GET /api/v0/computers` call.
 */
class AuthController(
    private val vault: CredentialVault,
    private val workOs: WorkOsAuth,
    private val validate: suspend (Credential) -> Unit,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) : CredentialSource {
    private val _state = MutableStateFlow(reduceAuth(AuthState.SignedOut, AuthEvent.Restored(vault.load())))
    val state: StateFlow<AuthState> = _state.asStateFlow()

    private var attempt: Job? = null
    private val refreshLock = Mutex()
    private val sessionLock = Any()

    private fun send(event: AuthEvent) = _state.update { reduceAuth(it, event) }

    /** Runs [commit] only while [credential] is still the signed-in one, so a refresh cannot outlive Log out. */
    private inline fun ifStillSignedIn(credential: Credential, commit: () -> Unit): Boolean = synchronized(sessionLock) {
        val same = state.value == AuthState.SignedIn(credential)
        if (same) commit()
        same
    }

    fun signInWithFactory() = start { emit ->
        val authorization = workOs.start()
        emit(
            AuthEvent.DeviceCodeIssued(
                AuthState.DeviceCode(
                    userCode = authorization.userCode,
                    verificationUri = authorization.verificationUriComplete ?: authorization.verificationUri,
                    expiresAtMillis = clock() + authorization.expiresInSeconds * 1000,
                    intervalSeconds = authorization.intervalSeconds,
                ),
            ),
        )
        val approved = workOs.awaitApproval(authorization) { emit(AuthEvent.IntervalChanged(it)) }
        emit(AuthEvent.Working)
        workOs.withOrganization(approved)
    }

    fun signInWithApiKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return
        start { Credential.ApiKey(trimmed) }
    }

    fun cancel() = synchronized(sessionLock) {
        attempt?.cancel()
        send(AuthEvent.Cancelled)
    }

    fun signOut() = synchronized(sessionLock) {
        attempt?.cancel()
        // Cleared first and synchronously, so a process death after Log out cannot restore the session.
        vault.clear()
        send(AuthEvent.SignedOut)
    }

    override suspend fun freshCredential(forceRefresh: Boolean): Credential? = refreshLock.withLock {
        val current = (state.value as? AuthState.SignedIn)?.credential ?: return null
        if (current !is Credential.WorkOs) return current
        if (!forceRefresh && clock() < current.expiresAtMillis - REFRESH_MARGIN_MILLIS) return current
        try {
            val next = workOs.refresh(current.refreshToken)
            val kept = ifStillSignedIn(current) {
                vault.save(next)
                send(AuthEvent.Refreshed(next))
            }
            if (kept) next else null
        } catch (e: RefreshRejectedException) {
            ifStillSignedIn(current) {
                vault.clear()
                send(AuthEvent.Expired("Your session expired. Sign in again."))
            }
            null
        } catch (e: IOException) {
            // Offline or a 5xx: keep the old token, the next call retries.
            current
        }
    }

    private fun canStart() = state.value.let { it == AuthState.SignedOut || it is AuthState.Error }

    /** Starts a sign-in whose every effect goes through [fromAttempt], including the [emit] it hands to [obtain]. */
    private fun start(obtain: suspend (emit: (AuthEvent) -> Unit) -> Credential): Unit = synchronized(sessionLock) {
        if (!canStart()) return
        send(AuthEvent.Working)
        // Lazy, so the job is the current attempt before its first effect can run.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext().job
            try {
                val credential = obtain { event -> fromAttempt(self) { send(event) } }
                validate(credential)
                fromAttempt(self) {
                    vault.save(credential)
                    send(AuthEvent.Succeeded(credential))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fromAttempt(self) { send(AuthEvent.Failed(messageFor(e))) }
            }
        }
        attempt = job
        job.start()
    }

    /**
     * Runs [commit] only while [job] is the live attempt. Cancel and Log out cancel it under the
     * same lock, and a cancelled call can still return or throw into the attempt afterwards, so
     * this is the one check that keeps an old attempt out of the next one.
     */
    private inline fun fromAttempt(job: Job, commit: () -> Unit) = synchronized(sessionLock) {
        if (attempt === job && job.isActive) commit()
    }

    companion object {
        /** The CLI refreshes when the token has under 60 s left. */
        const val REFRESH_MARGIN_MILLIS = 60_000L

        fun messageFor(e: Exception): String = when (e) {
            is SignInException -> e.message ?: "Sign-in failed."
            is FactoryRestException -> when (e.status) {
                401, 403 -> "Factory did not accept that credential. Check the key and try again."
                else -> "Factory returned an error (HTTP ${e.status}). Try again in a moment."
            }
            is IOException -> "Could not reach Factory. Check your connection and try again."
            else -> "Sign-in failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}
