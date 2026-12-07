package dev.parthd.android.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.parthd.android.AnDroidApp

class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = (context.applicationContext as AnDroidApp).session.value
        if (session != null) {
            session.notifier.handle(intent)
        } else {
            Notifier.dismissSignedOut(context, intent)
        }
    }
}
