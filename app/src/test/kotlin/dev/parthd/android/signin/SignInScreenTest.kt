package dev.parthd.android.signin

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpRect
import dev.parthd.android.R
import dev.parthd.android.auth.AuthState
import dev.parthd.android.ui.theme.DarkFactoryColors
import dev.parthd.android.ui.theme.FactoryTheme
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
@Config(qualifiers = "w360dp-h640dp-xxhdpi")
class SignInScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun chooseButtonsRenderAtIdenticalFullWidths() {
        compose.setContent {
            FactoryTheme(dark = true) {
                SignInScreen(
                    state = AuthState.SignedOut,
                    onSignInWithFactory = {},
                    onSubmitApiKey = {},
                    onOpenBrowser = { true },
                    onCancel = {},
                )
            }
        }
        compose.waitForIdle()

        val primaryLabel = compose.activity.getString(R.string.signin_with_factory)
        val secondaryLabel = compose.activity.getString(R.string.signin_use_api_key)
        val primaryBounds = compose.onNodeWithText(primaryLabel).getUnclippedBoundsInRoot()
        val secondaryBounds = compose.onNodeWithText(secondaryLabel).getUnclippedBoundsInRoot()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val density = compose.density.density
        val page = DarkFactoryColors.page.toArgb()

        val primarySpan = visibleSpanInside(bitmap, primaryBounds, density, page)
        val secondarySpan = visibleSpanInside(bitmap, secondaryBounds, density, page)
        val expectedWidthPx = ((360f - 48f) * density).toInt()

        assertTrue("Primary button visible fill should span full column (~${expectedWidthPx}px), got $primarySpan", primarySpan != null && primarySpan.width >= expectedWidthPx - 12)
        assertTrue("Secondary button visible fill should span full column (~${expectedWidthPx}px), got $secondarySpan", secondarySpan != null && secondarySpan.width >= expectedWidthPx - 12)
        assertTrue(
            "Both SignIn buttons should align on identical visible left/right edges: primary=$primarySpan secondary=$secondarySpan",
            primarySpan != null && secondarySpan != null &&
                abs(primarySpan.first - secondarySpan.first) <= 2 &&
                abs(primarySpan.last - secondarySpan.last) <= 2,
        )
    }

    @Test
    fun apiKeyContinueButtonMatchesTextFieldWidth() {
        compose.setContent {
            FactoryTheme(dark = true) {
                SignInScreen(
                    state = AuthState.SignedOut,
                    onSignInWithFactory = {},
                    onSubmitApiKey = {},
                    onOpenBrowser = { true },
                    onCancel = {},
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText(compose.activity.getString(R.string.signin_use_api_key)).performClick()
        compose.waitForIdle()

        val fieldBounds = compose.onNodeWithText("fk-...").getUnclippedBoundsInRoot()
        val continueBounds = compose.onNodeWithText(compose.activity.getString(R.string.api_key_continue)).getUnclippedBoundsInRoot()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val density = compose.density.density
        val page = DarkFactoryColors.page.toArgb()

        val fieldSpan = visibleSpanInside(bitmap, fieldBounds, density, page)
        val continueSpan = visibleSpanInside(bitmap, continueBounds, density, page)

        assertTrue(
            "Continue button visible fill should match API key field width: field=$fieldSpan continue=$continueSpan",
            fieldSpan != null && continueSpan != null &&
                abs(fieldSpan.first - continueSpan.first) <= 2 &&
                abs(fieldSpan.last - continueSpan.last) <= 2,
        )
    }

    private val IntRange.width: Int get() = last - first + 1

    private fun visibleSpanInside(bitmap: Bitmap, rect: DpRect, density: Float, background: Int): IntRange? {
        val y = (((rect.top.value + rect.bottom.value) / 2f) * density).toInt().coerceIn(0, bitmap.height - 1)
        val left = (rect.left.value * density).toInt().coerceIn(0, bitmap.width - 1)
        val right = (rect.right.value * density).toInt().coerceIn(0, bitmap.width - 1)
        var first = -1
        var last = -1
        for (x in left..right) {
            if (!closeColor(background, bitmap.getPixel(x, y))) {
                if (first == -1) first = x
                last = x
            }
        }
        return if (first == -1) null else first..last
    }

    private fun closeColor(a: Int, b: Int, tolerance: Int = 8): Boolean {
        val ca = Color(a)
        val cb = Color(b)
        val tol = tolerance / 255f
        return abs(ca.red - cb.red) <= tol && abs(ca.green - cb.green) <= tol && abs(ca.blue - cb.blue) <= tol
    }
}
