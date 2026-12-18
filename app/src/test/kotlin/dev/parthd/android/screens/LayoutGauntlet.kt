package dev.parthd.android.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertTrue
import ru.noties.jlatexmath.JLatexMathAndroid

internal const val GAUNTLET_VIEWPORT_TAG = "layout-gauntlet-viewport"

data class LayoutProfile(
    val name: String,
    val width: Dp,
    val height: Dp,
    val fontScale: Float = 1.0f,
    val layoutDirection: LayoutDirection = LayoutDirection.Ltr,
) {
    companion object {
        val NarrowPhone = LayoutProfile("narrow-320x640", 320.dp, 640.dp, fontScale = 1.0f, layoutDirection = LayoutDirection.Ltr)
        val LargeFontPhone = LayoutProfile("large-font-360x640-2x", 360.dp, 640.dp, fontScale = 2.0f, layoutDirection = LayoutDirection.Ltr)
        val ShortWindow = LayoutProfile("short-640x400", 640.dp, 400.dp, fontScale = 1.0f, layoutDirection = LayoutDirection.Ltr)
        val RtlPhone = LayoutProfile("rtl-360x640", 360.dp, 640.dp, fontScale = 1.0f, layoutDirection = LayoutDirection.Rtl)
        val NarrowLargeFont = LayoutProfile("narrow-large-font-320x640-1.8x", 320.dp, 640.dp, fontScale = 1.8f, layoutDirection = LayoutDirection.Ltr)

        val Standard: List<LayoutProfile> = listOf(NarrowPhone, LargeFontPhone, ShortWindow, RtlPhone)
    }
}

data class MeasuredControl(
    val label: String,
    val bounds: DpRect,
    internal val node: SemanticsNodeInteraction,
)

