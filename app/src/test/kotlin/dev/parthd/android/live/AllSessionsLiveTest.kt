package dev.parthd.android.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.RenameSessionParams
import dev.parthd.protocol.SearchSessionsParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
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
 * All Sessions against a real daemon, run with `scripts/live-lanes.sh run <port> '*AllSessionsLiveTest*'`.
 * Each lane sends a message with a fresh token, so a search hit can only be this lane's session.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1200dp-xxhdpi")
class AllSessionsLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        scope.cancel()
        opened?.close()
    }

    @Test
    fun lane01ASearchFindsTheSessionThatMentionsTheTokenAndOpensItOnItsMachine() {
        val live = live()
        val token = token()
        val id = mention(live, token)
        val search = SessionSearch(scope, live.connections)
        val openedIds = mutableListOf<Pair<String, String>>()
        live.screenshot(compose, "all-sessions-search", prepare = {
            onNode(hasSetTextAction()).performTextInput(token)
            awaitMatch(search, id)
            waitUntil(LOAD_MS) { count(title(token)) > 0 }
        }) { screen(search, MutableStateFlow(SessionsState.Loading), onOpen = { machine, session -> openedIds += machine to session }) }
        val results = search.state.value as SearchState.Results
        println("LIVE lane 1 token=$token matches=${results.matches.map { it.sessionId to it.snippet }} failed=${results.failed}")
        assertEquals(listOf(id), results.matches.map { it.sessionId })
        assertTrue("the snippet lacks the token: ${results.matches.single().snippet}", results.matches.single().snippet?.text.orEmpty().contains(token))
        compose.onNodeWithText(title(token)).performClick()
        assertEquals(listOf(LIVE_MACHINE to id), openedIds)
    }

    @Test
    fun lane02TheFiltersNarrowTheRealListByStatusAndActivity() {
        val live = live()
        val token = token()
        val id = mention(live, token)
        val sessions = SessionsRepository(CoroutineScope(scope.coroutineContext + Dispatchers.IO.limitedParallelism(1)), live.connections, flowOf(mapOf(LIVE_MACHINE_ID to MACHINE_NAME)))
        val search = SessionSearch(scope, live.connections)
        val counts = mutableListOf<Int>()
        live.screenshot(compose, "all-sessions-filters", prepare = {
            waitUntil(LOAD_MS) { listed(sessions, id) }
            waitUntil(LOAD_MS) { count(title(token)) > 0 }
            onNodeWithText("Last 24 hours").performScrollTo().performClick()
            counts += count(title(token))
            onNodeWithText("Last 24 hours").performScrollTo().performClick()
            onNodeWithText("Over 30 days ago").performScrollTo().performClick()
            counts += count(title(token))
            onNodeWithText("Last 24 hours").performScrollTo().performClick()
            counts += count(title(token))
            // The chip row comes before the list, where a waiting session also reads "Waiting for you".
            onAllNodesWithText("Waiting for you")[0].performScrollTo().performClick()
            counts += count(title(token))
            // Status All, the second "All" chip, then drop Over 30 days so the shot shows Last 24 hours alone.
            onAllNodesWithText("All")[1].performScrollTo().performClick()
            onNodeWithText("Over 30 days ago").performScrollTo().performClick()
            counts += count(title(token))
        }) { screen(search, sessions.state) }
        println("LIVE lane 2 day, older, dayOrOlder, waitingAndRecent, dayAgain = $counts")
        assertEquals(listOf(1, 0, 1, 0, 1), counts)
    }

    @Test
    fun lane03AMachineThatBecomesReadyMidQueryIsSearched() {
        val live = live()
        val token = token()
        val id = mention(live, token)
        val ready = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val search = SessionSearch(scope, ready)
        var before: SearchState? = null
        var nothingAsked = 0
        live.screenshot(compose, "all-sessions-ready-mid-query", prepare = {
            onNode(hasSetTextAction()).performTextInput(token)
            waitUntil(LOAD_MS) { count(NOTHING_ASKED) > 0 }
            nothingAsked = count(NOTHING_ASKED)
            before = search.state.value
            ready.value = live.connections.value
            awaitMatch(search, id, retry = false)
            waitUntil(LOAD_MS) { count(title(token)) > 0 }
        }) { screen(search, MutableStateFlow(SessionsState.NoMachine)) }
        println("LIVE lane 3 nothingAsked=$nothingAsked before=$before after=${search.state.value}")
        assertEquals(1, nothingAsked)
        assertEquals(SearchState.Results(token), before)
        assertEquals(listOf(id), (search.state.value as SearchState.Results).matches.map { it.sessionId })
    }

    @Test
    fun lane04ARenamedMatchShowsItsNewTitleAndAnArchivedOneStaysGoneAfterRetry() {
        val live = live()
        val token = token()
        val id = mention(live, token)
        val search = SessionSearch(scope, live.connections)
        val renamed = "$TITLE renamed $token"
        live.screenshot(compose, "all-sessions-renamed-match", prepare = {
            onNode(hasSetTextAction()).performTextInput(token)
            awaitMatch(search, id)
            waitUntil(LOAD_MS) { count(title(token)) > 0 }
            runBlocking { live.connection.call(DaemonMethods.RenameSession, RenameSessionParams(id, renamed)) }
            search.renamed(SessionKey(LIVE_MACHINE_ID, id), renamed)
            waitUntil(LOAD_MS) { count(renamed) > 0 }
        }) { screen(search, MutableStateFlow(SessionsState.Loading)) }

        val archivedAt = archiveOnceIdle(live, id)
        search.archived(SessionKey(LIVE_MACHINE_ID, id), archivedAt)
        compose.waitUntil(LOAD_MS) { count(renamed) == 0 }
        val daemonStillFinds = runBlocking { live.connection.call(DaemonMethods.SearchSessions, SearchSessionsParams(token)) }.sessions.any { it.sessionId == id }
        search.retry()
        compose.waitUntil(LOAD_MS) { (search.state.value as? SearchState.Results)?.let { it.searching.isEmpty() && it.asked.isNotEmpty() } == true }
        compose.waitForIdle()
        val after = search.state.value as SearchState.Results
        println("LIVE lane 4 token=$token archivedAt=$archivedAt daemonStillFinds=$daemonStillFinds after=$after")
        assertEquals(emptyList<String>(), after.matches.map { it.sessionId })
        assertEquals(emptySet<MachineId>(), after.failed)
        assertEquals(0, count(renamed))
    }

    /** The daemon refuses to archive a session whose turn still runs, so this asks again until the lane's turn ends. */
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
    private fun screen(
        search: SessionSearch,
        sessions: StateFlow<SessionsState>,
        onOpen: (String, String) -> Unit = { _, _ -> },
    ) {
        val state by search.state.collectAsState()
        val listed by sessions.collectAsState()
        AllSessionsScreen(
            sessions = listed,
            machines = listOf(MachineUi(Machine(MachineId(LIVE_MACHINE), MACHINE_NAME, Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online)),
            search = state,
            onSearch = search::search,
            onRetry = search::retry,
            onBack = {},
            onOpen = { machine, session, _ -> onOpen(machine.value, session) },
        )
    }

    /**
     * The daemon indexes a message after it stores it, so with [retry] the search asks again every
     * few seconds until it finds [id]. Without it, only the app's own triggers may search.
     */
    private fun awaitMatch(search: SessionSearch, id: String, retry: Boolean = true) {
        var asked = System.currentTimeMillis()
        compose.waitUntil(INDEX_MS) {
            val results = search.state.value as? SearchState.Results
            val found = results?.matches?.any { it.sessionId == id } == true
            if (!found && retry && results != null && results.searching.isEmpty() && System.currentTimeMillis() - asked > RETRY_MS) {
                asked = System.currentTimeMillis()
                search.retry()
            }
            found
        }
    }

    private fun listed(sessions: SessionsRepository, id: String) =
        (sessions.state.value as? SessionsState.Loaded)?.groups?.any { group -> group.sessions.any { it.id == id } } == true

    /** A new session whose droid was sent [token], loaded through the app's controller as the phone does. */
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
        const val TITLE = "anDroid live all sessions"
        const val MACHINE_NAME = "Live daemon"
        const val NOTHING_ASKED = "No machine is connected, so nothing was searched."
        const val PROMPT = "This is an automated test of a phone app. Do not use any tool. Reply with only the word ok."
        const val LOAD_MS = 30_000L
        const val INDEX_MS = 90_000L
        const val RETRY_MS = 3_000L
    }
}
