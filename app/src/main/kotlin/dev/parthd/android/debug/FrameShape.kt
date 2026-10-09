package dev.parthd.android.debug

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * What the journal keeps of a wire frame: its kind, id, method, session, notification type, error,
 * and size. Params and results carry prompts, transcripts, file contents, and tokens that pattern
 * redaction cannot all recognize, so they never reach the journal.
 */
fun frameShape(text: String): String {
    val frame = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        ?: return buildJsonObject {
            put("unparsed", true)
            put("bytes", text.length)
        }.toString()
    val params = frame["params"] as? JsonObject
    val error = frame["error"] as? JsonObject
    return buildJsonObject {
        frame.text("type")?.let { put("type", it) }
        frame.text("id")?.let { put("id", it) }
        frame.text("method")?.let { put("method", it) }
        params?.text("sessionId")?.let { put("sessionId", it) }
        (params?.get("notification") as? JsonObject)?.text("type")?.let { put("notification", it) }
        if (error != null) {
            put("error", buildJsonObject {
                error["code"]?.let { put("code", it) }
                error.text("message")?.let { put("message", it) }
            })
        }
        put("bytes", text.length)
    }.toString()
}
