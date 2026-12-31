package dev.parthd.android

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowInsetsControllerCompat
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemBarsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun darkAndLightThemesDisableNavigationBarContrastScrimAndSyncBarIconAppearance() {
        val activity = compose.activity
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)

        compose.runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activity.window.isNavigationBarContrastEnforced = true
            }
            activity.applySystemBars(dark = true)
        }
        assertFalse(activity.window.isNavigationBarContrastEnforced)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        compose.runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activity.window.isNavigationBarContrastEnforced = true
            }
            activity.applySystemBars(dark = false)
        }
        assertFalse(activity.window.isNavigationBarContrastEnforced)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)
    }

    @Test
    fun factoryThemeToggleKeepsContrastScrimDisabledAndUpdatesSystemBarAppearance() {
        val activity = compose.activity
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        var dark by mutableStateOf(true)

        compose.setContent {
            FactoryTheme(dark = dark) {
                val isDark = FactoryTheme.colors.isDark
                DisposableEffect(activity, isDark) {
                    activity.applySystemBars(isDark)
                    onDispose {}
                }
            }
        }
        compose.waitForIdle()
        assertFalse(activity.window.isNavigationBarContrastEnforced)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        dark = false
        compose.waitForIdle()
        assertFalse(activity.window.isNavigationBarContrastEnforced)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        dark = true
        compose.waitForIdle()
        assertFalse(activity.window.isNavigationBarContrastEnforced)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)
    }
}
