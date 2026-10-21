package dev.parthd.android.chat.terminal

import android.os.Looper
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.protocol.DaemonConnection
import io.github.sagernet.libghostty.GhosttyTerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The Terminal tab's controller against a scripted daemon. libghostty's emulator is native code that
 * does not load on the JVM, so each tab draws into a [Recorded] screen, and a test plays the view by
 * calling the transport as the emulator would.
 */
@RunWith(RobolectricTestRunner::class)
class TerminalControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun aNewTerminalStartsAtTheViewSizeAndShowsTheDaemonsOutput() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        val screen = terminals.show(tab.id)

        val create = awaitCall(daemon, CREATE)
        assertEquals(tab.id, create.string("terminalId"))
        assertEquals("80", create.string("cols"))
        assertEquals("24", create.string("rows"))

        // The frames droid 0.235.0 sent for `echo hi` (live-session.jsonl).
        daemon.notify(data(tab.id, "echo hi\\r\\n"))
        daemon.notify(data(tab.id, "[parthd@cachyos repo]$ echo hi\\r\\nhi\\r\\n[parthd@cachyos repo]$ "))
        awaitScreen(screen) { it == "echo hi\r\n[parthd@cachyos repo]$ echo hi\r\nhi\r\n[parthd@cachyos repo]$ " }
    }

    @Test
    fun keystrokesGoOutInOrderAndNeitherASplitCharacterNorALongPasteLosesAnything() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val screen = terminals.show(terminals.state.value.tabs.single().id)
        awaitCall(daemon, CREATE)

        val e = "é".toByteArray(Charsets.UTF_8)
        screen.transport.sendInput("ls\r".toByteArray())
        screen.transport.sendInput(byteArrayOf(e[0]))
        screen.transport.sendInput(byteArrayOf(e[1]))
        screen.transport.sendInput("\u0003".toByteArray())
        // Longer than the decoder's 4,096-character buffer.
        val paste = "é".repeat(5_000)
        screen.transport.sendInput(paste.toByteArray(Charsets.UTF_8))

        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(daemon).joinToString("") != "ls\ré\u0003$paste") {
            check(System.nanoTime() < deadline) { "writes were ${writes(daemon)}" }
            Thread.sleep(10)
        }
        assertFalse(writes(daemon).any { '\uFFFD' in it })
    }

    @Test
    fun aLaterLayoutResizesThePtyInsteadOfStartingAnother() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val screen = terminals.show(terminals.state.value.tabs.single().id)
        awaitCall(daemon, CREATE)

        screen.transport.sendResize(40, 30, 400, 600)
        val resize = awaitCall(daemon, RESIZE)
        assertEquals("40", resize.string("cols"))
        assertEquals("30", resize.string("rows"))
        assertEquals(1, daemon.calls.count { it.first == CREATE })
    }

    @Test
    fun aTerminalThatExitsShowsAsExited() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        val screen = terminals.show(tab.id)
        awaitCall(daemon, CREATE)

        daemon.notify("""{"type":"daemon.terminal_exit","terminalId":"${tab.id}","exitCode":3}""")
        runBlocking { terminals.state.awaitValue { it.tabs.single().exited } }
        assertEquals(3, screen.exitCode)
    }

    @Test
    fun aTerminalThatEndsBeforeItsFirstShowingOpensEndedAndAsksNothing() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-desk", "desktop prompt$ ")))
        val (terminals, _) = open(daemon)
        runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }
        daemon.notify("""{"type":"daemon.terminal_exit","terminalId":"t-desk","exitCode":0}""")
        runBlocking { terminals.state.awaitValue { it.tabs.single().exited } }
        val lists = daemon.calls.count { it.first == LIST }

        val screen = terminals.show("t-desk")
        assertEquals(0, screen.exitCode)
        Thread.sleep(200)
        assertEquals(lists, daemon.calls.count { it.first == LIST })
        assertTrue(daemon.calls.none { it.first == RESIZE })
    }

    @Test
    fun aRefusedCreateSaysWhyAndEnds() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":false,"error":"No PTY left"}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val screen = terminals.show(terminals.state.value.tabs.single().id)

        runBlocking { terminals.state.awaitValue { it.tabs.single().exited } }
        awaitScreen(screen) { "[No PTY left]" in it }
        assertEquals(-1, screen.exitCode)
    }

    @Test
    fun terminalsAlreadyRunningOpenAsTabsAndDrawTheDaemonsScreen() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-desk", "desktop prompt$ ")))
        val (terminals, _) = open(daemon)
        val tab = runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }.tabs.single()
        assertEquals("t-desk", tab.id)
        assertEquals(1, tab.number)

        val screen = terminals.show(tab.id)
        awaitScreen(screen) { it == RESET + "desktop prompt$ " }
        val resize = awaitCall(daemon, RESIZE)
        assertEquals("t-desk", resize.string("terminalId"))
    }

    @Test
    fun afterAReconnectARunningTerminalIsRedrawnAndAMissingOneEnds() {
        val first = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, ready) = open(first)
        terminals.create()
        terminals.create()
        val (kept, gone) = terminals.state.value.tabs
        val keptScreen = terminals.show(kept.id)
        terminals.show(gone.id)
        val deadline = System.nanoTime() + 5_000_000_000
        while (first.calls.count { it.first == CREATE } < 2) {
            check(System.nanoTime() < deadline) { "both terminals were not created" }
            Thread.sleep(10)
        }
        first.notify(data(kept.id, "output from before the drop"))
        awaitScreen(keptScreen) { "output from before the drop" in it }

        val second = ScriptedDaemon("[]", answers = mapOf(LIST to listed(kept.id, "the daemon's copy$ ")))
        ready.value = runBlocking { daemons.connect(second) }

        awaitScreen(keptScreen) { it.endsWith(RESET + "the daemon's copy$ ") }
        runBlocking { terminals.state.awaitValue { state -> state.tabs.first { it.id == gone.id }.exited } }
        assertFalse(terminals.state.value.tabs.first { it.id == kept.id }.exited)
    }

    @Test
    fun aClosedTerminalStopsItsPtyOnceFreesItsScreenAndStaysClosed() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        val screen = terminals.show(tab.id)
        awaitCall(daemon, CREATE)

        terminals.close(tab.id)
        assertEquals(tab.id, awaitCall(daemon, CLOSE).string("terminalId"))
        assertTrue(screen.closed)
        daemon.notify(data(tab.id, "exit\\r\\n"))
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"another","data":"x"}""")
        val withNew = runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }
        assertEquals(listOf("another"), withNew.tabs.map { it.id })
        assertEquals(1, daemon.calls.count { it.first == CLOSE })
    }

    @Test
    fun aTabClosedWhileItsCreateIsInFlightClosesThePtyOnceItExists() {
        val created = java.util.concurrent.CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        daemon.deferUntil = { method, _ -> created.takeIf { method == CREATE } }
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        val screen = terminals.show(tab.id)
        awaitCall(daemon, CREATE)

        terminals.close(tab.id)
        assertTrue(screen.closed)
        Thread.sleep(200)
        assertTrue(daemon.calls.none { it.first == CLOSE })
        created.countDown()
        assertEquals(tab.id, awaitCall(daemon, CLOSE).string("terminalId"))
        screen.transport.sendResize(40, 30, 400, 600)
        Thread.sleep(200)
        assertEquals(1, daemon.calls.count { it.first == CLOSE })
        assertTrue(daemon.calls.none { it.first == RESIZE })
    }

    @Test
    fun aRefusedListStopsTheSpinnerAndSaysWhy() {
        val daemon = ScriptedDaemon("[]", failing = setOf(LIST))
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        terminals.show()
        val state = runBlocking { terminals.state.awaitValue { !it.loading } }
        assertEquals("$LIST refused", state.error)
    }

    @Test
    fun anotherSessionsTerminalFramesReachNoTab() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        val screen = terminals.show(tab.id)
        awaitCall(daemon, CREATE)

        fun foreign(notification: String) = checkNotNull(daemon.socket).send(
            """{"jsonrpc":"2.0","type":"notification","method":"daemon.session_notification","params":{"sessionId":"other","notification":$notification}}""",
        )
        foreign(data(tab.id, "from another session"))
        foreign(data("t-other", "x"))
        foreign("""{"type":"daemon.terminal_exit","terminalId":"${tab.id}","exitCode":0}""")
        daemon.notify(data(tab.id, "mine"))
        awaitScreen(screen) { it == "mine" }
        assertEquals(listOf(tab.id), terminals.state.value.tabs.map { it.id })
        assertFalse(terminals.state.value.tabs.single().exited)
        assertEquals(null, screen.exitCode)
    }

    @Test
    fun closingAnExitedTabAsksTheDaemonNothing() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        terminals.show(tab.id)
        awaitCall(daemon, CREATE)
        daemon.notify("""{"type":"daemon.terminal_exit","terminalId":"${tab.id}","exitCode":0}""")
        runBlocking { terminals.state.awaitValue { it.tabs.single().exited } }

        terminals.close(tab.id)
        assertEquals(emptyList<TerminalTab>(), terminals.state.value.tabs)
        Thread.sleep(200)
        assertTrue(daemon.calls.none { it.first == CLOSE })
    }

    @Test
    fun anExistingTerminalKeepsAResizeMadeWhileItsScreenLoads() {
        val fetch = java.util.concurrent.CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-desk", "desktop prompt$ ")))
        val (terminals, _) = open(daemon)
        runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }
        daemon.deferUntil = { method, _ -> fetch.takeIf { method == LIST } }

        val screen = terminals.show("t-desk")
        Thread.sleep(200)
        screen.transport.sendResize(40, 30, 400, 600)
        fetch.countDown()
        awaitScreen(screen) { it == RESET + "desktop prompt$ " }
        Thread.sleep(300)
        val last = daemon.calls.last { it.first == RESIZE }.second
        assertEquals("40", last.string("cols"))
        assertEquals("30", last.string("rows"))
    }

    @Test
    fun outputAfterAClosedTabReachesNoFreedScreen() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":false,"error":"No PTY left"}"""))
        daemon.deferUntil = { method, _ -> java.util.concurrent.CountDownLatch(1).also { latch -> Thread { Thread.sleep(300); latch.countDown() }.start() }.takeIf { method == CREATE } }
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        val screen = terminals.show(tab.id)
        awaitCall(daemon, CREATE)

        terminals.close(tab.id)
        Thread.sleep(600)
        assertEquals("", screen.text)
        assertEquals(null, screen.exitCode)
    }

    @Test
    fun nothingIsAskedOfTheDaemonUntilTheTabOpens() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}"""))
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        Thread.sleep(300)
        assertTrue(daemon.calls.none { it.first.contains("terminal") })

        terminals.show()
        awaitCall(daemon, LIST)
    }

    /** Stands in for libghostty's session: keeps what was fed, and how it ended. */
    private class Recorded(val transport: GhosttyTerminalSession.Transport) : TerminalScreen {
        override val session: GhosttyTerminalSession? = null
        private val fed = StringBuffer()
        val text: String get() = fed.toString()

        @Volatile var exitCode: Int? = null
        @Volatile var closed = false

        override fun feed(data: ByteArray) {
            fed.append(String(data, Charsets.UTF_8))
        }

        override fun finish(exitCode: Int) {
            this.exitCode = exitCode
        }

        override fun close() {
            closed = true
        }
    }

    /** Makes the tab's screen and lays it out at 80 by 24, as the view does when it first shows. */
    private fun TerminalController.show(id: String): Recorded {
        val screen = attach(id) { Recorded(it) } as Recorded
        screen.transport.sendResize(80, 24, 800, 480)
        return screen
    }

    private fun open(daemon: ScriptedDaemon): Pair<TerminalController, MutableStateFlow<DaemonConnection?>> {
        val connection = runBlocking { daemons.connect(daemon) }
        val current = MutableStateFlow<DaemonConnection?>(connection)
        val terminals = TerminalController(SESSION, current, current, scope)
        terminals.show()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        return terminals to current
    }

    private fun awaitCall(daemon: ScriptedDaemon, method: String): JsonObject {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            daemon.calls.lastOrNull { it.first == method }?.let { return it.second }
            check(System.nanoTime() < deadline) { "no $method; calls were ${daemon.calls.map { it.first }}" }
            Thread.sleep(10)
        }
    }

    private fun awaitScreen(screen: Recorded, matches: (String) -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!matches(screen.text)) {
            check(System.nanoTime() < deadline) { "screen was <${screen.text}>" }
            Thread.sleep(10)
        }
    }

    private fun writes(daemon: ScriptedDaemon) = daemon.calls.filter { it.first == WRITE }.map { it.second.string("data") }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private suspend fun <T> kotlinx.coroutines.flow.StateFlow<T>.awaitValue(predicate: (T) -> Boolean): T {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            value.takeIf(predicate)?.let { return it }
            check(System.nanoTime() < deadline) { "state was $value" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val LIST = "daemon.list_terminals"
        const val CREATE = "daemon.create_terminal"
        const val WRITE = "daemon.write_terminal_data"
        const val RESIZE = "daemon.resize_terminal"
        const val CLOSE = "daemon.close_terminal"
        const val RESET = "\u001bc\u001b[3J\u001b[H\u001b[2J"

        fun data(id: String, text: String) = """{"type":"daemon.terminal_data","terminalId":"$id","data":"$text"}"""

        fun listed(id: String, screen: String) =
            """{"terminals":[{"id":"$id","cols":80,"rows":24,"state":{"serialized":"$screen","plainText":"$screen","cols":80,"rows":24}}]}"""
    }
}
