package dev.parthd.android.chat.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.termux.view.TerminalView
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.DaemonConnection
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** The Terminal tab drawn, so its view sizes the PTY and its extra keys reach the daemon. Native graphics give the font real metrics. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalPaneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun createNewTerminalStartsAPtyAtTheViewSizeAndTheExtraKeysTypeIntoIt() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        compose.setContent { FactoryTheme { Column(Modifier.size(360.dp, 640.dp)) { TerminalPane(terminals) } } }

        clickCreate()
        val create = await(daemon, "daemon.create_terminal")
        // A 12sp Geist Mono cell is far narrower than 360dp / 4, so the view, not the minimum, set the size.
        val cols = create.getValue("cols").jsonPrimitive.content.toInt()
        val rows = create.getValue("rows").jsonPrimitive.content.toInt()
        check(cols > 20 && rows > 10) { "the PTY was created at ${cols}x$rows" }
        compose.onNodeWithText("Terminal 1").assertExists()

        compose.onNodeWithContentDescription("Esc").performClick()
        compose.onNodeWithContentDescription("Ctrl").performClick()
        compose.onNodeWithContentDescription("/").performClick()
        compose.onNodeWithContentDescription("↑").performClick()
        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(daemon) != "\u001b\u001f\u001b[A") {
            compose.waitForIdle()
            check(System.nanoTime() < deadline) { "writes were <${writes(daemon)}>" }
            Thread.sleep(10)
        }

        compose.onNodeWithContentDescription("Close Terminal 1").performClick()
        await(daemon, "daemon.close_terminal")
        compose.onNodeWithText("Create new terminal").assertExists()
        assertEquals(emptyList<TerminalTab>(), terminals.state.value.tabs)
    }

    @Test
    fun anOfflineTerminalSaysSoAndNeverSendsWhatWasTypedOffline() {
        val first = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(first) }
        val connections = MutableStateFlow<DaemonConnection?>(connection)
        val ready = MutableStateFlow<DaemonConnection?>(connection)
        val terminals = TerminalController(SESSION, connections, ready, scope)
        compose.setContent { FactoryTheme { Column(Modifier.size(360.dp, 640.dp)) { TerminalPane(terminals) } } }
        clickCreate()
        await(first, "daemon.create_terminal")
        val tab = terminals.state.value.tabs.single()

        ready.value = null
        compose.waitUntil(5_000) { compose.onAllNodesWithText(OFFLINE).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Esc").performClick()
        tab.session.write("typed offline")
        compose.waitForIdle()
        Thread.sleep(300)
        assertEquals("", writes(first))

        val listed = """{"terminals":[{"id":"${tab.id}","cols":80,"rows":24,"state":{"serialized":"$ ","plainText":"$ ","cols":80,"rows":24}}]}"""
        val second = ScriptedDaemon("[]", answers = mapOf("daemon.list_terminals" to listed))
        reconnect(connections, ready, second)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(OFFLINE).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithContentDescription("Esc").performClick()
        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(second) != "\u001b") {
            compose.waitForIdle()
            check(System.nanoTime() < deadline) { "writes after the reconnect were <${writes(second)}>" }
            Thread.sleep(10)
        }
        assertEquals("", writes(first))
    }

    @Test
    fun aHeldArrowStopsRepeatingWhenItsKeyLocks() {
        val first = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(first) }
        val connections = MutableStateFlow<DaemonConnection?>(connection)
        val ready = MutableStateFlow<DaemonConnection?>(connection)
        val terminals = TerminalController(SESSION, connections, ready, scope)
        compose.setContent { FactoryTheme { Column(Modifier.size(360.dp, 640.dp)) { TerminalPane(terminals) } } }
        clickCreate()
        await(first, "daemon.create_terminal")
        val tab = terminals.state.value.tabs.single()

        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription("↑").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(600)
        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(first).split("\u001b[A").size - 1 < 3) {
            compose.mainClock.advanceTimeBy(50)
            check(System.nanoTime() < deadline) { "the held arrow sent <${writes(first)}>" }
            Thread.sleep(10)
        }

        // Offline locks the key under the finger, then the finger lifts.
        ready.value = null
        while (compose.onAllNodesWithText(OFFLINE).fetchSemanticsNodes().isEmpty()) {
            compose.mainClock.advanceTimeBy(16)
            check(System.nanoTime() < deadline) { "the key did not lock" }
            Thread.sleep(10)
        }
        val sent = writes(first)
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithContentDescription("↑").performTouchInput { up() }

        val listed = """{"terminals":[{"id":"${tab.id}","cols":80,"rows":24,"state":{"serialized":"$ ","plainText":"$ ","cols":80,"rows":24}}]}"""
        val second = ScriptedDaemon("[]", answers = mapOf("daemon.list_terminals" to listed))
        reconnect(connections, ready, second)
        while (terminals.state.value.offline) Thread.sleep(10)
        compose.mainClock.advanceTimeBy(1_000)
        Thread.sleep(300)
        compose.mainClock.advanceTimeBy(100)
        assertEquals(sent, writes(first))
        assertEquals("", writes(second))
    }

    @Test
    fun scrollingBackSurvivesResizeTabSwitchAndOutput() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        var paneWidth by mutableStateOf(360.dp)
        var paneHeight by mutableStateOf(640.dp)
        compose.setContent { FactoryTheme { Column(Modifier.size(paneWidth, paneHeight)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")
        val firstTab = terminals.state.value.tabs.single()
        val lines = (0 until 120).joinToString("\\r\\n") { "line-%03d".format(it) } + "\\r\\n"
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"${firstTab.id}","data":"$lines"}""")
        awaitUntil("scrollback to fill") {
            val view = findTerminalView()
            val emu = view?.currentSession?.emulator
            emu != null && emu.screen.activeTranscriptRows >= 60
        }

        val viewBefore = findTerminalView()!!
        compose.runOnUiThread {
            viewBefore.topRow = -40
            viewBefore.invalidate()
        }
        compose.waitForIdle()
        val topLineBefore = firstVisibleLine(viewBefore)
        val visibleBefore = visibleText(viewBefore)
        assertTrue("scrolled into history (topRow=${viewBefore.topRow})", viewBefore.topRow < 0)
        assertTrue("top line is a history line ($topLineBefore)", topLineBefore.startsWith("line-"))
        assertFalse("bottom line is off screen when scrolled back", visibleBefore.contains("line-119"))

        // Height-only shrink at the same width keeps the exact top history line anchored.
        paneHeight = 360.dp
        compose.waitForIdle()
        val viewAfterHeight = findTerminalView()!!
        assertEquals("height-only resize must keep the exact top line", topLineBefore, firstVisibleLine(viewAfterHeight))

        // Width + height resize and incoming output keep the exact top history line anchored.
        paneWidth = 500.dp
        paneHeight = 420.dp
        compose.waitForIdle()
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"${firstTab.id}","data":"prompt$ "}""")
        awaitUntil("prompt redraw to arrive") {
            firstTab.session.emulator?.screen?.getSelectedText(0, 0, firstTab.session.emulator.mColumns, firstTab.session.emulator.mRows)?.contains("prompt$") == true
        }
        val viewAfterResize = findTerminalView()!!
        val visibleAfterResize = visibleText(viewAfterResize)
        assertTrue("resize and redraw must keep scrollback (topRow=${viewAfterResize.topRow})", viewAfterResize.topRow < 0)
        assertEquals("width+height resize must keep the exact top line", topLineBefore, firstVisibleLine(viewAfterResize))
        assertFalse("bottom prompt stays off screen while reading history", visibleAfterResize.contains("prompt$"))

        compose.onNodeWithContentDescription("Create new terminal").performClick()
        awaitUntil("second tab") { terminals.state.value.tabs.size == 2 }
        compose.onNodeWithText("Terminal 1").performClick()
        compose.waitForIdle()
        val viewAfterTabSwitch = findTerminalView()!!
        val visibleAfterSwitch = visibleText(viewAfterTabSwitch)
        assertTrue("tab switch must restore scrollback (topRow=${viewAfterTabSwitch.topRow})", viewAfterTabSwitch.topRow < 0)
        assertEquals("tab switch must keep the exact top line", topLineBefore, firstVisibleLine(viewAfterTabSwitch))
        assertFalse("history stays visible after tab switch", visibleAfterSwitch.contains("prompt$"))

        // Pasting while scrolled back snaps back to row 0.
        compose.runOnUiThread {
            compose.activity.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("terminal", "pasted"))
            firstTab.session.onPasteTextFromClipboard()
        }
        compose.waitForIdle()
        val viewAfterPaste = findTerminalView()!!
        assertEquals("paste returns to bottom", 0, viewAfterPaste.topRow)
        assertTrue("bottom prompt is visible again after paste", visibleText(viewAfterPaste).contains("prompt$"))

        // Scroll back again and verify typing also returns to row 0.
        compose.runOnUiThread {
            viewAfterPaste.topRow = -40
            viewAfterPaste.invalidate()
        }
        compose.waitForIdle()
        assertTrue("scrolled back before typing", viewAfterPaste.topRow < 0)
        compose.onNodeWithContentDescription("Esc").performClick()
        compose.waitForIdle()
        val viewAfterTyping = findTerminalView()!!
        assertEquals("typing returns to bottom", 0, viewAfterTyping.topRow)
        assertTrue("bottom prompt is visible again after typing", visibleText(viewAfterTyping).contains("prompt$"))
    }

    private fun firstVisibleLine(view: TerminalView): String =
        visibleText(view).lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()

    private fun findTerminalView(): TerminalView? {
        var found: TerminalView? = null
        compose.runOnUiThread {
            fun walk(v: View) {
                if (found != null) return
                if (v is TerminalView) {
                    found = v
                    return
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(compose.activity.window.decorView)
        }
        return found
    }

    private fun visibleText(view: TerminalView): String {
        var text = ""
        compose.runOnUiThread {
            val emu = view.currentSession?.emulator ?: return@runOnUiThread
            text = emu.screen.getSelectedText(0, view.topRow, emu.mColumns, view.topRow + emu.mRows - 1)
        }
        return text
    }

    private fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            compose.waitForIdle()
            if (done()) return
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    private fun reconnect(connections: MutableStateFlow<DaemonConnection?>, ready: MutableStateFlow<DaemonConnection?>, daemon: ScriptedDaemon) {
        val connection = runBlocking { daemons.connect(daemon) }
        connections.value = connection
        Thread.sleep(200)
        ready.value = connection
    }

    /** The pane shows "Create new terminal" only after the first `daemon.list_terminals` answer. */
    private fun clickCreate() {
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Create new terminal").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Create new terminal").performClick()
    }

    private fun writes(daemon: ScriptedDaemon) =
        daemon.calls.filter { it.first == "daemon.write_terminal_data" }.joinToString("") { it.second.getValue("data").jsonPrimitive.content }

    private fun await(daemon: ScriptedDaemon, method: String): JsonObject {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            compose.waitForIdle()
            daemon.calls.lastOrNull { it.first == method }?.let { return it.second }
            check(System.nanoTime() < deadline) { "no $method; calls were ${daemon.calls.map { it.first }}" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val OFFLINE = "Offline. Reconnect to type."
    }
}
