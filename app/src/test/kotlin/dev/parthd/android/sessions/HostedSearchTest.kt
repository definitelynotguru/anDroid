package dev.parthd.android.sessions

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.FactoryRestException
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.SearchSessionsResult
import dev.parthd.protocol.SessionHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class HostedSearchTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private val listed = MutableStateFlow(
        listOf(
            Machine("cachyos", "cachyos", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY, hostId = "h-cachyos"),
            Machine("aevum", "aevum", Kind.MANAGED, "", "", emptyList(), null, ConnectionMode.RELAY, hostId = "h-aevum"),
        ),
    )

    private fun hits(vararg sessions: Triple<String, String, Long>) = """{"query":"flaky","sessions":[${
        sessions.joinToString(",") { (id, title, at) ->
            """{"sessionId":"$id","title":"$title","updatedAt":$at,"hits":[{"docId":"d","kind":"message_text","messageRole":"assistant","snippets":["…a <mark>flaky</mark> build…"]}]}"""
        }
    }]}"""

    private val cachyos = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("s1", "Fix CI", 1_000L))))
    private val aevum = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("s9", "Flaky deploy", 500L))))

    private fun connect(daemon: ScriptedDaemon): DaemonConnection = runBlocking { daemons.connect(daemon) }

    private class Cloud(var answer: String, val hosts: Map<String, SessionHost>) : HostedSessionSearch {
        val queries: MutableList<Pair<String, Int>> = Collections.synchronizedList(mutableListOf())
        val lookups: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var failing = false
        @Volatile var gate: CountDownLatch? = null
        @Volatile var hanging = false
        @Volatile var hungLookups = emptySet<String>()
        @Volatile var searchDelay = 0L
        @Volatile var lookupDelay = 0L

        /** Blocks the lookup thread without suspending, as a stalled response body read does. */
        @Volatile var heldLookups = emptyMap<String, CountDownLatch>()
        @Volatile var lookupArrived = emptyMap<String, CountDownLatch>()

        override suspend fun search(query: String, limit: Int): SearchSessionsResult {
            queries += query to limit
            if (hanging) awaitCancellation()
            delay(searchDelay)
            gate?.let { withContext(Dispatchers.IO) { it.await() } }
            if (failing) throw FactoryRestException(500, "{}")
            return FrameCodec.json.decodeFromString(SearchSessionsResult.serializer(), answer)
        }

        override suspend fun hostOf(sessionId: String): SessionHost {
            lookups += sessionId
            lookupArrived[sessionId]?.countDown()
            if (sessionId in hungLookups) awaitCancellation()
            heldLookups[sessionId]?.await()
            delay(lookupDelay)
            return hosts[sessionId] ?: throw IOException("HTTP 404")
        }
    }

    private val hosts = mapOf(
        "c1" to SessionHost(hostId = "h-aevum", computerId = "aevum"),
        "c2" to SessionHost(hostId = "h-aevum", computerId = null),
        "c3" to SessionHost(hostId = "h-elsewhere", computerId = null),
        "c4" to SessionHost(hostId = "h-cachyos", computerId = null),
    )

    private fun cloud(vararg sessions: Triple<String, String, Long>) = Cloud(hits(*sessions), hosts)

    private val usual get() = cloud(Triple("c1", "Deploy notes", 4_000L), Triple("c2", "Old deploy", 300L), Triple("c3", "Elsewhere", 9_000L), Triple("c4", "BYOM synced", 2_000L))

    private fun search(ready: MutableStateFlow<Map<String, DaemonConnection>>, cloud: Cloud) =
        SessionSearch(scope, ready, machines = listed, hosted = cloud)

    private suspend fun SessionSearch.done(predicate: (SearchState.Results) -> Boolean = { true }): SearchState.Results =
        state.await { it is SearchState.Results && it.searching.isEmpty() && predicate(it) } as SearchState.Results

    private fun ScriptedDaemon.searches() = calls.count { it.first == SEARCH }

    @Test
    fun aMachineWithNoReadyConnectionIsSearchedInTheCloudAndEachMatchLandsOnItsMachine() = runBlocking {
        val cloud = usual
        val search = search(MutableStateFlow(mapOf("cachyos" to connect(cachyos))), cloud)
        search.search(" flaky ")

        val done = search.done { it.matches.size == 3 }
        assertEquals(listOf("c1" to "aevum", "s1" to "cachyos", "c2" to "aevum"), done.matches.map { it.sessionId to it.machineId })
        assertEquals("…a flaky build…", done.matches.first().snippet?.text)
        assertEquals("Deploy notes", done.matches.first().title)
        assertEquals(4_000L, done.matches.first().updatedAt)
        assertEquals(listOf("flaky" to SessionSearch.HOSTED_LIMIT), cloud.queries)
        assertEquals(setOf("cachyos", "aevum"), done.asked)
        assertEquals(setOf("aevum"), done.onCloud)
        assertEquals(emptySet<String>(), done.failed)
        assertEquals(emptySet<String>(), done.capped)
    }

    @Test
    fun aQueryUnderThreeCharactersIsNotSentToTheCloud() = runBlocking {
        val cloud = usual
        val search = search(MutableStateFlow(mapOf("cachyos" to connect(cachyos))), cloud)
        search.search("fl")
        val done = search.done()
        delay(200)
        assertEquals(emptyList<Pair<String, Int>>(), cloud.queries)
        assertEquals(setOf("cachyos"), done.asked)
        assertEquals(emptySet<String>(), done.onCloud)
    }

    @Test
    fun theCloudKeepsItsMachinesSearchingUntilItAnswers() = runBlocking {
        val cloud = usual
        val gate = CountDownLatch(1)
        cloud.gate = gate
        val search = search(MutableStateFlow(emptyMap()), cloud)
        search.search("flaky")

        val waiting = search.state.value as SearchState.Results
        assertEquals(setOf("cachyos", "aevum"), waiting.asked)
        assertEquals(setOf("cachyos", "aevum"), waiting.searching)
        gate.countDown()
        val done = search.done()
        assertEquals(listOf("c1" to "aevum", "c4" to "cachyos", "c2" to "aevum"), done.matches.map { it.sessionId to it.machineId })
    }

    @Test
    fun aMachineThatBecomesReadyReplacesItsCloudMatchesWithItsDaemonsAnswer() = runBlocking {
        val cloud = usual
        val ready = MutableStateFlow<Map<String, DaemonConnection>>(emptyMap())
        val search = search(ready, cloud)
        search.search("flaky")
        search.done { it.matches.size == 3 }

        ready.value = mapOf("aevum" to connect(aevum))
        val done = search.done { aevum.searches() == 1 && it.matches.none { m -> m.sessionId == "c1" } }
        assertEquals(listOf("c4" to "cachyos", "s9" to "aevum"), done.matches.map { it.sessionId to it.machineId })
        assertEquals(setOf("cachyos"), done.onCloud)
        assertEquals(1, cloud.queries.size)
    }

    @Test
    fun aMachineThatStopsBeingReadyShowsItsCloudMatchesAgain() = runBlocking {
        val cloud = usual
        val ready = MutableStateFlow(mapOf("aevum" to connect(aevum)))
        val search = search(ready, cloud)
        search.search("flaky")
        search.done { it.matches.any { m -> m.sessionId == "s9" } && it.matches.any { m -> m.sessionId == "c4" } }

        ready.value = emptyMap()
        val done = search.done { it.matches.none { m -> m.sessionId == "s9" } }
        assertEquals(listOf("c1" to "aevum", "c4" to "cachyos", "c2" to "aevum"), done.matches.map { it.sessionId to it.machineId })
        assertEquals(setOf("cachyos", "aevum"), done.onCloud)
        assertEquals(emptySet<String>(), done.failed)
        assertEquals(1, cloud.queries.size)
    }

    @Test
    fun aFailedCloudSearchNamesEveryMachineItCoveredAndRetryAsksAgain() = runBlocking {
        val cloud = usual
        cloud.failing = true
        val search = search(MutableStateFlow(mapOf("cachyos" to connect(cachyos))), cloud)
        search.search("flaky")
        val failed = search.done { "aevum" in it.failed }
        assertEquals(setOf("aevum"), failed.failed)
        assertEquals(listOf("s1"), failed.matches.map { it.sessionId })

        cloud.failing = false
        search.retry()
        val done = search.done { it.matches.size == 3 }
        assertEquals(emptySet<String>(), done.failed)
        assertEquals(2, cloud.queries.size)
    }

    @Test
    fun aFailedLookupLeavesOutOnlyItsSession() = runBlocking {
        val cloud = cloud(Triple("c1", "Deploy notes", 4_000L), Triple("gone", "Deleted", 1L))
        val search = search(MutableStateFlow(emptyMap()), cloud)
        search.search("flaky")
        val done = search.done { it.matches.isNotEmpty() || it.failed.isNotEmpty() }
        assertEquals(emptySet<String>(), done.failed)
        assertEquals(listOf("c1" to "aevum"), done.matches.map { it.sessionId to it.machineId })
    }

    @Test
    fun aCloudSearchWhoseEveryLookupFailsNamesItsMachinesFailed() = runBlocking {
        val cloud = cloud(Triple("gone", "Deleted", 1L), Triple("lost", "Deleted too", 2L))
        val search = search(MutableStateFlow(emptyMap()), cloud)
        search.search("flaky")
        val done = search.done { it.failed.isNotEmpty() }
        assertEquals(setOf("cachyos", "aevum"), done.failed)
        assertEquals(emptyList<String>(), done.matches.map { it.sessionId })
    }

    @Test
    fun aLookupThatRunsOutOfTimeLeavesOutOnlyItsSession() = runBlocking {
        val cloud = usual
        cloud.hungLookups = setOf("c1")
        val search = SessionSearch(scope, MutableStateFlow(emptyMap()), timeout = 2.seconds, machines = listed, hosted = cloud, lookupTimeout = 300.milliseconds)
        search.search("flaky")
        val done = search.done { it.matches.isNotEmpty() || it.failed.isNotEmpty() }
        assertEquals(emptySet<String>(), done.failed)
        assertEquals(listOf("c4" to "cachyos", "c2" to "aevum"), done.matches.map { it.sessionId to it.machineId })
    }

    @Test
    fun theLookupsGetTheirOwnTimeAfterASlowSearch() = runBlocking {
        val cloud = usual
        cloud.searchDelay = 600
        cloud.lookupDelay = 600
        val search = SessionSearch(scope, MutableStateFlow(emptyMap()), timeout = 1.seconds, machines = listed, hosted = cloud, lookupTimeout = 1.seconds)
        search.search("flaky")
        val done = search.done { it.matches.isNotEmpty() || it.failed.isNotEmpty() }
        assertEquals(emptySet<String>(), done.failed)
        assertEquals(listOf("c1" to "aevum", "c4" to "cachyos", "c2" to "aevum"), done.matches.map { it.sessionId to it.machineId })
    }

    @Test
    fun aCloudSearchWhoseEveryLookupRunsOutNamesItsMachinesFailedWithoutWaitingForTheSearchTimeout() = runBlocking {
        val cloud = usual
        cloud.hungLookups = setOf("c1", "c2", "c3", "c4")
        val search = SessionSearch(scope, MutableStateFlow(emptyMap()), machines = listed, hosted = cloud, lookupTimeout = 300.milliseconds)
        search.search("flaky")
        val done = search.done { it.failed.isNotEmpty() }
        assertEquals(setOf("cachyos", "aevum"), done.failed)
        assertEquals(emptyList<SearchMatch>(), done.matches)
    }

    @Test
    fun aCloudAnswerAtTheLimitNamesEachMachineItCoveredAsCloudCapped() = runBlocking {
        val many = Array(SessionSearch.HOSTED_LIMIT) { Triple("x$it", "Chat $it", it.toLong()) }
        val cloud = Cloud(hits(*many), many.associate { it.first to SessionHost(hostId = "h-aevum") })
        val search = search(MutableStateFlow(mapOf("cachyos" to connect(cachyos))), cloud)
        search.search("flaky")
        val done = search.done { it.matches.size == SessionSearch.HOSTED_LIMIT + 1 }
        assertEquals(listOf("flaky" to SessionSearch.HOSTED_LIMIT), cloud.queries)
        assertEquals(setOf("aevum"), done.cloudCapped)
        assertEquals(emptySet<String>(), done.capped)
    }

    @Test
    fun aMachineThatBecomesReadyAfterACappedCloudAnswerLosesTheCloudCappedNote() = runBlocking {
        val many = Array(SessionSearch.HOSTED_LIMIT) { Triple("x$it", "Chat $it", it.toLong()) }
        val cloud = Cloud(hits(*many), many.associate { it.first to SessionHost(hostId = "h-aevum") })
        val ready = MutableStateFlow<Map<String, DaemonConnection>>(emptyMap())
        val search = search(ready, cloud)
        search.search("flaky")
        search.done { it.cloudCapped == setOf("cachyos", "aevum") }

        ready.value = mapOf("aevum" to connect(aevum))
        val done = search.done { aevum.searches() == 1 && it.matches.none { m -> m.sessionId == "x0" } }
        assertEquals(setOf("cachyos"), done.cloudCapped)
        assertEquals(listOf("s9" to "aevum"), done.matches.map { it.sessionId to it.machineId })
    }

    @Test
    fun aRenamedCloudMatchKeepsItsNewTitleWhenItsMachineShowsTheCloudAgain() = runBlocking {
        val cloud = usual
        val ready = MutableStateFlow<Map<String, DaemonConnection>>(emptyMap())
        val search = search(ready, cloud)
        search.search("flaky")
        search.done { it.matches.size == 3 }
        search.renamed("aevum", "c1", "Renamed deploy")

        ready.value = mapOf("aevum" to connect(aevum))
        search.done { aevum.searches() == 1 && it.matches.none { m -> m.sessionId == "c1" } }
        ready.value = emptyMap()
        val done = search.done { it.matches.any { m -> m.sessionId == "c1" } }
        assertEquals("Renamed deploy", done.matches.single { it.sessionId == "c1" }.title)
    }

    @Test
    fun aRenameWhileAHostLookupIsHeldKeepsItsTitleWhenItsMachineShowsTheCloud() = runBlocking {
        val cloud = usual
        val held = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        cloud.heldLookups = mapOf("c1" to held)
        cloud.lookupArrived = mapOf("c1" to arrived)
        val daemon = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("c1", "Deploy notes", 4_000L))))
        val ready = MutableStateFlow(mapOf("aevum" to connect(daemon)))
        val search = search(ready, cloud)
        search.search("flaky")
        search.state.await { it is SearchState.Results && it.matches.any { m -> m.machineId == "aevum" && m.sessionId == "c1" } }
        assertTrue(withContext(Dispatchers.IO) { arrived.await(5, TimeUnit.SECONDS) })

        search.renamed("aevum", "c1", "Renamed deploy")
        assertEquals("Renamed deploy", (search.state.value as SearchState.Results).matches.single { it.sessionId == "c1" }.title)
        held.countDown()
        search.done { it.matches.any { m -> m.sessionId == "c4" } }

        ready.value = emptyMap()
        val done = search.done { it.matches.any { m -> m.sessionId == "c2" } }
        assertEquals("Renamed deploy", done.matches.single { it.sessionId == "c1" }.title)
    }

    @Test
    fun aRenameOnOneMachineLeavesTheSameSessionIdOnAnotherMachineAlone() = runBlocking {
        val cloud = usual
        val daemon = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("c4", "Local copy", 3_000L))))
        val aevumOnly = mapOf("aevum" to connect(daemon))
        val ready = MutableStateFlow(aevumOnly)
        val search = search(ready, cloud)
        search.search("flaky")
        search.done { it.matches.any { m -> m.machineId == "cachyos" && m.sessionId == "c4" } && it.matches.any { m -> m.machineId == "aevum" && m.sessionId == "c4" } }

        search.renamed("aevum", "c4", "Renamed on aevum")
        val shown = search.state.value as SearchState.Results
        assertEquals("Renamed on aevum", shown.matches.single { it.machineId == "aevum" && it.sessionId == "c4" }.title)
        assertEquals("BYOM synced", shown.matches.single { it.machineId == "cachyos" && it.sessionId == "c4" }.title)

        ready.value = aevumOnly + ("cachyos" to connect(cachyos))
        search.done { cachyos.searches() == 1 && it.matches.none { m -> m.machineId == "cachyos" && m.sessionId == "c4" } }
        ready.value = aevumOnly
        val done = search.done { it.matches.any { m -> m.machineId == "cachyos" && m.sessionId == "c4" } }
        assertEquals("BYOM synced", done.matches.single { it.machineId == "cachyos" && it.sessionId == "c4" }.title)
        assertEquals("Renamed on aevum", done.matches.single { it.machineId == "aevum" && it.sessionId == "c4" }.title)
    }

    @Test
    fun aHostLookupThatFinishesAfterSignOutIsNotCachedForTheNextSignIn() = runBlocking {
        val cloud = usual
        val held = CountDownLatch(1)
        cloud.heldLookups = mapOf("c1" to held)
        val signedIn = MutableStateFlow(true)
        val search = search(MutableStateFlow(emptyMap()), cloud)
        scope.launch(Dispatchers.Unconfined) { search.clearWhenSignedOut(signedIn) }
        search.search("flaky")
        withTimeout(5_000) { while ("c1" !in cloud.lookups) delay(10) }

        signedIn.value = false
        search.state.await { it == SearchState.Idle }
        held.countDown()
        delay(300)

        signedIn.value = true
        search.search("flaky")
        search.done { it.matches.size == 3 }
        assertEquals(2, cloud.lookups.count { it == "c1" })
    }

    @Test
    fun aRenameKeepsItsTitleOnTheHostedAnswerOfTheNextQuery() = runBlocking {
        val search = search(MutableStateFlow(emptyMap()), usual)
        search.search("flaky")
        search.done { it.matches.size == 3 }
        search.renamed("aevum", "c1", "Renamed deploy")

        search.search("deploy")
        assertEquals("Renamed deploy", search.done { it.query == "deploy" && it.matches.size == 3 }.matches.single { it.sessionId == "c1" }.title)
        search.search("")
        search.search("notes")
        assertEquals("Renamed deploy", search.done { it.query == "notes" && it.matches.size == 3 }.matches.single { it.sessionId == "c1" }.title)
    }

    @Test
    fun aRenameStopsCoveringTheHostedTitleOnceTheHostedAnswerShowsIt() = runBlocking {
        val cloud = usual
        val search = search(MutableStateFlow(emptyMap()), cloud)
        search.renamed("aevum", "c1", "Renamed deploy")
        cloud.answer = hits(Triple("c1", "Renamed deploy", 4_000L))
        search.search("flaky")
        assertEquals("Renamed deploy", search.done { it.matches.size == 1 }.matches.single().title)

        cloud.answer = hits(Triple("c1", "Renamed elsewhere", 5_000L))
        search.search("deploy")
        assertEquals("Renamed elsewhere", search.done { it.query == "deploy" && it.matches.size == 1 }.matches.single().title)
    }

    @Test
    fun aRenameBeforeSignOutDoesNotReachTheNextAccountsHostedAnswer() = runBlocking {
        val signedIn = MutableStateFlow(true)
        val search = search(MutableStateFlow(emptyMap()), usual)
        scope.launch(Dispatchers.Unconfined) { search.clearWhenSignedOut(signedIn) }
        search.search("flaky")
        search.done { it.matches.size == 3 }
        search.renamed("aevum", "c1", "Renamed deploy")

        signedIn.value = false
        search.state.await { it == SearchState.Idle }
        signedIn.value = true
        search.search("flaky")
        assertEquals("Deploy notes", search.done { it.matches.size == 3 }.matches.single { it.sessionId == "c1" }.title)
    }

    @Test
    fun aSessionArchivedBeforeSignOutShowsInTheNextAccountsHostedAnswer() = runBlocking {
        val signedIn = MutableStateFlow(true)
        val search = search(MutableStateFlow(emptyMap()), usual)
        scope.launch(Dispatchers.Unconfined) { search.clearWhenSignedOut(signedIn) }
        search.archived("aevum", "c1", "2026-11-03T10:00:00Z")
        search.search("flaky")
        assertEquals(listOf("c4", "c2"), search.done { it.matches.size == 2 }.matches.map { it.sessionId })

        signedIn.value = false
        search.state.await { it == SearchState.Idle }
        signedIn.value = true
        search.search("flaky")
        assertEquals(listOf("c1", "c4", "c2"), search.done { it.matches.size == 3 }.matches.map { it.sessionId })
    }

    @Test
    fun aHostedAnswerHeldAcrossSignOutNeverLandsForTheNextAccount() = runBlocking {
        val cloud = usual
        val gate = CountDownLatch(1)
        cloud.gate = gate
        val signedIn = MutableStateFlow(true)
        val search = search(MutableStateFlow(emptyMap()), cloud)
        scope.launch(Dispatchers.Unconfined) { search.clearWhenSignedOut(signedIn) }
        search.search("flaky")
        withTimeout(5_000) { while (cloud.queries.isEmpty()) delay(10) }

        signedIn.value = false
        search.state.await { it == SearchState.Idle }
        signedIn.value = true
        cloud.gate = null
        cloud.answer = hits(Triple("c4", "Next account", 1_000L))
        search.search("other")
        search.done { it.matches.size == 1 }
        gate.countDown()
        delay(300)

        val done = search.done { it.query == "other" }
        assertEquals(listOf("c4" to "Next account"), done.matches.map { it.sessionId to it.title })
        assertEquals(emptyList<String>(), cloud.lookups.filter { it != "c4" })
    }

    @Test
    fun aHostedAnswerWithNoSessionsIsAnsweredNotFailed() = runBlocking {
        val cloud = cloud()
        val search = search(MutableStateFlow(emptyMap()), cloud)
        search.search("flaky")
        val done = search.done()
        assertEquals(1, cloud.queries.size)
        assertEquals(setOf("cachyos", "aevum"), done.asked)
        assertEquals(emptySet<String>(), done.failed)
        assertEquals(emptySet<String>(), done.cloudCapped)
        assertEquals(emptyList<SearchMatch>(), done.matches)
    }

    @Test
    fun aMachineTheCloudTakesOverIsNotNamedFailedWhileTheCloudSearches() = runBlocking {
        val cloud = usual
        val gate = CountDownLatch(1)
        cloud.gate = gate
        val held = CountDownLatch(1)
        aevum.deferUntil = { method, _ -> held.takeIf { method == SEARCH } }
        val ready = MutableStateFlow(mapOf("aevum" to connect(aevum)))
        val search = search(ready, cloud)
        search.search("flaky")
        withTimeout(5_000) { while (aevum.searches() == 0) delay(10) }

        ready.value = emptyMap()
        delay(500)
        val waiting = search.state.value as SearchState.Results
        assertEquals(setOf("cachyos", "aevum"), waiting.searching)
        assertEquals(emptySet<String>(), waiting.failed)
        gate.countDown()
        val done = search.done()
        assertEquals(listOf("c1" to "aevum", "c4" to "cachyos", "c2" to "aevum"), done.matches.map { it.sessionId to it.machineId })
    }

    @Test
    fun aCloudSearchPastTheTimeoutNamesItsMachinesFailed() = runBlocking {
        val cloud = usual
        cloud.hanging = true
        val search = SessionSearch(scope, MutableStateFlow(emptyMap()), timeout = 200.milliseconds, machines = listed, hosted = cloud)
        search.search("flaky")
        val done = search.done { it.failed.isNotEmpty() }
        assertEquals(setOf("cachyos", "aevum"), done.failed)
        assertEquals(emptyList<SearchMatch>(), done.matches)
    }

    @Test
    fun machinesListedAfterTheSearchStartsAreSearchedInTheCloud() = runBlocking {
        val cloud = usual
        val machines = MutableStateFlow(emptyList<Machine>())
        val search = SessionSearch(scope, MutableStateFlow(emptyMap()), machines = machines, hosted = cloud)
        search.search("flaky")
        delay(200)
        assertEquals(emptyList<Pair<String, Int>>(), cloud.queries)
        assertEquals(emptySet<String>(), (search.state.value as SearchState.Results).asked)

        machines.value = listed.value
        val done = search.done { it.matches.size == 3 }
        assertEquals(setOf("cachyos", "aevum"), done.asked)
        assertEquals(1, cloud.queries.size)
    }

    @Test
    fun aCloudAnswerForAReplacedQueryNeverLands() = runBlocking {
        val cloud = usual
        val gate = CountDownLatch(1)
        cloud.gate = gate
        val search = search(MutableStateFlow(mapOf("cachyos" to connect(cachyos))), cloud)
        search.search("flaky")
        withTimeout(5_000) { while (cloud.queries.isEmpty()) delay(10) }

        search.search("fl")
        search.done()
        gate.countDown()
        delay(300)
        val shown = search.state.value as SearchState.Results
        assertEquals("fl", shown.query)
        assertEquals(listOf("s1" to "cachyos"), shown.matches.map { it.sessionId to it.machineId })
        assertEquals(setOf("cachyos"), shown.asked)
    }

    @Test
    fun aThreeCharacterQueryIsSentToTheCloud() = runBlocking {
        val cloud = usual
        val search = search(MutableStateFlow(mapOf("cachyos" to connect(cachyos))), cloud)
        search.search("fla")
        val done = search.done { it.matches.size == 3 }
        assertEquals(listOf("fla" to SessionSearch.HOSTED_LIMIT), cloud.queries)
        assertEquals(listOf("c1" to "aevum", "s1" to "cachyos", "c2" to "aevum"), done.matches.map { it.sessionId to it.machineId })
    }

    @Test
    fun theMachineFilterKeepsTheCloudToThatMachine() = runBlocking {
        val cloud = usual
        val search = search(MutableStateFlow(emptyMap()), cloud)
        search.search("flaky", setOf("cachyos"))
        val done = search.done { it.matches.isNotEmpty() }
        assertEquals(listOf("c4" to "cachyos"), done.matches.map { it.sessionId to it.machineId })
        assertEquals(setOf("cachyos"), done.asked)
    }

    @Test
    fun eachSessionsHostIsLookedUpOnceAndAnArchivedCloudMatchStaysOut() = runBlocking {
        val cloud = usual
        val search = search(MutableStateFlow(emptyMap()), cloud)
        search.search("flaky")
        search.done { it.matches.size == 3 }
        search.archived("aevum", "c1", "2026-10-31T10:46:45.351Z")
        assertEquals(listOf("c4", "c2"), (search.state.value as SearchState.Results).matches.map { it.sessionId })

        search.retry()
        val done = search.done { cloud.queries.size == 2 }
        assertEquals(listOf("c4", "c2"), done.matches.map { it.sessionId })
        assertEquals(listOf("c1", "c2", "c3", "c4"), cloud.lookups.sorted())
    }

    private companion object {
        const val SEARCH = "daemon.search_sessions"
    }
}
