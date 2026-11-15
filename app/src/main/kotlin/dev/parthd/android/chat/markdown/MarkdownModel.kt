package dev.parthd.android.chat.markdown

import androidx.compose.runtime.Immutable
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.Block
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.InlineParserState
import org.commonmark.parser.beta.ParsedInline

/** Markdown as the chat renders it: GitHub flavored, plus `$math$`, `$$math$$`, and mermaid fences, as desktop does. */
@Immutable
sealed interface MdBlock {
    @Immutable data class Paragraph(val inlines: List<MdInline>) : MdBlock

    @Immutable data class Heading(val level: Int, val inlines: List<MdInline>) : MdBlock

    /** [closed] is false while the fence is still streaming. */
    @Immutable data class Code(val language: String, val text: String, val closed: Boolean = true) : MdBlock

    @Immutable data class Math(val tex: String) : MdBlock

    @Immutable data class Mermaid(val source: String, val closed: Boolean = true) : MdBlock

    @Immutable data class Quote(val blocks: List<MdBlock>) : MdBlock

    /** [checked] is null for a plain item, true or false for a task list item. */
    @Immutable data class Item(val blocks: List<MdBlock>, val checked: Boolean? = null)

    @Immutable data class ListBlock(val ordered: Boolean, val start: Int, val items: List<Item>) : MdBlock

    enum class Align { Start, Center, End }

    @Immutable data class Table(val header: List<List<MdInline>>, val rows: List<List<List<MdInline>>>, val aligns: List<Align>) : MdBlock

    data object Rule : MdBlock
}

@Immutable
sealed interface MdInline {
    @Immutable data class Text(val text: String) : MdInline

    @Immutable data class Code(val text: String) : MdInline

    @Immutable data class Emphasis(val children: List<MdInline>) : MdInline

    @Immutable data class Strong(val children: List<MdInline>) : MdInline

    @Immutable data class Strike(val children: List<MdInline>) : MdInline

    @Immutable data class Link(val url: String, val children: List<MdInline>) : MdInline

    @Immutable data class Image(val url: String, val alt: String) : MdInline

    @Immutable data class Math(val tex: String) : MdInline

    data object SoftBreak : MdInline

    data object HardBreak : MdInline
}

private class InlineMath(val tex: String) : CustomNode()

/**
 * `$tex$` and `$$tex$$` inside a paragraph. As in pandoc, the opening `$` must not be followed by
 * a space and the closing one must not be preceded by a space or followed by a digit, so prices
 * like "$5 and $10" stay text.
 */
private class InlineMathParser : InlineContentParser {
    override fun tryParse(inlineParserState: InlineParserState): ParsedInline? {
        val scanner = inlineParserState.scanner()
        val start = scanner.position()
        val fence = scanner.matchMultiple('$')
        if (fence > 2) return ParsedInline.none()
        val contentStart = scanner.position()
        if (scanner.peek() == ' ' || scanner.peek() == '\n' || !scanner.hasNext()) {
            scanner.setPosition(start)
            return ParsedInline.none()
        }
        while (scanner.hasNext()) {
            if (scanner.find('$') < 0) break
            val contentEnd = scanner.position()
            val previous = scanner.peekPreviousCodePoint()
            val closing = scanner.matchMultiple('$')
            if (closing == fence && previous != ' '.code && previous != '\\'.code && !scanner.peek().isDigit()) {
                val tex = scanner.getSource(contentStart, contentEnd).content
                if (tex.isNotBlank()) return ParsedInline.of(InlineMath(tex), scanner.position())
            }
        }
        scanner.setPosition(start)
        return ParsedInline.none()
    }
}

private object InlineMathFactory : InlineContentParserFactory {
    override fun getTriggerCharacters(): Set<Char> = setOf('$')

    override fun create(): InlineContentParser = InlineMathParser()
}

private fun parserBuilder(): Parser.Builder = Parser.builder()
    .extensions(
        listOf(
            TablesExtension.create(),
            StrikethroughExtension.create(),
            AutolinkExtension.create(),
            TaskListItemsExtension.create(),
        ),
    )
    .customInlineContentParserFactory(InlineMathFactory)

private val parser: Parser = parserBuilder().build()

private val spanParser: Parser = parserBuilder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()

/** Desktop renders ```math fences as display math too, so display math is rewritten into one. */
private const val MATH_FENCE = "math"

/**
 * Turns `$$ … $$` and `\[ … \]` display math on their own lines into a fence the block parser
 * keeps verbatim. Lines inside code fences are left alone. An unclosed block runs to the end, so
 * streaming math shows as math before it closes.
 */
