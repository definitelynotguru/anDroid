package dev.parthd.android.workstreams

import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.auth.CredentialVault
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.cloud.CloudFeed
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.Workstream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

private class MemoryVault(var saved: Credential?) : CredentialVault {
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

/** Holds work until the test runs it, so a test picks an interleaving instead of racing for one. */
private class Steps : AbstractExecutorService() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    fun runNext(): Boolean = tasks.poll()?.let { it.run(); true } ?: false

    fun hasQueued() = tasks.isNotEmpty()

    override fun execute(command: Runnable) {
        tasks += command
    }

    override fun shutdown() = Unit

    override fun shutdownNow() = mutableListOf<Runnable>()

    override fun isShutdown() = false

    override fun isTerminated() = false

    override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
}

class WorkstreamsRepositoryTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val inline = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val coroutines = Steps()
    private val calls = Steps()
    private val stepped = CoroutineScope(SupervisorJob() + coroutines.asCoroutineDispatcher())
    private val observers = Steps()
    private val observing = CoroutineScope(SupervisorJob() + observers.asCoroutineDispatcher())
    private val steppedClient = OkHttpClient.Builder().dispatcher(okhttp3.Dispatcher(calls)).build()

    @Volatile
    private var respond: (RecordedRequest) -> MockResponse = { json(page()) }

    /** Each request the server saw, as its cursor (or "first") and its Authorization header. */
    private val asks = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asks += "${request.url.queryParameter("cursor") ?: "first"} ${request.headers["Authorization"]}"
                return respond(request)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        inline.cancel()
        stepped.cancel()
        observing.cancel()
        server.close()
    }

    private fun repo(
        credentials: CredentialSource = CredentialSource { Credential.ApiKey("k") },
        interval: Duration = 1.hours,
        scope: CoroutineScope = this.scope,
    ) = WorkstreamsRepository(scope, credentials, OkHttpClient(), server.url("/").toString().removeSuffix("/"), interval = interval)

    /** A feed whose coroutines and HTTP calls run only inside [settle] or [showAndAnswerPageOne]. Each first page names its own next cursor. */
    private fun steppedRepo(credentials: CredentialSource = CredentialSource { Credential.ApiKey("old") }): WorkstreamsRepository {
        val firstPages = AtomicInteger()
        respond = { request ->
            if (request.url.queryParameter("cursor") == null) {
                json(page(agent("a1", "o1"), next = "after${firstPages.incrementAndGet()}"))
            } else {
                json(page(orchestrator("o1", "Alpha")))
            }
        }
        return WorkstreamsRepository(stepped, credentials, steppedClient, server.url("/").toString().removeSuffix("/"), interval = 1.hours)
    }

    /** Shows [repo] and answers its first page, which leaves the pass's next step scheduled but not run. */
    private fun showAndAnswerPageOne(repo: WorkstreamsRepository): () -> Unit {
        val hide = repo.show()
        while (!calls.runNext()) check(coroutines.runNext()) { "the feed asked for nothing" }
        check(coroutines.hasQueued()) { "the first page's answer scheduled nothing" }
        assertEquals(listOf("first Bearer old"), asks)
        return hide
    }

    /** Runs everything queued, each coroutine step followed by the calls it queued, so a call goes out before a coroutine queued after its sender. */
    private fun settle() {
        while (true) {
            if (coroutines.runNext()) {
                while (calls.runNext()) Unit
            } else if (!calls.runNext()) {
                return
            }
        }
    }

    /** The real sign-in boundary, signed in with [key]. A sign-in finishes inside the call that starts it. */
    private fun account(key: String = "old") =
        AuthController(vault = MemoryVault(Credential.ApiKey(key)), workOs = WorkOsAuth(OkHttpClient()), validate = {}, scope = inline)

    /** A feed on the stepped queues whose whole load is [load], so a test can change the account partway through a load. */
    private fun <T> steppedFeed(credentials: CredentialSource, load: suspend (FactoryRest) -> T) =
        CloudFeed(stepped, credentials, steppedClient, server.url("/").toString().removeSuffix("/"), DebugLog.None, 1.hours, "workstreams", load)

    private fun drainObservers() {
        while (observers.runNext()) Unit
    }

    private fun AuthController.who() = (state.value as? AuthState.SignedIn)?.credential?.bearer ?: "nobody"

    private fun WorkstreamsRepository.settledList() =
        (state.value as CloudState.Loaded).value.map { it.title to it.agents.map { agent -> agent.id } }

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
        val auth = account()
        val repo = repo(credentials = auth)
        repo.show()
        repo.loaded()

        repo.refresh()
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        auth.signOut()
        assertEquals(CloudState.Loading, repo.state.value)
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
        val auth = account()
        val repo = repo(credentials = auth)
        repo.show()
        repo.loaded()

        auth.signOut()
        assertEquals(CloudState.Loading, repo.state.value)
        auth.signInWithApiKey("old")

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
    fun aLastHideEndsThePassEvenWithItsNextPageAlreadyScheduled() {
        val repo = steppedRepo()
        val hide = showAndAnswerPageOne(repo)

        hide()
        settle()

        assertEquals(listOf("first Bearer old"), asks)
        assertEquals(CloudState.Loading, repo.state.value)
    }

    @Test
    fun aLastHideWhileThePassIsRunningStopsItBeforeItsNextRequest() {
        val attempts = AtomicInteger()
        var hide: () -> Unit = {}
        val repo = steppedRepo {
            if (attempts.incrementAndGet() == 2) hide()
            Credential.ApiKey("old")
        }
        hide = repo.show()
        settle()

        repo.refresh()
        settle()

        assertEquals(listOf("first Bearer old", "after1 Bearer old"), asks)
        assertEquals(listOf("Alpha" to listOf("a1")), repo.settledList())
    }

    @Test
    fun aQuickShowAfterTheLastHideStartsAtPageOneAndTheOldPassSendsNothing() {
        val repo = steppedRepo()
        val hide = showAndAnswerPageOne(repo)

        hide()
        repo.show()
        settle()

        assertEquals(listOf("first Bearer old", "first Bearer old", "after2 Bearer old"), asks)
        assertEquals(listOf("Alpha" to listOf("a1")), repo.settledList())
    }

    @Test
    fun aSignOutEndsThePassBeforeItReturns() {
        val auth = account()
        val repo = steppedRepo(auth)
        showAndAnswerPageOne(repo)

        auth.signOut()
        settle()

        assertEquals(listOf("first Bearer old"), asks)
        assertEquals(CloudState.Loading, repo.state.value)
    }

    @Test
    fun aSignInWithAnotherKeyRightAfterASignOutLeavesTheOldPassNothingToSend() {
        val auth = account()
        val repo = steppedRepo(auth)
        showAndAnswerPageOne(repo)

        auth.signOut()
        auth.signInWithApiKey("new")
        settle()

        assertEquals(listOf("first Bearer old", "first Bearer new", "after2 Bearer new"), asks)
        assertEquals(listOf("Alpha" to listOf("a1")), repo.settledList())
    }

    @Test
    fun aSignOutAfterTheAnswerIsComputedKeepsItFromBeingPublished() {
        val auth = account()
        respond = { json(page(orchestrator("o1", "Harbor"))) }
        val feed = steppedFeed(auth) { rest ->
            val titles = rest.listMissionSessions().sessions.map { it.session.title }
            auth.signOut()
            titles
        }
        feed.show()
        settle()

        assertEquals(listOf("first Bearer old"), asks)
        assertEquals(CloudState.Loading, feed.state.value)
    }

    @Test
    fun aSignOutPartwayThroughALoadLetsNoLaterRequestOfThatLoadOut() {
        val auth = account()
        respond = { json(page(orchestrator("o1", "Lantern"), next = "two")) }
        val feed = steppedFeed(auth) { rest ->
            val first = rest.listMissionSessions()
            auth.signOut()
            rest.listMissionSessions(first.nextCursor)
        }
        feed.show()
        settle()

        assertEquals(listOf("first Bearer old"), asks)
        assertEquals(CloudState.Loading, feed.state.value)
    }

    @Test
    fun aLoadThatIgnoresCancellationStillSendsNothingAfterASignOut() {
        val auth = account()
        respond = { json(page(orchestrator("o1", "Harbor"))) }
        val feed = steppedFeed(auth) { rest ->
            auth.signOut()
            withContext(NonCancellable) { rest.listMissionSessions() }
        }
        feed.show()
        settle()

        assertEquals(emptyList<String>(), asks)
        assertEquals(CloudState.Loading, feed.state.value)
    }

    @Test
    fun aThrowingListenerBeforeTheFeedStillStopsTheOldPassFromSending() {
        val auth = account("old")
        var armed = false
        auth.onAccountChanged { if (armed) throw IllegalStateException("listener failed") }
        val repo = steppedRepo(auth)
        val firstPages = AtomicInteger()
        respond = { request ->
            val title = if (request.headers["Authorization"] == "Bearer old") "Harbor" else "Lantern"
            if (request.url.queryParameter("cursor") == null) {
                json(page(agent("a1", "o1"), next = "after${firstPages.incrementAndGet()}"))
            } else {
                json(page(orchestrator("o1", title)))
            }
        }
        showAndAnswerPageOne(repo)

        armed = true
        auth.signOut()
        auth.signInWithApiKey("new")
        settle()

        assertEquals(listOf("first Bearer old", "first Bearer new", "after2 Bearer new"), asks)
        assertEquals(listOf("Lantern" to listOf("a1")), repo.settledList())
    }

    @Test
    fun aThrowingListenerBeforeTheFeedStillStopsTheOldPassFromPublishing() {
        val auth = account("old")
        var armed = false
        auth.onAccountChanged { if (armed) throw IllegalStateException("listener failed") }
        respond = { request ->
            val title = if (request.headers["Authorization"] == "Bearer old") "Harbor" else "Lantern"
            json(page(orchestrator("o1", title)))
        }
        val computed = AtomicBoolean(false)
        val release = CompletableDeferred<Unit>()
        val feed = steppedFeed(auth) { rest ->
            val titles = rest.listMissionSessions().sessions.map { it.session.title }
            if (titles == listOf("Harbor")) {
                computed.set(true)
                release.await()
            }
            titles
        }
        val seen = CopyOnWriteArrayList<CloudState<List<String?>>>()
        val collector = inline.launch { feed.state.collect { seen.add(it) } }
        try {
            feed.show()
            while (!computed.get()) {
                if (!calls.runNext()) check(coroutines.runNext()) { "the feed never computed the old answer" }
            }

            armed = true
            auth.signOut()
            auth.signInWithApiKey("new")
            release.complete(Unit)
            settle()

            assertTrue("old account answer must never publish", seen.none { it == CloudState.Loaded(listOf("Harbor")) })
            assertEquals(CloudState.Loaded(listOf("Lantern")), feed.state.value)
            assertEquals(listOf("first Bearer old", "first Bearer new"), asks)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun anUnconfinedCollectorCallingSignOutDuringRefreshDoesNotDeadlockWithSignOut() {
        val vault = MemoryVault(Credential.ApiKey("old"))
        val auth = AuthController(vault = vault, workOs = WorkOsAuth(OkHttpClient()), validate = {}, scope = inline)
        val repo = steppedRepo(auth)
        repo.show()

        val inCollector = CountDownLatch(1)
        val holdingSession = CountDownLatch(1)
        val firstSignOut = AtomicBoolean(true)
        vault.onClear = {
            if (firstSignOut.compareAndSet(true, false)) {
                holdingSession.countDown()
                check(inCollector.await(5, TimeUnit.SECONDS)) { "collector did not enter refresh" }
            }
        }

        val collectorError = AtomicReference<Throwable?>()
        val collector = inline.launch {
            repo.refreshing.collect { active ->
                if (active) {
                    try {
                        inCollector.countDown()
                        check(holdingSession.await(5, TimeUnit.SECONDS)) { "signOut did not enter sessionLock" }
                        auth.signOut()
                    } catch (t: Throwable) {
                        collectorError.set(t)
                    }
                }
            }
        }

        val refreshError = AtomicReference<Throwable?>()
        val signOutError = AtomicReference<Throwable?>()
        val refresher = Thread({
            try {
                repo.refresh()
            } catch (t: Throwable) {
                refreshError.set(t)
            }
        }, "test-refresh").apply { isDaemon = true }
        val signerOut = Thread({
            try {
                auth.signOut()
            } catch (t: Throwable) {
                signOutError.set(t)
            }
        }, "test-signout").apply { isDaemon = true }

        refresher.start()
        signerOut.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        for (thread in listOf(refresher, signerOut)) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
            thread.join(remainingMs)
        }
        collector.cancel()

        assertFalse("refresh deadlocked with concurrent signOut", refresher.isAlive)
        assertFalse("signOut deadlocked with concurrent refresh", signerOut.isAlive)
        assertEquals(null, collectorError.get())
        assertEquals(null, refreshError.get())
        assertEquals(null, signOutError.get())
        assertEquals(CloudState.Loading, repo.state.value)
        assertEquals(false, repo.refreshing.value)
    }

    @Test
    fun noObserverSeesOldAccountDataOnceAuthStateIsSignedOut() = runBlocking {
        val auth = account("old")
        val reachedListener = CountDownLatch(1)
        val allowFeed = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        auth.onAccountChanged { signedIn ->
            if (armed.get() && !signedIn) {
                reachedListener.countDown()
                check(allowFeed.await(5, TimeUnit.SECONDS)) { "signOut listener never released" }
            }
        }

        val loadEntered = CountDownLatch(1)
        val releaseLoad = CompletableDeferred<Unit>()
        val feed = CloudFeed(scope, auth, OkHttpClient(), server.url("/").toString().removeSuffix("/"), DebugLog.None, 1.hours, "workstreams") {
            loadEntered.countDown()
            releaseLoad.await()
            "Harbor"
        }

        val leaked = CopyOnWriteArrayList<String>()
        val observedLoaded = CountDownLatch(1)
        val feedCollector = inline.launch {
            feed.state.collect { state ->
                if (state is CloudState.Loaded) {
                    if (auth.state.value !is AuthState.SignedIn) {
                        leaked += "feed=$state auth=${auth.state.value}"
                    }
                    observedLoaded.countDown()
                }
            }
        }
        val authCollector = inline.launch {
            auth.state.collect { authState ->
                if (authState !is AuthState.SignedIn && feed.state.value is CloudState.Loaded) {
                    leaked += "auth=$authState feed=${feed.state.value}"
                }
            }
        }

        val signOutError = AtomicReference<Throwable?>()
        val signerOut = Thread({
            try {
                auth.signOut()
            } catch (t: Throwable) {
                signOutError.set(t)
            }
        }, "test-signout-race").apply { isDaemon = true }

        try {
            feed.show()
            assertTrue(loadEntered.await(5, TimeUnit.SECONDS))

            armed.set(true)
            signerOut.start()
            assertTrue(reachedListener.await(5, TimeUnit.SECONDS))

            releaseLoad.complete(Unit)
            assertTrue(observedLoaded.await(5, TimeUnit.SECONDS))
        } finally {
            allowFeed.countDown()
            signerOut.join(5_000)
            feedCollector.cancel()
            authCollector.cancel()
        }

        assertFalse("signOut thread did not finish", signerOut.isAlive)
        assertEquals(null, signOutError.get())
        assertEquals(emptyList<String>(), leaked)
        assertEquals(CloudState.Loading, feed.state.value)
        assertEquals(AuthState.SignedOut, auth.state.value)
    }

    @Test
    fun aLastHideCommitsStoppedRefreshingBeforeCancellingThePass() = runBlocking {
        val auth = account("old")
        val secondLoadStarted = CountDownLatch(1)
        val stateAtHideCancel = AtomicReference<CloudState<String>?>()
        val refreshingAtHideCancel = AtomicReference<Boolean?>()
        val hideCalls = AtomicInteger()
        lateinit var hideFeed: CloudFeed<String>
        hideFeed = CloudFeed(scope, auth, OkHttpClient(), server.url("/").toString().removeSuffix("/"), DebugLog.None, 1.hours, "workstreams") {
            if (hideCalls.incrementAndGet() == 1) {
                "Harbor"
            } else {
                suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation {
                        stateAtHideCancel.set(hideFeed.state.value)
                        refreshingAtHideCancel.set(hideFeed.refreshing.value)
                    }
                    secondLoadStarted.countDown()
                }
            }
        }
        val hide = hideFeed.show()
        withTimeout(5.seconds) { hideFeed.state.first { it == CloudState.Loaded("Harbor") } }
        hideFeed.refresh()
        assertTrue(secondLoadStarted.await(5, TimeUnit.SECONDS))
        assertEquals(true, hideFeed.refreshing.value)

        hide()
        assertEquals(CloudState.Loaded("Harbor"), stateAtHideCancel.get())
        assertEquals(false, refreshingAtHideCancel.get())
    }

    @Test
    fun aSignOutCommitsLoadingBeforeCancellingThePass() = runBlocking {
        val auth = account("old")
        val signOutLoadStarted = CountDownLatch(1)
        val stateAtSignOutCancel = AtomicReference<CloudState<String>?>()
        val signOutCalls = AtomicInteger()
        lateinit var signOutFeed: CloudFeed<String>
        signOutFeed = CloudFeed(scope, auth, OkHttpClient(), server.url("/").toString().removeSuffix("/"), DebugLog.None, 1.hours, "workstreams") {
            if (signOutCalls.incrementAndGet() == 1) {
                "Harbor"
            } else {
                suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation {
                        stateAtSignOutCancel.set(signOutFeed.state.value)
                    }
                    signOutLoadStarted.countDown()
                }
            }
        }
        signOutFeed.show()
        withTimeout(5.seconds) { signOutFeed.state.first { it == CloudState.Loaded("Harbor") } }
        signOutFeed.refresh()
        assertTrue(signOutLoadStarted.await(5, TimeUnit.SECONDS))

        auth.signOut()
        assertEquals(CloudState.Loading, stateAtSignOutCancel.get())
        assertEquals(CloudState.Loading, signOutFeed.state.value)
    }

    @Test
    fun stateAndRefreshingForwardOnSubscription() = runBlocking {
        val repo = steppedRepo()
        val stateSubscribed = AtomicBoolean(false)
        val refreshingSubscribed = AtomicBoolean(false)

        val firstState = withTimeout(5.seconds) {
            repo.state.onSubscription { stateSubscribed.set(true) }.first()
        }
        val firstRefreshing = withTimeout(5.seconds) {
            repo.refreshing.onSubscription { refreshingSubscribed.set(true) }.first()
        }

        assertTrue("state must run onSubscription", stateSubscribed.get())
        assertTrue("refreshing must run onSubscription", refreshingSubscribed.get())
        assertEquals(CloudState.Loading, firstState)
        assertEquals(false, firstRefreshing)
    }

    @Test
    fun aCollectorWokenBeforeASignOutReadsTheStateOnItsOwnTurn() {
        val auth = account("old")
        val feed = steppedFeed(auth) { "Harbor" }
        val seen = CopyOnWriteArrayList<String>()
        observing.launch { feed.state.collect { seen += "$it as ${auth.who()}" } }
        drainObservers()
        feed.show()
        settle()
        observers.runNext()

        auth.signOut()
        drainObservers()

        assertEquals(listOf("Loading as old", "Loaded(value=Harbor) as old", "Loading as nobody"), seen)
    }

    @Test
    fun aCollectorWokenBeforeASignInWithAnotherKeyNeverGetsTheOldAccount() {
        val auth = account("old")
        val feed = steppedFeed(auth) { if (auth.who() == "new") "Lantern" else "Harbor" }
        val seen = CopyOnWriteArrayList<String>()
        observing.launch { feed.state.collect { seen += "$it as ${auth.who()}" } }
        drainObservers()
        feed.show()
        settle()
        observers.runNext()

        auth.signOut()
        auth.signInWithApiKey("new")
        settle()
        drainObservers()

        assertEquals(listOf("Loading as old", "Loaded(value=Harbor) as old", "Loaded(value=Lantern) as new"), seen)
    }

    @Test
    fun aRefreshingCollectorWokenBeforeTheLastHideGetsNoRefreshAfterIt() {
        val loads = AtomicInteger()
        val feed = steppedFeed(CredentialSource { Credential.ApiKey("old") }) {
            if (loads.incrementAndGet() > 1) awaitCancellation()
            "Harbor"
        }
        val hidden = AtomicBoolean(false)
        val seen = CopyOnWriteArrayList<String>()
        observing.launch { feed.refreshing.collect { seen += if (hidden.get()) "$it after hide" else "$it" } }
        drainObservers()
        val hide = feed.show()
        settle()
        feed.refresh()
        settle()
        observers.runNext()

        hide()
        hidden.set(true)
        drainObservers()

        assertEquals(listOf("false", "true", "false after hide"), seen)
    }

    @Test
    fun aCollectorThatFallsBehindSkipsToTheLatestStateAndNeverGetsTheSameOneTwice() {
        val answers = ArrayDeque(listOf("Harbor", "Lantern", "Harbor"))
        val feed = steppedFeed(CredentialSource { Credential.ApiKey("old") }) { answers.removeFirst() }
        val slowGate = CompletableDeferred<Unit>()
        val slow = CopyOnWriteArrayList<CloudState<String>>()
        val fast = CopyOnWriteArrayList<CloudState<String>>()
        observing.launch {
            feed.state.collect {
                slow += it
                if (it is CloudState.Loaded) slowGate.await()
            }
        }
        observing.launch { feed.state.collect { fast += it } }
        drainObservers()

        feed.show()
        settle()
        drainObservers()
        repeat(2) {
            feed.refresh()
            settle()
            drainObservers()
        }
        slowGate.complete(Unit)
        drainObservers()

        val harbor = CloudState.Loaded("Harbor")
        assertEquals(listOf(CloudState.Loading, harbor, CloudState.Loaded("Lantern"), harbor), fast)
        assertEquals(listOf(CloudState.Loading, harbor), slow)
    }

    @Test
    fun aLastHideBeforeThePassCommitsItsAnswerKeepsTheAnswerFromEveryCollector() {
        var hide: () -> Unit = {}
        val feed = steppedFeed(CredentialSource { Credential.ApiKey("old") }) { "Harbor".also { hide() } }
        val seen = CopyOnWriteArrayList<CloudState<String>>()
        observing.launch { feed.state.collect { seen += it } }
        drainObservers()

        hide = feed.show()
        settle()
        drainObservers()
        observing.launch { feed.state.collect { seen += it } }
        drainObservers()

        assertEquals(listOf(CloudState.Loading, CloudState.Loading), seen)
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
        val auth = account()
        val repo = repo(credentials = auth)
        repo.show()
        repo.loaded()
        repo.refresh()
        assertTrue(heldAsked.await(5, TimeUnit.SECONDS))

        auth.signOut()
        assertEquals(CloudState.Loading, repo.state.value)
        auth.signInWithApiKey("old")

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
        val repo = repo(scope = inline)
        repo.show()
        repo.loaded()
        delay(500)

        assertEquals(1, server.requestCount)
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
