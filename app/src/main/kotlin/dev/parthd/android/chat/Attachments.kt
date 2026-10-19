package dev.parthd.android.chat

import android.content.res.Resources
import dev.parthd.protocol.FileSource
import dev.parthd.protocol.ImageSource

/** At most this many attachments ride on one message, images and files together. */
const val MAX_ATTACHMENTS = 10

/** Desktop's limit for an image or a file. */
const val MAX_ATTACHMENT_BYTES = 5L * 1024 * 1024

/** The daemon compresses again to 1024 px, so this leaves it room without sending a full photo. */
const val IMAGE_LONG_EDGE = 2048
const val JPEG_QUALITY = 85
const val THUMBNAIL_EDGE = 192

enum class DocumentKind(val mediaType: String) { Pdf("application/pdf"), Text("text/plain") }

/** What the composer holds until a send takes it. [id] is unique within a draft. */
sealed interface Attachment {
    val id: String

    /** [jpeg] is what goes out; [thumbnail] is a small JPEG for the strip. */
    class Image(override val id: String, val jpeg: ByteArray, val width: Int, val height: Int, val thumbnail: ByteArray) : Attachment

    class Document(override val id: String, val name: String, val kind: DocumentKind, val data: ByteArray) : Attachment
}

/** A file a picker returned. [read] runs only once the type and the known size pass. */
class PickedFile(val name: String?, val mimeType: String?, val size: Long?, val read: () -> ByteArray)

data class Skipped(val unsupported: Int = 0, val tooLarge: Int = 0, val overLimit: Int = 0) {
    val none: Boolean get() = unsupported == 0 && tooLarge == 0 && overLimit == 0
}

/** The composer's attachments, and what the last pick skipped. */
data class AttachmentDraft(val items: List<Attachment> = emptyList(), val skipped: Skipped? = null)

enum class PickedKind { Image, Pdf, Text }

class Admission(val accepted: List<Pair<PickedFile, PickedKind>>, val skipped: Skipped)

/** Sorts [picked] for a draft that already holds [held] items. */
fun admit(held: Int, picked: List<PickedFile>): Admission = Admission(emptyList(), Skipped())

class EncodedImage(val jpeg: ByteArray, val width: Int, val height: Int, val thumbnail: ByteArray)

/** Null when [bytes] is not an image the phone can decode. */
fun encodeImage(bytes: ByteArray): EncodedImage? = null

/** Desktop's "Skipped: ..." line. */
fun skippedText(resources: Resources, skipped: Skipped): String = ""

internal fun imageSources(attachments: List<Attachment>): List<ImageSource> = emptyList()

internal fun fileSources(attachments: List<Attachment>): List<FileSource> = emptyList()
