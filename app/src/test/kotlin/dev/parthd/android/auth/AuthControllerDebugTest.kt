package dev.parthd.android.auth

import dev.parthd.android.debug.Category
import dev.parthd.android.debug.RecordingDebugLog
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The auth instrumentation, separate from the behavior tests in AuthControllerTest. */
class AuthControllerDebugTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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

    private class Vault(var saved: Credential? = null) : CredentialVault {
        override fun save(credential: Credential) {
            saved = credential
        }

        override fun load() = saved

        override fun clear() {
            saved = null
        }
    }

    private fun controller(vault: CredentialVault, debug: RecordingDebugLog) = AuthController(
        vault = vault,
        workOs = WorkOsAuth(client, workOsBaseUrl = "$base/user_management", factoryBaseUrl = base),
        validate = { FactoryRest(it.bearer, client, base).listComputers() },
        scope = scope,
        debug = debug,
    )

    @Test
    fun anApiKeySignInIsJournaledAndTheKeyRegisteredAsASecret() = runBlocking {
        val debug = RecordingDebugLog()
        val auth = controller(Vault(), debug)
        server.enqueue(MockResponse.Builder().code(200).body("""{"computers":[]}""").addHeader("Content-Type", "application/json").build())

        auth.signInWithApiKey("good-key-123456")
        withTimeout(10_000) { auth.state.first { it is AuthState.SignedIn } }

        val started = debug.entries.single { it.message == "sign-in started" }
        assertEquals(Category.Auth, started.category)
        assertEquals("api_key", started.data?.get("method")?.jsonPrimitive?.content)
        val succeeded = debug.entries.single { it.message == "sign-in succeeded" }
        assertEquals("api_key", succeeded.data?.get("kind")?.jsonPrimitive?.content)
        assertTrue(debug.secrets.contains("good-key-123456"))
        // The key itself never appears in a message.
        assertTrue(debug.entries.none { it.message.contains("good-key-123456") })
    }

    private fun jwt(payload: String, sig: String) =
        "h.${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())}.$sig"

    @Test
    fun aRestoredSessionIsJournaledWithItsKindAndItsSecretsRegistered() {
        val debug = RecordingDebugLog()
        val access = jwt("""{"sub":"user_1","exp":1790003600}""", "access-token-123456")
        val credential = Credential.WorkOs(access, "refresh-token-123456", 1_790_003_600_000)
        controller(Vault(credential), debug)

        val restored = debug.entries.single { it.message == "session restored" }
        assertEquals("workos", restored.data?.get("kind")?.jsonPrimitive?.content)
        assertTrue(debug.secrets.contains(access))
        assertTrue(debug.secrets.contains("refresh-token-123456"))
    }

    @Test
    fun aForcedRefreshIsJournaledWithItsOutcome() = runBlocking {
        val debug = RecordingDebugLog()
        val access = jwt("""{"sub":"user_1","exp":1790003600}""", "access-token-123456")
        val freshAccess = jwt("""{"sub":"user_1","exp":1790007200}""", "fresh-access-123456")
        val credential = Credential.WorkOs(access, "refresh-token-123456", 1_790_003_600_000)
        val auth = controller(Vault(credential), debug)
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(
                """{"access_token":"$freshAccess","refresh_token":"fresh-refresh-123456","expires_in":3600}""",
            ).build(),
        )

        val refreshed = auth.freshCredential(forceRefresh = true)

        assertTrue(refreshed is Credential.WorkOs)
        assertTrue(debug.messages(Category.Auth).contains("token refresh started"))
        assertTrue(debug.messages(Category.Auth).contains("token refreshed"))
        assertTrue(debug.secrets.contains(freshAccess))
        assertTrue(debug.secrets.contains("fresh-refresh-123456"))
    }
}