class LayoutGauntletScope(
    val compose: ComposeContentTestRule,
    val profile: LayoutProfile,
) {
    val viewport: DpRect
        get() = unclippedBounds(compose.onNodeWithTag(GAUNTLET_VIEWPORT_TAG, useUnmergedTree = true))

    /** Checks both unclipped bounds (so `clipToBounds()` cannot hide viewport overflow) and clipped bounds (so intermediate clipping ancestors cannot crop a control). */
    fun control(
        label: String,
        node: SemanticsNodeInteraction,
        minWidth: Dp = 16.dp,
        minHeight: Dp = 16.dp,
        scrollTo: Boolean = false,
    ): MeasuredControl {
        node.assertExists("$label missing in ${profile.name}")
        if (scrollTo && hasScrollableParent(node.fetchSemanticsNode())) {
            node.performScrollTo()
            compose.waitForIdle()
        }
        val box = unclippedBounds(node)
        val clipped = clippedBounds(node)
        val view = viewport
        val desc = "$label (${formatRect(box)}, clipped=${formatRect(clipped)}) in ${profile.name} viewport ${formatRect(view)}"
        assertTrue("$desc width ${box.width} < min $minWidth", box.width >= minWidth - TOLERANCE)
        assertTrue("$desc height ${box.height} < min $minHeight", box.height >= minHeight - TOLERANCE)
        assertTrue(
            "$desc overflows horizontally (left=${box.left}, right=${box.right}, viewport=${view.left}..${view.right})",
            box.left >= view.left - TOLERANCE && box.right <= view.right + TOLERANCE,
        )
        assertTrue(
            "$desc overflows vertically (top=${box.top}, bottom=${box.bottom}, viewport=${view.top}..${view.bottom})",
            box.top >= view.top - TOLERANCE && box.bottom <= view.bottom + TOLERANCE,
        )
        assertTrue(
            "$desc clipped width ${clipped.width} < min $minWidth",
            clipped.width >= minWidth - TOLERANCE,
        )
        assertTrue(
            "$desc clipped height ${clipped.height} < min $minHeight",
            clipped.height >= minHeight - TOLERANCE,
        )
        assertTrue(
            "$desc clipped horizontally by an ancestor (unclipped=${box.left}..${box.right}, clipped=${clipped.left}..${clipped.right})",
            clipped.left <= box.left + TOLERANCE && clipped.right >= box.right - TOLERANCE,
        )
        assertTrue(
            "$desc clipped vertically by an ancestor (unclipped=${box.top}..${box.bottom}, clipped=${clipped.top}..${clipped.bottom})",
            clipped.top <= box.top + TOLERANCE && clipped.bottom >= box.bottom - TOLERANCE,
        )
        return MeasuredControl(label, box, node)
    }

    fun assertHorizontallyInViewport(
        label: String,
        node: SemanticsNodeInteraction,
        minWidth: Dp = 1.dp,
        minHeight: Dp = 1.dp,
    ): MeasuredControl {
        node.assertExists("$label missing in ${profile.name}")
        val box = unclippedBounds(node)
        val view = viewport
        val desc = "$label (${formatRect(box)}) in ${profile.name} viewport ${formatRect(view)}"
        assertTrue("$desc width ${box.width} < min $minWidth", box.width >= minWidth - TOLERANCE)
        assertTrue("$desc height ${box.height} < min $minHeight", box.height >= minHeight - TOLERANCE)
        assertTrue(
            "$desc overflows horizontally (left=${box.left}, right=${box.right}, viewport=${view.left}..${view.right})",
            box.left >= view.left - TOLERANCE && box.right <= view.right + TOLERANCE,
        )
        return MeasuredControl(label, box, node)
    }

    fun assertNoRowOverlap(vararg controls: MeasuredControl) = assertNoRowOverlap(controls.toList())

    fun assertNoRowOverlap(controls: List<MeasuredControl>) {
        compose.waitForIdle()
        // Re-measure every control together in one scroll frame so earlier scrollTo() calls cannot mix y offsets.
        val snapshot = controls.map { it.label to unclippedBounds(it.node) }
        val summary = snapshot.joinToString { (label, bounds) -> "$label=${formatRect(bounds)}" }
        for (i in snapshot.indices) {
            for (j in i + 1 until snapshot.size) {
                val (labelA, boundsA) = snapshot[i]
                val (labelB, boundsB) = snapshot[j]
                val sameRow = boundsA.top < boundsB.bottom - 1.dp && boundsB.top < boundsA.bottom - 1.dp
                if (sameRow) {
                    val separated = boundsA.right <= boundsB.left + TOLERANCE || boundsB.right <= boundsA.left + TOLERANCE
                    assertTrue(
                        "$labelA and $labelB overlap in ${profile.name}: $summary",
                        separated,
                    )
                }
            }
        }
    }

    private fun unclippedBounds(node: SemanticsNodeInteraction): DpRect {
        val semanticsNode = node.fetchSemanticsNode()
        val pos = semanticsNode.positionInRoot
        val size = semanticsNode.size
        return with(compose.density) {
            DpRect(
                left = pos.x.toDp(),
                top = pos.y.toDp(),
                right = (pos.x + size.width).toDp(),
                bottom = (pos.y + size.height).toDp(),
            )
        }
    }

    private fun clippedBounds(node: SemanticsNodeInteraction): DpRect {
        val rect = node.fetchSemanticsNode().boundsInRoot
        return with(compose.density) {
            DpRect(
                left = rect.left.toDp(),
                top = rect.top.toDp(),
                right = rect.right.toDp(),
                bottom = rect.bottom.toDp(),
            )
        }
    }

    private fun hasScrollableParent(node: SemanticsNode): Boolean {
        var parent = node.parent
        while (parent != null) {
            if (SemanticsActions.ScrollBy in parent.config || SemanticsActions.ScrollToIndex in parent.config) return true
            parent = parent.parent
        }
        return false
    }

    private fun formatRect(rect: DpRect): String =
        "[x=${"%.1f".format(rect.left.value)}..${"%.1f".format(rect.right.value)}dp, y=${"%.1f".format(rect.top.value)}..${"%.1f".format(rect.bottom.value)}dp]"

    companion object {
        private val TOLERANCE = 0.5.dp
    }
}

fun ComposeContentTestRule.runLayoutGauntlet(
    profiles: List<LayoutProfile> = LayoutProfile.Standard,
    dark: Boolean = true,
    content: @Composable (LayoutProfile) -> Unit,
    verify: LayoutGauntletScope.() -> Unit,
) {
    require(profiles.isNotEmpty()) { "profiles must not be empty" }
    JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
    var activeProfile by mutableStateOf(profiles.first())
    setContent {
        val baseDensity = LocalDensity.current
        key(activeProfile) {
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, activeProfile.fontScale),
                LocalLayoutDirection provides activeProfile.layoutDirection,
            ) {
                FactoryTheme(dark = dark) {
                    Box(
                        Modifier
                            .size(activeProfile.width, activeProfile.height)
                            .background(FactoryTheme.colors.page)
                            .testTag(GAUNTLET_VIEWPORT_TAG),
                    ) {
                        content(activeProfile)
                    }
                }
            }
        }
    }
    for (profile in profiles) {
        activeProfile = profile
        waitForIdle()
        LayoutGauntletScope(this, profile).verify()
    }
}
