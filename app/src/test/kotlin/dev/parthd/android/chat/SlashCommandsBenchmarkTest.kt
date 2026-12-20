package dev.parthd.android.chat

import dev.parthd.android.MachineId

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Opening a [MESSAGES]-message session to a ready composer, then typing `/`, cold after the open
 * and warm after that, to a menu that holds the custom commands and skills. Skipped unless
 * `SLASH_BENCH` is set, so the gate does not pay for it. The same class runs at trunk, which has no
 * menu, so there the slash times the bare keystroke.
 * `SLASH_BENCH_WARMUPS` and `SLASH_BENCH_RUNS` set the counts for a steady-state run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class SlashCommandsBenchmarkTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun openASessionThenTypeASlash() {
        assumeTrue("SLASH_BENCH is not set", !System.getenv("SLASH_BENCH").isNullOrBlank())
        val warmups = System.getenv("SLASH_BENCH_WARMUPS")?.toIntOrNull() ?: WARMUPS
        val runs = System.getenv("SLASH_BENCH_RUNS")?.toIntOrNull() ?: RUNS
        val context = ApplicationProvider.getApplicationContext<Context>()
        val menu = context.resources.getIdentifier("slash_empty", "string", context.packageName) != 0
        val broker = ApprovalsBroker()
        val daemons = DaemonHarness(broker)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemon = ScriptedDaemon(TRANSCRIPT, answers = mapOf("daemon.list_commands" to COMMANDS), skills = SKILLS)
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        var chat by mutableStateOf<ChatController?>(null)
        compose.setContent { FactoryTheme { chat?.let { ChatScreen(it, "Bench", onBack = {}) } } }

        fun shows(text: String) = compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        fun open(): Double {
            val started = System.nanoTime()
            compose.runOnUiThread { chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope) }
            compose.waitUntil(TIMEOUT_MS) { chat?.status?.value == ChatStatus.Ready && shows(READY) }
            return (System.nanoTime() - started) / 1e6
        }
        fun close() {
            compose.runOnUiThread {
                chat?.close()
                chat = null
            }
            compose.waitForIdle()
        }
        // At trunk this times the bare keystroke, so head minus trunk is what the menu adds.
        fun slash(): Double {
            val started = System.nanoTime()
            compose.onNode(hasSetTextAction()).performTextReplacement("/")
            compose.waitForIdle()
            if (menu) compose.waitUntil(TIMEOUT_MS) { shows("/compress") && !shows(LOADING) }
            val millis = (System.nanoTime() - started) / 1e6
            compose.onNode(hasSetTextAction()).performTextReplacement("")
            compose.waitForIdle()
            return millis
        }
        fun median(values: List<Double>) = values.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
        fun report(name: String, values: List<Double>) = println(
            "BENCH $name messages=$MESSAGES warmups=$warmups runs=$runs median=%.3f ms min=%.3f max=%.3f".format(median(values), values.min(), values.max()),
        )

        try {
            repeat(warmups) {
                open()
                repeat(2) { slash() }
                close()
            }
            val opens = mutableListOf<Double>()
            val cold = mutableListOf<Double>()
            repeat(runs) {
                opens += open()
                cold += slash()
                close()
            }
            val label = if (menu) "slashMenu" else "slashKeystroke"
            report("sessionOpen", opens)
            report("${label}Cold", cold)
            open()
            slash()
            report("${label}Warm", (1..runs).map { slash() })
            close()
        } finally {
            scope.cancel()
            daemons.close()
        }
    }

    private companion object {
        const val WARMUPS = 5
        const val RUNS = 10
        const val MESSAGES = 20
        const val SKILL_COUNT = 40
        const val TIMEOUT_MS = 10_000L
        const val READY = "Type your message…"
        const val LOADING = "Loading commands..."

        val TRANSCRIPT = (1..MESSAGES).joinToString(",", "[", "]") { n ->
            val role = if (n % 2 == 1) "user" else "assistant"
            """{"id":"m$n","role":"$role","content":[{"type":"text","text":"Message $n about the parser and the blank lines it skips."}]}"""
        }
        val COMMANDS = """{"commands":[{"name":"greet","description":"Say hi","argumentHint":"<name>"},{"name":"verify","description":"Verify"},""" +
            """{"name":"qa-test","description":"QA"},{"name":"demo","description":"Demo"}]}"""
        val SKILLS = (1..SKILL_COUNT).joinToString(",", "[", "]") { """{"name":"skill-$it","description":"Skill number $it"}""" }
    }
}
