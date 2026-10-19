package dev.parthd.android.live

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A text-only send, the half of a regression lane that trunk can run too: this class uses only
 * what trunk has, so it is copied unchanged into a trunk worktree to compare the two.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class TextSendLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null

    @After
    fun tearDown() {
        opened?.close()
    }

    @Test
    fun aTextSendGetsItsReply() {
        val live = LiveDaemon().also { opened = it }
        val chat = live.chat(live.newSession("anDroid live text send").sessionId)
        live.screenshot(compose, "text-send", prepare = {
            waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
            onNode(hasSetTextAction()).performTextReplacement("Reply with exactly the word pong.")
            onNode(hasContentDescription("Send")).performClick()
            waitUntil(TURN_MS) { !chat.state.value.working && chat.state.value.items.any { it is TranscriptItem.AssistantText } }
        }) { ChatScreen(chat, "Live text", onBack = {}) }
        val reply = chat.state.value.items.filterIsInstance<TranscriptItem.AssistantText>().last().text
        println("LIVE text send reply=$reply")
        assertTrue("the reply was $reply", reply.contains("pong", ignoreCase = true))
    }

    /** Perf baseline: 10 `skipAgentLoop` sends, each timed from the call to the daemon's answer. */
    @Test
    fun textRoundTrip() {
        val live = LiveDaemon().also { opened = it }
        val id = live.newSession("anDroid live text round trip").sessionId
        val times = (1..10).map { n ->
            val start = System.nanoTime()
            runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, "Round trip $n", skipAgentLoop = true)) }
            (System.nanoTime() - start) / 1_000_000.0
        }
        println("LIVE perf textRoundTripMs=${times.map { "%.1f".format(it) }} median=${"%.1f".format(times.sorted().let { (it[4] + it[5]) / 2 })}")
    }

    private companion object {
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
    }
}
