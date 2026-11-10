package dev.parthd.android.chat.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.parthd.android.screens.screenshot
import dev.parthd.android.ui.theme.FactoryTheme
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownTableTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun aTableThatCanWrapFitsThePhoneWidth() {
        compose.screenshot("102-table", width = 320.dp, dir = File("build/screenshots")) { Markdown(QA_TABLE, FactoryTheme.type.body) }
        val screen = compose.onRoot().fetchSemanticsNode().size.width
        for (cell in listOf("Lines", "35", "62", "51", "11")) {
            // Unclipped, since boundsInRoot stops at the scroll's edge and hides the overflow.
            val node = compose.onNodeWithText(cell, useUnmergedTree = true).fetchSemanticsNode()
            val right = node.positionInRoot.x + node.size.width
            assertTrue("$cell ends at ${right}px, past the ${screen}px screen", right <= screen)
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp-xxhdpi")
    fun aTableTooWideForAPhoneKeepsShortCellsOnOneLineGivesTheLongColumnItsWidthAndFadesWhereItScrolls() {
        var page = Color.Unspecified
        var border = Color.Unspecified
        compose.screenshot("117-table", width = 380.dp, dir = File("build/screenshots")) {
            page = FactoryTheme.colors.page
            border = FactoryTheme.colors.borderInner
            Markdown(FILES_TABLE, FactoryTheme.type.body.copy(color = FactoryTheme.colors.textPrimary))
        }
        for (cell in listOf("pocket_ledger/ledger.py", "5600 B", "parthd")) {
            val rows = mutableListOf<TextLayoutResult>()
            compose.onAllNodesWithText(cell, useUnmergedTree = true)[0].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(rows) }
            assertEquals("$cell wraps", 1, rows.single().lineCount)
        }
        val description = compose.onNodeWithText("The command-line entry point", substring = true, useUnmergedTree = true).fetchSemanticsNode()
        val widest = with(compose.density) { (320.dp - 26.dp).toPx() }
        assertEquals("the Description column's text width", widest, description.size.width.toFloat(), 1f)

        val table = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
        assertTrue("the table scrolls", table.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() > 0f)
        val bitmap = table.captureToImage().asAndroidBitmap()
        val start = Color(bitmap.getPixel(1, bitmap.height / 2))
        val end = Color(bitmap.getPixel(bitmap.width - 2, 1))
        assertTrue("the start edge, with nothing before it, shows the border, but is $start", close(start, border))
        assertTrue("the end edge, with more to scroll, fades to the page, but is $end", close(end, page))
    }

    private fun close(a: Color, b: Color) = listOf(a.red - b.red, a.green - b.green, a.blue - b.blue).all { abs(it) < 0.02f }
    @Test
    fun aTableInAQuoteStillRenders() {
        compose.screenshot("102-quoted-table", width = 320.dp, dir = File("build/screenshots")) {
            Markdown("> | File | Lines |\n> |---|---|\n> | `stopwatch.py` | 35 |", FactoryTheme.type.body)
        }
        compose.onNodeWithText("35", useUnmergedTree = true).assertExists()
    }
}

/** A QA reply whose Description column a phone squeezed to a word a row. */
private val FILES_TABLE = """
    || Name | Path | Size | Owner | Description |
    ||---|---|---|---|---|
    || ledger.py | pocket_ledger/ledger.py | 5600 B | parthd | Core persistence and reporting module for the budget tracker. It manages the SQLite database (`ledger.db` by default), records every transaction with its category and date, and builds the monthly summaries the CLI prints. |
    || cli.py | pocket_ledger/cli.py | 3100 B | parthd | The command-line entry point. It parses the add, list, and report subcommands, validates amounts and dates, and hands each request to the ledger module before formatting the result as a table. |
    || README.md | README.md | 1200 B | parthd | Project overview with install steps, a quick-start walkthrough of adding and listing expenses, and notes on where the database file lives on each platform. |
""".trimMargin()
/** The QA run's reply, whose Lines column ran off a phone's screen. */
private val QA_TABLE = """
    |~/qa-scratch contains 2 source files (plus cached bytecode):
    |
    || File | Lines |
    ||---|---|
    || `stopwatch.py` | 35 |
    || `test_stopwatch.py` | 62 |
    || `__pycache__/test_stopwatch.cpython-312.pyc` | 51 |
    || `__pycache__/stopwatch.cpython-312.pyc` | 11 |
""".trimMargin()
