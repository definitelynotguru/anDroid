package dev.parthd.android.ui.components

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.DarkFactoryColors
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h800dp-xxhdpi")
class ControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun fullWidthButtonDrawsVisibleFillAcrossContainerWidth() {
        compose.setContent {
            FactoryTheme(dark = true) {
                Box(
                    Modifier
                        .testTag("host")
                        .width(300.dp)
                        .background(FactoryTheme.colors.page),
                ) {
                    FactoryButton(
                        text = "Go",
                        onClick = {},
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        compose.waitForIdle()

        val bounds = compose.onNodeWithText("Go").getUnclippedBoundsInRoot()
        assertEquals(300f, (bounds.right - bounds.left).value, 1f)
        assertTrue("Expected at least 48dp touch height, got ${bounds.bottom - bounds.top}", (bounds.bottom - bounds.top).value >= 48f)

        val bitmap = compose.onNodeWithTag("host").captureToImage().asAndroidBitmap()
        val page = DarkFactoryColors.page.toArgb()
        val accent = DarkFactoryColors.accentFill.toArgb()
        val span = horizontalSpan(bitmap, y = bitmap.height / 2, target = accent)
        assertTrue(
            "Expected visible accent fill across full 300dp width (${bitmap.width}px), got $span",
            span != null && span.first <= 4 && span.last >= bitmap.width - 5,
        )
        assertEquals("Top touch padding outside 40dp visible fill should remain page background", page, bitmap.getPixel(bitmap.width / 2, 1))
        assertEquals("Bottom touch padding outside 40dp visible fill should remain page background", page, bitmap.getPixel(bitmap.width / 2, bitmap.height - 2))
    }

    @Test
    fun defaultWidthButtonStaysCompactWithMinimumTouchHeight() {
        compose.setContent {
            FactoryTheme(dark = true) {
                Box(
                    Modifier
                        .testTag("host")
                        .width(300.dp)
                        .background(FactoryTheme.colors.page),
                ) {
                    FactoryButton(text = "Save", onClick = {})
                }
            }
        }
        compose.waitForIdle()

        val bounds = compose.onNodeWithText("Save").getUnclippedBoundsInRoot()
        assertTrue("Expected at least 48dp touch height, got ${bounds.bottom - bounds.top}", (bounds.bottom - bounds.top).value >= 48f)
        assertTrue("Expected compact width well under 300dp, got ${bounds.right - bounds.left}", (bounds.right - bounds.left).value < 150f)

        val bitmap = compose.onNodeWithTag("host").captureToImage().asAndroidBitmap()
        val accent = DarkFactoryColors.accentFill.toArgb()
        val span = horizontalSpan(bitmap, y = bitmap.height / 2, target = accent)
        assertTrue("Expected compact accent fill span, got $span in ${bitmap.width}px", span != null && (span.last - span.first) < bitmap.width / 2)
    }

    @Test
    fun buttonAndTextFieldShareRoundedCardCorners() {
        // High-contrast host fill so DarkFactoryColors.surface (#0C0B0A) and borderInner (#2E2926) cannot blend into the background.
        val hostBackground = Color.Cyan
        compose.setContent {
            FactoryTheme(dark = true) {
                Column(
                    Modifier
                        .width(300.dp)
                        .background(hostBackground)
                        .padding(8.dp),
                ) {
                    Box(Modifier.testTag("button_host").background(hostBackground)) {
                        FactoryButton(text = "Continue", onClick = {}, modifier = Modifier.fillMaxWidth())
                    }
                    Box(Modifier.testTag("field_host").background(hostBackground)) {
                        FactoryTextField(state = rememberTextFieldState(), placeholder = "fk-...")
                    }
                }
            }
        }
        compose.waitForIdle()

        val host = hostBackground.toArgb()
        val accent = DarkFactoryColors.accentFill.toArgb()
        val surface = DarkFactoryColors.surface.toArgb()
        val border = DarkFactoryColors.borderInner.toArgb()
        val density = compose.density.density
        val inset = (1.5f * density).toInt()
        val pastCorner = (10f * density).toInt()
        val insideBorder = (2f * density).toInt()

        val buttonBitmap = compose.onNodeWithTag("button_host").captureToImage().asAndroidBitmap()
        val buttonTop = firstNonMatchingY(buttonBitmap, x = buttonBitmap.width / 2, background = host)
        val buttonLeft = firstNonMatchingX(buttonBitmap, y = buttonBitmap.height / 2, background = host)
        assertTrue("Button visible surface should start below top touch padding", buttonTop > 0 && buttonLeft >= 0)
        assertTrue(
            "Button top-left corner at 1.5dp inset should stay host background for 8dp radius",
            closeColor(host, buttonBitmap.getPixel(buttonLeft + inset, buttonTop + inset), tolerance = 4),
        )
        assertTrue(
            "Button top edge past 8dp corner should draw accent fill",
            closeColor(accent, buttonBitmap.getPixel(buttonLeft + pastCorner, buttonTop + inset)),
        )

        val fieldBitmap = compose.onNodeWithTag("field_host").captureToImage().asAndroidBitmap()
        val fieldTop = firstNonMatchingY(fieldBitmap, x = fieldBitmap.width / 2, background = host)
        val fieldLeft = firstNonMatchingX(fieldBitmap, y = fieldBitmap.height / 2, background = host)
        assertTrue("Text field visible surface should be found inside host", fieldTop >= 0 && fieldLeft >= 0)
        assertTrue(
            "Text field top-left corner at 1.5dp inset should stay host background for 8dp radius",
            closeColor(host, fieldBitmap.getPixel(fieldLeft + inset, fieldTop + inset), tolerance = 4),
        )
        assertTrue(
            "Text field top edge past 8dp corner should draw border",
            closeColor(border, fieldBitmap.getPixel(fieldLeft + pastCorner, fieldTop + 1)),
        )
        assertTrue(
            "Text field interior past 8dp corner should draw surface fill",
            closeColor(surface, fieldBitmap.getPixel(fieldLeft + pastCorner, fieldTop + insideBorder)),
        )
    }

    private fun horizontalSpan(bitmap: Bitmap, y: Int, target: Int): IntRange? {
        var first = -1
        var last = -1
        for (x in 0 until bitmap.width) {
            if (closeColor(target, bitmap.getPixel(x, y))) {
                if (first == -1) first = x
                last = x
            }
        }
        return if (first == -1) null else first..last
    }

    private fun firstNonMatchingX(bitmap: Bitmap, y: Int, background: Int): Int {
        for (x in 0 until bitmap.width) {
            if (!closeColor(background, bitmap.getPixel(x, y))) return x
        }
        return -1
    }

    private fun firstNonMatchingY(bitmap: Bitmap, x: Int, background: Int): Int {
        for (y in 0 until bitmap.height) {
            if (!closeColor(background, bitmap.getPixel(x, y))) return y
        }
        return -1
    }

    private fun closeColor(a: Int, b: Int, tolerance: Int = 12): Boolean {
        val ca = Color(a)
        val cb = Color(b)
        val tol = tolerance / 255f
        return abs(ca.red - cb.red) <= tol && abs(ca.green - cb.green) <= tol && abs(ca.blue - cb.blue) <= tol
    }
}
