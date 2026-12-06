package dev.parthd.android.notify

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.parthd.android.AnDroidApp
import dev.parthd.android.MainActivity
import dev.parthd.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * Holds the machine connections open while the app is in the background, so a permission or a
 * question reaches the phone and a finished turn is noticed. [Notifier] starts and stops it.
 * Its ongoing notification counts the sessions working and waiting.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionsService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        val app = application as AnDroidApp
        app.setServiceHeld(true)
        scope.launch {
            app.session
                .flatMapLatest { it?.notifier?.ongoing ?: flowOf(Notifier.Ongoing(0, 0)) }
                .collect { counts ->
                    getSystemService(NotificationManager::class.java).notify(Notifier.SERVICE_ID, ongoing(counts))
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService call must be followed by startForeground, or Android ends the app.
        val app = application as AnDroidApp
        val counts = app.session.value?.notifier?.ongoing?.value ?: Notifier.Ongoing(0, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(Notifier.SERVICE_ID, ongoing(counts), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifier.SERVICE_ID, ongoing(counts))
        }
        // Restarted after the system ends it, the app has no sessions to hold, so it stays stopped.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        val app = application as AnDroidApp
        app.setServiceHeld(false)
        app.serviceEnded()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ongoing(counts: Notifier.Ongoing): Notification {
        val text = when {
            counts.waiting > 0 && counts.working > 0 ->
                resources.getQuantityString(R.plurals.notify_ongoing_working, counts.working, counts.working) + ", " +
                    resources.getQuantityString(R.plurals.notify_ongoing_waiting, counts.waiting, counts.waiting)
            counts.waiting > 0 -> resources.getQuantityString(R.plurals.notify_ongoing_waiting, counts.waiting, counts.waiting)
            counts.working > 0 -> resources.getQuantityString(R.plurals.notify_ongoing_working, counts.working, counts.working)
            else -> getString(R.string.notify_ongoing_connected)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, Notifier.CHANNEL_SESSIONS)
            .setSmallIcon(R.drawable.ic_bot)
            .setContentTitle(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
