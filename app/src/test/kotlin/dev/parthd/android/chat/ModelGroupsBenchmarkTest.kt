package dev.parthd.android.chat

import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.ListModelsResult
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * `groupModels` over a recorded `daemon.list_models` answer, the file `MODELS_BENCH` names. Skipped
 * unless it is set, so the gate does not pay for it. One call takes microseconds, so each timed run
 * is [BATCH] calls and prints the time per call. Prints the median of 20 runs after 5 warmups;
 * `MODELS_BENCH_WARMUPS` and `MODELS_BENCH_RUNS` override those counts for a steady-state run.
 */
class ModelGroupsBenchmarkTest {
    @Test
    fun groupModelsOverTheLiveList() {
        val path = System.getenv("MODELS_BENCH")
        assumeTrue("MODELS_BENCH is not set", !path.isNullOrBlank())
        val warmups = System.getenv("MODELS_BENCH_WARMUPS")?.toIntOrNull() ?: WARMUPS
        val runs = System.getenv("MODELS_BENCH_RUNS")?.toIntOrNull() ?: RUNS
        val models = FrameCodec.json.decodeFromString(ListModelsResult.serializer(), File(path).readText()).models.filterNot { it.disabled }
        fun batch() = repeat(BATCH) { assertEquals(models.size, groupModels(models).all.size) }
        repeat(warmups) { batch() }
        val micros = (1..runs).map {
            val started = System.nanoTime()
            batch()
            (System.nanoTime() - started) / 1e3 / BATCH
        }.sorted()
        val median = (micros[(runs - 1) / 2] + micros[runs / 2]) / 2
        println("BENCH groupModels models=${models.size} warmups=$warmups runs=$runs batch=$BATCH median=%.3f us min=%.3f max=%.3f".format(median, micros.first(), micros.last()))
    }

    private companion object {
        const val WARMUPS = 5
        const val RUNS = 20
        const val BATCH = 100
    }
}
