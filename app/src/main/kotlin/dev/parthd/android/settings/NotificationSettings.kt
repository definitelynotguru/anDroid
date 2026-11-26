package dev.parthd.android.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Opens Android's notification settings for this app, else its App info page, which links to them, since a phone can lack the
 * first screen. False when neither opens.
 */
internal fun Context.openNotificationSettings(): Boolean = listOf(
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
).any { intent ->
    try {
        startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
