package dev.parthd.protocol

import kotlinx.serialization.SerializationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.TimeUnit

class FactoryRestTest {
    private val server = MockWebServer()
    private lateinit var rest: FactoryRest

    @Before
    fun setUp() {
        server.start()
        rest = FactoryRest("test-key", OkHttpClient(), server.url("/").toString().removeSuffix("/"))
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun enqueue(body: String, code: Int = 200) {
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())
    }

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(10, TimeUnit.SECONDS) ?: throw AssertionError("no request within 10 s")

    private fun RecordedRequest.assertRequest(method: String, path: String) {
        assertEquals(method, this.method)
        assertEquals(path, this.target)
        assertEquals("Bearer test-key", this.headers["Authorization"])
    }

    @Test
    fun listComputersParsesAndIgnoresUnknownKeys() = runBlocking {
        enqueue(
            """{"computers":[{"id":"c1","name":"cloud-box","providerType":"e2b","status":"active",
               |"relayClientUrl":"wss://relay.factory.ai/v0/computer/c1/client","remoteUser":"example-user",
               |"clonedRepoDirectories":["/home/example-user/repos/example-repo"],"hostId":"h1","createdAt":1784743767081,
               |"relayAgentUrl":"wss://example","computerIdentity":{"publicKey":"x"}},
               |{"id":"c2","name":"desk-box","providerType":"byom","status":"active",
               |"relayClientUrl":"wss://relay.factory.ai/v0/computer/c2/client","remoteUser":"desk-user"}]}"""
                .trimMargin().replace("\n", ""),
        )

        val computers = rest.listComputers()

        assertEquals(2, computers.size)
        assertEquals(
            Computer(
                id = "c1",
                name = "cloud-box",
                providerType = "e2b",
                status = "active",
                relayClientUrl = "wss://relay.factory.ai/v0/computer/c1/client",
                remoteUser = "example-user",
                clonedRepoDirectories = listOf("/home/example-user/repos/example-repo"),
                hostId = "h1",
                createdAt = 1784743767081,
            ),
            computers[0],
        )
        assertEquals(emptyList<String>(), computers[1].clonedRepoDirectories)
        takeRequest().assertRequest("GET", "/api/v0/computers")
    }

    @Test
    fun provisioningComputerWithoutStatusOrRelayUrlStillDecodes() = runBlocking {
        enqueue("""{"computers":[{"id":"c3","name":"fresh","providerType":"e2b"}]}""")

        val computer = rest.listComputers().single()

        assertNull(computer.status)
        assertEquals("wss://relay.factory.ai/v0/computer/c3/client", computer.relayUrl)
    }

    @Test
    fun listSessionsSendsPaginationAndParsesParentField() = runBlocking {
        enqueue(
            """{"sessions":[{"sessionId":"s1","parent_session_id":"p1","title":"Explorer: Audit","status":"idle",
               |"createdAt":1784057668531,"updatedAt":1784058109481,"messageCount":44}],
               |"pagination":{"nextCursor":"s1","hasMore":true}}"""
                .trimMargin().replace("\n", ""),
        )

        val page = rest.listSessions(limit = 20, cursor = "abc")

        assertEquals("s1", page.sessions.single().sessionId)
        assertEquals("p1", page.sessions.single().parentSessionId)
        assertEquals(null, page.sessions.single().computerId)
        assertEquals(Pagination(nextCursor = "s1", hasMore = true), page.pagination)
        takeRequest().assertRequest("GET", "/api/v0/sessions?limit=20&cursor=abc")
    }

    @Test
    fun getSessionMessagesKeepsMessagesUntyped() = runBlocking {
        enqueue("""{"messages":[{"role":"assistant","content":[{"type":"text","text":"ok"}],"id":"m1"}],"pagination":{"nextCursor":null,"hasMore":false}}""")

        val page = rest.getSessionMessages("s1")

        assertEquals("assistant", page.messages.single()["role"].toString().trim('"'))
        takeRequest().assertRequest("GET", "/api/v0/sessions/s1/messages")
    }

    @Test
    fun searchSessionsAsksHostedSearchWithQueryAndLimit() = runBlocking {
        enqueue(
            """{"query":"flaky build","sessions":[{"sessionId":"s1","title":"Fix CI","updatedAt":1784058796986,
               |"hits":[{"docId":"s1:message_text:m1:0","kind":"message_text","messageRole":"assistant","snippets":["…a <mark>flaky</mark> build…"]}]}]}"""
                .trimMargin().replace("\n", ""),
        )

        val found = rest.searchSessions("flaky build", limit = 50)

        assertEquals("s1", found.sessions.single().sessionId)
        assertEquals(1784058796986L, found.sessions.single().updatedAt)
        assertEquals(listOf("…a <mark>flaky</mark> build…"), found.sessions.single().hits.single().snippets)
        takeRequest().assertRequest("GET", "/api/sessions/search?query=flaky%20build&limit=50")
    }

