package dev.parthd.android.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.parthd.android.AnDroidApp

/** Approve and Deny on a "Droid needs input" notification. */
class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as AnDroidApp).notifier.handle(intent)
    }
}
