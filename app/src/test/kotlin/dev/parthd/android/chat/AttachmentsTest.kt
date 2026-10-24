package dev.parthd.android.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import dev.parthd.protocol.AddUserMessageParams
import kotlinx.serialization.json.Json
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import org.robolectric.Robolectric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentsTest {
    private fun picked(name: String?, mime: String?, size: Long = 1_000) = PickedFile(name, mime, size) { ByteArray(size.toInt()) }

    private fun kinds(admission: Admission) = admission.accepted.map { it.second }

    @Test
    fun aFileOverFiveMegabytesIsSkippedAsTooLarge() {
        val admission = admit(0, listOf(picked("big.pdf", "application/pdf", 6L * 1024 * 1024), picked("edge.pdf", "application/pdf", MAX_ATTACHMENT_BYTES)))
        assertEquals(listOf("edge.pdf"), admission.accepted.map { it.first.name })
        assertEquals(Skipped("big.pdf", SkipReason.TooLarge), admission.skipped)
    }

    @Test
    fun aFileOfUnknownSizeIsNotReadWhileAdmitted() {
        val unreadable = PickedFile("gone.txt", "text/plain", null) { error("the provider failed") }
        val admission = admit(0, listOf(unreadable, picked("ok.pdf", "application/pdf")))
        assertEquals(listOf(PickedKind.Text, PickedKind.Pdf), kinds(admission))
        assertEquals(Skipped(), admission.skipped)
    }
    @Test
    fun onlyPhotosPdfsAndPlainTextAreTaken() {
        val admission = admit(
            0,
            listOf(
                picked("a.jpg", "image/jpeg"),
                picked("b.png", "image/png"),
                picked("c.heic", "image/heic"),
                picked("d.pdf", "application/pdf"),
                picked("e.txt", "text/plain"),
                picked("f.txt", null),
                picked("g.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                picked("h.zip", "application/zip"),
                picked("i.svg", "image/svg+xml"),
            ),
        )
        assertEquals(
            listOf(PickedKind.Image, PickedKind.Image, PickedKind.Image, PickedKind.Pdf, PickedKind.Text, PickedKind.Text),
            kinds(admission),
        )
        assertEquals(Skipped(listOf("g.docx", "h.zip", "i.svg").map { SkippedFile(it, SkipReason.Unsupported) }), admission.skipped)
    }

    @Test
    fun theEleventhAttachmentIsRefused() {
        val photos = (1..11).map { picked("p$it.jpg", "image/jpeg") }
        val first = admit(0, photos)
        assertEquals(photos.take(10), first.accepted.map { it.first })
        assertEquals(Skipped("p11.jpg", SkipReason.OverLimit), first.skipped)

        val topUp = admit(9, listOf(picked("x.pdf", "application/pdf"), picked("y.jpg", "image/jpeg")))
        assertEquals(listOf("x.pdf"), topUp.accepted.map { it.first.name })
        assertEquals(Skipped("y.jpg", SkipReason.OverLimit), topUp.skipped)
    }

    @Test
    fun aSkippedFileDoesNotTakeASlot() {
        val admission = admit(9, listOf(picked("a.zip", "application/zip"), picked("b.jpg", "image/jpeg")))
        assertEquals(listOf("b.jpg"), admission.accepted.map { it.first.name })
        assertEquals(Skipped("a.zip", SkipReason.Unsupported), admission.skipped)
    }

    @Test
    fun aHugeFileOnAFullDraftIsTooLargeNotOverTheLimit() {
        val admission = admit(MAX_ATTACHMENTS, listOf(picked("big.pdf", "application/pdf", MAX_ATTACHMENT_BYTES + 1)))
        assertEquals(emptyList<PickedFile>(), admission.accepted.map { it.first })
        assertEquals(Skipped("big.pdf", SkipReason.TooLarge), admission.skipped)
    }

    private fun photo(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawRect(0f, 0f, width.toFloat(), height.toFloat(), Paint().apply { shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), Color.RED, Color.BLUE, Shader.TileMode.CLAMP) })
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    private fun bounds(jpeg: ByteArray): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
        return options.outWidth to options.outHeight
    }

    @Test
    fun aFourThousandByThreeThousandPhotoIsScaledTo2048By1536() {
        val encoded = checkNotNull(encodeImage(photo(4000, 3000))) { "the photo did not encode" }
        assertEquals(2048 to 1536, encoded.width to encoded.height)
        assertEquals(2048 to 1536, bounds(encoded.jpeg))
        val (thumbWidth, thumbHeight) = bounds(encoded.thumbnail)
        assertTrue("thumbnail is $thumbWidth x $thumbHeight", maxOf(thumbWidth, thumbHeight) <= THUMBNAIL_EDGE && thumbWidth > 0)
    }

    @Test
    fun aPortraitPhotoKeepsItsLongEdgeAt2048() {
        val encoded = checkNotNull(encodeImage(photo(3000, 4000))) { "the photo did not encode" }
        assertEquals(1536 to 2048, bounds(encoded.jpeg))
    }

    @Test
    fun aSmallImageIsNotEnlarged() {
        val encoded = checkNotNull(encodeImage(photo(320, 200))) { "the photo did not encode" }
        assertEquals(320 to 200, bounds(encoded.jpeg))
    }

    /** Red on the left half, blue on the right, with [orientation] in its EXIF. */
    private fun tagged(orientation: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawRect(0f, 0f, 320f, 480f, Paint().apply { color = Color.RED })
            drawRect(320f, 0f, 640f, 480f, Paint().apply { color = Color.BLUE })
        }
        val file = File.createTempFile("tagged", ".jpg")
        try {
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            ExifInterface(file.path).apply { setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString()); saveAttributes() }
            return file.readBytes()
        } finally {
            file.delete()
        }
    }

    private fun isRed(pixel: Int) = Color.red(pixel) > 200 && Color.blue(pixel) < 60

    @Test
    fun aMirroredPhotoIsFlippedBack() {
        val encoded = checkNotNull(encodeImage(tagged(ExifInterface.ORIENTATION_FLIP_HORIZONTAL)))
        val out = BitmapFactory.decodeByteArray(encoded.jpeg, 0, encoded.jpeg.size)
        assertEquals(640 to 480, out.width to out.height)
        assertTrue("the left edge is still red", !isRed(out.getPixel(10, 240)))
        assertTrue("the right edge is not red", isRed(out.getPixel(630, 240)))
    }

    @Test
    fun aTransposedPhotoIsTurnedAndFlipped() {
        val encoded = checkNotNull(encodeImage(tagged(ExifInterface.ORIENTATION_TRANSPOSE)))
        val out = BitmapFactory.decodeByteArray(encoded.jpeg, 0, encoded.jpeg.size)
        assertEquals(480 to 640, out.width to out.height)
        assertTrue("the top is not red", isRed(out.getPixel(240, 10)))
        assertTrue("the bottom is still red", !isRed(out.getPixel(240, 630)))
    }

    private fun upright(orientation: Int): Bitmap {
        val encoded = checkNotNull(encodeImage(tagged(orientation)))
        return BitmapFactory.decodeByteArray(encoded.jpeg, 0, encoded.jpeg.size)
    }

    @Test
    fun everyTurnAndFlipComesOutUpright() {
        upright(ExifInterface.ORIENTATION_ROTATE_90).let {
            assertEquals(480 to 640, it.width to it.height)
            assertTrue("90: the top is not red", isRed(it.getPixel(240, 10)) && !isRed(it.getPixel(240, 630)))
        }
        upright(ExifInterface.ORIENTATION_ROTATE_270).let {
            assertEquals(480 to 640, it.width to it.height)
            assertTrue("270: the bottom is not red", isRed(it.getPixel(240, 630)) && !isRed(it.getPixel(240, 10)))
        }
        upright(ExifInterface.ORIENTATION_TRANSVERSE).let {
            assertEquals(480 to 640, it.width to it.height)
            assertTrue("transverse: the bottom is not red", isRed(it.getPixel(240, 630)) && !isRed(it.getPixel(240, 10)))
        }
        upright(ExifInterface.ORIENTATION_ROTATE_180).let {
            assertEquals(640 to 480, it.width to it.height)
            assertTrue("180: the right is not red", isRed(it.getPixel(630, 240)) && !isRed(it.getPixel(10, 240)))
        }
        upright(ExifInterface.ORIENTATION_FLIP_VERTICAL).let {
            assertEquals(640 to 480, it.width to it.height)
            assertTrue("flip vertical: the left is not red", isRed(it.getPixel(10, 240)) && !isRed(it.getPixel(630, 240)))
        }
    }

    @Test
    fun anImageTooThinToScaleKeepsOnePixel() {
        val encoded = checkNotNull(encodeImage(photo(4100, 1))) { "the photo did not encode" }
        assertEquals(2048 to 1, encoded.width to encoded.height)
        assertEquals(192 to 1, bounds(encoded.thumbnail))
    }

    @Test
    fun aProviderThatNeverEndsIsReadOnlyOnePastTheLimit() {
        val endless = object : java.io.InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = len
        }
        assertEquals(MAX_ATTACHMENT_BYTES + 1, readPicked(endless).size.toLong())
    }

    @Test
    fun aDraftThatJustFitsEncodesUnderTheFrameLimit() {
        val draft = listOf(
            Attachment.Document("p", "p.pdf", DocumentKind.Pdf, ByteArray(MAX_ATTACHMENT_BYTES.toInt())),
            Attachment.Document("t", "t\"q.txt", DocumentKind.Text, "\"\n".repeat(512 * 1024).toByteArray()),
            Attachment.Image("i", ByteArray(1000), 1, 1, ByteArray(0)),
        )
        assertEquals(draft, fitted(draft).first)
        val bytes = draft.sumOf(::wireBytes)
        var low = 0
        var high = MAX_FRAME_BYTES.toInt()
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (fitsFrame("x".repeat(mid), bytes)) low = mid else high = mid - 1
        }
        assertTrue(!fitsFrame("x".repeat(low + 1), draft))
        val params = AddUserMessageParams("s", "x".repeat(low), images = imageSources(draft), files = fileSources(draft))
        val frame = Json.encodeToString(AddUserMessageParams.serializer(), params).toByteArray().size
        assertTrue("the frame is $frame bytes", frame <= MAX_FRAME_BYTES)
    }

    @Test
    fun bytesThatAreNotAnImageEncodeToNothing() {        assertEquals(null, encodeImage("not an image".toByteArray()))
    }

    @Test
    fun aDraftStaysUnderTheDaemonsFrameLimit() {
        val pdfs = List(10) { Attachment.Document("p$it", "p$it.pdf", DocumentKind.Pdf, ByteArray(MAX_ATTACHMENT_BYTES.toInt())) }
        val (kept, skipped) = fitted(pdfs)
        assertEquals(listOf("p0"), kept.map { it.id })
        assertEquals(Skipped((1..9).map { SkippedFile("p$it.pdf", SkipReason.OverBudget) }), skipped)
        val params = AddUserMessageParams("s", "x".repeat(100_000), files = fileSources(kept))
        val frame = Json.encodeToString(AddUserMessageParams.serializer(), params).toByteArray().size
        assertTrue("the frame is $frame bytes", frame < 16 * 1024 * 1024)
    }

    @Test
    fun theFrameCountsThePromptWithTheAttachments() {
        val pdfs = List(2) { Attachment.Document("p$it", "p$it.pdf", DocumentKind.Pdf, ByteArray(4 * 1024 * 1024)) }
        assertTrue(fitsFrame("hi", pdfs))
        assertTrue(!fitsFrame("x".repeat(5 * 1024 * 1024), pdfs))
        assertTrue(!fitsFrame("x".repeat(16 * 1024 * 1024), emptyList()))
        val params = AddUserMessageParams("s", "x".repeat(3 * 1024 * 1024), files = fileSources(pdfs))
        assertTrue(fitsFrame(params.text, pdfs))
        val frame = Json.encodeToString(AddUserMessageParams.serializer(), params).toByteArray().size
        assertTrue("the frame is $frame bytes", frame < 16 * 1024 * 1024)
    }

    @Test
    fun whitespaceTheSendTrimsDoesNotCountAgainstTheFrame() {
        assertTrue(fitsFrame(" ".repeat(16 * 1024 * 1024) + "hi", emptyList()))
    }

    @Test
    fun aProviderWithNoStreamIsAFailedReadNotAnEmptyFile() {
        val failed = runCatching { readPicked(null) }
        assertTrue("read gave ${failed.getOrNull()?.size} bytes", failed.isFailure)
    }

    @Test
    fun aProviderThatFailsOnTheTypeLeavesTheTypeUnknown() {
        Robolectric.setupContentProvider(FailingTypeProvider::class.java, FailingTypeProvider.AUTHORITY)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = context.picked(Uri.parse("content://${FailingTypeProvider.AUTHORITY}/report.pdf"))
        assertEquals("report.pdf", file.name)
        assertEquals(null, file.mimeType)
    }

    @Test
    fun aFileNameCountsAgainstTheFrame() {
        val name = "n".repeat(1_000_000)
        assertEquals(4L + name.length, wireBytes(Attachment.Document("d", name, DocumentKind.Pdf, ByteArray(3))))
    }

    @Test
    fun aTextFileCountsTheReplacementsItsInvalidBytesBecome() {
        val invalid = ByteArray(4) { 0xFF.toByte() }
        val sent = fileSources(listOf(Attachment.Document("t", "t", DocumentKind.Text, invalid))).single() as dev.parthd.protocol.FileSource.Text
        assertEquals(sent.data.toByteArray().size.toLong() + 1, wireBytes(Attachment.Document("t", "t", DocumentKind.Text, invalid)))
    }

    @Test
    fun aTextFileCountsItsEscapes() {
        assertEquals(6L + "t.txt".length, wireBytes(Attachment.Document("t", "t.txt", DocumentKind.Text, "a\n\"b".toByteArray())))
        assertEquals(8L, wireBytes(Attachment.Image("i", ByteArray(4), 1, 1, ByteArray(0))))
    }

    @Test
    fun theSkippedLineNamesTheFileAndTheLimit() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        assertEquals("Skipped notes.docx, unsupported format", skippedText(resources, Skipped("notes.docx", SkipReason.Unsupported)))
        assertEquals("Skipped big.pdf, over 5 MB", skippedText(resources, Skipped("big.pdf", SkipReason.TooLarge)))
        assertEquals("Skipped scan.pdf, over the 12 MB message limit", skippedText(resources, Skipped("scan.pdf", SkipReason.OverBudget)))
        assertEquals("Skipped p11.jpg, over the limit of 10", skippedText(resources, Skipped("p11.jpg", SkipReason.OverLimit)))
        assertEquals("Skipped a file, unsupported format", skippedText(resources, Skipped(null, SkipReason.Unsupported)))
        assertEquals("Skipped a file, unsupported format", skippedText(resources, Skipped(" ", SkipReason.Unsupported)))
    }

    @Test
    fun severalSkippedFilesNameTheFirstAndCountTheRest() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        val two = Skipped(listOf(SkippedFile("big.pdf", SkipReason.TooLarge), SkippedFile("a.zip", SkipReason.Unsupported)))
        assertEquals("Skipped big.pdf, over 5 MB, and 1 more", skippedText(resources, two))
        val three = two + Skipped("p11.jpg", SkipReason.OverLimit)
        assertEquals("Skipped big.pdf, over 5 MB, and 2 more", skippedText(resources, three))
    }

    @Test
    fun aNameIsCutOnlyPastTwentyFourCharacters() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        assertEquals("Skipped abcdefghijklmnopqrst.pdf, over 5 MB", skippedText(resources, Skipped("abcdefghijklmnopqrst.pdf", SkipReason.TooLarge)))
        assertEquals("Skipped abcdefghijklmn…qrstu.pdf, over 5 MB", skippedText(resources, Skipped("abcdefghijklmnopqrstu.pdf", SkipReason.TooLarge)))
    }

    @Test
    fun anEleventhFileOverTheBudgetTooIsOverTheLimit() {
        val small = List(MAX_ATTACHMENTS) { Attachment.Document("d$it", "d$it.txt", DocumentKind.Text, byteArrayOf(1)) }
        val huge = Attachment.Document("h", "huge.pdf", DocumentKind.Pdf, ByteArray(MAX_MESSAGE_ATTACHMENT_BYTES.toInt()))
        val (kept, skipped) = fitted(small + huge)
        assertEquals(small, kept)
        assertEquals(Skipped("huge.pdf", SkipReason.OverLimit), skipped)
    }

    @Test
    fun imagesTheBudgetDropsKeepTheirNamesInPickOrder() {
        val doc = Attachment.Document("d", "notes.txt", DocumentKind.Text, byteArrayOf(1))
        val big = ByteArray(MAX_MESSAGE_ATTACHMENT_BYTES.toInt())
        val named = Attachment.Image("a", big, 1, 1, byteArrayOf(), "shot.jpg")
        val unnamed = Attachment.Image("b", big, 1, 1, byteArrayOf())
        val (kept, skipped) = fitted(listOf(doc, named, unnamed))
        assertEquals(listOf(doc), kept)
        assertEquals(Skipped(listOf(SkippedFile("shot.jpg", SkipReason.OverBudget), SkippedFile(null, SkipReason.OverBudget))), skipped)
    }

    @Test
    fun aLongSkippedNameIsCutInTheMiddle() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        assertEquals(
            "Skipped Quarterly-fina…al-v3.pdf, over 5 MB",
            skippedText(resources, Skipped("Quarterly-financial-report-2026-final-v3.pdf", SkipReason.TooLarge)),
        )
    }
}

class FailingTypeProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null

    override fun getType(uri: Uri): String = throw SecurityException("the grant was revoked")

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        const val AUTHORITY = "dev.parthd.android.test.failingtype"
    }
}
