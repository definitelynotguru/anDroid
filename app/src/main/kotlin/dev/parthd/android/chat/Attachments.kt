package dev.parthd.android.chat

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import dev.parthd.android.R
import dev.parthd.protocol.FileSource
import dev.parthd.protocol.ImageSource
import dev.parthd.protocol.codePointSafeEnd
import dev.parthd.protocol.codePointSafeStart
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt

/** At most this many attachments ride on one message, images and files together. */
const val MAX_ATTACHMENTS = 10

/** Desktop's limit for an image or a file. */
const val MAX_ATTACHMENT_BYTES = 5L * 1024 * 1024

/** droid 0.244 took a 15 MiB WebSocket frame and dropped a 16 MiB one, and the connection with it (measured). */
const val MAX_FRAME_BYTES = 15L * 1024 * 1024

/** A message's attachments stay under this, so a pick never fills the frame on its own and leaves room for the text. */
const val MAX_MESSAGE_ATTACHMENT_BYTES = 12L * 1024 * 1024

private const val FRAME_ENVELOPE_BYTES = 64L * 1024

internal fun wireBytes(attachment: Attachment): Long = when (attachment) {
    is Attachment.Image -> base64Length(attachment.jpeg.size)
    is Attachment.Document -> jsonStringLength(attachment.name) + when (attachment.kind) {
        DocumentKind.Pdf -> base64Length(attachment.data.size)
        // Invalid UTF-8 bytes go out as three-byte replacement characters, so the decoded text is what counts.
        DocumentKind.Text -> jsonStringLength(attachment.data.decodeToString())
    }
}

private fun base64Length(bytes: Int) = 4L * ((bytes + 2) / 3)

internal fun fitsFrame(text: CharSequence, attachments: List<Attachment>): Boolean = fitsFrame(text, attachments.sumOf(::wireBytes))

/** [attachmentBytes] is the attachments' [wireBytes], which the composer keeps rather than counting again per keystroke. The send trims [text], so this does too. */
internal fun fitsFrame(text: CharSequence, attachmentBytes: Long): Boolean =
    jsonStringLength(text.trim()) + attachmentBytes + FRAME_ENVELOPE_BYTES <= MAX_FRAME_BYTES

/** UTF-8 bytes once escaped, counted per char so a long draft is not encoded to measure it. A surrogate pair is four bytes. */
private fun jsonStringLength(text: CharSequence): Long {
    var total = 0L
    for (c in text) {
        total += when {
            c == '"' || c == '\\' || c == '\n' || c == '\r' || c == '\t' || c == '\b' || c == '\u000c' -> 2
            c < ' ' -> 6
            c.code < 0x80 -> 1
            c.code < 0x800 || c.isSurrogate() -> 2
            else -> 3
        }
    }
    return total
}

internal fun fitted(items: List<Attachment>): Pair<List<Attachment>, Skipped> {
    var bytes = 0L
    val skipped = mutableListOf<SkippedFile>()
    val kept = mutableListOf<Attachment>()
    for (item in items) {
        val size = wireBytes(item)
        when {
            kept.size >= MAX_ATTACHMENTS -> skipped += SkippedFile(item.name, SkipReason.OverLimit)
            bytes + size > MAX_MESSAGE_ATTACHMENT_BYTES -> skipped += SkippedFile(item.name, SkipReason.OverBudget)
            else -> {
                kept += item
                bytes += size
            }
        }
    }
    return kept to Skipped(skipped)
}

/** The daemon compresses again to 1024 px, so this leaves it room without sending a full photo. */
const val IMAGE_LONG_EDGE = 2048
const val JPEG_QUALITY = 85
const val THUMBNAIL_EDGE = 192

enum class DocumentKind(val mediaType: String) { Pdf("application/pdf"), Text("text/plain") }

/** What the composer holds until a send takes it. [id] is unique within a draft. */
sealed interface Attachment {
    val id: String

    /** The name the picker gave, for the skip notice. */
    val name: String?

    /** [jpeg] is what goes out; [thumbnail] is a small JPEG for the strip. */
    class Image(
        override val id: String,
        val jpeg: ByteArray,
        val width: Int,
        val height: Int,
        val thumbnail: ByteArray,
        override val name: String? = null,
    ) : Attachment

    class Document(override val id: String, override val name: String, val kind: DocumentKind, val data: ByteArray) : Attachment
}

internal fun attachmentsMatch(a: List<Attachment>, b: List<Attachment>): Boolean {
    if (a.size != b.size) return false
    for (i in a.indices) {
        val x = a[i]
        val y = b[i]
        if (x === y) continue
        val same = when (x) {
            is Attachment.Image -> y is Attachment.Image &&
                x.id == y.id &&
                x.name == y.name &&
                x.width == y.width &&
                x.height == y.height &&
                x.jpeg.contentEquals(y.jpeg) &&
                x.thumbnail.contentEquals(y.thumbnail)
            is Attachment.Document -> y is Attachment.Document &&
                x.id == y.id &&
                x.name == y.name &&
                x.kind == y.kind &&
                x.data.contentEquals(y.data)
        }
        if (!same) return false
    }
    return true
}

/** A file a picker returned. [read] runs only once the type and the known size pass, and a null [size] is measured after the read. */
class PickedFile(val name: String?, val mimeType: String?, val size: Long?, val read: () -> ByteArray)

/** [TooLarge] is the 5 MB limit for one file, [OverBudget] the message's [MAX_MESSAGE_ATTACHMENT_BYTES], [OverLimit] the [MAX_ATTACHMENTS] cap. */
enum class SkipReason { Unsupported, TooLarge, OverBudget, OverLimit }

