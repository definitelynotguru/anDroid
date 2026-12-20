package dev.parthd.android.chat

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Counts the full `get_git_diff` calls that settled turns send while the activity is stopped with
 * Changes selected, and times each settle until its diff call. Skipped unless `DIFFS_BENCH` is set,
 * so the gate does not pay for it. `DIFFS_BENCH_WARMUPS` and `DIFFS_BENCH_RUNS` set the turn counts.
 */
@RunWith(RobolectricTestRunner::class)
class BackgroundDiffsBenchmarkTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun settledTurnsInTheBackground() {
        assumeTrue("DIFFS_BENCH is not set", !System.getenv("DIFFS_BENCH").isNullOrBlank())
        val warmups = System.getenv("DIFFS_BENCH_WARMUPS")?.toIntOrNull() ?: WARMUPS
        val runs = System.getenv("DIFFS_BENCH_RUNS")?.toIntOrNull() ?: RUNS
        val daemon = ScriptedDaemon("[]", gitDiff = DIFF)
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        awaitDiffs(daemon, 1)
        compose.setContent { FactoryTheme { ChatScreen(chat, "Title", onBack = {}) } }
        compose.showPanel("Changes")
        awaitDiffs(daemon, 2)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)

        repeat(warmups) { settle(daemon, chat) }
        val counted = diffCalls(daemon).size
        val millis = (1..runs).map { settle(daemon, chat) }.sorted()
        val background = diffCalls(daemon).drop(counted)
        val full = background.count { it.second["statsOnly"]?.jsonPrimitive?.content != "true" }
        val median = (millis[(runs - 1) / 2] + millis[runs / 2]) / 2
        println(
            "BENCH backgroundDiffs warmups=$warmups runs=$runs full=$full statsOnly=${background.size - full} " +
                "median=%.3f ms min=%.3f max=%.3f".format(median, millis.first(), millis.last()),
        )
        chat.close()
    }

    /** One turn that starts and settles, timed from the settle until its diff call reaches the daemon. */
    private fun settle(daemon: ScriptedDaemon, chat: ChatController): Double = runBlocking {
        val before = diffCalls(daemon).size
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        val started = System.nanoTime()
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        awaitDiffs(daemon, before + 1)
        (System.nanoTime() - started) / 1e6
    }

    private fun diffCalls(daemon: ScriptedDaemon) = daemon.calls.filter { it.first == "daemon.get_git_diff" }

    private fun awaitDiffs(daemon: ScriptedDaemon, count: Int) {
        compose.waitForIdle()
        val deadline = System.nanoTime() + 5_000_000_000
        while (diffCalls(daemon).size < count) {
            check(System.nanoTime() < deadline) { "expected $count get_git_diff calls, got ${diffCalls(daemon).size}" }
            Thread.sleep(1)
        }
    }

    private companion object {
        const val DIFF = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main"}}"""
        const val WARMUPS = 5
        const val RUNS = 20
    }
}
