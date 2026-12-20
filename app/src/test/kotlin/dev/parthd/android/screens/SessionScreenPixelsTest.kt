package dev.parthd.android.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.chat.PermissionPrompt
import dev.parthd.android.chat.SessionSettingsChip
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.android.ui.theme.FactoryColors
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What the session screen paints, read back from its pixels. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class SessionScreenPixelsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun theSpecAndMissionChipsStayInTheThemeAndReadableInEveryPreset() {
        var appearance by mutableStateOf(Appearance())
        var dark by mutableStateOf(true)
        var mode by mutableStateOf("spec")
        lateinit var colors: FactoryColors
        compose.setContent {
            FactoryTheme(dark = dark, appearance = appearance) {
                colors = FactoryTheme.colors
                Row(Modifier.background(FactoryTheme.colors.page).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.testTag("active")) { SessionSettingsChip(SessionSettings("m", "high", interactionMode = mode)) {} }
                    Box(Modifier.testTag("normal")) { SessionSettingsChip(SessionSettings("m", "high", interactionMode = "auto")) {} }
                }
            }
        }
        val problems = mutableListOf<String>()
        var checked = 0
        for (isDark in listOf(true, false)) {
            for (preset in Appearance().choices(isDark)) {
                for (chipMode in listOf("spec", "mission")) {
                    dark = isDark
                    appearance = if (isDark) Appearance(dark = preset.id) else Appearance(light = preset.id)
                    mode = chipMode
                    compose.waitForIdle()
                    val active = compose.onNodeWithTag("active").captureToImage().toPixelMap()
                    val normal = compose.onNodeWithTag("normal").captureToImage().toPixelMap()
                    // The frame's 1dp edge, then a point inside its 8dp padding, on the chip's middle row.
                    val border = active[1, active.height / 2]
                    val fill = active[6, active.height / 2]
                    val name = "${preset.label} ${if (isDark) "dark" else "light"} $chipMode"
                    if (contrast(fill, colors.page) >= contrast(fill, colors.textPrimary)) problems += "$name: the fill ${hex(fill)} is nearer the text color than the page"
                    if (contrast(colors.textPrimary, fill) < 4.5f) problems += "$name: the label has ${"%.2f".format(contrast(colors.textPrimary, fill))}:1 on ${hex(fill)}"
                    if (distance(border, normal[1, normal.height / 2]) < 0.15f) problems += "$name: the frame ${hex(border)} looks like the normal chip's"
                    checked++
                }
            }
        }
        assertTrue("checked $checked chips", checked >= 42)
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun aPendingToolShowsTheIconItsTranscriptRowShows() {
        val request = PermissionRequest(
            "s1",
            "r1",
            toolUses = listOf(
                ToolConfirmation(ToolUse("t1", "ExitSpecMode", JsonObject(mapOf("plan" to JsonPrimitive("- one")))), "exit_spec_mode", ConfirmationDetails("exit_spec_mode")),
                ToolConfirmation(ToolUse("t2", "Edit", JsonObject(mapOf("file_path" to JsonPrimitive("a.kt")))), "edit", ConfirmationDetails("edit", impactLevel = "low")),
            ),
            options = listOf(PermissionOption(NonBlankString("Yes"), NonBlankString("proceed_once")), PermissionOption(NonBlankString("No"), NonBlankString("cancel"))),
        )
        var accent = Color.Unspecified
        compose.setContent {
            FactoryTheme(dark = true) {
                accent = FactoryTheme.colors.accentFill
                Column(Modifier.background(FactoryTheme.colors.page).padding(12.dp)) {
                    PermissionPrompt(request, 1, 1, online = true) {}
                    Row {
                        for ((tag, icon) in listOf("file" to R.drawable.ic_file, "pen" to R.drawable.ic_pen_line, "terminal" to R.drawable.ic_terminal)) {
                            Image(painterResource(icon), null, Modifier.size(12.dp).testTag(tag), colorFilter = ColorFilter.tint(FactoryTheme.colors.accentFill))
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val root = compose.onRoot().captureToImage()
        fun reference(tag: String) = compose.onNodeWithTag(tag).captureToImage().let { ink(it, accent, 0, 0, it.width) }
        val spec = iconBeside("Propose Specification", root, accent)
        val edit = iconBeside("Edit", root, accent)
        assertTrue("the spec row's icon is not the document icon", overlap(spec, reference("file")) > 0.75f)
        assertTrue("the spec row shows the terminal icon", overlap(spec, reference("terminal")) < 0.6f)
        assertTrue("the edit row's icon is not the pen icon", overlap(edit, reference("pen")) > 0.75f)
    }

    /** The accent pixels of the 12dp icon a pending tool row draws 6dp left of its [title], centered on it. */
    private fun iconBeside(title: String, root: ImageBitmap, accent: Color): List<Boolean> {
        val bounds = compose.onAllNodesWithText(title, useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot
        val px = with(compose.density) { 1.dp.toPx() }
        val size = (12 * px).roundToInt()
        val left = (bounds.left - 18 * px).roundToInt()
        val top = (bounds.center.y - size / 2f).roundToInt()
        return ink(root, accent, left, top, size)
    }

    private fun ink(image: ImageBitmap, accent: Color, left: Int, top: Int, size: Int): List<Boolean> {
        val pixels = image.toPixelMap(left, top, size, size)
        return (0 until size).flatMap { y -> (0 until size).map { x -> distance(pixels[x, y], accent) < 0.35f } }
    }

    private fun overlap(a: List<Boolean>, b: List<Boolean>): Float {
        val both = a.indices.count { a[it] && b.getOrElse(it) { false } }
        val either = a.indices.count { a[it] || b.getOrElse(it) { false } }
        return if (either == 0) 0f else both.toFloat() / either
    }

    private fun contrast(a: Color, b: Color): Float {
        val (la, lb) = a.luminance() to b.luminance()
        return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
    }

    private fun distance(a: Color, b: Color): Float {
        val (dr, dg, db) = Triple(a.red - b.red, a.green - b.green, a.blue - b.blue)
        return sqrt((dr * dr + dg * dg + db * db) / 3f)
    }

    private fun hex(color: Color) = "#%06X".format(0xFFFFFF and (color.red * 255).roundToInt().shl(16) or (color.green * 255).roundToInt().shl(8) or (color.blue * 255).roundToInt())
}
