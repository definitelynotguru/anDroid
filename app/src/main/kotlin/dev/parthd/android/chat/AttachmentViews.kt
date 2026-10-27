package dev.parthd.android.chat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.util.Base64

/** The composer's attachments above the input, then what the last pick skipped and why Send is dimmed. */
@Composable
internal fun AttachmentStrip(draft: AttachmentDraft, noImagesModel: String?, noPdfsModel: String? = null, onRemove: (String) -> Unit) {
    val colors = FactoryTheme.colors
    val caption = FactoryTheme.type.caption
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (draft.items.isNotEmpty()) {
            val count = draft.items.size
            BasicText(pluralStringResource(R.plurals.attach_count, count, count), style = caption.copy(color = colors.textSecondary))
            val scroll = rememberScrollState()
            Row(
                Modifier.fillMaxWidth().edgeFade(scroll, colors.surface).horizontalScroll(scroll),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                var number = 0
                draft.items.forEach { item ->
                    when (item) {
                        is Attachment.Image -> {
                            number++
                            val shown = number
                            Thumbnail(rememberJpeg(item.thumbnail), shown, StripItemHeight, onRemove = { onRemove(item.id) })
                        }
                        is Attachment.Document -> FileChip(item.name, Modifier.height(StripItemHeight), onRemove = { onRemove(item.id) })
                    }
                }
            }
        }
        draft.skipped?.takeUnless { it.none }?.let {
            BasicText(skippedText(LocalResources.current, it), style = caption.copy(color = colors.textSecondary))
        }
        if (noImagesModel != null && draft.items.any { it is Attachment.Image }) {
            BasicText(stringResource(R.string.attach_no_images, noImagesModel), style = caption.copy(color = colors.errorText))
        }
        if (noPdfsModel != null && draft.items.any(::isPdf)) {
            BasicText(stringResource(R.string.attach_no_pdfs, noPdfsModel), style = caption.copy(color = colors.errorText))
        }
    }
}

private val StripItemHeight = 56.dp
private val EdgeFadeWidth = 24.dp

/** Fades into [background] at each edge that has more to scroll, so a strip wider than the phone shows that it scrolls. */
private fun Modifier.edgeFade(scroll: ScrollState, background: Color) = drawWithContent {
    drawContent()
    val fade = EdgeFadeWidth.toPx()
    if (scroll.canScrollBackward) {
        drawRect(Brush.horizontalGradient(listOf(background, Color.Transparent), startX = 0f, endX = fade), size = Size(fade, size.height))
    }
    if (scroll.canScrollForward) {
        val start = size.width - fade
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, background), startX = start, endX = size.width), Offset(start, 0f), Size(fade, size.height))
    }
}

/** A user message's `image` and `document` blocks, above its text. */
@Composable
internal fun MessageAttachments(images: List<MessageImage>, files: List<MessageFile>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        images.forEachIndexed { index, image -> Thumbnail(rememberBase64(image.data), index + 1, 72.dp, onRemove = null) }
        files.forEach { FileChip(it.name ?: stringResource(R.string.attach_untitled), onRemove = null) }
    }
}

@Composable
private fun rememberJpeg(bytes: ByteArray): ImageBitmap? = rememberDecoded(bytes) { bytes }

/** The daemon keeps photos at up to 1024 px, so a sampled decode is enough for a thumbnail. */
@Composable
private fun rememberBase64(data: String): ImageBitmap? = rememberDecoded(data) { runCatching { Base64.getMimeDecoder().decode(data) }.getOrNull() }

/** Decoded off the main thread, since a transcript can hold many stored photos. Null until it is ready. */
@Composable
private fun rememberDecoded(key: Any, bytes: () -> ByteArray?): ImageBitmap? =
    produceState<ImageBitmap?>(null, key) {
        value = withContext(Dispatchers.Default) { bytes()?.let { decodeAtMost(it, THUMBNAIL_EDGE)?.asImageBitmap() } }
    }.value

