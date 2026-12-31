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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme
import kotlin.math.abs

/** Foreground-input ownership for the current subtree; [autoFocusApprovals] defaults to false so multi-input surfaces never steal Enter. */
@Immutable
internal data class SurfaceFocus(
    val covered: Boolean = false,
    val autoFocusApprovals: Boolean = false,
    val siblingFocused: Boolean = false,
) {
    val canAutoFocusApprovals: Boolean get() = !covered && autoFocusApprovals && !siblingFocused
    val canRestoreApprovalFocus: Boolean get() = !covered && !siblingFocused
}

internal val LocalSurfaceFocus = compositionLocalOf { SurfaceFocus() }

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
    val focus = LocalSurfaceFocus.current
    val shown = remember { MutableTransitionState(false) }
    shown.targetState = visible
    // Registered as it shows, so Back reaches the sheet on top even when a handler under it was composed later.
    if (visible) BackHandler(enabled = !focus.covered, onBack = onDismiss)
    val blocksBackgroundSwipe = (visible || shown.currentState) && !focus.covered
    Box(Modifier.fillMaxSize().then(if (blocksBackgroundSwipe) Modifier.blockHorizontalSwipe() else Modifier)) {
        AnimatedVisibility(visibleState = shown, enter = fadeIn(tween(162)), exit = fadeOut(tween(126))) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (colors.isDark) 0.6f else 0.32f))
                    .focusProperties { canFocus = !focus.covered }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = !focus.covered,
                        onClick = { if (!focus.covered) onDismiss() },
                    ),
            )
        }
        AnimatedVisibility(
            visibleState = shown,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(220, easing = sheetEasing)) { it },
            exit = slideOutVertically(tween(220, easing = sheetEasing)) { it },
        ) {
            val shape = FactoryTheme.shapes.sheet
            CompositionLocalProvider(LocalSurfaceFocus provides focus.copy(autoFocusApprovals = false)) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .shadow(12.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
                        .background(colors.surfaceRaised, shape)
                        .border(1.dp, colors.borderOuter, shape)
                        .focusProperties { canFocus = !focus.covered }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            enabled = !focus.covered,
                        ) {}
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp, bottom = 0.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(width = 36.dp, height = 4.dp).background(colors.borderStrong, FactoryTheme.shapes.control))
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .then(if (scroll != null) Modifier.verticalScroll(scroll()) else Modifier),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

/**
 * Consumes unconsumed horizontal drags past touch slop on the Main pass so modal surfaces inside a
 * screen do not leak horizontal swipes up to AdaptiveNav's drawer gesture, while keeping taps and
 * inner scrollables intact.
 */
internal fun Modifier.blockHorizontalSwipe(): Modifier = pointerInput(Unit) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val pointerId = down.id
        var totalDx = 0f
        var totalDy = 0f
        var claiming = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
            if (!change.pressed || change.isConsumed) break
            if (claiming) {
                change.consume()
                continue
            }
            val delta = change.positionChange()
            totalDx += delta.x
            totalDy += delta.y
            val absDx = abs(totalDx)
            val absDy = abs(totalDy)
            if (absDy > touchSlop && absDy >= absDx) break
            if (absDx > touchSlop && absDx > absDy) {
                claiming = true
                change.consume()
            }
        }
    }
}
