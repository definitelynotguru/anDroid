package dev.parthd.android.chat

import android.net.Uri
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.hasMediaType

/** A picture pasted into the input. [mimeType] is the paste's own image type, for a provider that gives none. */
class PastedImage(val uri: Uri, val mimeType: String?)

/** The pictures of one paste, and [grant], the keyboard's read access to them, held until [release]. */
class PastedImages(val images: List<PastedImage>, internal val grant: InputContentInfo? = null) {
    fun release() {}
}

/** Takes the pictures out of [content] for [onPasteImages] and returns what is left to type. */
@OptIn(ExperimentalFoundationApi::class)
internal fun takeImages(content: TransferableContent, onPasteImages: (PastedImages) -> Unit): TransferableContent? {
    if (!content.hasMediaType(MediaType.Image)) return content
    val images = mutableListOf<PastedImage>()
    val rest = content.consume { item -> item.uri?.also { images += PastedImage(it, null) } != null }
    if (images.isNotEmpty()) onPasteImages(PastedImages(images))
    return rest
}
