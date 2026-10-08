package dev.parthd.android.debug

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

/** What part of the app an entry comes from. The export groups and filters on it. */
enum class Category { App, Lifecycle, Network, Auth, Http, Machines, Connection, Frame, Crash, Export }

/**
 * Where diagnostics go. [record] must never block or throw: callers include OkHttp threads and
 * code that holds a connection lock. Implementations redact secrets before anything is stored.
 */
interface DebugLog {
    fun record(
        category: Category,
        message: String,
        machine: String? = null,
        data: JsonObject? = null,
        error: Throwable? = null,
    )

    /** Remembers [secret] so no stored entry ever contains it. Call with every token and key the app holds. */
    fun addSecret(secret: String)

    object None : DebugLog {
        override fun record(category: Category, message: String, machine: String?, data: JsonObject?, error: Throwable?) = Unit

        override fun addSecret(secret: String) = Unit
    }
}

/** The journal on disk, which the export copies. */
interface JournalFiles {
    /** Returns once every entry recorded before the call is written. */
    suspend fun flush()

    /** Journal files, oldest first. Each line is one JSON-encoded entry. */
    fun files(): List<File>
}

/** One named part of the snapshot taken when the user exports. Its output is already redacted. */
fun interface SnapshotSection {
    suspend fun snapshot(): JsonElement
}

/** An address the export probes for DNS, TCP, and TLS reachability. [url] is redacted-safe: no tokens. */
data class ProbeTarget(val label: String, val url: String)
