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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch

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

        override suspend fun search(query: String, limit: Int): SearchSessionsResult {
            queries += query to limit
            gate?.let { withContext(Dispatchers.IO) { it.await() } }
            if (failing) throw FactoryRestException(500, "{}")
            return FrameCodec.json.decodeFromString(SearchSessionsResult.serializer(), answer)
        }

        override suspend fun hostOf(sessionId: String): SessionHost {
            lookups += sessionId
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
        assertEquals("…a flaky build…", done.matches.first().snippet)
        assertEquals("Deploy notes", done.matches.first().title)
        assertEquals(4_000L, done.matches.first().updatedAt)
        assertEquals(listOf("flaky" to 50), cloud.queries)
        assertEquals(setOf("cachyos", "aevum"), done.asked)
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
    fun aFailedLookupFailsTheCloudSearch() = runBlocking {
        val cloud = cloud(Triple("c1", "Deploy notes", 4_000L), Triple("gone", "Deleted", 1L))
        val search = search(MutableStateFlow(emptyMap()), cloud)
        search.search("flaky")
        val done = search.done { it.failed.isNotEmpty() }
        assertEquals(setOf("cachyos", "aevum"), done.failed)
        assertEquals(emptyList<String>(), done.matches.map { it.sessionId })
    }

    @Test
    fun aCloudAnswerAtTheLimitMarksEachMachineItCoveredCapped() = runBlocking {
        val many = Array(SessionSearch.LIMIT_SESSIONS) { Triple("x$it", "Chat $it", it.toLong()) }
        val cloud = Cloud(hits(*many), many.associate { it.first to SessionHost(hostId = "h-aevum") })
        val search = search(MutableStateFlow(mapOf("cachyos" to connect(cachyos))), cloud)
        search.search("flaky")
        val done = search.done { it.matches.size == SessionSearch.LIMIT_SESSIONS + 1 }
        assertEquals(setOf("aevum"), done.capped)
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
