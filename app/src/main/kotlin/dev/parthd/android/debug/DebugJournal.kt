package dev.parthd.android.debug

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A JSON-lines journal in [directory]: two rotating files, [FIRST] and [SECOND], capped at
 * [maxFileBytes] each, so the worst case on disk is about twice that.
 *
 * [record] only formats, redacts, and offers to a bounded queue, so it never blocks and never
 * throws; a single writer thread drains the queue, batches appends, and flushes about every
 * 500 ms. A full queue drops the oldest entries and the writer says so with one line.
 */
class DebugJournal(
    private val directory: File,
    /** Stamped once as the first entry's data, so every journal opens with the device context. */
    private val header: () -> JsonObject,
    private val maxQueuedEntries: Int = 4096,
    private val maxFileBytes: Long = 1_000_000,
    private val clock: () -> Long = System::currentTimeMillis,
) : DebugLog, JournalFiles {
    private sealed interface JournalItem {
        class Entry(val line: String, val bytes: Int) : JournalItem

        /** Flush barrier: once the writer reaches it, everything queued earlier is on disk. */
        class Barrier(val done: CompletableDeferred<Unit>) : JournalItem
    }

    private val queue = ArrayBlockingQueue<JournalItem>(maxQueuedEntries)
    private val droppedEntries = AtomicLong()
    private val failedEntries = AtomicLong()

    // Barriers pushed out of a full queue. Everything queued ahead of one is already with the
    // writer or dropped, so the writer answers them once its current batch is down.
    private val evictedBarriers = ConcurrentLinkedQueue<JournalItem.Barrier>()

    private val secrets = CopyOnWriteArraySet<String>()

    // Guards everything about the open file, so a crashing thread can append beside the writer.
    private val fileLock = Any()
    private var out: BufferedWriter? = null
    private var currentBytes = 0L
    private var lastFlushNanos = 0L

    // The loop never returns, so it gets its own thread. On Dispatchers.IO every journal would hold
    // one of its 64 threads for good, and a JVM that builds many journals (Robolectric builds one
    // per test) starves everything else on IO.
    private val writer = thread(name = "debug-journal", isDaemon = true) { writeLoop() }

    init {
        directory.mkdirs()
        record(Category.App, "journal started", data = runCatching { header() }.getOrElse { JsonObject(emptyMap()) })
    }

    @Suppress("SilentBroadCatch")
    override fun record(category: Category, message: String, machine: String?, data: JsonObject?, error: Throwable?) {
        try {
            val line = buildJsonObject {
                put("at", clock())
                put("thread", Thread.currentThread().name)
                put("cat", category.name)
                machine?.let { put("machine", redact(it)) }
                put("msg", redact(message))
                data?.let { put("data", redactJson(it)) }
                error?.let { put("err", redact(renderError(it))) }
            }.toString()
            enqueue(JournalItem.Entry(line, line.toByteArray(Charsets.UTF_8).size + 1))
        } catch (t: Throwable) {
            // Logging must never take its caller down.
        }
    }

    override fun addSecret(secret: String) {
        // Shorter strings redact too aggressively (a 4-char token would shred ordinary prose).
        if (secret.length >= 8) secrets += secret
    }

    override suspend fun flush() {
        val barrier = JournalItem.Barrier(CompletableDeferred())
        enqueue(barrier)
        barrier.done.await()
    }

    override fun copyTo(into: File): List<File> = synchronized(fileLock) {
        runCatching { out?.flush() }
        listOf(File(directory, FIRST), File(directory, SECOND))
            .filter { it.exists() }
            .map { it.copyTo(File(into, it.name), overwrite = true) }
    }

    /**
     * Appends a crash entry to the current file right now, skipping the queue: when a process is
     * dying there is no writer thread left to rely on.
     */
    @Suppress("SilentBroadCatch")
    fun recordCrash(thread: Thread, error: Throwable) {
        try {
            val line = buildJsonObject {
                put("at", clock())
                put("thread", thread.name)
                put("cat", Category.Crash.name)
                put("msg", "uncaught exception")
                put("err", redact(renderError(error)))
            }.toString()
            synchronized(fileLock) {
                out?.flush()
                File(directory, SECOND).appendText(line + "\n")
            }
        } catch (t: Throwable) {
            // The process is dying; there is nothing useful left to do.
        }
    }

    private fun enqueue(item: JournalItem) {
        while (!queue.offer(item)) {
            when (val dropped = queue.poll()) {
                null -> continue // the writer drained between offer and poll; retry
                is JournalItem.Entry -> droppedEntries.incrementAndGet()
                is JournalItem.Barrier -> evictedBarriers += dropped
            }
        }
    }

    private fun writeLoop() {
        while (true) {
            val first = try {
                queue.poll(FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                continue
            }
            val batch = mutableListOf<JournalItem>()
            if (first != null) {
                batch += first
                while (true) {
                    batch += queue.poll() ?: break
                }
            }
            writeBatch(batch)
        }
    }

    /** Writes [batch]; an empty batch is an idle tick that only flushes. Never throws. */
    private fun writeBatch(batch: List<JournalItem>) {
        // Taken before writing: a barrier evicted later may wait on entries of the next batch.
        val evicted = generateSequence { evictedBarriers.poll() }.toList()
        val failure = try {
            synchronized(fileLock) {
                notice(droppedEntries) { "dropped $it entries under load" }
                notice(failedEntries) { "lost $it entries to a failed write" }
                for (item in batch) {
                    when (item) {
                        is JournalItem.Entry -> writeLine(item.line)
                        is JournalItem.Barrier -> {
                            (openWriter() ?: throw IOException("journal unavailable")).flush()
                            item.done.complete(Unit)
                        }
                    }
                }
                if (batch.isEmpty() || evicted.isNotEmpty() || System.nanoTime() - lastFlushNanos >= FLUSH_INTERVAL_NANOS) {
                    out?.flush()
                    lastFlushNanos = System.nanoTime()
                }
            }
            null
        } catch (t: Throwable) {
            // A failed writer drops its batch; the journal degrades, the app does not.
            failedEntries.addAndGet(batch.count { it is JournalItem.Entry }.toLong())
            synchronized(fileLock) {
                runCatching { out?.close() }
                out = null
            }
            t
        }
        val barriers = batch.filterIsInstance<JournalItem.Barrier>() + evicted
        for (barrier in barriers) {
            if (failure == null) barrier.done.complete(Unit) else barrier.done.completeExceptionally(IOException("journal write failed", failure))
        }
    }

    private inline fun notice(counter: AtomicLong, message: (Long) -> String) {
        val count = counter.getAndSet(0)
        if (count == 0L) return
        writeLine(
            buildJsonObject {
                put("at", clock())
                put("thread", "debug-journal")
                put("cat", Category.App.name)
                put("msg", message(count))
            }.toString(),
        )
    }

    /** Appends one line, rotating first when the current file has passed the cap. */
    private fun writeLine(line: String) {
        var writer = openWriter() ?: throw java.io.IOException("journal unavailable")
        if (currentBytes > maxFileBytes) {
            rotateLocked()
            writer = openWriter() ?: throw java.io.IOException("journal unavailable")
        }
        writer.write(line)
        writer.newLine()
        currentBytes += line.toByteArray(Charsets.UTF_8).size + 1
    }

    /** Opens the append writer for [SECOND], rotating first when a leftover file is over the cap. */
    private fun openWriter(): BufferedWriter? {
        out?.let { return it }
        return runCatching {
            directory.mkdirs()
            val second = File(directory, SECOND)
            if (second.length() > maxFileBytes) rotateLocked()
            currentBytes = second.length()
            lastFlushNanos = System.nanoTime()
            BufferedWriter(FileWriter(second, true)).also { out = it }
        }.getOrNull()
    }

    // Keeps exactly two files: the old SECOND becomes FIRST, and SECOND starts over.
    private fun rotateLocked() {
        runCatching { out?.close() }
        out = null
        File(directory, FIRST).delete()
        File(directory, SECOND).renameTo(File(directory, FIRST))
        currentBytes = 0
    }

    // Redaction runs before anything is queued, so a secret never reaches the writer or disk.

    override fun redact(text: String): String {
        var result = text
        for (secret in secrets) {
            if (secret in result) result = result.replace(secret, "***")
        }
        result = FACTORY_KEY.replace(result, "***")
        result = JWT.replace(result, "***")
        result = BEARER.replace(result, "Bearer ***")
        result = USERINFO.replace(result, "://***@")
        result = JSON_FIELD.replace(result) { if (isSensitiveKey(it.groupValues[1])) "\"${it.groupValues[1]}\":\"***\"" else it.value }
        result = PARAM.replace(result) { if (isSensitiveKey(it.groupValues[1])) "${it.groupValues[1]}=***" else it.value }
        return result
    }

    private fun redactJson(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { (key, value) ->
            // A structured value under a credential key never reaches disk, whatever its content.
            if (isSensitiveKey(key) && value is JsonPrimitive && value.isString) JsonPrimitive("***") else redactJson(value)
        })
        is JsonArray -> JsonArray(element.map(::redactJson))
        is JsonPrimitive -> if (element.isString) JsonPrimitive(redact(element.content)) else element
    }

    private fun renderError(error: Throwable): String {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString().trimEnd()
        return "${error.javaClass.name}: ${error.message}\n$trace"
    }

    companion object {
        private const val FIRST = "journal-1.jsonl"
        private const val SECOND = "journal-2.jsonl"
        private const val FLUSH_INTERVAL_MS = 500L
        private val FLUSH_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(FLUSH_INTERVAL_MS)

        private val FACTORY_KEY = Regex("fk-[A-Za-z0-9_-]{8,}")
        private val JWT = Regex("eyJ[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+){1,2}")
        private val BEARER = Regex("Bearer [A-Za-z0-9_\\-.=+/]+")
        private val USERINFO = Regex("://[^/\\s:@]+:[^/\\s@]+@")

        // The closing quote is optional: a decoder error often cuts the body preview mid-value.
        private val JSON_FIELD = Regex("\"([A-Za-z0-9_-]+)\"\\s*:\\s*\"[^\"\\n]*\"?")

        /** `key=value` in query strings and form bodies. */
        private val PARAM = Regex("([A-Za-z0-9_-]+)=([^&\\s\"',;]+)")

        private val SENSITIVE_KEYS = setOf("authorization", "devicecode", "password", "secret")
        private val SENSITIVE_SUFFIXES = listOf("token", "apikey", "secret", "password")

        /** Matches `refresh_token`, `refreshToken`, and `refresh-token` alike. */
        private fun isSensitiveKey(key: String): Boolean {
            val normalized = key.lowercase().replace("_", "").replace("-", "")
            return normalized in SENSITIVE_KEYS || SENSITIVE_SUFFIXES.any(normalized::endsWith)
        }

        /** The app's journal, under `filesDir/debug`, headed with the app and device facts. */
        fun app(context: Context): DebugJournal = DebugJournal(
            directory = File(context.filesDir, "debug"),
            header = { deviceHeader(context) },
        )

        private fun deviceHeader(context: Context): JsonObject {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val startedAt = System.currentTimeMillis() - SystemClock.uptimeMillis() + Process.getStartUptimeMillis()
            return buildJsonObject {
                put("versionName", info.versionName ?: "unknown")
                put("versionCode", PackageInfoCompat.getLongVersionCode(info))
                put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("sdk", Build.VERSION.SDK_INT)
                put("release", Build.VERSION.RELEASE)
                put("locale", Locale.getDefault().toString())
                put("timezone", TimeZone.getDefault().id)
                put("processStartedAtMillis", startedAt)
            }
        }
    }
}
