package dev.parthd.android.screens

import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.terminal.TerminalController
import dev.parthd.android.chat.terminal.TerminalPane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A shell with colored `ls` output, so the palette shows. */
private const val SCREEN =
    "[parthd@cachyos anDroid]$ ls --color\\r\\n" +
        "\\u001b[0m\\u001b[01;34mapp\\u001b[0m  build.gradle.kts  \\u001b[01;34mdocs\\u001b[0m  \\u001b[01;32mgradlew\\u001b[0m  \\u001b[01;34mprotocol\\u001b[0m  SPEC.md  \\u001b[01;34mterminal\\u001b[0m\\r\\n" +
        "[parthd@cachyos anDroid]$ git status --short\\r\\n" +
        " \\u001b[31mM\\u001b[m app/build.gradle.kts\\r\\n" +
        "\\u001b[32mA\\u001b[m  terminal/README.md\\r\\n" +
        "\\u001b[31m??\\u001b[m local.properties\\r\\n" +
        "[parthd@cachyos anDroid]$ "

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1400dp-xxhdpi")
class TerminalScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun terminalDark() = shoot("terminal-dark", dark = true)

    @Test
    fun terminalLight() = shoot("terminal-light", dark = false)

    private fun shoot(name: String, dark: Boolean) {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        compose.screenshot(name, dark = dark, prepare = {
            // The button shows once list_terminals answers, which a loaded machine can delay past the first idle.
            settle { onAllNodesWithText("Create new terminal").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Create new terminal").performClick()
            settle { daemon.calls.any { it.first == "daemon.create_terminal" } }
            val id = terminals.state.value.tabs.single().id
            daemon.notify("""{"type":"daemon.terminal_data","terminalId":"$id","data":"$SCREEN"}""")
            settle { terminals.state.value.tabs.single().session.emulator?.screen?.transcriptText?.contains("local.properties") == true }
        }) {
            TerminalPane(terminals, Modifier.height(520.dp))
        }
    }

    /** Robolectric runs main-thread work, where the emulator takes output, only while the test idles it. */
    private fun settle(done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!done()) {
            check(System.nanoTime() < deadline) { "timed out" }
            compose.waitForIdle()
            Thread.sleep(10)
        }
        compose.waitForIdle()
    }
}
