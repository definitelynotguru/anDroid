package dev.parthd.android.live

import dev.parthd.android.MachineId

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.terminal.TerminalController
import dev.parthd.android.chat.terminal.TerminalPane
import dev.parthd.android.chat.terminal.TerminalTab
import dev.parthd.android.screens.screenshot
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.TerminalInfo
import dev.parthd.protocol.TerminalParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Terminal tab against a real daemon's PTYs, run with `scripts/live-lanes.sh run <port> '*TerminalLiveTest*'`.
 * Each lane drives [TerminalController] and Termux's session as the tab does, then checks the screen
 * the emulator drew and what `daemon.list_terminals` says. Commands avoid shell-specific syntax,
 * since the daemon starts the user's login shell (fish on cachyos).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class TerminalLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    /** Runs main-thread work, where the emulator takes output. A drawn pane also needs Compose to lay out. */
    private var idle: () -> Unit = { shadowOf(Looper.getMainLooper()).idle() }

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.let { e -> e.message ?: e.toString() } }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun aNewTerminalStartsAtTheGivenSizeAndShowsAPrompt() {
        val (live, sessionId, terminals) = open()
        val tab = createAt(terminals, 97, 31)
        awaitPrompt(live.connection, sessionId, tab)
        val info = listed(live.connection, sessionId).single { it.id == tab.id }
        assertEquals(97, info.cols)
        assertEquals(31, info.rows)
        type(tab.session, "stty size\r")
        awaitScreen(tab.session) { "31 97" in it }
        println("LIVE prompt <${screen(tab.session).lines().first()}>")
    }

    @Test
    fun echoOutputReachesTheScreen() {
        val (live, sessionId, terminals) = open()
        val tab = createAt(terminals, 80, 24)
        awaitPrompt(live.connection, sessionId, tab)
        // The typed line holds "ok%s" and "42" apart, so only the output reads "ok42".
        type(tab.session, "printf 'ok%s\\n' 42\r")
        awaitScreen(tab.session) { line -> line.lines().any { it.trim() == "ok42" } }
    }

    @Test
    fun typedMultiByteCharactersReachTheShellWhole() {
        val (live, sessionId, terminals) = open()
        val tab = createAt(terminals, 100, 24)
        awaitPrompt(live.connection, sessionId, tab)
        type(tab.session, "printf 'é€😀' | od -An -tx1 | tr -d ' \\n'; echo\r")
        awaitScreen(tab.session) { "c3a9e282acf09f9880" in it }
        assertTrue(screen(tab.session), "é€" in screen(tab.session))
    }

    @Test
    fun resizingChangesWhatTheShellSees() {
        val (live, sessionId, terminals) = open()
        val tab = createAt(terminals, 80, 24)
        awaitPrompt(live.connection, sessionId, tab)
        tab.session.updateSize(60, 20, CELL_W, CELL_H)
        awaitUntil("list_terminals to report 60x20") { listed(live.connection, sessionId).single { it.id == tab.id }.let { it.cols == 60 && it.rows == 20 } }
        type(tab.session, "stty size; tput cols\r")
        awaitScreen(tab.session) { text -> val lines = text.lines().map { it.trim() }; "20 60" in lines && "60" in lines }
    }

    @Test
    fun exitMarksTheTabExitedAndTheDaemonDropsThePty() {
        val (live, sessionId, terminals) = open()
        val tab = createAt(terminals, 80, 24)
        awaitPrompt(live.connection, sessionId, tab)
        type(tab.session, "exit\r")
        awaitUntil("the tab to show exited") { terminals.state.value.tabs.single { it.id == tab.id }.exited }
        awaitScreen(tab.session) { "[Process completed]" in it }
        awaitUntil("list_terminals to drop ${tab.id}") { listed(live.connection, sessionId).none { it.id == tab.id } }
    }

    @Test
    fun closingATabKillsItsPty() {
        val (live, sessionId, terminals) = open()
        val tab = createAt(terminals, 80, 24)
        awaitPrompt(live.connection, sessionId, tab)
        assertTrue(listed(live.connection, sessionId).any { it.id == tab.id })
        val exits = exits(live)
        terminals.close(tab.id)
        assertEquals(emptyList<TerminalTab>(), terminals.state.value.tabs)
        awaitUntil("list_terminals to drop ${tab.id}") { listed(live.connection, sessionId).none { it.id == tab.id } }
        awaitUntil("daemon.terminal_exit for ${tab.id}") { exits.any { it.terminalId == tab.id } }
    }

    @Test
    fun closingATabWhileItsCreateIsInFlightLeavesNoPty() {
        val (live, sessionId, terminals) = open()
        val exits = exits(live)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, CELL_W, CELL_H)
        terminals.close(tab.id)
        // The exit proves the PTY existed: the create went out and the close followed its answer.
        awaitUntil("daemon.terminal_exit for ${tab.id}") { exits.any { it.terminalId == tab.id } }
        Thread.sleep(1_000)
        assertTrue(listed(live.connection, sessionId).none { it.id == tab.id })
    }

    @Test
    fun aReconnectRedrawsARunningTerminalFromTheDaemonsScreen() {
        val live = live()
        val sessionId = live.newSession("anDroid terminal reconnect").sessionId
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = OkHttpClient()
        val first = connect(scope, client)
        val connections = MutableStateFlow(mapOf(MachineId(LIVE_MACHINE) to checkNotNull(first.readyStretch.value)))
        val chat = ChatController(LIVE_MACHINE, sessionId, connections, live.credentials, live.broker, scope)
        var second: DaemonConnection? = null
        cleanups += {
            try {
                closeAll(second ?: first, sessionId)
            } finally {
                chat.close()
                first.close()
                second?.close()
                scope.cancel()
                client.dispatcher.executorService.shutdown()
            }
        }
        val terminals = chat.terminals
        terminals.show()
        awaitUntil("the first list_terminals answer", timeoutMs = LOAD_MS) { !terminals.state.value.loading }
        val tab = createAt(terminals, 80, 24)
        awaitPrompt(first, sessionId, tab)
        println("LIVE lists after create: chat's connection ${ids(first, sessionId)}, another connection ${ids(live.connection, sessionId)}")
        type(tab.session, "sleep 4; printf 'late%s\\n' 5\r")
        awaitUntil("the typed line to reach the PTY") { "sleep 4" in listed(first, sessionId).single { it.id == tab.id }.state?.plainText.orEmpty() }

        connections.value = emptyMap()
        first.close()
        Thread.sleep(6_000)
        assertFalse("output reached the phone while it was away", screen(tab.session).lines().any { it.trim() == "late5" })

        second = connect(scope, client)
        println("LIVE lists after reconnect: new connection ${ids(second!!, sessionId)}, another connection ${ids(live.connection, sessionId)}")
        connections.value = mapOf(LIVE_MACHINE_ID to checkNotNull(second!!.readyStretch.value))
        awaitScreen(tab.session, timeoutMs = LOAD_MS) { text -> text.lines().any { it.trim() == "late5" } }
        assertFalse(terminals.state.value.tabs.single { it.id == tab.id }.exited)
        type(tab.session, "printf 'back%s\\n' 2\r")
        awaitScreen(tab.session) { text -> text.lines().any { it.trim() == "back2" } }
    }

    @Test
    fun theTabInDarkWithColoredLsAndCtrlCFromTheExtraKeys() {
        val (live, sessionId, terminals) = open()
        seedFolder(live.folder)
        idle = { compose.waitForIdle() }
        live.screenshot(compose, "terminal-live-dark", prepare = {
            onNodeWithText("Create new terminal").performClick()
            val tab = awaitTab(terminals)
            awaitPrompt(live.connection, sessionId, tab)
            typeInView("sleep 100\r")
            awaitUntil("sleep to be running") { "sleep 100" in listed(live.connection, sessionId).single { it.id == tab.id }.state?.plainText.orEmpty() }
            onNodeWithContentDescription("Ctrl").performClick()
            typeInView("c")
            typeInView("printf 'after%s\\n' 1\r")
            // A sleep that ignored the interrupt would hold this back for 100 s.
            awaitScreen(tab.session, timeoutMs = 5_000) { text -> text.lines().any { it.trim() == "after1" } }
            typeInView("clear; ls --color\r")
            awaitScreen(tab.session) { "gradlew" in it && "SPEC.md" in it }
            val cleared = screen(tab.session)
            println("LIVE after clear: ${cleared.replace('\n', '|')}")
            assertFalse("clear left the earlier output: $cleared", cleared.lines().any { it.trim() == "after1" })
        }) {
            TerminalPane(terminals, Modifier.height(PANE_HEIGHT))
        }
    }

    @Test
    fun theTabInLightWithColoredLsAndAnExitedTab() {
        val (live, sessionId, terminals) = open()
        seedFolder(live.folder)
        idle = { compose.waitForIdle() }
        compose.screenshot("terminal-live-light-exited", dark = false, dir = live.shots, prepare = {
            onNodeWithText("Create new terminal").performClick()
            val first = awaitTab(terminals)
            awaitPrompt(live.connection, sessionId, first)
            typeInView("ls --color\r")
            awaitScreen(first.session) { "gradlew" in it && "SPEC.md" in it }
            onNodeWithContentDescription("Terminal options").performClick()
            onNodeWithContentDescription("Create new terminal").performClick()
            awaitUntil("a second tab") { terminals.state.value.tabs.size == 2 }
            val second = terminals.state.value.tabs[1]
            awaitPrompt(live.connection, sessionId, second)
            typeInView("exit\r")
            awaitUntil("Terminal 2 to show exited") { terminals.state.value.tabs[1].exited }
            onNodeWithText("Terminal 2 (exited)").assertExists()
            onNodeWithText("Terminal 1").performClick()
            awaitScreen(first.session) { "gradlew" in it }
        }) {
            TerminalPane(terminals, Modifier.height(PANE_HEIGHT))
        }
        compose.onNodeWithText("Terminal 2 (exited)").assertExists()
    }

    /** A lane's session, chat, and terminals, with every PTY the session holds closed at teardown. */
    private fun open(): Triple<LiveDaemon, String, TerminalController> {
        val live = live()
        val sessionId = live.newSession("anDroid terminal lane").sessionId
        cleanups += { closeAll(live.connection, sessionId) }
        val chat: ChatController = live.chat(sessionId)
        chat.terminals.show()
        awaitUntil("the first list_terminals answer", timeoutMs = LOAD_MS) { !chat.terminals.state.value.loading }
        assertEquals(null, chat.terminals.state.value.error)
        return Triple(live, sessionId, chat.terminals)
    }

    /** "Create new terminal", then the first layout at [cols] by [rows], as the view does. */
    private fun createAt(terminals: TerminalController, cols: Int, rows: Int): TerminalTab {
        val before = terminals.state.value.tabs.map { it.id }.toSet()
        terminals.create()
        val tab = terminals.state.value.tabs.single { it.id !in before }
        tab.session.updateSize(cols, rows, CELL_W, CELL_H)
        return tab
    }

    /** The daemon lists the PTY, the tab still runs, and the shell has drawn something. */
    private fun awaitPrompt(connection: DaemonConnection, sessionId: String, tab: TerminalTab) {
        awaitUntil("list_terminals to hold ${tab.id}") { listed(connection, sessionId).any { it.id == tab.id } }
        awaitScreen(tab.session) { it.isNotBlank() }
        check(tab.session.isRunning) { "the tab ended: <${screen(tab.session)}>" }
    }

    private fun awaitTab(terminals: TerminalController): TerminalTab {
        awaitUntil("a tab") { terminals.state.value.tabs.isNotEmpty() }
        return terminals.state.value.tabs.first()
    }

    /** Keystrokes as the soft keyboard sends them, one code point at a time. */
    private fun type(session: TerminalSession, text: String) = text.codePoints().forEach { session.writeCodePoint(false, it) }

    /** Keystrokes through the shown [TerminalView], so the extra row's Ctrl applies. */
    private fun typeInView(text: String) {
        val view = checkNotNull(findView(compose.activity.window.decorView)) { "no TerminalView on screen" }
        text.codePoints().forEach { view.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, it, false, false) }
        compose.waitForIdle()
    }

    private fun findView(view: View): TerminalView? = when (view) {
        is TerminalView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findView(view.getChildAt(it)) }
        else -> null
    }

    private fun screen(session: TerminalSession): String = session.emulator?.screen?.transcriptText.orEmpty()

    /** Runs the main looper, where the emulator takes output, until the screen's text matches. */
    private fun awaitScreen(session: TerminalSession, timeoutMs: Long = TIMEOUT_MS, matches: (String) -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            idle()
            val text = screen(session)
            if (matches(text)) return
            check(System.currentTimeMillis() < deadline) { "screen was <$text>" }
            Thread.sleep(50)
        }
    }

    private fun awaitUntil(what: String, timeoutMs: Long = TIMEOUT_MS, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            idle()
            Thread.sleep(100)
        }
    }

    private fun listed(connection: DaemonConnection, sessionId: String): List<TerminalInfo> =
        runBlocking { connection.call(DaemonMethods.ListTerminals, SessionIdParams(sessionId)).terminals }

    private fun ids(connection: DaemonConnection, sessionId: String) = runCatching { listed(connection, sessionId).map { it.id } }.getOrElse { "failed: ${it.message}" }

    /** Every `daemon.terminal_exit` on the lane's connection from now on. */
    private fun exits(live: LiveDaemon): List<SessionEvent.TerminalExit> {
        val seen = CopyOnWriteArrayList<SessionEvent.TerminalExit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cleanups += { scope.cancel() }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            live.connection.events.collect { if (it is SessionEvent.TerminalExit) seen += it }
        }
        return seen
    }

    /** Closes what the session still runs, then fails if the daemon still lists any. */
    private fun closeAll(connection: DaemonConnection, sessionId: String) {
        val left = listed(connection, sessionId)
        runBlocking { left.forEach { connection.call(DaemonMethods.CloseTerminal, TerminalParams(sessionId, it.id)) } }
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (listed(connection, sessionId).isNotEmpty()) {
            check(System.currentTimeMillis() < deadline) { "terminals still listed: ${listed(connection, sessionId).map { it.id }}" }
            Thread.sleep(100)
        }
    }

    private fun connect(scope: CoroutineScope, client: OkHttpClient): DaemonConnection {
        val connection = DaemonConnection(
            Endpoint.Direct(System.getenv("LIVE_DAEMON")),
            DaemonCredential.ApiKey(System.getenv("FACTORY_API_KEY")),
            client,
            checkNotNull(opened).broker.handlersFor(MachineId(LIVE_MACHINE)),
            scope,
        )
        connection.connect()
        runBlocking { withTimeout(LiveDaemon.CONNECT_TIMEOUT) { connection.state.first { it is ConnectionState.Ready } } }
        return connection
    }

    /** What the screenshots list: folders, an executable, and plain files. */
    private fun seedFolder(folder: File) {
        listOf("app", "docs", "protocol", "terminal").forEach { File(folder, it).mkdirs() }
        File(folder, "gradlew").apply { writeText("#!/bin/sh\n") }.setExecutable(true)
        listOf("SPEC.md", "build.gradle.kts", "settings.gradle.kts").forEach { File(folder, it).writeText("") }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val LOAD_MS = 30_000L
        const val CELL_W = 10
        const val CELL_H = 20
        val PANE_HEIGHT = 520.dp
    }
}
