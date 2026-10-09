package dev.parthd.android.debug.export

import android.net.Uri
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.debug.JournalFiles
import dev.parthd.android.debug.ProbeTarget
import dev.parthd.android.debug.SnapshotSection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedOutputStream
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Where one export run stands. */
sealed interface ExportState {
    data object Idle : ExportState

    data object Running : ExportState

    data class Done(val displayName: String, val contentUri: Uri) : ExportState

    data class Failed(val message: String) : ExportState
}

/** App and device facts for header.txt, gathered where Build and PackageManager are reachable. */
data class HeaderFacts(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val manufacturer: String,
    val model: String,
    val sdkInt: Int,
    val release: String,
)

/**
 * Gathers the debug zip and hands it to [sink]. Everything except the journal copy and the
 * publish is fault-tolerant: a broken snapshot section or probe is recorded in the zip, it does
 * not fail the export.
 */
class LogExporter(
    private val debug: DebugLog,
    private val journal: JournalFiles,
    private val sections: List<Pair<String, SnapshotSection>>,
    private val probeTargets: () -> List<ProbeTarget>,
    private val sink: DownloadSink,
    private val cacheDir: File,
    private val facts: HeaderFacts,
    private val probes: Probes = Probes(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { prettyPrint = true }

    private val _state = MutableStateFlow<ExportState>(ExportState.Idle)
    val state: StateFlow<ExportState> = _state.asStateFlow()

    private val running = Mutex()

    /** Runs one export. A call while another export is running is a no-op. */
    suspend fun export() {
        if (!running.tryLock()) return
        _state.value = ExportState.Running
        try {
            debug.record(Category.Export, "Log export started")
            try {
                // A failed flush still leaves everything written before it, which is worth exporting.
                val flushOutcome = try {
                    journal.flush()
                    "ok"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "failed (${e.message ?: e.javaClass.simpleName})"
                }
                val zip = buildZip(flushOutcome)
                try {
                    val published = sink.publish(zip)
                    _state.value = ExportState.Done(published.displayName, published.uri)
                    debug.record(Category.Export, "Log export saved to ${published.displayName}")
                } finally {
                    zip.delete()
                }
            } catch (e: CancellationException) {
                _state.value = ExportState.Idle
                throw e
            } catch (e: Exception) {
                debug.record(Category.Export, "Log export failed", error = e)
                _state.value = ExportState.Failed(e.message ?: e.javaClass.simpleName)
            }
        } finally {
            running.unlock()
        }
    }

    /** Clears a Done or Failed row. Starting a new export also replaces it, via Running. */
    fun dismiss() = _state.update { if (it is ExportState.Running) it else ExportState.Idle }

    private suspend fun buildZip(flushOutcome: String): File {
        val copies = File(cacheDir, "export-journal").apply { deleteRecursively(); mkdirs() }
        val out = File.createTempFile("andDroid-export", ".zip", cacheDir)
        try {
            val files = journal.copyTo(copies)
            val entryCount = files.sumOf { file -> file.useLines { it.count() } }
            ZipOutputStream(BufferedOutputStream(out.outputStream())).use { zip ->
                zip.putNextEntry(ZipEntry("header.txt"))
                zip.write(header(entryCount, flushOutcome).toByteArray(Charsets.UTF_8))
                zip.closeEntry()

                zip.putNextEntry(ZipEntry("journal.jsonl"))
                for (file in files) {
                    file.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            zip.write(line.toByteArray(Charsets.UTF_8))
                            zip.write('\n'.code)
                        }
                    }
                }
                zip.closeEntry()

                // These skip the journal, so they get its redaction here instead.
                zip.putNextEntry(ZipEntry("snapshot.json"))
                zip.write(debug.redact(json.encodeToString(snapshot())).toByteArray(Charsets.UTF_8))
                zip.closeEntry()

                zip.putNextEntry(ZipEntry("probes.json"))
                zip.write(debug.redact(json.encodeToString(probes.probeAll(probeTargets()))).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        } catch (e: Exception) {
            out.delete()
            throw e
        } finally {
            copies.deleteRecursively()
        }
        return out
    }

    private fun header(journalEntries: Int, flushOutcome: String): String = buildString {
        appendLine("anDroid debug log export")
        appendLine("app: ${facts.packageName} ${facts.versionName} (${facts.versionCode})")
        appendLine("device: ${facts.manufacturer} ${facts.model}")
        appendLine("android: ${facts.release} (SDK ${facts.sdkInt})")
        appendLine("locale: ${Locale.getDefault()}")
        appendLine("timezone: ${TimeZone.getDefault().id}")
        appendLine("exported: ${Instant.ofEpochMilli(clock())}")
        appendLine("journal entries: $journalEntries")
        appendLine("journal flush: $flushOutcome")
    }

    private suspend fun snapshot() = buildJsonObject {
        for ((name, section) in sections) {
            put(
                name,
                try {
                    section.snapshot()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
                },
            )
        }
    }
}
