package dev.parthd.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.android.ui.theme.GeistMono

sealed interface MarkdownBlock {
    data class Paragraph(val text: String) : MarkdownBlock

    data class Heading(val level: Int, val text: String) : MarkdownBlock

    data class Code(val language: String, val text: String) : MarkdownBlock
}

private val heading = Regex("""^(#{1,6})\s+(.*)$""")

/**
 * The few markdown shapes the chat renders: paragraphs, headings, and fenced code. An unclosed
 * fence runs to the end, so a streaming code block shows as code before its fence closes.
 */
fun parseMarkdown(text: String): List<MarkdownBlock> {
    val blocks = mutableListOf<MarkdownBlock>()
    val paragraph = mutableListOf<String>()
    fun flush() {
        if (paragraph.isNotEmpty()) blocks += MarkdownBlock.Paragraph(paragraph.joinToString("\n"))
        paragraph.clear()
    }
    val lines = text.lines()
    var index = 0
    while (index < lines.size) {
        val line = lines[index]
        val fence = line.trimStart()
        when {
            fence.startsWith("```") -> {
                flush()
                val language = fence.removePrefix("```").trim()
                val code = mutableListOf<String>()
                index++
                while (index < lines.size && !lines[index].trimStart().startsWith("```")) code += lines[index++]
                blocks += MarkdownBlock.Code(language, code.joinToString("\n"))
            }
            line.isBlank() -> flush()
            heading.matches(line) -> {
                flush()
                val match = heading.matchEntire(line)!!
                blocks += MarkdownBlock.Heading(match.groupValues[1].length, match.groupValues[2].trim())
            }
            else -> paragraph += line
        }
        index++
    }
    flush()
    return blocks
}

/** Inline `code` and **bold**. Anything else stays as typed. */
fun inlineMarkdown(text: String, code: SpanStyle): AnnotatedString = buildAnnotatedString {
    var index = 0
    while (index < text.length) {
        when {
            text[index] == '`' -> {
                val end = text.indexOf('`', index + 1)
                if (end < 0) {
                    append(text.substring(index))
                    index = text.length
                } else {
                    withStyle(code) { append(text.substring(index + 1, end)) }
                    index = end + 1
                }
            }
            text.startsWith("**", index) -> {
                val end = text.indexOf("**", index + 2)
                if (end < 0) {
                    append(text.substring(index))
                    index = text.length
                } else {
                    withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append(text.substring(index + 2, end)) }
                    index = end + 2
                }
            }
            else -> {
                val next = listOf(text.indexOf('`', index), text.indexOf("**", index)).filter { it >= 0 }.minOrNull() ?: text.length
                append(text.substring(index, next))
                index = next
            }
        }
    }
}

@Composable
fun Markdown(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val blocks = remember(text) { parseMarkdown(text) }
    val code = SpanStyle(fontFamily = GeistMono, fontSize = 13.sp, background = colors.codeBackground)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in blocks) {
            when (block) {
                is MarkdownBlock.Paragraph -> BasicText(inlineMarkdown(block.text, code), style = style)
                is MarkdownBlock.Heading -> BasicText(
                    inlineMarkdown(block.text, code),
                    style = style.copy(fontWeight = FontWeight.Medium, fontSize = if (block.level <= 2) 17.sp else style.fontSize),
                )
                is MarkdownBlock.Code -> BasicText(
                    text = block.text,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.codeBackground, FactoryTheme.shapes.surface)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    style = FactoryTheme.type.mono.copy(color = colors.textPrimary),
                    softWrap = false,
                )
            }
        }
    }
}
