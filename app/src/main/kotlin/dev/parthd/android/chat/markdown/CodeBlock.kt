package dev.parthd.android.chat.markdown

import android.content.ClipData
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Desktop caps blocks over 10 lines at 180px, and at 500px once expanded. */
private const val COLLAPSE_LINES = 10
private val CollapsedHeight = 180.dp
private val ExpandedHeight = 500.dp

/** How long the copy button shows its check after a copy. */
private const val COPIED_MS = 2_000L

/** Copies [text] and reports whether the check should show. */
@Composable
fun CopyButton(text: String, label: String, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_MS)
            copied = false
        }
    }
    Box(
        modifier = modifier
            .size(32.dp)
            .semantics { contentDescription = label }
            .clickable(role = Role.Button) {
                scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, text))) }
                copied = true
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(if (copied) R.drawable.ic_check else R.drawable.ic_copy),
            contentDescription = null,
            modifier = Modifier.size(14.dp).alpha(if (copied) 1f else 0.5f),
            colorFilter = ColorFilter.tint(colors.textPrimary),
        )
    }
}

/**
 * Desktop's chat code block: a header with the language (or "code") and a copy button, then the
 * highlighted code, which scrolls sideways instead of wrapping.
 */
@Composable
fun CodeBlock(language: String, code: String, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.surface
    val mono = FactoryTheme.type.mono
    val highlighted by produceState(AnnotatedString(code), code, language, colors) {
        value = withContext(Dispatchers.Default) { highlight(code, language, colors) }
    }
    val long = remember(code) { code.count { it == '\n' } + 1 > COLLAPSE_LINES }
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surface, shape)
            .border(1.dp, colors.borderInner, shape),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                language.ifBlank { stringResource(R.string.chat_code) },
                Modifier.weight(1f),
                style = mono.copy(color = colors.textTertiary),
                maxLines = 1,
            )
            CopyButton(code, stringResource(R.string.chat_copy_code))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .then(if (long) Modifier.heightIn(max = if (expanded) ExpandedHeight else CollapsedHeight).verticalScroll(rememberScrollState()) else Modifier)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            // While a block streams, the last pass's colors carry over onto the appended text.
            val shown = when {
                highlighted.text == code -> highlighted
                code.startsWith(highlighted.text) -> AnnotatedString(code, highlighted.spanStyles)
                else -> AnnotatedString(code)
            }
            BasicText(shown, style = mono.copy(color = colors.textPrimary, lineHeight = 20.sp), softWrap = false)
        }
        if (long) {
            BasicText(
                stringResource(if (expanded) R.string.chat_show_less else R.string.chat_show_more),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                style = mono.copy(color = colors.textSecondary),
            )
        }
    }
}
