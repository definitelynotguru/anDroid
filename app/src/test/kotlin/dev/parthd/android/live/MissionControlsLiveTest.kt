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
import dev.parthd.android.R
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.chat.modelLabel
import dev.parthd.android.missions.MISSION_RESUME_TEXT
import dev.parthd.android.missions.MISSION_TAG
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.missions.MissionControls
import dev.parthd.android.missions.MissionScreen
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.missions.WorkerRow
import dev.parthd.android.missions.WorkerStatus
import dev.parthd.android.missions.canStop
import dev.parthd.android.missions.workerRows
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.SessionTag
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
 * load_session carries no mission settings on droid 0.243.0, so "load_session returns" checks go
 * through a second client's echo read and print what load_session returned.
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
        val second = connect(live, scope)
        val controlsConnections = MutableStateFlow(mapOf(LIVE_MACHINE to second))
        cleanups += { controlsConnections.value.values.forEach { it.close() } }
        val chat = live.chat(id)
        val controls = MissionControls(LIVE_MACHINE, id, controlsConnections, scope)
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

        // Accepting the proposal resets the mission settings to the user's defaults, so the pick comes after it.
        compose.waitUntil(PLAN_MS) { chat.state.value.mission?.progressLog.orEmpty().any { it is MissionProgressEntry.MissionAccepted } }
        compose.waitUntil(LOAD_MS) { chat.models.value.any { it.id == LIVE_MODEL } }
        lane(5) {
            val opened = System.nanoTime()
            openSettings(controls)
            compose.waitUntil(CHANGE_MS) { echoes.after(opened) { true } != null }
            frame(live, 5)
            val models = chat.models.value
            val before = controls.settings.value.settings!!
            println("LIVE lane 5 after acceptance $before")
            val started = System.nanoTime()
            compose.onAllNodesWithText(modelLabel(before.workerModel!!, models), useUnmergedTree = true).onFirst().performScrollTo().performClick()
            compose.waitForIdle()
            frame(live, 5)
            compose.onAllNodesWithText(modelLabel(LIVE_MODEL, models), useUnmergedTree = true).onLast().performScrollTo().performClick()
            compose.waitUntil(CHANGE_MS) { echoes.after(started) { it.workerModel == LIVE_MODEL } != null }
            println("LIVE perf settings change worker model ${echoes.msAfter(started) { it.workerModel == LIVE_MODEL }} ms")
            capture(live, "mission-worker-model", 5)
            back()
        }
        // Validators stay cheap, and neither validation phase runs.
        setMission(live, id, MissionSettings(validationWorkerModel = LIVE_MODEL, validationWorkerReasoningEffort = "off", skipScrutiny = true, skipUserTesting = true))
        compose.onAllNodesWithText("Workers").onFirst().performClick()

        compose.waitUntil(WORKER_MS) { started(chat).isNotEmpty() }
        val first = started(chat).first()
        println("LIVE worker 1 ${first.workerSessionId} feature=${first.featureId} model=${first.modelId} substitutedFrom=${first.substitutedFromModelId}")
        frame(live, 5)
        if (verdicts[5] == "pass" && first.modelId != LIVE_MODEL) verdicts[5] = "fail: worker 1 ran on ${first.modelId}"
        println("LIVE lane 5 ${verdicts[5]}")

        compose.waitUntil(WORKER_MS) { rows(chat).any { it.sessionId == first.workerSessionId && it.status != WorkerStatus.Running } }
        lane(3) {
            frame(live, 3)
            val rows = rows(chat)
            println("LIVE lane 3 rows ${rows.map { "${it.name} ${it.status}" }}")
            capture(live, "mission-stop-done", 3)
            assertTrue(rows.single { it.sessionId == first.workerSessionId }.status != WorkerStatus.Running)
            assertEquals("Stop worker shows only on running rows", rows.count(::canStop), count("Stop worker"))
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
            assertEquals("a stop went out", emptySet<String>(), controls.stopping.value)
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
            assertEquals("Cancel sent a stop", emptySet<String>(), controls.stopping.value)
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
            compose.waitUntil(CHANGE_MS) { target.sessionId in controls.stopFailures.value }
            compose.waitUntil(CHANGE_MS) { count("Could not stop the worker.") > 0 }
            println("LIVE lane 8 failure ${controls.stopFailures.value[target.sessionId]}")
            capture(live, "mission-offline", 8)
            assertEquals(WorkerStatus.Running, rows(chat).single { it.sessionId == target.sessionId }.status)
            assertTrue("the worker ended", rawWorkerRunning(live, id, target.sessionId))
            assertEquals(1, count("Stop worker"))
        }
        controlsConnections.value = mapOf(LIVE_MACHINE to connect(live, scope))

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
        // Away from the defaults, so the sheet cannot pass by showing them.
        setMission(live, id, MissionSettings(validationWorkerModel = LIVE_MODEL, validationWorkerReasoningEffort = "off", skipUserTesting = false))
        val (chat, controls) = settingsScreen(live, scope, id)
        val session = freshClientMissionSettings(id)
        println("LIVE lane 4 session=$session shown=${controls.settings.value.settings} loadSession=${loadSessionMissionSettings(live, id)}")
        compose.waitUntil(CHANGE_MS) { controls.settings.value.settings == session }
        val models = chat.models.value
        // The composer behind the sheet can show the same model names, and the sheet comes after it.
        compose.onAllNodesWithText(modelLabel(session.workerModel!!, models), useUnmergedTree = true).onLast().performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(modelLabel(LIVE_MODEL, models), useUnmergedTree = true).onLast().performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Skip user testing", useUnmergedTree = true).performScrollTo()
        compose.onNodeWithText("Skip user testing").assertIsOff()
        if (session.skipScrutiny == true) compose.onNodeWithText("Skip scrutiny").assertIsOn() else compose.onNodeWithText("Skip scrutiny").assertIsOff()
        compose.onNodeWithText(SHEET_LABELS.first(), useUnmergedTree = true).performScrollTo()
        capture(live, "mission-settings", 4)
    }

    @Test
    fun turningOnSkipScrutinyReachesTheSession() {
        val live = live()
        val scope = scope()
        val id = orchestrator(live, "anDroid live mission skip")
        setMission(live, id, MissionSettings(skipScrutiny = false))
        val echoes = Echoes(scope, live.connection, id)
        val (_, controls) = settingsScreen(live, scope, id)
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
        val session = freshClientMissionSettings(id)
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
        raw(live, "daemon.close_session", buildJsonObject { put("sessionId", id) })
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
        setMission(live, id, MissionSettings(validationWorkerModel = LIVE_MODEL, validationWorkerReasoningEffort = "off"))
        val echoes = Echoes(scope, live.connection, id)
        val (chat, controls) = settingsScreen(live, scope, id)
        compose.waitUntil(CHANGE_MS) { controls.settings.value.settings?.validationWorkerModel == LIVE_MODEL }
        val efforts = chat.models.value.single { it.id == LIVE_MODEL }.supportedReasoningEfforts
        val picked = efforts.first { it != "off" }
        println("LIVE lane 9 levels=$efforts picking $picked")
        frame(live, 9)
        val started = System.nanoTime()
        compose.onAllNodesWithText(effortText(picked), useUnmergedTree = true).onLast().performScrollTo().performClick()
        compose.waitUntil(CHANGE_MS) { echoes.after(started) { it.validationWorkerReasoningEffort == picked } != null }
        println("LIVE perf settings change validator level ${echoes.msAfter(started) { it.validationWorkerReasoningEffort == picked }} ms")
        capture(live, "mission-validator", 9)
        val session = freshClientMissionSettings(id)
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

    /** A fresh orchestrator on the Chat tab with the sheet open on the session's own values. */
    private fun settingsScreen(live: LiveDaemon, scope: CoroutineScope, id: String): Pair<ChatController, MissionControls> {
        val echoes = Echoes(scope, live.connection, id)
        val chat = live.chat(id)
        val controls = MissionControls(LIVE_MACHINE, id, live.connections, scope)
        show { MissionScreen(chat, null, "Live mission settings", { null }, {}, {}, controls) }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready && chat.models.value.any { it.id == LIVE_MODEL } }
        val opened = System.nanoTime()
        openSettings(controls)
        // The defaults show first; the lane waits for the session's own echo.
        compose.waitUntil(CHANGE_MS) { echoes.after(opened) { true } != null }
        compose.waitForIdle()
        return chat to controls
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }

    private fun orchestrator(live: LiveDaemon, title: String, autonomy: String = "off"): String {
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
        cleanups += { archiveAll(live, id) }
        assertEquals(MODE_MISSION, result.settings.interactionMode)
        return id
    }

    private fun setMission(live: LiveDaemon, id: String, settings: MissionSettings) {
        runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, missionSettings = settings)) }
    }

    /** Answers every permission with its first proceed option and every question with no preference, as a hands-off user would. */
    private fun answerEverything(live: LiveDaemon, scope: CoroutineScope) {
        scope.launch {
            live.broker.pending.collect { pending ->
                pending.forEach { request ->
                    when (request) {
                        is PendingRequest.Permission -> {
                            val values = request.request.options.map { it.value }
                            val pick = values.firstOrNull { it == "proceed_once" } ?: values.firstOrNull { it.startsWith("proceed") } ?: values.first()
                            println("LIVE permission ${request.sessionId} ${request.request.toolUses.map { it.toolUse.name }} -> $pick")
                            live.broker.answer(LIVE_MACHINE, request.requestId, PermissionAnswer(pick))
                        }
                        is PendingRequest.Question -> {
                            println("LIVE ask_user ${request.sessionId} ${request.request.questions.map { it.question }}")
                            val answers = request.request.questions.map { AskUserAnswer.Answer(it.index, it.question, NO_PREFERENCE) }
                            live.broker.answer(LIVE_MACHINE, request.requestId, AskUserAnswer(answers))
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
        repeat(LiveDaemon.AUTH_ATTEMPTS) {
            val connection = DaemonConnection(Endpoint.Direct(url), DaemonCredential.ApiKey(apiKey), client, live.broker.handlersFor(LIVE_MACHINE), scope)
            connection.connect()
            val state = runBlocking {
                withTimeoutOrNull(LiveDaemon.CONNECT_TIMEOUT) { connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Offline } }
            }
            if (state is ConnectionState.Ready) return connection
            connection.close()
            Thread.sleep(1_000)
        }
        error("a second connection to $url did not get ready")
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
        raw(live, "daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) }).getValue("mission").jsonObject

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
        raw(live, "daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })["settings"]?.jsonObject?.get("missionSettings")

    /**
     * A second client's view, encoded by hand: load the session, send an empty mission settings
     * update, and return the mission settings its echo carries.
     */
    private fun freshClientMissionSettings(id: String): MissionSettings {
        repeat(RAW_ATTEMPTS - 1) {
            val result = runCatching { echoRead(id) }
            result.getOrNull()?.let { return it }
            if (result.exceptionOrNull()?.message?.startsWith("daemon.authenticate failed") != true) throw result.exceptionOrNull()!!
            Thread.sleep(1_000)
        }
        return echoRead(id)
    }

    private fun echoRead(id: String): MissionSettings = runBlocking {
        val client = OkHttpClient()
        val frames = Channel<JsonObject>(Channel.UNLIMITED)
        val opened = CompletableDeferred<Unit>()
        val socket = client.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.complete(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    frames.trySend(Json.parseToJsonElement(text).jsonObject)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    opened.completeExceptionally(t)
                    frames.close(t)
                }
            },
        )
        try {
            withTimeout(LiveDaemon.CALL_TIMEOUT) {
                opened.await()
                val notes = mutableListOf<JsonObject>()
                suspend fun send(method: String, params: JsonObject): String {
                    val requestId = UUID.randomUUID().toString()
                    val request = buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("factoryApiVersion", FrameCodec.FACTORY_API_VERSION)
                        put("factoryProtocolVersion", FrameCodec.FACTORY_PROTOCOL_VERSION)
                        put("type", "request")
                        put("id", requestId)
                        put("method", method)
                        put("params", params)
                    }
                    check(socket.send(request.toString())) { "$method could not be sent" }
                    while (true) {
                        val frame = frames.receive()
                        if ((frame["id"] as? JsonPrimitive)?.content != requestId) {
                            notes += frame
                            continue
                        }
                        frame["error"]?.takeUnless { it is JsonNull }?.let { error("$method failed: $it") }
                        return requestId
                    }
                }
                send("daemon.authenticate", authenticate())
                send("daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })
                val read = send("daemon.update_session_settings", buildJsonObject { put("sessionId", id); putJsonObject("missionSettings") {} })
                fun echo() = notes.firstNotNullOfOrNull { frame ->
                    val note = (frame["params"] as? JsonObject)?.get("notification") as? JsonObject ?: return@firstNotNullOfOrNull null
                    val matches = note["type"]?.jsonPrimitive?.contentOrNull == "settings_updated" && note["requestId"]?.jsonPrimitive?.contentOrNull == read
                    (note["settings"] as? JsonObject)?.get("missionSettings")?.takeIf { matches && it is JsonObject }
                }
                while (echo() == null) notes += frames.receive()
                LENIENT.decodeFromJsonElement(MissionSettings.serializer(), echo()!!)
            }
        } finally {
            socket.close(1000, null)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun authenticate() = buildJsonObject {
        put("apiKey", apiKey)
        put("connectionId", UUID.randomUUID().toString())
        put("caller", "sdk")
        putJsonObject("metadata") {
            putJsonObject("tracing") {
                put("app", "sdk")
                put("machineType", "local")
                put("daemonTransport", "ws_localhost")
            }
            putJsonObject("sdk") {
                put("language", "typescript")
                put("version", "0.9.1")
            }
        }
    }

    /** [LiveDaemon.raw], retried because an idle daemon's authenticate can fail on its own API call. */
    private fun raw(live: LiveDaemon, method: String, params: JsonObject): JsonObject {
        repeat(RAW_ATTEMPTS - 1) {
            val result = runCatching { live.raw(method, params) }
            result.getOrNull()?.let { return it }
            val failure = result.exceptionOrNull()!!
            if (failure.message?.startsWith("daemon.authenticate failed") != true) throw failure
            Thread.sleep(1_000)
        }
        return live.raw(method, params)
    }

    /** Interrupts the orchestrator, then archives it and every worker it started in the lane folder. */
    private fun archiveAll(live: LiveDaemon, id: String) {
        runBlocking { runCatching { live.connection.call(DaemonMethods.InterruptSession, SessionIdParams(id)) } }
        val listed = runBlocking { live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 100)) }
            .sessions.filter { it.cwd == live.folder.path }.map { it.sessionId }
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
        val LENIENT = Json { ignoreUnknownKeys = true }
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
        const val RAW_ATTEMPTS = 3
        const val PERF_CHANGES = 10
        const val LOAD_MS = 30_000L
        const val CHANGE_MS = 10_000L
        const val PLAN_MS = 180_000L
        const val WORKER_MS = 420_000L
        const val STOP_WAIT_MS = 30_000L
        const val STOP_RULE_MS = 5_000L
    }
}
