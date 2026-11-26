package dev.parthd.android.settings

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class NotificationSettingsTest {
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()

    @Before
    fun refuseIntentsNothingHandles() {
        shadowOf(activity.application).checkActivities(true)
    }

    private fun handle(intent: Intent) = shadowOf(activity.packageManager).addResolveInfoForIntent(
        intent,
        ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.android.settings"; name = "SettingsScreen" } },
    )

    private val notifications = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    private val appInfo get() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null))

    @Test
    fun opensTheAppsNotificationSettingsWhereThePhoneHasThem() {
        handle(notifications)
        handle(appInfo)
        assertTrue(activity.openNotificationSettings())
        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, opened.action)
        assertEquals(activity.packageName, opened.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test
    fun opensAppInfoWhereThePhoneHasNoNotificationSettingsScreen() {
        handle(appInfo)
        assertTrue(activity.openNotificationSettings())
        assertEquals(appInfo.data, shadowOf(activity).nextStartedActivity.data)
    }

    @Test
    fun saysNeitherOpenedWhenThePhoneHasNoSettingsScreenAtAll() {
        assertFalse(activity.openNotificationSettings())
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
