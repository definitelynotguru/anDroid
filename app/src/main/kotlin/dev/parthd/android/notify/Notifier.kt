package dev.parthd.android.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import dev.parthd.android.Hold
import dev.parthd.android.MachineId
import dev.parthd.android.launchHeld
import dev.parthd.android.MainActivity
import dev.parthd.android.RequestKey
import dev.parthd.android.SessionKey
import dev.parthd.android.R
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.key
import dev.parthd.android.sessions.SessionsState
import dev.parthd.protocol.PermissionAnswer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Tells the user about one account's sessions while the app is out of sight, and keeps the sockets
 * open for that through [SessionsService]. The service runs while any session works or waits,
 * starts only while the app is in front (Android refuses a background start), and stops
 * [STOP_GRACE_MILLIS] after the last session goes idle, so a turn that ends and a reply that
 * follows share one service.
 *
 * Permission and AskUser requests reach the phone only on connections that loaded the session,
 * and `daemon.load_session` re-sends a pending one. So a session that waits while the app is in
 * the background is loaded through [loadSession], and its request then becomes a notification.
 * Once it stops waiting, or the app comes back, [releaseSession] lets that load go.
 */
class Notifier(
    private val context: Context,
    scope: CoroutineScope,
    sessions: StateFlow<SessionsState>,
    private val broker: ApprovalsBroker,
    private val foreground: StateFlow<Boolean>,
    private val loadSession: (machineId: String, sessionId: String) -> Unit,
    private val releaseSession: (machineId: String, sessionId: String) -> Unit,
    private val debug: DebugLog = DebugLog.None,
    private val clock: () -> Long = System::currentTimeMillis,
    service: ServiceControl = ServiceControl.Android(context),
    private val tracker: ServiceTracker = ServiceTracker(service, debug),
    private val stopGraceMillis: Long = STOP_GRACE_MILLIS,
    private val localTurnMillis: Long = LOCAL_TURN_MILLIS,
    private val waitForStopGrace: suspend () -> Unit = { delay(stopGraceMillis) },
) {
    /** Starts and stops [SessionsService]. Tests replace it. */
    interface ServiceControl {
        fun start()

        /** False when there was no service to stop, so no end will follow. */
        fun stop(): Boolean

        class Android(private val context: Context) : ServiceControl {
            override fun start() {
                context.startForegroundService(Intent(context, SessionsService::class.java))
            }

            override fun stop(): Boolean = context.stopService(Intent(context, SessionsService::class.java))
        }
    }

    /** Process-wide tracker for [SessionsService] so an async `onDestroy` across sign-out cannot corrupt the next account's start. */
    class ServiceTracker(
        private val service: ServiceControl,
        private val debug: DebugLog = DebugLog.None,
    ) {
        private var running = false

        /** Stops asked for whose service has not ended yet. A start can come before the stopped one ends. */
        private var stopping = 0

        fun start() {
            synchronized(this) {
                if (running) return
                running = true
                debug.record(Category.Lifecycle, "sessions service start")
                service.start()
            }
        }

        fun stop() {
            synchronized(this) {
                if (!running) return
                running = false
                debug.record(Category.Lifecycle, "sessions service stop")
                if (service.stop()) stopping++
            }
        }

        /**
         * The service ended, whether this asked it to or the system ended it. Android forbids starting it
         * again from the background, so the next return to the app starts it if work still needs it.
         */
        fun serviceEnded() {
            synchronized(this) {
                if (stopping > 0) {
                    stopping--
                    return
                }
                if (!running) return
                running = false
                debug.record(Category.Lifecycle, "sessions service ended")
            }
        }
    }

    private val ownScope = CoroutineScope(scope.coroutineContext + kotlinx.coroutines.SupervisorJob(scope.coroutineContext[kotlinx.coroutines.Job]))
    private val manager = context.getSystemService(NotificationManager::class.java)

    private val list: StateFlow<List<SessionSummary>> = sessions
        .map { state -> (state as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty() }
        .stateIn(ownScope, SharingStarted.Eagerly, emptyList())

    private val _ongoing = MutableStateFlow(Ongoing(0, 0))

    /** What the service's ongoing notification says. */
    val ongoing: StateFlow<Ongoing> = _ongoing.asStateFlow()

    data class Ongoing(val working: Int, val waiting: Int)

    private var closed = false

    /** Each posted request, with what it showed and whether it went out with sound. */
    private val posted = mutableMapOf<RequestKey, Posted>()

    private data class Posted(val alert: InputAlert, val loud: Boolean)
    private val finishedPosted = mutableSetOf<SessionKey>()
    private val loading = mutableSetOf<SessionKey>()
    private val turns = TurnWatch()

    /** Turns sent from this phone within [localTurnMillis], which the polled session list may not show yet. */
    private val sent = MutableStateFlow(0)

    init {
        createChannels()
        ownScope.launch {
            combine(list, broker.pending, foreground) { sessions, pending, front -> Snapshot(sessions, pending, front) }
                .collect { update(it) }
        }
        // On its own collector, so a stop that waits out the grace period never holds up a notification.
        ownScope.launch {
            combine(list, broker.pending, sent, foreground) { sessions, pending, sending, front ->
                Need(sending > 0 || needsConnection(sessions, pending), front)
            }.distinctUntilChanged().collectLatest { need ->
                when {
                    need.needed -> if (need.foreground) startService()
                    else -> {
                        // A new turn or request within the grace period cancels this stop.
                        waitForStopGrace()
                        stopService()
                    }
                }
            }
        }
    }

    private data class Need(val needed: Boolean, val foreground: Boolean)

    private data class Snapshot(val sessions: List<SessionSummary>, val pending: List<PendingRequest>, val foreground: Boolean)

    /**
     * A turn sent from the phone needs the connections before the next poll of the session list
     * shows it, and the user may leave the app first. So the service starts now, while the app is
     * in front, and the turn counts as work for [localTurnMillis].
     */
    fun turnStarted() {
        synchronized(this) {
            if (closed) return
            sent.update { it + 1 }
            if (foreground.value) tracker.start()
        }
        ownScope.launchHeld(Hold.once { sent.update { it - 1 } }) {
            delay(localTurnMillis)
        }
    }

    fun serviceEnded() = tracker.serviceEnded()

    fun close() {
        val toRelease = synchronized(this) {
            if (closed) return
            closed = true
            _ongoing.value = Ongoing(0, 0)
            cancelAll()
            loading.toList().also { loading.clear() }
        }
        ownScope.cancel()
        for ((machineId, sessionId) in toRelease) releaseSession(machineId.value, sessionId)
        synchronized(this) { tracker.stop() }
    }

    private fun startService() = synchronized(this) {
        if (!closed) tracker.start()
    }

    private fun stopService() = synchronized(this) {
        if (!closed) tracker.stop()
    }

    private fun update(now: Snapshot): Unit = synchronized(this) {
        if (closed) return
        _ongoing.value = Ongoing(
            working = now.sessions.count { it.status == SessionStatus.Working },
            waiting = now.sessions.count { it.status == SessionStatus.WaitingForYou },
        )
        val finished = turns.update(now.sessions, clock())
        val titles = now.sessions.associate { it.key to it.title }
        val current = now.pending.map { inputAlert(it, titles[it.sessionKey] ?: UNTITLED) }
        val keys = current.map { it.key }.toSet()
        for (key in posted.keys - keys) manager.cancel(requestTag(key), INPUT_ID)
        posted.keys.retainAll(keys)
        // In front a request still shows in the shade, which can cover the app, but without sound or a heads-up.
        val loud = !now.foreground
        for (alert in current) {
            val shown = Posted(alert, loud)
            val before = posted[alert.key]
            if (before == shown) continue
            // A request can arrive before the list names its session, so a later title updates it, without sound unless it just went loud.
            if (post(alert.tag, INPUT_ID, inputNotification(alert, loud, onlyAlertOnce = before?.loud == loud))) posted[alert.key] = shown
        }
        if (now.foreground) {
            cancelFinished()
            unload(keep = emptySet())
            return
        }
        for (session in finished) {
            val key = session.key
            if (post(sessionTag(key), FINISHED_ID, finishedNotification(session))) finishedPosted += key
        }
        // A session waiting with no request here was not loaded on this connection; loading it brings the request.
        val waiting = now.sessions.filter { it.status == SessionStatus.WaitingForYou }.map { it.key }.toSet()
        unload(keep = waiting)
        val answered = now.pending.map { it.sessionKey }.toSet()
        for (key in waiting - answered - loading) {
            loading += key
            debug.record(Category.Sessions, "loading a waiting session in the background")
            loadSession(key.machineId.value, key.sessionId)
        }
    }

    /**
     * Answers a notification button. The request is matched by machine and request id, so a button
     * can only answer the request it was shown for; if that one is gone, nothing is sent.
     */
    fun handle(intent: Intent) {
        val machineId = intent.getStringExtra(EXTRA_MACHINE)?.takeIf { it.isNotEmpty() } ?: return
        val requestId = intent.getStringExtra(EXTRA_REQUEST) ?: return
        val option = intent.getStringExtra(EXTRA_OPTION) ?: return
        val key = RequestKey(MachineId(machineId), requestId)
        val sent = if (synchronized(this) { closed }) false else broker.answer(key, PermissionAnswer(option))
        debug.record(Category.Sessions, "notification answer", data = buildJsonObject {
            put("option", option)
            put("sent", sent)
        })
        synchronized(this) { posted -= key }
        manager.cancel(requestTag(key), INPUT_ID)
    }

    private fun unload(keep: Set<SessionKey>) {
        val done = loading - keep
        loading.retainAll(keep)
        for ((machineId, sessionId) in done) releaseSession(machineId.value, sessionId)
    }

    private fun cancelAll() {
        for (key in posted.keys) manager.cancel(requestTag(key), INPUT_ID)
        posted.clear()
        cancelFinished()
    }

    private fun cancelFinished() {
        for (key in finishedPosted) manager.cancel(sessionTag(key), FINISHED_ID)
        finishedPosted.clear()
    }

    private fun post(tag: String, id: Int, notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        manager.notify(tag, id, notification)
        return true
    }

    private fun inputNotification(alert: InputAlert, loud: Boolean, onlyAlertOnce: Boolean): Notification {
        val builder = Notification.Builder(context, if (loud) CHANNEL_INPUT else CHANNEL_SESSIONS)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setSmallIcon(R.drawable.ic_bot)
            .setContentTitle(alert.sessionTitle)
            .setContentText(alert.text)
            .setSubText(context.getString(R.string.notify_needs_input))
            .setStyle(Notification.BigTextStyle().bigText(alert.text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(openIntent(context, alert.machineId.value, alert.sessionId))
            .setAutoCancel(true)
        alert.deny?.let { builder.addAction(action(alert, it, R.string.notify_deny)) }
        alert.approve?.let { builder.addAction(action(alert, it, R.string.notify_approve)) }
        return builder.build()
    }

    private fun action(alert: InputAlert, option: String, label: Int): Notification.Action {
        val intent = Intent(context, AlertActionReceiver::class.java)
            // The request is part of the identity, so FLAG_UPDATE_CURRENT can never point an old button at a new request.
            .setData("dev-parthd-answer://${Uri.encode(alert.machineId.value)}/${Uri.encode(alert.requestId)}/${Uri.encode(option)}".toUri())
            .putExtra(EXTRA_MACHINE, alert.machineId.value)
            .putExtra(EXTRA_REQUEST, alert.requestId)
            .putExtra(EXTRA_OPTION, option)
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null, context.getString(label), pending).build()
    }

    private fun finishedNotification(session: SessionSummary): Notification = Notification.Builder(context, CHANNEL_FINISHED)
        .setSmallIcon(R.drawable.ic_bot)
        .setContentTitle(context.getString(R.string.notify_finished))
        .setContentText(session.title)
        .setContentIntent(openIntent(context, session.machineId.value, session.id))
        .setAutoCancel(true)
        .build()

    /**
     * Desktop's default sounds: its "Acknowledge tone" (`fx-ack01`) when a session waits for input and
     * its "Soft chime" (`fx-ok01`) when one completes. A channel keeps the sound it was made with, so
     * a user's change in Android settings wins over these.
     */
    private fun createChannels() {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_INPUT, context.getString(R.string.notify_channel_input), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(sound(R.raw.fx_ack01), SOUND_ATTRIBUTES)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_FINISHED, context.getString(R.string.notify_channel_finished), NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(sound(R.raw.fx_ok01), SOUND_ATTRIBUTES)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SESSIONS, context.getString(R.string.notify_channel_sessions), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
    }

    private fun sound(raw: Int): Uri = "${ContentResolver.SCHEME_ANDROID_RESOURCE}://${context.packageName}/$raw".toUri()

    companion object {
        const val CHANNEL_INPUT = "needs_input"
        const val CHANNEL_FINISHED = "finished"
        const val CHANNEL_SESSIONS = "sessions"
        const val INPUT_ID = 1
        const val FINISHED_ID = 2
        const val SERVICE_ID = 3
        const val STOP_GRACE_MILLIS = 30_000L
        const val LOCAL_TURN_MILLIS = 60_000L
        const val EXTRA_MACHINE = "dev.parthd.android.MACHINE"
        const val EXTRA_SESSION = "dev.parthd.android.SESSION"
        const val EXTRA_REQUEST = "dev.parthd.android.REQUEST"
        const val EXTRA_OPTION = "dev.parthd.android.OPTION"
        private val SOUND_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        private const val UNTITLED = "Untitled"

        /** Dismisses a notification button whose account session is already gone, sending no answer. */
        fun dismissSignedOut(context: Context, intent: Intent) {
            val machineId = intent.getStringExtra(EXTRA_MACHINE)?.takeIf { it.isNotEmpty() } ?: return
            val requestId = intent.getStringExtra(EXTRA_REQUEST) ?: return
            context.getSystemService(NotificationManager::class.java)
                .cancel(requestTag(RequestKey(MachineId(machineId), requestId)), INPUT_ID)
        }

        /** Opens the app on a session; an open app gets it in onNewIntent. */
        fun openIntent(context: Context, machineId: String, sessionId: String): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .setData("dev-parthd-session://${Uri.encode(machineId)}/${Uri.encode(sessionId)}".toUri())
                .putExtra(EXTRA_MACHINE, machineId)
                .putExtra(EXTRA_SESSION, sessionId)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}
