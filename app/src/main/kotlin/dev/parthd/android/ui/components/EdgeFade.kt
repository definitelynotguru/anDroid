package dev.parthd.android.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

private val EdgeFadeWidth = 24.dp

/**
 * Fades the content out at each edge that has more to scroll, so a row wider than the phone shows that
 * it scrolls. What is behind shows through the fade, so it suits any background.
 */
internal fun Modifier.edgeFade(scroll: ScrollState) = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    val fade = EdgeFadeWidth.toPx()
    // horizontalScroll starts at the right edge in right-to-left, so backward is physically to the right.
    val rtl = layoutDirection == LayoutDirection.Rtl
    val moreLeft = if (rtl) scroll.canScrollForward else scroll.canScrollBackward
    val moreRight = if (rtl) scroll.canScrollBackward else scroll.canScrollForward
    if (moreLeft) {
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = fade), size = Size(fade, size.height), blendMode = BlendMode.DstIn)
    }
    if (moreRight) {
        val start = size.width - fade
        drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = start, endX = size.width), Offset(start, 0f), Size(fade, size.height), blendMode = BlendMode.DstIn)
    }
}
