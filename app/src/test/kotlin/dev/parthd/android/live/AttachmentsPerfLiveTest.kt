package dev.parthd.android.live

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import dev.parthd.android.chat.Attachment
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.encodeImage
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID

/** The photo half of P21's perf probe; the text round trip is in [TextSendLiveTest] so trunk can run it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class AttachmentsPerfLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null

    @After
    fun tearDown() {
        opened?.close()
    }

    @Test
    fun encodeAndPhotoEcho() {
        val live = LiveDaemon().also { opened = it }
        val photo = cameraPhoto(4000, 3000)
        val encodeMs = (1..10).map {
            val start = System.nanoTime()
            checkNotNull(encodeImage(photo))
            (System.nanoTime() - start) / 1_000_000.0
        }
        val encoded = checkNotNull(encodeImage(photo))
        val id = live.newSession("anDroid live photo echo").sessionId
        val chat = live.chat(id)
        val echoMs = mutableListOf<Double>()
        var frame = 0
        compose.setContent { ChatScreen(chat, "Live perf", onBack = {}) }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        repeat(5) { n ->
            val image = Attachment.Image(UUID.randomUUID().toString(), encoded.jpeg, encoded.width, encoded.height, encoded.thumbnail)
            val text = "Photo $n. Reply with the word ok."
            frame = frameBytes(id, text, listOf(image))
            chat.addAttachments(listOf(image))
            compose.onNode(hasSetTextAction()).performTextReplacement(text)
            compose.waitForIdle()
            val start = System.nanoTime()
            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitUntil(ECHO_MS) {
                chat.state.value.items.any { it is TranscriptItem.UserMessage && it.text == text && !it.pending && it.images.isNotEmpty() }
            }
            echoMs += (System.nanoTime() - start) / 1_000_000.0
            compose.waitUntil(TURN_MS) { !chat.state.value.working }
        }
        println("LIVE perf encodeMs=${encodeMs.map { "%.0f".format(it) }} frameBytes=$frame photoEchoMs=${echoMs.map { "%.0f".format(it) }}")
        assertTrue("encoding took ${encodeMs.max()} ms", encodeMs.max() <= 2_000)
        assertTrue("the frame is $frame bytes", frame <= 1_500_000)
        assertTrue("an echo took ${echoMs.max()} ms", echoMs.max() <= ECHO_MS)
    }

    /** Encoding after 300 warmups, timed over 100 runs, so the JIT is out of the number. */
    @Test
    fun encodeSteady() {
        LiveDaemon().also { opened = it }
        val photo = cameraPhoto(4000, 3000)
        repeat(300) { checkNotNull(encodeImage(photo)) }
        val times = (1..100).map {
            val start = System.nanoTime()
            checkNotNull(encodeImage(photo))
            (System.nanoTime() - start) / 1_000_000.0
        }.sorted()
        println("LIVE perf encodeSteadyMs median=${"%.0f".format((times[49] + times[50]) / 2)} max=${"%.0f".format(times.last())} runs=${times.size}")
        assertTrue("encoding took ${times.last()} ms", times.last() <= 2_000)
    }

    private companion object {        const val LOAD_MS = 30_000L
        const val ECHO_MS = 10_000L
        const val TURN_MS = 180_000L
    }
}
