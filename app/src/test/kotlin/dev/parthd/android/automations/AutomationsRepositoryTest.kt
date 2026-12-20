package dev.parthd.android.automations

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.workstreams.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class AutomationsRepositoryTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var failing: String? = null

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
                failing -> json("""{"detail":"unavailable"}""", code = 502)
                "/api/v0/automations" -> json(
                    """{"automations":[{"id":"a1","name":"Mine","triggerType":"schedule","status":"active","privacyLevel":"private"},
                       |{"id":"a2","name":"Team","triggerType":"slack","status":"active","privacyLevel":"organization"},
                       |{"id":"a3","name":"Older","triggerType":"webhook","status":"paused"}]}"""
                        .trimMargin().replace("\n", ""),
                )
                "/api/v0/automations/ci/scan" -> json(
                    """{"workflows":[{"repoFullName":"example-org/example-repo","filePath":".github/workflows/droid-review.yml",
                       |"workflowName":"Droid Review","triggerEvents":["pull_request_target"],"authoredBy":{"login":"example-author","name":"Example Author"},
                       |"userPermission":"write"}],"integration":{"connected":true}}"""
                        .trimMargin().replace("\n", ""),
                )
                "/api/v0/automations/ci/jobs" -> json("""{"jobs":[]}""")
                else -> json("{}", code = 404)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun repo() = AutomationsRepository(scope, CredentialSource { Credential.ApiKey("k") }, OkHttpClient(), server.url("/").toString().removeSuffix("/"), interval = 1.hours)

    @Test
    fun itListsTheThreeSourcesWithSharedApartFromPrivate() = runBlocking {
        val repo = repo()
        repo.show()

        val lists = (withTimeout(5.seconds) { repo.state.first { it is CloudState.Loaded } } as CloudState.Loaded).value

        assertEquals(listOf("Mine", "Older"), lists.unshared.map { it.name })
        assertEquals(listOf("Team"), lists.shared.map { it.name })
        assertEquals(listOf("Droid Review" to "Example Author"), lists.ciWorkflows.map { it.workflowName to it.authoredBy?.name?.value })
        assertEquals(emptyList<Any>(), lists.ciJobs)
        assertEquals(true, lists.githubConnected)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun anyOfTheThreeCallsFailingFailsThePass() = runBlocking {
        for (path in listOf("/api/v0/automations", "/api/v0/automations/ci/scan", "/api/v0/automations/ci/jobs")) {
            failing = path
            val repo = repo()
            repo.show()

            withTimeout(5.seconds) { repo.state.first { it != CloudState.Loading } }
            assertEquals(path, CloudState.Failed, repo.value)
        }
    }
}
