package dev.parthd.android.live

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.TRANSCRIPT_TAG
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ListAvailableSessionsParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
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
import kotlin.math.abs

/**
 * Slash commands against a real daemon, run with `scripts/live-lanes.sh run <port> '*SlashCommandsLiveTest*'`.
 * Each lane's folder holds a `greet` custom command and a `probe-skill` skill. Lanes type into the
 * chat screen's composer and check what the daemon stored or answered, so a pass is not vacuous.
 * Lane 1 runs at trunk too, where the class keeps only lane 1 and the shared helpers.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class SlashCommandsLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { live ->
        opened = live
        File(live.folder, ".factory/commands").apply { mkdirs() }.resolve("greet.md").writeText(GREET_COMMAND)
        File(live.folder, ".factory/skills/probe-skill").apply { mkdirs() }.resolve("SKILL.md").writeText(PROBE_SKILL)
    }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun lane01GreetRepliesAsText() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live slash greet").sessionId)
        val head = hasSlashMenu()
        var menuShown = false
        live.screenshot(compose, "slash-greet", prepare = {
            ready(chat)
            type("/gr")
            if (head) waitUntil(LOAD_MS) { count("/greet") > 0 }
            menuShown = count("/greet") > 0 && count("Custom commands") > 0
            type("/greet Bob")
            send()
            waitForReply(chat) { it.contains(GREET_REPLY) }
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        val reply = replies(chat).last()
        println("LIVE lane 1 head=$head menuShown=$menuShown reply=$reply")
        assertTrue("the reply was $reply", reply.contains(GREET_REPLY))
        if (head) assertTrue("the head showed no menu while typing", menuShown)
    }

    @Test
    fun lane02TheMenuShowsTheLiveCommandsAndSkills() {
        val live = live()
        val id = live.newSession("anDroid live slash menu").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "slash-menu", prepare = {
            ready(chat)
            type("/")
            waitUntil(LOAD_MS) { menuFilled() }
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        val commands = live.raw("daemon.list_commands", buildJsonObject { put("sessionId", id) }).getValue("commands").jsonArray.map {
            it.jsonObject.getValue("name").jsonPrimitive.content
        }
        val missing = (commands + "probe-skill").filterNot { inMenu("/$it") }
        val groups = GROUPS.associateWith { inMenu(it) }
        println("LIVE lane 2 commands=$commands missing=$missing groups=$groups")
        assertEquals(GROUPS.associateWith { true }, groups)
        assertTrue("greet is not among $commands", "greet" in commands)
        assertEquals("the menu leaves out $missing", emptyList<String>(), missing)
    }

    @Test
    fun lane03CompressATwentyMessageSession() {
        val live = live()
        val id = live.newSession("anDroid live slash compress").sessionId
        repeat(20) { n -> record(live, id, "Compress note $n: the number is ${n * 7}.") }
        // The daemon acknowledges the last add before load_session can return it, and the chat loads only once.
        awaitStored(live, id, "Compress note 19")
        val chat = live.chat(id)
        var removed: Int? = null
        live.screenshot(compose, "slash-compress", prepare = {
            ready(chat)
            waitUntil(LOAD_MS) { count("Compress note 19", substring = true) > 0 }
            type("/compress Keep every number.")
            send()
            waitUntil(TURN_MS) {
                removed = texts().firstNotNullOfOrNull { COMPRESSED.find(it)?.groupValues?.get(1)?.toInt() }
                removed != null || chat.state.value.items.any { it is TranscriptItem.Error }
            }
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        val errors = chat.state.value.items.filterIsInstance<TranscriptItem.Error>().map { it.message }
        println("LIVE lane 3 removedCount=$removed errors=$errors")
        assertEquals(emptyList<String>(), errors)
        assertTrue("removedCount was $removed", (removed ?: 0) > 0)
    }

    @Test
    fun lane04ContextOpensWithLiveNumbers() {
        val live = live()
        val id = live.newSession("anDroid live slash context").sessionId
        val chat = live.chat(id)
        var summary: MatchResult? = null
        live.screenshot(compose, "slash-context", prepare = {
            ready(chat)
            type("/context")
            send()
            waitUntil(LOAD_MS) {
                summary = texts().firstNotNullOfOrNull { CONTEXT_SUMMARY.find(it) }
                summary != null
            }
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        val raw = live.raw("daemon.get_context_breakdown", buildJsonObject { put("sessionId", id) })
        val used = raw.getValue("usedTokens").jsonPrimitive.long
        val budget = raw.getValue("contextBudget").jsonPrimitive.long
        val (shownUsed, shownBudget) = summary!!.destructured
        println("LIVE lane 4 shown=${summary!!.value} rawUsed=$used rawBudget=$budget")
        assertEquals(1, count("Context Usage"))
        assertTrue("used $shownUsed is not $used", near(shownUsed, used))
        assertTrue("budget $shownBudget is not $budget", near(shownBudget, budget))
    }

    @Test
    fun lane05RenameRetitlesTheSession() {
        val live = live()
        val id = live.newSession("anDroid live slash rename").sessionId
        // The daemon leaves a session with no messages out of list_available_sessions.
        record(live, id, "Rename note")
        val chat = live.chat(id)
        live.screenshot(compose, "slash-rename", prepare = {
            ready(chat)
            type("/rename $PROBE_TITLE")
            send()
            waitUntil(LOAD_MS) { listedTitle(live, id) == PROBE_TITLE }
            waitForIdle()
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        val listed = listedTitle(live, id)
        println("LIVE lane 5 listedTitle=$listed header=${count(PROBE_TITLE)}")
        assertEquals(PROBE_TITLE, listed)
        assertTrue(count(PROBE_TITLE) > 0)
    }

    @Test
    fun lane06ForkOpensANewSessionWithTheOldMessages() {
        val live = live()
        val id = live.newSession("anDroid live slash fork").sessionId
        val forks = mutableListOf<String>()
        cleanups += { forks.forEach { archive(live, it) } }
        record(live, id, FORK_NOTE)
        val original = live.chat(id)
        var chat by mutableStateOf(original)
        live.screenshot(compose, "slash-fork", prepare = {
            ready(original)
            waitUntil(LOAD_MS) { count(FORK_NOTE) > 0 }
            type("/fork")
            send()
            waitUntil(LOAD_MS) { forks.isNotEmpty() }
            waitUntil(LOAD_MS) { chat.sessionId == forks.single() && chat.status.value == ChatStatus.Ready && count(FORK_NOTE) > 0 }
        }) {
            ChatScreen(chat, "Live slash", onBack = {}, onOpenSession = { forked ->
                forks += forked.sessionId
                chat = live.chat(forked.sessionId)
            })
        }
        val stored = live.rawLoadSession(forks.single()).getValue("session").jsonObject.getValue("messages").toString()
        println("LIVE lane 6 original=$id forked=$forks shownInFork=${count(FORK_NOTE)} storedInFork=${stored.contains(FORK_NOTE)}")
        assertTrue(forks.single() != id)
        assertTrue("the fork does not hold the old message", stored.contains(FORK_NOTE))
    }

    @Test
    fun lane07RenameWithoutATitleSendsNothing() {
        val live = live()
        val title = "anDroid live slash rename empty"
        val id = live.newSession(title).sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "slash-rename-empty", prepare = {
            ready(chat)
            type("/rename")
            send()
            waitUntil(LOAD_MS) { count(RENAME_HINT) > 0 }
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        Thread.sleep(QUIET_MS)
        val session = live.rawLoadSession(id).getValue("session").jsonObject
        val storedTitle = session["title"]?.jsonPrimitive?.content
        val messages = session.getValue("messages").jsonArray.size
        println("LIVE lane 7 hint=${count(RENAME_HINT)} storedTitle=$storedTitle messages=$messages draftKept=${count("/rename")}")
        assertEquals(title, storedTitle)
        assertEquals("a message went out", 0, messages)
    }

    @Test
    fun lane08AQueryWithNoMatchSaysSo() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live slash empty").sessionId)
        live.screenshot(compose, "slash-empty", prepare = {
            ready(chat)
            type("/zzz")
            waitUntil(LOAD_MS) { count("No commands found") > 0 }
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        println("LIVE lane 8 empty=${count("No commands found")} groups=${GROUPS.associateWith { count(it) }}")
        assertEquals(1, count("No commands found"))
        COMMAND_GROUPS.forEach { assertEquals(it, 0, count(it)) }
    }

    @Test
    fun lane09ASlashInsideASentenceOpensNoMenu() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live slash midline").sessionId)
        live.screenshot(compose, "slash-midline", prepare = {
            ready(chat)
            type("/")
            waitUntil(LOAD_MS) { menuFilled() }
            type("see /greet")
            Thread.sleep(QUIET_MS)
            waitForIdle()
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        println("LIVE lane 9 greetRows=${count("/greet")} groups=${GROUPS.associateWith { count(it) }}")
        assertEquals(0, count("/greet"))
        COMMAND_GROUPS.forEach { assertEquals(it, 0, count(it)) }
    }

    @Test
    fun lane10ASkillRunsOnTheMachine() {
        val live = live()
        val id = live.newSession("anDroid live slash skill").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "slash-skill", prepare = {
            ready(chat)
            type("/probe")
            waitUntil(LOAD_MS) { count("/probe-skill") > 0 }
            type("/probe-skill")
            send()
            waitForReply(chat) { it.contains(SKILL_REPLY) }
        }) { ChatScreen(chat, "Live slash", onBack = {}) }
        val stored = live.rawLoadSession(id).getValue("session").jsonObject.getValue("messages").toString()
        println("LIVE lane 10 replies=${replies(chat)} storedMentionsSkill=${stored.contains("probe-skill")}")
        assertTrue("the reply was ${replies(chat)}", replies(chat).any { it.contains(SKILL_REPLY) })
    }

    private fun hasSlashMenu(): Boolean {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return context.resources.getIdentifier("slash_empty", "string", context.packageName) != 0
    }

    /** A user message stored without a turn. */
    private fun record(live: LiveDaemon, id: String, text: String) {
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, text, skipAgentLoop = true)) }
    }

    private fun awaitStored(live: LiveDaemon, id: String, text: String) {
        val deadline = System.currentTimeMillis() + LOAD_MS
        while (!live.rawLoadSession(id).getValue("session").jsonObject.getValue("messages").toString().contains(text)) {
            check(System.currentTimeMillis() < deadline) { "the daemon never stored \"$text\"" }
            Thread.sleep(250)
        }
    }

    private fun archive(live: LiveDaemon, id: String) {
        runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true)) }
    }

    private fun listedTitle(live: LiveDaemon, id: String) = runBlocking {
        live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 50)).sessions
    }.firstOrNull { it.sessionId == id }?.title?.value

    private fun replies(chat: ChatController) = chat.state.value.items.filterIsInstance<TranscriptItem.AssistantText>().map { it.text }

    private fun ComposeContentTestRule.ready(chat: ChatController) = waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }

    private fun ComposeContentTestRule.type(text: String) {
        onNode(hasSetTextAction()).performTextReplacement(text)
        waitForIdle()
    }

    private fun ComposeContentTestRule.send() {
        onNodeWithContentDescription("Send").performClick()
        waitForIdle()
    }

    private fun ComposeContentTestRule.waitForReply(chat: ChatController, matches: (String) -> Boolean) = waitUntil(TURN_MS) {
        val state = chat.state.value
        !state.working && state.items.any { it is TranscriptItem.AssistantText && matches(it.text) }
    }

    private fun menuFilled() = count("/compress") > 0 && count("Loading commands...") == 0

    /** Scrolls the command menu to [text]; false when the menu has no such row. */
    private fun inMenu(text: String) = runCatching {
        compose.onNode(hasScrollToIndexAction() and !hasTestTag(TRANSCRIPT_TAG)).performScrollToNode(hasText(text))
    }.isSuccess && count(text) > 0

    private fun count(text: String, substring: Boolean = false) =
        compose.onAllNodes(hasText(text, substring = substring), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun texts() = compose.onAllNodes(hasText("", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
        .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    /** Whether desktop's compact count [shown], such as 12.3K, is [tokens] to the shown precision. */
    private fun near(shown: String, tokens: Long): Boolean {
        val unit = when (shown.last()) {
            'K' -> 1e3
            'M' -> 1e6
            'B' -> 1e9
            else -> 1.0
        }
        val value = (if (unit == 1.0) shown else shown.dropLast(1)).toDouble() * unit
        return abs(value - tokens) <= unit / 20
    }

    private companion object {
        const val GREET_COMMAND = "---\ndescription: Say hi\nargument-hint: <name>\n---\nReply with exactly: Hi, \$ARGUMENTS.\n"
        const val PROBE_SKILL = "---\nname: probe-skill\ndescription: Replies with the word skillran\n---\nReply with exactly the word skillran and nothing else.\n"
        const val GREET_REPLY = "Hi, Bob"
        const val SKILL_REPLY = "skillran"
        const val PROBE_TITLE = "Probe title"
        const val FORK_NOTE = "Fork note: the old message the fork keeps"
        const val RENAME_HINT = "Add a title, for example /rename My Title"
        val COMMAND_GROUPS = listOf("Built-in commands", "Custom commands")

        // The composer has no Skills chip, so an exact "Skills" is the group header.
        val GROUPS = COMMAND_GROUPS + "Skills"
        val COMPRESSED = Regex("""Compressed (\d+) messages?\.""")
        val CONTEXT_SUMMARY = Regex("""^(\S+)/(\S+) tokens \(\S+\) · compaction at \S+$""")
        const val QUIET_MS = 3_000L
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
    }
}
