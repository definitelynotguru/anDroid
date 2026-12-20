package dev.parthd.android.notify

import dev.parthd.android.MachineId

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.AnDroidApp
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class NotifierTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val sessions = MutableStateFlow<SessionsState>(SessionsState.Loaded(emptyList()))
    private val foreground = MutableStateFlow(false)
    private val loads = mutableListOf<Pair<String, String>>()
    private val releases = mutableListOf<Pair<String, String>>()
    private val service = RecordingService()
    private val serviceTracker = Notifier.ServiceTracker(service)
    private var now = 0L

    private fun newNotifier(notifierScope: CoroutineScope = scope) = Notifier(
        context = context,
        scope = notifierScope,
        sessions = sessions,
        broker = broker,
        foreground = foreground,
        loadSession = { machineId, sessionId -> loads += machineId to sessionId },
        releaseSession = { machineId, sessionId -> releases += machineId to sessionId },
        clock = { now },
        service = service,
        tracker = serviceTracker,
        stopGraceMillis = 200,
        localTurnMillis = 300,
    )

    private val notifier = newNotifier()

    @Before
    fun grant() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun waitingPlaysDesktopsAcknowledgeToneAndFinishingItsSoftChime() {
        fun soundOf(channel: String) = manager.getNotificationChannel(channel).sound.toString()
        assertEquals("android.resource://${context.packageName}/${dev.parthd.android.R.raw.fx_ack01}", soundOf(Notifier.CHANNEL_INPUT))
        assertEquals("android.resource://${context.packageName}/${dev.parthd.android.R.raw.fx_ok01}", soundOf(Notifier.CHANNEL_FINISHED))
    }

    @Test
    fun aPermissionInTheBackgroundPostsApproveAndDenyAndApproveAnswersThatRequest() {
        val daemon = ScriptedDaemon("[]")
        runBlocking { daemons.connect(daemon) }
        sessions.value = loaded(SessionStatus.WaitingForYou)
        daemon.request("req-1", "daemon.request_permission", EXEC)

        val posted = awaitNotification(Notifier.INPUT_ID)
        assertEquals("Fix the build", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Droid needs input", posted.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertEquals(listOf("Deny", "Approve"), posted.actions.map { it.title.toString() })

        val approve = shadowOf(posted.actions[1].actionIntent).savedIntent
        notifier.handle(approve)
        val response = daemon.responses.poll(5, TimeUnit.SECONDS)!!
        assertEquals("req-1", response.getValue("id").jsonPrimitive.content)
        assertEquals("proceed_once", response.getValue("result").jsonObject.getValue("selectedOption").jsonPrimitive.content)
        idle()
        assertTrue(active(Notifier.INPUT_ID).isEmpty())
    }

    @Test
    fun alertActionReceiverDismissesNotificationWhenSignedOutWithoutSendingAnAnswer() {
        val daemon = ScriptedDaemon("[]")
        runBlocking { daemons.connect(daemon) }
        sessions.value = loaded(SessionStatus.WaitingForYou)
        daemon.request("req-1", "daemon.request_permission", EXEC)

        val posted = awaitNotification(Notifier.INPUT_ID)
        val approve = shadowOf(posted.actions[1].actionIntent).savedIntent
        val app = ApplicationProvider.getApplicationContext<AnDroidApp>()
        assertNull(app.session.value)

        AlertActionReceiver().onReceive(app, approve)

        assertNull(daemon.responses.poll(300, TimeUnit.MILLISECONDS))
        assertTrue(active(Notifier.INPUT_ID).isEmpty())
    }

    @Test
    fun eachRequestGetsItsOwnButtonsSoAnOldButtonCannotAnswerANewRequest() {
        val daemon = ScriptedDaemon("[]")
        val connection = runBlocking { daemons.connect(daemon).connection }
        // MachinesRepository does this for every connection it opens.
        broker.follow(scope, MachineId("box"), connection)
        sessions.value = loaded(SessionStatus.WaitingForYou)
        daemon.request("req-1", "daemon.request_permission", EXEC)
        val first = awaitNotification(Notifier.INPUT_ID)
        val oldDeny = shadowOf(first.actions[0].actionIntent).savedIntent

        // Answered on desktop: the daemon says so, and the next request comes in.
        daemon.notify("""{"type":"permission_resolved","requestId":"req-1","selectedOption":"proceed_once"}""")
        daemon.request("req-2", "daemon.request_permission", EXEC)
        val deadline = System.nanoTime() + 5_000_000_000
        while (active(Notifier.INPUT_ID).map { it.tag } != listOf("3:box/req-2")) {
            check(System.nanoTime() < deadline) { "notifications were ${active(Notifier.INPUT_ID).map { it.tag }}" }
            idle()
            Thread.sleep(10)
        }

        notifier.handle(oldDeny)
        assertNull(daemon.responses.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(listOf("3:box/req-2"), active(Notifier.INPUT_ID).map { it.tag })
    }

    @Test
    fun inFrontARequestShowsQuietlyWithItsSessionCommandAndButtonsAndLeavingTheAppAlertsIt() {
        foreground.value = true
        val daemon = ScriptedDaemon("[]")
        runBlocking { daemons.connect(daemon) }
        sessions.value = loaded(SessionStatus.WaitingForYou, title = "Stopwatch test")
        daemon.request("req-1", "daemon.request_permission", EXEC)

        val quiet = awaitNotification(Notifier.INPUT_ID)
        assertEquals("Stopwatch test", quiet.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Execute: ls", quiet.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Droid needs input", quiet.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertEquals(listOf("Deny", "Approve"), quiet.actions.map { it.title.toString() })
        assertEquals(Notifier.CHANNEL_SESSIONS, quiet.channelId)

        foreground.value = false
        val deadline = System.nanoTime() + 5_000_000_000
        while (active(Notifier.INPUT_ID).map { it.notification.channelId } != listOf(Notifier.CHANNEL_INPUT)) {
            check(System.nanoTime() < deadline) { "channels were ${active(Notifier.INPUT_ID).map { it.notification.channelId }}" }
            idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun aRequestPostedWithSoundIsPostedQuietlyOnceTheAppComesToTheFront() {
        val daemon = ScriptedDaemon("[]")
        runBlocking { daemons.connect(daemon) }
        sessions.value = loaded(SessionStatus.WaitingForYou)
        daemon.request("req-1", "daemon.request_permission", EXEC)
        assertEquals(Notifier.CHANNEL_INPUT, awaitNotification(Notifier.INPUT_ID).channelId)

        foreground.value = true
        val deadline = System.nanoTime() + 5_000_000_000
        while (active(Notifier.INPUT_ID).map { it.notification.channelId } != listOf(Notifier.CHANNEL_SESSIONS)) {
            check(System.nanoTime() < deadline) { "channels were ${active(Notifier.INPUT_ID).map { it.notification.channelId }}" }
            idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun aRequestPostedBeforeTheListNamesItsSessionTakesTheTitleOnceListedWithoutAlertingAgain() {
        val daemon = ScriptedDaemon("[]")
        runBlocking { daemons.connect(daemon) }
        daemon.request("req-1", "daemon.request_permission", EXEC)
        assertEquals("Untitled", awaitNotification(Notifier.INPUT_ID).extras.getString(Notification.EXTRA_TITLE))

        sessions.value = loaded(SessionStatus.WaitingForYou, title = "Stopwatch test")
        val deadline = System.nanoTime() + 5_000_000_000
        while (active(Notifier.INPUT_ID).map { it.notification.extras.getString(Notification.EXTRA_TITLE) } != listOf("Stopwatch test")) {
            check(System.nanoTime() < deadline) { "titles were ${active(Notifier.INPUT_ID).map { it.notification.extras.getString(Notification.EXTRA_TITLE) }}" }
            idle()
            Thread.sleep(10)
        }
        val renamed = active(Notifier.INPUT_ID).single().notification
        assertEquals(Notifier.CHANNEL_INPUT, renamed.channelId)
        assertTrue("the rename alerts again", renamed.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test
    fun aSessionWaitingInTheBackgroundWithoutItsRequestIsLoadedOnce() {
        sessions.value = loaded(SessionStatus.WaitingForYou)
        idle()
        assertEquals(listOf("box" to SESSION), loads)
        sessions.value = loaded(SessionStatus.WaitingForYou, title = "Renamed")
        idle()
        assertEquals(1, loads.size)
    }

    @Test
    fun aSessionLoadedInTheBackgroundIsReleasedOnceItStopsWaitingTheAppComesBackOrTheUserSignsOut() {
        sessions.value = loaded(SessionStatus.WaitingForYou)
        idle()
        assertEquals(listOf("box" to SESSION), loads)
        assertEquals(emptyList<Pair<String, String>>(), releases)

        sessions.value = loaded(SessionStatus.Working)
        idle()
        assertEquals(listOf("box" to SESSION), releases)

        sessions.value = loaded(SessionStatus.WaitingForYou)
        idle()
        foreground.value = true
        idle()
        assertEquals(listOf("box" to SESSION, "box" to SESSION), releases)

        foreground.value = false
        idle()
        notifier.close()
        idle()
        assertEquals(3, loads.size)
        assertEquals(listOf("box" to SESSION, "box" to SESSION, "box" to SESSION), releases)
    }

    @Test
    fun aLongTurnThatEndsInTheBackgroundIsReported() {
        sessions.value = loaded(SessionStatus.Working)
        idle()
        now = 61_000
        sessions.value = loaded(SessionStatus.Idle)
        val finished = awaitNotification(Notifier.FINISHED_ID)
        assertEquals("Droid finished", finished.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Fix the build", finished.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun signingOutClearsEveryAlertStopsTheServiceAndLoadsAWaitingSessionAgainAfterSignIn() {
        foreground.value = true
        sessions.value = loaded(SessionStatus.Working)
        idle()
        foreground.value = false
        now = 61_000
        sessions.value = loaded(SessionStatus.Idle)
        awaitNotification(Notifier.FINISHED_ID)
        sessions.value = loaded(SessionStatus.WaitingForYou)
        idle()
        assertEquals(listOf("box" to SESSION), loads)

        notifier.close()
        idle()
        assertTrue(active(Notifier.FINISHED_ID).isEmpty())
        assertEquals(listOf("start", "stop"), service.calls)

        val nextScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            newNotifier(nextScope)
            idle()
            assertEquals(listOf("box" to SESSION, "box" to SESSION), loads)
        } finally {
            nextScope.cancel()
        }
    }

    @Test
    fun aFinishedAlertClearsWhenTheAppComesBack() {
        sessions.value = loaded(SessionStatus.Working)
        idle()
        now = 61_000
        sessions.value = loaded(SessionStatus.Idle)
        awaitNotification(Notifier.FINISHED_ID)

        foreground.value = true
        idle()
        assertTrue(active(Notifier.FINISHED_ID).isEmpty())
    }

    @Test
    fun aServiceTheSystemEndedStartsAgainOnTheNextReturnToTheApp() {
        foreground.value = true
        sessions.value = loaded(SessionStatus.Working)
        idle()
        foreground.value = false
        idle()
        assertEquals(listOf("start"), service.calls)

        notifier.serviceEnded()
        foreground.value = true
        idle()
        assertEquals(listOf("start", "start"), service.calls)
    }

    @Test
    fun aServiceStartedAgainBeforeTheStoppedOneEndedStillStopsLater() {
        foreground.value = true
        sessions.value = loaded(SessionStatus.Working)
        idle()
        sessions.value = loaded(SessionStatus.Idle)
        idleFor(250)
        sessions.value = loaded(SessionStatus.Working)
        idle()
        assertEquals(listOf("start", "stop", "start"), service.calls)

        // Android destroys the stopped instance after the new start went out.
        notifier.serviceEnded()
        sessions.value = loaded(SessionStatus.Idle)
        idleFor(250)
        assertEquals(listOf("start", "stop", "start", "stop"), service.calls)
    }

    @Test
    fun aStopThatFindsNoServiceWaitsForNoEnd() {
        foreground.value = true
        sessions.value = loaded(SessionStatus.Working)
        idle()
        service.found = false
        sessions.value = loaded(SessionStatus.Idle)
        idleFor(250)
        service.found = true
        sessions.value = loaded(SessionStatus.Working)
        idle()
        assertEquals(listOf("start", "stop", "start"), service.calls)

        // The system ends the new service; the stop before it ended nothing, so this end is the new one's.
        notifier.serviceEnded()
        foreground.value = false
        idle()
        foreground.value = true
        idle()
        assertEquals(listOf("start", "stop", "start", "start"), service.calls)
    }

    @Test
    fun theServiceStartsInFrontWhileWorkRunsAndStopsAfterTheGracePeriod() {
        sessions.value = loaded(SessionStatus.Working)
        idle()
        assertEquals(emptyList<String>(), service.calls)

        foreground.value = true
        idle()
        assertEquals(listOf("start"), service.calls)

        // Idle and back to work inside the grace period keeps one service.
        sessions.value = loaded(SessionStatus.Idle)
        idle()
        sessions.value = loaded(SessionStatus.Working)
        idleFor(300)
        assertEquals(listOf("start"), service.calls)

        sessions.value = loaded(SessionStatus.Idle)
        idleFor(100)
        assertEquals(listOf("start"), service.calls)
        idleFor(150)
        assertEquals(listOf("start", "stop"), service.calls)
    }

    @Test
    fun aTurnSentJustBeforeLeavingStartsTheServiceAtOnceAndItsLaterRequestPosts() {
        val daemon = ScriptedDaemon("[]")
        runBlocking { daemons.connect(daemon) }
        foreground.value = true
        sessions.value = loaded(SessionStatus.Idle)
        idle()
        assertEquals(emptyList<String>(), service.calls)

        // Sent and left before the next poll of the session list, which still says idle.
        notifier.turnStarted()
        assertEquals(listOf("start"), service.calls)
        foreground.value = false
        idleFor(250)
        assertEquals(listOf("start"), service.calls)

        daemon.request("req-1", "daemon.request_permission", EXEC)
        assertEquals(listOf("Deny", "Approve"), awaitNotification(Notifier.INPUT_ID).actions.map { it.title.toString() })
        // The request now holds the service, and once it is answered the usual grace period applies.
        idleFor(400)
        assertEquals(listOf("start"), service.calls)
    }

    @Test
    fun aTurnSentThatTheListNeverShowsStopsTheServiceAfterItsHoldAndTheGracePeriod() {
        foreground.value = true
        sessions.value = loaded(SessionStatus.Idle)
        idle()
        notifier.turnStarted()
        foreground.value = false
        idleFor(250)
        assertEquals(listOf("start"), service.calls)
        idleFor(300)
        assertEquals(listOf("start", "stop"), service.calls)
    }

    @Test
    fun closedAccountNotifierCollectorCannotStopNextAccountsService() {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val scopeA = CoroutineScope(SupervisorJob() + dispatcher)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val sharedService = RecordingService()
        val sessionsA = MutableStateFlow<SessionsState>(loaded(SessionStatus.Working))
        val sessionsB = MutableStateFlow<SessionsState>(loaded(SessionStatus.Working))
        val front = MutableStateFlow(true)
        val enteredGrace = java.util.concurrent.CountDownLatch(1)
        val releaseGrace = java.util.concurrent.CountDownLatch(1)
        val startedA = java.util.concurrent.CountDownLatch(1)
        val gatedService = object : Notifier.ServiceControl {
            override fun start() {
                sharedService.start()
                startedA.countDown()
            }

            override fun stop(): Boolean = sharedService.stop()
        }
        val tracker = Notifier.ServiceTracker(gatedService)
        try {
            val notifierA = Notifier(
                context = context,
                scope = scopeA,
                sessions = sessionsA,
                broker = ApprovalsBroker(),
                foreground = front,
                loadSession = { _, _ -> },
                releaseSession = { _, _ -> },
                clock = { now },
                service = gatedService,
                tracker = tracker,
                stopGraceMillis = 50,
                localTurnMillis = 300,
                waitForStopGrace = {
                    enteredGrace.countDown()
                    assertTrue("grace gate was never released", releaseGrace.await(5, TimeUnit.SECONDS))
                },
            )
            assertTrue("account A never started service", startedA.await(5, TimeUnit.SECONDS))
            sessionsA.value = loaded(SessionStatus.Idle)
            assertTrue("account A collector never reached stop grace", enteredGrace.await(5, TimeUnit.SECONDS))

            // Account A closes while its collector has already passed the grace wait and is about to stop the service.
            notifierA.close()
            assertEquals(listOf("start", "stop"), sharedService.calls)

            // Account B starts the service on the shared tracker.
            val notifierB = Notifier(
                context = context,
                scope = scopeB,
                sessions = sessionsB,
                broker = ApprovalsBroker(),
                foreground = front,
                loadSession = { _, _ -> },
                releaseSession = { _, _ -> },
                clock = { now },
                service = gatedService,
                tracker = tracker,
                stopGraceMillis = 50,
                localTurnMillis = 300,
            )
            idle()
            assertEquals(listOf("start", "stop", "start"), sharedService.calls)

            // Account A's collector resumes after grace and tries to stop; it must not stop Account B's service.
            releaseGrace.countDown()
            val drained = java.util.concurrent.CountDownLatch(1)
            executor.execute { drained.countDown() }
            assertTrue(drained.await(5, TimeUnit.SECONDS))

            assertEquals(
                "closed account A collector must not stop account B's active service",
                listOf("start", "stop", "start"),
                sharedService.calls,
            )
            notifierB.close()
        } finally {
            releaseGrace.countDown()
            scopeA.cancel()
            scopeB.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun sessionFromIntentRejectsBlankMachineOrSessionId() {
        val emptyMachine = android.content.Intent()
            .putExtra(Notifier.EXTRA_MACHINE, "")
            .putExtra(Notifier.EXTRA_SESSION, SESSION)
        val blankMachine = android.content.Intent()
            .putExtra(Notifier.EXTRA_MACHINE, "   ")
            .putExtra(Notifier.EXTRA_SESSION, SESSION)
        val emptySession = android.content.Intent()
            .putExtra(Notifier.EXTRA_MACHINE, "box")
            .putExtra(Notifier.EXTRA_SESSION, "")
        val valid = android.content.Intent()
            .putExtra(Notifier.EXTRA_MACHINE, "box")
            .putExtra(Notifier.EXTRA_SESSION, SESSION)

        assertNull(dev.parthd.android.sessionFromIntent(emptyMachine))
        assertNull(dev.parthd.android.sessionFromIntent(blankMachine))
        assertNull(dev.parthd.android.sessionFromIntent(emptySession))
        assertEquals(dev.parthd.android.OpenSession(MachineId("box"), SESSION, ""), dev.parthd.android.sessionFromIntent(valid))
    }

    @Test
    fun handleIgnoresAnIntentWithAnEmptyMachineId() {
        val intent = android.content.Intent()
            .putExtra(Notifier.EXTRA_MACHINE, "")
            .putExtra(Notifier.EXTRA_REQUEST, "r1")
            .putExtra(Notifier.EXTRA_OPTION, "proceed_once")

        notifier.handle(intent)
        assertTrue(manager.activeNotifications.filter { it.id == Notifier.INPUT_ID }.isEmpty())
    }

    @Test
    fun cancellingOneRequestDoesNotCancelAnotherWhoseMachineAndRequestShareSlashes() {
        val daemonA = ScriptedDaemon("[]")
        val daemonAB = ScriptedDaemon("[]")
        val connA = runBlocking { daemons.connect(daemonA, machineId = MachineId("a")).connection }
        val connAB = runBlocking { daemons.connect(daemonAB, machineId = MachineId("a/b")).connection }
        broker.follow(scope, MachineId("a"), connA)
        broker.follow(scope, MachineId("a/b"), connAB)

        daemonA.request("b/c", "daemon.request_permission", EXEC)
        daemonAB.request("c", "daemon.request_permission", EXEC)
        val bothDeadline = System.nanoTime() + 5_000_000_000
        while (active(Notifier.INPUT_ID).map { it.tag }.toSet() != setOf("1:a/b/c", "3:a/b/c")) {
            check(System.nanoTime() < bothDeadline) { "notifications were ${active(Notifier.INPUT_ID).map { it.tag }}" }
            idle()
            Thread.sleep(10)
        }

        daemonA.notify("""{"type":"permission_resolved","requestId":"b/c","selectedOption":"proceed_once"}""")
        val remainingDeadline = System.nanoTime() + 5_000_000_000
        while (active(Notifier.INPUT_ID).map { it.tag } != listOf("3:a/b/c")) {
            check(System.nanoTime() < remainingDeadline) { "notifications were ${active(Notifier.INPUT_ID).map { it.tag }}" }
            idle()
            Thread.sleep(10)
        }

        val surviving = active(Notifier.INPUT_ID).single()
        assertEquals("3:a/b/c", surviving.tag)
        val approveSecond = shadowOf(surviving.notification.actions[1].actionIntent).savedIntent
        assertEquals("a/b", approveSecond.getStringExtra(Notifier.EXTRA_MACHINE))
        assertEquals("c", approveSecond.getStringExtra(Notifier.EXTRA_REQUEST))
    }

    private class RecordingService : Notifier.ServiceControl {
        val calls = mutableListOf<String>()

        /** Whether a stop finds a service to stop, as `stopService` answers. */
        var found = true

        override fun start() {
            calls += "start"
        }

        override fun stop(): Boolean {
            calls += "stop"
            return found
        }
    }

    private fun loaded(status: SessionStatus, title: String = "Fix the build") = SessionsState.Loaded(
        listOf(ProjectGroup(MachineId("box"), null, "/repo", "repo", listOf(SessionSummary(SESSION, MachineId("box"), title, status, "/repo", 0)))),
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Main-thread delays run on Robolectric's clock, which only moves when told. */
    private fun idleFor(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(millis))

    private fun active(id: Int) = shadowOf(manager).activeNotifications.filter { it.id == id }

    private fun awaitNotification(id: Int): Notification {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            idle()
            active(id).firstOrNull()?.let { return it.notification }
            check(System.nanoTime() < deadline) { "no notification $id" }
            Thread.sleep(10)
        }
    }

    private suspend fun <T> kotlinx.coroutines.flow.StateFlow<List<T>>.awaitNonEmpty() =
        kotlinx.coroutines.withTimeout(5_000) { first { it.isNotEmpty() } }

    private companion object {
        const val EXEC = """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t1","name":"Execute","input":{"command":"ls"}},"confirmationType":"exec"}],
            "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}"""
    }
}
