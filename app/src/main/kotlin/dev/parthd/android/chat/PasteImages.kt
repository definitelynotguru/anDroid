package dev.parthd.android.chat

import android.content.ClipDescription
import android.net.Uri
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.hasMediaType
import androidx.core.os.BundleCompat
import dev.parthd.android.Hold

/** A picture pasted into the input. [mimeType] is the paste's own image type, for a provider that gives none. */
class PastedImage(val uri: Uri, val mimeType: String?)

/** The pictures of one paste, and [grant], the keyboard's read access to them, held until [release]. */
class PastedImages(val images: List<PastedImage>, internal val grant: InputContentInfo?) : AutoCloseable {
    private val hold = Hold.once { grant?.releasePermission() }

    fun release() = close()

    override fun close() = hold.close()
}

/** Compose puts a keyboard's [InputContentInfo] here; dropping it lets its finalizer revoke the read grant. */
private const val EXTRA_INPUT_CONTENT_INFO = "EXTRA_INPUT_CONTENT_INFO"

/** Takes the pictures out of [content] for [onPasteImages] and returns what is left to type. */
@OptIn(ExperimentalFoundationApi::class)
internal fun takeImages(content: TransferableContent, onPasteImages: (PastedImages) -> Unit): TransferableContent? {
    if (!content.hasMediaType(MediaType.Image)) return content
    val type = content.clipMetadata.clipDescription.imageType()
    val images = mutableListOf<PastedImage>()
    // Compose types only an item's text, so an item that also has a caption stays behind to type it.
    val rest = content.consume { item ->
        val uri = item.uri ?: return@consume false
        images += PastedImage(uri, type)
        item.text.isNullOrEmpty() || item.text.toString() == uri.toString()
    }
    if (images.isNotEmpty()) onPasteImages(PastedImages(images, content.grant()))
    return rest
}

private fun ClipDescription.imageType(): String? =
    (0 until mimeTypeCount).map(::getMimeType).firstOrNull { it.startsWith("image/") && it != "image/*" }

@OptIn(ExperimentalFoundationApi::class)
private fun TransferableContent.grant(): InputContentInfo? =
    platformTransferableContent?.extras?.let { BundleCompat.getParcelable(it, EXTRA_INPUT_CONTENT_INFO, InputContentInfo::class.java) }
