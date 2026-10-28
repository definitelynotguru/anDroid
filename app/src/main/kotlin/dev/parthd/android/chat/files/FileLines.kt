package dev.parthd.android.chat.files

import androidx.compose.ui.text.AnnotatedString
import dev.parthd.android.chat.markdown.MAX_HIGHLIGHT_LINES
import dev.parthd.android.chat.markdown.highlight
import dev.parthd.android.ui.theme.FactoryColors

/** A file's lines, without the empty one after a final newline. */
internal fun fileLines(content: String): List<String> {
    val lines = content.split('\n')
    return if (lines.size > 1 && lines.last().isEmpty()) lines.dropLast(1) else lines
}

/**
 * Each line of [content] highlighted as [language], or null to draw it plain. The file is
 * highlighted whole, so a construct that spans lines, such as a block comment, keeps its color.
 */
internal fun highlightedFileLines(content: String, language: String, colors: FactoryColors): List<AnnotatedString>? {
    val lines = fileLines(content)
    if (language.isEmpty() || lines.size > MAX_HIGHLIGHT_LINES) return null
    val whole = highlight(lines.joinToString("\n"), language, colors)
    var start = 0
    return lines.map { line -> whole.subSequence(start, start + line.length).also { start += line.length + 1 } }
}
