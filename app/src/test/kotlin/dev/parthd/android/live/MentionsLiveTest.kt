package dev.parthd.android.live

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.screens.screenshot
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.InitializeSessionParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * `@` mentions against a real daemon, run with `scripts/live-lanes.sh run <port> '*MentionsLiveTest*'`.
 * Each lane's folder holds a few files whose contents carry a marker, so a reply that quotes a file
 * proves the machine read it. Lane 1 runs at trunk too, where the class keeps only lane 1 and the
 * shared helpers.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class MentionsLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    // Closed after the daemon, since the daemon's own cleanup still talks through them.
    private val lateCleanups = mutableListOf<() -> Unit>()

    private fun live(url: String? = System.getenv("LIVE_DAEMON")) = LiveDaemon(url = url).also { live ->
        opened = live
        FILES.forEach { (path, content) -> File(live.folder, path).apply { parentFile!!.mkdirs() }.writeText(content) }
    }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }.toMutableList()
        try {
            opened?.close()
        } finally {
            failures += lateCleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        }
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun lane01AMentionedFileReachesTheTurn() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live mention send").sessionId)
        val head = hasMentions()
        var suggested = false
        live.screenshot(compose, "mention-send", prepare = {
            ready(chat)
            type("@hel")
            if (head) waitUntil(LOAD_MS) { count(HELLO) > 0 }
            suggested = count(HELLO) > 0
            type("@$HELLO Quote the string this file returns. Do not use tools.")
            send()
            waitForReply(chat) { it.contains(HELLO_MARK) }
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        // The daemon can add a second reply after the quote, so the lane checks the reply that quotes.
        val reply = replies(chat).firstOrNull { it.contains(HELLO_MARK) } ?: replies(chat).last()
        println("LIVE lane 1 head=$head suggested=$suggested reply=$reply")
        assertTrue("the reply was $reply", reply.contains(HELLO_MARK))
        if (head) assertTrue("the head showed no suggestion while typing", suggested)
    }

    @Test
    fun lane02ABareAtShowsTheFirstListedPaths() {
        val live = live()
        val id = live.newSession("anDroid live mention list").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "mention-empty", prepare = {
            ready(chat)
            type("@")
            waitUntil(LOAD_MS) { count(HELLO) > 0 && count(SEARCHING) == 0 }
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        val listed = live.raw("daemon.list_files", buildJsonObject { put("sessionId", id) }).paths().take(20)
        val missing = listed.filter { count(it) == 0 }
        println("LIVE lane 2 listed=$listed missing=$missing")
        assertTrue("list_files listed $listed", listed.size == FILES.size)
        assertEquals(emptyList<String>(), missing)
    }

    @Test
    fun lane03ASearchFindsTheFile() {
        val live = live()
        val id = live.newSession("anDroid live mention search").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "mention-search", prepare = {
            ready(chat)
            type("@hel")
            waitUntil(LOAD_MS) { count(HELLO) > 0 && count(SEARCHING) == 0 }
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        val raw = search(live, id, "hel")
        println("LIVE lane 3 raw=$raw shown=${raw.associateWith { count(it) }}")
        assertTrue(HELLO in raw)
        raw.forEach { assertEquals(it, 1, count(it)) }
    }

    @Test
    fun lane04NoMatchSaysSo() {
        val live = live()
        val id = live.newSession("anDroid live mention none").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "mention-none", prepare = {
            ready(chat)
            type("@zzzz")
            waitUntil(LOAD_MS) { count(NONE) > 0 }
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        val raw = search(live, id, "zzzz")
        println("LIVE lane 4 raw=$raw none=${count(NONE)} searching=${count(SEARCHING)}")
        assertEquals(emptyList<String>(), raw)
        assertEquals(1, count(NONE))
        assertEquals(0, count(SEARCHING))
    }

    @Test
    fun lane05AnEmailAddressShowsNoSuggestion() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live mention email").sessionId)
        live.screenshot(compose, "mention-email", prepare = {
            ready(chat)
            type("me@example.com")
            Thread.sleep(QUIET_MS)
            waitForIdle()
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        val shown = FILES.keys.associateWith { count(it) } + mapOf(SEARCHING to count(SEARCHING), NONE to count(NONE))
        println("LIVE lane 5 shown=$shown")
        assertEquals(shown.mapValues { 0 }, shown)
    }

    @Test
    fun lane06FastTypingOnASlowDaemonShowsTheLastQuery() {
        // The relay opens before live() would skip, so a keyless run must skip here first.
        assumeTrue(liveConfigured)
        val relay = SlowRelay(System.getenv("LIVE_DAEMON")) { query -> SLOW_MS[query] ?: 0 }
        lateCleanups += relay::close
        val live = live(relay.url)
        val id = live.newSession("anDroid live mention stale").sessionId
        val older = search(live, id, "h")
        val newest = search(live, id, "hel")
        assertTrue("h finds $older and hel finds $newest, so the lane cannot tell them apart", (older - newest.toSet()).isNotEmpty())
        val chat = live.chat(id)
        live.screenshot(compose, "mention-stale", prepare = {
            ready(chat)
            type("@h")
            Thread.sleep(TYPING_GAP_MS)
            type("@he")
            Thread.sleep(TYPING_GAP_MS)
            type("@hel")
            waitUntil(LOAD_MS) { count(HELLO) > 0 && count(SEARCHING) == 0 }
            // Every slowed answer has reached the phone by now, so a stale one would have landed.
            Thread.sleep(SLOW_MS.values.max() + QUIET_MS)
            waitForIdle()
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        val stale = (older - newest.toSet()).filter { count(it) > 0 }
        println("LIVE lane 6 relayed=${relay.slowed} older=$older newest=$newest staleShown=$stale newestShown=${newest.associateWith { count(it) }}")
        assertTrue("the relay slowed ${relay.slowed}", relay.slowed.containsAll(listOf("h", "he", "hel")))
        assertEquals(emptyList<String>(), stale)
        newest.forEach { assertEquals(it, 1, count(it)) }
    }

    @Test
    fun lane07TwoMentionsInOneMessage() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live mention two").sessionId)
        var picked = emptyList<String>()
        live.screenshot(compose, "mention-two", prepare = {
            ready(chat)
            type("@hel")
            waitUntil(LOAD_MS) { count(HELLO) > 0 && count(SEARCHING) == 0 }
            pick(HELLO)
            val first = draft()
            type("${first}and @shi")
            waitUntil(LOAD_MS) { count(SHIP) > 0 && count(SEARCHING) == 0 }
            pick(SHIP)
            val second = draft()
            picked = listOf(first, second)
            type("${second}Quote the string in the first file and the line in the second. Do not use tools.")
            send()
            waitForReply(chat) { it.contains(HELLO_MARK) && it.contains(SHIP_MARK) }
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        val reply = replies(chat).last()
        println("LIVE lane 7 picked=$picked reply=$reply")
        assertEquals(listOf("@$HELLO ", "@$HELLO and @$SHIP "), picked)
        assertTrue("the reply was $reply", reply.contains(HELLO_MARK) && reply.contains(SHIP_MARK))
    }

    @Test
    fun lane08AFiveThousandFileRepo() {
        val live = live()
        val repo = File(System.getenv("LANE_DIR") ?: "/tmp/anDroid-live/manual", "big-${UUID.randomUUID()}")
        cleanups += { check(repo.deleteRecursively()) { "could not delete $repo" } }
        repeat(BIG_DIRS) { d -> File(repo, "src/pkg$d").mkdirs() }
        repeat(BIG_FILES) { n -> File(repo, "src/pkg${n % BIG_DIRS}/file$n.kt").writeText("// $n\n") }
        File(repo, HELLO).writeText(FILES.getValue(HELLO))
        val apiKey = System.getenv("FACTORY_API_KEY")
        val id = runBlocking {
            live.connection.call(
                DaemonMethods.InitializeSession,
                InitializeSessionParams(cwd = repo.path, token = apiKey, autonomyLevel = "off", modelId = LIVE_MODEL, reasoningEffort = "off", title = "anDroid live mention large"),
            ).sessionId
        }
        cleanups += { runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true)) } }
        val total = live.raw("daemon.list_files", buildJsonObject { put("sessionId", id) })
        val chat = live.chat(id)
        val searches = mutableListOf<Double>()
        val keystrokes = mutableListOf<Double>()
        live.screenshot(compose, "mention-large", prepare = {
            ready(chat)
            QUERIES.forEach { query ->
                type("")
                // Each search is timed from the start of its last keystroke to the filled list.
                var lastKeystroke = 0L
                (1..query.length).forEach { end ->
                    lastKeystroke = System.nanoTime()
                    type("@" + query.take(end))
                    keystrokes += (System.nanoTime() - lastKeystroke) / 1e6
                }
                waitUntil(LOAD_MS) { chat.mentions.matches.value.let { it != null && it.query == query && !it.searching } && count(SEARCHING) == 0 }
                searches += (System.nanoTime() - lastKeystroke) / 1e6
            }
            type("@file4242")
            waitUntil(LOAD_MS) { count("src/pkg42/file4242.kt") > 0 && count(SEARCHING) == 0 }
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        println(
            "LIVE lane 8 files=${BIG_FILES + 1} listTotal=${total["totalFiles"]} truncated=${total["truncated"]} listed=${total.paths().size} " +
                "searchMs=${searches.map { "%.0f".format(it) }} searchMedian=%.1f keystrokeMedian=%.1f keystrokeMax=%.1f".format(median(searches), median(keystrokes), keystrokes.max()),
        )
        assertEquals(1, count("src/pkg42/file4242.kt"))
        assertEquals(QUERIES.size, searches.size)
        assertTrue("results took a median ${median(searches)} ms", median(searches) <= RESULTS_MS)
        assertTrue("a keystroke took a median ${median(keystrokes)} ms", median(keystrokes) <= KEYSTROKE_MS)
    }

    @Test
    fun lane09ASlashAndAMentionEachShowTheirOwnMenu() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live mention mixed").sessionId)
        var slashOnly = emptyMap<String, Int>()
        live.screenshot(compose, "mention-mixed", prepare = {
            ready(chat)
            type("/comp")
            waitUntil(LOAD_MS) { count("/compress") > 0 }
            slashOnly = mapOf("/compress" to count("/compress"), HELLO to count(HELLO), SEARCHING to count(SEARCHING))
            type("/compress @hel")
            waitUntil(LOAD_MS) { count(HELLO) > 0 && count(SEARCHING) == 0 }
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        val mentionOnly = mapOf("/compress" to count("/compress"), "Built-in commands" to count("Built-in commands"), HELLO to count(HELLO))
        println("LIVE lane 9 slashOnly=$slashOnly mentionOnly=$mentionOnly")
        assertEquals(mapOf("/compress" to 1, HELLO to 0, SEARCHING to 0), slashOnly)
        assertEquals(mapOf("/compress" to 0, "Built-in commands" to 0, HELLO to 1), mentionOnly)
    }

    @Test
    fun lane10TheListReadsClearlyInTheLightTheme() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live mention light").sessionId)
        compose.screenshot("mention-light", dark = false, dir = live.shots, prepare = {
            ready(chat)
            type("@")
            waitUntil(LOAD_MS) { count(HELLO) > 0 && count(SEARCHING) == 0 }
        }) { ChatScreen(chat, "Live mentions", onBack = {}) }
        println("LIVE screenshot ${File(live.shots, "mention-light.png").absolutePath}")
        val row = contrast(compose.onNode(hasText(HELLO) and hasClickAction()))
        type("@zzzz")
        compose.waitUntil(LOAD_MS) { count(NONE) > 0 }
        val none = contrast(compose.onNode(hasText(NONE)))
        println("LIVE lane 10 contrast row=%.2f none=%.2f".format(row, none))
        assertTrue("a path reads at $row:1", row >= 4.5)
        assertTrue("No files found reads at $none:1", none >= 4.5)
    }

    private fun hasMentions(): Boolean {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return context.resources.getIdentifier("mention_empty", "string", context.packageName) != 0
    }

    private fun search(live: LiveDaemon, id: String, query: String) = live.raw(
        "daemon.search_files",
        buildJsonObject {
            put("sessionId", id)
            put("query", query)
            put("maxResults", 20)
        },
    ).paths()

    private fun JsonObject.paths() = getValue("files").jsonArray.map { it.jsonPrimitive.content }

    private fun replies(chat: ChatController) = chat.state.value.items.filterIsInstance<TranscriptItem.AssistantText>().map { it.text }

    private fun ComposeContentTestRule.ready(chat: ChatController) = waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }

    private fun type(text: String) {
        compose.onNode(hasSetTextAction()).performTextReplacement(text)
        compose.waitForIdle()
    }

    private fun draft() = compose.onNode(hasSetTextAction()).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun pick(path: String) {
        compose.onNode(hasText(path) and hasClickAction()).performClick()
        compose.waitForIdle()
    }

    private fun ComposeContentTestRule.send() {
        onNodeWithContentDescription("Send").performClick()
        waitForIdle()
    }

    private fun ComposeContentTestRule.waitForReply(chat: ChatController, matches: (String) -> Boolean) = waitUntil(TURN_MS) {
        val state = chat.state.value
        !state.working && state.items.any { it is TranscriptItem.AssistantText && matches(it.text) }
    }

    private fun count(text: String) = compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun median(values: List<Double>) = values.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }

    private fun contrast(node: SemanticsNodeInteraction): Double {
        val bitmap: Bitmap = node.captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
        val background = pixels.toList().groupingBy { it }.eachCount().maxBy { it.value }.key
        val ink = pixels.maxBy { abs(luminance(it) - luminance(background)) }
        val (a, b) = luminance(background) to luminance(ink)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    private fun luminance(color: Int): Double {
        fun channel(value: Int) = (value / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * channel(color shr 16 and 0xFF) + 0.7152 * channel(color shr 8 and 0xFF) + 0.0722 * channel(color and 0xFF)
    }

    /**
     * A WebSocket relay in front of the lane daemon that holds back each `daemon.search_files`
     * answer for [delayFor] its query, in milliseconds, so a slow machine can be played on localhost.
     */
    private class SlowRelay(target: String, private val delayFor: (query: String) -> Long) : AutoCloseable {
        private val client = OkHttpClient()
        private val timer = Executors.newSingleThreadScheduledExecutor()
        private val server = MockWebServer()
        private val held = ConcurrentHashMap<String, Long>()

        /** The queries whose answers were held back, in the order they were asked. */
        val slowed: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse.Builder().webSocketUpgrade(relayTo(target)).build()
            }
            server.start()
        }

        val url = "ws://127.0.0.1:${server.port}"

        private fun relayTo(target: String) = object : WebSocketListener() {
            private var upstream: WebSocket? = null

            override fun onOpen(webSocket: WebSocket, response: Response) {
                upstream = client.newWebSocket(
                    Request.Builder().url(target).build(),
                    object : WebSocketListener() {
                        override fun onMessage(socket: WebSocket, text: String) {
                            val id = runCatching { Json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.content }.getOrNull()
                            val wait = id?.let { held.remove(it) } ?: 0
                            if (wait > 0) timer.schedule({ webSocket.send(text) }, wait, TimeUnit.MILLISECONDS) else webSocket.send(text)
                        }

                        override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                            webSocket.cancel()
                        }
                    },
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                if (frame?.get("method")?.jsonPrimitive?.content == "daemon.search_files") {
                    val query = frame["params"]?.jsonObject?.get("query")?.jsonPrimitive?.content.orEmpty()
                    val wait = delayFor(query)
                    if (wait > 0) {
                        held[frame.getValue("id").jsonPrimitive.content] = wait
                        slowed += query
                    }
                }
                upstream?.send(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                upstream?.close(code, reason)
                webSocket.close(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                upstream?.cancel()
            }
        }

        override fun close() {
            server.close()
            timer.shutdownNow()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private companion object {
        const val HELLO = "src/hello.kt"
        const val SHIP = "docs/ship.md"
        const val HELLO_MARK = "Hello from the mention lane 4471"
        const val SHIP_MARK = "Ship it on Thursday 8823"
        val FILES = linkedMapOf(
            HELLO to "fun hello() = \"$HELLO_MARK\"\n",
            "src/world.kt" to "fun world() = 1\n",
            "src/help/helper.kt" to "fun helper() = 2\n",
            SHIP to "$SHIP_MARK\n",
            "docs/how-to.md" to "How to\n",
            "README.md" to "Readme\n",
        )
        const val SEARCHING = "Searching files"
        const val NONE = "No files found"

        // The relay holds the older queries back longest, so their answers come after the newest one.
        val SLOW_MS = mapOf("h" to 3_000L, "he" to 2_000L, "hel" to 500L)

        // Past the 150 ms wait, so each query's search goes out before the next keystroke.
        const val TYPING_GAP_MS = 400L
        const val BIG_DIRS = 50
        const val BIG_FILES = 5_000
        val QUERIES = listOf("hello", "file42", "pkg7", "file4999", "pkg3/file1", "kt", "file1234", "pkg49", "zzzz", "file7")
        const val RESULTS_MS = 400.0
        const val KEYSTROKE_MS = 100.0
        const val QUIET_MS = 3_000L
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
    }
}
