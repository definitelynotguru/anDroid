package dev.parthd.android.auth

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.TimeUnit

class WorkOsAuthTest {
    private val server = MockWebServer()
    private val sleeps = mutableListOf<Long>()
    private var now = 1_000_000L
    private lateinit var auth: WorkOsAuth

    private val authorization = DeviceAuthorization(
        deviceCode = "device-code-1",
        userCode = "MZLW-FPLC",
        verificationUri = "https://auth.factory.ai/device",
        verificationUriComplete = "https://auth.factory.ai/device?user_code=MZLW-FPLC",
        expiresInSeconds = 300,
        intervalSeconds = 5,
    )

    @Before
    fun setUp() {
        server.start()
        val base = server.url("/").toString().removeSuffix("/")
        auth = WorkOsAuth(
            client = OkHttpClient(),
            workOsBaseUrl = "$base/user_management",
            factoryBaseUrl = base,
            clock = { now },
            sleep = { sleeps += it; now += it },
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())
    }

    private fun take(): RecordedRequest = server.takeRequest(10, TimeUnit.SECONDS) ?: throw AssertionError("no request within 10 s")

    private fun jwt(payload: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return "${encoder.encodeToString("""{"alg":"RS256"}""".toByteArray())}.${encoder.encodeToString(payload.toByteArray())}.sig"
    }

    @Test
    fun startParsesTheMeasuredDeviceAuthorization() = runBlocking {
        enqueue(
            200,
            """{"device_code":"device-code-1","user_code":"MZLW-FPLC","verification_uri":"https://auth.factory.ai/device",
              |"verification_uri_complete":"https://auth.factory.ai/device?user_code=MZLW-FPLC","expires_in":300,"interval":5}"""
                .trimMargin().replace("\n", ""),
        )

        assertEquals(authorization, auth.start())
        val request = take()
        assertEquals("/user_management/authorize/device", request.target)
        assertEquals("client_id=client_01HNM792M5G5G1A2THWPXKFMXB", request.body!!.utf8())
    }

    @Test
    fun pendingThenSlowDownThenSuccessYieldsWorkOsTokens() = runBlocking {
        val access = jwt("""{"sub":"user_1","org_id":"org_1","exp":1790000000}""")
        enqueue(400, """{"error":"authorization_pending","error_description":"The authorization request is still pending user approval."}""")
        enqueue(400, """{"error":"slow_down"}""")
        enqueue(200, """{"access_token":"$access","refresh_token":"refresh-literal-7","user":{"id":"user_1"}}""")
        val intervals = mutableListOf<Long>()

        val credential = auth.awaitApproval(authorization) { intervals += it }

        assertEquals(Credential.WorkOs(access, "refresh-literal-7", 1_790_000_000_000), credential)
        assertEquals(listOf(5_000L, 10_000L), sleeps)
        assertEquals(listOf(10L), intervals)
        val poll = take()
        assertEquals("/user_management/authenticate", poll.target)
        assertEquals(
            "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code&device_code=device-code-1" +
                "&client_id=client_01HNM792M5G5G1A2THWPXKFMXB",
            poll.body!!.utf8(),
        )
        assertEquals(3, server.requestCount)
    }

    @Test
    fun expiredTokenFailsWithAReadableMessage() = runBlocking {
        enqueue(400, """{"error":"authorization_pending"}""")
        enqueue(400, """{"error":"expired_token"}""")

        try {
            auth.awaitApproval(authorization)
            fail("expected SignInException")
        } catch (e: SignInException) {
            assertEquals("The sign-in code expired. Start again.", e.message)
        }
        assertEquals(listOf(5_000L), sleeps)
    }

    @Test
    fun deniedApprovalStopsPollingWithAReadableMessage() = runBlocking {
        enqueue(400, """{"error":"access_denied"}""")

        try {
            withTimeout(10_000) { auth.awaitApproval(authorization) }
            fail("expected SignInException")
        } catch (e: SignInException) {
            assertEquals("Sign-in was denied in the browser.", e.message)
        }
        assertEquals(emptyList<Long>(), sleeps)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun anUnknownApprovalErrorStopsPollingWithAReadableMessage() = runBlocking {
        enqueue(400, """{"error":"invalid_request"}""")

        try {
            withTimeout(10_000) { auth.awaitApproval(authorization) }
            fail("expected SignInException")
        } catch (e: SignInException) {
            assertEquals("Sign-in failed (invalid_request).", e.message)
        }
        assertEquals(emptyList<Long>(), sleeps)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aFailedPollIsRetriedSoAnApprovalIsNotLost() = runBlocking {
        val access = jwt("""{"sub":"user_1","org_id":"org_1","exp":1790000000}""")
        var drops = 2
        val flaky = OkHttpClient.Builder().addInterceptor { chain ->
            if (drops-- > 0) throw UnknownHostException("api.workos.com")
            chain.proceed(chain.request())
        }.build()
        val base = server.url("/").toString().removeSuffix("/")
        val auth = WorkOsAuth(flaky, workOsBaseUrl = "$base/user_management", clock = { now }, sleep = { sleeps += it; now += it })
        enqueue(502, "<html>Bad gateway</html>")
        enqueue(200, """{"access_token":"$access","refresh_token":"refresh-1"}""")

        assertEquals("refresh-1", auth.awaitApproval(authorization).refreshToken)
        assertEquals(listOf(5_000L, 5_000L, 5_000L), sleeps)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aNetworkThatNeverReturnsFailsWithAnExpiredWhileUnreachableMessageAtTheDeadline() = runBlocking {
        val offline = OkHttpClient.Builder().addInterceptor { throw UnknownHostException("api.workos.com") }.build()
        val auth = WorkOsAuth(offline, workOsBaseUrl = "http://unused", clock = { now }, sleep = { sleeps += it; now += it })
        val error = runCatching { auth.awaitApproval(authorization.copy(expiresInSeconds = 12)) }.exceptionOrNull()

        assertEquals(SignInException::class, error?.let { it::class })
        assertEquals(
            "The sign-in code expired before Factory could be reached. Check your connection and try again.",
            error?.message,
        )
        assertEquals(3, sleeps.size)
    }

    @Test
    fun aServerErrorOnEveryPollFailsWithTheUnavailableMessageAtTheDeadline() = runBlocking {
        repeat(3) { enqueue(500, "<html>Internal error</html>") }
        val error = runCatching { auth.awaitApproval(authorization.copy(expiresInSeconds = 12)) }.exceptionOrNull()

        assertEquals(SignInException::class, error?.let { it::class })
        assertEquals("Factory sign-in is unavailable right now (HTTP 500).", error?.message)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aDenialAfterServerErrorsReportsTheDenialNotTheStaleServerError() = runBlocking {
        enqueue(500, "<html>Internal error</html>")
        enqueue(429, """{"error":"too_many_requests"}""")
        enqueue(400, """{"error":"access_denied"}""")
        val error = runCatching { withTimeout(10_000) { auth.awaitApproval(authorization) } }.exceptionOrNull()

        assertEquals(SignInException::class, error?.let { it::class })
        assertEquals("Sign-in was denied in the browser.", error?.message)
        assertEquals(listOf(5_000L, 5_000L), sleeps)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aNonJsonApprovalErrorStopsPollingWithAReadableMessage() = runBlocking {
        enqueue(400, "<html>Bad request</html>")

        try {
            withTimeout(10_000) { auth.awaitApproval(authorization) }
            fail("expected SignInException")
        } catch (e: SignInException) {
            assertEquals("Sign-in failed (unknown).", e.message)
        }
        assertEquals(emptyList<Long>(), sleeps)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun theDeadlineStopsPollingWithoutAnExpiredReply() = runBlocking {
        repeat(3) { enqueue(400, """{"error":"authorization_pending"}""") }

        try {
            auth.awaitApproval(authorization.copy(expiresInSeconds = 12))
            fail("expected SignInException")
        } catch (e: SignInException) {
            assertEquals("The sign-in code expired. Start again.", e.message)
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aTokenWithoutAnOrgIsRefreshedIntoTheFirstFactoryOrg() = runBlocking {
        val bare = Credential.WorkOs(jwt("""{"sub":"user_1","exp":1790000000}"""), "refresh-bare", 1_790_000_000_000)
        val scoped = jwt("""{"sub":"user_1","org_id":"org_A","exp":1790003600}""")
        enqueue(200, """{"workosOrgIds":["org_A","org_B"]}""")
        enqueue(200, """{"access_token":"$scoped","refresh_token":"refresh-scoped"}""")

        val credential = auth.withOrganization(bare)

        assertEquals(Credential.WorkOs(scoped, "refresh-scoped", 1_790_003_600_000), credential)
        val orgs = take()
        assertEquals("/api/cli/org", orgs.target)
        assertEquals("Bearer ${bare.accessToken}", orgs.headers["Authorization"])
        assertEquals(
            "grant_type=refresh_token&refresh_token=refresh-bare&client_id=client_01HNM792M5G5G1A2THWPXKFMXB&organization_id=org_A",
            take().body!!.utf8(),
        )
    }

    @Test
    fun aTokenWithAnOrgIsUsedAsIs() = runBlocking {
        val scoped = Credential.WorkOs(jwt("""{"org_id":"org_A","exp":1790000000}"""), "r", 1_790_000_000_000)
        assertEquals(scoped, auth.withOrganization(scoped))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aFailedOrgLookupKeepsTheBareToken() = runBlocking {
        val bare = Credential.WorkOs(jwt("""{"sub":"user_1","exp":1790000000}"""), "refresh-bare", 1_790_000_000_000)
        val replies = listOf(
            500 to """{"error":"internal"}""",
            200 to """{"workosOrgIds":[]}""",
            200 to """{"workosOrgIds":["org_A"""",
        )

        for ((code, body) in replies) {
            enqueue(code, body)
            assertEquals(body, bare, auth.withOrganization(bare))
            assertEquals(body, "/api/cli/org", take().target)
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aRejectedRefreshIsPermanent() = runBlocking {
        enqueue(400, """{"error":"invalid_grant"}""")
        try {
            auth.refresh("refresh-dead")
            fail("expected RefreshRejectedException")
        } catch (e: RefreshRejectedException) {
            assertEquals(400, e.status)
        }
    }

    @Test
    fun jwtClaimReadsNumbersAndStringsAndRejectsNonJwts() {
        val token = jwt("""{"exp":1790000000,"org_id":"org_1","nothing":null}""")
        assertEquals("1790000000", WorkOsAuth.jwtClaim(token, "exp"))
        assertEquals("org_1", WorkOsAuth.jwtClaim(token, "org_id"))
        assertNull(WorkOsAuth.jwtClaim(token, "nothing"))
        assertNull(WorkOsAuth.jwtClaim("not-a-jwt", "exp"))
    }

    @Test
    fun jwtClaimReadsUnpaddedPayloads() {
        // Real JWTs drop base64url padding. These two need "=" and "==" to be padded.
        val needsOne = "eyJleHAiOjE3OTAwMDAwMDAsIm9yZ19pZCI6Im9yZ18xIn0"
        val needsTwo = "eyJleHAiOjE3OTAwMDAwMDAsIm9yZ19pZCI6Im9yZ18xMjMifQ"
        assertEquals(3, needsOne.length % 4)
        assertEquals(2, needsTwo.length % 4)

        assertEquals("1790000000", WorkOsAuth.jwtClaim("eyJhbGciOiJSUzI1NiJ9.$needsOne.sig", "exp"))
        assertEquals("org_1", WorkOsAuth.jwtClaim("eyJhbGciOiJSUzI1NiJ9.$needsOne.sig", "org_id"))
        assertEquals("1790000000", WorkOsAuth.jwtClaim("eyJhbGciOiJSUzI1NiJ9.$needsTwo.sig", "exp"))
        assertEquals("org_123", WorkOsAuth.jwtClaim("eyJhbGciOiJSUzI1NiJ9.$needsTwo.sig", "org_id"))
    }
}
