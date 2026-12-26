package dev.parthd.android.chat.markdown

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme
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
class MarkdownRenderTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun twoAndThreeDigitOrderedListMarkersStaySingleLineAndKeepItemsAligned() {
        val markdown = """
            58. Fifty-eight
            59. Fifty-nine
            60. Sixty

            Second list

            99. Ninety-nine
            100. One hundred
            101. One hundred one
        """.trimIndent()
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(360.dp)) {
                    Markdown(markdown, FactoryTheme.type.body.copy(color = FactoryTheme.colors.textPrimary))
                }
            }
        }
        compose.waitForIdle()

        for (marker in listOf("58.", "59.", "60.", "99.", "100.", "101.")) {
            val layout = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(marker, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertEquals("marker $marker must stay on one line", 1, layout.single().lineCount)
        }

        val twoDigitLefts = listOf("Fifty-eight", "Fifty-nine", "Sixty").map {
            compose.onNodeWithText(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
        }
        assertEquals("two-digit list items share left edge", twoDigitLefts.first(), twoDigitLefts[1], 0.5f)
        assertEquals("two-digit list items share left edge", twoDigitLefts.first(), twoDigitLefts[2], 0.5f)

        val threeDigitLefts = listOf("Ninety-nine", "One hundred", "One hundred one").map {
            compose.onNodeWithText(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
        }
        assertEquals("three-digit list items share left edge", threeDigitLefts.first(), threeDigitLefts[1], 0.5f)
        assertEquals("three-digit list items share left edge", threeDigitLefts.first(), threeDigitLefts[2], 0.5f)

        val marker99Right = compose.onNodeWithText("99.", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.right
        val marker100Right = compose.onNodeWithText("100.", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.right
        assertEquals("ordered markers right-align inside their column", marker99Right, marker100Right, 0.5f)
    }

    @Test
    fun scaledOrderedListMarkersStillStayOnOneLine() {
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.5f)) {
                    Box(Modifier.width(360.dp)) {
                        Markdown("58. Scaled item\n59. Next item", FactoryTheme.type.body.copy(color = FactoryTheme.colors.textPrimary))
                    }
                }
            }
        }
        compose.waitForIdle()

        for (marker in listOf("58.", "59.")) {
            val layout = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(marker, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertEquals("scaled marker $marker must stay on one line", 1, layout.single().lineCount)
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp-xxhdpi")
    fun wideCodeBlockFadesOnlyEdgesWithMoreToScroll() {
        var surface = Color.Unspecified
        val wideLine = "█".repeat(120)
        compose.setContent {
            FactoryTheme {
                surface = FactoryTheme.colors.surface
                Box(Modifier.width(320.dp)) {
                    CodeBlock("text", wideLine)
                }
            }
        }
        compose.waitForIdle()

        val scroller = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
        fun range() = scroller.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue("wide code block scrolls horizontally", range().maxValue() > 0f)

        val startBitmap = scroller.captureToImage().asAndroidBitmap()
        val midY = startBitmap.height / 2
        val centerPixel = Color(startBitmap.getPixel(startBitmap.width / 2, midY))
        assertTrue("center code glyphs are visible (not surface color $surface)", !close(centerPixel, surface))
        val rightAtStart = Color(startBitmap.getPixel(startBitmap.width - 1, midY))
        assertTrue("right edge fades to surface while more code scrolls forward, got $rightAtStart vs $surface", close(rightAtStart, surface))

        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { it(range().maxValue() / 2f, 0f) }
        compose.waitForIdle()
        val midBitmap = scroller.captureToImage().asAndroidBitmap()
        val leftAtMid = Color(midBitmap.getPixel(0, midY))
        val rightAtMid = Color(midBitmap.getPixel(midBitmap.width - 1, midY))
        assertTrue("left edge fades to surface when scrolled past start, got $leftAtMid vs $surface", close(leftAtMid, surface))
        assertTrue("right edge fades to surface when more remains ahead, got $rightAtMid vs $surface", close(rightAtMid, surface))

        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { it(range().maxValue(), 0f) }
        compose.waitForIdle()
        assertEquals("code block scrolled to end", range().maxValue(), range().value(), 1f)
        val endBitmap = scroller.captureToImage().asAndroidBitmap()
        val leftAtEnd = Color(endBitmap.getPixel(0, midY))
        assertTrue("left edge still fades at end, got $leftAtEnd vs $surface", close(leftAtEnd, surface))
    }

    private fun close(a: Color, b: Color) =
        listOf(a.red - b.red, a.green - b.green, a.blue - b.blue).all { abs(it) < 0.03f }
}
