package dev.parthd.android.workstreams

import dev.parthd.android.MachineId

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
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.Workstream
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows.shadowOf
import dev.parthd.android.AccountSession
import dev.parthd.android.AccountSessions
import dev.parthd.android.AccountStorage
import dev.parthd.android.auth.accountId
import dev.parthd.android.chat.FirstTurn
import dev.parthd.android.chat.FirstTurnPhase
import dev.parthd.android.chat.FirstTurnStorage
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.RecordingDebugLog
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachinePrefsStorage
import dev.parthd.android.notify.Notifier
import dev.parthd.android.sessions.UnreadStorage
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

@RunWith(RobolectricTestRunner::class)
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
        shadowOf(Looper.getMainLooper()).idle()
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
                while (calls.runNext()) {}
            } else if (!calls.runNext()) {
                return
            }
        }
    }

    private class TestLifecycle : dev.parthd.android.auth.AccountLifecycle {
        var onIn: (Credential, CredentialSource) -> Unit = { _, _ -> }
        var onOut: () -> Unit = {}
        var onExp: () -> Unit = {}

        override fun onSignedIn(credential: Credential, credentials: CredentialSource, restored: Boolean, commitAuth: () -> Unit): Boolean {
            commitAuth()
            onIn(credential, credentials)
            return true
        }

        override fun onSignOut() = onOut()

        override fun onExpired() = onExp()
    }

    /** The real sign-in boundary, signed in with [key]. A sign-in finishes inside the call that starts it. */
    private fun account(key: String = "old", lifecycle: dev.parthd.android.auth.AccountLifecycle = dev.parthd.android.auth.AccountLifecycle.None) =
        AuthController(vault = MemoryVault(Credential.ApiKey(key)), workOs = WorkOsAuth(OkHttpClient()), validate = {}, scope = inline, lifecycle = lifecycle)

    /** A feed on the stepped queues whose whole load is [load], so a test can change the account partway through a load. */
    private fun <T> steppedFeed(credentials: CredentialSource, load: suspend (FactoryRest) -> T) =
        CloudFeed(stepped, credentials, steppedClient, server.url("/").toString().removeSuffix("/"), DebugLog.None, 1.hours, "workstreams", load)

    private fun drainObservers() {
        while (observers.runNext()) {}
    }

    private fun AuthController.who() = (state.value as? AuthState.SignedIn)?.credential?.bearer ?: "nobody"

    private fun WorkstreamsRepository.settledList() =
        (value as CloudState.Loaded).value.map { it.title?.value to it.agents.map { agent -> agent.id } }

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
        assertEquals(CloudState.Loading, repo.value)

        val hide = repo.show()
        val found = repo.loaded()

        assertEquals(listOf("Alpha" to listOf("a1")), found.map { it.title?.value to it.agents.map { agent -> agent.id } })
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
        assertEquals(listOf("Alpha"), repo.loaded().map { it.title?.value })

        failing.set(true)
        repo.refresh()
        withTimeout(5.seconds) { repo.refreshing.first { !it } }
        assertEquals(3, server.requestCount)
        assertEquals(listOf("Alpha"), (repo.value as CloudState.Loaded).value.map { it.title?.value })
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
        val lifecycle = TestLifecycle()
        val auth = account(lifecycle = lifecycle)
        val repo = repo(credentials = auth)
        lifecycle.onOut = { repo.close() }
        repo.show()
        repo.loaded()

        repo.refresh()
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        auth.signOut()
        assertEquals(CloudState.Loading, repo.value)
        held.countDown()
        delay(500)

        assertEquals(CloudState.Loading, repo.value)
        assertEquals(false, repo.isRefreshing)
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

        assertEquals(listOf("Alpha" to listOf("a1")), repo.loaded().map { it.title?.value to it.agents.map { agent -> agent.id } })
        assertEquals(22, server.requestCount)
    }

    @Test
    fun aSignInAfterASignOutAsksAgainAtOnceWhileShown() = runBlocking {
        respond = { json(page(orchestrator("o1", "Alpha"))) }
        val lifecycle = TestLifecycle()
        var active: WorkstreamsRepository? = null
        lifecycle.onIn = { _, credentials -> active = repo(credentials = credentials).also { it.show() } }
        lifecycle.onOut = { active?.close(); active = null }
        val auth = account(lifecycle = lifecycle)
        val first = checkNotNull(active)
        first.loaded()

        auth.signOut()
        assertEquals(CloudState.Loading, first.value)
        auth.signInWithApiKey("old")

        val next = checkNotNull(active)
        assertEquals(listOf("Alpha"), next.loaded().map { it.title?.value })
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
        assertEquals(false, repo.isRefreshing)

        val hide = repo.show()
        repo.loaded()
        repo.refresh()
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        assertEquals(true, repo.isRefreshing)
        hide()
        assertEquals(false, repo.isRefreshing)

        repo.refresh()
        assertEquals(false, repo.isRefreshing)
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
        assertEquals(CloudState.Loading, repo.value)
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
        val lifecycle = TestLifecycle()
        val auth = account(lifecycle = lifecycle)
        val repo = steppedRepo(auth)
        lifecycle.onOut = { repo.close() }
        showAndAnswerPageOne(repo)

        auth.signOut()
        settle()

        assertEquals(listOf("first Bearer old"), asks)
        assertEquals(CloudState.Loading, repo.value)
    }

    @Test
    fun aSignInWithAnotherKeyRightAfterASignOutLeavesTheOldPassNothingToSend() {
        val firstPages = AtomicInteger()
        respond = { request ->
            if (request.url.queryParameter("cursor") == null) {
                json(page(agent("a1", "o1"), next = "after${firstPages.incrementAndGet()}"))
            } else {
                json(page(orchestrator("o1", "Alpha")))
            }
        }
        val lifecycle = TestLifecycle()
        var active: WorkstreamsRepository? = null
        val auth = account(lifecycle = lifecycle)
        val oldRepo = WorkstreamsRepository(stepped, auth, steppedClient, server.url("/").toString().removeSuffix("/"), interval = 1.hours)
        active = oldRepo
        lifecycle.onOut = { active?.close(); active = null }
        lifecycle.onIn = { _, credentials ->
            active = WorkstreamsRepository(stepped, credentials, steppedClient, server.url("/").toString().removeSuffix("/"), interval = 1.hours).also { it.show() }
        }
        showAndAnswerPageOne(oldRepo)

        auth.signOut()
        auth.signInWithApiKey("new")
        settle()

        assertEquals(listOf("first Bearer old", "first Bearer new", "after2 Bearer new"), asks)
        assertEquals(listOf("Alpha" to listOf("a1")), checkNotNull(active).settledList())
        assertEquals(CloudState.Loading, oldRepo.value)
    }

    @Test
    fun aSignOutAfterTheAnswerIsComputedKeepsItFromBeingPublished() {
        val lifecycle = TestLifecycle()
        val auth = account(lifecycle = lifecycle)
        respond = { json(page(orchestrator("o1", "Harbor"))) }
        val feed = steppedFeed(auth) { rest ->
            val titles = rest.listMissionSessions().sessions.map { it.session.title }
            auth.signOut()
            titles
        }
        lifecycle.onOut = { feed.close() }
        feed.show()
        settle()

        assertEquals(listOf("first Bearer old"), asks)
        assertEquals(CloudState.Loading, feed.value)
    }

    @Test
    fun aSignOutPartwayThroughALoadLetsNoLaterRequestOfThatLoadOut() {
        val lifecycle = TestLifecycle()
        val auth = account(lifecycle = lifecycle)
        respond = { json(page(orchestrator("o1", "Lantern"), next = "two")) }
        val feed = steppedFeed(auth) { rest ->
            val first = rest.listMissionSessions()
            auth.signOut()
            rest.listMissionSessions(first.nextCursor)
        }
        lifecycle.onOut = { feed.close() }
        feed.show()
        settle()

        assertEquals(listOf("first Bearer old"), asks)
        assertEquals(CloudState.Loading, feed.value)
    }

    @Test
    fun aLoadThatIgnoresCancellationStillSendsNothingAfterASignOut() {
        val lifecycle = TestLifecycle()
        val auth = account(lifecycle = lifecycle)
        respond = { json(page(orchestrator("o1", "Harbor"))) }
        val feed = steppedFeed(auth) { rest ->
            auth.signOut()
            withContext(NonCancellable) { rest.listMissionSessions() }
        }
        lifecycle.onOut = { feed.close() }
        feed.show()
        settle()

        assertEquals(emptyList<String>(), asks)
        assertEquals(CloudState.Loading, feed.value)
    }

    private fun holdingRelayServer(): MockWebServer {
        val relay = MockWebServer()
        relay.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.url.encodedPath == "/api/v0/computers") {
                    val ws = relay.url("/").toString().removeSuffix("/").replace("http", "ws")
                    json("""{"computers":[{"id":"box","name":"box","providerType":"byom","status":"active","relayClientUrl":"$ws/relay/box","remoteUser":"tester"}]}""")
                } else {
                    MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
                            when (frame["method"]?.jsonPrimitive?.content) {
                                "relay.authenticate" -> webSocket.send("""{"type":"relay.auth_ok","clientId":"client-1"}""")
                                "daemon.authenticate" -> webSocket.send(
                                    """{"jsonrpc":"2.0","type":"response","id":"${frame["id"]!!.jsonPrimitive.content}","result":{"userId":"user_1","orgId":"org_1"}}""",
                                )
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, null)
                        }
                    }).build()
                }
            }
        }
        relay.start()
        return relay
    }

    private fun sessionHarness(
        credential: Credential,
        client: OkHttpClient,
        debug: RecordingDebugLog,
        storage: AccountStorage = AccountStorage.memory(),
        serviceControl: Notifier.ServiceControl = object : Notifier.ServiceControl {
            override fun start() = Unit
            override fun stop(): Boolean = false
        },
        foreground: MutableStateFlow<Boolean> = MutableStateFlow(false),
        restFor: ((String) -> FactoryRest)? = null,
        now: () -> Long = { 1_790_000_000_000L },
    ): Triple<AuthController, AccountSessions, Notifier.ServiceTracker> {
        val baseUrl = server.url("/").toString().removeSuffix("/")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val serviceHeld = MutableStateFlow(false)
        val tracker = Notifier.ServiceTracker(serviceControl, debug)
        val prefsStorage = object : MachinePrefsStorage {
            override fun load(): Map<MachineId, MachinePrefs> = emptyMap()
            override fun save(machineId: MachineId, prefs: MachinePrefs) = Unit
        }
        val sessions = AccountSessions(
            storage = storage,
            factory = { accountId, credentials ->
                AccountSession(
                    accountId = accountId,
                    context = context,
                    upstreamCredentials = credentials,
                    client = client,
                    storage = storage,
                    prefsStorage = prefsStorage,
                    foreground = foreground,
                    serviceHeld = serviceHeld,
                    serviceTracker = tracker,
                    debug = debug,
                    baseUrl = baseUrl,
                    restFor = restFor ?: { FactoryRest(it, client, baseUrl) },
                )
            },
            debug = debug,
        )
        val auth = AuthController(
            vault = MemoryVault(credential),
            workOs = WorkOsAuth(client, workOsBaseUrl = "$baseUrl/user_management", factoryBaseUrl = baseUrl, clock = now, sleep = {}),
            validate = {},
            scope = inline,
            debug = debug,
            clock = now,
            lifecycle = sessions,
        )
        return Triple(auth, sessions, tracker)
    }

    @Test
    fun aThrowingListenerBeforeTheFeedStillStopsTheOldPassFromSending() = runBlocking {
        // Part 1: real AccountSession sign-out teardown fault (Notifier service stop throws before workstreams closes).
        val firstPages = AtomicInteger()
        respond = { request ->
            val title = if (request.headers["Authorization"] == "Bearer old") "Harbor" else "Lantern"
            if (request.url.queryParameter("cursor") == null) {
                json(page(agent("a1", "o1"), next = "after${firstPages.incrementAndGet()}"))
            } else {
                json(page(orchestrator("o1", title)))
            }
        }
        val page2Reached = CountDownLatch(1)
        val releasePage2 = CountDownLatch(1)
        val gatedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.queryParameter("cursor") != null && req.headers["Authorization"] == "Bearer old") {
                    page2Reached.countDown()
                    check(releasePage2.await(5, TimeUnit.SECONDS)) { "page2 gate never released" }
                }
                chain.proceed(req)
            }
            .build()
        val debug = RecordingDebugLog()
        val armed = AtomicBoolean(false)
        val throwingService = object : Notifier.ServiceControl {
            override fun start() = Unit
            override fun stop(): Boolean {
                if (armed.get()) throw IllegalStateException("platform stopService failed")
                return true
            }
        }
        val (auth, sessions, tracker) = sessionHarness(Credential.ApiKey("old"), gatedClient, debug, serviceControl = throwingService)
        val oldSession = checkNotNull(sessions.current.value)
        tracker.start()
        oldSession.workstreams.show()
        assertTrue("old account never reached page 2", page2Reached.await(5, TimeUnit.SECONDS))

        armed.set(true)
        auth.signOut()
        releasePage2.countDown()
        assertEquals(CloudState.Loading, oldSession.workstreams.value)
        assertTrue("AccountSession must record the isolated teardown failure", "account session close failed" in debug.messages(Category.Auth))

        auth.signInWithApiKey("new")
        val nextSession = checkNotNull(sessions.current.value)
        nextSession.workstreams.show()
        val loaded = nextSession.workstreams.loaded()
        assertEquals(listOf("Lantern" to listOf("a1")), loaded.map { it.title?.value to it.agents.map { a -> a.id } })
        assertEquals(listOf("first Bearer old", "first Bearer new", "after2 Bearer new"), asks.toList())
        nextSession.close(purgeStorage = false)

        // Part 2: real AccountSession expiry teardown fault (first-turn pause save throws before workstreams closes).
        asks.clear()
        val relay = holdingRelayServer()
        try {
            val relayBase = relay.url("/").toString().removeSuffix("/")
            val relayClient = OkHttpClient()
            val expiryPages = AtomicInteger()
            val oldToken = "h.${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"user-old"}""".toByteArray())}.s"
            respond = { request ->
                if (request.url.encodedPath.endsWith("/authenticate")) {
                    json("""{"error":"invalid_grant"}""", code = 401)
                } else {
                    val title = if (request.headers["Authorization"] == "Bearer $oldToken") "Harbor" else "Lantern"
                    if (request.url.queryParameter("cursor") == null) {
                        json(page(agent("a1", "o1"), next = "after${expiryPages.incrementAndGet()}"))
                    } else {
                        json(page(orchestrator("o1", title)))
                    }
                }
            }
            val expiryPage2Reached = CountDownLatch(1)
            val releaseExpiryPage2 = CountDownLatch(1)
            val expiryClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (req.url.queryParameter("cursor") != null && req.headers["Authorization"] == "Bearer $oldToken") {
                        expiryPage2Reached.countDown()
                        check(releaseExpiryPage2.await(5, TimeUnit.SECONDS)) { "expiry page2 gate never released" }
                    }
                    chain.proceed(req)
                }
                .build()
            val expiryDebug = RecordingDebugLog()
            val expiryArmed = AtomicBoolean(false)
            val throwingTurns = object : FirstTurnStorage {
                private var saved = emptyList<FirstTurn>()
                override fun load(): List<FirstTurn> = saved
                override fun save(turns: List<FirstTurn>): Boolean {
                    if (expiryArmed.get()) throw IllegalStateException("first-turn pause write failed")
                    saved = turns
                    return true
                }
            }
            val expiryStorage = AccountStorage(firstTurns = throwingTurns, unread = UnreadStorage.Memory())
            var now = 1_790_000_000_000L
            val oldWorkOs = Credential.WorkOs(oldToken, "old-refresh", now + 120_000)
            val (expiryAuth, expirySessions, _) = sessionHarness(
                oldWorkOs,
                expiryClient,
                expiryDebug,
                storage = expiryStorage,
                foreground = MutableStateFlow(true),
                restFor = { FactoryRest(it, relayClient, relayBase) },
                now = { now },
            )
            val expiredSession = checkNotNull(expirySessions.current.value)
            withTimeout(5.seconds) { expiredSession.machines.readyConnections.first { MachineId("box") in it } }
            assertTrue(expiredSession.chats.create("box", "/repo", firstMessage = "Draft"))
            expiredSession.workstreams.show()
            assertTrue("expiring account never reached page 2", expiryPage2Reached.await(5, TimeUnit.SECONDS))

            now += 90_000
            expiryArmed.set(true)
            expiryAuth.freshCredential(forceRefresh = false)
            releaseExpiryPage2.countDown()
            delay(200)
            assertTrue("expired session must be marked closed", expiredSession.isClosed)
            assertEquals(CloudState.Loading, expiredSession.workstreams.value)
            assertTrue("expiry must isolate chats teardown failure", "account session close failed" in expiryDebug.messages(Category.Auth))

            expiryArmed.set(false)
            expiryAuth.signInWithApiKey("new")
            val afterExpiry = checkNotNull(expirySessions.current.value)
            afterExpiry.workstreams.show()
            assertEquals(listOf("Lantern" to listOf("a1")), afterExpiry.workstreams.loaded().map { it.title?.value to it.agents.map { a -> a.id } })
            assertEquals(listOf("first Bearer $oldToken", "first Bearer new", "after2 Bearer new"), asks.filterNot { it.startsWith("first null") })
            afterExpiry.close(purgeStorage = false)
        } finally {
            relay.close()
        }
        Unit
    }

    @Test
    fun aThrowingListenerBeforeTheFeedStillStopsTheOldPassFromPublishing() = runBlocking {
        val oldToken = "h.${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"user-old"}""".toByteArray())}.s"
        respond = { request ->
            if (request.url.encodedPath.endsWith("/authenticate")) {
                json("""{"error":"invalid_grant"}""", code = 401)
            } else {
                val title = if (request.headers["Authorization"] == "Bearer $oldToken" || request.headers["Authorization"] == "Bearer old") "Harbor" else "Lantern"
                json(page(orchestrator("o1", title)))
            }
        }
        // Part 1: sign-out with throwing Notifier.ServiceControl.stop() before workstreams closes.
        val answered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gatedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (chain.request().headers["Authorization"] == "Bearer old") {
                    answered.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "response gate never released" }
                }
                response
            }
            .build()
        val debug = RecordingDebugLog()
        val armed = AtomicBoolean(false)
        val throwingService = object : Notifier.ServiceControl {
            override fun start() = Unit
            override fun stop(): Boolean {
                if (armed.get()) throw IllegalStateException("platform stopService failed")
                return true
            }
        }
        val (auth, sessions, tracker) = sessionHarness(Credential.ApiKey("old"), gatedClient, debug, serviceControl = throwingService)
        val oldSession = checkNotNull(sessions.current.value)
        tracker.start()
        val seen = CopyOnWriteArrayList<CloudState<List<Workstream>>>()
        val collector = inline.launch { oldSession.workstreams.state.collect { seen.add(it) } }
        try {
            oldSession.workstreams.show()
            assertTrue("old account answer never arrived", answered.await(5, TimeUnit.SECONDS))

            armed.set(true)
            auth.signOut()
            release.countDown()
            delay(200)

            assertTrue("AccountSession must record the isolated teardown failure", "account session close failed" in debug.messages(Category.Auth))
            assertTrue(
                "old account answer must never publish",
                seen.none { state -> state is CloudState.Loaded && state.value.any { it.title?.value == "Harbor" } },
            )
            auth.signInWithApiKey("new")
            val nextSession = checkNotNull(sessions.current.value)
            nextSession.workstreams.show()
            assertEquals(listOf("Lantern"), nextSession.workstreams.loaded().map { it.title?.value })
            assertEquals(listOf("first Bearer old", "first Bearer new"), asks.toList())
            nextSession.close(purgeStorage = false)
        } finally {
            release.countDown()
            collector.cancel()
        }

        // Part 2: expiry with throwing FirstTurnStorage.save() before workstreams closes.
        asks.clear()
        val relay = holdingRelayServer()
        val expiryAnswered = CountDownLatch(1)
        val releaseExpiry = CountDownLatch(1)
        val expiryClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (chain.request().headers["Authorization"] == "Bearer $oldToken") {
                    expiryAnswered.countDown()
                    check(releaseExpiry.await(5, TimeUnit.SECONDS)) { "expiry response gate never released" }
                }
                response
            }
            .build()
        val expiryDebug = RecordingDebugLog()
        val expiryArmed = AtomicBoolean(false)
        val throwingTurns = object : FirstTurnStorage {
            private var saved = emptyList<FirstTurn>()
            override fun load(): List<FirstTurn> = saved
            override fun save(turns: List<FirstTurn>): Boolean {
                if (expiryArmed.get()) throw IllegalStateException("first-turn pause write failed")
                saved = turns
                return true
            }
        }
        var now = 1_790_000_000_000L
        val relayBase = relay.url("/").toString().removeSuffix("/")
        val relayClient = OkHttpClient()
        val (expiryAuth, expirySessions, _) = sessionHarness(
            Credential.WorkOs(oldToken, "old-refresh", now + 120_000),
            expiryClient,
            expiryDebug,
            storage = AccountStorage(firstTurns = throwingTurns, unread = UnreadStorage.Memory()),
            foreground = MutableStateFlow(true),
            restFor = { FactoryRest(it, relayClient, relayBase) },
            now = { now },
        )
        val expiredSession = checkNotNull(expirySessions.current.value)
        val expirySeen = CopyOnWriteArrayList<CloudState<List<Workstream>>>()
        val expiryCollector = inline.launch { expiredSession.workstreams.state.collect { expirySeen.add(it) } }
        try {
            withTimeout(5.seconds) { expiredSession.machines.readyConnections.first { MachineId("box") in it } }
            assertTrue(expiredSession.chats.create("box", "/repo", firstMessage = "Draft"))
            expiredSession.workstreams.show()
            assertTrue("expiring account answer never arrived", expiryAnswered.await(5, TimeUnit.SECONDS))

            now += 90_000
            expiryArmed.set(true)
            expiryAuth.freshCredential(forceRefresh = false)
            releaseExpiry.countDown()
            delay(200)

            assertTrue("expired session must be marked closed", expiredSession.isClosed)
            assertTrue("expiry must isolate chats teardown failure", "account session close failed" in expiryDebug.messages(Category.Auth))
            assertTrue(
                "expired account answer must never publish",
                expirySeen.none { state -> state is CloudState.Loaded && state.value.any { it.title?.value == "Harbor" } },
            )
            expiryArmed.set(false)
            expiryAuth.signInWithApiKey("new")
            val nextSession = checkNotNull(expirySessions.current.value)
            nextSession.workstreams.show()
            assertEquals(listOf("Lantern"), nextSession.workstreams.loaded().map { it.title?.value })
            assertEquals(listOf("first Bearer $oldToken", "first Bearer new"), asks.filterNot { it.startsWith("first null") })
            nextSession.close(purgeStorage = false)
        } finally {
            releaseExpiry.countDown()
            expiryCollector.cancel()
            relay.close()
        }
        Unit
    }

    @Test
    fun anUnconfinedCollectorCallingSignOutDuringRefreshDoesNotDeadlockWithSignOut() {
        val vault = MemoryVault(Credential.ApiKey("old"))
        val lifecycle = TestLifecycle()
        val auth = AuthController(vault = vault, workOs = WorkOsAuth(OkHttpClient()), validate = {}, scope = inline, lifecycle = lifecycle)
        val repo = steppedRepo(auth)
        val inCollector = CountDownLatch(1)
        val holdingSession = CountDownLatch(1)
        val firstSignOut = AtomicBoolean(true)
        lifecycle.onOut = {
            if (firstSignOut.compareAndSet(true, false)) {
                holdingSession.countDown()
                check(inCollector.await(5, TimeUnit.SECONDS)) { "collector did not enter refresh" }
            }
            repo.close()
        }
        repo.show()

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
        assertEquals(CloudState.Loading, repo.value)
        assertEquals(false, repo.isRefreshing)
    }

    @Test
    fun noObserverSeesOldAccountDataOnceAuthStateIsSignedOut() = runBlocking {
        val lifecycle = TestLifecycle()
        val auth = account("old", lifecycle = lifecycle)
        val reachedListener = CountDownLatch(1)
        val allowFeed = CountDownLatch(1)
        val armed = AtomicBoolean(false)

        val loadEntered = CountDownLatch(1)
        val releaseLoad = CompletableDeferred<Unit>()
        val feed = CloudFeed(scope, auth, OkHttpClient(), server.url("/").toString().removeSuffix("/"), DebugLog.None, 1.hours, "workstreams") {
            loadEntered.countDown()
            releaseLoad.await()
            "Harbor"
        }
        lifecycle.onOut = {
            if (armed.get()) {
                reachedListener.countDown()
                check(allowFeed.await(5, TimeUnit.SECONDS)) { "signOut lifecycle never released" }
            }
            feed.close()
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
                if (authState !is AuthState.SignedIn && feed.value is CloudState.Loaded) {
                    leaked += "auth=$authState feed=${feed.value}"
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
        assertEquals(CloudState.Loading, feed.value)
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
                        stateAtHideCancel.set(hideFeed.value)
                        refreshingAtHideCancel.set(hideFeed.isRefreshing)
                    }
                    secondLoadStarted.countDown()
                }
            }
        }
        val hide = hideFeed.show()
        withTimeout(5.seconds) { hideFeed.state.first { it == CloudState.Loaded("Harbor") } }
        hideFeed.refresh()
        assertTrue(secondLoadStarted.await(5, TimeUnit.SECONDS))
        assertEquals(true, hideFeed.isRefreshing)

        hide()
        assertEquals(CloudState.Loaded("Harbor"), stateAtHideCancel.get())
        assertEquals(false, refreshingAtHideCancel.get())
    }

    @Test
    fun aSignOutCommitsLoadingBeforeCancellingThePass() = runBlocking {
        val lifecycle = TestLifecycle()
        val auth = account("old", lifecycle = lifecycle)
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
                        stateAtSignOutCancel.set(signOutFeed.value)
                    }
                    signOutLoadStarted.countDown()
                }
            }
        }
        lifecycle.onOut = { signOutFeed.close() }
        signOutFeed.show()
        withTimeout(5.seconds) { signOutFeed.state.first { it == CloudState.Loaded("Harbor") } }
        signOutFeed.refresh()
        assertTrue(signOutLoadStarted.await(5, TimeUnit.SECONDS))

        auth.signOut()
        assertEquals(CloudState.Loading, stateAtSignOutCancel.get())
        assertEquals(CloudState.Loading, signOutFeed.value)
    }

    /**
     * What a FIFO collector of a shown feed gets when [change] runs after the old account's list commits. With
     * [wakeRunFirst] the collector takes the old list before the change, otherwise its wake is still queued.
     */
    private fun seenAcross(wakeRunFirst: Boolean, change: (AuthController) -> Unit): List<String> {
        val lifecycle = TestLifecycle()
        val auth = account("old", lifecycle = lifecycle)
        val seen = CopyOnWriteArrayList<String>()
        var collector: Job? = null
        var active: CloudFeed<String>? = steppedFeed(auth) { if (auth.who() == "new") "Lantern" else "Harbor" }.also { feed ->
            collector = observing.launch { feed.state.collect { seen += "$it as ${auth.who()}" } }
        }
        lifecycle.onOut = {
            active?.close()
            active = null
        }
        lifecycle.onIn = { _, credentials ->
            collector?.cancel()
            val next = steppedFeed(credentials) { if (auth.who() == "new") "Lantern" else "Harbor" }
            active = next
            next.show()
            collector = observing.launch {
                next.state.collect { if (it !is CloudState.Loading) seen += "$it as ${auth.who()}" }
            }
        }
        drainObservers()
        checkNotNull(active).show()
        settle()
        if (wakeRunFirst) observers.runNext()

        change(auth)
        settle()
        drainObservers()
        return seen
    }

    @Test
    fun aCollectorWokenBeforeASignOutReadsTheStateOnItsOwnTurn() {
        assertEquals(
            listOf("Loading as old", "Loaded(value=Harbor) as old", "Loading as nobody"),
            seenAcross(wakeRunFirst = true) { it.signOut() },
        )
    }

    @Test
    fun aCollectorWokenBeforeASignInWithAnotherKeyNeverGetsTheOldAccount() {
        assertEquals(
            listOf("Loading as old", "Loaded(value=Harbor) as old", "Loaded(value=Lantern) as new"),
            seenAcross(wakeRunFirst = true) {
                it.signOut()
                it.signInWithApiKey("new")
            },
        )
    }

    @Test
    fun aCollectorWhoseWakeIsStillQueuedAtASignOutNeverGetsTheOldList() {
        assertEquals(listOf("Loading as old"), seenAcross(wakeRunFirst = false) { it.signOut() })
    }

    @Test
    fun aCollectorWhoseWakeIsStillQueuedAtASignInWithAnotherKeyGetsOnlyTheNewList() {
        assertEquals(
            listOf("Loading as old", "Loaded(value=Lantern) as new"),
            seenAcross(wakeRunFirst = false) {
                it.signOut()
                it.signInWithApiKey("new")
            },
        )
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
        val lifecycle = TestLifecycle()
        var active: WorkstreamsRepository? = null
        lifecycle.onIn = { _, credentials -> active = repo(credentials = credentials).also { it.show() } }
        lifecycle.onOut = { active?.close(); active = null }
        val auth = account(lifecycle = lifecycle)
        val first = checkNotNull(active)
        first.loaded()
        first.refresh()
        assertTrue(heldAsked.await(5, TimeUnit.SECONDS))

        auth.signOut()
        assertEquals(CloudState.Loading, first.value)
        auth.signInWithApiKey("old")

        try {
            assertEquals(listOf("Alpha"), checkNotNull(active).loaded().map { it.title?.value })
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
