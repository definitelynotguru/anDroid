package dev.parthd.android.chat.markdown

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.parthd.android.R
import dev.parthd.android.ui.components.edgeFade
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.android.ui.theme.GeistMono

/**
 * Chat markdown with desktop's spacing: 8dp between paragraphs, 24dp above headings, 24dp list
 * indent, a 4dp quote rule, and bordered tables that scroll sideways. [style] is the body text;
 * every other size follows it in desktop's ratios.
 */
@Composable
fun Markdown(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    val stream = remember { MarkdownStream() }
    val blocks = remember(text) { stream.parse(text) }
    MarkdownBlocks(blocks, style, modifier)
}

/**
 * A key that follows a block when blocks are inserted above it, so a code block's "Show more" or a
 * diagram's state stays with its own source. Code and diagrams are told apart by their first line,
 * which no longer changes once a streaming fence has moved past it.
 */
internal fun blockKeys(blocks: List<MdBlock>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return blocks.mapIndexed { index, block ->
        val base = when (block) {
            is MdBlock.Code -> "code:${block.language}:${block.text.substringBefore('\n')}"
            is MdBlock.Mermaid -> "mermaid:${block.source.substringBefore('\n')}"
            is MdBlock.Math -> "math:${block.tex}"
            else -> return@mapIndexed "block:$index"
        }
        val count = seen.getOrDefault(base, 0)
        seen[base] = count + 1
        "$base#$count"
    }
}

@Composable
fun MarkdownBlocks(blocks: List<MdBlock>, style: TextStyle, modifier: Modifier = Modifier) {
    val keys = remember(blocks) { blockKeys(blocks) }
    Column(modifier) {
        blocks.forEachIndexed { index, block ->
            if (index > 0) {
                val gap = when (block) {
                    is MdBlock.Heading -> 20.dp
                    is MdBlock.Rule -> 16.dp
                    else -> if (blocks[index - 1] is MdBlock.Rule) 16.dp else 8.dp
                }
                Box(Modifier.height(gap))
            }
            key(keys[index]) { Block(block, style) }
        }
    }
}

private fun TextStyle.scaled(px: Float) = copy(fontSize = fontSize * (px / 13f))

@Composable
private fun inlineStyles(style: TextStyle): InlineStyles {
    val colors = FactoryTheme.colors
    return InlineStyles(
        code = SpanStyle(fontFamily = GeistMono, fontSize = 0.88.em, background = colors.codeBackground),
        link = colors.link,
    )
}

@Composable
private fun Inlines(inlines: List<MdInline>, style: TextStyle, modifier: Modifier = Modifier) {
    val styles = inlineStyles(style)
    val text = remember(inlines, styles.link, styles.code) { inlineText(inlines, styles) }
    BasicText(text.text, modifier, style = style, inlineContent = inlineMath(text.math, style))
}

@Composable
private fun Block(block: MdBlock, style: TextStyle) {
    val colors = FactoryTheme.colors
    when (block) {
        is MdBlock.Paragraph -> Inlines(block.inlines, style)
        is MdBlock.Heading -> {
            val heading = (if (block.level <= 2) style.scaled(14f) else style).copy(
                fontWeight = FontWeight.SemiBold,
                lineHeight = 1.25.em,
                color = if (block.level == 6) style.color.copy(alpha = 0.7f) else style.color,
            )
            Inlines(block.inlines, heading, Modifier.padding(bottom = if (block.level == 2) 4.dp else 0.dp))
        }
        is MdBlock.Code -> CodeBlock(block.language, block.text)
        is MdBlock.Math -> MathBlock(block.tex, style)
        is MdBlock.Mermaid -> MermaidBlock(block.source, block.closed)
        // The bar is drawn rather than laid out beside the text, since a fill-height bar needs intrinsic
        // measurement, which a table's or a math block's BoxWithConstraints cannot answer.
        is MdBlock.Quote -> MarkdownBlocks(
            block.blocks,
            style.copy(color = colors.textSecondary),
            Modifier
                .drawBehind { drawRect(colors.borderInner, size = Size(4.dp.toPx(), size.height)) }
                .padding(start = 20.dp, end = 16.dp),
        )
        is MdBlock.ListBlock -> ListBlock(block, style, depth = 0)
        is MdBlock.Table -> Table(block, style.scaled(12f))
        MdBlock.Rule -> Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    }
}

private val bullets = listOf("•", "◦", "▪")

