package dev.parthd.android.debug

import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CopyOnWriteArrayList

/** A [DebugLog] that keeps everything, for instrumentation tests. */
class RecordingDebugLog : DebugLog {
    data class Entry(
        val category: Category,
        val message: String,
        val machine: String?,
        val data: JsonObject?,
        val error: Throwable?,
    )

    val entries = CopyOnWriteArrayList<Entry>()
    val secrets = CopyOnWriteArrayList<String>()

    override fun record(category: Category, message: String, machine: String?, data: JsonObject?, error: Throwable?) {
        entries += Entry(category, message, machine, data, error)
    }

    override fun addSecret(secret: String) {
        secrets += secret
    }

    override fun redact(text: String): String = secrets.fold(text) { acc, secret -> acc.replace(secret, "***") }

    fun messages(category: Category? = null): List<String> =
        entries.filter { category == null || it.category == category }.map { it.message }
}
