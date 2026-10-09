package dev.parthd.android.debug

import android.net.Uri
import dev.parthd.android.debug.export.HeaderFacts
import dev.parthd.android.debug.export.LogExporter
import dev.parthd.android.debug.export.Probes
import dev.parthd.android.debug.export.PublishedExport
import dev.parthd.android.debug.export.TlsInfo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.zip.ZipInputStream

/**
 * The whole pipeline as the user runs it: entries recorded through every sink shape the app
 * uses, flushed, exported, unzipped, and searched for the secrets the session held.
 */
@RunWith(RobolectricTestRunner::class)
class DebugExportEndToEndTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val apiKey = "fk-e2e9d0c1b8a74655a9f2e3d4c5b6a798"
    private val accessToken = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyXzEiLCJvcmdfaWQiOiJvcmdfMSJ9.c2lnbmF0dXJl"
    private val refreshToken = "rt-4c650e5b7b6f4b09a1d2e3f405060708"

    @Test
    fun theExportedZipHasTheFullPictureAndNoSecrets() = runBlocking {
        val journal = DebugJournal(temp.newFolder("journal"), header = { buildJsonObject { put("device", "test") } })
        journal.addSecret(apiKey)
        journal.addSecret(accessToken)
        journal.addSecret(refreshToken)

        journal.record(Category.App, "process started")
        journal.record(
            Category.Frame,
            """{"jsonrpc":"2.0","id":"1","method":"daemon.authenticate","params":{"apiKey":"$apiKey","token":"$accessToken"}}""",
            machine = "cachyos",
            data = buildJsonObject { put("dir", "up") },
        )
        journal.record(Category.Connection, "Connect : Idle -> Connecting(retries=0) ; effects: OpenSocket", machine = "cachyos")
        journal.record(Category.Http, "callStart GET https://api.factory.ai/api/v0/computers (Authorization: Bearer $accessToken)")
        journal.record(
            Category.Machines,
            "open",
            machine = "cachyos",
            data = buildJsonObject { put("endpoint", "relay wss://relay.factory.ai/relay/cachyos") },
        )
        journal.record(Category.Auth, "token refreshed", data = buildJsonObject { put("refreshToken", refreshToken) })
        journal.record(Category.Crash, "uncaught exception", error = RuntimeException("daemon rejected $refreshToken"))

        val published = temp.newFolder("published")
        var sinkCalls = 0
        val exporter = LogExporter(
            debug = journal,
            journal = journal,
            sections = listOf(
                "auth" to SnapshotSection { buildJsonObject { put("state", "SignedIn"); put("kind", "workos") } },
                "machines" to SnapshotSection { buildJsonObject { put("count", 1) } },
            ),
            probeTargets = { listOf(ProbeTarget("api", "https://api.factory.ai")) },
            sink = { zip ->
                sinkCalls++
                zip.copyTo(published.resolve("export.zip"))
                PublishedExport("anDroid-debug-test.zip", Uri.parse("content://media/downloads/1"))
            },
            cacheDir = temp.newFolder("cache"),
            facts = HeaderFacts("dev.parthd.android", "0.1.0", 1, "Google", "Pixel 9", 35, "16"),
            probes = Probes(
                resolve = { listOf("104.26.1.1") },
                tcpConnect = { _, _, _ -> },
                tlsHandshake = { _, _, _ -> TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256") },
            ),
        )

        exporter.export()

        assertEquals(1, sinkCalls)
        val entries = mutableMapOf<String, String>()
        ZipInputStream(published.resolve("export.zip").inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertEquals(setOf("header.txt", "journal.jsonl", "snapshot.json", "probes.json"), entries.keys)

        val everything = entries.values.joinToString("\n")
        for (secret in listOf(apiKey, accessToken, refreshToken)) {
            assertTrue("secret leaked into ${entries.filter { it.value.contains(secret) }.keys}", !everything.contains(secret))
        }
        assertTrue(everything.contains("***"))

        val journalText = entries.getValue("journal.jsonl")
        for (cat in listOf("App", "Frame", "Connection", "Http", "Machines", "Auth", "Crash")) {
            assertTrue("missing category $cat", journalText.contains("\"cat\":\"$cat\""))
        }
        assertTrue(journalText.contains("\"machine\":\"cachyos\""))
        assertTrue(journalText.contains("Connect : Idle -> Connecting"))
        assertTrue(entries.getValue("header.txt").contains("Pixel 9"))
        assertTrue(entries.getValue("snapshot.json").contains("\"auth\""))
        assertTrue(entries.getValue("probes.json").contains("104.26.1.1"))
        assertTrue(entries.getValue("probes.json").contains("TLSv1.3"))
    }
}