data class SkippedFile(val name: String?, val reason: SkipReason)

/** What a pick or a limit left out, in pick order. */
data class Skipped(val files: List<SkippedFile> = emptyList()) {
    val none: Boolean get() = files.isEmpty()

    operator fun plus(other: Skipped) = Skipped(files + other.files)

    constructor(name: String?, reason: SkipReason) : this(listOf(SkippedFile(name, reason)))
}

/** The composer's attachments, what the last pick skipped, and how many picks are still being read. */
data class AttachmentDraft(val items: List<Attachment> = emptyList(), val skipped: Skipped? = null, val pending: Int = 0)

enum class PickedKind { Image, Pdf, Text }

class Admission(val accepted: List<Pair<PickedFile, PickedKind>>, val skipped: Skipped)

private val imageTypes = setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif")

private fun kindOf(file: PickedFile): PickedKind? {
    val type = file.mimeType?.lowercase()
    val extension = file.name?.substringAfterLast('.', "")?.lowercase()
    return when {
        type in imageTypes -> PickedKind.Image
        type == DocumentKind.Pdf.mediaType || type == null && extension == "pdf" -> PickedKind.Pdf
        type == DocumentKind.Text.mediaType || type == null && extension == "txt" -> PickedKind.Text
        else -> null
    }
}

/**
 * Sorts [picked] for a draft that already holds [held] items, checking type, then size, then the
 * cap, as desktop checks type before size. A file only takes a slot once it passes.
 */
fun admit(held: Int, picked: List<PickedFile>): Admission {
    val skipped = mutableListOf<SkippedFile>()
    val accepted = mutableListOf<Pair<PickedFile, PickedKind>>()
    for (file in picked) {
        val kind = kindOf(file)
        when {
            kind == null -> skipped += SkippedFile(file.name, SkipReason.Unsupported)
            (file.size ?: 0) > MAX_ATTACHMENT_BYTES -> skipped += SkippedFile(file.name, SkipReason.TooLarge)
            held + accepted.size >= MAX_ATTACHMENTS -> skipped += SkippedFile(file.name, SkipReason.OverLimit)
            else -> accepted += file to kind
        }
    }
    return Admission(accepted, Skipped(skipped))
}

class EncodedImage(val jpeg: ByteArray, val width: Int, val height: Int, val thumbnail: ByteArray)

/** Null when [bytes] is not an image the phone can decode. */
fun encodeImage(bytes: ByteArray): EncodedImage? {
    val decoded = decodeAtMost(bytes, IMAGE_LONG_EDGE) ?: return null
    val upright = rotate(decoded, orientation(bytes)).also { if (it !== decoded) decoded.recycle() }
    val full = scaleToFit(upright, IMAGE_LONG_EDGE).also { if (it !== upright) upright.recycle() }
    val thumbnail = scaleToFit(full, THUMBNAIL_EDGE)
    val encoded = EncodedImage(jpeg(full), full.width, full.height, jpeg(thumbnail))
    if (thumbnail !== full) thumbnail.recycle()
    full.recycle()
    return encoded
}

internal fun decodeAtMost(bytes: ByteArray, edge: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= edge) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

private fun scaleToFit(bitmap: Bitmap, edge: Int): Bitmap {
    val long = max(bitmap.width, bitmap.height)
    if (long <= edge) return bitmap
    val scale = edge.toFloat() / long
    return bitmap.scale((bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1))
}

private fun orientation(bytes: ByteArray): Int = runCatching {
    ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
}.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

/** Phone cameras store the sensor's frame and an EXIF turn or flip; the daemon gets the photo upright. */
private fun rotate(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> matrix.apply { setRotate(90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> matrix.apply { setRotate(-90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

private fun jpeg(bitmap: Bitmap): ByteArray =
    ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()

private const val MIB = 1024 * 1024

/** The first skipped file with its limit, then how many more, short enough for a phone. */
fun skippedText(resources: Resources, skipped: Skipped): String {
    val first = skipped.files.first()
    val name = first.name?.takeIf { it.isNotBlank() }?.let(::shortName) ?: resources.getString(R.string.attach_skipped_unnamed)
    val reason = when (first.reason) {
        SkipReason.Unsupported -> resources.getString(R.string.attach_skip_unsupported)
        SkipReason.TooLarge -> resources.getString(R.string.attach_skip_too_large, MAX_ATTACHMENT_BYTES / MIB)
        SkipReason.OverBudget -> resources.getString(R.string.attach_skip_over_budget, MAX_MESSAGE_ATTACHMENT_BYTES / MIB)
        SkipReason.OverLimit -> resources.getString(R.string.attach_skip_over_limit, MAX_ATTACHMENTS)
    }
    val more = skipped.files.size - 1
    return if (more == 0) {
        resources.getString(R.string.attach_skipped, name, reason)
    } else {
        resources.getQuantityString(R.plurals.attach_skipped_more, more, name, reason, more)
    }
}

private fun shortName(name: String): String = if (name.length <= 24) name else name.substring(0, name.codePointSafeEnd(14)) + "…" + name.substring(name.codePointSafeStart(name.length - 9))

internal fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

internal fun imageSources(attachments: List<Attachment>): List<ImageSource> =
    attachments.filterIsInstance<Attachment.Image>().map { ImageSource(base64(it.jpeg)) }

internal fun fileSources(attachments: List<Attachment>): List<FileSource> = attachments.filterIsInstance<Attachment.Document>().map {
    when (it.kind) {
        DocumentKind.Pdf -> FileSource.Pdf(base64(it.data), it.name)
        DocumentKind.Text -> FileSource.Text(it.data.decodeToString(), it.name)
    }
}
