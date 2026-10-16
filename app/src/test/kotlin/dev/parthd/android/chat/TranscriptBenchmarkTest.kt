package dev.parthd.android.chat

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * `transcriptOf` over 2,000 messages where every user message carries two reminders. Skipped unless
 * `TRANSCRIPT_BENCH` is set, so the gate does not pay for it. Prints the median of 20 timed runs.
 */
class TranscriptBenchmarkTest {
    @Test
    fun transcriptOfTwoThousandMessages() {
        assumeTrue("TRANSCRIPT_BENCH is not set", !System.getenv("TRANSCRIPT_BENCH").isNullOrBlank())
        val messages = session(MESSAGES)
        repeat(WARMUPS) { transcriptOf(messages) }
        val millis = (1..RUNS).map {
            val started = System.nanoTime()
            val items = transcriptOf(messages)
            ((System.nanoTime() - started) / 1e6).also { assertEquals(MESSAGES, items.size) }
        }.sorted()
        val median = (millis[RUNS / 2 - 1] + millis[RUNS / 2]) / 2
        println("BENCH transcriptOf messages=$MESSAGES runs=$RUNS median=%.3f ms min=%.3f max=%.3f".format(median, millis.first(), millis.last()))
    }

    private fun session(count: Int): List<JsonObject> = (0 until count).map { n ->
        if (n % 2 == 0) {
            buildJsonObject {
                put("id", "u$n")
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "text")
                        put("text", "<system-reminder>\nUser system info (linux)\n\n% pwd\n/work/app\n% git status --short --branch\n## main...origin/main\n</system-reminder>")
                    }
                    addJsonObject {
                        put("type", "text")
                        put("text", "Fix item $n and explain what changed.<system-reminder>Current date: 2026-10-16.</system-reminder>")
                    }
                }
            }
        } else {
            buildJsonObject {
                put("id", "a$n")
                put("role", "assistant")
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "text")
                        put("text", "Item $n is fixed. The parser now skips blank lines before it reads a header.")
                    }
                }
            }
        }
    }

    private companion object {
        const val MESSAGES = 2_000
        const val WARMUPS = 5
        const val RUNS = 20
    }
}