@Composable
private fun ListBlock(list: MdBlock.ListBlock, style: TextStyle, depth: Int) {
    val colors = FactoryTheme.colors
    val tasks = list.items.any { it.checked != null }
    val markerStyle = style.copy(color = colors.textSecondary, textAlign = TextAlign.End)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val markerWidth = remember(measurer, list.ordered, list.start, list.items.size, depth, tasks, markerStyle, density) {
        if (tasks) {
            24.dp
        } else {
            val widestPx = if (list.ordered && list.items.isNotEmpty()) {
                val last = list.start + list.items.lastIndex
                val digits = maxOf(list.start.toString().length, last.toString().length)
                val widestDigit = ('0'..'9').maxBy { digit ->
                    measurer.measure(digit.toString(), markerStyle, maxLines = 1, softWrap = false).size.width
                }
                maxOf(
                    measurer.measure("${widestDigit.toString().repeat(digits)}.", markerStyle, maxLines = 1, softWrap = false).size.width,
                    measurer.measure("$last.", markerStyle, maxLines = 1, softWrap = false).size.width,
                )
            } else {
                measurer.measure(bullets[depth % bullets.size], markerStyle, maxLines = 1, softWrap = false).size.width
            }
            maxOf(18.dp, with(density) { widestPx.toDp() })
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        list.items.forEachIndexed { index, item ->
            Row {
                when {
                    item.checked != null -> Box(Modifier.width(24.dp).padding(top = 3.dp)) { TaskBox(item.checked) }
                    tasks -> Box(Modifier.width(24.dp))
                    else -> BasicText(
                        if (list.ordered) "${list.start + index}." else bullets[depth % bullets.size],
                        Modifier.padding(end = 6.dp).width(markerWidth),
                        style = markerStyle,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Column(Modifier.weight(1f)) {
                    item.blocks.forEachIndexed { blockIndex, block ->
                        if (blockIndex > 0) Box(Modifier.height(if (block is MdBlock.ListBlock) 4.dp else 8.dp))
                        if (block is MdBlock.ListBlock) ListBlock(block, style, depth + 1) else Block(block, style)
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskBox(checked: Boolean) {
    val colors = FactoryTheme.colors
    val shape = RoundedCornerShape(3.dp)
    Box(
        modifier = Modifier
            .size(14.dp)
            .background(if (checked) colors.accentFill else colors.surface, shape)
            .border(1.dp, if (checked) colors.accentFill else colors.borderStrong, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Image(
                painterResource(R.drawable.ic_check),
                contentDescription = null,
                modifier = Modifier.size(10.dp),
                colorFilter = ColorFilter.tint(colors.onAccent),
            )
        }
    }
}

@Composable
private fun Table(table: MdBlock.Table, style: TextStyle) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.surface
    val border = colors.borderInner
    val columns = maxOf(table.header.size, table.rows.maxOfOrNull { it.size } ?: 0)
    if (columns == 0) return
    val maxColumn = with(LocalDensity.current) { 320.dp.roundToPx() }
    val rows = listOf(table.header) + table.rows
    val grid = remember { GridLines() }
    BoxWithConstraints {
        val room = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        val scroll = rememberScrollState()
        Box(Modifier.edgeFade(scroll).horizontalScroll(scroll)) {
            Layout(
                modifier = Modifier
                    .border(1.dp, border, shape)
                    .padding(1.dp)
                    .drawBehind {
                        val stroke = 1.dp.toPx()
                        grid.xs.forEach { drawRect(border, Offset(it.toFloat(), 0f), Size(stroke, size.height)) }
                        grid.ys.forEach { drawRect(border, Offset(0f, it.toFloat()), Size(size.width, stroke)) }
                    },
                content = {
                    rows.forEachIndexed { rowIndex, row ->
                        for (column in 0 until columns) {
                            val cell = row.getOrNull(column).orEmpty()
                            val align = when (table.aligns.getOrNull(column)) {
                                MdBlock.Align.Center -> TextAlign.Center
                                MdBlock.Align.End -> TextAlign.End
                                else -> TextAlign.Start
                            }
                            val cellStyle = style.copy(
                                textAlign = align,
                                fontWeight = if (rowIndex == 0) FontWeight.SemiBold else style.fontWeight,
                            )
                            Inlines(cell, cellStyle, Modifier.padding(horizontal = 13.dp, vertical = 8.dp))
                        }
                    }
                },
            ) { measurables, _ ->
                val rowCount = rows.size
                val most = IntArray(columns) { column ->
                    (0 until rowCount).maxOf { row -> measurables[row * columns + column].maxIntrinsicWidth(Constraints.Infinity) }
                        .coerceAtMost(maxColumn)
                }
                val least = IntArray(columns) { column ->
                    (0 until rowCount).maxOf { row -> measurables[row * columns + column].minIntrinsicWidth(Constraints.Infinity) }
                        .coerceAtMost(most[column])
                }
                val line = 1.dp.roundToPx()
                val widths = columnWidths(least, most, room - line * (columns + 1))
                val placeables = measurables.mapIndexed { index, measurable ->
                    val width = widths[index % columns]
                    measurable.measure(Constraints(minWidth = width, maxWidth = width))
                }
                val heights = IntArray(rowCount) { row -> (0 until columns).maxOf { placeables[row * columns + it].height } }
                val totalWidth = widths.sum() + line * (columns - 1)
                val totalHeight = heights.sum() + line * (rowCount - 1)
                grid.xs = IntArray(columns - 1) { column -> (0..column).sumOf { widths[it] } + line * column }
                grid.ys = IntArray(rowCount - 1) { row -> (0..row).sumOf { heights[it] } + line * row }
                layout(totalWidth, totalHeight) {
                    var y = 0
                    for (row in 0 until rowCount) {
                        var x = 0
                        for (column in 0 until columns) {
                            placeables[row * columns + column].place(x, y)
                            x += widths[column] + line
                        }
                        y += heights[row] + line
                    }
                }
            }
        }
    }
}

/**
 * Each column's width when the cells get [room] in all: its widest cell when every column fits, and
 * otherwise its longest word plus a share of the room left in proportion to how much it wanted beyond
 * that. When not even the longest words fit, the table scrolls anyway, so each column takes its widest
 * cell again, and a long-text column reads as lines rather than a word a row.
 */
internal fun columnWidths(least: IntArray, most: IntArray, room: Int): IntArray {
    val wanted = most.sum()
    val needed = least.sum()
    if (wanted <= room || needed > room) return most
    val spare = (room - needed).toLong()
    return IntArray(most.size) { least[it] + (spare * (most[it] - least[it]) / (wanted - needed)).toInt() }
}

private class GridLines {
    var xs = IntArray(0)
    var ys = IntArray(0)
}
