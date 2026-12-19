package dev.parthd.android

import android.app.Activity
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.DisplayFeature
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The fold posture of the current window. Defaults to [Flat] on non-foldables and in tests. */
@Immutable
internal sealed interface FoldPosture {
    data object Flat : FoldPosture

    /**
     * A half-open horizontal fold splitting the window into a top surface above [hingeTopPx] and
     * a bottom control deck below [hingeBottomPx], both in window coordinates.
     */
    data class Tabletop(val hingeTopPx: Int, val hingeBottomPx: Int) : FoldPosture {
        val hingeHeightPx: Int get() = (hingeBottomPx - hingeTopPx).coerceAtLeast(0)
    }
}

internal val LocalFoldPosture = compositionLocalOf<FoldPosture> { FoldPosture.Flat }

/** Minimum usable height on each side of a horizontal fold before falling back to [FoldPosture.Flat]. */
internal val TabletopMinHalfHeight = 220.dp

/**
 * Classifies [displayFeatures] for a window [windowHeightPx] pixels tall. Only a half-opened
 * horizontal [FoldingFeature] whose hinge lies strictly inside the window and leaves at least
 * [minHalfPx] usable pixels on both sides after subtracting [topInsetPx] and [bottomInsetPx]
 * produces [FoldPosture.Tabletop]; book posture, flat posture, off-center hinges, and degenerate
 * or out-of-bounds hinges fall back to [FoldPosture.Flat].
 */
internal fun tabletopPostureOf(
    displayFeatures: List<DisplayFeature>,
    windowHeightPx: Int,
    minHalfPx: Int = 0,
    topInsetPx: Int = 0,
    bottomInsetPx: Int = 0,
): FoldPosture {
    if (windowHeightPx <= 0) return FoldPosture.Flat
    val feature = displayFeatures
        .filterIsInstance<FoldingFeature>()
        .firstOrNull {
            it.state == FoldingFeature.State.HALF_OPENED &&
                it.orientation == FoldingFeature.Orientation.HORIZONTAL
        } ?: return FoldPosture.Flat
    val bounds = feature.bounds
    if (bounds.right <= bounds.left) return FoldPosture.Flat
    if (bounds.top <= 0 || bounds.bottom < bounds.top || bounds.bottom >= windowHeightPx) return FoldPosture.Flat
    val requiredHalfPx = minHalfPx.coerceAtLeast(0)
    val usableTopPx = bounds.top - topInsetPx.coerceAtLeast(0)
    val usableBottomPx = windowHeightPx - bounds.bottom - bottomInsetPx.coerceAtLeast(0)
    if (usableTopPx < requiredHalfPx || usableBottomPx < requiredHalfPx) return FoldPosture.Flat
    return FoldPosture.Tabletop(hingeTopPx = bounds.top, hingeBottomPx = bounds.bottom)
}

/** Collects [WindowInfoTracker.windowLayoutInfo] for [activity] and maps it to [FoldPosture]. */
@Composable
internal fun rememberFoldPosture(
    activity: Activity,
    displayFeatures: (Activity) -> Flow<List<DisplayFeature>> = { act ->
        WindowInfoTracker.getOrCreate(act).windowLayoutInfo(act).map { it.displayFeatures }
    },
): FoldPosture {
    val windowHeightPx = LocalWindowInfo.current.containerSize.height
    val density = LocalDensity.current
    val minHalfPx = with(density) { TabletopMinHalfHeight.roundToPx() }
    // Union systemBars and displayCutout directly instead of safeDrawing.exclude(ime), which zeroes bottom insets when IME overlaps the nav bar.
    val systemInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val topInsetPx = systemInsets.getTop(density)
    val bottomInsetPx = systemInsets.getBottom(density)
    val featuresFlow = remember(activity, displayFeatures) { displayFeatures(activity) }
    val features by featuresFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    return tabletopPostureOf(
        features,
        windowHeightPx,
        minHalfPx = minHalfPx,
        topInsetPx = topInsetPx,
        bottomInsetPx = bottomInsetPx,
    )
}
