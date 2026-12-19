package dev.parthd.android.live

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.home.Account
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.home.sessionRowKey
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.UnreadSessions
import dev.parthd.android.sessions.key
import dev.parthd.android.sessions.summaries
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.ListOpenedSessionsParams
import dev.parthd.protocol.RenameSessionParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.io.File
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Unread against a real daemon, run with `scripts/live-lanes.sh run <port> '*UnreadLiveTest*'`. Each
 * lane runs a real turn in a fresh session and watches the sidebar or All Sessions through the app's own
 * session list and read tracking.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1200dp-xxhdpi")
class UnreadLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tracker = CoroutineScope(scope.coroutineContext + Dispatchers.Default.limitedParallelism(1))
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        try {
            cleanups.asReversed().forEach { it() }
        } finally {
            scope.cancel()
            opened?.close()
        }
    }

    private class Lane(val connections: MutableStateFlow<Map<MachineId, ReadyStretch>>, val sessions: SessionsRepository, val unread: UnreadSessions)

    private fun lane(live: LiveDaemon, interval: Duration = 1.seconds): Lane {
        val connections = MutableStateFlow(mapOf(LIVE_MACHINE_ID to checkNotNull(live.connection.readyStretch.value)))
        val sessions = SessionsRepository(
            CoroutineScope(scope.coroutineContext + Dispatchers.IO.limitedParallelism(1)),
            connections,
            flowOf(mapOf(LIVE_MACHINE_ID to MACHINE_NAME)),
            openedInterval = interval,
            availableInterval = interval * 2,
        )
        return Lane(connections, sessions, UnreadSessions(tracker, sessions.state, MutableStateFlow(true)))
    }

    @Test
    fun lane01ATurnThatEndsWhileTheSessionIsClosedShowsUnreadOnHomeAndOpeningItReadsItThroughAReconnect() {
        val live = live()
        val lane = lane(live)
        val title = title()
        val key = SessionKey(LIVE_MACHINE_ID, live.newSession(title).sessionId)
        val seen = mutableListOf<SessionStatus?>()
        live.screenshot(compose, "home-unread", prepare = {
            runTurn(live, lane, key, seen)
            showUnreadRow(lane, key, title, TURN_MS)
        }) { home(lane) }
        println("LIVE lane 1 statuses seen=$seen")
        assertTrue("the list never showed the turn: $seen", SessionStatus.Working in seen)
        assertEquals(SessionStatus.Unread, statusOf(lane, key))

        compose.onAllNodesWithText(title)[0].performClick()
        compose.waitUntil(LOAD_MS) { statusOf(lane, key) == SessionStatus.Idle }
        lane.unread.view(null)

        val second = connect(live)
        lane.connections.value = emptyMap()
        compose.waitUntil(LOAD_MS) { statusOf(lane, key) == SessionStatus.Offline }
        lane.connections.value = mapOf(LIVE_MACHINE_ID to checkNotNull(second.readyStretch.value))
        compose.waitUntil(LOAD_MS) { statusOf(lane, key).let { it != null && it != SessionStatus.Offline } }
        Thread.sleep(POLLS_MS)
        compose.waitForIdle()
        capture(live, "home-read-after-reconnect")
        println("LIVE lane 1 after reconnect status=${statusOf(lane, key)} unreadRows=${unreadRows()}")
        assertEquals(SessionStatus.Idle, statusOf(lane, key))
        assertEquals(0, unreadRows())
    }

    @Test
    fun lane02ATurnSentFromThePhoneThatEndsWhileItsSessionIsOnScreenStaysRead() {
        val live = live()
        val lane = lane(live)
        val key = SessionKey(LIVE_MACHINE_ID, live.newSession(title()).sessionId)
        val chat = live.chat(key.sessionId)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        lane.unread.view(key)
        val seen = mutableListOf<SessionStatus?>()
        assertTrue("the phone could not send", chat.send(PROMPT))
        awaitTurn(lane, key, seen)
        lane.unread.view(null)
        Thread.sleep(POLLS_MS)
        live.screenshot(compose, "home-read-after-turn-on-screen") { home(lane) }
        println("LIVE lane 2 statuses seen=$seen after=${statusOf(lane, key)}")
        assertTrue("the list never showed the turn: $seen", SessionStatus.Working in seen)
        assertEquals(SessionStatus.Idle, statusOf(lane, key))
        assertEquals(0, unreadRows())
    }

    @Test
    fun lane03AllSessionsUnreadListsTheSessionAndARenameAfterReadingLeavesItIdle() {
        val live = live()
        val lane = lane(live)
        val title = title()
        val key = SessionKey(LIVE_MACHINE_ID, live.newSession(title).sessionId)
        val seen = mutableListOf<SessionStatus?>()
        live.screenshot(compose, "all-sessions-unread", prepare = {
            runTurn(live, lane, key, seen)
            waitUntil(TURN_MS) { statusOf(lane, key) == SessionStatus.Unread }
            onAllNodesWithText("Unread")[0].performScrollTo().performClick()
            waitUntil(LOAD_MS) { count(title) > 0 }
        }) { allSessions(lane) }
        println("LIVE lane 3 statuses seen=$seen")
        assertEquals("the chip and the row", 2, count("Unread"))

        compose.onAllNodesWithText(title)[0].performClick()
        compose.waitUntil(LOAD_MS) { count(title) == 0 }
        lane.unread.view(null)
        val renamed = "$title renamed"
        runBlocking { live.connection.call(DaemonMethods.RenameSession, RenameSessionParams(key.sessionId, renamed)) }
        lane.sessions.markRenamed(key, renamed)
        compose.onAllNodesWithText("All")[1].performScrollTo().performClick()
        compose.waitUntil(LOAD_MS) { count(renamed) > 0 }
        Thread.sleep(POLLS_MS)
        compose.waitForIdle()
        println("LIVE lane 3 after rename status=${statusOf(lane, key)}")
        assertEquals(SessionStatus.Idle, statusOf(lane, key))
        assertEquals("only the chip", 1, count("Unread"))
    }

    @Test
    fun lane04AChatLeftWhileItsTurnRunsIsUnreadEvenWhenTheListNeverShowedTheTurn() {
        val live = live()
        val title = title()
        // Made before the list starts, so its first poll lists the session.
        val key = SessionKey(LIVE_MACHINE_ID, live.newSession(title).sessionId)
        // Slower than the turn, so only the chat can have seen it working.
        val lane = lane(live, interval = 60.seconds)
        val chats = ChatSessions(scope, lane.connections, live.credentials, live.broker, onLeftWorking = { key -> lane.unread.closedWhileWorking(key) })
        cleanups += { chats.close(key.machineId.value, key.sessionId) }
        compose.waitUntil(LOAD_MS) { statusOf(lane, key) == SessionStatus.Idle }
        val chat = chats.open(key.machineId.value, key.sessionId)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        lane.unread.view(key)
        assertTrue("the phone could not send", chat.send(PROMPT))
        compose.waitUntil(LOAD_MS) { chat.state.value.working }
        chats.close(key.machineId.value, key.sessionId)
        lane.unread.view(null)
        live.screenshot(compose, "home-unread-after-leaving-a-running-chat", prepare = {
            awaitDaemonIdle(live, key)
            lane.sessions.refresh()
            showUnreadRow(lane, key, title, LOAD_MS)
        }) { home(lane) }
        println("LIVE lane 4 status=${statusOf(lane, key)}")
        assertEquals(SessionStatus.Unread, statusOf(lane, key))
    }

    /** Sends [PROMPT] on the lane's connection while the session is closed, then waits for the list to show the turn end. */
    private fun runTurn(live: LiveDaemon, lane: Lane, key: SessionKey, seen: MutableList<SessionStatus?>) {
        compose.waitUntil(LOAD_MS) { statusOf(lane, key) == SessionStatus.Idle }
        val chat = live.chat(key.sessionId)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(key.sessionId, PROMPT)) }
        awaitTurn(lane, key, seen)
    }

    /**
     * Waits for the list to hold [key] as Unread, scrolls the sidebar to its row, which a project that moved to the top can leave
     * above the viewport, and waits for that row to read Unread.
     */
    private fun showUnreadRow(lane: Lane, key: SessionKey, title: String, timeout: Long) {
        compose.waitUntil(timeout) { statusOf(lane, key) == SessionStatus.Unread }
        compose.onNode(hasScrollToKeyAction()).performScrollToKey(sessionRowKey(key.machineId.value, key.sessionId))
        compose.waitUntil(LOAD_MS) { compose.onAllNodes(hasText(title) and isUnread).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitTurn(lane: Lane, key: SessionKey, seen: MutableList<SessionStatus?>) {
        compose.waitUntil(TURN_MS) {
            val status = statusOf(lane, key)
            if (seen.lastOrNull() != status) seen += status
            SessionStatus.Working in seen && status != SessionStatus.Working
        }
    }

    private fun awaitDaemonIdle(live: LiveDaemon, key: SessionKey) {
        compose.waitUntil(TURN_MS) {
            val opened = runBlocking { live.connection.call(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams()) }.sessions
            opened.firstOrNull { it.sessionId == key.sessionId }?.workingState == "idle"
        }
    }

    private fun connect(live: LiveDaemon): DaemonConnection {
        val client = OkHttpClient()
        val connection = DaemonConnection(Endpoint.Direct(checkNotNull(live.url)), DaemonCredential.ApiKey(System.getenv("FACTORY_API_KEY")), client, live.broker.handlersFor(LIVE_MACHINE_ID), scope)
        cleanups += {
            connection.close()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        connection.connect()
        runBlocking { withTimeout(LiveDaemon.CONNECT_TIMEOUT) { connection.state.first { it is ConnectionState.Ready } } }
        return connection
    }

    /** The screen as it is now, into the lane's shots, for a second picture in one lane. */
    private fun capture(live: LiveDaemon, name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        live.shots.mkdirs()
        val file = File(live.shots, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("LIVE screenshot ${file.absolutePath}")
    }

    private fun statusOf(lane: Lane, key: SessionKey): SessionStatus? =
        lane.unread.state.value.summaries().firstOrNull { it.key == key }?.status

    @Composable
    private fun home(lane: Lane) {
        val sessions by lane.unread.state.collectAsState()
        Sidebar(
            sessions = sessions, account = Account("Live"), connection = Connection.One(MACHINE_NAME), inboxCount = 0,
            onToggle = {}, onNewSession = {}, onSearch = {}, onMissions = {}, onInbox = {},
            onSession = { lane.unread.view(it.key) }, onAccount = {}, onSettings = {},
        )
    }

    @Composable
    private fun allSessions(lane: Lane) {
        val sessions by lane.unread.state.collectAsState()
        AllSessionsScreen(
            sessions = sessions,
            machines = listOf(machine()),
            search = SearchState.Idle,
            onSearch = { _, _ -> },
            onRetry = {},
            onBack = {},
            onOpen = { machineId, sessionId, _ -> lane.unread.view(SessionKey(MachineId(machineId), sessionId)) },
        )
    }

    private fun machine() = MachineUi(Machine(LIVE_MACHINE, MACHINE_NAME, Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online)

    private fun title() = "$TITLE ${UUID.randomUUID().toString().take(8)}"

    /** The sidebar marks an unread row with a dot whose row reads "Unread" as its state. */
    private fun unreadRows() = compose.onAllNodes(isUnread).fetchSemanticsNodes().size

    private val isUnread = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread")

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private companion object {
        const val TITLE = "anDroid live read tracking"
        const val MACHINE_NAME = "Live daemon"
        const val PROMPT = "This is an automated test of a phone app. Do not use any tool. Write three short sentences about rivers."
        const val LOAD_MS = 30_000L
        const val TURN_MS = 120_000L
        /** Three of the lane's 1 s polls, so a status that would change has had the chance to. */
        const val POLLS_MS = 3_500L
    }
}
