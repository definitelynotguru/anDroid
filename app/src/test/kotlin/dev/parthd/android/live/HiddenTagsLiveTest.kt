package dev.parthd.android.live

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.TRANSCRIPT_TAG
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.transcriptOf
import dev.parthd.android.missions.MISSION_TAG
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.screens.screenshot
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.SessionTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Hidden system tags against a real daemon, run with `scripts/live-lanes.sh run <port> '*HiddenTagsLiveTest*'`.
 * Each lane checks the app's screen and state, and prints how many stored user text blocks carried
 * a hidden tag, so a pass is not vacuous.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class HiddenTagsLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun aGreetCommandShowsOnlyItsRunningRow() {
        val live = live()
        File(live.folder, ".factory/commands").apply { mkdirs() }.resolve("greet.md")
            .writeText("---\ndescription: Say hi\nargument-hint: <name>\n---\nSay hi to \$ARGUMENTS in one word.\n")
        val id = live.newSession("anDroid live tags greet").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "tags-greet", prepare = {
            ready(chat)
            type("/greet Bob")
            waitForReply(chat)
        }) { ChatScreen(chat, "Live tags", onBack = {}) }
        val notification = compose.count("Say hi to Bob")
        println("LIVE greet live items=${userTexts(chat.state.value.items)} notificationNodes=$notification")
        report(live, id)
        assertEquals("the expanded /greet prompt shows", 0, notification)
        compose.assertNoTagShows()
        val reloaded = reloaded(live, id)
        println("LIVE greet reloaded items=${userTexts(reloaded)}")
        assertEquals(listOf(GREET_RUNNING), userTexts(reloaded))
    }

    @Test
    fun anImageMessageShowsOnlyTheTypedText() {
        val live = live()
        val id = live.newSession("anDroid live tags image").sessionId
        val typed = "Reply with only the word ok. Do not use tools."
        raw(
            live,
            "daemon.add_user_message",
            buildJsonObject {
                put("sessionId", id)
                put("text", typed)
                putJsonArray("images") {
                    addJsonObject {
                        put("type", "base64")
                        put("mediaType", "image/png")
                        put("data", ONE_PIXEL_PNG)
                    }
                }
            },
        )
        settle(live, id)
        val stored = report(live, id)
        assertTrue("the daemon stored no image path reminder", stored.contains("Attached image local file paths"))
        val chat = live.chat(id)
        live.screenshot(compose, "tags-image", prepare = { waitForText(typed) }) { ChatScreen(chat, "Live tags", onBack = {}) }
        assertEquals(0, compose.count("Attached image local file paths"))
        compose.assertNoTagShows()
        assertEquals(listOf(typed), userTexts(chat.state.value.items))
    }

    @Test
    fun aMentionShowsNoTaggedFileText() {
        val live = live()
        File(live.folder, "src").apply { mkdirs() }.resolve("hello.kt").writeText("fun main() {}\n")
        val id = live.newSession("anDroid live tags mention").sessionId
        val chat = live.chat(id)
        val typed = "Reply with only the word ok. Do not use tools. @src/hello.kt"
        live.screenshot(compose, "tags-mention", prepare = {
            ready(chat)
            type(typed)
            waitForReply(chat)
        }) { ChatScreen(chat, "Live tags", onBack = {}) }
        val stored = report(live, id)
        println("LIVE mention stored User tagged file=${stored.contains("User tagged file")}")
        assertEquals(0, compose.count("User tagged file"))
        compose.assertNoTagShows()
        assertEquals(listOf(typed), userTexts(reloaded(live, id)))
    }

    @Test
    fun anUnclosedTagShowsAsTyped() {
        val live = live()
        val id = live.newSession("anDroid live tags unclosed").sessionId
        val chat = live.chat(id)
        val typed = "<system-reminder> stays visible. Reply with only the word ok."
        live.screenshot(compose, "tags-unclosed", prepare = {
            ready(chat)
            type(typed)
            waitForReply(chat)
        }) { ChatScreen(chat, "Live tags", onBack = {}) }
        report(live, id)
        assertEquals(1, compose.count(typed))
        assertEquals(listOf(typed), userTexts(chat.state.value.items))
        assertEquals(listOf(typed), userTexts(reloaded(live, id)))
    }

    @Test
    fun aSessionOfFiveHundredMessagesRendersAndScrolls() {
        val live = live()
        val id = live.newSession("anDroid live tags long").sessionId
        runBlocking {
            repeat(LONG_SESSION) { n ->
                live.connection.call(
                    DaemonMethods.AddUserMessage,
                    AddUserMessageParams(id, "Message $n<system-reminder>hidden $n</system-reminder>", skipAgentLoop = true),
                )
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cleanups += { scope.cancel() }
        val chat = ChatController(LIVE_MACHINE, id, live.connections, live.credentials, live.broker, scope, messageLimit = LONG_SESSION)
        var seconds = 0.0
        live.screenshot(compose, "tags-long", prepare = {
            val started = System.nanoTime()
            waitUntil(LOAD_MS) { chat.state.value.items.size == LONG_SESSION }
            waitForText("Message ${LONG_SESSION - 1}")
            seconds = (System.nanoTime() - started) / 1e9
            onNodeWithTag(TRANSCRIPT_TAG).performScrollToNode(hasText("Message 0"))
            waitForIdle()
        }) { ChatScreen(chat, "Live tags", onBack = {}) }
        println("LIVE long items=${chat.state.value.items.size} loaded in %.1f s".format(seconds))
        compose.onNodeWithText("Message 0", useUnmergedTree = true).assertExists()
        assertEquals((0 until LONG_SESSION).map { "Message $it" }, userTexts(chat.state.value.items))
        compose.assertNoTagShows()
        assertEquals(0, compose.count("hidden "))
    }

    @Test
    fun aResumedMissionOrchestratorShowsNoTags() {
        val live = live()
        val id = UUID.randomUUID().toString()
        val result = runBlocking {
            live.connection.call(
                DaemonMethods.InitializeSession,
                InitializeSessionParams(
                    cwd = live.folder.path,
                    token = apiKey,
                    sessionId = id,
                    autonomyLevel = "off",
                    interactionMode = MODE_MISSION,
                    modelId = LIVE_MODEL,
                    reasoningEffort = "off",
                    title = "anDroid live tags mission",
                    decompSessionType = ROLE_ORCHESTRATOR,
                    tags = listOf(SessionTag(MISSION_TAG, mapOf("role" to ROLE_ORCHESTRATOR, "missionId" to id))),
                ),
            )
        }
        cleanups += { archive(live, id) }
        assertEquals(MODE_MISSION, result.settings.interactionMode)
        val goal = "This is a test of a chat screen. Do not plan or start a mission, do not ask questions, and do not use tools. Reply with only the word ok."
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, goal)) }
        val state = settle(live, id)
        if (state != IDLE) runBlocking { live.connection.call(DaemonMethods.InterruptSession, SessionIdParams(id)) }
        report(live, id)
        val chat = live.chat(id)
        live.screenshot(compose, "tags-mission", prepare = { waitForText(goal) }) { ChatScreen(chat, "Live tags mission", onBack = {}) }
        compose.assertNoTagShows()
        assertNoTagIn(chat.state.value.items)
        assertEquals(goal, userTexts(chat.state.value.items).first())
    }

    @Test
    fun aCliSessionFromTheListShowsNoTags() {
        val live = live()
        val process = ProcessBuilder(
            System.getenv("DROID") ?: "${System.getProperty("user.home")}/.local/bin/droid",
            "exec", "-m", LIVE_MODEL, "-r", "off", "--cwd", live.folder.path, "-o", "json",
            "Reply with only the word ok. Do not use tools.",
        ).redirectErrorStream(true).start()
        cleanups += { process.destroyForcibly() }
        cleanups += { sessionsIn(live).forEach { archive(live, it.sessionId) } }
        process.outputStream.close()
        assertTrue("droid exec did not finish", process.waitFor(TURN_MS, TimeUnit.MILLISECONDS))
        val output = process.inputStream.bufferedReader().readText()
        val listed = sessionsIn(live).single()
        println("LIVE cli session=${listed.sessionId} tags=${listed.tags.map { it.name }} exec reported it=${output.contains(listed.sessionId)}")
        report(live, listed.sessionId)
        val chat = live.chat(listed.sessionId)
        live.screenshot(compose, "tags-tui", prepare = { waitForText("ok") }) { ChatScreen(chat, "Live tags CLI", onBack = {}) }
        compose.assertNoTagShows()
        assertNoTagIn(chat.state.value.items)
        assertEquals(listOf("Reply with only the word ok. Do not use tools."), userTexts(chat.state.value.items))
    }

    @Test
    fun aGitActionFromTheChangesTabStillRendersItsRow() {
        val live = live()
        git(live.folder, "init", "-q")
        File(live.folder, "README.md").writeText("# lane\n")
        git(live.folder, "add", "README.md")
        git(live.folder, "commit", "-q", "-m", "Start the lane repository")
        File(live.folder, "notes.txt").writeText("An uncommitted change\n")
        val id = live.newSession("anDroid live tags git").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "tags-git", prepare = {
            ready(chat)
            onNodeWithText("Changes").performClick()
            waitUntil(LOAD_MS) { chat.changes.state.value.diff != null }
            onNodeWithContentDescription("Select Git action").performClick()
            waitForIdle()
            onAllNodesWithText("Commit").onLast().performClick()
            waitUntil(LOAD_MS) { chat.state.value.items.any { it is TranscriptItem.GitActionRow } }
            waitForText("Committing changes")
        }) { ChatScreen(chat, "Live tags git", onBack = {}) }
        runBlocking { live.connection.call(DaemonMethods.InterruptSession, SessionIdParams(id)) }
        compose.waitUntil(TURN_MS) { !chat.state.value.working }
        report(live, id)
        assertEquals(1, chat.state.value.items.count { it is TranscriptItem.GitActionRow })
        compose.assertNoTagShows()
        assertEquals(1, reloaded(live, id).count { it is TranscriptItem.GitActionRow })
    }

    @Test
    fun anInterruptedTurnShowsItsRowOnce() {
        val live = live()
        val id = live.newSession("anDroid live tags interrupt").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "tags-interrupt", prepare = {
            ready(chat)
            type("Count slowly from 1 to 300, one number per line. Do not use tools.")
            waitUntil(TURN_MS) { chat.state.value.working }
            onNodeWithContentDescription("Stop agent").performClick()
            waitUntil(TURN_MS) { !chat.state.value.working && chat.state.value.items.any { it is TranscriptItem.Interrupted } }
        }) { ChatScreen(chat, "Live tags", onBack = {}) }
        report(live, id)
        assertEquals(1, chat.state.value.items.count { it is TranscriptItem.Interrupted })
        assertEquals(1, compose.count("Interrupted"))
        compose.assertNoTagShows()
        // Droid 0.243 stores the interrupt as an llm_only user message, which a reload leaves out at trunk too.
        println("LIVE interrupt reloaded rows=${reloaded(live, id).count { it is TranscriptItem.Interrupted }}")
    }

    @Test
    fun aStrippedBubbleKeepsItsLayoutInTheLightTheme() {
        val live = live()
        val id = live.newSession("anDroid live tags light").sessionId
        val plain = "Fix the parser and add a test for blank lines."
        runBlocking {
            live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, plain, skipAgentLoop = true))
            live.connection.call(
                DaemonMethods.AddUserMessage,
                AddUserMessageParams(id, "<system-reminder>\nCurrent date: 2026-10-16.\n</system-reminder>\n$plain", skipAgentLoop = true),
            )
        }
        report(live, id)
        val chat = live.chat(id)
        compose.screenshot("tags-light", dark = false, dir = live.shots, prepare = {
            waitUntil(LOAD_MS) { onAllNodesWithText(plain, useUnmergedTree = true).fetchSemanticsNodes().size == 2 }
        }) { ChatScreen(chat, "Live tags light", onBack = {}) }
        println("LIVE screenshot ${File(live.shots, "tags-light.png").absolutePath}")
        val (first, second) = compose.onAllNodesWithText(plain, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        println("LIVE light bubbles plain=$first stripped=$second")
        assertEquals(first.width, second.width, 0.5f)
        assertEquals(first.height, second.height, 0.5f)
        compose.assertNoTagShows()
    }

    private val apiKey: String get() = System.getenv("FACTORY_API_KEY")

    private fun ComposeContentTestRule.ready(chat: ChatController) = waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }

    private fun ComposeContentTestRule.type(text: String) {
        onNode(hasSetTextAction()).performTextInput(text)
        onNodeWithContentDescription("Send").performClick()
    }

    private fun ComposeContentTestRule.waitForReply(chat: ChatController) = waitUntil(TURN_MS) {
        val state = chat.state.value
        !state.working && state.items.any { it is TranscriptItem.AssistantText && it.text.isNotBlank() }
    }

    private fun ComposeContentTestRule.waitForText(text: String) = waitUntil(LOAD_MS) { count(text) > 0 }

    private fun ComposeContentTestRule.count(text: String) =
        onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeContentTestRule.assertNoTagShows() = HIDDEN_TAGS.forEach { tag ->
        assertEquals("<$tag> shows on screen", 0, count("<$tag>"))
    }

    private fun assertNoTagIn(items: List<TranscriptItem>) = userTexts(items).forEach { text ->
        HIDDEN_TAGS.forEach { tag -> assertTrue("<$tag> is in $text", "<$tag>" !in text) }
    }

    private fun userTexts(items: List<TranscriptItem>) = items.filterIsInstance<TranscriptItem.UserMessage>().map { it.text }

    private fun messages(live: LiveDaemon, id: String): List<JsonObject> =
        raw(live, "daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })
            .getValue("session").jsonObject.getValue("messages").jsonArray.map { it.jsonObject }

    /** [LiveDaemon.raw], retried because an idle daemon's authenticate can fail on its own API call. */
    private fun raw(live: LiveDaemon, method: String, params: JsonObject): JsonObject {
        repeat(RAW_ATTEMPTS - 1) {
            val result = runCatching { live.raw(method, params) }
            result.getOrNull()?.let { return it }
            val failure = result.exceptionOrNull()!!
            if (failure.message?.startsWith("daemon.authenticate failed") != true) throw failure
            Thread.sleep(1_000)
        }
        return live.raw(method, params)
    }

    /** The transcript a fresh `load_session` gives, through the app's own builder. */
    private fun reloaded(live: LiveDaemon, id: String) = transcriptOf(messages(live, id))

    /**
     * Prints how many visible stored user text blocks carry a hidden tag, which the app must cut,
     * and returns the stored messages as text for content checks.
     */
    private fun report(live: LiveDaemon, id: String): String {
        val stored = messages(live, id)
        val visible = stored.filter { it["role"]?.jsonPrimitive?.contentOrNull == "user" && it["visibility"]?.jsonPrimitive?.contentOrNull != "llm_only" }
        val blocks = visible.flatMap { it["content"]?.jsonArray.orEmpty() }.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
        println("LIVE session=$id messages=${stored.size} visibleUserTextBlocks=${blocks.size} withHiddenTag=${blocks.count { b -> HIDDEN_TAGS.any { "<$it>" in b } }}")
        stored.forEach { message ->
            val parts = message["content"]?.jsonArray.orEmpty().map { block ->
                val b = block.jsonObject
                b["text"]?.jsonPrimitive?.contentOrNull?.let { "text(${it.take(60).replace("\n", " ")})" } ?: b["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            println("LIVE   ${message["role"]?.jsonPrimitive?.contentOrNull} ${message["visibility"]?.jsonPrimitive?.contentOrNull ?: "-"} ${parts.joinToString(" | ")}")
        }
        return stored.toString()
    }

    /** Waits until the last stored message is the droid's and the session is idle or waiting on the user; returns that state. */
    private fun settle(live: LiveDaemon, id: String): String {
        val deadline = System.nanoTime() + TURN_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            val load = raw(live, "daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })
            val state = load["workingState"]?.jsonPrimitive?.contentOrNull ?: IDLE
            val running = load["isAgentLoopInProgress"]?.jsonPrimitive?.booleanOrNull == true
            val last = load.getValue("session").jsonObject.getValue("messages").jsonArray.lastOrNull()?.jsonObject
            val replied = last?.get("role")?.jsonPrimitive?.contentOrNull in setOf("assistant", "system")
            if (replied && ((!running && state == IDLE) || state.startsWith("waiting"))) return state
            Thread.sleep(1_000)
        }
        error("Session $id did not settle within $TURN_MS ms")
    }

    private fun sessionsIn(live: LiveDaemon) = runBlocking {
        live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 50)).sessions
    }.filter { it.cwd == live.folder.path }

    private fun archive(live: LiveDaemon, id: String) {
        runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true)) }
    }

    private fun git(folder: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(folder).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    private companion object {
        val HIDDEN_TAGS = listOf(
            "system-reminder", "system-notification", "remote-delegation-instructions",
            "user-delegation-instructions", "slack-thread", "slack-image-manifest",
        )
        const val GREET_RUNNING = "/greet is running"
        const val LONG_SESSION = 500
        const val IDLE = "idle"
        const val RAW_ATTEMPTS = 3
        const val LOAD_MS = 30_000L
        const val TURN_MS = 120_000L
        const val ONE_PIXEL_PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg=="
    }
}
