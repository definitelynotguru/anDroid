package dev.parthd.android.workstreams

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.cloud.CloudState
import dev.parthd.protocol.Workstream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal fun orchestrator(id: String, title: String) =
    """{"id":"$id","title":"$title","tags":[{"name":"mission-v2","metadata":{"kind":"orchestrator","missionId":"$id"}}]}"""

internal fun agent(id: String, of: String) =
    """{"id":"$id","title":"$id","callingSessionId":"$of","tags":[{"name":"mission-v2","metadata":{"kind":"agent","missionId":"$of"}}]}"""

internal fun page(vararg sessions: String, next: String? = null) =
    """{"sessions":[${sessions.joinToString(",")}],"pagination":{"nextBefore":${next?.let { "\"$it\"" } ?: "null"},"hasMore":${next != null}}}"""

internal fun json(body: String, code: Int = 200): MockResponse =
    MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

class WorkstreamsRepositoryTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var respond: (RecordedRequest) -> MockResponse = { json(page()) }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = respond(request)
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun repo(
        credentials: CredentialSource = CredentialSource { Credential.ApiKey("k") },
        interval: Duration = 1.hours,
        scope: CoroutineScope = this.scope,
    ) = WorkstreamsRepository(scope, credentials, OkHttpClient(), server.url("/").toString().removeSuffix("/"), interval = interval)

    /** Serves a first page naming a second one. The first opens `asked` when it arrives and answers only once `held` opens. */
    private fun holdTheFirstPage(): Pair<CountDownLatch, CountDownLatch> {
        val asked = CountDownLatch(1)
        val held = CountDownLatch(1)
        respond = { request ->
            if (request.target.contains("cursor=")) {
                json(page(orchestrator("o1", "Alpha")))
            } else {
                asked.countDown()
                held.await(10, TimeUnit.SECONDS)
                json(page(agent("a1", "o1"), next = "p2"))
            }
        }
        return asked to held
    }

    private suspend fun WorkstreamsRepository.loaded(): List<Workstream> =
        (withTimeout(5.seconds) { state.first { it is CloudState.Loaded } } as CloudState.Loaded).value

    private suspend fun WorkstreamsRepository.failed() = withTimeout(5.seconds) { state.first { it == CloudState.Failed } }

    @Test
    fun itAsksNothingUntilShownThenListsEveryPage() = runBlocking {
        respond = { request ->
            if (request.target.endsWith("cursor=p2")) json(page(orchestrator("o1", "Alpha"))) else json(page(agent("a1", "o1"), next = "p2"))
        }
        val repo = repo()
        delay(300)
        assertEquals(0, server.requestCount)
        assertEquals(CloudState.Loading, repo.state.value)

        val hide = repo.show()
        val found = repo.loaded()

        assertEquals(listOf("Alpha" to listOf("a1")), found.map { it.title to it.agents.map { agent -> agent.id } })
        assertEquals(2, server.requestCount)
        hide()
    }

    @Test
    fun aFailedFirstAskIsFailedAndALaterFailureKeepsTheList() = runBlocking {
        val failing = AtomicBoolean(true)
        respond = { if (failing.get()) json("{}", code = 500) else json(page(orchestrator("o1", "Alpha"))) }
        val repo = repo()
        repo.show()
        repo.failed()

        failing.set(false)
        repo.refresh()
        assertEquals(listOf("Alpha"), repo.loaded().map { it.title })

        failing.set(true)
        repo.refresh()
        withTimeout(5.seconds) { repo.refreshing.first { !it } }
        assertEquals(3, server.requestCount)
        assertEquals(listOf("Alpha"), (repo.state.value as CloudState.Loaded).value.map { it.title })
    }

    @Test
    fun signingOutClearsTheListAndDropsAnAnswerAskedBeforeIt() = runBlocking {
        val held = CountDownLatch(1)
        val asked = CountDownLatch(2)
        respond = {
            asked.countDown()
            if (asked.count == 0L) held.await(10, TimeUnit.SECONDS)
            json(page(orchestrator("o1", "Alpha")))
        }
        val repo = repo()
        val signedIn = MutableStateFlow(true)
        scope.launch { repo.clearWhenSignedOut(signedIn) }
        repo.show()
        repo.loaded()

        repo.refresh()
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        signedIn.value = false
        withTimeout(5.seconds) { repo.state.first { it == CloudState.Loading } }
        held.countDown()
        delay(500)

        assertEquals(CloudState.Loading, repo.state.value)
        assertEquals(false, repo.refreshing.value)
    }

    @Test
    fun itFollowsPagesPastTwentyAndStopsAtACursorItHasSeen() = runBlocking {
        respond = { request ->
            val n = request.target.substringAfter("cursor=p", "0").toInt()
            when {
                n == 0 -> json(page(agent("a1", "o1"), next = "p1"))
                n < 21 -> json(page(next = "p${n + 1}"))
                n == 21 -> json(page(orchestrator("o1", "Alpha"), next = "p5"))
                else -> json("{}", code = 500)
            }
        }
        val repo = repo()
        repo.show()

        assertEquals(listOf("Alpha" to listOf("a1")), repo.loaded().map { it.title to it.agents.map { agent -> agent.id } })
        assertEquals(22, server.requestCount)
    }

    @Test
    fun aSignInAfterASignOutAsksAgainAtOnceWhileShown() = runBlocking {
        respond = { json(page(orchestrator("o1", "Alpha"))) }
        val repo = repo()
        val signedIn = MutableStateFlow(true)
        scope.launch { repo.clearWhenSignedOut(signedIn) }
        repo.show()
        repo.loaded()

        signedIn.value = false
        withTimeout(5.seconds) { repo.state.first { it == CloudState.Loading } }
        signedIn.value = true

        assertEquals(listOf("Alpha"), repo.loaded().map { it.title })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aLaterPageThatFailsFailsTheWholeList() = runBlocking {
        respond = { request -> if (request.target.contains("cursor=")) json("{}", code = 500) else json(page(agent("a1", "o1"), next = "p2")) }
        val repo = repo()
        repo.show()

        repo.failed()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun twoCallersShowingKeepItAskingUntilBothHide() = runBlocking {
        respond = { json(page(orchestrator("o1", "Alpha"))) }
        val repo = repo(interval = 100.milliseconds)
        val hideFirst = repo.show()
        val hideSecond = repo.show()
        repo.loaded()

        hideFirst()
        val afterFirst = server.requestCount
        delay(500)
        assertTrue("asked ${server.requestCount - afterFirst} times after one of two hid", server.requestCount > afterFirst + 1)

        hideSecond()
        delay(200)
        val afterBoth = server.requestCount
        delay(500)
        assertEquals(afterBoth, server.requestCount)
    }

    @Test
    fun aHideHandleCalledTwiceHidesOnlyOnce() = runBlocking {
        respond = { json(page(orchestrator("o1", "Alpha"))) }
        val repo = repo()
        val hide = repo.show()
        repo.loaded()
        hide()
        hide()

        repo.show()
        withTimeout(5.seconds) { while (server.requestCount < 2) delay(20) }
    }

    @Test
    fun nothingSpinsWhileNothingShowsTheList() = runBlocking {
        val held = CountDownLatch(1)
        val asked = CountDownLatch(2)
        respond = {
            asked.countDown()
            if (asked.count == 0L) held.await(10, TimeUnit.SECONDS)
            json(page(orchestrator("o1", "Alpha")))
        }
        val repo = repo()
        repo.refresh()
        assertEquals(false, repo.refreshing.value)

        val hide = repo.show()
        repo.loaded()
        repo.refresh()
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        assertEquals(true, repo.refreshing.value)
        hide()
        assertEquals(false, repo.refreshing.value)

        repo.refresh()
        assertEquals(false, repo.refreshing.value)
        held.countDown()
    }

    @Test
    fun signedOutItAsksNothingAndFails() = runBlocking {
        val repo = repo(credentials = CredentialSource { null })
        repo.show()
        repo.failed()
        assertEquals(0, server.requestCount)
    }

    @Test
    fun hidingTheLastScreenWhileAPageIsHeldNeverAsksForTheNextPage() = runBlocking {
        val (asked, held) = holdTheFirstPage()
        val repo = repo()
        val hide = repo.show()
        assertTrue(asked.await(5, TimeUnit.SECONDS))

        hide()
        delay(200)
        held.countDown()
        delay(500)

        assertEquals(1, server.requestCount)
        assertEquals(CloudState.Loading, repo.state.value)
    }

    @Test
    fun signingOutWhileAPageIsHeldNeverAsksForTheNextPage() = runBlocking {
        val (asked, held) = holdTheFirstPage()
        val repo = repo()
        val signedIn = MutableStateFlow(true)
        scope.launch { repo.clearWhenSignedOut(signedIn) }
        repo.show()
        assertTrue(asked.await(5, TimeUnit.SECONDS))

        signedIn.value = false
        delay(200)
        held.countDown()
        delay(500)

        assertEquals(1, server.requestCount)
        assertEquals(CloudState.Loading, repo.state.value)
    }

    @Test
    fun aSignInWhileShownLoadsAtOnceWithoutWaitingForTheLoadSignedOutOf() = runBlocking {
        val held = CountDownLatch(1)
        val heldAsked = CountDownLatch(1)
        val asks = AtomicInteger()
        respond = {
            if (asks.incrementAndGet() == 2) {
                heldAsked.countDown()
                held.await(10, TimeUnit.SECONDS)
            }
            json(page(orchestrator("o1", "Alpha")))
        }
        val repo = repo()
        val signedIn = MutableStateFlow(true)
        scope.launch { repo.clearWhenSignedOut(signedIn) }
        repo.show()
        repo.loaded()
        repo.refresh()
        assertTrue(heldAsked.await(5, TimeUnit.SECONDS))

        signedIn.value = false
        withTimeout(5.seconds) { repo.state.first { it == CloudState.Loading } }
        signedIn.value = true

        try {
            assertEquals(listOf("Alpha"), repo.loaded().map { it.title })
        } finally {
            held.countDown()
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun oneShowAsksOnce() = runBlocking {
        respond = { json(page(orchestrator("o1", "Alpha"))) }
        // Unconfined runs the poller inside show() itself, the interleaving where a show could be seen before its request.
        val inline = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = repo(scope = inline)
            repo.show()
            repo.loaded()
            delay(500)

            assertEquals(1, server.requestCount)
        } finally {
            inline.cancel()
        }
    }

    @Test
    fun itAsksEveryIntervalWhileShownAndStopsOnceHidden() = runBlocking {
        respond = { json(page(orchestrator("o1", "Alpha"))) }
        val repo = repo(interval = 100.milliseconds)
        val hide = repo.show()
        withTimeout(5.seconds) { while (server.requestCount < 3) delay(20) }

        hide()
        delay(200)
        val afterHide = server.requestCount
        delay(500)

        assertEquals(afterHide, server.requestCount)
    }
}
