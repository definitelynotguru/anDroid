package dev.parthd.android

import android.graphics.Rect
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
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

    @Test
    fun offCenterHingeBelowMinimumHalfHeightFallsBackToFlatInsteadOfRelocating() {
        // 673dp window at xxhdpi (3px/dp = 2019px), minHalfPx = 220dp (660px).
        val windowPx = 673 * 3
        val minHalfPx = 220 * 3

        val nearBottom = fakeFold(Rect(0, 620 * 3, 841 * 3, 640 * 3))
        assertEquals(FoldPosture.Flat, tabletopPostureOf(listOf(nearBottom), windowHeightPx = windowPx, minHalfPx = minHalfPx))

        val nearTop = fakeFold(Rect(0, 100 * 3, 841 * 3, 120 * 3))
        assertEquals(FoldPosture.Flat, tabletopPostureOf(listOf(nearTop), windowHeightPx = windowPx, minHalfPx = minHalfPx))

        val tinyWindow = fakeFold(Rect(0, 190 * 3, 841 * 3, 210 * 3))
        assertEquals(FoldPosture.Flat, tabletopPostureOf(listOf(tinyWindow), windowHeightPx = 400 * 3, minHalfPx = minHalfPx))

        // Exact 220dp on both halves still enters Tabletop with exact physical bounds preserved.
        val exactBoundary = fakeFold(Rect(0, 220 * 3, 841 * 3, 240 * 3))
        assertEquals(
            FoldPosture.Tabletop(hingeTopPx = 220 * 3, hingeBottomPx = 240 * 3),
            tabletopPostureOf(listOf(exactBoundary), windowHeightPx = 460 * 3, minHalfPx = minHalfPx),
        )
    }

    @Test
    fun rememberFoldPostureReturnsFlatForOffCenterPhysicalHinge() {
        val features = MutableStateFlow<List<DisplayFeature>>(emptyList())
        var livePosture: FoldPosture? = null
        var offCenterRect = Rect()

        compose.setContent {
            val density = LocalDensity.current
            offCenterRect = with(density) { Rect(0, 620.dp.roundToPx(), 841.dp.roundToPx(), 640.dp.roundToPx()) }
            livePosture = rememberFoldPosture(compose.activity, displayFeatures = { features })
        }
        compose.waitForIdle()

        features.value = listOf(fakeFold(offCenterRect))
        compose.waitForIdle()
        assertEquals(FoldPosture.Flat, livePosture)
    }

    @Test
    fun nonImeInsetsAreSubtractedFromMinimumHalfHeightCheck() {
        val minHalfPx = 220 * 3
        val navInsetPx = 48 * 3
        val statusInsetPx = 24 * 3

        // 220dp bottom half minus 48dp navigation bar inset = 172dp < 220dp -> Flat.
        val tightBottom = fakeFold(Rect(0, 220 * 3, 841 * 3, 240 * 3))
        assertEquals(
            FoldPosture.Flat,
            tabletopPostureOf(
                listOf(tightBottom),
                windowHeightPx = 460 * 3,
                minHalfPx = minHalfPx,
                bottomInsetPx = navInsetPx,
            ),
        )

        // 220dp top half minus 48dp top inset = 172dp < 220dp -> Flat.
        assertEquals(
            FoldPosture.Flat,
            tabletopPostureOf(
                listOf(tightBottom),
                windowHeightPx = 460 * 3,
                minHalfPx = minHalfPx,
                topInsetPx = navInsetPx,
            ),
        )

        // 316dp halves minus 24dp status / 48dp nav bar = 292dp / 268dp >= 220dp -> Tabletop.
        val foldHalves = fakeFold(Rect(0, 316 * 3, 841 * 3, 357 * 3))
        assertEquals(
            FoldPosture.Tabletop(hingeTopPx = 316 * 3, hingeBottomPx = 357 * 3),
            tabletopPostureOf(
                listOf(foldHalves),
                windowHeightPx = 673 * 3,
                minHalfPx = minHalfPx,
                topInsetPx = statusInsetPx,
                bottomInsetPx = navInsetPx,
            ),
        )
    }

    @Test
    fun rememberFoldPostureSubtractsSystemBarInsetsButIgnoresIme() {
        val features = MutableStateFlow<List<DisplayFeature>>(emptyList())
        var livePosture: FoldPosture? = null
        var containerHeightPx = 0
        var navInsetPx = 0
        var imeInsetPx = 0
        var tightBottomPx = 0
        var comfortableHalfPx = 0

        compose.setContent {
            val density = LocalDensity.current
            containerHeightPx = LocalWindowInfo.current.containerSize.height
            with(density) {
                navInsetPx = 48.dp.roundToPx()
                imeInsetPx = 300.dp.roundToPx()
                tightBottomPx = 220.dp.roundToPx()
                comfortableHalfPx = 316.dp.roundToPx()
            }
            livePosture = rememberFoldPosture(compose.activity, displayFeatures = { features })
        }
        compose.waitForIdle()

        compose.runOnUiThread {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(
                    androidx.core.view.WindowInsetsCompat.Type.navigationBars(),
                    androidx.core.graphics.Insets.of(0, 0, 0, navInsetPx),
                )
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), true)
                .setInsets(
                    androidx.core.view.WindowInsetsCompat.Type.ime(),
                    androidx.core.graphics.Insets.of(0, 0, 0, imeInsetPx),
                )
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), true)
                .build()
            val content = compose.activity.findViewById<android.view.View>(android.R.id.content)
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(content, insets)
        }
        compose.waitForIdle()

        // 220dp bottom half with a 48dp nav bar inset falls back to Flat.
        val tightHingeBottom = containerHeightPx - tightBottomPx
        features.value = listOf(fakeFold(Rect(0, tightHingeBottom - 20, 1000, tightHingeBottom)))
        compose.waitForIdle()
        assertEquals(FoldPosture.Flat, livePosture)

        // 316dp bottom half with a 48dp nav bar inset and a 300dp IME still enters Tabletop.
        val roomHingeBottom = containerHeightPx - comfortableHalfPx
        features.value = listOf(fakeFold(Rect(0, roomHingeBottom - 20, 1000, roomHingeBottom)))
        compose.waitForIdle()
        assertEquals(
            FoldPosture.Tabletop(hingeTopPx = roomHingeBottom - 20, hingeBottomPx = roomHingeBottom),
            livePosture,
        )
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
