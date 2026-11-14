package dev.parthd.android.live

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.notify.Notifier
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * The background notifications against a real daemon: the app's [Notifier], [SessionsRepository],
 * and [ChatSessions] on a real connection, with the app in the background. Run with
 * `scripts/live-lanes.sh run <port> '*NotificationsLiveTest*'`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class NotificationsLiveTest {
    @get:Rule val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull() }
        failures.firstOrNull()?.let { throw it }
    }

    @Test
    fun aPermissionInTheBackgroundPostsDenyAndApproveAndApproveRunsTheCommand() {
        val live = daemon()
        val phone = Phone(live)
        val id = live.newSession("anDroid live notify approve").sessionId
        send(live, id, command("touch approved.txt"))

        // The request can land before the phone's list names the new session, and the title follows once it does.
        val posted = await("the request never showed its session's title", TURN_MS) {
            active(Notifier.INPUT_ID).firstOrNull()?.notification?.takeIf { it.extras.getString(Notification.EXTRA_TITLE) != "Untitled" }
        }
        val text = posted.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        println("LIVE input text=${text.replace('\n', '|')} loads=${phone.loads}")
        assertEquals("anDroid live notify approve", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Droid needs input", posted.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertEquals(listOf("Deny", "Approve"), posted.actions.map { it.title.toString() })
        assertTrue(text, text.contains("touch approved.txt"))

        phone.notifier.handle(shadowOf(posted.actions[1].actionIntent).savedIntent)
        val marker = File(live.folder, "approved.txt")
        await("approved.txt did not appear", TURN_MS) { marker.takeIf { it.exists() } }
        await("The notification did not clear", CLEAR_MS) { active(Notifier.INPUT_ID).isEmpty().takeIf { it } }
        live.screenshot(compose, "notify-approve") {
            Lines(listOf("Posted: ${posted.extras.getString(Notification.EXTRA_TITLE)}", text, "Buttons: ${posted.actions.joinToString { it.title }}", "Tapped Approve", "approved.txt exists: ${marker.exists()}", "Notification cleared: ${active(Notifier.INPUT_ID).isEmpty()}"))
        }
    }

    @Test
    fun aSessionStartedOnAnotherConnectionIsLoadedAndDenyStopsItsCommand() {
        val desktop = daemon()
        val phone = Phone(daemon())
        val id = desktop.newSession("anDroid live notify desktop").sessionId
        send(desktop, id, command("touch denied.txt"))

        val posted = awaitInput()
        println("LIVE desktop-started input loads=${phone.loads}")
        assertEquals(listOf("Deny", "Approve"), posted.actions.map { it.title.toString() })

        phone.notifier.handle(shadowOf(posted.actions[0].actionIntent).savedIntent)
        await("The turn did not end", TURN_MS) { phone.status(id)?.takeIf { it == SessionStatus.Idle } }
        await("The notification did not clear", CLEAR_MS) { active(Notifier.INPUT_ID).isEmpty().takeIf { it } }
        val marker = File(desktop.folder, "denied.txt")
        assertFalse(marker.path, marker.exists())
        // Whatever the phone loaded only to bring a request is closed again once the session stops waiting.
        assertEquals(phone.loads.toSet(), phone.releases.toSet())
        desktop.screenshot(compose, "notify-desktop-deny") {
            Lines(listOf("Started on another connection", "Phone loads: ${phone.loads.size}, releases: ${phone.releases.size}", "Buttons: ${posted.actions.joinToString { it.title }}", "Tapped Deny", "denied.txt exists: ${marker.exists()}", "Status: ${phone.status(id)}"))
        }
    }

    @Test
    fun aTurnLongerThanAMinutePostsDroidFinished() {
        val live = daemon()
        val phone = Phone(live)
        val id = live.newSession(FINISHED_TITLE).sessionId
        send(live, id, command("touch finished.txt"))
        val posted = awaitInput()
        // The turn counts from when the phone first saw it working, and waiting for an answer counts too.
        idleFor(TURN_LONG_ENOUGH_MS)
        phone.notifier.handle(shadowOf(posted.actions[1].actionIntent).savedIntent)
        println("LIVE finished lane approved, pending=${live.broker.pending.value.size}")
        val finished = try {
            await("Droid finished was not posted", IDLE_MS, phone.history) { active(Notifier.FINISHED_ID).firstOrNull()?.notification }
        } finally {
            println("LIVE finished lane list history:\n" + phone.history.joinToString("\n"))
        }
        val text = finished.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        println("LIVE finished text=$text")
        assertEquals("Droid finished", finished.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(FINISHED_TITLE, text)
        assertTrue(File(live.folder, "finished.txt").exists())
        live.screenshot(compose, "notify-finished") {
            Lines(listOf("Posted: ${finished.extras.getString(Notification.EXTRA_TITLE)}", text))
        }
    }

    @Test
    fun aQuickTurnPostsNothing() {
        val live = daemon()
        val phone = Phone(live)
        val id = live.newSession("anDroid live notify quick").sessionId
        send(live, id, "Reply with only the word ok. Do not use tools.")
        await("The phone did not see it work", TURN_MS, phone.history) { phone.status(id)?.takeIf { it != SessionStatus.Idle } }
        await("The phone did not see it idle", IDLE_MS, phone.history) { phone.status(id)?.takeIf { it == SessionStatus.Idle } }
        idleFor(2_000)
        val posted = shadowOf(manager).activeNotifications.map { it.notification.extras.getString(Notification.EXTRA_TITLE) }
        println("LIVE quick turn posted=$posted")
        assertEquals(emptyList<String>(), posted)
        live.screenshot(compose, "notify-quick") {
            Lines(listOf("A quick turn ended in the background", "Notifications: ${posted.size}"))
        }
    }

    /** The app's notification stack on [live]'s connection, in the background and signed in. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private inner class Phone(live: LiveDaemon) {
        /** Each change of what the list says about a session, for the lane's log. */
        val history = CopyOnWriteArrayList<String>()
        val loads = CopyOnWriteArrayList<Pair<String, String>>()
        val releases = CopyOnWriteArrayList<Pair<String, String>>()
        private val sessions: SessionsRepository
        val notifier: Notifier

        init {
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val main = scope(Dispatchers.Main.immediate)
            sessions = SessionsRepository(scope(Dispatchers.IO.limitedParallelism(1)), live.connections, flowOf(mapOf(LIVE_MACHINE to "live")), openedInterval = 1.seconds)
            val chats = ChatSessions(scope(Dispatchers.Default), live.connections, live.credentials, live.broker)
            notifier = Notifier(
                context = context,
                scope = main,
                sessions = sessions.state,
                broker = live.broker,
                foreground = MutableStateFlow(false),
                signedIn = MutableStateFlow(true),
                loadSession = { machineId, sessionId ->
                    loads += machineId to sessionId
                    chats.openInBackground(machineId, sessionId)
                },
                releaseSession = { machineId, sessionId ->
                    releases += machineId to sessionId
                    chats.release(machineId, sessionId)
                },
                service = object : Notifier.ServiceControl {
                    override fun start() {}

                    override fun stop() = true
                },
            )
            main.launch {
                sessions.state.collect { state ->
                    // Only this lane's sessions: the daemon also lists every other session on the machine.
                    val listed = (state as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty()
                        .filter { it.cwd?.startsWith(live.folder.parent) == true }
                        .joinToString { "${it.title}=${it.status}" }
                    if (history.lastOrNull()?.substringAfter(' ') != listed) history += "${System.currentTimeMillis() % 1_000_000} $listed"
                }
            }
        }

        fun status(id: String): SessionStatus? =
            (sessions.state.value as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }?.firstOrNull { it.id == id }?.status
    }

    private fun daemon() = LiveDaemon().also { cleanups += it::close }

    private fun scope(dispatcher: kotlinx.coroutines.CoroutineDispatcher) =
        CoroutineScope(SupervisorJob() + dispatcher).also { scope -> cleanups += { scope.cancel() } }

    private fun send(live: LiveDaemon, id: String, text: String) {
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, text)) }
    }

    private fun command(line: String) =
        "Use the Execute tool to run exactly this shell command in the current folder and nothing else: $line\nThen reply with the word done."

    private fun active(id: Int) = shadowOf(manager).activeNotifications.filter { it.id == id }

    private fun awaitInput(): Notification = await("Droid needs input was not posted", TURN_MS) { active(Notifier.INPUT_ID).firstOrNull()?.notification }

    /**
     * Runs the main looper, where the notifier lives, until [probe] gives a value. A timeout fails with
     * [failure] and, when given, the phone's list [history], so the log shows whether the session ever left Working.
     */
    private fun <T : Any> await(failure: String, timeoutMs: Long, history: List<String>? = null, probe: () -> T?): T {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            probe()?.let { return it }
            check(System.nanoTime() < deadline) {
                "$failure within $timeoutMs ms" + history?.let { "\nList history:\n" + it.joinToString("\n").ifEmpty { "(the list never showed the session)" } }.orEmpty()
            }
            Thread.sleep(POLL_MS)
        }
    }

    private fun idleFor(millis: Long) {
        val until = System.nanoTime() + millis * 1_000_000
        while (System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL_MS)
        }
    }

    private companion object {
        const val FINISHED_TITLE = "anDroid live notify finished"
        const val TURN_MS = 120_000L

        // A real turn sometimes runs past TURN_MS before the list shows it idle.
        const val IDLE_MS = 240_000L
        const val CLEAR_MS = 15_000L
        const val POLL_MS = 50L

        // Past the 60 s a turn must last before "Droid finished" goes out.
        const val TURN_LONG_ENOUGH_MS = 62_000L
    }
}

@Composable
private fun Lines(lines: List<String>) {
    val colors = FactoryTheme.colors
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        lines.forEach { BasicText(it, style = FactoryTheme.type.ui.copy(color = colors.textPrimary)) }
    }
}
