package dev.parthd.android.debug

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class DebugJournalTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun journal(
        maxQueuedEntries: Int = 4096,
        maxFileBytes: Long = 1_000_000,
        directory: File = tmp.newFolder(),
        clock: () -> Long = System::currentTimeMillis,
    ) = DebugJournal(
        directory = directory,
        header = { buildJsonObject { put("versionName", "test") } },
        maxQueuedEntries = maxQueuedEntries,
        maxFileBytes = maxFileBytes,
        clock = clock,
    )

    private fun DebugJournal.contents(): String {
        val files = copyTo(tmp.newFolder())
        assertTrue("journal files exist", files.isNotEmpty())
        return files.joinToString("") { it.readText() }
    }

    @Test
    fun theFirstEntryIsTheHeader() = runBlocking {
        val journal = journal()
        journal.flush()
        val first = journal.contents().lineSequence().first()
        assertTrue(first.contains("\"cat\":\"App\""))
        assertTrue(first.contains("\"msg\":\"journal started\""))
        assertTrue(first.contains("\"versionName\":\"test\""))
    }

    @Test
    fun aRegisteredSecretIsRedactedInMessageDataErrorAndMachine() = runBlocking {
        val journal = journal()
        journal.addSecret("sk-live-abcdef123")
        journal.record(
            Category.Auth,
            message = "token is sk-live-abcdef123 ok",
            machine = "host-sk-live-abcdef123",
            data = buildJsonObject {
                put("nested", buildJsonObject { put("value", "sk-live-abcdef123") })
            },
            error = IllegalStateException("bad sk-live-abcdef123"),
        )
        journal.flush()
        val content = journal.contents()
        assertFalse(content.contains("sk-live-abcdef123"))
        assertTrue(content.contains("***"))
    }

    @Test
    fun shortSecretsAreIgnored() = runBlocking {
        val journal = journal()
        journal.addSecret("short")
        journal.record(Category.App, "a short message")
        journal.flush()
        assertTrue(journal.contents().contains("a short message"))
    }

    @Test
    fun factoryKeysJwtsAndBearerTokensAreRedacted() = runBlocking {
        val journal = journal()
        journal.record(
            Category.Http,
            "key fk-Ab3dEf5gH7jK jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.dGVzdA header Bearer abcdef123456",
        )
        journal.flush()
        val content = journal.contents()
        assertFalse(content.contains("fk-Ab3dEf5gH7jK"))
        assertFalse(content.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(content.contains("abcdef123456"))
        assertTrue(content.contains("Bearer ***"))
    }

    @Test
    fun jsonKeyValuesAreRedactedButOtherTextSurvives() = runBlocking {
        val journal = journal()
        journal.record(
            Category.Frame,
            """{"apiKey":"plainsecretvalue","other":"visible"}""",
            data = buildJsonObject {
                put("token", "plainsecretvalue")
                put("keep", "visible")
            },
        )
        journal.flush()
        val content = journal.contents()
        assertFalse(content.contains("plainsecretvalue"))
        assertTrue(content.contains("visible"))
    }

    @Test
    fun rotationKeepsExactlyTwoFilesOldestFirst() = runBlocking {
        val journal = journal(maxFileBytes = 500)
        repeat(60) { journal.record(Category.Machines, "entry number $it with some padding to fill the file") }
        journal.flush()
        val files = journal.copyTo(tmp.newFolder())
        assertEquals(listOf("journal-1.jsonl", "journal-2.jsonl"), files.map { it.name })
        assertTrue(files[0].length() > 0)
        assertTrue(files[1].length() > 0)
        // The cap is checked per batch, so a file may overshoot by one batch, never by much.
        assertTrue(files[1].length() < 1_000)
        assertTrue(journal.contents().contains("entry number 59"))
    }

    @Test
    fun flushMakesEveryEarlierEntryVisible() = runBlocking {
        val journal = journal()
        repeat(10) { journal.record(Category.Network, "flush entry $it") }
        journal.flush()
        val content = journal.contents()
        repeat(10) { assertTrue(content.contains("flush entry $it")) }
    }

    @Test
    fun aFullQueueDropsOldestAndReportsTheDropCount() = runBlocking {
        val journal = journal(maxQueuedEntries = 8)
        val threads = (0 until 4).map { t ->
            thread {
                repeat(5_000) { journal.record(Category.Frame, "flood $t $it " + "x".repeat(64)) }
            }
        }
        threads.forEach { it.join(30_000) }
        journal.record(Category.App, "after the flood")
        withTimeout(5_000) { journal.flush() }
        val contents = journal.contents()
        val dropLines = contents.lineSequence().filter { it.contains("dropped") }.toList()
        assertTrue("expected a drop notice", dropLines.isNotEmpty())
        val total = Regex("dropped (\\d+) entries under load").find(dropLines.joinToString("\n"))?.groupValues?.get(1)?.toLong()
        assertTrue("drop notice carries a positive count", total != null && total > 0)
        assertTrue("entries after the flood are written", contents.contains("after the flood"))
    }

    @Test
    fun aFlushWhoseBarrierOverflowsStillWaitsForTheBlockedWriter() = runBlocking {
        val blockWriter = AtomicBoolean(false)
        val writerBlocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The writer reads the clock only to stamp a drop notice, so this parks it mid-batch.
        val directory = tmp.newFolder()
        val journal = journal(maxQueuedEntries = 4, directory = directory, clock = {
            if (blockWriter.get() && Thread.currentThread().name == "debug-journal") {
                writerBlocked.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            0L
        })
        journal.flush()
        blockWriter.set(true)
        val flooder = thread {
            while (writerBlocked.count > 0) journal.record(Category.Frame, "flood")
        }
        assertTrue("writer parked", writerBlocked.await(10, TimeUnit.SECONDS))
        flooder.join(10_000)

        val flushed = async(Dispatchers.IO) { journal.flush() }
        delay(100)
        repeat(16) { journal.record(Category.Frame, "evicts the barrier $it") }
        delay(300)
        assertFalse("flush returned while the writer was still parked", flushed.isCompleted)

        release.countDown()
        withTimeout(5_000) { flushed.await() }
        // Read the file itself: copyTo flushes on its own and would hide an unflushed batch.
        assertTrue("the parked batch is on disk", File(directory, "journal-2.jsonl").readText().contains("entries under load"))
    }

    @Test
    fun aFailedWriteFailsTheFlushInsteadOfHanging() = runBlocking {
        val directory = tmp.newFolder()
        val journal = journal(maxFileBytes = 1, directory = directory)
        journal.flush()
        // Every write rotates at this cap, and a rotation cannot reopen a file inside a plain file.
        directory.deleteRecursively()
        directory.writeText("not a directory")

        journal.record(Category.App, "lost to the failure")
        val outcome = withTimeoutOrNull(5_000) { runCatching { journal.flush() } }

        assertTrue("flush hung", outcome != null)
        assertTrue("flush reported success for a lost entry", outcome!!.isFailure)
    }

    @Test
    fun aCopyTakenBeforeRotationKeepsItsEntries() = runBlocking {
        val journal = journal(maxFileBytes = 300)
        journal.record(Category.Export, "export marker")
        journal.flush()
        val copies = journal.copyTo(tmp.newFolder())

        repeat(40) { journal.record(Category.Machines, "after the copy $it with padding to force rotations") }
        journal.flush()

        assertTrue(copies.joinToString("") { it.readText() }.contains("export marker"))
        assertFalse(journal.contents().contains("export marker"))
    }

    @Test
    fun credentialShapedValuesInErrorsUrlsAndFormsAreRedacted() = runBlocking {
        val journal = journal()
        val body = """{"device_code":"synthetic-device-secret-123456","user_code":"MZLW-FPLC",""" +
            """"expires_in":"soon","refresh_token":"synthetic-refresh-secret-abcdef"""
        journal.record(Category.Auth, "sign-in failed", error = IllegalArgumentException("Unexpected JSON token. JSON input: $body"))
        journal.record(Category.Http, "poll body device_code=synthetic-form-secret-7890&grant_type=device")
        journal.record(
            Category.Machines,
            "probe ws://host:47125?token=synthetic-query-secret-1 and ws://admin:synthetic-pass-secret-1@host:1",
            data = buildJsonObject {
                put("access_token", "synthetic-access-secret-1")
                put("id-token", "synthetic-id-secret-1")
            },
        )
        journal.flush()

        val content = journal.contents()
        assertFalse(content, content.contains("synthetic-"))
        assertTrue(content.contains("MZLW-FPLC"))
        assertTrue(content.contains("expires_in"))
        assertTrue(content.contains("grant_type=device"))
    }

    @Test
    fun redactAppliesTheJournalRulesToOutsideText() {
        val journal = journal()
        journal.addSecret("registered-secret-1")
        assertEquals(
            "url ws://h:1?token=*** key *** reg *** keep ws://h:2/x",
            journal.redact("url ws://h:1?token=synthetic-query-secret-1 key fk-" + "Zy9xW8vU7tS6 reg registered-secret-1 keep ws://h:2/x"),
        )
    }

    @Test
    fun recordsFromManyThreadsLoseNothingUnderTheCap() = runBlocking {
        val journal = journal()
        val perThread = 250
        val start = CountDownLatch(1)
        val threads = (0 until 4).map { t ->
            thread {
                start.await(10, TimeUnit.SECONDS)
                repeat(perThread) { journal.record(Category.Network, "multi $t $it") }
            }
        }
        start.countDown()
        threads.forEach { it.join(30_000) }
        journal.flush()
        val lines = journal.contents().lineSequence().filter { it.contains("\"cat\":\"Network\"") }.toList()
        assertEquals(4 * perThread, lines.size)
        for (t in 0 until 4) {
            for (i in 0 until perThread) {
                assertTrue(lines.any { it.contains("multi $t $i") })
            }
        }
    }

    // Robolectric builds the app, and so a journal, for every test in one JVM.
    @Test
    fun manyJournalsLeaveTheIoDispatcherFree() {
        repeat(70) { journal() }
        val ran = CountDownLatch(1)
        CoroutineScope(Dispatchers.IO).launch { ran.countDown() }
        assertTrue(ran.await(5, TimeUnit.SECONDS))
    }
}
