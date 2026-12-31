package dev.parthd.android

import android.content.res.Configuration
import android.os.Build
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowInsetsControllerCompat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class SystemBarsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    @Config(sdk = [34], qualifiers = "+night")
    fun mainActivityKeepsContrastScrimDisabledAndSyncsBarAppearanceAcrossThemeChangesOnApi34() {
        val activity = compose.activity
        val app = activity.application as AnDroidApp
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)

        compose.waitUntil(timeoutMillis = 5_000) { app.settings.state.value != null }
        compose.waitForIdle()

        assertFalse(activity.window.isNavigationBarContrastEnforced)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Flip to light mode in place so only MainActivity's Compose SyncSystemBars effect (not onCreate) handles it.
        compose.runOnUiThread {
            activity.window.isNavigationBarContrastEnforced = true
            dispatchNightMode(activity, night = false)
        }
        compose.waitForIdle()

        assertFalse(activity.window.isNavigationBarContrastEnforced)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        // Flip back to dark mode in place and verify both contrast enforcement and bar icons update again.
        compose.runOnUiThread {
            activity.window.isNavigationBarContrastEnforced = true
            dispatchNightMode(activity, night = true)
        }
        compose.waitForIdle()

        assertFalse(activity.window.isNavigationBarContrastEnforced)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)
    }

    @Test
    @Config(sdk = [28], qualifiers = "+night")
    fun mainActivitySyncsBarAppearanceWithoutCrashingBeforeApi29() {
        val activity = compose.activity
        val app = activity.application as AnDroidApp
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)

        compose.waitUntil(timeoutMillis = 5_000) { app.settings.state.value != null }
        compose.waitForIdle()

        assertTrue(Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        compose.runOnUiThread { dispatchNightMode(activity, night = false) }
        compose.waitForIdle()

        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        compose.runOnUiThread { dispatchNightMode(activity, night = true) }
        compose.waitForIdle()

        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)
    }

    private fun dispatchNightMode(activity: MainActivity, night: Boolean) {
        val flag = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val updated = Configuration(activity.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or flag
        }
        activity.resources.configuration.setTo(updated)
        activity.window.decorView.dispatchConfigurationChanged(updated)
    }
}