internal fun fenceDisplayMath(text: String): String {
    if (!text.contains("$$") && !text.contains("\\[")) return text
    val out = StringBuilder(text.length + 32)
    val lines = text.split('\n')
    var fence: String? = null
    var index = 0
    while (index < lines.size) {
        val line = lines[index]
        val trimmed = line.trim()
        if (fence != null) {
            if (trimmed.startsWith(fence)) fence = null
            out.append(line).append('\n')
            index++
            continue
        }
        val codeFence = Regex("^(`{3,}|~{3,})").find(trimmed)?.value
        if (codeFence != null) {
            fence = codeFence
            out.append(line).append('\n')
            index++
            continue
        }
        val (open, close) = when {
            trimmed.startsWith("$$") -> "$$" to "$$"
            trimmed.startsWith("\\[") -> "\\[" to "\\]"
            else -> null to null
        }
        val rest = open?.let { trimmed.removePrefix(it).trimEnd() }.orEmpty()
        val oneLine = close != null && rest.length > close.length && rest.endsWith(close) && rest.removeSuffix(close).isNotBlank()
        // Only a bare delimiter line opens a block; "$$5 off" or indented code stays text.
        val opens = close != null && !line.startsWith("    ") && !line.startsWith("\t") && (rest.isEmpty() || oneLine)
        if (!opens) {
            out.append(line).append('\n')
            index++
            continue
        }
        val body = StringBuilder()
        var closed = false
        index++
        if (oneLine) {
            body.append(rest.removeSuffix(close!!).trim())
            closed = true
        } else {
            while (index < lines.size) {
                val inner = lines[index].trimEnd()
                index++
                if (inner.endsWith(close!!)) {
                    body.append(inner.removeSuffix(close))
                    closed = true
                    break
                }
                body.append(inner).append('\n')
            }
        }
        out.append("````").append(MATH_FENCE).append('\n').append(body.toString().trim('\n')).append('\n')
        if (closed) out.append("````\n")
    }
    return out.removeSuffix("\n").toString()
}

fun parseMarkdown(text: String): List<MdBlock> = blocksOf(parser.parse(fenceDisplayMath(text)))

/** Text that [MarkdownStream] parses whole: display math is rewritten before parsing, and the cut is found by \n line ends. */
private val wholeTextMarks = listOf("$$", "\\[", "\r")

/**
 * Parses a reply as it streams, giving what [parseMarkdown] gives for the same text. Text that only
 * grows is parsed again from the last top-level block whose start is decided, since that start
 * closed every block above it, and closed blocks never change. An edit or a retraction starts over.
 * A link reference definition can change links in any block, so once one appears the reply is
 * parsed whole.
 */
internal class MarkdownStream {
    private var text = ""
    private var cut = 0
    private var settled: List<MdBlock> = emptyList()
    private var whole = false

    fun parse(next: String): List<MdBlock> {
        val grown = next.startsWith(text)
        if (!grown) {
            cut = 0
            settled = emptyList()
            whole = false
        }
        val scanFrom = if (grown) (text.length - 1).coerceAtLeast(0) else 0
        text = next
        whole = whole || wholeTextMarks.any { next.indexOf(it, scanFrom) >= 0 }
        if (whole) return parseMarkdown(next)
        val tail = next.substring(cut)
        val document = spanParser.parse(tail)
        if ("]:" in tail && document.definesLinks()) {
            whole = true
            return parseMarkdown(next)
        }
        val children = document.children().toList()
        val starts = children.map { cut + it.sourceSpans.first().inputIndex }
        val open = children.indices.indexOfLast { next.linesEnd(starts[it], children[it].decidingLines()) }.coerceAtLeast(0)
        settled = settled + children.subList(0, open).mapNotNull(::blockOf)
        if (open > 0) cut = next.lastIndexOf('\n', starts[open]) + 1
        return settled + children.subList(open, children.size).mapNotNull(::blockOf)
    }
}

/**
 * Lines a top-level block needs before its start is decided. A table takes its header from the
 * paragraph above at its delimiter row, and a delimiter row that grows invalid hands it back.
 */
private fun Node.decidingLines(): Int = if (this is TableBlock) 2 else 1

private fun Node.definesLinks(): Boolean = this is LinkReferenceDefinition || children().any { it is Block && it.definesLinks() }

private fun String.linesEnd(from: Int, lines: Int): Boolean {
    var at = from
    repeat(lines) {
        at = indexOf('\n', at) + 1
        if (at == 0) return false
    }
    return true
}

private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }

