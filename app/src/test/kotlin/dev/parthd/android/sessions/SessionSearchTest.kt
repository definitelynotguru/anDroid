package dev.parthd.android.sessions

import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachinePrefsStorage
import dev.parthd.android.machines.MachinesRepository
import dev.parthd.protocol.BackoffPolicy
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.SearchSessionsResult
import dev.parthd.protocol.SessionHost
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionSearchResult
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SessionSearchTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun hits(vararg sessions: Triple<String, String, Long>) = """{"query":"flaky","sessions":[${
        sessions.joinToString(",") { (id, title, at) ->
            """{"sessionId":"$id","title":"$title","updatedAt":$at,"hits":[{"docId":"d","kind":"message_text","messageRole":"user","snippets":["  why is the build flaky  ","second"]}]}"""
        }
    }]}"""

    private val box1 = MachineId("box-1")
    private val box2 = MachineId("box-2")
    private val box1Daemon = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("s1", "Fix CI", 1_000L), Triple("s2", "Old chat", 100L))))
    private val box2Daemon = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("s9", "Flaky deploy", 500L))))

    private fun connect(daemon: ScriptedDaemon): ReadyStretch = runBlocking { daemons.connect(daemon) }

    private fun search(vararg machines: Pair<MachineId, ScriptedDaemon>): SessionSearch =
        SessionSearch(scope, MutableStateFlow(machines.associate { (id, daemon) -> id to connect(daemon) }))

    private suspend fun SessionSearch.done(predicate: (SearchState.Results) -> Boolean = { true }): SearchState.Results =
        state.await { it is SearchState.Results && it.searching.isEmpty() && predicate(it) } as SearchState.Results

    private fun ScriptedDaemon.searches() = calls.count { it.first == SEARCH }

    @Test
    fun aSnippetWithNoSpaceBeforeItsMatchCutsTheLeadMidWord() {
        val snippet = snippetOf("a/very/long/path/with/no/spaces/<mark>flaky</mark>")
        assertEquals("…ong/path/with/no/spaces/flaky", snippet.text)
        assertEquals(listOf("flaky"), snippet.marks.map { snippet.text.substring(it.first, it.last + 1) })
    }

    @Test
    fun aSnippetWhoseMatchEndsInASpaceKeepsItsMarksInsideItsText() {
        val short = snippetOf("the build is <mark>flaky </mark>")
        assertEquals("the build is flaky", short.text)
        assertEquals(listOf("flaky"), short.marks.map { short.text.substring(it.first, it.last + 1) })
        val cut = snippetOf("a much longer lead before the build is <mark>flaky </mark>")
        assertTrue(cut.marks.all { it.first >= 0 && it.last < cut.text.length })
        assertEquals(listOf("flaky"), cut.marks.map { cut.text.substring(it.first, it.last + 1) })
    }

    @Test
    fun aSnippetKeepsTheUnderscoresOfCodeIdentifiers() {
        assertEquals("call __init__ on snake__case", snippetOf("call `__init__` on **snake__case**").text)
    }

    @Test
    fun everyReadyMachineIsSearchedAndTheNewestMatchComesFirst() = runBlocking {
        val search = search(box1 to box1Daemon, box2 to box2Daemon)
        search.search("  flaky ")

        val done = search.done { it.matches.size == 3 }
        assertEquals(listOf("s1", "s9", "s2"), done.matches.map { it.sessionId })
        assertEquals(listOf(box1, box2, box1), done.matches.map { it.machineId })
        assertEquals("why is the build flaky", done.matches.first().snippet?.text)
        assertEquals("flaky", box1Daemon.calls.single { it.first == SEARCH }.second.getValue("query").jsonPrimitive.content)
        assertEquals(setOf(box1, box2), done.asked)
        assertEquals(emptySet<MachineId>(), done.failed)
    }

    @Test
    fun aMachineThatFailsIsNamedAndTheOthersStillShow() = runBlocking {
        val broken = ScriptedDaemon("[]", failing = setOf(SEARCH))
        val search = search(box1 to box1Daemon, box2 to broken)
        search.search("flaky")

        val done = search.done()
        assertEquals(setOf(box2), done.failed)
        assertEquals(listOf("s1", "s2"), done.matches.map { it.sessionId })
    }

    @Test
    fun theMachineFilterAsksOnlyThatMachineAndTheSameSearchIsNotRepeated() = runBlocking {
        val search = search(box1 to box1Daemon, box2 to box2Daemon)
        search.search("flaky", setOf(box2))
        search.done()
        search.search("flaky", setOf(box2))
        delay(200)

        assertEquals(0, box1Daemon.searches())
        assertEquals(1, box2Daemon.searches())
    }

    @Test
    fun aSlowAnswerToAnOlderQueryNeverReplacesTheNewerOne() = runBlocking {
        val slow = CountDownLatch(1)
        box1Daemon.deferUntil = { _, params -> slow.takeIf { params["query"]?.toString() == "\"flak\"" } }
        val search = search(box1 to box1Daemon)
        search.search("flak")
        withTimeout(5_000) { while (box1Daemon.searches() == 0) delay(10) }
        search.search("flaky")
        assertEquals("flaky", search.done().query)
        slow.countDown()
        delay(300)
        assertEquals("flaky", (search.state.value as SearchState.Results).query)
        assertEquals(listOf("s1", "s2"), (search.state.value as SearchState.Results).matches.map { it.sessionId })
    }

    @Test
    fun aMatchWithoutATimeSortsLast() = runBlocking {
        val noTime = ScriptedDaemon(
            "[]",
            answers = mapOf(SEARCH to """{"query":"flaky","sessions":[{"sessionId":"s0","title":"Undated","hits":[]},{"sessionId":"s5","title":"Dated","updatedAt":5,"hits":[]}]}"""),
        )
        val search = search(box1 to noTime)
        search.search("flaky")
        val done = search.done()
        assertEquals(listOf("s5", "s0"), done.matches.map { it.sessionId })
        assertEquals(null, done.matches.last().snippet?.text)
    }

    @Test
    fun theSameQueryOnOtherMachinesAsksAgain() = runBlocking {
        val search = search(box1 to box1Daemon, box2 to box2Daemon)
        search.search("flaky", setOf(box2))
        search.done()
        search.search("flaky", null)
        val done = search.done { it.matches.size == 3 }
        assertEquals(setOf(box1, box2), done.matches.map { it.machineId }.toSet())
        assertEquals(1, box1Daemon.searches())
    }

    @Test
    fun aBlankQueryShowsTheListAgain() = runBlocking {
        val search = search(box1 to box1Daemon)
        search.search("flaky")
        search.done()
        search.search("   ")
        assertEquals(SearchState.Idle, search.state.value)
    }

    @Test
    fun aMachineThatBecomesReadyMidQueryIsSearched() = runBlocking {
        val ready = MutableStateFlow(mapOf(box1 to connect(box1Daemon)))
        val search = SessionSearch(scope, ready)
        search.search("flaky")
        search.done { it.matches.size == 2 }

        ready.value = ready.value + (box2 to connect(box2Daemon))
        val done = search.done { it.matches.size == 3 }
        assertEquals(listOf("s1", "s9", "s2"), done.matches.map { it.sessionId })
        assertEquals(setOf(box1, box2), done.asked)
        assertEquals(1, box1Daemon.searches())
        assertEquals(1, box2Daemon.searches())
    }

    @Test
    fun withNoReadyMachineNothingIsAskedUntilOneIsReady() = runBlocking {
        val ready = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val search = SessionSearch(scope, ready)
        search.search("flaky")
        assertEquals(SearchState.Results("flaky"), search.state.value)

        ready.value = mapOf(box1 to connect(box1Daemon))
        assertEquals(listOf("s1", "s2"), search.done { it.matches.isNotEmpty() }.matches.map { it.sessionId })
    }

    @Test
    fun aReconnectedMachineIsSearchedAgainAndReplacesItsOldMatches() = runBlocking {
        val ready = MutableStateFlow(mapOf(box1 to connect(box1Daemon)))
        val search = SessionSearch(scope, ready)
        search.search("flaky")
        search.done { it.matches.size == 2 }

        val again = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("s4", "New chat", 2_000L))))
        ready.value = mapOf(box1 to connect(again))
        val done = search.done { it.matches.size == 1 }
        assertEquals(listOf("s4"), done.matches.map { it.sessionId })
        assertEquals(1, again.searches())
    }

    @Test
    fun retryAsksAgainAfterAFailure() = runBlocking {
        val flaky = ScriptedDaemon("[]", failing = setOf(SEARCH), answers = mapOf(SEARCH to hits(Triple("s9", "Flaky deploy", 500L))))
        val search = search(box2 to flaky)
        search.search("flaky")
        assertEquals(setOf(box2), search.done().failed)
        search.search("flaky")
        delay(200)
        assertEquals(1, flaky.searches())

        flaky.failing = emptySet()
        search.retry()
        val done = search.done { it.matches.isNotEmpty() }
        assertEquals(emptySet<MachineId>(), done.failed)
        assertEquals(listOf("s9"), done.matches.map { it.sessionId })
        assertEquals(2, flaky.searches())
    }

    @Test
    fun eachMachineShowsItsMatchesWithoutWaitingForASlowOne() = runBlocking {
        val stalled = CountDownLatch(1)
        box2Daemon.deferUntil = { method, _ -> stalled.takeIf { method == SEARCH } }
        val search = search(box1 to box1Daemon, box2 to box2Daemon)
        search.search("flaky")

        val partial = search.state.await { it is SearchState.Results && it.matches.isNotEmpty() } as SearchState.Results
        assertEquals(listOf("s1", "s2"), partial.matches.map { it.sessionId })
        assertEquals(setOf(box2), partial.searching)
        stalled.countDown()
        assertEquals(listOf("s1", "s9", "s2"), search.done().matches.map { it.sessionId })
    }

    @Test
    fun aMachineThatAnswersTheLimitIsMarkedCapped() = runBlocking {
        val full = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(*Array(SessionSearch.LIMIT_SESSIONS) { Triple("s$it", "Chat $it", it.toLong()) })))
        val search = search(box1 to full, box2 to box2Daemon)
        search.search("flaky")
        val done = search.done { it.matches.size == SessionSearch.LIMIT_SESSIONS + 1 }
        assertEquals(setOf(box1), done.capped)
    }

    @Test
    fun aRealDaemonsFractionalTimeAndMarkedSnippetAreRead() = runBlocking {
        val real = ScriptedDaemon(
            "[]",
            answers = mapOf(SEARCH to """{"query":"flaky","sessions":[{"sessionId":"s1","title":"Fix CI","updatedAt":1793031051857.0483,"jsonlPath":"/x.jsonl","hits":[{"docId":"d","kind":"message_text","messageRole":"user","snippets":["a <mark>flaky</mark> build"]}]}]}"""),
        )
        val search = search(box1 to real)
        search.search("flaky")
        val done = search.done()
        assertEquals(emptySet<MachineId>(), done.failed)
        assertEquals(listOf(1_793_031_051_857L), done.matches.map { it.updatedAt })
        assertEquals("a flaky build", done.matches.single().snippet?.text)
    }

    @Test
    fun aSnippetComesOnlyFromUserOrAssistantTextAndAToolOnlyMatchShowsItsTitleAlone() = runBlocking {
        // Hit kinds and order as droid 1.7.0 answered a search for "Stopwatch".
        val toolCall = """{"docId":"s1:tool_use:m1:t1","kind":"tool_use","snippets":["{\\\"command\\\":\\\"cat <mark>stopwatch</mark>.py\\\"}"]}"""
        val toolOutput = """{"docId":"s1:tool_result:m2:t1","kind":"tool_result","snippets":["v.setMergedMcpConfigs(q),await v.<mark>stopWatching</mark>()}let T=await S"]}"""
        val assistant = """{"docId":"s1:message_text:m3:0","kind":"message_text","messageRole":"assistant","snippets":["Done. Added the <mark>stopwatch</mark> with one test."]}"""
        val real = ScriptedDaemon(
            "[]",
            answers = mapOf(
                SEARCH to """{"query":"stopwatch","sessions":[
                    |{"sessionId":"s1","title":"Add stopwatch","updatedAt":2,"hits":[$toolCall,$toolOutput,$assistant]},
                    |{"sessionId":"s2","title":"Read the bundle","updatedAt":1,"hits":[$toolOutput,$toolCall]}]}""".trimMargin().replace("\n", ""),
            ),
        )
        val search = search(box1 to real)
        search.search("stopwatch")
        val done = search.done()
        assertEquals(listOf("Add stopwatch", "Read the bundle"), done.matches.map { it.title })
        assertEquals("Done. Added the stopwatch with one test.", done.matches[0].snippet?.text)
        assertEquals(null, done.matches[1].snippet)
    }

    @Test
    fun aLateAnswerAfterClearLeavesTheListShown() = runBlocking {
        val held = CountDownLatch(1)
        box1Daemon.deferUntil = { method, _ -> held.takeIf { method == SEARCH } }
        val search = search(box1 to box1Daemon)
        search.search("flaky")
        withTimeout(5_000) { while (box1Daemon.searches() == 0) delay(10) }
        search.clear()
        held.countDown()
        delay(300)
        assertEquals(SearchState.Idle, search.state.value)
    }

    @Test
    fun aBlankTitleIsNullAndTheFirstNonBlankSnippetIsUsed() = runBlocking {
        val blank = ScriptedDaemon(
            "[]",
            answers = mapOf(SEARCH to """{"query":"flaky","sessions":[{"sessionId":"s1","title":"  ","updatedAt":5,"hits":[{"docId":"a","kind":"message_text","messageRole":"user","snippets":["  "]},{"docId":"b","kind":"message_text","messageRole":"user","snippets":["", "  the flaky one  "]}]}]}"""),
        )
        val search = search(box1 to blank)
        search.search("flaky")
        val match = search.done().matches.single()
        assertEquals(null, match.title)
        assertEquals("the flaky one", match.snippet?.text)
    }

    @Test
    fun aMachineThatReconnectsOnTheSameConnectionIsSearchedAgain() = runBlocking {
        val connection = connect(box1Daemon)
        val ready = MutableStateFlow(mapOf(box1 to connection))
        val search = SessionSearch(scope, ready)
        search.search("flaky")
        search.done { it.matches.size == 2 }

        ready.value = emptyMap()
        delay(200)
        ready.value = mapOf(box1 to connection)
        withTimeout(5_000) { while (box1Daemon.searches() < 2) delay(10) }
        assertEquals(listOf("s1", "s2"), search.done { it.matches.size == 2 }.matches.map { it.sessionId })
    }

    @Test
    fun aSameConnectionReconnectWithoutAMissingMapEntryIsSearchedAgain() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("s1", "Fix CI", 1_000L))))
        val first = daemons.connect(daemon, sockets = 2)
        val ready = MutableStateFlow(mapOf(MachineId("box") to first))
        val search = SessionSearch(scope, ready)
        search.search("flaky")
        search.done { it.matches.size == 1 }

        checkNotNull(daemon.socket).close(1001, "drop")
        val second = first.connection.readyStretch.await { it != null && it !== first }!!
        ready.value = mapOf(MachineId("box") to second)
        withTimeout(5_000) { while (daemon.searches() < 2) delay(10) }
        assertEquals(listOf("s1"), search.done { it.matches.size == 1 }.matches.map { it.sessionId })
    }

    @Test
    fun aSameConnectionReconnectThroughMachinesRepositorySearchesAgain() = runBlocking {
        val machineId = "box-1"
        val searches = AtomicInteger()
        val sockets = java.util.concurrent.CopyOnWriteArrayList<WebSocket>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val ws = server.url("/").toString().removeSuffix("/").replace("http", "ws")
                return when (path) {
                    "/api/v0/computers" -> MockResponse.Builder()
                        .body("""{"computers":[{"id":"$machineId","name":"box","providerType":"byom","status":"active","relayClientUrl":"$ws/relay/$machineId","remoteUser":"user"}]}""")
                        .addHeader("Content-Type", "application/json")
                        .build()
                    "/relay/$machineId" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                            sockets += webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
                            val id = frame["id"]?.jsonPrimitive?.content
                            when (frame["method"]?.jsonPrimitive?.content) {
                                "relay.authenticate" -> webSocket.send("""{"type":"relay.auth_ok","clientId":"c1"}""")
                                "daemon.authenticate" -> webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","result":{"userId":"u1","orgId":"o1"}}""")
                                SEARCH -> {
                                    searches.incrementAndGet()
                                    webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","result":${hits(Triple("s1", "Fix CI", 1_000L))}}""")
                                }
                            }
                        }
                    }).build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        server.start()
        val client = OkHttpClient()
        val base = server.url("/").toString().removeSuffix("/")
        val prefs = object : MachinePrefsStorage {
            private val map = mutableMapOf<MachineId, MachinePrefs>()
            override fun load(): Map<MachineId, MachinePrefs> = map.toMap()
            override fun save(machineId: MachineId, prefs: MachinePrefs) { map[machineId] = prefs }
        }
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val repo = MachinesRepository(
            scope = repoScope,
            client = client,
            credentials = CredentialSource { Credential.ApiKey("test-key") },
            prefsStorage = prefs,
            restFor = { FactoryRest(it, client, base) },
            requests = ApprovalsBroker(),
            backoff = BackoffPolicy(baseMillis = 20, capMillis = 50),
        )
        try {
            repo.setForeground(true)
            val key = MachineId(machineId)
            val first = repo.readyConnections.await { it[key] != null }[key]!!
            val search = SessionSearch(scope, repo.readyConnections)
            search.search("flaky")
            search.done { it.matches.size == 1 }
            assertEquals(1, searches.get())

            sockets.first().close(1001, "drop")
            val second = repo.readyConnections.await { it[key] != null && it[key] !== first }[key]!!
            assertTrue("same DaemonConnection must be reused across socket reconnect", first.connection === second.connection)
            assertTrue("reconnected ReadyStretch must be a distinct instance", first !== second)
            withTimeout(5_000) { while (searches.get() < 2) delay(10) }
            assertEquals(listOf("s1"), search.done { it.matches.size == 1 }.matches.map { it.sessionId })
        } finally {
            repo.close()
            withTimeout(5_000) { repo.machines.await { it.isEmpty() } }
            sockets.forEach { it.close(1000, null) }
            repoScope.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            server.close()
        }
    }

    @Test
    fun aMachineThatStopsBeingReadyBeforeItAnswersIsNamedAsFailed() = runBlocking {
        val held = CountDownLatch(1)
        box1Daemon.deferUntil = { method, _ -> held.takeIf { method == SEARCH } }
        val ready = MutableStateFlow(mapOf(box1 to connect(box1Daemon), box2 to connect(box2Daemon)))
        val search = SessionSearch(scope, ready)
        search.search("flaky")
        search.state.await { it is SearchState.Results && it.matches.isNotEmpty() }

        ready.value = ready.value - box1
        val done = search.done()
        held.countDown()
        assertEquals(setOf(box1), done.failed)
        assertEquals(listOf("s9"), done.matches.map { it.sessionId })
    }

    @Test
    fun anExpiredSessionClearsTheSearchSoTheNextAccountStartsBlank() = runBlocking {
        val ready = MutableStateFlow(mapOf(box1 to connect(box1Daemon)))
        val oldSearch = SessionSearch(scope, ready)
        oldSearch.search("flaky")
        oldSearch.done { it.matches.size == 2 }

        oldSearch.close()
        assertEquals(SearchState.Idle, oldSearch.state.value)
        ready.value = emptyMap()
        val nextReady = MutableStateFlow(mapOf(box2 to connect(box2Daemon)))
        val nextSearch = SessionSearch(scope, nextReady)
        delay(300)
        assertEquals(SearchState.Idle, oldSearch.state.value)
        assertEquals(SearchState.Idle, nextSearch.state.value)
        assertEquals(0, box2Daemon.searches())
    }

    @Test
    fun anAnswerThatLandsAfterItsMachineDroppedAndReturnedIsIgnored() = runBlocking {
        val paused = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val pauseOnce = AtomicBoolean(true)
        val debug = object : DebugLog {
            override fun record(category: Category, message: String, machine: String?, data: JsonObject?, error: Throwable?) {
                if (message == "search_sessions ok" && pauseOnce.getAndSet(false)) {
                    paused.countDown()
                    resume.await()
                }
            }

            override fun addSecret(secret: String) = Unit

            override fun redact(text: String) = text
        }
        val second = CountDownLatch(1)
        val asks = AtomicInteger()
        box1Daemon.deferUntil = { method, _ -> second.takeIf { method == SEARCH && asks.incrementAndGet() == 2 } }
        val connection = connect(box1Daemon)
        val ready = MutableStateFlow(mapOf(box1 to connection))
        val search = SessionSearch(scope, ready, debug)
        search.search("flaky")
        assertTrue(paused.await(5, TimeUnit.SECONDS))

        ready.value = emptyMap()
        search.state.await { it is SearchState.Results && box1 in it.failed }
        ready.value = mapOf(box1 to connection)
        withTimeout(5_000) { while (box1Daemon.searches() < 2) delay(10) }
        resume.countDown()
        delay(300)
        val shown = search.state.value as SearchState.Results
        assertEquals(setOf(box1), shown.searching)
        assertEquals(emptyList<String>(), shown.matches.map { it.sessionId })

        second.countDown()
        assertEquals(listOf("s1", "s2"), search.done { it.matches.isNotEmpty() }.matches.map { it.sessionId })
    }

    @Test
    fun aRenamedMatchShowsItsNewTitleAndAnArchivedOneStaysOutOfLaterAnswers() = runBlocking {
        val search = search(box1 to box1Daemon, box2 to box2Daemon)
        search.search("flaky")
        search.done { it.matches.size == 3 }

        search.renamed(SessionKey(box1, "s1"), "Fix CI for good")
        assertEquals(listOf("Fix CI for good", "Flaky deploy", "Old chat"), (search.state.value as SearchState.Results).matches.map { it.title })
        search.archived(SessionKey(box1, "s2"), "2026-10-27T13:53:20.664Z")
        assertEquals(listOf("s1", "s9"), (search.state.value as SearchState.Results).matches.map { it.sessionId })

        search.retry()
        assertEquals(listOf("s1", "s9"), search.done { box1Daemon.searches() == 2 && box2Daemon.searches() == 2 }.matches.map { it.sessionId })
        search.archived(SessionKey(box1, "s2"), null)
        search.retry()
        assertEquals(listOf("s1", "s9", "s2"), search.done { box1Daemon.searches() == 3 && it.matches.size == 3 }.matches.map { it.sessionId })
    }

    @Test
    fun reconnectingAMachineClearsStaleArchivedHiddenEntriesForThatMachineOnly() = runBlocking {
        val firstBox1 = connect(box1Daemon)
        val firstBox2 = connect(box2Daemon)
        val ready = MutableStateFlow(mapOf(box1 to firstBox1, box2 to firstBox2))
        val search = SessionSearch(scope, ready)
        try {
            search.search("flaky")
            search.done { it.matches.size == 3 }

            search.archived(SessionKey(box1, "s2"), "2026-10-27T13:53:20.664Z")
            search.archived(SessionKey(box2, "s9"), "2026-10-27T13:53:20.664Z")
            assertEquals(listOf("s1"), (search.state.value as SearchState.Results).matches.map { it.sessionId })

            // Active search: box1 reconnects on a new ReadyStretch and unarchived s2 reappears while box2's s9 stays hidden.
            ready.value = mapOf(box2 to firstBox2)
            search.state.await { it is SearchState.Results && box1 !in it.searching }
            ready.value = mapOf(box1 to connect(box1Daemon), box2 to firstBox2)
            val afterActiveReconnect = search.done { box1Daemon.searches() == 2 && it.matches.size == 2 }
            assertEquals(listOf("s1", "s2"), afterActiveReconnect.matches.map { it.sessionId })

            // Idle search: archiving s2, clearing Search, disconnecting & reconnecting box1 must still clear hidden.
            search.archived(SessionKey(box1, "s2"), "2026-10-27T14:00:00.000Z")
            search.clear()
            ready.value = mapOf(box2 to firstBox2)
            ready.value = mapOf(box1 to connect(box1Daemon), box2 to firstBox2)
            search.search("flaky")
            val afterIdleReconnect = search.done { box1Daemon.searches() == 3 && it.matches.size == 2 }
            assertEquals(listOf("s1", "s2"), afterIdleReconnect.matches.map { it.sessionId })
        } finally {
            search.close()
        }
    }

    @Test
    fun aClosedSearchIgnoresSearchRetryAndDelayedDaemonAnswers() = runBlocking {
        val held = CountDownLatch(1)
        box1Daemon.deferUntil = { method, _ -> held.takeIf { method == SEARCH } }
        val search = search(box1 to box1Daemon)
        search.search("flaky")
        withTimeout(5_000) { while (box1Daemon.searches() == 0) delay(10) }

        search.close()
        search.search("after")
        search.retry()
        held.countDown()
        delay(200)

        assertEquals(SearchState.Idle, search.state.value)
        assertEquals(1, box1Daemon.searches())
    }

    @Test
    fun concurrentRenamesKeepVisibleTitleAndHostedOverlayInSync() = runBlocking {
        val machine = Machine(
            id = MachineId("box-1"),
            name = "box-1",
            kind = Kind.BYOM,
            relayClientUrl = "",
            remoteUser = "dev",
            repoDirs = emptyList(),
            direct = null,
            mode = ConnectionMode.RELAY,
            hostId = "host-1",
        )
        val hosted = object : HostedSessionSearch {
            override suspend fun search(query: String, limit: Int): SearchSessionsResult =
                SearchSessionsResult(
                    query = query,
                    sessions = listOf(
                        SessionSearchResult(
                            sessionId = "s1",
                            title = NonBlankString("Original"),
                            updatedAt = 1_000L,
                            hits = emptyList(),
                        ),
                    ),
                )

            override suspend fun hostOf(sessionId: String): SessionHost =
                SessionHost(computerId = "box-1", hostId = "host-1")
        }
        val search = SessionSearch(
            scope = scope,
            connections = MutableStateFlow(emptyMap()),
            machines = MutableStateFlow(listOf(machine)),
            hosted = hosted,
        )
        search.search("flaky")
        search.done { it.matches.size == 1 }

        val jobs = List(8) { worker ->
            launch(Dispatchers.Default) {
                repeat(50) { step ->
                    search.renamed(SessionKey(box1, "s1"), "title-$worker-$step")
                }
            }
        }
        jobs.forEach { it.join() }

        val visibleTitle = (search.state.value as SearchState.Results).matches.single().title
        search.retry()
        val afterRetry = search.done { it.matches.size == 1 }.matches.single().title
        assertEquals(visibleTitle, afterRetry)
    }

    @Test
    fun daemonAndHostedHitsNeverFabricateMatchCount() = runBlocking {
        val cappedHits = (1..SessionSearch.LIMIT_HITS_PER_SESSION).joinToString(",") { i ->
            """{"docId":"d$i","kind":"message_text","messageRole":"user","snippets":["hit <mark>token</mark> $i"]}"""
        }
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                SEARCH to """{"query":"token","sessions":[""" +
                    """{"sessionId":"tool-only","title":"Tool only","updatedAt":4000,"hits":[""" +
                    """{"docId":"t1","kind":"tool_use","messageRole":"assistant","snippets":["tool token call"]},""" +
                    """{"docId":"t2","kind":"tool_result","messageRole":"user","snippets":["raw token output"]}""" +
                    """]},""" +
                    """{"sessionId":"spoken","title":"Spoken hits","updatedAt":3000,"hits":[""" +
                    """{"docId":"s1","kind":"message_text","messageRole":"user","snippets":["  ","first <mark>token</mark>","second <mark>token</mark>"]},""" +
                    """{"docId":"s2","kind":"tool_use","messageRole":"assistant","snippets":["ignored tool hit"]}""" +
                    """]},""" +
                    """{"sessionId":"capped","title":"Many hits","updatedAt":2000,"hits":[$cappedHits]}""" +
                    """]}""",
            ),
        )
        val search = search(box1 to daemon)
        search.search("token")
        val matches = search.done { it.matches.size == 3 }.matches.associateBy { it.sessionId }
        val requestParams = daemon.calls.first { it.first == SEARCH }.second
        assertEquals(SessionSearch.LIMIT_HITS_PER_SESSION, requestParams["limitHitsPerSession"]?.jsonPrimitive?.content?.toInt())
        assertEquals(null, matches.getValue("tool-only").matchCount)
        assertEquals(null, matches.getValue("tool-only").snippet)
        assertEquals(null, matches.getValue("spoken").matchCount)
        assertEquals("first token", matches.getValue("spoken").snippet?.text)
        assertEquals(null, matches.getValue("capped").matchCount)

        val hosted = object : HostedSessionSearch {
            override suspend fun search(query: String, limit: Int): SearchSessionsResult = SearchSessionsResult(
                query = query,
                sessions = listOf(
                    SessionSearchResult(
                        sessionId = "cloud-1",
                        title = NonBlankString("Hosted"),
                        updatedAt = 5000L,
                        hits = listOf(dev.parthd.protocol.SessionSearchHit("h1", "message_text", messageRole = "user", snippets = listOf("a <mark>token</mark>"))),
                    ),
                ),
            )

            override suspend fun hostOf(sessionId: String): SessionHost = SessionHost(computerId = "cloud-box")
        }
        val cloudMachine = Machine(MachineId("cloud-box"), "Cloud", Kind.MANAGED, "", "", emptyList(), null, ConnectionMode.RELAY)
        val cloudSearch = SessionSearch(scope = scope, connections = MutableStateFlow(emptyMap()), machines = MutableStateFlow(listOf(cloudMachine)), hosted = hosted)
        cloudSearch.search("token")
        val cloudMatch = cloudSearch.done { it.matches.size == 1 }.matches.single()
        assertEquals(null, cloudMatch.matchCount)
    }

    private companion object {
        const val SEARCH = "daemon.search_sessions"
    }
}
