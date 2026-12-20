package dev.parthd.android.live

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.MachineId
import dev.parthd.android.RequestKey
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.showPanel
import dev.parthd.android.missions.MISSION_TAG
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.missions.MissionControls
import dev.parthd.android.missions.MissionScreen
import dev.parthd.android.missions.MissionsRepository
import dev.parthd.android.missions.MissionsScreen
import dev.parthd.android.missions.MissionsState
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.ConnectionTrace
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.FrameDirection
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.SessionTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Changes tab's diff fetches and the mission header's active time against a real daemon, run
 * with `scripts/live-lanes.sh run <port> '*BackgroundDiffsLiveTest*'`. Diff calls are counted from
 * the frames the app's own connection sends. Lanes 6 to 10 share one mission that plans and runs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class BackgroundDiffsLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()
    private var dark by mutableStateOf(true)
    private var note by mutableStateOf("")

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun lanes1And2ABackgroundedChangesTabSendsNoFullDiffAndComingBackLoadsOne() {
        val (chat, diffs) = changesSession()
        openChanges(chat, diffs)

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        val before = diffs.snapshot()
        repeat(TURNS) { turn(chat, diffs) }
        val background = diffs.snapshot() - before
        println("LIVE lane 1 background turns=$TURNS full=${background.full} statsOnly=${background.stats}")
        note = "In the background: $TURNS turns, ${background.full} full diffs, ${background.stats} stats only"
        capture("changes-background", 1)
        assertEquals("full diffs while in the background", 0, background.full)
        // The daemon sometimes runs an extra agent run with no user message after a turn, and that settle refreshes too.
        assertTrue("stats-only diffs while in the background: $background", background.stats in TURNS..background.settles)

        val back = diffs.snapshot()
        val started = System.nanoTime()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitDiffs(diffs) { (it - back).full >= 1 }
        println("LIVE perf return full diff after ${(System.nanoTime() - started) / 1_000_000} ms")
        compose.waitUntil(LOAD_MS) { chat.changes.state.value.let { !it.loading && it.scopes.isNotEmpty() } }
        quiet()
        val returned = diffs.snapshot() - back
        println("LIVE lane 2 return full=${returned.full} statsOnly=${returned.stats}")
        note = "Back in front: ${returned.full} full diff, ${returned.stats} stats only"
        capture("changes-return", 2)
        assertEquals(1, returned.full)
        assertEquals(0, returned.stats)
        assertTrue("the hunks did not load", count(EDITED_LINE) > 0)
    }

    @Test
    fun lane3TheChatTabInFrontOnlyFetchesStats() {
        val (chat, diffs) = changesSession()
        show { ChatScreen(chat, "Live changes", onBack = {}) }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        awaitDiffs(diffs) { it.stats >= 1 }
        val before = diffs.snapshot()
        repeat(2) { turn(chat, diffs) }
        val turns = diffs.snapshot() - before
        println("LIVE lane 3 chat tab turns=2 full=${turns.full} statsOnly=${turns.stats} all=${diffs.snapshot()}")
        note = "Chat tab in front: 2 turns, ${turns.full} full diffs, ${turns.stats} stats only"
        capture("changes-chat", 3)
        assertEquals(0, diffs.snapshot().full)
        assertEquals(2, turns.stats)
    }

    @Test
    fun lane4TheChangesTabInFrontLoadsOneFullDiffPerTurn() {
        val (chat, diffs) = changesSession()
        openChanges(chat, diffs)
        val before = diffs.snapshot()
        repeat(TURNS) { turn(chat, diffs) }
        val turns = diffs.snapshot() - before
        println("LIVE lane 4 front turns=$TURNS full=${turns.full} statsOnly=${turns.stats}")
        note = "Changes in front: $TURNS turns, ${turns.full} full diffs, ${turns.stats} stats only"
        capture("changes-front", 4)
        assertEquals(TURNS, turns.full)
        assertEquals(0, turns.stats)
    }

    @Test
    fun lane5RotatingOnChangesSendsNoExtraFullDiff() {
        val (chat, diffs) = changesSession()
        // The same lambda on both activities, so the saved tab restores under the same keys, as one MainActivity.setContent does.
        val content: @Composable () -> Unit = { framed { ChatScreen(chat, "Live changes", onBack = {}) } }
        openChanges(chat, diffs, content)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recreated = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (savedInstanceState != null) (activity as ComponentActivity).setContent(content = content)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(recreated)
        cleanups += { app.unregisterActivityLifecycleCallbacks(recreated) }

        val before = diffs.snapshot()
        RuntimeEnvironment.setQualifiers("+land")
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        quiet()
        val rotated = diffs.snapshot() - before
        val orientation = compose.activity.resources.configuration.orientation
        println("LIVE lane 5 rotation orientation=$orientation full=${rotated.full} statsOnly=${rotated.stats}")
        note = "Rotated: ${rotated.full} full diffs, ${rotated.stats} stats only"
        capture("changes-rotate", 5)
        assertTrue("the Changes tab did not come back", count("Uncommitted") > 0)
        assertEquals(0, rotated.full)
        assertEquals(0, rotated.stats)

        turn(chat, diffs)
        val after = diffs.snapshot() - before
        println("LIVE lane 5 turn after rotation full=${after.full} statsOnly=${after.stats}")
        assertEquals("Changes stays shown after the rotation", 1, after.full)
    }

    @Test
    fun lanes6To10TheMissionHeaderShowsOnlyAKnownActiveTime() {
        val live = live()
        val scope = scope()
        answerEverything(live, scope)
        val verdicts = linkedMapOf<Int, String>()
        fun lane(number: Int, block: () -> Unit) {
            val failure = runCatching(block).exceptionOrNull()
            verdicts[number] = failure?.let { "fail: ${it.message}" } ?: "pass"
            println("LIVE lane $number ${verdicts[number]}")
            failure?.printStackTrace()
        }

        val idle = orchestrator(live, "anDroid live no runs")
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(idle, "Recorded without a turn, so this mission never runs.", skipAgentLoop = true)) }
        val idleChat = live.chat(idle)
        val idleControls = MissionControls(LIVE_MACHINE_ID, idle, live.connections, scope)
        var screen by mutableStateOf<@Composable () -> Unit>({ MissionScreen(idleChat, null, "Live mission", { null }, {}, {}, idleControls) })
        show { screen() }
        compose.waitUntil(LOAD_MS) { idleChat.status.value == ChatStatus.Ready && idleChat.state.value.settings != null }
        lane(6) {
            compose.waitForIdle()
            println("LIVE lane 6 mission=${idleChat.state.value.mission?.state} log=${idleChat.state.value.mission?.progressLog?.size}")
            capture("mission-time-none", 6)
            assertEquals(0, count("Active time"))
            assertEquals(0, count("—"))
        }

        val running = orchestrator(live, "anDroid live active time", autonomy = "high")
        val runningChat = live.chat(running)
        val runningControls = MissionControls(LIVE_MACHINE_ID, running, live.connections, scope)
        screen = { MissionScreen(runningChat, null, "Live mission", { null }, {}, {}, runningControls) }
        compose.waitUntil(LOAD_MS) { runningChat.status.value == ChatStatus.Ready }
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(running, GOAL)) }
        compose.waitUntil(PLAN_MS) { runningChat.state.value.mission?.progressLog.orEmpty().any { it is MissionProgressEntry.MissionRunStarted } }
        lane(7) {
            compose.waitForIdle()
            val first = activeSeconds()
            Thread.sleep(3_000)
            compose.mainClock.advanceTimeBy(TICK_MS)
            compose.waitForIdle()
            val second = activeSeconds()
            println("LIVE lane 7 state=${runningChat.state.value.mission?.state} first=${first}s second=${second}s")
            capture("mission-time-running", 7)
            assertTrue("the running time did not count up: $first then $second", first != null && second != null && second > first)
        }

        lane(8) {
            compose.onNodeWithText("Pause").performClick()
            compose.waitUntil(STATE_MS) {
                val mission = runningChat.state.value.mission
                mission?.state == MissionState.Paused && mission.progressLog.any { it is MissionProgressEntry.MissionPaused }
            }
            compose.waitForIdle()
            val first = activeSeconds()
            Thread.sleep(3_000)
            compose.mainClock.advanceTimeBy(TICK_MS)
            compose.waitForIdle()
            val second = activeSeconds()
            println("LIVE lane 8 state=${runningChat.state.value.mission?.state} first=${first}s second=${second}s")
            capture("mission-time-paused", 8)
            assertTrue("no logged time shows", first != null)
            assertEquals("a paused mission's time moved", first, second)
        }

        lane(9) {
            val repository = MissionsRepository(singleThread(), live.connections, flowOf(mapOf(LIVE_MACHINE_ID to "Live")))
            val hide = repository.show()
            cleanups += hide
            compose.waitUntil(STATE_MS) {
                val rows = (repository.state.value as? MissionsState.Loaded)?.missions.orEmpty()
                rows.any { it.sessionId == running } && rows.any { it.sessionId == idle }
            }
            screen = { MissionsScreen(repository.state.collectAsState().value, {}, {}, {}, canStart = true) }
            compose.waitForIdle()
            val rows = (repository.state.value as MissionsState.Loaded).missions
            println("LIVE lane 9 rows=${rows.size} ours=${rows.filter { it.sessionId in setOf(idle, running) }.map { "${it.title} ${it.state} elapsedMs=${it.elapsedMs}" }}")
            capture("mission-time-list", 9)
            assertEquals(0, count("—"))
        }

        lane(10) {
            dark = false
            screen = { MissionScreen(idleChat, null, "Live mission", { null }, {}, {}, idleControls) }
            compose.waitForIdle()
            capture("mission-time-light", 10)
            assertEquals(0, count("Active time"))
            assertTrue("the header lost its feature count", count("feature") > 0)
            assertTrue("the header lost its label", count("MISSION") + count("Mission") > 0)
        }

        println("LIVE verdicts $verdicts")
        assertTrue("$verdicts", verdicts.values.all { it == "pass" })
    }

    /** A session on [LIVE_MODEL] in a repository with one uncommitted edit, on a connection whose diff calls are counted. */
    private fun changesSession(): Pair<ChatController, Diffs> {
        val live = live()
        git(live.folder, "init", "-q")
        File(live.folder, "README.md").writeText("# lane\n")
        git(live.folder, "add", "README.md")
        git(live.folder, "-c", "user.name=lane", "-c", "user.email=lane@example.com", "commit", "-q", "-m", "Start the lane repository")
        File(live.folder, "README.md").appendText("$EDITED_LINE\n")
        val id = live.newSession("anDroid live background diffs").sessionId
        val diffs = Diffs()
        val scope = scope()
        val connection = traced(live, scope, diffs)
        val chat = ChatController(LIVE_MACHINE, id, MutableStateFlow(mapOf(LIVE_MACHINE_ID to checkNotNull(connection.readyStretch.value))), live.credentials, live.broker, scope)
        cleanups += { chat.close() }
        return chat to diffs
    }

    private fun openChanges(chat: ChatController, diffs: Diffs, content: @Composable () -> Unit = { framed { ChatScreen(chat, "Live changes", onBack = {}) } }) {
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent(content)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        awaitDiffs(diffs) { it.stats >= 1 }
        compose.showPanel("Changes")
        awaitDiffs(diffs) { it.full >= 1 }
        compose.waitUntil(LOAD_MS) { chat.changes.state.value.let { !it.loading && it.scopes.isNotEmpty() } }
        quiet()
    }

    /** One real turn through the app's own send, done once it settles and its diff refresh went out. */
    private fun turn(chat: ChatController, diffs: Diffs) {
        val before = diffs.snapshot()
        val replies = replies(chat)
        assertTrue("the send was refused", chat.send("Reply with only the word ok. Do not use tools."))
        // A short turn can start and settle between two polls, so the wait reads the reply instead of the working flag.
        compose.waitUntil(TURN_MS) { !chat.state.value.working && replies(chat) > replies }
        awaitDiffs(diffs) { (it - before).total >= 1 }
        quiet()
    }

    private fun replies(chat: ChatController) = chat.state.value.items.count { it is TranscriptItem.AssistantText }

    private fun awaitDiffs(diffs: Diffs, done: (Diffs.Count) -> Boolean) {
        compose.waitForIdle()
        val deadline = System.nanoTime() + LOAD_MS * 1_000_000
        while (!done(diffs.snapshot())) {
            check(System.nanoTime() < deadline) { "diff calls stayed at ${diffs.snapshot()}" }
            Thread.sleep(50)
        }
    }

    /** Lets any refresh the last step set off reach the daemon before counting. */
    private fun quiet() {
        compose.waitForIdle()
        Thread.sleep(QUIET_MS)
        compose.waitForIdle()
    }

    private fun traced(live: LiveDaemon, scope: CoroutineScope, diffs: Diffs): DaemonConnection {
        val client = OkHttpClient()
        cleanups += {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        val connection = DaemonConnection(
            Endpoint.Direct(url),
            DaemonCredential.ApiKey(apiKey),
            client,
            live.broker.handlersFor(LIVE_MACHINE_ID),
            scope,
            trace = { trace ->
                if (trace is ConnectionTrace.Frame) {
                    if (trace.direction == FrameDirection.Up) diffs.sent(trace.text) else diffs.received(trace.text)
                }
            },
        )
        cleanups += { connection.close() }
        connection.connect()
        val state = runBlocking {
            withTimeoutOrNull(LiveDaemon.CONNECT_TIMEOUT) { connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Offline } }
        }
        check(state is ConnectionState.Ready) { "the counted connection to $url did not get ready: $state" }
        return connection
    }

    /** Full and stats-only `daemon.get_git_diff` requests as the app sent them, and the turns the daemon settled. */
    private class Diffs {
        data class Count(val full: Int, val stats: Int, val settles: Int) {
            val total get() = full + stats

            operator fun minus(other: Count) = Count(full - other.full, stats - other.stats, settles - other.settles)
        }

        private val full = AtomicInteger()
        private val stats = AtomicInteger()
        private val settles = AtomicInteger()
        @Volatile private var working = false

        fun received(frame: String) {
            if (!frame.contains("\"droid_working_state_changed\"")) return
            val state = NEW_STATE.find(frame)?.groupValues?.get(1) ?: return
            if (state != "idle") {
                working = true
            } else if (working) {
                working = false
                settles.incrementAndGet()
            }
        }

        fun sent(frame: String) {
            if (!frame.contains("\"daemon.get_git_diff\"")) return
            val params = FrameCodec.json.parseToJsonElement(frame).jsonObject["params"]?.jsonObject
            if (params?.get("statsOnly")?.jsonPrimitive?.boolean == true) stats.incrementAndGet() else full.incrementAndGet()
        }

        fun snapshot() = Count(full.get(), stats.get(), settles.get())

        private companion object {
            val NEW_STATE = Regex("\"newState\"\\s*:\\s*\"(\\w+)\"")
        }
    }

    private fun show(content: @Composable () -> Unit) {
        // The library's init provider does not run under Robolectric.
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { framed(content) }
        compose.waitForIdle()
    }

    @Composable
    private fun framed(content: @Composable () -> Unit) {
        FactoryTheme(dark = dark) {
            Box(Modifier.width(400.dp).background(FactoryTheme.colors.page)) {
                Column {
                    if (note.isNotEmpty()) BasicText(note, Modifier.padding(8.dp), style = FactoryTheme.type.mono.copy(color = FactoryTheme.colors.accentText))
                    content()
                }
            }
        }
    }

    /** Writes `shots/[name].png` for the lane, and the same image as a video frame. */
    private fun capture(name: String, lane: Int) {
        val live = checkNotNull(opened)
        val file = write(live.shots, "$name.png")
        println("LIVE screenshot ${file.absolutePath}")
        write(File(live.shots.parentFile, "frames"), "lane%02d-%d.png".format(lane, System.nanoTime()))
    }

    private fun write(dir: File, name: String): File {
        compose.waitForIdle()
        val bitmap = if (compose.activityRule.scenario.state.isAtLeast(Lifecycle.State.STARTED)) compose.onRoot().captureToImage().asAndroidBitmap() else drawn()
        dir.mkdirs()
        return File(dir, name).also { file -> file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    /** The test rule finds no screen on a stopped activity, so its window is drawn by hand. */
    private fun drawn(): Bitmap {
        lateinit var bitmap: Bitmap
        compose.activityRule.scenario.onActivity { activity ->
            val view = activity.window.decorView
            bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        return bitmap
    }

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    /** The header's active time in seconds, or null when it shows none. */
    private fun activeSeconds(): Long? {
        val texts = compose.onAllNodes(hasText("Active time: ", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text } }
        val value = texts.firstOrNull { it.startsWith("Active time: ") }?.removePrefix("Active time: ") ?: return null
        val hours = Regex("(\\d+)h").find(value)?.groupValues?.get(1)?.toLong() ?: 0
        val minutes = Regex("(\\d+)m").find(value)?.groupValues?.get(1)?.toLong() ?: 0
        val seconds = Regex("(\\d+)s").find(value)?.groupValues?.get(1)?.toLong() ?: 0
        return hours * 3600 + minutes * 60 + seconds
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun singleThread() = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)).also { scope -> cleanups += { scope.cancel() } }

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
                            val answers = request.request.questions.map { AskUserAnswer.Answer(it.index, it.question, NO_PREFERENCE) }
                            live.broker.answer(RequestKey(LIVE_MACHINE_ID, request.requestId), AskUserAnswer(answers))
                        }
                    }
                }
            }
        }
    }

    /** Interrupts the orchestrator, then archives it and every session it started in the lane folder. */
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

    private fun git(folder: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(folder).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    private val url: String get() = System.getenv("LIVE_DAEMON")
    private val apiKey: String get() = System.getenv("FACTORY_API_KEY")

    private companion object {
        const val TURNS = 3
        const val EDITED_LINE = "Edited by the background diffs lane"
        const val NO_PREFERENCE = "No preference. Use your best judgment and proceed."
        val GOAL = listOf(
            "This is an automated test of the mission header. Do not ask me any questions. Propose the mission right away.",
            "The mission has exactly one milestone named m1 with exactly one feature and no validation features.",
            "Feature 1, id wait-a-while: run the shell command `sleep 900` in the foreground, then create wait.txt containing done.",
            "Keep everything minimal. After the proposal is accepted, start the mission run immediately.",
        ).joinToString(" ")
        const val LOAD_MS = 30_000L
        // The model's upstream stream has stalled for over 3 minutes before answering a one-word turn.
        const val TURN_MS = 300_000L
        const val PLAN_MS = 300_000L
        const val STATE_MS = 60_000L
        const val QUIET_MS = 2_000L
        const val TICK_MS = 31_000L
    }
}
