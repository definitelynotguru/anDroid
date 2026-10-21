package dev.parthd.android.sessions

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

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
            """{"sessionId":"$id","title":"$title","updatedAt":$at,"hits":[{"docId":"d","kind":"message","snippets":["  why is the build flaky  ","second"]}]}"""
        }
    }]}"""

    private val cachyos = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("s1", "Fix CI", 1_000L), Triple("s2", "Old chat", 100L))))
    private val aevum = ScriptedDaemon("[]", answers = mapOf(SEARCH to hits(Triple("s9", "Flaky deploy", 500L))))

    private fun search(vararg machines: Pair<String, ScriptedDaemon>): SessionSearch = runBlocking {
        SessionSearch(scope, MutableStateFlow(machines.associate { (id, daemon) -> id to daemons.connect(daemon) }))
    }

    @Test
    fun everyReadyMachineIsSearchedAndTheNewestMatchComesFirst() = runBlocking {
        val search = search("cachyos" to cachyos, "aevum" to aevum)
        search.search("  flaky ")

        val done = search.state.await { it is SearchState.Done } as SearchState.Done
        assertEquals(listOf("s1", "s9", "s2"), done.matches.map { it.sessionId })
        assertEquals(listOf("cachyos", "aevum", "cachyos"), done.matches.map { it.machineId })
        assertEquals("why is the build flaky", done.matches.first().snippet)
        assertEquals("flaky", cachyos.calls.single { it.first == SEARCH }.second.getValue("query").jsonPrimitive.content)
        assertEquals(emptySet<String>(), done.failed)
    }

    @Test
    fun aMachineThatFailsIsNamedAndTheOthersStillShow() = runBlocking {
        val broken = ScriptedDaemon("[]", failing = setOf(SEARCH))
        val search = search("cachyos" to cachyos, "aevum" to broken)
        search.search("flaky")

        val done = search.state.await { it is SearchState.Done } as SearchState.Done
        assertEquals(setOf("aevum"), done.failed)
        assertEquals(listOf("s1", "s2"), done.matches.map { it.sessionId })
    }

    @Test
    fun theMachineFilterAsksOnlyThatMachineAndTheSameSearchIsNotRepeated() = runBlocking {
        val search = search("cachyos" to cachyos, "aevum" to aevum)
        search.search("flaky", setOf("aevum"))
        search.state.await { it is SearchState.Done }
        search.search("flaky", setOf("aevum"))
        delay(200)

        assertEquals(0, cachyos.calls.count { it.first == SEARCH })
        assertEquals(1, aevum.calls.count { it.first == SEARCH })
    }

    @Test
    fun aBlankQueryShowsTheListAgain() = runBlocking {
        val search = search("cachyos" to cachyos)
        search.search("flaky")
        search.state.await { it is SearchState.Done }
        search.search("   ")
        assertEquals(SearchState.Idle, search.state.value)
    }

    private companion object {
        const val SEARCH = "daemon.search_sessions"
    }
}
