package dev.parthd.android.live

import android.graphics.Color
import dev.parthd.android.chat.Attachment
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.encodeImage
import dev.parthd.protocol.ConnectionTrace
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.FrameDirection
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Messages queued behind a running turn against a real daemon, run with
 * `scripts/live-lanes.sh run <port> '*QueuedStopLiveTest*'`. Each lane prints the frames the daemon
 * sent about the queue, so the trail records their exact shape.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QueuedStopLiveTest {
    private var opened: LiveDaemon? = null
    private val frames = ConcurrentLinkedQueue<Pair<FrameDirection, String>>()

    @After
    fun tearDown() {
        opened?.close()
    }

    private fun live() = LiveDaemon(trace = { if (it is ConnectionTrace.Frame) frames += it.direction to it.text }).also { opened = it }

    @Test
    fun stopGivesAQueuedMessageAndItsPhotoBackToTheComposer() = runBlocking {
        val live = live()
        val id = live.newSession("anDroid live queued stop").sessionId
        val chat = busy(live, id, seconds = 90)
        val encoded = checkNotNull(encodeImage(photo(Color.RED, Color.BLUE)))
        val image = Attachment.Image(UUID.randomUUID().toString(), encoded.jpeg, encoded.width, encoded.height, encoded.thumbnail)
        val requestId = queue(chat, QUEUED, image)
        println("LIVE queued load before stop: ${queuedMessages(live, id)}")

        val back = async { withTimeoutOrNull(STOP_MS) { chat.restoredDrafts.first { it.isNotEmpty() }; chat.takeRestoredDraft()?.text } }
        chat.stop()
        val text = back.await()
        val emptied = withTimeoutOrNull(STOP_MS) { chat.state.first { it.queued.isEmpty() } } != null
        withTimeoutOrNull(STOP_MS) { chat.state.first { !it.working } }
        delay(1_000)
        printQueueFrames()
        println("LIVE queued load after stop: ${queuedMessages(live, id)}")
        println("LIVE queued stop requestId=$requestId back=$text emptied=$emptied draft=${chat.draft.value.items.map { it.id }} image=${image.id}")

        assertEquals(QUEUED, text)
        assertEquals("the queued strip still shows ${chat.state.value.queued.map { it.text }}", true, emptied)
        assertEquals(listOf(image.id), chat.draft.value.items.map { it.id })
    }

    /** Bytes that are not a picture, so the daemon cannot prepare the queued message when its turn comes. */
    @Test
    fun aQueuedMessageWhosePhotoCannotBePreparedComesBack() = runBlocking {
        val live = live()
        val id = live.newSession("anDroid live queued hand back").sessionId
        val chat = busy(live, id, seconds = 10)
        val broken = Attachment.Image(UUID.randomUUID().toString(), ByteArray(4096) { (it * 7).toByte() }, 640, 480, byteArrayOf())
        val requestId = queue(chat, HANDED_BACK, broken)

        val back = withTimeoutOrNull(TURN_MS) { chat.restoredDrafts.first { it.isNotEmpty() }; chat.takeRestoredDraft()?.text }
        val emptied = withTimeoutOrNull(STOP_MS) { chat.state.first { it.queued.isEmpty() } } != null
        withTimeoutOrNull(TURN_MS) { chat.state.first { !it.working } }
        delay(1_000)
        printQueueFrames()
        println("LIVE queued hand back requestId=$requestId back=$back emptied=$emptied draft=${chat.draft.value.items.map { it.id }} image=${broken.id}")

        assertEquals(HANDED_BACK, back)
        assertEquals("the queued strip still shows ${chat.state.value.queued.map { it.text }}", true, emptied)
        assertEquals(listOf(broken.id), chat.draft.value.items.map { it.id })
    }

    /** A chat whose turn runs `sleep` for [seconds], with autonomy high so the command runs without asking. */
    private suspend fun busy(live: LiveDaemon, id: String, seconds: Int): ChatController {
        live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, autonomyLevel = "high"))
        val chat = live.chat(id)
        withTimeout(LOAD_MS) { chat.status.first { it == ChatStatus.Ready } }
        check(chat.send("Run the shell command `sleep $seconds` with your Execute tool, then reply with the word done."))
        withTimeout(TURN_MS) { chat.state.first { it.workingState == "executing_tool" } }
        return chat
    }

    /** Sends [text] with [image] during the turn and waits for the daemon to accept it, returning the call's JSON-RPC id. */
    private suspend fun queue(chat: ChatController, text: String, image: Attachment.Image): String {
        check(chat.send(text, listOf(image)))
        withTimeout(LOAD_MS) { chat.state.first { state -> state.queued.any { it.text == text } } }
        return withTimeout(LOAD_MS) {
            var accepted = acceptedSend(text)
            while (accepted == null) {
                delay(50)
                accepted = acceptedSend(text)
            }
            accepted
        }
    }

    private fun acceptedSend(text: String): String? {
        val requestId = frames.filter { it.first == FrameDirection.Up }.map { json(it.second) }
            .firstOrNull { it["method"]?.jsonPrimitive?.content == "daemon.add_user_message" && it["params"]?.jsonObject?.get("text")?.jsonPrimitive?.content == text }
            ?.get("id")?.jsonPrimitive?.content ?: return null
        return requestId.takeIf { frames.any { it.first == FrameDirection.Down && json(it.second)["id"]?.jsonPrimitive?.content == requestId } }
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    /** Every frame the daemon sent about the queue, the working state and turn frames around them, and its answers to a Stop, in order. */
    private fun printQueueFrames() {
        val interrupts = frames.filter { it.first == FrameDirection.Up }.map { json(it.second) }
            .filter { it["method"]?.jsonPrimitive?.content == "daemon.interrupt_session" }
            .mapNotNull { it["id"]?.jsonPrimitive?.content }
        frames.filter { it.first == FrameDirection.Down }.map { it.second }
            .filter { frame -> "queued_message" in frame || "droid_working_state_changed" in frame || "agent_turn_completed" in frame || interrupts.any { "\"$it\"" in frame } }
            .forEach { println("LIVE frame ${shortened(it)}") }
    }

    private fun queuedMessages(live: LiveDaemon, id: String): String =
        runCatching { shortened(live.rawLoadSession(id)["queuedMessages"].toString()) }.getOrElse { "load failed: ${it.message}" }

    private fun shortened(text: String) = text.replace(Regex("\"([^\"]{200})[^\"]+\"")) { "\"${it.groupValues[1]}...\"" }

    private companion object {
        const val QUEUED = "Queued while the sleep runs"
        const val HANDED_BACK = "Queued with a broken photo"
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
        const val STOP_MS = 30_000L
    }
}
