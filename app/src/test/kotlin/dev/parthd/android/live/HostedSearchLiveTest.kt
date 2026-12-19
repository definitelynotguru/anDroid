package dev.parthd.android.live

import dev.parthd.android.MachineId

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.machines.mergeMachines
import dev.parthd.android.sessions.RestHostedSearch
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionsState
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.SearchSessionsParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID

/**
 * All Sessions' hosted search against Factory's real API and a real daemon on this machine, run with
 * `scripts/live-lanes.sh run <port> '*HostedSearchLiveTest*'`. The daemon must sync sessions to the
 * cloud (`--settings` with `{"cloudSessionSync": true}`), or nothing it runs can be found there.
 * The machine list is the account's real one, and the phone has no Ready connection unless a lane gives it one.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1200dp-xxhdpi")
class HostedSearchLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val client = OkHttpClient()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        scope.cancel()
        client.dispatcher.executorService.shutdown()
        opened?.close()
    }

    private fun listed(live: LiveDaemon): List<Machine> = runBlocking {
        mergeMachines(FactoryRest(live.credentials.freshCredential(false)!!.bearer, client).listComputers(), emptyMap())
    }

    private fun search(live: LiveDaemon, ready: MutableStateFlow<Map<MachineId, ReadyStretch>>, machines: List<Machine>) =
        SessionSearch(scope, ready, printing, machines = MutableStateFlow(machines), hosted = RestHostedSearch(live.credentials, client))

    private val printing = object : DebugLog {
        override fun record(category: Category, message: String, machine: String?, data: JsonObject?, error: Throwable?) {
            println("LIVE debug $message $machine $data ${error?.let { "${it.javaClass.simpleName}: ${it.message?.take(300)}" }.orEmpty()}")
        }

        override fun addSecret(secret: String) = Unit

        override fun redact(text: String) = text
    }

    @Test
    fun lane01AnUnreachableMachinesSessionIsFoundInTheCloudAndOpensOnThatMachine() {
        val live = live()
        val machines = listed(live)
        val token = token()
        val id = mention(live, token)
        val search = search(live, MutableStateFlow(emptyMap()), machines)
        val openedIds = mutableListOf<Pair<String, String>>()
        live.screenshot(compose, "hosted-search-offline-machine", prepare = {
            onNode(hasSetTextAction()).performTextInput(token)
            awaitMatch(search, id)
            waitUntil(LOAD_MS) { count(title(token)) > 0 }
        }) { screen(search, machines, onOpen = { machine, session -> openedIds += machine to session }) }
        val results = search.state.value as SearchState.Results
        val match = results.matches.single { it.sessionId == id }
        val machine = machines.single { it.id == match.machineId }
        println("LIVE lane 1 token=$token machines=${machines.map { it.name to it.hostId }} match=$match asked=${results.asked} failed=${results.failed}")
        assertEquals(BYOM_NAME, machine.name)
        assertTrue("the snippet lacks the token: ${match.snippet}", match.snippet?.text.orEmpty().contains(token))
        assertEquals(machines.map { it.id }.toSet(), results.asked)
        assertEquals(emptySet<String>(), results.failed)
        compose.onNodeWithText(title(token)).performClick()
        assertEquals(listOf(machine.id to id), openedIds)
    }

    @Test
    fun lane02AMachineThatBecomesReadyIsSearchedOnItsDaemonInstead() {
        val live = live()
        val machines = listed(live)
        val byom = machines.single { it.name == BYOM_NAME }
        val token = token()
        val id = mention(live, token)
        val ready = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val search = search(live, ready, machines)
        live.screenshot(compose, "hosted-search-machine-ready", prepare = {
            onNode(hasSetTextAction()).performTextInput(token)
            awaitMatch(search, id)
            ready.value = mapOf(MachineId(byom.id) to checkNotNull(live.connection.readyStretch.value))
            waitUntil(INDEX_MS) {
                (search.state.value as SearchState.Results).let { it.searching.isEmpty() && MachineId(byom.id) in it.asked && it.matches.any { m -> m.sessionId == id } }
            }
            waitUntil(LOAD_MS) { count(title(token)) > 0 }
        }) { screen(search, machines) }
        val daemonFinds = runBlocking { live.connection.call(DaemonMethods.SearchSessions, SearchSessionsParams(token)) }.sessions.map { it.sessionId }
        val results = search.state.value as SearchState.Results
        println("LIVE lane 2 token=$token daemonFinds=$daemonFinds matches=${results.matches}")
        assertEquals(listOf(byom.id to id), results.matches.map { it.machineId to it.sessionId })
        assertTrue("the daemon did not find $id: $daemonFinds", id in daemonFinds)
    }

    @Test
    fun lane03AnArchivedSessionLeavesTheCloudsAnswer() {
        val live = live()
        val machines = listed(live)
        val token = token()
        val id = mention(live, token)
        val search = search(live, MutableStateFlow(emptyMap()), machines)
        var before = emptyList<String>()
        live.screenshot(compose, "hosted-search-archived", prepare = {
            onNode(hasSetTextAction()).performTextInput(token)
            awaitMatch(search, id)
            before = (search.state.value as SearchState.Results).matches.map { it.sessionId }
            archiveOnceIdle(live, id)
            var retried = 0L
            waitUntil(INDEX_MS) {
                val results = search.state.value as SearchState.Results
                when {
                    results.searching.isNotEmpty() -> false
                    retried > 0 && results.matches.none { it.sessionId == id } -> true
                    else -> {
                        if (System.currentTimeMillis() - retried > RETRY_MS) {
                            retried = System.currentTimeMillis()
                            search.retry()
                        }
                        false
                    }
                }
            }
            waitUntil(LOAD_MS) { count("Nothing found for") > 0 }
        }) { screen(search, machines) }
        val after = search.state.value as SearchState.Results
        println("LIVE lane 3 token=$token before=$before after=$after")
        assertEquals(listOf(id), before)
        assertEquals(emptyList<String>(), after.matches.map { it.sessionId })
        assertEquals(emptySet<String>(), after.failed)
    }

    @Test
    fun lane04ADroidComputersSyncedSessionsLandOnItAndUnlistedHostsStayOut() {
        val live = live()
        val machines = listed(live)
        val managed = machines.single { it.name == MANAGED_NAME }
        val search = search(live, MutableStateFlow(emptyMap()), machines)
        live.screenshot(compose, "hosted-search-droid-computer", prepare = {
            onNode(hasSetTextAction()).performTextInput(MANAGED_QUERY)
            waitUntil(INDEX_MS) { (search.state.value as? SearchState.Results)?.let { it.asked.isNotEmpty() && it.searching.isEmpty() } == true }
            waitUntil(LOAD_MS) { count(MANAGED_NAME) > 1 }
        }) { screen(search, machines) }
        val results = search.state.value as SearchState.Results
        println("LIVE lane 4 matches=${results.matches.map { it.machineId to it.sessionId }} failed=${results.failed}")
        assertEquals(emptySet<String>(), results.failed)
        assertTrue("no match landed on ${managed.name}", results.matches.any { it.machineId == managed.id })
        assertTrue("a match landed off the machine list: ${results.matches}", results.matches.all { m -> machines.any { it.id == m.machineId } })
    }

    private fun archiveOnceIdle(live: LiveDaemon, id: String): String = runBlocking {
        val until = System.currentTimeMillis() + INDEX_MS
        suspend fun archive() = runCatching { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id)) }
        var result = archive()
        while (result.getOrNull()?.success != true && System.currentTimeMillis() < until) {
            delay(RETRY_MS)
            result = archive()
        }
        result.getOrNull()?.takeIf { it.success }?.archivedAt ?: throw AssertionError("archive never succeeded: $result")
    }

    @Composable
    private fun screen(search: SessionSearch, machines: List<Machine>, onOpen: (String, String) -> Unit = { _, _ -> }) {
        val state by search.state.collectAsState()
        AllSessionsScreen(
            sessions = SessionsState.NoMachine,
            machines = machines.map { MachineUi(it, MachineStatus.Offline) },
            search = state,
            onSearch = search::search,
            onRetry = search::retry,
            onBack = {},
            onOpen = { machine, session, _ -> onOpen(machine, session) },
        )
    }

    /** The cloud indexes a message some seconds after the daemon syncs it, so this asks again until it finds [id]. */
    private fun awaitMatch(search: SessionSearch, id: String) {
        var asked = System.currentTimeMillis()
        compose.waitUntil(INDEX_MS) {
            val results = search.state.value as? SearchState.Results
            val found = results?.matches?.any { it.sessionId == id } == true
            if (!found && results != null && results.searching.isEmpty() && System.currentTimeMillis() - asked > RETRY_MS) {
                asked = System.currentTimeMillis()
                search.retry()
            }
            found
        }
    }

    private fun mention(live: LiveDaemon, token: String): String {
        val id = live.newSession(title(token)).sessionId
        val chat = live.chat(id)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, "Lane token $token. $PROMPT")) }
        return id
    }

    private fun title(token: String) = "$TITLE $token"

    private fun token() = "zq" + UUID.randomUUID().toString().replace("-", "").take(12)

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private companion object {
        const val TITLE = "anDroid live hosted search"
        const val BYOM_NAME = "cachyos"
        const val MANAGED_NAME = "aevum"
        const val MANAGED_QUERY = "anDroid"
        const val PROMPT = "This is an automated test of a phone app. Do not use any tool. Reply with only the word ok."
        const val LOAD_MS = 30_000L
        const val INDEX_MS = 120_000L
        const val RETRY_MS = 5_000L
    }
}