    @Test
    fun getSessionHostAsksForTheLiteSession() = runBlocking {
        enqueue("""{"id":"s1","isLegacy":false,"messagesCount":3,"machineConnectionType":"tui","hostId":"h1","title":"t","droidStatus":"idle","messages":[]}""")

        assertEquals(SessionHost(hostId = "h1", computerId = null), rest.getSessionHost("s1"))
        takeRequest().assertRequest("GET", "/api/sessions/v2/s1?lite=true")
    }

    @Test
    fun getSessionSendsComputerIdQuery() = runBlocking {
        enqueue("""{"sessionId":"s1","title":"ok","status":"idle","computerId":"c1","factoryCredits":8205}""")

        val session = rest.getSession("s1", computerId = "c1")

        assertEquals(RestSession(sessionId = "s1", title = NonBlankString("ok"), status = "idle", computerId = "c1", factoryCredits = 8205.0), session)
        takeRequest().assertRequest("GET", "/api/v0/sessions/s1?computerId=c1")
    }

    @Test
    fun createSessionPostsComputerAndCwd() = runBlocking {
        enqueue("""{"sessionId":"s9","title":"","status":"idle","createdAt":1,"updatedAt":1,"computerId":"c1","messageCount":0}""", code = 201)

        val session = rest.createSession(computerId = "c1", cwd = "/repo")

        assertEquals("s9", session.sessionId)
        val request = takeRequest()
        request.assertRequest("POST", "/api/v0/sessions")
        assertEquals("""{"computerId":"c1","cwd":"/repo"}""", request.body!!.utf8())
    }

    @Test
    fun sendMessageIncludesComputerIdInBody() = runBlocking {
        enqueue("""{"messageId":"m9","status":"pending"}""")

        val sent = rest.sendMessage(sessionId = "s1", computerId = "c1", text = "Reply with exactly: ok")

        assertEquals(SentMessage(messageId = "m9", status = "pending"), sent)
        val request = takeRequest()
        request.assertRequest("POST", "/api/v0/sessions/s1/messages")
        assertEquals("""{"computerId":"c1","text":"Reply with exactly: ok"}""", request.body!!.utf8())
    }

    @Test
    fun restartAndActivityPostEmptyBodies() = runBlocking {
        enqueue("""{"wasRestarted":true}""")
        assertEquals(RestartResult(wasRestarted = true), rest.restartComputer("c1"))
        takeRequest().assertRequest("POST", "/api/v0/computers/c1/restart")

        enqueue("""{"lastActiveAt":1791380050081}""")
        assertEquals(ActivityResult(lastActiveAt = 1791380050081), rest.recordActivity("c1"))
        takeRequest().assertRequest("POST", "/api/v0/computers/c1/activity")
    }

    @Test
    fun httpErrorBecomesFactoryRestException() = runBlocking {
        enqueue("""{"detail":"Failed to connect to computer daemon","status":503}""", code = 503)

        val error = try {
            rest.createSession(computerId = "c1", cwd = "/tmp")
            throw AssertionError("expected FactoryRestException")
        } catch (e: FactoryRestException) {
            e
        }
        assertEquals(503, error.status)
        assertTrue(error.body.contains("Failed to connect to computer daemon"))
    }

