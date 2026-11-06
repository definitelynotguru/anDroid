package dev.parthd.android.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val EdgeFadeWidth = 24.dp

/** Fades into [background] at each edge that has more to scroll, so a row wider than the phone shows that it scrolls. */
internal fun Modifier.edgeFade(scroll: ScrollState, background: Color) = drawWithContent {
    drawContent()
    val fade = EdgeFadeWidth.toPx()
    if (scroll.canScrollBackward) {
        drawRect(Brush.horizontalGradient(listOf(background, Color.Transparent), startX = 0f, endX = fade), size = Size(fade, size.height))
    }
    if (scroll.canScrollForward) {
        val start = size.width - fade
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, background), startX = start, endX = size.width), Offset(start, 0f), Size(fade, size.height))
    }
}
