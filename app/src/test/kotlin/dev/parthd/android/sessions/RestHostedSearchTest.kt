package dev.parthd.android.sessions

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.protocol.SessionHost
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class RestHostedSearchTest {
    private val server = MockWebServer()

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.close()

    private val base get() = server.url("/").toString().removeSuffix("/")

    private fun enqueue(body: String, delayMillis: Long = 0) = server.enqueue(
        MockResponse.Builder().headersDelay(delayMillis, TimeUnit.MILLISECONDS).body(body).addHeader("Content-Type", "application/json").build(),
    )

    private fun takeRequest(): RecordedRequest = server.takeRequest(10, TimeUnit.SECONDS) ?: throw AssertionError("no request within 10 s")

    @Test
    fun eachCallCarriesTheCredentialFreshlyAskedFor() = runBlocking {
        val keys = ArrayDeque(listOf("k1", "k2"))
        val hosted = RestHostedSearch(CredentialSource { Credential.ApiKey(keys.removeFirst()) }, OkHttpClient(), base)
        enqueue("""{"query":"flaky","sessions":[]}""")
        enqueue("""{"hostId":"h1","computerId":null,"droidStatus":"idle"}""")

        assertEquals("flaky", hosted.search("flaky", 100).query)
        assertEquals(SessionHost(hostId = "h1"), hosted.hostOf("s1"))

        val search = takeRequest()
        assertEquals("/api/sessions/search?query=flaky&limit=100", search.target)
        assertEquals("Bearer k1", search.headers["Authorization"])
        val lookup = takeRequest()
        assertEquals("/api/sessions/v2/s1?lite=true", lookup.target)
        assertEquals("Bearer k2", lookup.headers["Authorization"])
    }

    @Test
    fun signedOutItAsksNothingAndSaysSo() = runBlocking {
        val hosted = RestHostedSearch(CredentialSource { null }, OkHttpClient(), base)
        val error = try {
            hosted.search("flaky", 100)
            throw AssertionError("expected IOException")
        } catch (e: IOException) {
            e
        }
        assertEquals("Not signed in.", error.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aSearchSlowerThanTheClientsReadTimeoutStillAnswers() = runBlocking {
        val impatient = OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build()
        enqueue("""{"query":"flaky","sessions":[]}""", delayMillis = 1_000)
        assertEquals("flaky", RestHostedSearch(CredentialSource { Credential.ApiKey("k") }, impatient, base).search("flaky", 100).query)
    }
}
