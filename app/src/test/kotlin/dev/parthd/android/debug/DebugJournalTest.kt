package dev.parthd.android.debug

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DebugJournalTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun journal(maxQueuedEntries: Int = 4096, maxFileBytes: Long = 1_000_000) = DebugJournal(
        directory = tmp.newFolder(),
        header = { buildJsonObject { put("versionName", "test") } },
        maxQueuedEntries = maxQueuedEntries,
        maxFileBytes = maxFileBytes,
    )

    private fun DebugJournal.contents(): String {
        val files = files()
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
        val files = journal.files()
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
        journal.flush()
        val dropLines = journal.contents().lineSequence().filter { it.contains("dropped") }.toList()
        assertTrue("expected a drop notice", dropLines.isNotEmpty())
        val total = Regex("dropped (\\d+) entries under load").find(dropLines.joinToString("\n"))?.groupValues?.get(1)?.toLong()
        assertTrue("drop notice carries a positive count", total != null && total > 0)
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
}
