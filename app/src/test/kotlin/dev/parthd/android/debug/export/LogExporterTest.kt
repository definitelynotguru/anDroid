package dev.parthd.android.debug.export

import android.app.Application
import android.net.Uri
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.debug.JournalFiles
import dev.parthd.android.debug.ProbeTarget
import dev.parthd.android.debug.RecordingDebugLog
import dev.parthd.android.debug.SnapshotSection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LogExporterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val facts = HeaderFacts("dev.parthd.android", "0.1.0", 1, "Google", "Pixel 7", 34, "14")

    private class FakeJournal(
        private val journalFiles: List<File>,
        private val onFlush: suspend () -> Unit = {},
    ) : JournalFiles {
        var flushes = 0

        override suspend fun flush() {
            flushes++
            onFlush()
        }

        override fun copyTo(into: File) = journalFiles.map { it.copyTo(File(into, it.name)) }
    }

    private class CapturingSink(private val uri: Uri = Uri.parse("content://downloads/1")) : DownloadSink {
        var zipBytes: ByteArray? = null
        var publishes = 0

        override suspend fun publish(zip: File): PublishedExport {
            publishes++
            zipBytes = zip.readBytes()
            return PublishedExport("anDroid-debug-test.zip", uri)
        }
    }

    private fun exporter(
        journal: JournalFiles,
        sink: DownloadSink,
        sections: List<Pair<String, SnapshotSection>> = listOf("app" to SnapshotSection { buildJsonObject { put("loaded", true) } }),
        probeTargets: () -> List<ProbeTarget> = { listOf(ProbeTarget("relay", "wss://relay.example/socket")) },
        probes: Probes = Probes(
            resolve = { listOf("203.0.113.7") },
            tcpConnect = { _, _, _ -> },
            tlsHandshake = { _, _, _ -> TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256") },
            // Unconfined keeps the fake steps on the test scheduler; a real dispatcher would race
            // runTest's virtual-time timeouts.
            dispatcher = Dispatchers.Unconfined,
        ),
        debug: DebugLog = DebugLog.None,
    ) = LogExporter(
        debug = debug,
        journal = journal,
        sections = sections,
        probeTargets = probeTargets,
        sink = sink,
        cacheDir = tmp.root,
        facts = facts,
        probes = probes,
        clock = { 1_700_000_000_000L },
    )

    private fun unzip(bytes: ByteArray): Map<String, String> {
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        return entries
    }

    @Test
    fun exportZipsHeaderJournalSnapshotAndProbes() = runTest {
        val first = tmp.newFile("journal-1.jsonl").apply { writeText("{\"a\":1}\n{\"a\":2}\n") }
        // No trailing newline: the copy must still terminate the line.
        val second = tmp.newFile("journal-2.jsonl").apply { writeText("{\"a\":3}") }
        val journal = FakeJournal(listOf(first, second))
        val sink = CapturingSink()
        val exporter = exporter(journal, sink)

        exporter.export()

        assertEquals(1, journal.flushes)
        val done = exporter.state.value as ExportState.Done
        assertEquals("anDroid-debug-test.zip", done.displayName)

        val entries = unzip(sink.zipBytes!!)
        assertEquals(setOf("header.txt", "journal.jsonl", "snapshot.json", "probes.json"), entries.keys)

        val header = entries.getValue("header.txt")
        assertTrue(header, header.contains("app: dev.parthd.android 0.1.0 (1)"))
        assertTrue(header, header.contains("device: Google Pixel 7"))
        assertTrue(header, header.contains("android: 14 (SDK 34)"))
        assertTrue(header, header.contains("journal entries: 3"))

        assertEquals("{\"a\":1}\n{\"a\":2}\n{\"a\":3}\n", entries.getValue("journal.jsonl"))

        val snapshot = Json.parseToJsonElement(entries.getValue("snapshot.json")).jsonObject
        assertTrue(snapshot.getValue("app").jsonObject.getValue("loaded").jsonPrimitive.boolean)

        val probes = Json.parseToJsonElement(entries.getValue("probes.json")).jsonArray.single().jsonObject
        assertEquals("relay", probes.getValue("label").jsonPrimitive.content)
        assertEquals("wss://relay.example/socket", probes.getValue("url").jsonPrimitive.content)
        assertEquals("203.0.113.7", probes.getValue("dns").jsonArray.single().jsonPrimitive.content)
        assertEquals(true, probes.getValue("tcpOk").jsonPrimitive.boolean)
        assertEquals("TLSv1.3", probes.getValue("tlsProtocol").jsonPrimitive.content)
    }

    @Test
    fun aThrowingSectionBecomesAnErrorEntryAndTheExportStillSucceeds() = runTest {
        val journal = FakeJournal(listOf(tmp.newFile("journal.jsonl").apply { writeText("{\"a\":1}\n") }))
        val sink = CapturingSink()
        val exporter = exporter(
            journal,
            sink,
            sections = listOf(
                "ok" to SnapshotSection { buildJsonObject { put("answer", 42) } },
                "bad" to SnapshotSection { throw IOException("boom") },
            ),
        )

        exporter.export()

        assertTrue(exporter.state.value is ExportState.Done)
        val snapshot = Json.parseToJsonElement(unzip(sink.zipBytes!!).getValue("snapshot.json")).jsonObject
        assertEquals(42, snapshot.getValue("ok").jsonObject.getValue("answer").jsonPrimitive.int)
        assertEquals("boom", snapshot.getValue("bad").jsonObject.getValue("error").jsonPrimitive.content)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aSecondExportWhileRunningIsIgnored() = runTest {
        val gate = CompletableDeferred<Unit>()
        val journal = FakeJournal(listOf(tmp.newFile("journal.jsonl").apply { writeText("{}\n") }))
        var publishes = 0
        val sink = DownloadSink {
            gate.await()
            publishes++
            PublishedExport("x.zip", Uri.parse("content://downloads/1"))
        }
        val exporter = exporter(journal, sink)
        val seen = mutableListOf<ExportState>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { exporter.state.collect(seen::add) }

        val first = async { exporter.export() }
        runCurrent()
        assertEquals(ExportState.Running, exporter.state.value)

        exporter.export()
        assertEquals(0, publishes)

        gate.complete(Unit)
        first.await()
        collector.cancel()

        assertEquals(1, publishes)
        assertEquals(1, journal.flushes)
        assertEquals(
            listOf(ExportState.Idle, ExportState.Running, ExportState.Done("x.zip", Uri.parse("content://downloads/1"))),
            seen,
        )
    }

    @Test
    fun aSinkFailureFailsTheExport() = runTest {
        val journal = FakeJournal(listOf(tmp.newFile("journal.jsonl").apply { writeText("{}\n") }))
        val exporter = exporter(journal, DownloadSink { throw IOException("disk full") })

        exporter.export()

        assertEquals(ExportState.Failed("disk full"), exporter.state.value)
    }

    @Test
    fun dismissClearsDoneAndFailedButNotRunning() = runTest {
        val journal = FakeJournal(listOf(tmp.newFile("journal.jsonl").apply { writeText("{}\n") }))
        val exporter = exporter(journal, CapturingSink())

        exporter.export()
        assertTrue(exporter.state.value is ExportState.Done)
        exporter.dismiss()
        assertEquals(ExportState.Idle, exporter.state.value)

        val failing = exporter(journal, DownloadSink { throw IOException("nope") })
        failing.export()
        assertTrue(failing.state.value is ExportState.Failed)
        failing.dismiss()
        assertEquals(ExportState.Idle, failing.state.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aCancelledExportReturnsToIdleAndCanRunAgain() = runTest {
        var hang = true
        val journal = FakeJournal(listOf(tmp.newFile("journal.jsonl").apply { writeText("{}\n") }), onFlush = { if (hang) awaitCancellation() })
        val exporter = exporter(journal, CapturingSink())

        val job = launch { exporter.export() }
        runCurrent()
        assertEquals(ExportState.Running, exporter.state.value)
        job.cancelAndJoin()
        assertEquals(ExportState.Idle, exporter.state.value)

        hang = false
        exporter.export()
        assertTrue(exporter.state.value is ExportState.Done)
    }

    @Test
    fun aJournalFlushFailureStillExportsWhatIsOnDisk() = runTest {
        val journal = FakeJournal(
            listOf(tmp.newFile("journal.jsonl").apply { writeText("{\"a\":1}\n") }),
            onFlush = { throw IOException("journal unavailable") },
        )
        val sink = CapturingSink()
        val exporter = exporter(journal, sink)

        exporter.export()

        assertTrue(exporter.state.value is ExportState.Done)
        val entries = unzip(sink.zipBytes!!)
        assertTrue(entries.getValue("header.txt"), entries.getValue("header.txt").contains("journal flush: failed (journal unavailable)"))
        assertEquals("{\"a\":1}\n", entries.getValue("journal.jsonl"))
    }

    @Test
    fun snapshotAndProbesAreRedactedBeforeTheyReachTheZip() = runTest {
        val debug = RecordingDebugLog().apply { addSecret("synthetic-secret-1") }
        val journal = FakeJournal(listOf(tmp.newFile("journal.jsonl").apply { writeText("{}\n") }))
        val sink = CapturingSink()
        val exporter = exporter(
            journal,
            sink,
            sections = listOf("prefs" to SnapshotSection { buildJsonObject { put("direct", "ws://h:1/?k=synthetic-secret-1") } }),
            probeTargets = { listOf(ProbeTarget("direct", "ws://h:1?k=synthetic-secret-1")) },
            debug = debug,
        )

        exporter.export()

        val entries = unzip(sink.zipBytes!!)
        assertTrue(entries.getValue("snapshot.json").contains("ws://h:1/?k=***"))
        assertTrue(entries.getValue("probes.json").contains("ws://h:1?k=***"))
        assertTrue(entries.values.none { it.contains("synthetic-secret-1") })
    }
}
