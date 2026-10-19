package dev.parthd.android.chat

import androidx.compose.runtime.Composable

/** The composer's attachments above the input, with what the last pick skipped. */
@Composable
internal fun AttachmentStrip(draft: AttachmentDraft, noImagesModel: String?, onRemove: (String) -> Unit) {
}

/** "Attach file", which offers the photo picker and the document picker. */
@Composable
internal fun AttachButton(onPicked: (List<PickedFile>) -> Unit) {
}
