package dev.parthd.android.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme

/**
 * True under a Home sheet drawn over this content. Back goes to the sheet registered last, so a sheet that opens under a Home sheet
 * leaves Back to it until it closes. A covered sheet keeps its place among the handlers, disabled, so a prompt inside it still comes first.
 */
internal val LocalCovered = compositionLocalOf { false }

/** Desktop's sheet and panel curve, 220ms. */
private val sheetEasing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)

/**
 * A bottom sheet over a scrim. Tapping the scrim or Back calls [onDismiss]. Content that scrolls
 * part of itself, under a pinned header, passes [scrollable] false.
 */
@Composable
fun BottomSheet(visible: Boolean, onDismiss: () -> Unit, scrollable: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    BottomSheet(visible, onDismiss, if (scrollable) ({ rememberScrollState() }) else null, content)
}

@Composable
fun BottomSheet(visible: Boolean, onDismiss: () -> Unit, scroll: (@Composable () -> ScrollState)?, content: @Composable ColumnScope.() -> Unit) {
    val colors = FactoryTheme.colors
    val shown = remember { MutableTransitionState(false) }
    shown.targetState = visible
    // Registered as it shows, so Back reaches the sheet on top even when a handler under it was composed later.
    if (visible) BackHandler(enabled = !LocalCovered.current, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visibleState = shown, enter = fadeIn(tween(162)), exit = fadeOut(tween(126))) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (colors.isDark) 0.6f else 0.32f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visibleState = shown,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(220, easing = sheetEasing)) { it },
            exit = slideOutVertically(tween(220, easing = sheetEasing)) { it },
        ) {
            val shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
            Column(
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .shadow(12.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
                    .background(colors.surfaceRaised, shape)
                    .border(1.dp, colors.borderOuter, shape)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .then(if (scroll != null) Modifier.verticalScroll(scroll()) else Modifier),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                content = content,
            )
        }
    }
}
