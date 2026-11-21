package dev.parthd.android.auth

import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.FactoryRestException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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

    /**
     * Tells [listener] whether someone is signed in at every sign-in, sign-out and expiry, before the call that
     * made the change returns. The default is for a source whose credential never changes, so it tells nothing.
     */
    fun onAccountChanged(listener: (signedIn: Boolean) -> Unit) {}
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
    private val debug: DebugLog = DebugLog.None,
    private val clock: () -> Long = System::currentTimeMillis,
) : CredentialSource {
    private val _state: MutableStateFlow<AuthState> = run {
        val restored = vault.load()
        if (restored == null) {
            debug.record(Category.Auth, "no saved session to restore")
        } else {
            registerSecrets(restored)
            debug.record(Category.Auth, "session restored", data = buildJsonObject {
                put("kind", kindOf(restored))
                if (restored is Credential.WorkOs) put("expiresAtMillis", restored.expiresAtMillis)
            })
        }
        MutableStateFlow(reduceAuth(AuthState.SignedOut, AuthEvent.Restored(restored)))
    }
    val state: StateFlow<AuthState> = _state.asStateFlow()

    private val _signOuts = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    /** Fires only on explicit [signOut], not on token expiry or cold start. */
    val signOuts: SharedFlow<Unit> = _signOuts.asSharedFlow()

    private var attempt: Job? = null
    private val refreshLock = Mutex()
    private val sessionLock = Any()

    // Guarded by [sessionLock].
    private val accountListeners = mutableListOf<(Boolean) -> Unit>()

    private fun send(event: AuthEvent) = _state.update { reduceAuth(it, event) }

    /** Also tells [listener] at once whether someone is signed in now. */
    override fun onAccountChanged(listener: (signedIn: Boolean) -> Unit) = synchronized(sessionLock) {
        accountListeners += listener
        notifyListener(listener, state.value is AuthState.SignedIn)
    }

    /** Must run under [sessionLock], so listeners hear changes in order and before the caller returns. */
    private fun sendAccountChange(event: AuthEvent) {
        val nextSignedIn = reduceAuth(state.value, event) is AuthState.SignedIn
        if (nextSignedIn) {
            send(event)
            accountListeners.toList().forEach { notifyListener(it, signedIn = true) }
        } else {
            // Clear listeners before auth.state exposes SignedOut or Error, so no observer sees old-account data after it.
            accountListeners.toList().forEach { notifyListener(it, signedIn = false) }
            send(event)
        }
    }

    /** Catches [Exception] so one failing listener cannot block later listeners or fail a committed auth change. [Error]s still propagate. */
    private fun notifyListener(listener: (Boolean) -> Unit, signedIn: Boolean) {
        try {
            listener(signedIn)
        } catch (e: Exception) {
            debug.record(Category.Auth, "account listener failed", data = buildJsonObject { put("signedIn", signedIn) }, error = e)
        }
    }

    /** Runs [commit] only while [credential] is still the signed-in one, so a refresh cannot outlive Log out. */
    private inline fun ifStillSignedIn(credential: Credential, commit: () -> Unit): Boolean = synchronized(sessionLock) {
        val same = state.value == AuthState.SignedIn(credential)
        if (same) commit()
        same
    }

    fun signInWithFactory() {
        debug.record(Category.Auth, "sign-in started", data = buildJsonObject { put("method", "factory") })
        start { emit ->
            val authorization = workOs.start()
            debug.addSecret(authorization.deviceCode)
            debug.record(Category.Auth, "device code issued", data = buildJsonObject { put("userCode", authorization.userCode) })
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
            debug.record(Category.Auth, "waiting for approval")
            val approved = workOs.awaitApproval(authorization) { emit(AuthEvent.IntervalChanged(it)) }
            emit(AuthEvent.Working)
            workOs.withOrganization(approved)
        }
    }

    fun signInWithApiKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return
        debug.addSecret(trimmed)
        debug.record(Category.Auth, "sign-in started", data = buildJsonObject { put("method", "api_key") })
        start { Credential.ApiKey(trimmed) }
    }

    fun cancel() = synchronized(sessionLock) {
        debug.record(Category.Auth, "sign-in cancelled")
        attempt?.cancel()
        send(AuthEvent.Cancelled)
    }

    fun signOut() = synchronized(sessionLock) {
        debug.record(Category.Auth, "logout")
        attempt?.cancel()
        // Cleared first and synchronously, so a process death after Log out cannot restore the session.
        vault.clear()
        sendAccountChange(AuthEvent.SignedOut)
        _signOuts.tryEmit(Unit)
    }

    override suspend fun freshCredential(forceRefresh: Boolean): Credential? = refreshLock.withLock {
        val current = (state.value as? AuthState.SignedIn)?.credential ?: return null
        if (current !is Credential.WorkOs) return current
        if (!forceRefresh && clock() < current.expiresAtMillis - REFRESH_MARGIN_MILLIS) return current
        debug.record(Category.Auth, "token refresh started", data = buildJsonObject { put("forced", forceRefresh) })
        try {
            val next = workOs.refresh(current.refreshToken)
            val kept = ifStillSignedIn(current) {
                registerSecrets(next)
                vault.save(next)
                send(AuthEvent.Refreshed(next))
            }
            debug.record(Category.Auth, if (kept) "token refreshed" else "token refresh dropped: session changed")
            if (kept) next else null
        } catch (e: RefreshRejectedException) {
            debug.record(Category.Auth, "token refresh rejected", data = buildJsonObject { put("status", e.status) })
            ifStillSignedIn(current) {
                vault.clear()
                sendAccountChange(AuthEvent.Expired("Your session expired. Sign in again."))
            }
            null
        } catch (e: IOException) {
            // Offline or a 5xx: keep the old token, the next call retries.
            debug.record(Category.Auth, "token refresh unreachable, keeping old token", error = e)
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
                    registerSecrets(credential)
                    vault.save(credential)
                    debug.record(Category.Auth, "sign-in succeeded", data = buildJsonObject { put("kind", kindOf(credential)) })
                    sendAccountChange(AuthEvent.Succeeded(credential))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fromAttempt(self) {
                    debug.record(Category.Auth, "sign-in failed", data = buildJsonObject { put("message", messageFor(e)) }, error = e)
                    send(AuthEvent.Failed(messageFor(e)))
                }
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

    /** Registers every secret a credential holds, so the journal can never store it. */
    private fun registerSecrets(credential: Credential) {
        when (credential) {
            is Credential.ApiKey -> debug.addSecret(credential.key)
            is Credential.WorkOs -> {
                debug.addSecret(credential.accessToken)
                debug.addSecret(credential.refreshToken)
            }
        }
    }

    private fun kindOf(credential: Credential): String = when (credential) {
        is Credential.ApiKey -> "api_key"
        is Credential.WorkOs -> "workos"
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
