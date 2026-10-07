package dev.parthd.android.auth

import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.Base64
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

    private fun controller(vault: CredentialVault) = AuthController(
        vault = vault,
        workOs = WorkOsAuth(client, workOsBaseUrl = "$base/user_management", factoryBaseUrl = base, clock = { now }),
        validate = { FactoryRest(it.bearer, client, base).listComputers() },
        scope = scope,
        clock = { now },
    )

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())
    }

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
    fun aSavedCredentialRestoresSignedIn() {
        val auth = controller(MemoryVault(Credential.ApiKey("saved-key")))
        assertEquals(AuthState.SignedIn(Credential.ApiKey("saved-key")), auth.state.value)
    }

    @Test
    fun anExpiringWorkOsTokenIsRefreshedAndSaved() = runBlocking {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val next = "h.${encoder.encodeToString("""{"exp":1790007200}""".toByteArray())}.s"
        val vault = MemoryVault(Credential.WorkOs("old-access", "old-refresh", now + 30_000))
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
        val old = Credential.WorkOs("old-access", "old-refresh", now - 1)
        val vault = MemoryVault(old)
        val auth = controller(vault)
        val statesAtClear = mutableListOf<AuthState>()
        vault.onClear = { statesAtClear += auth.state.value }
        enqueue(400, """{"error":"invalid_grant"}""")

        assertNull(auth.freshCredential(forceRefresh = false))
        assertEquals(AuthState.Error("Your session expired. Sign in again."), auth.state.value)
        assertNull(vault.saved)
        assertEquals(listOf<AuthState>(AuthState.SignedIn(old)), statesAtClear)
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