private fun blocksOf(parent: Node): List<MdBlock> = parent.children().mapNotNull(::blockOf).toList()

private fun blockOf(node: Node): MdBlock? = when (node) {
    is Paragraph -> MdBlock.Paragraph(inlinesOf(node))
    is Heading -> MdBlock.Heading(node.level, inlinesOf(node))
    is FencedCodeBlock -> {
        val info = node.info.orEmpty().trim()
        val language = info.substringBefore(' ').lowercase()
        // The parser keeps a trailing newline on fenced content.
        val literal = node.literal.orEmpty().removeSuffix("\n")
        val closed = node.closingFenceLength != null
        when (language) {
            MATH_FENCE -> MdBlock.Math(literal)
            "mermaid" -> MdBlock.Mermaid(literal, closed)
            else -> MdBlock.Code(language, literal, closed)
        }
    }
    is IndentedCodeBlock -> MdBlock.Code("", node.literal.orEmpty().removeSuffix("\n"))
    is HtmlBlock -> MdBlock.Paragraph(listOf(MdInline.Text(node.literal.orEmpty().trimEnd())))
    is BlockQuote -> MdBlock.Quote(blocksOf(node))
    is BulletList -> MdBlock.ListBlock(ordered = false, start = 1, items = itemsOf(node))
    is OrderedList -> MdBlock.ListBlock(ordered = true, start = node.markerStartNumber ?: 1, items = itemsOf(node))
    is ThematicBreak -> MdBlock.Rule
    is TableBlock -> tableOf(node)
    else -> null
}

private fun itemsOf(list: Node): List<MdBlock.Item> = list.children().filterIsInstance<ListItem>().map { item ->
    val marker = item.firstChild as? TaskListItemMarker
    MdBlock.Item(blocksOf(item), marker?.isChecked)
}.toList()

private fun tableOf(table: TableBlock): MdBlock.Table {
    fun cells(row: Node) = row.children().filterIsInstance<TableCell>().toList()
    val head = table.children().filterIsInstance<TableHead>().firstOrNull()?.children()?.filterIsInstance<TableRow>()?.firstOrNull()
    val headerCells = head?.let(::cells).orEmpty()
    val aligns = headerCells.map {
        when (it.alignment) {
            TableCell.Alignment.CENTER -> MdBlock.Align.Center
            TableCell.Alignment.RIGHT -> MdBlock.Align.End
            else -> MdBlock.Align.Start
        }
    }
    val rows = table.children().filterIsInstance<TableBody>().flatMap { body ->
        body.children().filterIsInstance<TableRow>().map { row -> cells(row).map(::inlinesOf) }
    }.toList()
    return MdBlock.Table(headerCells.map(::inlinesOf), rows, aligns)
}

private fun inlinesOf(parent: Node): List<MdInline> {
    val out = mutableListOf<MdInline>()
    for (node in parent.children()) {
        val inline = when (node) {
            is Text -> MdInline.Text(node.literal)
            is Code -> MdInline.Code(node.literal)
            is Emphasis -> MdInline.Emphasis(inlinesOf(node))
            is StrongEmphasis -> MdInline.Strong(inlinesOf(node))
            is Strikethrough -> MdInline.Strike(inlinesOf(node))
            is Link -> MdInline.Link(node.destination, inlinesOf(node))
            is Image -> MdInline.Image(node.destination, plainText(inlinesOf(node)))
            is InlineMath -> MdInline.Math(node.tex)
            is SoftLineBreak -> MdInline.SoftBreak
            is HardLineBreak -> MdInline.HardBreak
            is HtmlInline -> MdInline.Text(node.literal)
            else -> null
        } ?: continue
        // Adjacent text nodes come from escapes and entities; one run keeps spans simple.
        val last = out.lastOrNull()
        if (inline is MdInline.Text && last is MdInline.Text) out[out.lastIndex] = MdInline.Text(last.text + inline.text) else out += inline
    }
    return out
}

fun plainText(inlines: List<MdInline>): String = buildString {
    for (inline in inlines) {
        when (inline) {
            is MdInline.Text -> append(inline.text)
            is MdInline.Code -> append(inline.text)
            is MdInline.Emphasis -> append(plainText(inline.children))
            is MdInline.Strong -> append(plainText(inline.children))
            is MdInline.Strike -> append(plainText(inline.children))
            is MdInline.Link -> append(plainText(inline.children))
            is MdInline.Image -> append(inline.alt)
            is MdInline.Math -> append(inline.tex)
            MdInline.SoftBreak -> append(' ')
            MdInline.HardBreak -> append('\n')
        }
    }
}
