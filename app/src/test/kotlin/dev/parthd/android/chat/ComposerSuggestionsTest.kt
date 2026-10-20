package dev.parthd.android.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ComposerSuggestionsTest {
    @Test
    fun aMentionStartsAtAnAtThatOpensTheDraftOrFollowsWhitespace() {
        assertEquals(ComposerToken.Mention("", 0..0), composerToken("@", 1))
        assertEquals(ComposerToken.Mention("hel", 0..3), composerToken("@hel", 4))
        assertEquals(ComposerToken.Mention("src/he", 4..10), composerToken("see @src/he", 11))
        assertEquals(ComposerToken.Mention("src/hello.kt", 4..16), composerToken("see @src/hello.kt now", 8))
        assertEquals(ComposerToken.Mention("x", 2..3), composerToken("a\n@x", 4))
        assertNull(composerToken("see @hel", 4))
        assertNull(composerToken("@hel now", 8))
        assertNull(composerToken("@hel ", 5))
        assertNull(composerToken("", 0))
    }

    @Test
    fun anEmailAddressIsNotAMention() {
        assertNull(composerToken("me@example.com", 14))
        assertNull(composerToken("me@", 3))
        assertNull(composerToken("write to me@example.com", 23))
    }

    @Test
    fun anAtInsideAWordOrAfterPunctuationIsNotAMention() {
        assertNull(composerToken("foo@bar", 7))
        assertNull(composerToken("(@hel", 5))
        assertEquals(ComposerToken.Mention("hel", 4..7), composerToken("see @hel", 8))
    }

    @Test
    fun aSlashAndAMentionEachKeepTheirOwnToken() {
        assertEquals(ComposerToken.Slash("greet", 0..5), composerToken("/greet @he", 3))
        assertEquals(ComposerToken.Mention("he", 7..9), composerToken("/greet @he", 10))
        assertNull(composerToken("/greet @he", 7))
    }

    @Test
    fun aPickReplacesTheMentionWithThePath() {
        assertEquals("see @src/hello.kt now" to 18, replaceToken("see @hel now", ComposerToken.Mention("hel", 4..7), "@src/hello.kt"))
        assertEquals("@src/hello.kt " to 14, replaceToken("@", ComposerToken.Mention("", 0..0), "@src/hello.kt"))
    }

    @Test
    fun aBareAtListsTheFirstTwentyPathsWithoutSearching() = runTest {
        val searched = mutableListOf<String>()
        val paths = (1..30).map { "src/file$it.kt" }
        val mentions = FileMentions(backgroundScope, list = { paths }, search = { searched += it; emptyList() })
        mentions.query("")
        settle()
        assertEquals(FileMatches("", paths.take(20), searching = false), mentions.matches.value)
        assertEquals(emptyList<String>(), searched)
    }

    @Test
    fun aBareAtListsWithoutTheSearchDelay() = runTest {
        val searched = mutableListOf<String>()
        val mentions = FileMentions(backgroundScope, list = { listOf("src/hello.kt") }, search = { searched += it; listOf("src/hello.kt") })
        mentions.query("")
        runCurrent()
        assertEquals(FileMatches("", listOf("src/hello.kt"), searching = false), mentions.matches.value)
        mentions.query("h")
        runCurrent()
        assertEquals(emptyList<String>(), searched)
        advanceTimeBy(150)
        runCurrent()
        assertEquals(listOf("h"), searched)
    }

    @Test
    fun theLastListStaysWhileTheNextSearchRuns() = runTest {
        val listed = listOf("src/hello.kt", "README.md")
        val answer = CompletableDeferred<List<String>>()
        val mentions = FileMentions(backgroundScope, list = { listed }, search = { answer.await() })
        mentions.query("")
        settle()
        mentions.query("hel")
        advanceTimeBy(200)
        assertEquals(FileMatches("hel", listed, searching = true), mentions.matches.value)
        answer.complete(listOf("src/hello.kt"))
        settle()
        assertEquals(FileMatches("hel", listOf("src/hello.kt"), searching = false), mentions.matches.value)
    }

    @Test
    fun aSearchWaitsUntilTheTypingStops() = runTest {
        val searched = mutableListOf<String>()
        val mentions = FileMentions(backgroundScope, list = { emptyList() }, search = { searched += it; listOf("src/hello.kt") })
        mentions.query("h")
        advanceTimeBy(100)
        mentions.query("he")
        advanceTimeBy(100)
        mentions.query("hel")
        advanceTimeBy(149)
        runCurrent()
        assertEquals(emptyList<String>(), searched)
        settle()
        assertEquals(listOf("hel"), searched)
        assertEquals(FileMatches("hel", listOf("src/hello.kt"), searching = false), mentions.matches.value)
    }

    @Test
    fun anAnswerToAnOlderQueryIsDropped() = runTest {
        val older = listOf("src/hello.kt", "docs/ship.md", "src/help/")
        val newer = listOf("src/hello.kt")
        val mentions = FileMentions(backgroundScope, list = { emptyList() }, search = { query ->
            // The older query answers last, as a slow machine can.
            delay(if (query == "h") 1_000 else 10)
            if (query == "h") older else newer
        })
        val seen = mutableListOf<FileMatches?>()
        backgroundScope.launch { mentions.matches.toList(seen) }
        mentions.query("h")
        advanceTimeBy(300)
        mentions.query("hel")
        settle()
        assertEquals(FileMatches("hel", newer, searching = false), mentions.matches.value)
        assertTrue("$seen", seen.none { it?.files == older })
    }

    @Test
    fun searchingShowsUntilTheAnswerComes() = runTest {
        val answer = CompletableDeferred<List<String>>()
        val mentions = FileMentions(backgroundScope, list = { emptyList() }, search = { answer.await() })
        mentions.query("zzzz")
        advanceTimeBy(200)
        assertEquals(FileMatches("zzzz", emptyList(), searching = true), mentions.matches.value)
        answer.complete(emptyList())
        settle()
        assertEquals(FileMatches("zzzz", emptyList(), searching = false), mentions.matches.value)
    }

    @Test
    fun aFailedSearchFindsNothingAndTheNextOneStillRuns() = runTest {
        val mentions = FileMentions(backgroundScope, list = { emptyList() }, search = { query ->
            if (query == "bad") throw IOException("The machine is not connected.") else listOf("src/hello.kt")
        })
        mentions.query("bad")
        settle()
        assertEquals(FileMatches("bad", emptyList(), searching = false), mentions.matches.value)
        mentions.query("hel")
        settle()
        assertEquals(FileMatches("hel", listOf("src/hello.kt"), searching = false), mentions.matches.value)
    }

    @Test
    fun aFailedListFindsNothingAndTheNextQueryStillRuns() = runTest {
        val mentions = FileMentions(backgroundScope, list = { throw IOException("The machine is not connected.") }, search = { listOf("src/hello.kt") })
        mentions.query("")
        settle()
        assertEquals(FileMatches("", emptyList(), searching = false), mentions.matches.value)
        mentions.query("hel")
        settle()
        assertEquals(FileMatches("hel", listOf("src/hello.kt"), searching = false), mentions.matches.value)
    }

    @Test
    fun aSearchShowsAtMostTwentyPaths() = runTest {
        val paths = (1..30).map { "src/hel$it.kt" }
        val mentions = FileMentions(backgroundScope, list = { emptyList() }, search = { paths })
        mentions.query("hel")
        settle()
        assertEquals(FileMatches("hel", paths.take(20), searching = false), mentions.matches.value)
    }

    @Test
    fun leavingTheMentionClearsTheList() = runTest {
        val mentions = FileMentions(backgroundScope, list = { listOf("src/hello.kt") }, search = { emptyList() })
        mentions.query("")
        settle()
        mentions.query(null)
        settle()
        assertNull(mentions.matches.value)
    }

    @Test
    fun leavingTheMentionDropsTheSearchInFlight() = runTest {
        val searched = mutableListOf<String>()
        val answer = CompletableDeferred<List<String>>()
        val mentions = FileMentions(backgroundScope, list = { emptyList() }, search = { searched += it; answer.await() })
        mentions.query("hel")
        advanceTimeBy(200)
        assertEquals(listOf("hel"), searched)
        mentions.query(null)
        runCurrent()
        answer.complete(listOf("src/hello.kt"))
        settle()
        assertNull(mentions.matches.value)
    }

    // advanceUntilIdle leaves backgroundScope work alone once no foreground task is left.
    private fun TestScope.settle() {
        advanceTimeBy(10_000)
        runCurrent()
    }
}
