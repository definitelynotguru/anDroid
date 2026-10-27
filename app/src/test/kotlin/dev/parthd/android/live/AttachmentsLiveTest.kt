package dev.parthd.android.live

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.content.res.Configuration
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import dev.parthd.android.chat.Attachment
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DocumentKind
import dev.parthd.android.chat.PickedFile
import dev.parthd.android.chat.SkipReason
import dev.parthd.android.chat.Skipped
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.encodeImage
import dev.parthd.android.chat.fileSources
import dev.parthd.android.chat.imageSources
import dev.parthd.android.chat.modelLabel
import dev.parthd.protocol.AddUserMessageParams
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.random.Random

/**
 * Attachments against a real daemon, run with `scripts/live-lanes.sh run <port> '*AttachmentsLiveTest*'`.
 * The system pickers cannot open under Robolectric, so lanes hand the controller what a picker
 * returns and drive the rest through the chat screen. Each lane checks what the daemon stored or
 * the model answered, so a pass is not vacuous. The trunk half of lane 1 is in [TextSendLiveTest].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class AttachmentsLiveTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    private var opened: LiveDaemon? = null

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        opened?.close()
    }

    @Test
    fun lane01APhotoGetsAThumbnailAndADescription() {
        val live = live()
        val id = live.newSession("anDroid live attach photo").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "attach-photo", prepare = {
            ready(chat)
            attach(chat, picked("halves.jpg", "image/jpeg", photo(Color.RED, Color.BLUE)))
            type(COLORS_QUESTION)
            send()
            waitForReply(chat)
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        val reply = replies(chat).last().lowercase()
        val blocks = storedUserBlocks(live, id)
        println("LIVE lane 1 reply=$reply storedTypes=${blocks.map { it.type() }} thumbnails=${count("Attached image 1")}")
        assertTrue("the daemon stored no image: ${blocks.map { it.type() }}", blocks.any { it.type() == "image" })
        assertTrue("the bubble shows no thumbnail", count("Attached image 1") > 0)
        assertTrue("the reply does not name the colors: $reply", "red" in reply && "blue" in reply)
    }

    @Test
    fun lane02ATextFileIsStoredWithItsNameAndQuoted() {
        val live = live()
        val id = live.newSession("anDroid live attach text").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "attach-text", prepare = {
            ready(chat)
            attach(chat, picked(TEXT_NAME, "text/plain", "The secret word is $SECRET_WORD.\n".toByteArray()))
            type("What is the secret word in the attached file? Reply with the word only.")
            send()
            waitForReply(chat)
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        val document = storedUserBlocks(live, id).firstOrNull { it.type() == "document" }
        val name = document?.source()?.get("name")?.jsonPrimitive?.content
        val reply = replies(chat).last()
        println("LIVE lane 2 storedName=$name reply=$reply")
        assertEquals(TEXT_NAME, name)
        assertTrue("the reply was $reply", reply.contains(SECRET_WORD, ignoreCase = true))
    }

    @Test
    fun lane03APdfIsStoredAsAPdfAndShownByName() {
        val live = live()
        val id = live.newSession("anDroid live attach pdf").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "attach-pdf", prepare = {
            ready(chat)
            attach(chat, picked(PDF_NAME, "application/pdf", pdf("Pelican report")))
            type("What is the title of the attached PDF?")
            send()
            waitForReply(chat)
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        val mediaType = storedUserBlocks(live, id).firstOrNull { it.type() == "document" }?.source()?.get("mediaType")?.jsonPrimitive?.content
        val reply = replies(chat).last()
        println("LIVE lane 3 storedMediaType=$mediaType chip=${count(PDF_NAME)} reply=$reply")
        assertEquals("application/pdf", mediaType)
        assertTrue("no chip names $PDF_NAME", count(PDF_NAME) > 0)
        assertTrue("the reply was $reply", reply.contains("Pelican report", ignoreCase = true))
    }

    @Test
    fun lane04TheEleventhAttachmentIsRefused() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live attach cap").sessionId)
        live.screenshot(compose, "attach-cap", prepare = {
            ready(chat)
            chat.attach(List(11) { n -> picked("shot$n.jpg", "image/jpeg", photo(Color.rgb(n * 20, 80, 160), Color.WHITE)) })
            waitUntil(LOAD_MS) { chat.draft.value.skipped != null }
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        val draft = chat.draft.value
        println("LIVE lane 4 attached=${draft.items.size} skipped=${draft.skipped} line=${count(CAP_LINE)}")
        assertEquals(10, draft.items.size)
        assertEquals(1, count(CAP_LINE))
    }

    @Test
    fun lane05ASixMegabytePdfIsSkippedAsTooLarge() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live attach too large").sessionId)
        val big = pdf("Big report").copyOf(6 * 1024 * 1024)
        live.screenshot(compose, "attach-too-large", prepare = {
            ready(chat)
            chat.attach(listOf(picked("big.pdf", "application/pdf", big)))
            waitUntil(LOAD_MS) { chat.draft.value.skipped != null }
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        println("LIVE lane 5 attached=${chat.draft.value.items.size} skipped=${chat.draft.value.skipped} line=${count(TOO_LARGE_LINE)}")
        assertEquals(0, chat.draft.value.items.size)
        assertEquals(1, count(TOO_LARGE_LINE))
    }

    @Test
    fun lane06SendDimsOnAModelWithoutImageSupport() {
        val live = live()
        val id = live.newSession("anDroid live attach no images").sessionId
        val chat = live.chat(id)
        var reason = ""
        live.screenshot(compose, "attach-no-images", prepare = {
            ready(chat)
            waitUntil(LOAD_MS) { chat.models.value.any { it.id == NO_IMAGES_MODEL } && chat.state.value.settings != null }
            val model = chat.models.value.first { it.id == NO_IMAGES_MODEL }
            check(model.noImageSupport) { "$NO_IMAGES_MODEL now reads images" }
            chat.setModel(model)
            waitUntil(LOAD_MS) { chat.state.value.settings?.modelId == NO_IMAGES_MODEL }
            reason = "${modelLabel(NO_IMAGES_MODEL, chat.models.value)} can't read images. Remove them or pick another model."
            attach(chat, picked("halves.jpg", "image/jpeg", photo(Color.RED, Color.BLUE)))
            type(COLORS_QUESTION)
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        println("LIVE lane 6 model=${chat.state.value.settings?.modelId} reason=$reason shown=${count(reason)}")
        assertEquals(1, count(reason))
        compose.onNode(hasContentDescription("Send") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, reason)).assertIsNotEnabled()
        assertEquals("a message went out", 0, storedUserBlocks(live, id).size)
    }

    /**
     * droid 0.244 still accepts a message after `close_session` or `archive_session` (measured), and
     * drops a frame of 16 MiB or more with the connection. The composer holds a draft that would not
     * fit, so the lane takes the draft itself and sends it through the controller with an oversized
     * file, the one refusal the daemon gives a ready session. The restored draft drops that file as
     * too large and keeps the picks, and the composer gets the text back.
     */
    @Test
    fun lane07ARefusedSendPutsTheTextAndTheAttachmentsBack() {
        val live = live()
        val id = live.newSession("anDroid live attach refused").sessionId
        val chat = live.chat(id)
        val text = "This send is refused"
        val oversized = Attachment.Document(UUID.randomUUID().toString(), "oversized.txt", DocumentKind.Text, ByteArray(17 * 1024 * 1024) { 'a'.code.toByte() })
        live.screenshot(compose, "attach-refused", prepare = {
            ready(chat)
            attach(chat, picked("halves.jpg", "image/jpeg", photo(Color.RED, Color.BLUE)), picked(TEXT_NAME, "text/plain", "kept".toByteArray()))
            val taken = chat.draft.value.items
            taken.forEach { chat.removeAttachment(it.id) }
            check(chat.send(text, taken + oversized)) { "the send did not go out" }
            waitUntil(TURN_MS) { chat.draft.value.items.size == 2 && composerText() == text }
            waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        val stored = storedUserBlocks(live, id)
        println("LIVE lane 7 draft=${chat.draft.value.items.map { it::class.simpleName }} text=${composerText()} errors=${errors(chat)} storedBlocks=${stored.size}")
        assertEquals(text, composerText())
        assertEquals(listOf("Image", "Document"), chat.draft.value.items.map { it::class.simpleName })
        assertEquals(Skipped("oversized.txt", SkipReason.OverBudget), chat.draft.value.skipped)
        assertEquals("the daemon stored the refused message", 0, stored.size)
    }

    @Test
    fun lane08RemovingTheSecondOfThreeImagesSendsTheOthers() {
        val live = live()
        val id = live.newSession("anDroid live attach remove").sessionId
        val chat = live.chat(id)
        live.screenshot(compose, "attach-remove", prepare = {
            ready(chat)
            attach(
                chat,
                picked("red.jpg", "image/jpeg", photo(Color.RED, Color.RED)),
                picked("blue.jpg", "image/jpeg", photo(Color.BLUE, Color.BLUE)),
                picked("green.jpg", "image/jpeg", photo(Color.GREEN, Color.GREEN)),
            )
            onNodeWithContentDescription("Remove image 2").performClick()
            waitUntil(LOAD_MS) { chat.draft.value.items.size == 2 }
            type("Name the single color of each attached image, in order, one word each.")
            send()
            waitForReply(chat)
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        val images = storedUserBlocks(live, id).count { it.type() == "image" }
        val reply = replies(chat).joinToString(" ").lowercase()
        println("LIVE lane 8 storedImages=$images reply=$reply")
        assertEquals(2, images)
        assertTrue("the reply was $reply", "red" in reply && "green" in reply && "blue" !in reply)
    }

    /** The relay needs the operator's `droid daemon --remote-access`, so this runs on the lane's local daemon. */
    @Test
    fun lane09ATwelveMegapixelPhotoArrivesAndItsFrameSizeIsLogged() {
        val live = live()
        val id = live.newSession("anDroid live attach large photo").sessionId
        val chat = live.chat(id)
        val encoded = checkNotNull(encodeImage(cameraPhoto(4000, 3000)))
        val image = Attachment.Image(UUID.randomUUID().toString(), encoded.jpeg, encoded.width, encoded.height, encoded.thumbnail)
        val frame = frameBytes(id, COLORS_QUESTION, listOf(image))
        live.screenshot(compose, "attach-relay", prepare = {
            ready(chat)
            chat.addAttachments(listOf(image))
            type(COLORS_QUESTION)
            send()
            waitForReply(chat)
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        val stored = storedUserBlocks(live, id).count { it.type() == "image" }
        println("LIVE lane 9 transport=local size=${encoded.width}x${encoded.height} frameBytes=$frame storedImages=$stored")
        assertEquals(1, stored)
        assertTrue("the frame is $frame bytes", frame <= MAX_FRAME_BYTES)
    }

    /**
     * Robolectric's `setQualifiers` recreates the activity under `createComposeRule` and leaves no
     * compose host, so the lane drops all composition state, as a recreation does, under a landscape
     * configuration, and keeps the controller, as the app does.
     */
    @Test
    fun lane10TheStripKeepsItsItemsThroughARotation() {
        val live = live()
        val chat = live.chat(live.newSession("anDroid live attach rotate").sessionId)
        var generation by mutableIntStateOf(0)
        var landscape by mutableStateOf(false)
        var before = 0
        live.screenshot(compose, "attach-rotate", prepare = {
            ready(chat)
            attach(chat, picked("halves.jpg", "image/jpeg", photo(Color.RED, Color.BLUE)), picked(TEXT_NAME, "text/plain", "kept".toByteArray()))
            before = count("Attached image 1") + count(TEXT_NAME)
            landscape = true
            generation++
            waitForIdle()
        }) {
            key(generation) {
                val base = LocalConfiguration.current
                val config = if (!landscape) base else Configuration(base).apply {
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                    screenWidthDp = base.screenHeightDp
                    screenHeightDp = base.screenWidthDp
                }
                CompositionLocalProvider(LocalConfiguration provides config) { ChatScreen(chat, "Live attach", onBack = {}) }
            }
        }
        val after = count("Attached image 1") + count(TEXT_NAME)
        println("LIVE lane 10 before=$before after=$after draft=${chat.draft.value.items.size}")
        assertEquals(2, before)
        assertEquals(2, after)
        assertEquals(2, chat.draft.value.items.size)
    }

    /** The daemon hands a model without PDF support a placeholder, so the composer holds the PDF back. */
    @Test
    fun lane11SendDimsForAPdfOnAModelThatCannotReadPdfs() {
        val live = live()
        val id = live.newSession("anDroid live attach no pdfs").sessionId
        val chat = live.chat(id)
        var reason = ""
        live.screenshot(compose, "attach-no-pdfs", prepare = {
            ready(chat)
            waitUntil(LOAD_MS) { chat.models.value.any { it.id == NO_PDFS_MODEL } && chat.state.value.settings != null }
            val model = chat.models.value.first { it.id == NO_PDFS_MODEL }
            check(!model.supportsPDFs) { "$NO_PDFS_MODEL now reads PDFs" }
            chat.setModel(model)
            waitUntil(LOAD_MS) { chat.state.value.settings?.modelId == NO_PDFS_MODEL }
            reason = "${modelLabel(NO_PDFS_MODEL, chat.models.value)} can't read PDFs. Remove them or pick another model."
            attach(chat, picked(PDF_NAME, "application/pdf", pdf("Pelican report")))
            type("What is the title of the attached PDF?")
        }) { ChatScreen(chat, "Live attach", onBack = {}) }
        println("LIVE lane 11 model=${chat.state.value.settings?.modelId} pdfFalse=${chat.models.value.filter { !it.supportsPDFs }.map { it.id }} reason=$reason shown=${count(reason)}")
        assertEquals(1, count(reason))
        compose.onNode(hasContentDescription("Send") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, reason)).assertIsNotEnabled()
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        assertEquals("a message went out", 0, storedUserBlocks(live, id).size)
    }

    /** A paste takes the composer's queued path: the screen hands the Uri to the controller, which reads it later. */
    @Test
    fun lane12APastedPictureGoesThroughTheQueueAndTheTurnTakesIt() {
        val live = live()
        val id = live.newSession("anDroid live paste photo").sessionId
        val chat = live.chat(id)
        // No extension and a file Uri, so the resolver gives no type and the paste's own type must stand in.
        val shot = File(folder.root, "pasted-shot").apply { writeBytes(photo(Color.RED, Color.BLUE)) }
        lateinit var context: Context
        live.screenshot(compose, "paste-photo", prepare = {
            ready(chat)
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData(ClipDescription("Screenshot", arrayOf("image/jpeg")), ClipData.Item(Uri.fromFile(shot))))
            onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
            waitUntil(LOAD_MS) { chat.draft.value.pending == 0 && (chat.draft.value.items.isNotEmpty() || chat.draft.value.skipped != null) }
            waitForIdle()
            type(COLORS_QUESTION)
            send()
            waitForReply(chat)
        }) {
            context = LocalContext.current
            ChatScreen(chat, "Live paste", onBack = {})
        }
        val reply = replies(chat).lastOrNull().orEmpty().lowercase()
        val blocks = storedUserBlocks(live, id)
        println("LIVE lane 12 reply=$reply storedTypes=${blocks.map { it.type() }} errors=${errors(chat)} skipped=${chat.draft.value.skipped}")
        assertEquals(emptyList<String>(), errors(chat))
        assertTrue("the daemon stored no image: ${blocks.map { it.type() }}", blocks.any { it.type() == "image" })
        assertTrue("the reply does not name the colors: $reply", "red" in reply && "blue" in reply)
    }
    private fun picked(name: String, type: String, bytes: ByteArray) = PickedFile(name, type, bytes.size.toLong()) { bytes }

    private fun ComposeContentTestRule.attach(chat: ChatController, vararg files: PickedFile) {
        val target = chat.draft.value.items.size + files.size
        chat.attach(files.toList())
        waitUntil(LOAD_MS) { chat.draft.value.items.size == target }
        waitForIdle()
    }

    private fun storedUserBlocks(live: LiveDaemon, id: String): List<JsonObject> =
        live.rawLoadSession(id).getValue("session").jsonObject.getValue("messages").jsonArray
            .map { it.jsonObject }
            .filter { it["role"]?.jsonPrimitive?.content == "user" }
            .flatMap { (it["content"] as? JsonArray).orEmpty().map { block -> block.jsonObject } }

    private fun JsonObject.type() = get("type")?.jsonPrimitive?.content

    private fun JsonObject.source() = get("source") as? JsonObject

    private fun replies(chat: ChatController) = chat.state.value.items.filterIsInstance<TranscriptItem.AssistantText>().map { it.text }

    private fun errors(chat: ChatController) = chat.state.value.items.filterIsInstance<TranscriptItem.Error>().map { it.message }

    private fun ComposeContentTestRule.ready(chat: ChatController) = waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }

    private fun ComposeContentTestRule.type(text: String) {
        onNode(hasSetTextAction()).performTextReplacement(text)
        waitForIdle()
    }

    private fun ComposeContentTestRule.send() {
        onNode(hasContentDescription("Send")).performClick()
        waitForIdle()
    }

    private fun ComposeContentTestRule.waitForReply(chat: ChatController) = waitUntil(TURN_MS) {
        val state = chat.state.value
        !state.working && (state.items.any { it is TranscriptItem.AssistantText } || state.items.any { it is TranscriptItem.Error })
    }

    private fun composerText() = compose.onNode(hasSetTextAction()).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    private fun count(text: String) = compose.onAllNodes(hasText(text) or hasContentDescription(text), useUnmergedTree = true).fetchSemanticsNodes().size

    private companion object {
        const val COLORS_QUESTION = "The attached image has a top half and a bottom half. Name the color of each half in one word each."
        const val NO_IMAGES_MODEL = "glm-5.3"
        const val NO_PDFS_MODEL = "glm-5.3-flash"
        const val TEXT_NAME = "secret.txt"
        const val SECRET_WORD = "pelican"
        const val PDF_NAME = "pelican-report.pdf"
        const val CAP_LINE = "Skipped shot10.jpg, over the limit of 10"
        const val TOO_LARGE_LINE = "Skipped big.pdf, over 5 MB"
        const val MAX_FRAME_BYTES = 1_500_000
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
    }
}

/** A JPEG whose top half is [top] and bottom half is [bottom]. */
internal fun photo(top: Int, bottom: Int, width: Int = 640, height: Int = 480): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    Canvas(bitmap).apply {
        drawRect(0f, 0f, width.toFloat(), height / 2f, Paint().apply { color = top })
        drawRect(0f, height / 2f, width.toFloat(), height.toFloat(), Paint().apply { color = bottom })
    }
    return jpegOf(bitmap, 90)
}

/** Two halves under fine noise, so the JPEG weighs about what a phone camera's does. */
internal fun cameraPhoto(width: Int, height: Int): ByteArray {
    val random = Random(21)
    val pixels = IntArray(width * height) { i ->
        val base = if (i / width < height / 2) 200 else 40
        val n = random.nextInt(-24, 24)
        Color.rgb((base + n).coerceIn(0, 255), (120 + n).coerceIn(0, 255), (255 - base + n).coerceIn(0, 255))
    }
    return jpegOf(Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888), 92)
}

private fun jpegOf(bitmap: Bitmap, quality: Int): ByteArray =
    ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

/** What `add_user_message` with [attachments] puts on the wire, params only. */
internal fun frameBytes(sessionId: String, text: String, attachments: List<Attachment>): Int {
    val params = AddUserMessageParams(sessionId, text, images = imageSources(attachments).ifEmpty { null }, files = fileSources(attachments).ifEmpty { null })
    return Json.encodeToString(AddUserMessageParams.serializer(), params).toByteArray().size
}

/** A one-page PDF that reads [title]. */
internal fun pdf(title: String): ByteArray {
    val content = "BT /F1 24 Tf 72 720 Td ($title) Tj ET"
    val objects = listOf(
        "<< /Type /Catalog /Pages 2 0 R >>",
        "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
        "<< /Length ${content.length} >>\nstream\n$content\nendstream",
        "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    )
    val out = StringBuilder("%PDF-1.4\n")
    val offsets = objects.mapIndexed { i, body -> out.length.also { out.append("${i + 1} 0 obj\n$body\nendobj\n") } }
    val xref = out.length
    out.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
    offsets.forEach { out.append("%010d 00000 n \n".format(it)) }
    out.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
    return out.toString().toByteArray(Charsets.US_ASCII)
}
