package dev.parthd.android.auth

import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.debug.RecordingDebugLog
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private class MemoryVault(var saved: Credential? = null) : CredentialVault {
    var onClear: () -> Unit = {}

    override fun save(credential: Credential) {
        saved = credential
    }

    override fun load() = saved

    override fun clear() {
        onClear()
        saved = null
    }
}

class AuthControllerTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var now = 1_790_000_000_000L
    private lateinit var base: String

    @Before
    fun setUp() {
        server.start()
        base = server.url("/").toString().removeSuffix("/")
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun controller(
        vault: CredentialVault,
        sleep: suspend (Long) -> Unit = {},
        debug: DebugLog = DebugLog.None,
        validate: suspend (Credential) -> Unit = { FactoryRest(it.bearer, client, base).listComputers() },
        lifecycle: AccountLifecycle = AccountLifecycle.None,
    ) = AuthController(
        vault = vault,
        workOs = WorkOsAuth(client, workOsBaseUrl = "$base/user_management", factoryBaseUrl = base, clock = { now }, sleep = sleep),
        validate = validate,
        scope = scope,
        debug = debug,
        clock = { now },
        lifecycle = lifecycle,
    )

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())
    }

    private fun jwt(payload: String) = "h.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())}.s"

    private fun take(): RecordedRequest = server.takeRequest(10, TimeUnit.SECONDS) ?: throw AssertionError("no request within 10 s")

    private val deviceAuthorization =
        """{"device_code":"device-code-1","user_code":"MZLW-FPLC","verification_uri":"https://auth.factory.ai/device",""" +
            """"verification_uri_complete":"https://auth.factory.ai/device?user_code=MZLW-FPLC","expires_in":300,"interval":5}"""

    private suspend fun AuthController.settle(): AuthState = withTimeout(10_000) {
        state.first { it is AuthState.SignedIn || it is AuthState.Error }
    }

    @Test
    fun aRejectedApiKeyShowsAReadableErrorAndSavesNothing() = runBlocking {
        val vault = MemoryVault()
        val auth = controller(vault)
        enqueue(401, """{"detail":"Invalid API key"}""")

        auth.signInWithApiKey("  wrong-key  ")

        assertEquals(AuthState.Error("Factory did not accept that credential. Check the key and try again."), auth.settle())
        assertNull(vault.saved)
        assertEquals("Bearer wrong-key", server.takeRequest(10, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun aWorkingApiKeyIsValidatedThenSaved() = runBlocking {
        val vault = MemoryVault()
        val auth = controller(vault)
        enqueue(200, """{"computers":[]}""")

        auth.signInWithApiKey("good-key")

        assertEquals(AuthState.SignedIn(Credential.ApiKey("good-key")), auth.settle())
        assertEquals(Credential.ApiKey("good-key"), vault.saved)
        assertEquals("/api/v0/computers", server.takeRequest(10, TimeUnit.SECONDS)!!.target)
    }

    @Test
    fun theDeviceCodeSignInShowsTheCodeThenSignsInWithTheOrgToken() = runBlocking {
        val vault = MemoryVault()
        val codeSeen = CompletableDeferred<Unit>()
        val auth = controller(vault, sleep = { codeSeen.await() })
        val bare = jwt("""{"sub":"user_1","exp":1790000000}""")
        val scoped = jwt("""{"sub":"user_1","org_id":"org_A","exp":1790003600}""")
        enqueue(200, deviceAuthorization)
        enqueue(400, """{"error":"authorization_pending"}""")
        enqueue(200, """{"access_token":"$bare","refresh_token":"refresh-bare"}""")
        enqueue(200, """{"workosOrgIds":["org_A"]}""")
        enqueue(200, """{"access_token":"$scoped","refresh_token":"refresh-scoped"}""")
        enqueue(200, """{"computers":[]}""")

        auth.signInWithFactory()

        val code = withTimeout(10_000) { auth.state.first { it is AuthState.DeviceCode } }
        assertEquals(
            AuthState.DeviceCode("MZLW-FPLC", "https://auth.factory.ai/device?user_code=MZLW-FPLC", 1_790_000_300_000, 5),
            code,
        )
        codeSeen.complete(Unit)
        val expected = Credential.WorkOs(scoped, "refresh-scoped", 1_790_003_600_000)
        assertEquals(AuthState.SignedIn(expected), auth.settle())
        assertEquals(expected, vault.saved)
        val requests = List(6) { take() }
        assertEquals(
            listOf(
                "/user_management/authorize/device",
                "/user_management/authenticate",
                "/user_management/authenticate",
                "/api/cli/org",
                "/user_management/authenticate",
                "/api/v0/computers",
            ),
            requests.map { it.target },
        )
        assertEquals("Bearer $bare", requests[3].headers["Authorization"])
        assertEquals(
            "grant_type=refresh_token&refresh_token=refresh-bare&client_id=client_01HNM792M5G5G1A2THWPXKFMXB&organization_id=org_A",
            requests[4].body!!.utf8(),
        )
        assertEquals("Bearer $scoped", requests[5].headers["Authorization"])
    }

    @Test
    fun cancellingTheDeviceCodeStopsPollingBeforeALateApproval() = runBlocking {
        val vault = MemoryVault()
        val sleeping = CompletableDeferred<Unit>()
        val resumePolling = CompletableDeferred<Unit>()
        val auth = controller(vault, sleep = {
            sleeping.complete(Unit)
            resumePolling.await()
        })
        val scoped = jwt("""{"sub":"user_1","org_id":"org_A","exp":1790003600}""")
        enqueue(200, deviceAuthorization)
        enqueue(400, """{"error":"authorization_pending"}""")
        enqueue(200, """{"access_token":"$scoped","refresh_token":"refresh-scoped"}""")
        enqueue(200, """{"computers":[]}""")

        auth.signInWithFactory()
        withTimeout(10_000) { sleeping.await() }
        assertEquals(
            AuthState.DeviceCode("MZLW-FPLC", "https://auth.factory.ai/device?user_code=MZLW-FPLC", 1_790_000_300_000, 5),
            auth.state.value,
        )
        auth.cancel()
        resumePolling.complete(Unit)
        withTimeout(10_000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } }

        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.saved)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun cancellingWhileValidationFinishesDoesNotSaveTheDeviceCodeCredential() = runBlocking {
        val vault = MemoryVault()
        val validating = CompletableDeferred<Unit>()
        val finishValidation = CompletableDeferred<Unit>()
        val auth = controller(vault, validate = {
            // A response already being read can finish without another cancellable suspension.
            withContext(NonCancellable) {
                validating.complete(Unit)
                finishValidation.await()
            }
        })
        val scoped = jwt("""{"sub":"user_1","org_id":"org_A","exp":1790003600}""")
        enqueue(200, deviceAuthorization)
        enqueue(200, """{"access_token":"$scoped","refresh_token":"refresh-scoped"}""")

        auth.signInWithFactory()
        withTimeout(10_000) { validating.await() }
        assertEquals(AuthState.SigningIn, auth.state.value)
        auth.cancel()
        finishValidation.complete(Unit)
        withTimeout(10_000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } }

        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.saved)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aDeviceCodeTokenThatFactoryRejectsShowsAnErrorAndSavesNothing() = runBlocking {
        val vault = MemoryVault()
        val auth = controller(vault)
        val scoped = jwt("""{"sub":"user_1","org_id":"org_A","exp":1790003600}""")
        enqueue(200, deviceAuthorization)
        enqueue(200, """{"access_token":"$scoped","refresh_token":"refresh-scoped"}""")
        enqueue(401, """{"detail":"Unauthorized"}""")

        auth.signInWithFactory()

        assertEquals(AuthState.Error("Factory did not accept that credential. Check the key and try again."), auth.settle())
        assertNull(vault.saved)
        val requests = List(3) { take() }
        assertEquals("/api/v0/computers", requests[2].target)
        assertEquals("Bearer $scoped", requests[2].headers["Authorization"])
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aSavedCredentialRestoresSignedIn() {
        val auth = controller(MemoryVault(Credential.ApiKey("saved-key")))
        assertEquals(AuthState.SignedIn(Credential.ApiKey("saved-key")), auth.state.value)
    }

    @Test
    fun anExpiringWorkOsTokenIsRefreshedAndSaved() = runBlocking {
        val oldAccess = jwt("""{"sub":"user_1","exp":1790000030}""")
        val next = jwt("""{"sub":"user_1","exp":1790007200}""")
        val old = Credential.WorkOs(oldAccess, "old-refresh", now + 30_000)
        val vault = MemoryVault(old)
        val auth = controller(vault)
        enqueue(200, """{"access_token":"$next","refresh_token":"new-refresh"}""")

        val fresh = auth.freshCredential(forceRefresh = false)

        val expected = Credential.WorkOs(next, "new-refresh", 1_790_007_200_000)
        assertEquals(expected, fresh)
        assertEquals(expected, vault.saved)
        assertEquals(AuthState.SignedIn(expected), auth.state.value)
    }

    @Test
    fun aRevokedRefreshTokenSignsOutWithAMessage() = runBlocking {
        for (status in listOf(400, 401)) {
            val old = Credential.WorkOs(jwt("""{"sub":"user_1","exp":1789999999}"""), "old-refresh", now - 1)
            val vault = MemoryVault(old)
            val auth = controller(vault)
            val statesAtClear = mutableListOf<AuthState>()
            vault.onClear = { statesAtClear += auth.state.value }
            enqueue(status, """{"error":"invalid_grant"}""")

            assertNull("HTTP $status", auth.freshCredential(forceRefresh = false))
            assertEquals("HTTP $status", AuthState.Error("Your session expired. Sign in again."), auth.state.value)
            assertNull("HTTP $status", vault.saved)
            assertEquals("HTTP $status", listOf<AuthState>(AuthState.SignedIn(old)), statesAtClear)
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aRefreshThatFailsForNowKeepsTheSession() = runBlocking {
        val old = Credential.WorkOs(jwt("""{"sub":"user_1","exp":1790000030}"""), "old-refresh", now + 30_000)
        val vault = MemoryVault(old)
        val auth = controller(vault)
        enqueue(429, """{"error":"rate_limited"}""")
        enqueue(500, """{"error":"server_error"}""")
        // OkHttp may retry a dropped connection once on its own, so every retry finds a drop too.
        repeat(3) { server.enqueue(MockResponse.Builder().onRequestStart(SocketEffect.CloseSocket()).build()) }

        for (failure in listOf("HTTP 429", "HTTP 500", "dropped connection")) {
            assertEquals(failure, old, auth.freshCredential(forceRefresh = false))
            assertEquals(failure, old, vault.saved)
            assertEquals(failure, AuthState.SignedIn(old), auth.state.value)
        }
        assertEquals("grant_type=refresh_token&refresh_token=old-refresh&client_id=client_01HNM792M5G5G1A2THWPXKFMXB", take().body!!.utf8())
        assertEquals("/user_management/authenticate", take().target)
    }

    private suspend fun joinAttempts() = withTimeout(10_000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } }

    @Test
    fun startingAnotherSignInWhileOneIsCheckingDoesNothing() = runBlocking {
        val vault = MemoryVault()
        val validating = CompletableDeferred<Unit>()
        val finishValidation = CompletableDeferred<Unit>()
        val validated = Collections.synchronizedList(mutableListOf<Credential>())
        val auth = controller(vault, validate = {
            validated += it
            validating.complete(Unit)
            finishValidation.await()
        })

        auth.signInWithApiKey("first-key")
        withTimeout(10_000) { validating.await() }
        auth.signInWithApiKey("second-key")
        auth.signInWithFactory()
        assertEquals(AuthState.SigningIn, auth.state.value)
        assertNull(vault.saved)
        finishValidation.complete(Unit)

        assertEquals(AuthState.SignedIn(Credential.ApiKey("first-key")), auth.settle())
        joinAttempts()
        assertEquals(Credential.ApiKey("first-key"), vault.saved)
        assertEquals(listOf<Credential>(Credential.ApiKey("first-key")), validated)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aCancelledSignInThatFailsLateLeavesTheNextOneAlone() = runBlocking {
        val vault = MemoryVault()
        val firstValidating = CompletableDeferred<Unit>()
        val failFirst = CompletableDeferred<Unit>()
        val firstFailed = CompletableDeferred<Unit>()
        val finishSecond = CompletableDeferred<Unit>()
        val auth = controller(vault, validate = { credential ->
            if (credential == Credential.ApiKey("first-key")) {
                // A response body already being read fails with IOException, not CancellationException.
                withContext(NonCancellable) {
                    firstValidating.complete(Unit)
                    failFirst.await()
                }
                firstFailed.complete(Unit)
                throw IOException("canceled")
            }
            finishSecond.await()
        })

        auth.signInWithApiKey("first-key")
        withTimeout(10_000) { firstValidating.await() }
        auth.cancel()
        auth.signInWithApiKey("second-key")
        assertEquals(AuthState.SigningIn, auth.state.value)
        failFirst.complete(Unit)
        withTimeout(10_000) { firstFailed.await() }
        delay(200)
        assertEquals(AuthState.SigningIn, auth.state.value)
        finishSecond.complete(Unit)

        assertEquals(AuthState.SignedIn(Credential.ApiKey("second-key")), auth.settle())
        joinAttempts()
        assertEquals(Credential.ApiKey("second-key"), vault.saved)
    }

    @Test
    fun startingAnotherSignInWhileTheCodeIsShowingDoesNothing() = runBlocking {
        val vault = MemoryVault()
        val sleeping = CompletableDeferred<Unit>()
        val resumePolling = CompletableDeferred<Unit>()
        val validated = Collections.synchronizedList(mutableListOf<Credential>())
        val auth = controller(
            vault,
            sleep = {
                sleeping.complete(Unit)
                resumePolling.await()
            },
            validate = { validated += it },
        )
        val scoped = jwt("""{"sub":"user_1","org_id":"org_A","exp":1790003600}""")
        enqueue(200, deviceAuthorization)
        enqueue(400, """{"error":"authorization_pending"}""")
        enqueue(200, """{"access_token":"$scoped","refresh_token":"refresh-scoped"}""")

        auth.signInWithFactory()
        withTimeout(10_000) { sleeping.await() }
        val code = AuthState.DeviceCode("MZLW-FPLC", "https://auth.factory.ai/device?user_code=MZLW-FPLC", 1_790_000_300_000, 5)
        assertEquals(code, auth.state.value)
        auth.signInWithApiKey("other-key")
        auth.signInWithFactory()
        assertEquals(code, auth.state.value)
        assertNull(vault.saved)
        assertEquals(2, server.requestCount)
        resumePolling.complete(Unit)

        val expected = Credential.WorkOs(scoped, "refresh-scoped", 1_790_003_600_000)
        assertEquals(AuthState.SignedIn(expected), auth.settle())
        joinAttempts()
        assertEquals(expected, vault.saved)
        assertEquals(listOf<Credential>(expected), validated)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun forcingARefreshRenewsATokenThatIsStillGood() = runBlocking {
        val cached = Credential.WorkOs(jwt("""{"sub":"user_1","exp":1790000600}"""), "old-refresh", now + 600_000)
        val vault = MemoryVault(cached)
        val auth = controller(vault)
        val next = jwt("""{"sub":"user_1","exp":1790007200}""")

        assertEquals(cached, auth.freshCredential(forceRefresh = false))
        assertEquals(0, server.requestCount)

        enqueue(200, """{"access_token":"$next","refresh_token":"new-refresh"}""")
        val expected = Credential.WorkOs(next, "new-refresh", 1_790_007_200_000)
        assertEquals(expected, auth.freshCredential(forceRefresh = true))
        assertEquals(expected, vault.saved)
        assertEquals(AuthState.SignedIn(expected), auth.state.value)
        assertEquals("grant_type=refresh_token&refresh_token=old-refresh&client_id=client_01HNM792M5G5G1A2THWPXKFMXB", take().body!!.utf8())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aFailedDeviceCodeRequestShowsAnErrorAndDoesNotPoll() = runBlocking {
        val vault = MemoryVault()
        val auth = controller(vault)
        enqueue(500, """{"error":"server_error"}""")

        auth.signInWithFactory()

        assertEquals(AuthState.Error("Factory sign-in is unavailable right now (HTTP 500)."), auth.settle())
        joinAttempts()
        assertNull(vault.saved)
        assertEquals("/user_management/authorize/device", take().target)
        assertEquals(1, server.requestCount)
    }

    /** Answers every request with [code] and [body], but holds each one until [release]. */
    private inner class HeldReply(code: Int, body: String) {
        val arrived = CompletableDeferred<Unit>()
        private val gate = CountDownLatch(1)

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.complete(Unit)
                    gate.await(10, TimeUnit.SECONDS)
                    return MockResponse.Builder().code(code).body(body).build()
                }
            }
        }

        fun release() = gate.countDown()
    }

    @Test
    fun loggingOutDuringARefreshDropsTheRefreshedToken() = runBlocking {
        val oldAccess = jwt("""{"sub":"user_1","exp":1790000600}""")
        val next = jwt("""{"sub":"user_1","exp":1790007200}""")
        val vault = MemoryVault(Credential.WorkOs(oldAccess, "old-refresh", now + 600_000))
        val auth = controller(vault)
        val reply = HeldReply(200, """{"access_token":"$next","refresh_token":"new-refresh"}""")

        val fresh = scope.async { auth.freshCredential(forceRefresh = true) }
        withTimeout(10_000) { reply.arrived.await() }
        auth.signOut()
        reply.release()

        val returned = withTimeout(10_000) { fresh.await() }
        assertNull(vault.load())
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(returned)
    }

    @Test
    fun aRefreshThatEndsAfterSigningInAgainLeavesTheNewSessionAlone() = runBlocking {
        val oldAccess = jwt("""{"sub":"user_1","exp":1790000600}""")
        val next = jwt("""{"sub":"user_1","exp":1790007200}""")
        val replies = listOf(
            401 to """{"error":"invalid_grant"}""",
            200 to """{"access_token":"$next","refresh_token":"new-refresh"}""",
        )
        for ((status, body) in replies) {
            val vault = MemoryVault(Credential.WorkOs(oldAccess, "old-refresh", now + 600_000))
            val auth = controller(vault, validate = {})
            val reply = HeldReply(status, body)

            val fresh = scope.async { auth.freshCredential(forceRefresh = true) }
            withTimeout(10_000) { reply.arrived.await() }
            auth.signOut()
            auth.signInWithApiKey("other-key")
            assertEquals("HTTP $status", AuthState.SignedIn(Credential.ApiKey("other-key")), auth.settle())
            reply.release()

            val returned = withTimeout(10_000) { fresh.await() }
            assertEquals("HTTP $status", Credential.ApiKey("other-key"), vault.load())
            assertEquals("HTTP $status", AuthState.SignedIn(Credential.ApiKey("other-key")), auth.state.value)
            assertNull("HTTP $status", returned)
        }
    }

    @Test
    fun everyChangeOfAccountReachesAListenerBeforeTheCallReturnsAndARefreshDoesNot() = runBlocking {
        val heard = Collections.synchronizedList(mutableListOf<String>())
        val lifecycle = object : AccountLifecycle {
            override fun onSignedIn(credential: Credential, credentials: CredentialSource, restored: Boolean, commitAuth: () -> Unit): Boolean {
                commitAuth()
                heard += "in"
                return true
            }

            override fun onExpired() {
                heard += "expired"
            }

            override fun onSignOut() {
                heard += "out"
            }
        }
        val oldAccess = jwt("""{"sub":"user_1","exp":1790000030}""")
        val auth = controller(MemoryVault(Credential.WorkOs(oldAccess, "old-refresh", now + 30_000)), lifecycle = lifecycle)

        enqueue(200, """{"access_token":"${jwt("""{"sub":"user_1","exp":1790007200}""")}","refresh_token":"new-refresh"}""")
        auth.freshCredential(forceRefresh = false)
        assertEquals("a refresh keeps the account", listOf("in"), heard)

        now = 1_790_007_200_000
        enqueue(401, """{"error":"invalid_grant"}""")
        auth.freshCredential(forceRefresh = false)
        assertEquals("an expiry", listOf("in", "expired"), heard)

        enqueue(200, """{"computers":[]}""")
        auth.signInWithApiKey("next-key")
        joinAttempts()
        assertEquals("a sign-in", listOf("in", "expired", "in"), heard)

        auth.signOut()
        assertEquals("a sign-out", listOf("in", "expired", "in", "out"), heard)
    }

    @Test
    fun aThrowingAccountListenerStillNotifiesLaterListenersAndNeverFailsACommittedSignIn() = runBlocking {
        val debug = RecordingDebugLog()
        var armed = false
        val lifecycle = object : AccountLifecycle {
            override fun onSignedIn(credential: Credential, credentials: CredentialSource, restored: Boolean, commitAuth: () -> Unit): Boolean {
                commitAuth()
                if (armed) throw IllegalStateException("lifecycle boom")
                return true
            }

            override fun onExpired() {
                if (armed) throw IllegalStateException("lifecycle boom")
            }

            override fun onSignOut() {
                if (armed) throw IllegalStateException("lifecycle boom")
            }
        }
        val oldAccess = jwt("""{"sub":"user_1","exp":1790000030}""")
        val auth = controller(MemoryVault(Credential.WorkOs(oldAccess, "old-refresh", now + 30_000)), debug = debug, lifecycle = lifecycle)
        armed = true

        now = 1_790_007_200_000
        enqueue(401, """{"error":"invalid_grant"}""")
        auth.freshCredential(forceRefresh = false)
        assertEquals(AuthState.Error("Your session expired. Sign in again."), auth.state.value)

        enqueue(200, """{"computers":[]}""")
        auth.signInWithApiKey("next-key")
        joinAttempts()
        assertEquals(AuthState.SignedIn(Credential.ApiKey("next-key")), auth.state.value)
        assertFalse("a failing lifecycle must not log sign-in failed", "sign-in failed" in debug.messages(Category.Auth))

        auth.signOut()
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertEquals(3, debug.messages(Category.Auth).count { it == "account lifecycle failed" })
    }

    @Test
    fun workOsTokenWithoutSubIsRejectedAtSignInAndAtRefresh() = runBlocking {
        // Part 1: sign-in with token missing sub (even when email is present) is rejected.
        val noSubEmailJwt = jwt("""{"email":"alice@example.com","org_id":"org_A","exp":1790003600}""")
        val signInVault = MemoryVault()
        val signInAuth = controller(signInVault, validate = {})
        enqueue(200, deviceAuthorization)
        enqueue(200, """{"access_token":"$noSubEmailJwt","refresh_token":"refresh-no-sub"}""")

        signInAuth.signInWithFactory()
        val signInOutcome = signInAuth.settle()
        assertTrue("WorkOS sign-in without sub must fail with Error, got $signInOutcome", signInOutcome is AuthState.Error)
        assertNull("vault must stay empty when sign-in token lacks sub", signInVault.saved)

        // Part 2: refresh returning token missing sub (even when email is present) expires the session.
        val validJwt = jwt("""{"sub":"user_1","exp":1790000030}""")
        val refreshVault = MemoryVault(Credential.WorkOs(validJwt, "refresh-1", now + 30_000))
        var expiredCount = 0
        val refreshAuth = controller(
            refreshVault,
            lifecycle = object : AccountLifecycle {
                override fun onExpired() {
                    expiredCount++
                }
            },
        )
        enqueue(200, """{"access_token":"$noSubEmailJwt","refresh_token":"refresh-2"}""")

        assertNull("refresh returning token without sub must return null", refreshAuth.freshCredential(forceRefresh = false))
        assertEquals(AuthState.Error("Your session expired. Sign in again."), refreshAuth.state.value)
        assertNull("vault must be cleared when refresh token lacks sub", refreshVault.saved)
        assertEquals("lifecycle.onExpired must run when refresh token lacks sub", 1, expiredCount)
    }

    @Test
    fun logOutClearsTheVaultBeforeShowingSignedOut() {
        val vault = MemoryVault(Credential.ApiKey("saved-key"))
        val auth = controller(vault)
        val statesAtClear = mutableListOf<AuthState>()
        vault.onClear = { statesAtClear += auth.state.value }

        auth.signOut()

        assertEquals(listOf<AuthState>(AuthState.SignedIn(Credential.ApiKey("saved-key"))), statesAtClear)
        assertNull(vault.saved)
        assertEquals(AuthState.SignedOut, auth.state.value)
    }
}

class AuthReducerTest {
    private val code = AuthState.DeviceCode("MZLW-FPLC", "https://auth.factory.ai/device?user_code=MZLW-FPLC", 2_000, 5)

    @Test
    fun theDeviceFlowWalksThroughEveryState() {
        var state: AuthState = AuthState.SignedOut
        state = reduceAuth(state, AuthEvent.Working)
        assertEquals(AuthState.SigningIn, state)
        state = reduceAuth(state, AuthEvent.DeviceCodeIssued(code))
        assertEquals(code, state)
        state = reduceAuth(state, AuthEvent.IntervalChanged(10))
        assertEquals(code.copy(intervalSeconds = 10), state)
        state = reduceAuth(state, AuthEvent.Working)
        assertEquals(AuthState.SigningIn, state)
        state = reduceAuth(state, AuthEvent.Succeeded(Credential.WorkOs("a", "r", 3)))
        assertEquals(AuthState.SignedIn(Credential.WorkOs("a", "r", 3)), state)
        assertEquals(AuthState.SignedOut, reduceAuth(state, AuthEvent.SignedOut))
    }

    @Test
    fun aLateResultAfterCancelIsIgnored() {
        val cancelled = reduceAuth(code, AuthEvent.Cancelled)
        assertEquals(AuthState.SignedOut, cancelled)
        assertEquals(AuthState.SignedOut, reduceAuth(cancelled, AuthEvent.Succeeded(Credential.ApiKey("k"))))
        assertEquals(AuthState.SignedOut, reduceAuth(cancelled, AuthEvent.DeviceCodeIssued(code)))
        assertEquals(AuthState.SignedOut, reduceAuth(cancelled, AuthEvent.Failed("late")))
    }

    @Test
    fun anErrorCanBeRetriedOrDismissed() {
        val error = reduceAuth(AuthState.SigningIn, AuthEvent.Failed("Could not reach Factory."))
        assertEquals(AuthState.Error("Could not reach Factory."), error)
        assertEquals(AuthState.SigningIn, reduceAuth(error, AuthEvent.Working))
        assertEquals(AuthState.SignedOut, reduceAuth(error, AuthEvent.Cancelled))
    }
}
