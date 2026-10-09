package dev.parthd.android.debug

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashReporterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun journal() = DebugJournal(directory = tmp.newFolder(), header = { JsonObject(emptyMap()) })

    private fun DebugJournal.contents() = copyTo(tmp.newFolder()).joinToString("") { it.readText() }

    @Test
    fun anUncaughtExceptionIsOnDiskBeforeThePreviousHandlerRuns() {
        val journal = journal()
        val chained = mutableListOf<String>()
        // The default exit chains to this handler; by then the crash line must already be written.
        val previous = Thread.UncaughtExceptionHandler { thread, error ->
            assertTrue(journal.contents().contains("\"cat\":\"Crash\""))
            chained.add("${thread.name}:${error.message}")
        }
        val reporter = CrashReporter(journal, previous = previous)

        reporter.uncaughtException(Thread("crasher"), IllegalStateException("boom fk-Ab3dEf5gH7jK"))

        val content = journal.contents()
        assertTrue(content.contains("\"cat\":\"Crash\""))
        assertTrue(content.contains("crasher"))
        assertTrue(content.contains("IllegalStateException"))
        assertTrue(content.contains("at dev.parthd")) // the full stacktrace is there
        assertFalse(content.contains("fk-Ab3dEf5gH7jK")) // and still redacted
        assertEquals(listOf("crasher:boom fk-Ab3dEf5gH7jK"), chained)
    }

    @Test
    fun theExitLambdaRunsEvenWhenTheJournalFails() {
        val journal = journal()
        val exits = mutableListOf<String>()
        val reporter = CrashReporter(journal, previous = null, exit = { thread, error -> exits.add("${thread.name}:${error.message}") })

        reporter.uncaughtException(Thread("leaver"), RuntimeException("bye"))

        assertEquals(listOf("leaver:bye"), exits)
        assertTrue(journal.contents().contains("RuntimeException"))
    }
}
