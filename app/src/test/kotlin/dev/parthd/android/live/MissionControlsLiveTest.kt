package dev.parthd.android.live

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.MachineId
import dev.parthd.android.R
import dev.parthd.android.RequestKey
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.chat.modelLabel
import dev.parthd.android.debug.RecordingDebugLog
import dev.parthd.android.missions.MISSION_RESUME_TEXT
import dev.parthd.android.missions.MISSION_TAG
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.missions.MissionControls
import dev.parthd.android.missions.MissionRole
import dev.parthd.android.missions.MissionRow
import dev.parthd.android.missions.MissionScreen
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.missions.WorkerRow
import dev.parthd.android.missions.WorkerStatus
import dev.parthd.android.missions.canStop
import dev.parthd.android.missions.modelPick
import dev.parthd.android.missions.overlaid
import dev.parthd.android.missions.workerRows
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.LoadSessionParams
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.SessionTag
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Stop worker and Mission settings against a real daemon, run with
 * `scripts/live-lanes.sh run <port> '*MissionControlsLiveTest*'`.
 *
 * Lanes 1, 2, 3, 5, 8 and 10 share one real mission, because each needs a worker in a given
 * state and planning alone takes about two minutes: worker 1 runs on the model lane 5 picks and
 * finishes (lane 3), worker 2 sleeps so lanes 10, 2, 8 and 1 can act on it. Each lane prints its
 * own verdict. The other lanes each use a fresh orchestrator that never plans.
 *
 * Only a client that loaded the session gets its echoes, so lanes read the session's values back
 * through an empty update on a loaded connection, and print what load_session returned last.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class MissionControlsLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()
    private var dark by mutableStateOf(true)

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun aRunningMissionStopsItsWorkerAndRunsTheNextOnThePickedModel() {
        val live = live()
        git(live.folder, "init", "-q")
        File(live.folder, "README.md").writeText("# lane\n")
        git(live.folder, "add", "README.md")
        git(live.folder, "-c", "user.name=lane", "-c", "user.email=lane@example.com", "commit", "-q", "-m", "Start the lane repository")
        val scope = scope()
        answerEverything(live, scope)
        val id = orchestrator(live, "anDroid live mission controls", autonomy = "high")
        val echoes = Echoes(scope, live.connection, id)
        val second = connect(live, scope).also { load(it, id) }
        val controlsConnections = MutableStateFlow(mapOf(LIVE_MACHINE_ID to checkNotNull(second.readyStretch.value)))
        cleanups += { controlsConnections.value.values.forEach { it.connection.close() } }
        val chat = live.chat(id)
        val controls = MissionControls(LIVE_MACHINE_ID, id, controlsConnections, scope)
        val verdicts = linkedMapOf<Int, String>()
        fun lane(number: Int, block: () -> Unit) {
            val failure = runCatching(block).exceptionOrNull()
            verdicts[number] = failure?.let { "fail: ${it.message}" } ?: "pass"
            println("LIVE lane $number ${verdicts[number]}")
            failure?.printStackTrace()
        }
        show { MissionScreen(chat, null, "Live mission controls", { null }, {}, {}, controls) }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, GOAL)) }

        compose.waitUntil(PLAN_MS) { chat.state.value.mission?.progressLog.orEmpty().any { it is MissionProgressEntry.MissionAccepted } }
        compose.waitUntil(LOAD_MS) { chat.models.value.any { it.id == LIVE_MODEL } }
        lane(5) {
            val opened = System.nanoTime()
            openSettings(controls)
            compose.waitUntil(CHANGE_MS) { controls.settings.value.fromSession }
            println("LIVE perf settings read ${(System.nanoTime() - opened) / 1_000_000} ms")
            frame(live, 5)
            val models = chat.models.value
            val before = controls.settings.value.settings!!
            println("LIVE lane 5 after acceptance $before")
            val started = System.nanoTime()
            compose.onAllNodesWithText(modelLabel(before.workerModel!!.value, models), useUnmergedTree = true).onFirst().performScrollTo().performClick()
            compose.waitForIdle()
            frame(live, 5)
            compose.onAllNodesWithText(modelLabel(LIVE_MODEL, models), useUnmergedTree = true).onLast().performScrollTo().performClick()
            compose.waitUntil(CHANGE_MS) { echoes.after(started) { it.workerModel?.value == LIVE_MODEL } != null }
            println("LIVE perf settings change worker model ${echoes.msAfter(started) { it.workerModel?.value == LIVE_MODEL }} ms")
            capture(live, "mission-worker-model", 5)
            back()
        }
        // Validators stay cheap, and neither validation phase runs.
        setMission(live, id, MissionSettings(validationWorkerModel = NonBlankString(LIVE_MODEL), validationWorkerReasoningEffort = "off", skipScrutiny = true, skipUserTesting = true))
        compose.onAllNodesWithText("Workers").onFirst().performClick()

        compose.waitUntil(WORKER_MS) { started(chat).isNotEmpty() }
        val first = started(chat).first()
        println("LIVE worker 1 ${first.workerSessionId} feature=${first.featureId} model=${first.modelId} substitutedFrom=${first.substitutedFromModelId}")
        frame(live, 5)
        if (verdicts[5] == "pass" && first.modelId?.value != LIVE_MODEL) verdicts[5] = "fail: worker 1 ran on ${first.modelId}"
        println("LIVE lane 5 ${verdicts[5]}")

        compose.waitUntil(WORKER_MS) { rows(chat).any { it.sessionId == first.workerSessionId && it.status != WorkerStatus.Running } }
        lane(3) {
            frame(live, 3)
            val rows = rows(chat)
            println("LIVE lane 3 rows ${rows.map { "${it.name} ${it.status}" }}")
            capture(live, "mission-stop-done", 3)
            val done = rows.single { it.sessionId == first.workerSessionId }
            assertTrue(done.status != WorkerStatus.Running)
            assertTrue("the Workers tab does not show ${done.name}", count(done.name) > 0)
            // The next worker can start between reading the rows and the screen, so both are read until they agree.
            compose.waitUntil(CHANGE_MS) { rows(chat).count(::canStop) == count("Stop worker") }
        }

        compose.waitUntil(WORKER_MS) { rows(chat).any(::canStop) }
        val target = rows(chat).first(::canStop)
        println("LIVE worker 2 ${target.sessionId} ${target.feature}")
        lane(2) {
            frame(live, 2)
            compose.onNodeWithText("Stop worker").performClick()
            compose.onNodeWithText("Stop this worker?").assertIsDisplayed()
            capture(live, "mission-stop-cancel", 2)
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
            assertEquals(0, count("Stop this worker?"))
            Thread.sleep(3_000)
            frame(live, 2)
            assertEquals("a stop went out", emptySet<SessionKey>(), controls.stopping.value)
            assertTrue("the worker ended", rawWorkerRunning(live, id, target.sessionId))
            assertEquals(WorkerStatus.Running, rows(chat).single { it.sessionId == target.sessionId }.status)
        }

        lane(10) {
            dark = false
            compose.waitForIdle()
            compose.onNodeWithText("Stop worker").performClick()
            compose.onNodeWithText("Stop this worker?").assertIsDisplayed()
            compose.onNodeWithText(STOP_BODY).assertIsDisplayed()
            capture(live, "mission-light-dialog", 10)
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
            openSettings(controls)
            SHEET_LABELS.forEach { compose.onNodeWithText(it, useUnmergedTree = true).performScrollTo().assertIsDisplayed() }
            compose.onNodeWithText(SHEET_LABELS.first(), useUnmergedTree = true).performScrollTo()
            capture(live, "mission-light", 10)
            back()
            assertEquals("Cancel sent a stop", emptySet<SessionKey>(), controls.stopping.value)
        }
        dark = true
        compose.waitForIdle()

        lane(8) {
            compose.onNodeWithText("Stop worker").performClick()
            compose.onNodeWithText("Stop this worker?").assertIsDisplayed()
            second.close()
            runBlocking { withTimeout(10.seconds) { second.state.first { it !is ConnectionState.Ready } } }
            println("LIVE lane 8 connection ${second.state.value}")
            compose.onAllNodesWithText("Stop worker").onLast().performClick()
            val targetKey = SessionKey(LIVE_MACHINE_ID, target.sessionId)
            compose.waitUntil(CHANGE_MS) { targetKey in controls.stopFailures.value }
            compose.waitUntil(CHANGE_MS) { count("Could not stop the worker.") > 0 }
            println("LIVE lane 8 failure ${controls.stopFailures.value[targetKey]}")
            capture(live, "mission-offline", 8)
            assertEquals(WorkerStatus.Running, rows(chat).single { it.sessionId == target.sessionId }.status)
            assertTrue("the worker ended", rawWorkerRunning(live, id, target.sessionId))
            assertEquals(1, count("Stop worker"))
        }
        controlsConnections.value = mapOf(LIVE_MACHINE_ID to checkNotNull(connect(live, scope).also { load(it, id) }.readyStretch.value))

        lane(1) {
            println("LIVE lane 1 trunk not run: trunk has no MissionControls and its MissionScreen takes no controls, so this class does not compile there")
            val shown = rows(chat).map { it.sessionId }.toSet()
            val daemon = rawWorkerIds(live, id)
            println("LIVE lane 1 workers app=$shown daemon=$daemon")
            assertEquals("the Workers tab and the daemon list different workers", daemon, shown)
            frame(live, 1)
            val ms = stop(live, chat, target.sessionId)
            println("LIVE lane 1 stopped ${target.sessionId} failed row after $ms ms: ${rows(chat).single { it.sessionId == target.sessionId }.status}")
            capture(live, "mission-stop", 1)
            assertTrue("the failed row took $ms ms", ms <= STOP_RULE_MS)
        }

        // The perf box stops three workers; a resumed orchestrator may or may not start another one.
        val seen = mutableSetOf(first.workerSessionId, target.sessionId)
        repeat(2) { n ->
            val outcome = runCatching {
                chat.resume(MISSION_RESUME_TEXT) { reason -> println("LIVE perf resume refused: $reason") }
                compose.waitUntil(WORKER_MS) { rows(chat).any { canStop(it) && it.sessionId !in seen } }
                val next = rows(chat).first { canStop(it) && it.sessionId !in seen }
                seen += next.sessionId
                Thread.sleep(3_000)
                stop(live, chat, next.sessionId)
            }
            println("LIVE perf stop ${n + 2} ${outcome.getOrNull()?.let { "$it ms" } ?: "not measured: ${outcome.exceptionOrNull()?.message}"}")
        }

        println("LIVE scenario verdicts $verdicts")
        val failed = verdicts.filterValues { it != "pass" }
        assertTrue("lanes failed: $failed", failed.isEmpty())
    }

    @Test
    fun theSettingsSheetShowsTheLiveSessionsValues() {
        val live = live()
        val scope = scope()
        val id = orchestrator(live, "anDroid live mission settings")
        val echoes = Echoes(scope, live.connection, id)
        // Away from the defaults, so the sheet cannot pass by showing them.
        val preset = MissionSettings(validationWorkerModel = NonBlankString(LIVE_MODEL), validationWorkerReasoningEffort = "off", skipUserTesting = false)
        val (chat, controls) = settingsScreen(live, scope, id, preset)
        val session = sessionValues(live, id, echoes)
        println("LIVE lane 4 session=$session shown=${controls.settings.value.settings}")
        assertEquals(preset, session.copy(workerModel = null, workerReasoningEffort = null, skipScrutiny = null))
        compose.waitUntil(CHANGE_MS) { controls.settings.value.settings == session }
        val models = chat.models.value
        // The composer behind the sheet can show the same model names, and the sheet comes after it.
        compose.onAllNodesWithText(modelLabel(session.workerModel!!.value, models), useUnmergedTree = true).onLast().performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(modelLabel(LIVE_MODEL, models), useUnmergedTree = true).onLast().performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Skip user testing", useUnmergedTree = true).performScrollTo()
        compose.onNodeWithText("Skip user testing").assertIsOff()
        if (session.skipScrutiny == true) compose.onNodeWithText("Skip scrutiny").assertIsOn() else compose.onNodeWithText("Skip scrutiny").assertIsOff()
        compose.onNodeWithText(SHEET_LABELS.first(), useUnmergedTree = true).performScrollTo()
        capture(live, "mission-settings", 4)
        println("LIVE lane 4 loadSession=${loadSessionMissionSettings(live, id)}")
    }

    @Test
    fun turningOnSkipScrutinyReachesTheSession() {
        val live = live()
        val scope = scope()
        val id = orchestrator(live, "anDroid live mission skip")
        val echoes = Echoes(scope, live.connection, id)
        val (_, controls) = settingsScreen(live, scope, id, MissionSettings(skipScrutiny = false))
        compose.waitUntil(CHANGE_MS) { controls.settings.value.settings?.skipScrutiny == false }
        compose.onNodeWithText("Skip scrutiny", useUnmergedTree = true).performScrollTo()
        compose.onNodeWithText("Skip scrutiny").assertIsOff()
        frame(live, 6)
        val started = System.nanoTime()
        compose.onNodeWithText("Skip scrutiny").performClick()
        compose.waitUntil(CHANGE_MS) { echoes.after(started) { it.skipScrutiny == true } != null }
        println("LIVE perf settings change skipScrutiny ${echoes.msAfter(started) { it.skipScrutiny == true }} ms")
        compose.onNodeWithText("Skip scrutiny").assertIsOn()
        capture(live, "mission-skip", 6)
        val session = sessionValues(live, id, echoes)
        println("LIVE lane 6 session=$session loadSession=${loadSessionMissionSettings(live, id)}")
        assertEquals(true, session.skipScrutiny)
    }

    @Test
    fun aRefusedChangeComesBackWithTheReason() {
        val live = live()
        val scope = scope()
        val id = orchestrator(live, "anDroid live mission refused")
        val (_, controls) = settingsScreen(live, scope, id)
        val before = controls.settings.value.settings!!.skipUserTesting == true
        live.raw("daemon.close_session", buildJsonObject { put("sessionId", id) })
        compose.onNodeWithText("Skip user testing", useUnmergedTree = true).performScrollTo()
        compose.onNodeWithText("Skip user testing").performClick()
        compose.waitUntil(CHANGE_MS) { controls.settings.value.refused != null }
        compose.waitUntil(CHANGE_MS) { count("Could not change the mission settings.") > 0 }
        println("LIVE lane 7 refused=${controls.settings.value.refused} skipUserTesting=${controls.settings.value.settings?.skipUserTesting}")
        if (before) compose.onNodeWithText("Skip user testing").assertIsOn() else compose.onNodeWithText("Skip user testing").assertIsOff()
        compose.onNodeWithText("Could not change the mission settings.", substring = true, useUnmergedTree = true).performScrollTo()
        capture(live, "mission-refused", 7)
        assertEquals(before, controls.settings.value.settings?.skipUserTesting == true)
    }

    @Test
    fun aNewValidatorLevelReachesTheSession() {
        val live = live()
        val scope = scope()
        val id = orchestrator(live, "anDroid live mission validator")
        val echoes = Echoes(scope, live.connection, id)
        val (chat, controls) = settingsScreen(live, scope, id, MissionSettings(validationWorkerModel = NonBlankString(LIVE_MODEL), validationWorkerReasoningEffort = "off"))
        compose.waitUntil(CHANGE_MS) { controls.settings.value.settings?.validationWorkerModel?.value == LIVE_MODEL }
        val efforts = chat.models.value.single { it.id == LIVE_MODEL }.supportedReasoningEfforts
        val picked = efforts.first { it != "off" }
        println("LIVE lane 9 levels=$efforts picking $picked")
        frame(live, 9)
        val started = System.nanoTime()
        compose.onAllNodesWithText(effortText(picked), useUnmergedTree = true).onLast().performScrollTo().performClick()
        compose.waitUntil(CHANGE_MS) { echoes.after(started) { it.validationWorkerReasoningEffort == picked } != null }
        println("LIVE perf settings change validator level ${echoes.msAfter(started) { it.validationWorkerReasoningEffort == picked }} ms")
        capture(live, "mission-validator", 9)
        val session = sessionValues(live, id, echoes)
        println("LIVE lane 9 session=$session loadSession=${loadSessionMissionSettings(live, id)}")
        assertEquals(picked, session.validationWorkerReasoningEffort)

        // The perf box: ten more changes, each timed from the tap to the session's echo.
        compose.onNodeWithText("Skip user testing", useUnmergedTree = true).performScrollTo()
        val times = (1..PERF_CHANGES).map {
            val target = controls.settings.value.settings?.skipUserTesting != true
            val tapped = System.nanoTime()
            compose.onNodeWithText("Skip user testing").performClick()
            compose.waitUntil(CHANGE_MS) { echoes.after(tapped) { it.skipUserTesting == target } != null }
            echoes.msAfter(tapped) { it.skipUserTesting == target }!!
        }
        println("LIVE perf settings changes ms=$times median=${times.sorted()[times.size / 2]} max=${times.max()}")
    }

    @Test
    fun aReconnectBeforeAcceptanceKeepsThePhonesAndDesktopsSettings() {
        val live = live()
        val scope = scope()
        // live.connection made the session, so it gets its echoes and stands in for desktop.
        val id = orchestrator(live, "anDroid live mission reconnect")
        val echoes = Echoes(scope, live.connection, id)
        val phone = MutableStateFlow(mapOf(LIVE_MACHINE_ID to checkNotNull(connect(live, scope).readyStretch.value)))
        cleanups += { phone.value.values.forEach { it.connection.close() } }
        val chat = ChatController(LIVE_MACHINE, id, phone, live.credentials, live.broker, scope)
        val controls = MissionControls(LIVE_MACHINE_ID, id, phone, scope)
        show { MissionScreen(chat, null, "Live mission reconnect", { null }, {}, {}, controls) }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready && chat.models.value.any { it.id == LIVE_MODEL } }
        openSettings(controls)
        compose.waitUntil(CHANGE_MS) { controls.settings.value.fromSession }
        val models = chat.models.value
        val before = controls.settings.value.settings!!
        println("LIVE lane 11 before $before")
        assertTrue("the user's default worker is already $LIVE_MODEL, so the pick shows nothing", before.workerModel?.value != LIVE_MODEL)
        val picked = System.nanoTime()
        compose.onAllNodesWithText(modelLabel(before.workerModel!!.value, models), useUnmergedTree = true).onFirst().performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(modelLabel(LIVE_MODEL, models), useUnmergedTree = true).onLast().performScrollTo().performClick()
        compose.waitUntil(CHANGE_MS) { echoes.after(picked) { it.workerModel?.value == LIVE_MODEL } != null }
        back()

        reconnect(live, scope, phone, chat, echoes)
        val afterPhone = sessionValues(live, id, echoes)
        println("LIVE lane 11 phone pick after a reconnect session=$afterPhone")
        assertEquals(LIVE_MODEL, afterPhone.workerModel?.value)

        phone.value.values.forEach { it.connection.close() }
        phone.value = emptyMap()
        val desktops = MissionSettings(skipScrutiny = afterPhone.skipScrutiny != true, skipUserTesting = afterPhone.skipUserTesting != true)
        setMission(live, id, desktops)
        reconnect(live, scope, phone, chat, echoes)
        val afterDesktop = sessionValues(live, id, echoes)
        println("LIVE lane 11 desktop change after the phone opened the mission session=$afterDesktop")
        assertEquals(afterPhone.overlaid(desktops), afterDesktop)
        openSettings(controls)
        compose.waitUntil(CHANGE_MS) { controls.settings.value.settings == afterDesktop }
        compose.onNodeWithText("Skip user testing", useUnmergedTree = true).performScrollTo()
        capture(live, "mission-reconnect", 11)
        println("LIVE lane 11 loadSession=${loadSessionMissionSettings(live, id)}")
    }

    @Test
    fun aModelPickedRightAfterAReconnectsLoadReachesTheSession() {
        val live = live()
        val scope = scope()
        val id = orchestrator(live, "anDroid live mission pick during a load")
        val echoes = Echoes(scope, live.connection, id)
        val phone = MutableStateFlow(mapOf(LIVE_MACHINE_ID to checkNotNull(connect(live, scope).readyStretch.value)))
        cleanups += { phone.value.values.forEach { it.connection.close() } }
        val chat = ChatController(LIVE_MACHINE, id, phone, live.credentials, live.broker, scope)
        val controls = MissionControls(LIVE_MACHINE_ID, id, phone, scope)
        show { MissionScreen(chat, null, "Live mission pick during a load", { null }, {}, {}, controls) }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready && chat.models.value.any { it.id == LIVE_MODEL } }
        openSettings(controls)
        compose.waitUntil(CHANGE_MS) { controls.settings.value.fromSession }
        val before = controls.settings.value.settings!!
        assertTrue("the user's default worker is already $LIVE_MODEL, so the pick shows nothing", before.workerModel?.value != LIVE_MODEL)
        val pick = modelPick(MissionRole.Worker, before, chat.models.value.single { it.id == LIVE_MODEL })
        frame(live, 12)

        // The pick goes in at the new connection's load echo, before the load answers and its put back goes out.
        val fresh = connect(live, scope)
        val picked = CompletableDeferred<Boolean>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            fresh.events.first { it is SessionEvent.SettingsUpdated && it.sessionId == id && it.settings.missionSettings != null }
            picked.complete(controls.change(pick))
        }
        val old = phone.value.values.map { it.connection }
        phone.value = mapOf(LIVE_MACHINE_ID to checkNotNull(fresh.readyStretch.value))
        old.forEach { it.close() }
        compose.waitUntil(LOAD_MS) { picked.isCompleted && chat.status.value == ChatStatus.Ready }
        compose.waitUntil(CHANGE_MS) { !controls.busy }
        // Long enough for a late drop to defaults or a late put back to land.
        Thread.sleep(3_000)
        val session = sessionValues(live, id, echoes)
        println("LIVE lane 12 accepted=${runBlocking { picked.await() }} before=$before pick=$pick session=$session shown=${controls.settings.value.settings}")
        capture(live, "mission-pick-during-load", 12)
        assertEquals(true, runBlocking { picked.await() })
        assertEquals(before.overlaid(pick), session)
        assertEquals(session, controls.settings.value.settings)
        back()
        dropTiming(live, scope)
    }

    /** Measures whether a load's drop to the defaults can land after a change sent during the load or right after its answer. */
    private fun dropTiming(live: LiveDaemon, scope: CoroutineScope) {
        val id = orchestrator(live, "anDroid live mission drop timing")
        val echoes = Echoes(scope, live.connection, id)
        val probe = connect(live, scope)
        cleanups += { probe.close() }
        load(probe, id)
        fun flip(during: Boolean) {
            val base = sessionValues(live, id, echoes)
            val target = base.skipScrutiny != true
            runBlocking {
                val loading = async(start = CoroutineStart.UNDISPATCHED) { probe.call(DaemonMethods.LoadSession, LoadSessionParams(id, apiKey)) }
                if (!during) loading.await()
                probe.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, missionSettings = MissionSettings(skipScrutiny = target)))
                loading.await()
            }
            val soon = sessionValues(live, id, echoes)
            Thread.sleep(3_000)
            val later = sessionValues(live, id, echoes)
            println("LIVE lane 12 drop timing, change sent ${if (during) "during the load" else "right after its answer"}: sent skipScrutiny=$target, read at once=${soon.skipScrutiny}, read 3 s later=${later.skipScrutiny}")
        }
        repeat(DROP_TRIES) {
            flip(during = true)
            flip(during = false)
        }
    }

    /** Gives the phone a new connection and waits until its load_session has answered and any put back has landed. */
    private fun reconnect(live: LiveDaemon, scope: CoroutineScope, phone: MutableStateFlow<Map<MachineId, ReadyStretch>>, chat: ChatController, echoes: Echoes) {
        val old = phone.value.values.map { it.connection }
        val asked = System.nanoTime()
        phone.value = mapOf(LIVE_MACHINE_ID to checkNotNull(connect(live, scope).readyStretch.value))
        old.forEach { it.close() }
        // Each load_session first echoes the session's values to every client that loaded it.
        compose.waitUntil(LOAD_MS) { echoes.after(asked) { true } != null && chat.status.value == ChatStatus.Ready }
        Thread.sleep(1_000)
    }

    /**
     * A mission whose session files are gone, as the tester's was. Its load answers -32004, and the
     * sheet's read answers -32603 as it does for any session not loaded yet, so only the load can end the reads.
     */
    @Test
    fun aMissionWhoseSessionIsGoneSaysSoAndItsSheetStopsReading() {
        val live = live()
        val scope = scope()
        val id = orchestrator(live, "anDroid live mission gone", archive = false)
        cleanups += { if (sessionFiles(live, id).isNotEmpty()) archiveAll(live, id) }
        live.raw("daemon.close_session", buildJsonObject { put("sessionId", id) })
        val files = sessionFiles(live, id)
        assertEquals("the session's files are $files", setOf("$id.jsonl", "$id.settings.json"), files.map { it.name }.toSet())
        files.forEach { check(it.delete()) { "could not delete $it" } }
        val debug = RecordingDebugLog()
        val chat = live.chat(id)
        val controls = MissionControls(LIVE_MACHINE_ID, id, live.connections, scope, debug)
        val listed = MissionRow(id, LIVE_MACHINE_ID, "Live", "Live mission gone", MissionState.Paused, live.folder.name, 1, 2, 0, 0, elapsedMs = null)
        show { MissionScreen(chat, listed, "Live mission gone", { null }, {}, {}, controls) }
        compose.waitUntil(LOAD_MS) { chat.status.value is ChatStatus.Failed }
        println("LIVE lane 11 status=${chat.status.value}")
        assertEquals(ChatStatus.Failed("Session not found: $id", gone = true), chat.status.value)
        assertEquals(1, count("This mission's session is gone from its machine, so it cannot resume."))
        assertEquals(0, compose.onAllNodesWithText("Resume").fetchSemanticsNodes().size)
        capture(live, "mission-gone", 11)

        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.waitUntil(CHANGE_MS) { count("Could not load this mission's settings. Session not found: $id") > 0 }
        assertEquals(0, count("Loading mission settings"))
        assertEquals(0, count("Skip scrutiny"))
        capture(live, "mission-gone-settings", 11)
        // The sheet follows on the main looper, which a sleeping test thread holds, so a follower off it is timed too.
        val follower = scope.launch { controls.followSettings() }
        Thread.sleep(5_000)
        follower.cancel()
        val reads = debug.messages().count { it == "mission settings read failed" }
        val refusal = runCatching {
            runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, missionSettings = MissionSettings())) }
        }.exceptionOrNull()
        println("LIVE lane 11 readsIn5s=$reads gone=${controls.settings.value.gone} readRefusal=${refusal?.message}")
        assertEquals(0, reads)
        assertEquals("No active session found for ID", refusal?.message)
    }

    /** The session's log and settings, which droid keeps under ~/.factory/sessions in a folder named for the session's cwd. */
    private fun sessionFiles(live: LiveDaemon, id: String): List<File> =
        File(live.daemonHome, ".factory/sessions").walk().maxDepth(2).filter { it.isFile && it.name.startsWith(id) }.toList()

    /** One composition per lane, so a lane can capture several moments; [dark] switches the theme in place. */
    private fun show(content: @Composable () -> Unit) {
        // The library's init provider does not run under Robolectric.
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme(dark = dark) {
                Box(Modifier.width(400.dp).background(FactoryTheme.colors.page)) { content() }
            }
        }
        compose.waitForIdle()
    }

    /** Writes `shots/[name].png` for the lane, and the same image as a video frame. */
    private fun capture(live: LiveDaemon, name: String, lane: Int): File {
        val file = write(live.shots, "$name.png")
        println("LIVE screenshot ${file.absolutePath}")
        frame(live, lane)
        return file
    }

    /** Frames sit beside `shots`, named by lane and time, so the video can take lanes 1 to 6 in order. */
    private fun frame(live: LiveDaemon, lane: Int) {
        write(File(live.shots.parentFile, "frames"), "lane%02d-%d.png".format(lane, System.nanoTime()))
    }

    private fun write(dir: File, name: String): File {
        compose.waitForIdle()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        dir.mkdirs()
        return File(dir, name).also { file -> file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun openSettings(controls: MissionControls) {
        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.waitUntil(CHANGE_MS) { controls.settings.value.settings != null }
        compose.waitForIdle()
    }

    /** A fresh orchestrator on the Chat tab with the sheet open on the session's own values, after [preset] went out. */
    private fun settingsScreen(live: LiveDaemon, scope: CoroutineScope, id: String, preset: MissionSettings? = null): Pair<ChatController, MissionControls> {
        val echoes = Echoes(scope, live.connection, id)
        val chat = live.chat(id)
        val controls = MissionControls(LIVE_MACHINE_ID, id, live.connections, scope)
        show { MissionScreen(chat, null, "Live mission settings", { null }, {}, {}, controls) }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready && chat.models.value.any { it.id == LIVE_MODEL } }
        preset?.let { setMission(live, id, it) }
        val opened = System.nanoTime()
        openSettings(controls)
        // The defaults show first; the lane waits for the session's own echo.
        compose.waitUntil(CHANGE_MS) { echoes.after(opened) { true } != null }
        compose.waitForIdle()
        return chat to controls
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }

    private fun orchestrator(live: LiveDaemon, title: String, autonomy: String = "off", archive: Boolean = true): String {
        val id = UUID.randomUUID().toString()
        val result = runBlocking {
            live.connection.call(
                DaemonMethods.InitializeSession,
                InitializeSessionParams(
                    cwd = live.folder.path,
                    token = apiKey,
                    sessionId = id,
                    autonomyLevel = autonomy,
                    interactionMode = MODE_MISSION,
                    modelId = LIVE_MODEL,
                    reasoningEffort = "off",
                    title = title,
                    decompSessionType = ROLE_ORCHESTRATOR,
                    tags = listOf(SessionTag(MISSION_TAG, mapOf("role" to ROLE_ORCHESTRATOR, "missionId" to id))),
                ),
            )
        }
        if (archive) cleanups += { archiveAll(live, id) }
        assertEquals(MODE_MISSION, result.settings.interactionMode)
        return id
    }

    private fun setMission(live: LiveDaemon, id: String, settings: MissionSettings) {
        runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, missionSettings = settings)) }
    }

    /** The session's values, from the echo of an empty update on the connection that loaded it. */
    private fun sessionValues(live: LiveDaemon, id: String, echoes: Echoes): MissionSettings {
        val asked = System.nanoTime()
        setMission(live, id, MissionSettings())
        compose.waitUntil(CHANGE_MS) { echoes.after(asked) { true } != null }
        return echoes.after(asked) { true }!!.second
    }

    /** The daemon sends a session's events only to clients that loaded it. */
    private fun load(connection: DaemonConnection, id: String) {
        runBlocking { connection.call(DaemonMethods.LoadSession, LoadSessionParams(id, apiKey)) }
    }

    /** Answers every permission with its first proceed option and every question with no preference, as a hands-off user would. */
    private fun answerEverything(live: LiveDaemon, scope: CoroutineScope) {
        scope.launch {
            live.broker.pending.collect { pending ->
                pending.forEach { request ->
                    when (request) {
                        is PendingRequest.Permission -> {
                            val values = request.request.options.map { it.value.value }
                            val pick = values.firstOrNull { it == "proceed_once" } ?: values.firstOrNull { it.startsWith("proceed") } ?: values.first()
                            println("LIVE permission ${request.sessionId} ${request.request.toolUses.map { it.toolUse.name }} -> $pick")
                            live.broker.answer(RequestKey(LIVE_MACHINE_ID, request.requestId), PermissionAnswer(pick))
                        }
                        is PendingRequest.Question -> {
                            println("LIVE ask_user ${request.sessionId} ${request.request.questions.map { it.question }}")
                            val answers = request.request.questions.map { AskUserAnswer.Answer(it.index, it.question, NO_PREFERENCE) }
                            live.broker.answer(RequestKey(LIVE_MACHINE_ID, request.requestId), AskUserAnswer(answers))
                        }
                    }
                }
            }
        }
    }

    /** The app's own connection type on its own socket, so a lane can drop it without touching the rest. */
    private fun connect(live: LiveDaemon, scope: CoroutineScope): DaemonConnection {
        val client = OkHttpClient()
        cleanups += {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        val connection = DaemonConnection(Endpoint.Direct(url), DaemonCredential.ApiKey(apiKey), client, live.broker.handlersFor(LIVE_MACHINE_ID), scope)
        connection.connect()
        val state = runBlocking {
            withTimeoutOrNull(LiveDaemon.CONNECT_TIMEOUT) { connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Offline } }
        }
        if (state is ConnectionState.Ready) return connection
        connection.close()
        error("a second connection to $url did not get ready: $state")
    }

    private fun started(chat: ChatController) =
        chat.state.value.mission?.progressLog.orEmpty().filterIsInstance<MissionProgressEntry.WorkerStarted>()

    private fun rows(chat: ChatController): List<WorkerRow> = chat.state.value.mission?.let(::workerRows).orEmpty()

    /** Confirms the stop on [workerSessionId]'s row and returns the milliseconds until the row reads failed. */
    private fun stop(live: LiveDaemon, chat: ChatController, workerSessionId: String): Long {
        val row = rows(chat).single { it.sessionId == workerSessionId }
        val buttons = compose.onAllNodesWithText("Stop worker").fetchSemanticsNodes().size
        assertEquals("one running worker", 1, buttons)
        compose.onNodeWithText("Stop worker").performClick()
        frame(live, 1)
        val started = System.nanoTime()
        compose.onAllNodesWithText("Stop worker").onLast().performClick()
        compose.waitUntil(STOP_WAIT_MS) { rows(chat).single { it.sessionId == row.sessionId }.status is WorkerStatus.Failed }
        return (System.nanoTime() - started) / 1_000_000
    }

    private fun rawMission(live: LiveDaemon, id: String): JsonObject =
        live.raw("daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) }).getValue("mission").jsonObject

    private fun rawWorkerIds(live: LiveDaemon, id: String): Set<String> {
        val mission = rawMission(live, id)
        val listed = mission["workerSessionIds"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        return (listed + mission["workerStates"]?.jsonObject.orEmpty().keys).toSet()
    }

    /** Per the daemon, not the app: no end time and no failed entry. */
    private fun rawWorkerRunning(live: LiveDaemon, id: String, workerSessionId: String): Boolean {
        val mission = rawMission(live, id)
        val state = mission["workerStates"]?.jsonObject?.get(workerSessionId)?.jsonObject
        val failed = mission["progressLog"]?.jsonArray.orEmpty().any {
            val entry = it.jsonObject
            entry["type"]?.jsonPrimitive?.contentOrNull == "worker_failed" && entry["workerSessionId"]?.jsonPrimitive?.contentOrNull == workerSessionId
        }
        return state != null && state["completedAt"].let { it == null || it is JsonNull } && !failed
    }

    private fun loadSessionMissionSettings(live: LiveDaemon, id: String) =
        live.raw("daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })["settings"]?.jsonObject?.get("missionSettings")

    /** Interrupts the orchestrator, then archives it and every worker it started in the lane folder. */
    private fun archiveAll(live: LiveDaemon, id: String) {
        runBlocking { runCatching { live.connection.call(DaemonMethods.InterruptSession, SessionIdParams(id)) } }
        val listed = runBlocking { live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 100)) }
            .sessions.filter { it.cwd?.value == live.folder.path }.map { it.sessionId }
        val failures = (listOf(id) + listed).distinct().mapNotNull { session ->
            runCatching { runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(session, force = true)) } }
                .exceptionOrNull()?.let { "archive $session: ${it.message}" }
        }
        println("LIVE archived ${(listOf(id) + listed).distinct()}")
        check(failures.isEmpty()) { failures.joinToString() }
    }

    private fun effortText(effort: String): String {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val res = when (effort) {
            "none" -> R.string.effort_none
            "off" -> R.string.effort_off
            "dynamic" -> R.string.effort_dynamic
            "minimal" -> R.string.effort_minimal
            "low" -> R.string.effort_low
            "medium" -> R.string.effort_medium
            "high" -> R.string.effort_high
            "xhigh" -> R.string.effort_xhigh
            "max" -> R.string.effort_max
            else -> return effort
        }
        return context.getString(res)
    }

    private fun git(folder: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(folder).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    /** Every mission settings echo for one session, with when it arrived, from the moment this is made. */
    private class Echoes(scope: CoroutineScope, connection: DaemonConnection, private val sessionId: String) {
        private val seen = MutableStateFlow<List<Pair<Long, MissionSettings>>>(emptyList())

        init {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                connection.events.collect { event ->
                    if (event is SessionEvent.SettingsUpdated && event.sessionId == sessionId) {
                        val settings = event.settings.missionSettings ?: return@collect
                        val at = System.nanoTime()
                        seen.update { it + (at to settings) }
                    }
                }
            }
        }

        fun after(nanos: Long, matches: (MissionSettings) -> Boolean) = seen.value.firstOrNull { it.first >= nanos && matches(it.second) }

        fun msAfter(nanos: Long, matches: (MissionSettings) -> Boolean) = after(nanos, matches)?.let { (it.first - nanos) / 1_000_000 }
    }

    private val url: String get() = System.getenv("LIVE_DAEMON")
    private val apiKey: String get() = System.getenv("FACTORY_API_KEY")

    private companion object {
        val SHEET_LABELS = listOf("Mission settings", "Worker model", "Worker reasoning level", "Validator model", "Validator reasoning level", "Skip scrutiny", "Skip user testing")
        const val STOP_BODY = "It shows as failed and the mission pauses. Resume the mission to let the orchestrator decide what to do next."
        const val NO_PREFERENCE = "No preference. Use your best judgment and proceed."
        val GOAL = listOf(
            "This is an automated test of mission controls. Do not ask me any questions. Propose the mission right away.",
            "The mission has exactly one milestone named m1 with exactly two features and no validation features. Run the features one at a time in this order.",
            "Feature 1, id say-hello: create hello.txt containing hi.",
            "Feature 2, id wait-a-while: run the shell command `sleep 900` in the foreground, then create wait.txt containing done.",
            "Keep everything minimal. After the proposal is accepted, start the mission run immediately.",
        ).joinToString(" ")
        const val PERF_CHANGES = 10
        const val DROP_TRIES = 3
        const val LOAD_MS = 30_000L
        const val CHANGE_MS = 10_000L
        const val PLAN_MS = 180_000L
        const val WORKER_MS = 420_000L
        const val STOP_WAIT_MS = 30_000L
        const val STOP_RULE_MS = 5_000L
    }
}
