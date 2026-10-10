package dev.parthd.android.chat.diff

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.markdown.highlight
import dev.parthd.android.ui.theme.FactoryColors
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The highlighter language for a file, or "" to leave prose and unknown files plain. */
fun languageForPath(path: String): String {
    val name = path.substringAfterLast('/').lowercase()
    if (name == "dockerfile" || name == "makefile") return "sh"
    return when (val ext = name.substringAfterLast('.', "")) {
        "md", "txt", "", "lock", "log", "csv" -> ""
        "gradle", "kts" -> "kotlin"
        "json", "yaml", "yml", "toml", "xml", "html", "css", "scss", "sql", "ini", "properties" -> "generic"
        else -> ext
    }
}

/** Desktop tints changed rows with 16% (dark) or 22% (light) of the success or error fill. */
fun diffTint(kind: LineKind, colors: FactoryColors): Color {
    val alpha = if (colors.isDark) 0.16f else 0.22f
    return when (kind) {
        LineKind.Added -> colors.successFill.copy(alpha = alpha)
        LineKind.Removed -> colors.errorFill.copy(alpha = alpha)
        LineKind.Hunk -> colors.hover
        else -> Color.Transparent
    }
}

/** Each line's code highlighted on its own, off the main thread. Hunk and note rows stay plain. */
@Composable
fun highlightedLines(lines: List<DiffLine>, path: String): List<AnnotatedString>? {
    val colors = FactoryTheme.colors
    val language = languageForPath(path)
    val result by produceState<List<AnnotatedString>?>(null, lines, language, colors) {
        value = withContext(Dispatchers.Default) {
            lines.map { if (it.kind == LineKind.Hunk || it.kind == LineKind.Note || language.isEmpty()) AnnotatedString(it.text) else highlight(it.text, language, colors) }
        }
    }
    return result
}

/** The width of the widest line number in [lines], in mono digits. */
fun numberWidth(lines: List<DiffLine>): Dp {
    val widest = lines.maxOfOrNull { maxOf(it.oldLine ?: 0, it.newLine ?: 0) } ?: 0
    return (widest.toString().length * 7 + 8).dp
}

@Composable
fun DiffRow(line: DiffLine, code: AnnotatedString?, numbers: Dp?) {
    val colors = FactoryTheme.colors
    val mono = FactoryTheme.type.mono
    val tertiary = mono.copy(color = colors.textTertiary)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 20.dp)
            .background(diffTint(line.kind, colors))
            .padding(end = 8.dp),
    ) {
        if (line.kind == LineKind.Hunk || line.kind == LineKind.Note) {
            BasicText(line.text, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = tertiary)
            return@Row
        }
        if (numbers != null) {
            BasicText(line.oldLine?.toString().orEmpty(), Modifier.width(numbers).padding(end = 6.dp), style = tertiary.copy(textAlign = TextAlign.End))
            BasicText(line.newLine?.toString().orEmpty(), Modifier.width(numbers).padding(end = 6.dp), style = tertiary.copy(textAlign = TextAlign.End))
        }
        val sign = when (line.kind) {
            LineKind.Added -> "+"
            LineKind.Removed -> "-"
            else -> " "
        }
        val signColor = when (line.kind) {
            LineKind.Added -> colors.successText
            LineKind.Removed -> colors.errorText
            else -> colors.textTertiary
        }
        BasicText(sign, Modifier.width(16.dp).padding(start = 4.dp), style = mono.copy(color = signColor))
        BasicText(code ?: AnnotatedString(line.text), Modifier.weight(1f), style = mono.copy(color = colors.textPrimary))
    }
}

/** A short diff drawn in place, for tool rows and approval cards. */
@Composable
fun InlineDiff(file: FileDiff, maxLines: Int = 400, numbers: Boolean = false) {
    val lines = file.lines.take(maxLines)
    val code = highlightedLines(lines, file.path)
    val width = if (numbers) numberWidth(lines) else null
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        lines.forEachIndexed { index, line -> DiffRow(line, code?.getOrNull(index), width) }
    }
}

/** "+12 -3" in the success and error text colors. */
@Composable
fun diffStat(additions: Int, deletions: Int): AnnotatedString {
    val colors = FactoryTheme.colors
    return buildAnnotatedString {
        withStyle(SpanStyle(color = colors.successText)) { append("+$additions") }
        append(' ')
        withStyle(SpanStyle(color = colors.errorText)) { append("-$deletions") }
    }
}
