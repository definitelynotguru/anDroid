package dev.parthd.android.chat

import dev.parthd.android.MachineId

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
 * Typing [TEXT], one character a frame, into a ready composer, timing each keystroke to an idle
 * frame. The text holds an `@` mention, so at the head the file list opens and searches as it goes.
 * Skipped unless `MENTION_BENCH` is set, so the gate does not pay for it. The same class runs at
 * trunk, which has no list. `MENTION_BENCH_WARMUPS` and `MENTION_BENCH_RUNS` set how many times the
 * text is typed, for a steady-state run.
 *
 * The v2 rule queues effects on a StandardTestDispatcher, so they run on the main thread. The legacy
 * rule's unconfined effects resume a collector on the thread that emits, so the mention search on
 * Dispatchers.Default wrote snapshot state off the main thread and crashed layout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class MentionsBenchmarkTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun typeFiftyCharactersWithAMention() {
        assumeTrue("MENTION_BENCH is not set", !System.getenv("MENTION_BENCH").isNullOrBlank())
        check(TEXT.length == 50)
        val warmups = System.getenv("MENTION_BENCH_WARMUPS")?.toIntOrNull() ?: WARMUPS
        val runs = System.getenv("MENTION_BENCH_RUNS")?.toIntOrNull() ?: RUNS
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mentions = context.resources.getIdentifier("mention_empty", "string", context.packageName) != 0
        val broker = ApprovalsBroker()
        val daemons = DaemonHarness(broker)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.list_files" to FILES, "daemon.search_files" to FILES))
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        compose.setContent { FactoryTheme { ChatScreen(chat, "Bench", onBack = {}) } }
        compose.waitUntil(TIMEOUT_MS) { chat.status.value == ChatStatus.Ready }

        fun typeAll(): List<Double> {
            val field = compose.onNode(hasSetTextAction())
            val frames = (1..TEXT.length).map { end ->
                val started = System.nanoTime()
                field.performTextReplacement(TEXT.take(end))
                compose.waitForIdle()
                (System.nanoTime() - started) / 1e6
            }
            field.performTextReplacement("")
            compose.waitForIdle()
            return frames
        }
        fun median(values: List<Double>) = values.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }

        try {
            repeat(warmups) { typeAll() }
            val frames = (1..runs).flatMap { typeAll() }
            // Untimed: at the head the list must open for the mention, or the run timed nothing extra.
            compose.onNode(hasSetTextAction()).performTextReplacement("Read @src/hel")
            val shown = mentions && runCatching {
                compose.waitUntil(TIMEOUT_MS) { compose.onAllNodes(hasText("src/hello.kt"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            }.isSuccess
            println(
                "BENCH typing mentions=$mentions chars=${TEXT.length} warmups=$warmups runs=$runs frames=${frames.size} " +
                    "median=%.3f ms p90=%.3f min=%.3f max=%.3f".format(median(frames), frames.sorted()[frames.size * 9 / 10], frames.min(), frames.max()) +
                    " searches=${daemon.calls.count { it.first == "daemon.search_files" }} listShown=$shown",
            )
            check(shown == mentions) { "listShown=$shown with mentions=$mentions" }
        } finally {
            chat.close()
            scope.cancel()
            daemons.close()
        }
    }

    private companion object {
        const val TEXT = "Read @src/hello.kt and then fix the parser bug now"
        const val WARMUPS = 5
        const val RUNS = 5
        const val TIMEOUT_MS = 10_000L
        val FILES = (1..20).joinToString(",", """{"files":["src/hello.kt",""", """],"totalFiles":21}""") { "\"src/file$it.kt\"" }
    }
}
