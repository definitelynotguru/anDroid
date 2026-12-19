package dev.parthd.android

import android.graphics.Rect
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.window.layout.DisplayFeature
import androidx.window.layout.FoldingFeature
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w841dp-h673dp-xxhdpi")
class FoldPostureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun emptyLayoutInfoIsFlat() {
        assertEquals(FoldPosture.Flat, tabletopPostureOf((emptyList()), windowHeightPx = 1346))
    }

    @Test
    fun nonFoldingDisplayFeatureIsFlat() {
        val other = object : DisplayFeature {
            override val bounds: Rect = Rect(0, 672, 1682, 674)
        }
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(other)), windowHeightPx = 1346))
    }

    @Test
    fun verticalBookPostureIsIgnored() {
        val vertical = fakeFold(
            bounds = Rect(840, 0, 842, 1346),
            orientation = FoldingFeature.Orientation.VERTICAL,
            state = FoldingFeature.State.HALF_OPENED,
        )
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(vertical)), windowHeightPx = 1346))
    }

    @Test
    fun horizontalFlatStateIsIgnored() {
        val flat = fakeFold(
            bounds = Rect(0, 673, 1682, 673),
            orientation = FoldingFeature.Orientation.HORIZONTAL,
            state = FoldingFeature.State.FLAT,
        )
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(flat)), windowHeightPx = 1346))
    }

    @Test
    fun horizontalHalfOpenedZeroHingeProducesExactTabletopBounds() {
        val seamless = fakeFold(
            bounds = Rect(0, 673, 1682, 673),
            orientation = FoldingFeature.Orientation.HORIZONTAL,
            state = FoldingFeature.State.HALF_OPENED,
        )
        val posture = tabletopPostureOf((listOf(seamless)), windowHeightPx = 1346)
        assertEquals(FoldPosture.Tabletop(hingeTopPx = 673, hingeBottomPx = 673), posture)
        assertEquals(0, (posture as FoldPosture.Tabletop).hingeHeightPx)
    }

    @Test
    fun horizontalHalfOpenedPhysicalHingeProducesExactGap() {
        val physical = fakeFold(
            bounds = Rect(0, 650, 1682, 690),
            orientation = FoldingFeature.Orientation.HORIZONTAL,
            state = FoldingFeature.State.HALF_OPENED,
        )
        val posture = tabletopPostureOf((listOf(physical)), windowHeightPx = 1346)
        assertEquals(FoldPosture.Tabletop(hingeTopPx = 650, hingeBottomPx = 690), posture)
        assertEquals(40, (posture as FoldPosture.Tabletop).hingeHeightPx)
    }

    @Test
    fun invalidWindowHeightAndDegenerateHingeBoundsFallBackToFlat() {
        val validFold = fakeFold(Rect(0, 500, 1000, 520))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(validFold)), windowHeightPx = 0))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(validFold)), windowHeightPx = -100))

        val atTopEdge = fakeFold(Rect(0, 0, 1000, 20))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(atTopEdge)), windowHeightPx = 1000))

        val negativeTop = fakeFold(Rect(0, -10, 1000, 20))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(negativeTop)), windowHeightPx = 1000))

        val atBottomEdge = fakeFold(Rect(0, 980, 1000, 1000))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(atBottomEdge)), windowHeightPx = 1000))

        val beyondBottom = fakeFold(Rect(0, 980, 1000, 1020))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(beyondBottom)), windowHeightPx = 1000))

        val invertedVertical = fakeFold(Rect(0, 520, 1000, 500))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(invertedVertical)), windowHeightPx = 1000))

        val zeroWidth = fakeFold(Rect(0, 500, 0, 520))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(zeroWidth)), windowHeightPx = 1000))

        val invertedWidth = fakeFold(Rect(500, 500, 100, 520))
        assertEquals(FoldPosture.Flat, tabletopPostureOf((listOf(invertedWidth)), windowHeightPx = 1000))
    }

    @Test
    fun picksHorizontalHalfOpenedAmongMultipleFeatures() {
        val vertical = fakeFold(
            bounds = Rect(840, 0, 842, 1346),
            orientation = FoldingFeature.Orientation.VERTICAL,
            state = FoldingFeature.State.HALF_OPENED,
        )
        val horizontal = fakeFold(
            bounds = Rect(0, 660, 1682, 686),
            orientation = FoldingFeature.Orientation.HORIZONTAL,
            state = FoldingFeature.State.HALF_OPENED,
        )
        assertEquals(
            FoldPosture.Tabletop(hingeTopPx = 660, hingeBottomPx = 686),
            tabletopPostureOf((listOf(vertical, horizontal)), windowHeightPx = 1346),
        )
    }

    @Test
    fun rememberFoldPostureCollectsWindowInfoTrackerAndReactsToLiveFeatures() {
        val features = MutableStateFlow<List<DisplayFeature>>(emptyList())
        var defaultPosture: FoldPosture? = null
        var livePosture: FoldPosture? = null
        var containerHeightPx = 0

        compose.setContent {
            containerHeightPx = LocalWindowInfo.current.containerSize.height
            defaultPosture = rememberFoldPosture(compose.activity)
            livePosture = rememberFoldPosture(compose.activity, displayFeatures = { features })
        }
        compose.waitForIdle()

        assertEquals(FoldPosture.Flat, defaultPosture)
        assertEquals(FoldPosture.Flat, livePosture)
        val hingeY = containerHeightPx / 2
        features.value = listOf(fakeFold(Rect(0, hingeY, 1000, hingeY + 20)))
        compose.waitForIdle()
        assertEquals(FoldPosture.Tabletop(hingeTopPx = hingeY, hingeBottomPx = hingeY + 20), livePosture)

        features.value = listOf(fakeFold(Rect(0, hingeY, 1000, hingeY), state = FoldingFeature.State.FLAT))
        compose.waitForIdle()
        assertEquals(FoldPosture.Flat, livePosture)
    }

    private fun fakeFold(
        bounds: Rect,
        orientation: FoldingFeature.Orientation = FoldingFeature.Orientation.HORIZONTAL,
        state: FoldingFeature.State = FoldingFeature.State.HALF_OPENED,
    ): FoldingFeature = object : FoldingFeature {
        override val bounds: Rect = bounds
        override val isSeparating: Boolean = true
        override val occlusionType: FoldingFeature.OcclusionType = FoldingFeature.OcclusionType.NONE
        override val orientation: FoldingFeature.Orientation = orientation
        override val state: FoldingFeature.State = state
    }
}
