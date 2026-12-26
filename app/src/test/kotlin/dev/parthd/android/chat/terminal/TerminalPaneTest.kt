package dev.parthd.android.chat.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.termux.view.TerminalView
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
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
import java.time.Duration
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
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
        compose.onNodeWithContentDescription("Tab").performClick()
        compose.onNodeWithContentDescription("Ctrl").performClick()
        compose.runOnUiThread {
            findTerminalView()!!.onKeyDown(KeyEvent.KEYCODE_C, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C))
        }
        compose.onNodeWithContentDescription("↑").performClick()
        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(daemon) != "\u001b\t\u0003\u001b[A") {
            compose.waitForIdle()
            check(System.nanoTime() < deadline) { "writes were <${writes(daemon)}>" }
            Thread.sleep(10)
        }

        compose.onNodeWithContentDescription("Terminal options").performClick()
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
        val connections = MutableStateFlow<ReadyStretch?>(connection)
        val ready = MutableStateFlow<ReadyStretch?>(connection)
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
        val connections = MutableStateFlow<ReadyStretch?>(connection)
        val ready = MutableStateFlow<ReadyStretch?>(connection)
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

        paneHeight = 360.dp
        compose.waitForIdle()
        val viewAfterHeight = findTerminalView()!!
        assertEquals("height-only resize must keep the exact top line", topLineBefore, firstVisibleLine(viewAfterHeight))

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

        compose.onNodeWithContentDescription("Terminal options").performClick()
        compose.onNodeWithContentDescription("Create new terminal").performClick()
        awaitUntil("second tab") { terminals.state.value.tabs.size == 2 }
        compose.onNodeWithText("Terminal 1").performClick()
        compose.waitForIdle()
        val viewAfterTabSwitch = findTerminalView()!!
        val visibleAfterSwitch = visibleText(viewAfterTabSwitch)
        assertTrue("tab switch must restore scrollback (topRow=${viewAfterTabSwitch.topRow})", viewAfterTabSwitch.topRow < 0)
        assertEquals("tab switch must keep the exact top line", topLineBefore, firstVisibleLine(viewAfterTabSwitch))
        assertFalse("history stays visible after tab switch", visibleAfterSwitch.contains("prompt$"))

        compose.runOnUiThread {
            compose.activity.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("terminal", "pasted"))
            firstTab.session.onPasteTextFromClipboard()
        }
        compose.waitForIdle()
        val viewAfterPaste = findTerminalView()!!
        assertEquals("paste returns to bottom", 0, viewAfterPaste.topRow)
        assertTrue("bottom prompt is visible again after paste", visibleText(viewAfterPaste).contains("prompt$"))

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

    @Test
    @Config(qualifiers = "w800dp-h900dp")
    fun wrappedContinuationAtTopStaysAnchoredOnHalfWidthReflow() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        var paneWidth by mutableStateOf(640.dp)
        compose.setContent { FactoryTheme { Column(Modifier.size(paneWidth, 640.dp)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")
        val tab = terminals.state.value.tabs.single()
        awaitUntil("emulator initialized") { findTerminalView()?.currentSession?.emulator != null }
        var viewBefore = findTerminalView()!!
        while (viewBefore.currentSession!!.emulator!!.mColumns % 2 != 0) {
            paneWidth -= 8.dp
            compose.waitForIdle()
            viewBefore = findTerminalView()!!
        }
        val oldCols = viewBefore.currentSession!!.emulator!!.mColumns
        assertEquals("precondition: even column count", 0, oldCols % 2)

        val payload = buildString {
            repeat(40) { append("pad-%03d\\r\\n".format(it)) }
            append("A".repeat(oldCols))
            append("CONT-MARKER\\r\\n")
            repeat(60) { append("tail-%03d\\r\\n".format(it)) }
        }
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"${tab.id}","data":"$payload"}""")
        awaitUntil("wrapped continuation in transcript") {
            val emu = findTerminalView()?.currentSession?.emulator ?: return@awaitUntil false
            emu.screen.activeTranscriptRows >= 60 && emu.screen.transcriptText.contains("CONT-MARKER")
        }

        val emuBefore = viewBefore.currentSession!!.emulator!!
        val targetRow = (-emuBefore.screen.activeTranscriptRows..0).first { r ->
            emuBefore.screen.getSelectedText(0, r, emuBefore.mColumns, r).trim() == "CONT-MARKER"
        }
        compose.runOnUiThread {
            viewBefore.topRow = targetRow
            viewBefore.invalidate()
        }
        compose.waitForIdle()
        assertEquals("CONT-MARKER", firstVisibleLine(viewBefore))

        val density = compose.activity.resources.displayMetrics.density
        val paddingDp = paneWidth - (viewBefore.width / density).dp
        paneWidth = paddingDp + (((viewBefore.width + 1) / 2f) / density).dp
        compose.waitForIdle()
        val viewAfter = findTerminalView()!!
        val newCols = viewAfter.currentSession!!.emulator!!.mColumns
        assertEquals("precondition: half-width reflow divides old columns exactly", oldCols / 2, newCols)
        assertEquals("wrapped continuation at top must stay anchored across half-width reflow", "CONT-MARKER", firstVisibleLine(viewAfter))
    }

    @Test
    @Config(qualifiers = "w800dp-h900dp")
    fun inactiveTabOutputBeforeResizeStaysAnchored() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        var paneWidth by mutableStateOf(640.dp)
        var paneHeight by mutableStateOf(640.dp)
        compose.setContent { FactoryTheme { Column(Modifier.size(paneWidth, paneHeight)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")
        val firstTab = terminals.state.value.tabs.single()
        awaitUntil("emulator initialized") { findTerminalView()?.currentSession?.emulator != null }
        val oldCols = findTerminalView()!!.currentSession!!.emulator!!.mColumns
        val initialLines = (0 until 100).joinToString("\\r\\n") { "line-%03d-".format(it) + "x".repeat(oldCols - 11) } + "\\r\\n"
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"${firstTab.id}","data":"$initialLines"}""")
        awaitUntil("initial scrollback") {
            val emu = findTerminalView()?.currentSession?.emulator
            emu != null && emu.screen.activeTranscriptRows >= 50
        }

        val viewBefore = findTerminalView()!!
        compose.runOnUiThread {
            viewBefore.topRow = -40
            viewBefore.invalidate()
        }
        compose.waitForIdle()
        val topLineBefore = firstVisibleLine(viewBefore)
        val topPrefix = topLineBefore.take(9)
        assertTrue("top line is in history ($topLineBefore)", topPrefix.startsWith("line-"))

        compose.onNodeWithContentDescription("Terminal options").performClick()
        compose.onNodeWithContentDescription("Create new terminal").performClick()
        awaitUntil("second tab active") { terminals.state.value.tabs.size == 2 && terminals.state.value.selected != firstTab.id }

        val bgLines = (0 until 20).joinToString("\\r\\n") { "bg-%02d-".format(it) + "w".repeat(oldCols - 8) } + "\\r\\n"
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"${firstTab.id}","data":"$bgLines"}""")
        awaitUntil("inactive tab processed output") {
            (firstTab.session.emulator?.scrollCounter ?: 0) >= 20
        }

        paneWidth = 300.dp
        paneHeight = 360.dp
        compose.waitForIdle()

        compose.onNodeWithText("Terminal 1").performClick()
        compose.waitForIdle()
        val viewAfter = findTerminalView()!!
        val topAfter = firstVisibleLine(viewAfter)
        assertEquals("inactive tab must apply pending output shifts before resize reflow", topPrefix, topAfter.take(9))
    }

    @Test
    fun altExtraKeyAppliesOneShotEscapePrefixToTheNextKey() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        compose.setContent { FactoryTheme { Column(Modifier.size(360.dp, 640.dp)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")

        compose.onNodeWithContentDescription("Alt").performClick()
        compose.runOnUiThread {
            findTerminalView()!!.onKeyDown(KeyEvent.KEYCODE_B, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B))
            findTerminalView()!!.onKeyDown(KeyEvent.KEYCODE_C, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C))
        }
        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(daemon) != "\u001bbc") {
            compose.waitForIdle()
            check(System.nanoTime() < deadline) { "writes were <${writes(daemon)}>" }
            Thread.sleep(10)
        }
    }

    @Test
    fun swipingHorizontallyFromAnArrowKeyScrollsWithoutSendingAnArrow() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        compose.setContent { FactoryTheme { Column(Modifier.size(240.dp, 640.dp)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")

        val beforeLeft = compose.onNodeWithContentDescription("←").fetchSemanticsNode().boundsInRoot.left
        compose.onNodeWithContentDescription("←").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        Thread.sleep(150)
        compose.waitForIdle()
        val afterLeft = compose.onNodeWithContentDescription("←").fetchSemanticsNode().boundsInRoot.left
        assertTrue("extra-key strip should scroll left on swipe (before=$beforeLeft after=$afterLeft)", afterLeft < beforeLeft)
        assertEquals("swiping from an arrow key must not send arrow input", "", writes(daemon))
    }

    @Test
    fun shortHomePathAndLiveFolderFlowUpdateTheTerminalHeader() {
        assertEquals("~/x", shortHomePath("/home/dev/x"))
        assertEquals("~/x", shortHomePath("/Users/dev/x"))
        assertEquals("~", shortHomePath("/home/dev"))
        assertEquals("/opt/work", shortHomePath("/opt/work"))

        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val folder = MutableStateFlow<String?>(null)
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope, folder = folder)
        compose.setContent { FactoryTheme { Column(Modifier.size(360.dp, 640.dp)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")
        compose.onNodeWithText("Terminal 1").assertIsDisplayed()

        // A folder arriving after the terminal opened still updates the header live.
        folder.value = "/home/dev/workspace/app"
        compose.waitUntil(5_000) { compose.onAllNodesWithText("~/workspace/app", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("~/workspace/app", substring = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp-xxhdpi")
    fun terminalHeaderGivesRemainingWidthToFolderWithoutFreeSpaceBesideIt() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val mediumPath = "/home/dev/projects/anDroid-app"
        val longPath = "/home/dev/workspace/really/deep/nested/project/anDroid"
        val folder = MutableStateFlow<String?>(mediumPath)
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope, folder = folder)
        compose.setContent { FactoryTheme { Column(Modifier.size(360.dp, 640.dp)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")
        compose.waitForIdle()

        val mediumShort = shortHomePath(mediumPath)
        val mediumNode = compose.onNodeWithText(mediumShort)
        mediumNode.assertIsDisplayed()
        val mediumLayout = mutableListOf<TextLayoutResult>()
        mediumNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(mediumLayout) }
        val ml = mediumLayout.single()
        assertFalse("medium folder should fit in remaining header width without ellipsis", ml.isLineEllipsized(0))
        assertEquals("all characters of medium folder fit", mediumShort.length, ml.getLineEnd(0, visibleEnd = true))

        folder.value = longPath
        val longShort = shortHomePath(longPath)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(longShort).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()

        val titleBounds = compose.onNodeWithText("Terminal 1").fetchSemanticsNode().boundsInRoot
        val folderBounds = compose.onNodeWithText(longShort).fetchSemanticsNode().boundsInRoot
        val menuBounds = compose.onNodeWithContentDescription("Terminal options").fetchSemanticsNode().boundsInRoot
        val availableTitleRow = menuBounds.left - titleBounds.left
        assertTrue(
            "folder width (${folderBounds.width}) should exceed half the title row ($availableTitleRow)",
            folderBounds.width > availableTitleRow / 2f,
        )
        val trailingGap = menuBounds.left - folderBounds.right
        val maxGapPx = with(compose.density) { 8.dp.toPx() }
        assertTrue(
            "truncated folder should use the row width instead of leaving ${trailingGap}px empty before menu",
            trailingGap <= maxGapPx,
        )
        val longLayout = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(longShort).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(longLayout) }
        assertTrue("long folder ellipsizes at 360dp", longLayout.single().isLineEllipsized(0))
        assertEquals("long folder stays single line", 1, longLayout.single().lineCount)
    }

    @Test
    fun switchingAwayFromTerminalDismissesSoftKeyboard() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        var showTerminal by mutableStateOf(true)
        compose.setContent {
            FactoryTheme {
                Column(Modifier.size(360.dp, 640.dp)) {
                    if (showTerminal) TerminalPane(terminals) else BasicText("Changes")
                }
            }
        }

        clickCreate()
        await(daemon, "daemon.create_terminal")
        awaitUntil("TerminalView emulator ready") { findTerminalView()?.currentSession?.emulator != null }
        val imm = compose.activity.getSystemService(InputMethodManager::class.java)

        val terminalView = findTerminalView()!!
        tapTerminal(terminalView)
        assertTrue("tapping the terminal should focus TerminalView", terminalView.isFocused)
        assertTrue("tapping the terminal should open the soft keyboard", shadowOf(imm).isSoftInputVisible)

        showTerminal = false
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Changes").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertFalse("leaving TerminalPane must hide the soft keyboard", shadowOf(imm).isSoftInputVisible)
    }

    @Test
    @Config(qualifiers = "w800dp-h900dp")
    fun switchingAwayFromUnfocusedTerminalKeepsOtherFieldKeyboardVisible() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        var showTerminal by mutableStateOf(true)
        compose.setContent {
            FactoryTheme {
                val composerState = rememberTextFieldState()
                Row(Modifier.size(720.dp, 640.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        BasicTextField(composerState, Modifier.size(320.dp, 64.dp).testTag("composer"))
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (showTerminal) TerminalPane(terminals) else BasicText("Changes")
                    }
                }
            }
        }

        clickCreate()
        await(daemon, "daemon.create_terminal")
        awaitUntil("TerminalView emulator ready") { findTerminalView()?.currentSession?.emulator != null }
        val imm = compose.activity.getSystemService(InputMethodManager::class.java)
        val composer = compose.onNodeWithTag("composer")

        composer.performClick()
        compose.waitForIdle()
        composer.assertIsFocused()
        assertTrue("focusing the side-by-side composer should open the soft keyboard", shadowOf(imm).isSoftInputVisible)

        showTerminal = false
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Changes").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        composer.assertIsFocused()
        assertTrue("leaving an unfocused TerminalPane must keep the composer's soft keyboard visible", shadowOf(imm).isSoftInputVisible)

        showTerminal = true
        awaitUntil("TerminalView re-attached") { findTerminalView()?.currentSession?.emulator != null }
        val reattached = findTerminalView()!!
        tapTerminal(reattached)
        assertTrue("tapping TerminalView should focus it", reattached.isFocused)
        assertTrue("tapping TerminalView should open the soft keyboard", shadowOf(imm).isSoftInputVisible)

        composer.performClick()
        compose.waitForIdle()
        composer.assertIsFocused()
        assertFalse("focusing the composer should move focus off TerminalView", reattached.isFocused)
        assertTrue("focusing the composer after Terminal should keep the soft keyboard visible", shadowOf(imm).isSoftInputVisible)

        showTerminal = false
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Changes").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        composer.assertIsFocused()
        assertTrue("leaving TerminalPane after focus moved to the composer must not hide the soft keyboard", shadowOf(imm).isSoftInputVisible)
    }

    @Test
    @Config(qualifiers = "w800dp-h900dp")
    fun extraKeysFillTheBarEvenlyWhenWide() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        compose.setContent { FactoryTheme { Column(Modifier.size(720.dp, 640.dp)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")

        val labels = listOf("Esc", "Tab", "Ctrl", "Alt", "←", "↑", "↓", "→")
        val bounds = labels.map { compose.onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot }
        val density = compose.activity.resources.displayMetrics.density
        val barWidthPx = 720f * density
        val expectedKeyPx = barWidthPx / labels.size
        val tolerancePx = 1f * density
        bounds.forEachIndexed { index, rect ->
            val diff = kotlin.math.abs(rect.width - expectedKeyPx)
            assertTrue("key ${labels[index]} width ${rect.width}px should be within ${tolerancePx}px of ${expectedKeyPx}px", diff <= tolerancePx)
        }
        assertTrue("last key right (${bounds.last().right}) should reach bar right ($barWidthPx)", kotlin.math.abs(bounds.last().right - barWidthPx) <= 1f)
    }

    @Test
    fun modifierExtraKeysExposeArmedStateSemanticsForTalkBack() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        compose.setContent { FactoryTheme { Column(Modifier.size(360.dp, 640.dp)) { TerminalPane(terminals) } } }

        clickCreate()
        await(daemon, "daemon.create_terminal")

        val ctrl = compose.onNodeWithContentDescription("Ctrl")
        val alt = compose.onNodeWithContentDescription("Alt")
        ctrl.assertIsOff().assert(hasStateDescription("Off"))
        alt.assertIsOff().assert(hasStateDescription("Off"))

        ctrl.performClick()
        ctrl.assertIsOn().assert(hasStateDescription("Armed"))
        alt.assertIsOff().assert(hasStateDescription("Off"))

        ctrl.performClick()
        ctrl.assertIsOff().assert(hasStateDescription("Off"))

        alt.performClick()
        alt.assertIsOn().assert(hasStateDescription("Armed"))

        compose.runOnUiThread {
            findTerminalView()!!.onKeyDown(KeyEvent.KEYCODE_B, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B))
        }
        compose.waitForIdle()
        alt.assertIsOff().assert(hasStateDescription("Off"))
    }

    private fun tapTerminal(terminalView: TerminalView) {
        compose.runOnUiThread {
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            val up = MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_UP, 20f, 20f, 0)
            terminalView.onTouchEvent(down)
            terminalView.onTouchEvent(up)
            down.recycle()
            up.recycle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout() + 50L))
        }
        compose.waitForIdle()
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

    private fun reconnect(connections: MutableStateFlow<ReadyStretch?>, ready: MutableStateFlow<ReadyStretch?>, daemon: ScriptedDaemon) {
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
