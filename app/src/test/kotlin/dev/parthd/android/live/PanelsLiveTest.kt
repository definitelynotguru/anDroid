package dev.parthd.android.live

import dev.parthd.android.MachineId
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.SIDEBAR_TAG
import dev.parthd.android.Screen
import dev.parthd.android.SidebarState
import dev.parthd.android.SidebarToggle
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.ui.theme.FactoryTheme
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Changes, Files, and Terminal opened on a real session at Compact and at Expanded, then kept across a window class change that
 * recreates the activity, with the same terminal still echoing. Run with `scripts/live-lanes.sh run <port> '*PanelsLiveTest*'`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PanelsLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()
    private var router = NavRouter()
    private val sidebar = SidebarState()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        opened?.close()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun atCompactTheRealPanelsOpenAsAPageAndTheTerminalStillEchoesBesideTheChatAtExpanded() {
        val (live, chat, content) = openSession("anDroid live panels compact")
        openAll(live, "compact")
        assertTrue("the page replaces the chat", compose.onAllNodes(hasContentDescription(MENU)).fetchSemanticsNodes().isEmpty())
        val terminal = echo(chat, "panels-compact-before")

        cross("w900dp-h600dp", content)

        assertKept(chat, terminal)
        compose.onNode(hasContentDescription(MENU)).assertExists()
        assertTrue("the docked sidebar steps aside", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        echo(chat, "panels-expanded-after", terminal)
        shot(live, "panels-compact-to-expanded-terminal")
        pill("Changes").performClick()
        waitForText(CHANGED)
        shot(live, "panels-compact-to-expanded-changes")
    }

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun atExpandedTheRealPanelsOpenBesideTheChatAndTheTerminalStillEchoesAsAPageAtCompact() {
        val (live, chat, content) = openSession("anDroid live panels expanded")
        openAll(live, "expanded")
        compose.onNode(hasContentDescription(MENU)).assertExists()
        assertTrue("the docked sidebar steps aside", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        val terminal = echo(chat, "panels-expanded-before")

        cross("w412dp-h915dp", content)

        assertKept(chat, terminal)
        echo(chat, "panels-compact-after", terminal)
        shot(live, "panels-expanded-to-compact-terminal")
        compose.onNode(hasContentDescription("Close panel") and inPanel).performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription(MENU)).assertExists()
        shot(live, "panels-expanded-to-compact-closed")
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun terminalScrollbackSurvivesAClassChangeOnARealDaemon() {
        val (live, _, content) = openSession("anDroid live terminal scrollback")
        compose.onNode(hasContentDescription("Show panel")).performClick()
        compose.onNodeWithText("A shell on the session computer").performClick()
        waitForText("Create new terminal")
        compose.onNodeWithText("Create new terminal").performClick()
        waitForText("Terminal 1")

        compose.waitUntil(LOAD_MS) { findTerminalView()?.currentSession?.emulator != null }
        val before = checkNotNull(findTerminalView())
        val session = checkNotNull(before.currentSession)
        awaitScreen(session) { it.isNotBlank() }
        "seq -f 'hist-%03g' 1 120; echo done-scroll\r".codePoints().forEach { session.writeCodePoint(false, it) }
        awaitScreen(session) { screen -> screen.lines().any { it.trim() == "done-scroll" } && (session.emulator?.screen?.activeTranscriptRows ?: 0) >= 60 }

        compose.runOnUiThread { before.topRow = -40 }
        compose.waitForIdle()
        assertTrue("scrolled up into history before crossing (topRow=${before.topRow})", before.topRow < 0)
        val beforeVisible = visibleText(before)
        assertTrue("earlier history is visible before crossing: $beforeVisible", beforeVisible.contains("hist-0"))
        assertFalse("bottom marker is off-screen while scrolled back", beforeVisible.contains("done-scroll"))

        cross("w900dp-h600dp", content)

        compose.waitUntil(LOAD_MS) {
            val view = findTerminalView()
            view != null && view.width > 0 && view.currentSession?.emulator != null
        }
        val after = checkNotNull(findTerminalView())
        assertTrue("same terminal session survives crossing", after.currentSession === session)
        assertTrue("crossing keeps scrollback (topRow=${after.topRow})", after.topRow < 0)
        val afterVisible = visibleText(after)
        assertTrue("earlier history stays visible after crossing: $afterVisible", afterVisible.contains("hist-0"))
        assertFalse("crossing does not snap back to the bottom marker", afterVisible.contains("done-scroll"))
        shot(live, "panels-terminal-scrollback-after-cross")
    }

    /** A real session in a git folder with one uncommitted file, shown in AdaptiveNav as the app does, once it has loaded. */
    private fun openSession(title: String): Triple<LiveDaemon, ChatController, @Composable () -> Unit> {
        val live = LiveDaemon().also { opened = it }
        git(live.folder, "init", "-q")
        File(live.folder, "README.md").writeText("# lane\n")
        git(live.folder, "add", "README.md")
        git(live.folder, "commit", "-q", "-m", "Start the lane repository")
        File(live.folder, CHANGED).writeText("An uncommitted change\n")
        val id = live.newSession(title).sessionId
        val chat = live.chat(id)
        cleanups += { chat.terminals.state.value.tabs.forEach { chat.terminals.close(it.id) } }
        router = NavRouter(NavStack(listOf(Screen.Session(OpenSession(MachineId(LIVE_MACHINE), id, title)))))
        val content: @Composable () -> Unit = {
            FactoryTheme {
                AdaptiveNav(
                    router = router,
                    sidebarState = sidebar,
                    sidebar = { toggle ->
                        Column {
                            SidebarToggle(toggle)
                            BasicText("Sidebar")
                        }
                    },
                    home = { BasicText("New session screen") },
                    screen = { screen -> if (screen is Screen.Session) key(screen.open.sessionId) { ChatScreen(chat, screen.open.title, onBack = {}) } },
                )
            }
        }
        compose.setContent(content)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        return Triple(live, chat, content)
    }

    /** The chip opens Changes, then the plus adds Files and Terminal, with a terminal started, as a user gets there. */
    private fun openAll(live: LiveDaemon, size: String) {
        waitForText("Review")
        compose.onNodeWithText("Review").performClick()
        waitForText(CHANGED)
        shot(live, "panels-$size-changes")
        compose.onNode(hasContentDescription("Add panel")).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        waitForText("README.md")
        shot(live, "panels-$size-files")
        compose.onNode(hasContentDescription("Add panel")).performClick()
        compose.onNodeWithText("A shell on the session computer").performClick()
        waitForText("Create new terminal")
        compose.onNodeWithText("Create new terminal").performClick()
        waitForText("Terminal 1")
    }

    private fun assertKept(chat: ChatController, terminal: TerminalSession) {
        for (tab in listOf("Changes", "Files", "Terminal")) pill(tab).assertExists()
        pill("Terminal").assert(isSelected())
        waitForText("Terminal 1")
        assertEquals("the class change keeps the one terminal", listOf(terminal), chat.terminals.state.value.tabs.map { it.session })
    }

    /** Types an echo into the terminal shown once its shell has drawn, and waits for its output, in [expected] when given. */
    private fun echo(chat: ChatController, word: String, expected: TerminalSession? = null): TerminalSession {
        compose.waitUntil(LOAD_MS) { chat.terminals.state.value.tabs.singleOrNull()?.session?.emulator != null }
        val session = chat.terminals.state.value.tabs.single().session
        if (expected != null) assertTrue("the same terminal", session === expected)
        awaitScreen(session) { it.isNotBlank() }
        "echo $word\r".codePoints().forEach { session.writeCodePoint(false, it) }
        awaitScreen(session) { screen -> screen.lines().any { it.trim() == word } }
        return session
    }

    /** Runs the main looper, where the emulator takes output, until the screen's text matches. */
    private fun awaitScreen(session: TerminalSession, matches: (String) -> Boolean) {
        val deadline = System.currentTimeMillis() + LOAD_MS
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
            val text = session.emulator?.screen?.transcriptText.orEmpty()
            if (matches(text)) return
            check(System.currentTimeMillis() < deadline) { "screen was <$text>" }
            Thread.sleep(50)
        }
    }

    private val inPanel = hasAnyAncestor(hasTestTag("session panel"))

    private fun pill(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag("session panel tabs")))

    private fun cross(qualifiers: String, content: @Composable () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recreated = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (savedInstanceState != null) (activity as ComponentActivity).setContent(content = content)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(recreated)
        cleanups += { app.unregisterActivityLifecycleCallbacks(recreated) }
        RuntimeEnvironment.setQualifiers(qualifiers)
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
    }

    private fun findTerminalView(): TerminalView? {
        fun search(view: View): TerminalView? {
            if (view is TerminalView) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) search(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        return search(compose.activity.window.decorView)
    }

    private fun visibleText(view: TerminalView): String {
        val emulator = checkNotNull(view.currentSession?.emulator)
        val top = view.topRow
        return emulator.screen.getSelectedText(0, top, emulator.mColumns - 1, top + emulator.mRows - 1)
    }

    private fun waitForText(text: String) = compose.waitUntil(LOAD_MS) {
        compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun shot(live: LiveDaemon, name: String) {
        compose.waitForIdle()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        live.shots.mkdirs()
        val file = File(live.shots, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("LIVE screenshot ${file.absolutePath}")
    }

    private fun git(folder: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(folder).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    private companion object {
        const val CHANGED = "notes.txt"
        const val MENU = "Session menu"
        const val LOAD_MS = 30_000L
    }
}