    @Test
    fun cancellingACallInFlightCancelsItQuietly() = runBlocking {
        val client = OkHttpClient()
        val rest = FactoryRest("test-key", client, server.url("/").toString().removeSuffix("/"))
        server.enqueue(
            MockResponse.Builder()
                .headersDelay(5, TimeUnit.SECONDS)
                .body("""{"computers":[]}""")
                .build(),
        )
        enqueue("""{"computers":[{"id":"c2","name":"desk-box","providerType":"byom","status":"active","relayClientUrl":"wss://r"}]}""")

        val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.add(e) }
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> uncaught.add(e) })
            val job = scope.launch { rest.listComputers() }
            withContext(Dispatchers.IO) { takeRequest() }
            assertEquals(1, client.dispatcher.runningCallsCount())

            job.cancelAndJoin()

            assertTrue(job.isCancelled)
            withTimeout(1_000) {
                while (client.dispatcher.runningCallsCount() > 0) delay(10)
            }
            assertEquals(listOf("c2"), rest.listComputers().map { it.id })
            // OkHttp delivers onFailure for the cancelled call on its own thread; give it time to land.
            delay(200)
            assertEquals(emptyList<Throwable>(), uncaught.toList())
            scope.cancel()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun aTimeoutWhileTheBodyIsStillArrivingEndsTheCallPromptly() = runBlocking {
        server.enqueue(
            MockResponse.Builder()
                .bodyDelay(5, TimeUnit.SECONDS)
                .body("""{"computers":[]}""")
                .build(),
        )

        val started = System.nanoTime()
        val outcome = runCatching { withTimeout(200) { rest.listComputers() } }
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("expected a timeout, got $outcome", outcome.exceptionOrNull() is kotlinx.coroutines.TimeoutCancellationException)
        assertTrue("took $tookMs ms to give up on a 200 ms timeout", tookMs < 2_000)
    }

    @Test
    fun malformedSuccessBodiesThrowSerializationErrorsAndEmptyHttpErrorsKeepTheirStatus() = runBlocking {
        for (body in listOf("not json", "", "{}")) {
            enqueue(body)
            try {
                rest.listComputers()
                throw AssertionError("expected SerializationException for '$body'")
            } catch (_: SerializationException) {
                takeRequest().assertRequest("GET", "/api/v0/computers")
            }
        }
        enqueue("", code = 500)
        try {
            rest.listComputers()
            throw AssertionError("expected FactoryRestException")
        } catch (e: FactoryRestException) {
            assertEquals(500, e.status)
            assertEquals("", e.body)
        }
        enqueue("""{"computers":[]}""")
        assertEquals(emptyList<Computer>(), rest.listComputers())
    }

    @Test
    fun listComputersWithUnlistedAsksForTheMissionComputers() = runBlocking {
        enqueue(
            """{"computers":[{"id":"c4","name":"mission-x","providerType":"e2b","status":"active","isListed":false,"provisioningSteps":[]},
               |{"id":"c1","name":"cloud-box","providerType":"e2b","status":"active"}]}"""
                .trimMargin().replace("\n", ""),
        )

        val computers = rest.listComputers(includeUnlisted = true)

        assertEquals(listOf(false, true), computers.map { it.isListed })
        takeRequest().assertRequest("GET", "/api/v0/computers?includeUnlisted=true")
    }

    @Test
    fun listAutomationsParsesDesktopsShapeAndIgnoresUnknownKeys() = runBlocking {
        // The live list is empty for this account, so the rows follow desktop 1.10's automation schema.
        enqueue(
            """{"automations":[{"id":"a1","ownerId":"u1","name":"Nightly triage","description":null,"prompt":"Triage new issues",
               |"triggerType":"schedule","schedule":"0 9 * * *","triggerConfig":{},"tags":[],"status":"active","privacyLevel":"organization",
               |"createdAt":1784000000000,"updatedAt":1784000000001,"nextAutomationIds":[],"runCount":3,"lastRunStatus":"completed"},
               |{"id":"a2","ownerId":"u1","name":"On PR","prompt":"Review","triggerType":"ci","schedule":"","status":"paused",
               |"createdAt":1,"updatedAt":2,"futureField":{"x":1}}]}"""
                .trimMargin().replace("\n", ""),
        )

        val automations = rest.listAutomations()

        assertEquals(
            Automation(
                id = "a1", name = "Nightly triage", prompt = "Triage new issues", triggerType = "schedule", schedule = NonBlankString("0 9 * * *"),
                status = "active", privacyLevel = "organization", lastRunStatus = "completed", runCount = 3,
                createdAt = 1784000000000, updatedAt = 1784000000001,
            ),
            automations[0],
        )
        assertEquals(listOf("ci" to null), automations.drop(1).map { it.triggerType to it.privacyLevel })
        takeRequest().assertRequest("GET", "/api/v0/automations")
    }

    @Test
    fun scanCiWorkflowsParsesTheRealScan() = runBlocking {
        enqueue(checkNotNull(javaClass.getResource("/rest/ci-scan.json")).readText())

        val scan = rest.scanCiWorkflows()

        assertEquals(
            CiWorkflow(
                repoFullName = "example-org/example-repo",
                filePath = ".github/workflows/droid-review.yml",
                workflowName = "Droid Review",
                triggerEvents = listOf("pull_request_target"),
                githubUrl = NonBlankString("https://github.com/example-org/example-repo/blob/main/.github/workflows/droid-review.yml"),
                authoredBy = GithubAuthor(
                    login = NonBlankString("example-author"),
                    name = NonBlankString("Example Author"),
                    avatarUrl = NonBlankString("https://example.com/a.png"),
                ),
                userPermission = "write",
            ),
            scan.workflows.single(),
        )
        assertTrue(scan.integration.connected)
        takeRequest().assertRequest("GET", "/api/v0/automations/ci/scan")
    }

    @Test
    fun listCiJobsParsesPendingWorkflowEdits() = runBlocking {
        enqueue(
            """{"jobs":[{"id":"j1","repoFullName":"example-org/example-repo","filePath":".github/workflows/droid-review.yml","action":"update",
               |"sessionId":"s1","status":"ready","prUrl":"https://github.com/example-org/example-repo/pull/7","createdAt":1,"updatedAt":2,
               |"initiatedByUserId":"u1"}]}"""
                .trimMargin().replace("\n", ""),
        )

        val job = rest.listCiJobs().single()

        assertEquals("ready" to NonBlankString("https://github.com/example-org/example-repo/pull/7"), job.status to job.prUrl)
        takeRequest().assertRequest("GET", "/api/v0/automations/ci/jobs")
    }

    @Test
    fun unknownComputerGivesTypedNulls() = runBlocking {
        enqueue("""{"sessionId":"s1"}""")
        val session = rest.getSession("s1")
        assertNull(session.title)
        assertNull(session.computerId)
    }
}
