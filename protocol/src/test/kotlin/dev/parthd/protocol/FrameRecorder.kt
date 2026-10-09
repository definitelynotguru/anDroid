package dev.parthd.protocol

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Writes every frame the connection sends or receives to `frames/<scenario>.jsonl` when the test
 * JVM runs with `-Drecord=true`. The API key and any `token`/`apiKey` value become `<API_KEY>`.
 */
class FrameRecorder(
    private val scenario: String,
    private val secrets: List<String> = emptyList(),
) : (ConnectionTrace) -> Unit {
    private val recording = System.getProperty("record") == "true"
    private val startedAt = System.nanoTime()
    private val file = File(System.getProperty("fixtureDir", "build/frames"), "$scenario.jsonl")
    private val scrubPattern = Regex("\"(apiKey|token)\":\"[^\"]*\"")
    private var truncated = false

    private fun truncateOnce() {
        synchronized(this) {
            if (!truncated) {
                truncated = true
                file.delete()
            }
        }
    }

    override fun invoke(trace: ConnectionTrace) {
        if (!recording) return
        if (trace !is ConnectionTrace.Frame) return
        val direction = trace.direction
        val text = trace.text
        truncateOnce()
        var scrubbed = scrubPattern.replace(text) { "\"${it.groupValues[1]}\":\"<API_KEY>\"" }
        for (secret in secrets) {
            if (secret.isNotEmpty()) scrubbed = scrubbed.replace(secret, "<API_KEY>")
        }
        val line = buildJsonObject {
            put("dir", if (direction == FrameDirection.Up) "up" else "down")
            put("t", (System.nanoTime() - startedAt) / 1_000_000)
            put("m", scrubbed)
        }
        synchronized(this) {
            file.parentFile.mkdirs()
            file.appendText(line.toString() + "\n")
        }
    }
}