@Composable
private fun Thumbnail(bitmap: ImageBitmap?, number: Int, size: Dp, onRemove: (() -> Unit)?) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.surface
    val label = stringResource(R.string.attach_image, number)
    Box(Modifier.size(size)) {
        Box(
            Modifier
                .size(size)
                .clip(shape)
                .background(colors.borderInner)
                .border(1.dp, colors.borderInner, shape)
                .semantics { contentDescription = label },
        ) {
            if (bitmap != null) Image(bitmap, null, Modifier.size(size), contentScale = ContentScale.Crop)
        }
        BasicText(
            number.toString(),
            Modifier
                .align(Alignment.BottomStart)
                .padding(3.dp)
                .background(colors.page.copy(alpha = 0.8f), FactoryTheme.shapes.control)
                .padding(horizontal = 4.dp),
            style = FactoryTheme.type.label.copy(color = colors.textPrimary),
        )
        if (onRemove != null) {
            val remove = stringResource(R.string.attach_remove_image, number)
            RemoveButton(remove, onRemove, Modifier.align(Alignment.TopEnd))
        }
    }
}

@Composable
private fun RemoveButton(label: String, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    Box(
        modifier
            .size(24.dp)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onRemove)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(16.dp).background(colors.surfaceRaised, CircleShape).border(1.dp, colors.borderInner, CircleShape), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.ic_x), null, Modifier.size(10.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        }
    }
}

@Composable
private fun FileChip(name: String, modifier: Modifier = Modifier, onRemove: (() -> Unit)?) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.surface
    Row(
        modifier
            .heightIn(min = 32.dp)
            .semantics(mergeDescendants = true) {}
            .background(colors.surface, shape)
            .border(1.dp, colors.borderInner, shape)
            .padding(start = 8.dp, end = if (onRemove == null) 8.dp else 0.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(R.drawable.ic_file), null, Modifier.size(12.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        BasicText(
            name,
            Modifier.widthIn(max = 180.dp),
            style = FactoryTheme.type.caption.copy(color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onRemove != null) RemoveButton(stringResource(R.string.attach_remove_file, name), onRemove)
    }
}

/** "Attach file": the photo picker for up to [MAX_ATTACHMENTS] images, or the document picker for PDF and plain text. */
@Composable
internal fun AttachButton(onPicked: (resolve: () -> List<PickedFile>) -> Unit) {
    val colors = FactoryTheme.colors
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACHMENTS)) { uris ->
        if (uris.isNotEmpty()) onPicked { uris.map { context.picked(it) } }
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) onPicked { uris.map { context.picked(it) } }
    }
    val label = stringResource(R.string.attach_file)
    Box {
        Box(
            Modifier
                .size(40.dp)
                .clickable(role = Role.Button, onClickLabel = label) { menu = true }
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.ic_paperclip), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        }
        if (menu) {
            val shape = FactoryTheme.shapes.surface
            Popup(alignment = Alignment.BottomStart, offset = IntOffset(0, 0), onDismissRequest = { menu = false }, properties = PopupProperties(focusable = true)) {
                Column(Modifier.background(colors.surfaceRaised, shape).border(1.dp, colors.borderInner, shape).padding(vertical = 4.dp)) {
                    AttachChoice(stringResource(R.string.attach_photos), R.drawable.ic_paperclip) {
                        menu = false
                        photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                    AttachChoice(stringResource(R.string.attach_files), R.drawable.ic_file) {
                        menu = false
                        files.launch(arrayOf(DocumentKind.Pdf.mediaType, DocumentKind.Text.mediaType))
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachChoice(label: String, icon: Int, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.heightIn(min = 44.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        BasicText(label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
    }
}

@Suppress("UNUSED_PARAMETER")
internal fun Context.picked(uri: Uri, fallbackType: String? = null): PickedFile {
    var name: String? = null
    var size: Long? = null
    runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.getString(0)
                size = if (cursor.isNull(1)) null else cursor.getLong(1)
            }
        }
    }
    val type = runCatching { contentResolver.getType(uri) }.getOrNull()
    return PickedFile(name ?: uri.lastPathSegment, type, size) {
        readPicked(contentResolver.openInputStream(uri))
    }
}

/** A provider that gives no stream fails the read, so the file counts as unsupported rather than empty. */
internal fun readPicked(stream: InputStream?): ByteArray =
    stream?.use { readAtMost(it, MAX_ATTACHMENT_BYTES + 1) } ?: throw IOException("the provider gave no stream")

/** A file that reports no size could be any size, so reading stops one byte past the limit. */
private fun readAtMost(stream: InputStream, limit: Long): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (total < limit) {
        val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), limit - total).toInt())
        if (read < 0) break
        out.write(buffer, 0, read)
        total += read
    }
    return out.toByteArray()
}
