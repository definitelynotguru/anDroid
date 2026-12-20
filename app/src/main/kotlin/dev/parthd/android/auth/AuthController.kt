package dev.parthd.android.auth

import dev.parthd.android.Fenced
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.FactoryRestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

/** Hands out a credential that is good to use right now, refreshing a WorkOS token near expiry. */
fun interface CredentialSource {
    suspend fun freshCredential(forceRefresh: Boolean): Credential?
}

interface AccountLifecycle {
    /**
     * Durably removes foreign persisted records and opens the session for [credential].
     * Calls [commitAuth] after storage is isolated and before constructing the session so auth
     * state is committed only on success, yet is already [AuthState.SignedIn] when session
     * coroutines start. Returns false without calling [commitAuth] if isolation fails.
     */
    fun onSignedIn(
        credential: Credential,
        credentials: CredentialSource,
        restored: Boolean = false,
        commitAuth: () -> Unit = {},
    ): Boolean = true.also { commitAuth() }

    fun onSignOut() {}

    fun onExpired() {}

    fun onRestoredSignedOut() {}

    object None : AccountLifecycle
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
    private val lifecycle: AccountLifecycle = AccountLifecycle.None,
) : CredentialSource {
    private val auth = Fenced<AuthState>(AuthState.SignedOut)
    val state: StateFlow<AuthState> = auth.state

    private var attempt: Job? = null
    private var activeTicket: Fenced.Ticket<AuthState>? = null
    private val refreshLock = Mutex()
    private val sessionLock = Any()

    init {
        synchronized(sessionLock) {
            val loaded = vault.load()
            val valid = if (loaded != null && loaded.accountId() == null) {
                debug.record(Category.Auth, "saved session missing account identity")
                vault.clear()
                null
            } else {
                loaded
            }
            if (valid != null) {
                val opened = try {
                    lifecycle.onSignedIn(valid, this, restored = true) {
                        registerSecrets(valid)
                        debug.record(Category.Auth, "session restored", data = buildJsonObject {
                            put("kind", kindOf(valid))
                            if (valid is Credential.WorkOs) put("expiresAtMillis", valid.expiresAtMillis)
                        })
                        activeTicket = auth.begin { reduceAuth(AuthState.SignedOut, AuthEvent.Restored(valid)) }
                    }
                } catch (e: Exception) {
                    debug.record(Category.Auth, "account lifecycle failed", data = buildJsonObject { put("step", "restored") }, error = e)
                    false
                }
                if (!opened && auth.value !is AuthState.SignedIn) {
                    debug.record(Category.Auth, "session restore refused: storage cleanup failed")
                }
            } else {
                debug.record(Category.Auth, "no saved session to restore")
                notifyLifecycle("restored_signed_out") { lifecycle.onRestoredSignedOut() }
            }
        }
    }

    /** Catches [Exception] so a lifecycle fault cannot fail a committed auth transition. [Error]s still propagate. */
    private inline fun notifyLifecycle(step: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            debug.record(Category.Auth, "account lifecycle failed", data = buildJsonObject { put("step", step) }, error = e)
        }
    }

    private fun expireSession(ticket: Fenced.Ticket<AuthState>) = synchronized(sessionLock) {
        if (ticket.isCurrent) {
            notifyLifecycle("expired") { lifecycle.onExpired() }
            activeTicket = null
            vault.clear()
            auth.invalidate { reduceAuth(it, AuthEvent.Expired("Your session expired. Sign in again.")) }
        }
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
            val approvedId = approved.accountId() ?: throw SignInException(MISSING_ACCOUNT_IDENTITY)
            emit(AuthEvent.Working)
            val scoped = workOs.withOrganization(approved)
            if (scoped.accountId() != approvedId) throw SignInException(MISSING_ACCOUNT_IDENTITY)
            scoped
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
        if (auth.invalidateIf({ it !is AuthState.SignedIn }) { reduceAuth(it, AuthEvent.Cancelled) }) {
            activeTicket = null
        }
    }

    fun signOut() = synchronized(sessionLock) {
        debug.record(Category.Auth, "logout")
        notifyLifecycle("sign_out") { lifecycle.onSignOut() }
        attempt?.cancel()
        activeTicket = null
        // Cleared synchronously before SignedOut is published, so a process death after Log out cannot restore the session.
        vault.clear()
        auth.invalidate { reduceAuth(it, AuthEvent.SignedOut) }
    }

    override suspend fun freshCredential(forceRefresh: Boolean): Credential? = refreshLock.withLock {
        val (current, ticket) = synchronized(sessionLock) {
            ((auth.value as? AuthState.SignedIn)?.credential) to activeTicket
        }
        if (current == null || ticket == null) return null
        if (current !is Credential.WorkOs) return current
        if (!forceRefresh && clock() < current.expiresAtMillis - REFRESH_MARGIN_MILLIS) return current
        debug.record(Category.Auth, "token refresh started", data = buildJsonObject { put("forced", forceRefresh) })
        try {
            val next = workOs.refresh(current.refreshToken)
            val nextId = next.accountId()
            if (nextId == null || nextId != current.accountId()) {
                debug.record(
                    Category.Auth,
                    "token refresh rejected",
                    data = buildJsonObject { put("reason", if (nextId == null) "missing_sub" else "sub_mismatch") },
                )
                expireSession(ticket)
                return null
            }
            val kept = synchronized(sessionLock) {
                ticket.commit {
                    registerSecrets(next)
                    vault.save(next)
                    reduceAuth(it, AuthEvent.Refreshed(next))
                }
            }
            debug.record(Category.Auth, if (kept) "token refreshed" else "token refresh dropped: session changed")
            if (kept) next else null
        } catch (e: RefreshRejectedException) {
            debug.record(Category.Auth, "token refresh rejected", data = buildJsonObject { put("status", e.status) })
            expireSession(ticket)
            null
        } catch (e: IOException) {
            // Offline or a 5xx: keep the old token, the next call retries.
            debug.record(Category.Auth, "token refresh unreachable, keeping old token", error = e)
            current
        }
    }

    private fun canStart(state: AuthState) = state == AuthState.SignedOut || state is AuthState.Error

    /** Starts a sign-in whose every effect is gated by its ticket, including the [emit] handed to [obtain]. */
    private fun start(obtain: suspend (emit: (AuthEvent) -> Unit) -> Credential): Unit = synchronized(sessionLock) {
        val ticket = auth.beginIf(::canStart) { reduceAuth(it, AuthEvent.Working) } ?: return
        activeTicket = ticket
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val credential = obtain { event -> fromAttempt(ticket) { ticket.commit { reduceAuth(it, event) } } }
                if (credential.accountId() == null) throw SignInException(MISSING_ACCOUNT_IDENTITY)
                validate(credential)
                fromAttempt(ticket) {
                    val opened = try {
                        lifecycle.onSignedIn(credential, this@AuthController, restored = false) {
                            registerSecrets(credential)
                            vault.save(credential)
                            debug.record(Category.Auth, "sign-in succeeded", data = buildJsonObject { put("kind", kindOf(credential)) })
                            ticket.commit { reduceAuth(it, AuthEvent.Succeeded(credential)) }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        debug.record(Category.Auth, "account lifecycle failed", data = buildJsonObject { put("step", "signed_in") }, error = e)
                        auth.value is AuthState.SignedIn
                    }
                    if (!opened && auth.value !is AuthState.SignedIn) {
                        debug.record(Category.Auth, "sign-in failed", data = buildJsonObject { put("message", STORAGE_CLEANUP_FAILED) })
                        ticket.commit { reduceAuth(it, AuthEvent.Failed(STORAGE_CLEANUP_FAILED)) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fromAttempt(ticket) {
                    debug.record(Category.Auth, "sign-in failed", data = buildJsonObject { put("message", messageFor(e)) }, error = e)
                    ticket.commit { reduceAuth(it, AuthEvent.Failed(messageFor(e))) }
                }
            }
        }
        attempt = job
        job.start()
    }

    private inline fun fromAttempt(ticket: Fenced.Ticket<AuthState>, commit: () -> Unit) = synchronized(sessionLock) {
        if (ticket.isCurrent) commit()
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
        private const val MISSING_ACCOUNT_IDENTITY = "Factory sign-in returned a token without a user identity."
        private const val STORAGE_CLEANUP_FAILED = "Could not clear previous account data on this phone. Try again."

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
