package dev.parthd.android.chat.markdown

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import dev.parthd.android.screens.screenshot
import dev.parthd.android.ui.theme.FactoryTheme
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
    fun aTableInAQuoteStillRenders() {
        compose.screenshot("102-quoted-table", width = 320.dp, dir = File("build/screenshots")) {
            Markdown("> | File | Lines |\n> |---|---|\n> | `stopwatch.py` | 35 |", FactoryTheme.type.body)
        }
        compose.onNodeWithText("35", useUnmergedTree = true).assertExists()
    }
}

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
