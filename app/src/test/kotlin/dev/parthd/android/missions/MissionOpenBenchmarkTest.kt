package dev.parthd.android.missions

import dev.parthd.android.MachineId

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Opening a mission of [WORKERS] workers straight to its Workers tab, from nothing shown to the
 * rows composed. Skipped unless `MISSION_BENCH` is set, so the gate does not pay for it. Prints
 * the median of the timed opens; `MISSION_BENCH_WARMUPS` and `MISSION_BENCH_RUNS` override the
 * counts, because a few warmups leave the JIT mid-tier and a longer run shows the steady state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class MissionOpenBenchmarkTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun openAMissionToAFilledWorkersTab() {
        assumeTrue("MISSION_BENCH is not set", !System.getenv("MISSION_BENCH").isNullOrBlank())
        val warmups = System.getenv("MISSION_BENCH_WARMUPS")?.toIntOrNull() ?: WARMUPS
        val runs = System.getenv("MISSION_BENCH_RUNS")?.toIntOrNull() ?: RUNS
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controls = MissionControls(MachineId("box"), "o1", MutableStateFlow(emptyMap()), scope)
        var shown by mutableStateOf(false)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 900.dp)) {
                    if (shown) {
                        MissionContent(
                            orchestratorId = "o1",
                            title = "Checkout",
                            mission = MISSION,
                            listed = null,
                            status = ChatStatus.Ready,
                            nowMs = 0,
                            tab = MissionTab.Workers,
                            onTab = {},
                            waitOf = { null },
                            onBack = {},
                            onRetry = {},
                            onPause = {},
                            onResume = { true },
                            onOpenWorker = {},
                            chat = {},
                            controls = controls,
                        )
                    }
                }
            }
        }
        fun open(): Double {
            val started = System.nanoTime()
            compose.runOnUiThread { shown = true }
            compose.waitForIdle()
            val millis = (System.nanoTime() - started) / 1e6
            assertTrue(compose.onAllNodesWithText("Worker #1").fetchSemanticsNodes().isNotEmpty())
            compose.runOnUiThread { shown = false }
            compose.waitForIdle()
            return millis
        }
        try {
            repeat(warmups) { open() }
            val millis = (1..runs).map { open() }.sorted()
            val median = (millis[(runs - 1) / 2] + millis[runs / 2]) / 2
            println("BENCH missionOpen workers=$WORKERS warmups=$warmups runs=$runs median=%.3f ms min=%.3f max=%.3f".format(median, millis.first(), millis.last()))
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val WARMUPS = 5
        const val RUNS = 10
        const val WORKERS = 30
        const val T = "2025-06-01T10:00:00Z"

        // Every worker but the last has ended, alternately done and failed, as a long mission's tab reads.
        val MISSION: MissionSnapshot = run {
            val ids = (1..WORKERS).map { "w$it" }
            MissionSnapshot(
                MissionState.Running,
                title = NonBlankString("Checkout"),
                features = ids.map { MissionFeature("feature-$it", "Feature for $it", if (it == ids.last()) "in_progress" else "completed", milestone = NonBlankString("m1"), workerSessionIds = listOf(it)) },
                progressLog = ids.dropLast(1).mapIndexed { n, id ->
                    if (n % 2 == 0) {
                        MissionProgressEntry.WorkerCompleted(T, id, "feature-$id", successState = "success", exitCode = 0)
                    } else {
                        MissionProgressEntry.WorkerFailed(T, id, "s-$id", exitCode = 1, reason = NonBlankString("Killed by user"))
                    }
                },
                workerSessionIds = ids,
                workerStates = ids.associateWith { if (it == ids.last()) WorkerState(T) else WorkerState(T, completedAt = T, exitCode = 0) },
            )
        }
    }
}
