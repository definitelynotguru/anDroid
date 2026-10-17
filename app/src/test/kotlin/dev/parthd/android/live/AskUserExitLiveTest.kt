package dev.parthd.android.live

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.missions.MISSION_TAG
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.screens.screenshot
import dev.parthd.android.ui.theme.LightFactoryColors
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.ListOpenedSessionsParams
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.SessionTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Leaving AskUser against a real daemon, run with `scripts/live-lanes.sh run <port> '*AskUserExitLiveTest*'`.
 * Each lane has the droid call AskUser for real, acts on the chat screen, and checks what the daemon
 * stored, so a pass is not vacuous. Lanes 5 and 6 record whether a question from another session
 * reaches the phone at all.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class AskUserExitLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()
    private var back: OnBackPressedDispatcher? = null
    private var screenBacks = 0

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun lane01CancelAsksBeforeLeaving() {
        val live = live()
        val (_, chat) = asked(live, "anDroid live askuser cancel", COLOR_PROMPT)
        live.screenshot(compose, "askuser-cancel", prepare = {
            waitForQuestion(chat, COLOR_QUESTION)
            onNodeWithText("Cancel").performClick()
            waitForIdle()
        }) { screen(chat) }
        val dialog = count(EXIT_TITLE) > 0
        Thread.sleep(QUIET_MS)
        val pending = chat.state.value.pendingQuestions.size
        println("LIVE lane 1 dialog=$dialog pendingAfterCancel=$pending")
        assertTrue("Cancel left AskUser without asking", dialog)
        assertEquals("the question was answered", 1, pending)
    }

    @Test
    fun lane02StayKeepsTheQuestion() {
        val live = live()
        val (id, chat) = asked(live, "anDroid live askuser stay", COLOR_PROMPT)
        live.screenshot(compose, "askuser-stay", prepare = {
            waitForQuestion(chat, COLOR_QUESTION)
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            assertTrue(count(EXIT_TITLE) > 0)
            onNodeWithText(STAY).performClick()
            waitForIdle()
        }) { screen(chat) }
        Thread.sleep(QUIET_MS)
        val waiting = opened(live, id)?.pendingAskUserRequestCount
        val result = askResult(live, id)
        println("LIVE lane 2 dialog=${count(EXIT_TITLE)} question=${count(COLOR_QUESTION)} daemonPendingAsks=$waiting storedResult=$result")
        assertEquals(0, count(EXIT_TITLE))
        assertTrue(count(COLOR_QUESTION) > 0)
        assertEquals(1, chat.state.value.pendingQuestions.size)
        assertEquals("the daemon is not waiting on the question", 1, waiting)
        assertNull("an answer went out", result)
    }

    @Test
    fun lane03AbortCancelsAndEndsTheTurn() {
        val live = live()
        val (id, chat) = asked(live, "anDroid live askuser abort", COLOR_PROMPT)
        live.screenshot(compose, "askuser-abort", prepare = {
            waitForQuestion(chat, COLOR_QUESTION)
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            onNodeWithText(ABORT).performClick()
            waitUntil(TURN_MS) { askResult(live, id) != null && !chat.state.value.working && workerDone(live, id) }
        }) { screen(chat) }
        Thread.sleep(QUIET_MS)
        val result = askResult(live, id)
        val after = messages(live, id).takeLastWhile { !it.toString().contains("tool_result") }
        println("LIVE lane 3 storedResult=$result messagesAfterResult=${after.map { it["role"]?.jsonPrimitive?.contentOrNull }}")
        assertNotNull(result)
        assertTrue("the stored result does not read as cancelled: $result", result!!.contains("cancelled by user"))
        assertEquals(0, chat.state.value.pendingQuestions.size)
        assertTrue("the droid went on after the abort", after.none { it["role"]?.jsonPrimitive?.contentOrNull == "assistant" })
    }

    @Test
    fun lane04AnAnswerGoesOutUnchanged() {
        val live = live()
        val (id, chat) = asked(live, "anDroid live askuser answer", COLOR_PROMPT)
        live.screenshot(compose, "askuser-answer", prepare = {
            waitForQuestion(chat, COLOR_QUESTION)
            onNodeWithText("Red").performClick()
            waitUntil(TURN_MS) { askResult(live, id) != null && !chat.state.value.working }
        }) { screen(chat) }
        settle(live, id)
        val result = askResult(live, id)
        println("LIVE lane 4 storedResult=$result")
        assertEquals(0, count(EXIT_TITLE))
        assertTrue("the stored result lacks the pick: $result", result.orEmpty().contains("Red"))
        assertFalse(result.orEmpty().contains("cancel", ignoreCase = true))
    }

    @Test
    fun lane05ATaskSubagentNeverAsksThePhone() {
        val live = live()
        File(live.folder, ".factory/droids").apply { mkdirs() }.resolve("asker.md").writeText(ASKER_DROID)
        val questions = watchQuestions(live)
        val id = live.newSession("anDroid live askuser subagent").sessionId
        val chat = live.chat(id)
        cleanups += { subagentsOf(live, id).forEach { archive(live, it) } }
        live.screenshot(compose, "askuser-subagent", prepare = {
            ready(chat)
            send(live, id, SUBAGENT_PROMPT)
            waitUntil(TURN_MS) { subagentsOf(live, id).isNotEmpty() }
            settle(live, id)
            waitForIdle()
        }) { screen(chat) }
        val child = subagentsOf(live, id).single()
        val title = runBlocking { live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 50)) }
            .sessions.single { it.sessionId == child }.title
        val calls = toolUses(live, child, "AskUser")
        val results = calls.map { toolResult(live, child, it) }
        println("LIVE lane 5 parent=$id subagent=$child title=$title askUserCalls=${calls.size} results=$results phoneQuestions=${questions.map { it.sessionId }}")
        assertTrue("the subagent never tried AskUser, so the lane shows nothing", calls.isNotEmpty())
        assertTrue("the daemon ran the subagent's AskUser: $results", results.all { it.orEmpty().contains("not available") })
        assertEquals("a question reached the phone", emptyList<String>(), questions.map { it.sessionId })
    }

    @Test
    fun lane06AMissionWorkerQuestion() {
        val live = live()
        git(live.folder, "init", "-q")
        File(live.folder, "README.md").writeText("# lane\n")
        git(live.folder, "add", "README.md")
        git(live.folder, "-c", "user.name=lane", "-c", "user.email=lane@example.com", "commit", "-q", "-m", "Start the lane repository")
        val questions = watchQuestions(live)
        val id = orchestrator(live)
        answerOrchestrator(live, id)
        val chat = live.chat(id)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        send(live, id, MISSION_GOAL)
        compose.waitUntil(PLAN_MS + WORKER_MS) {
            chat.state.value.mission?.progressLog.orEmpty().any { it is MissionProgressEntry.WorkerStarted }
        }
        val workerId = chat.state.value.mission!!.progressLog.filterIsInstance<MissionProgressEntry.WorkerStarted>().first().workerSessionId
        val worker = live.chat(workerId)
        var asked: AskUserRequest? = null
        live.screenshot(compose, "askuser-worker", prepare = {
            waitUntil(ASK_MS) {
                asked = questions.firstOrNull { it.sessionId == workerId }
                asked != null || workerDone(live, workerId)
            }
            asked?.questions?.firstOrNull()?.let { waitForText(it.question) }
            waitForIdle()
        }) { screen(worker) }
        val calls = toolUses(live, workerId, "AskUser")
        println(
            "LIVE lane 6 orchestrator=$id worker=$workerId askUserCalls=${calls.size} results=${calls.map { toolResult(live, workerId, it) }} " +
                "phoneQuestions=${questions.map { it.sessionId }} shownInWorkerChat=${asked?.questions?.map { count(it.question) }} " +
                "inOrchestratorChat=${chat.state.value.pendingQuestions.size}",
        )
        if (asked != null) {
            assertTrue("the worker's question does not show in its chat", count(asked!!.questions.first().question) > 0)
            assertEquals("the worker's question shows in the orchestrator's chat", 0, chat.state.value.pendingQuestions.size)
        } else {
            assertTrue("the worker never tried AskUser, so the lane shows nothing", calls.isNotEmpty())
            assertTrue("the worker ran AskUser but no question reached the phone", calls.map { toolResult(live, workerId, it) }.all { it == null || it.contains("not available") })
        }
    }

    @Test
    fun lane07GoingOfflineClosesTheDialog() {
        val live = live()
        val id = live.newSession("anDroid live askuser offline").sessionId
        val phone = MutableStateFlow<Map<String, DaemonConnection>>(live.connections.value)
        val scope = scope()
        val chat = ChatController(LIVE_MACHINE, id, phone, live.credentials, live.broker, scope)
        var opened = false
        live.screenshot(compose, "askuser-offline", prepare = {
            ready(chat)
            send(live, id, COLOR_PROMPT)
            waitForQuestion(chat, COLOR_QUESTION)
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            opened = count(EXIT_TITLE) > 0
            // readyConnections drops a machine whose socket leaves Ready; the socket here stays up so the question stays pending.
            phone.value = emptyMap()
            waitUntil(LOAD_MS) { chat.status.value != ChatStatus.Ready }
            waitForIdle()
        }) { screen(chat) }
        val closed = count(EXIT_TITLE) == 0
        val note = count(OFFLINE_NOTE)
        phone.value = live.connections.value
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        compose.waitForIdle()
        println("LIVE lane 7 openedBefore=$opened closedOffline=$closed offlineNote=$note dialogAfterReconnect=${count(EXIT_TITLE)} pending=${chat.state.value.pendingQuestions.size}")
        assertTrue(opened)
        assertTrue("the dialog stayed open offline", closed)
        assertTrue("the offline note does not show", note > 0)
        assertEquals("the dialog came back after the reconnect", 0, count(EXIT_TITLE))
        assertNull("an answer went out", askResult(live, id))
    }

    @Test
    fun lane08BackClosesOnlyTheDialog() {
        val live = live()
        val (id, chat) = asked(live, "anDroid live askuser back", COLOR_PROMPT)
        var opened = false
        live.screenshot(compose, "askuser-back", prepare = {
            waitForQuestion(chat, COLOR_QUESTION)
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            opened = count(EXIT_TITLE) > 0
            runOnUiThread { back!!.onBackPressed() }
            waitForIdle()
        }) { screen(chat) }
        Thread.sleep(QUIET_MS)
        println("LIVE lane 8 openedBefore=$opened dialog=${count(EXIT_TITLE)} question=${count(COLOR_QUESTION)} screenBacks=$screenBacks storedResult=${askResult(live, id)}")
        assertTrue(opened)
        assertEquals(0, count(EXIT_TITLE))
        assertTrue(count(COLOR_QUESTION) > 0)
        assertEquals("Back also left the chat", 0, screenBacks)
        assertNull("an answer went out", askResult(live, id))
    }

    @Test
    fun lane09MultiSelectPicksSurviveTheDialog() {
        val live = live()
        val (id, chat) = asked(live, "anDroid live askuser multi", MULTI_PROMPT)
        live.screenshot(compose, "askuser-multi", prepare = {
            waitForQuestion(chat, MULTI_QUESTION)
            onNodeWithText("Kotlin").performClick()
            onNodeWithText("Go").performClick()
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            onNodeWithText(STAY).performClick()
            waitForIdle()
        }) { screen(chat) }
        val multi = chat.state.value.pendingQuestions.single().questions.single().multiSelect
        compose.onNodeWithText("Submit").performClick()
        compose.waitUntil(TURN_MS) { askResult(live, id) != null }
        settle(live, id)
        val result = askResult(live, id)
        println("LIVE lane 9 multiSelect=$multi storedResult=$result")
        assertTrue("the droid asked a single-select question", multi)
        assertTrue("the picks did not survive: $result", result.orEmpty().contains("Kotlin") && result.orEmpty().contains("Go"))
        assertFalse(result.orEmpty().contains("Rust"))
    }

    @Test
    fun lane10TheDialogReadsInTheLightTheme() {
        val live = live()
        val (_, chat) = asked(live, "anDroid live askuser light", COLOR_PROMPT)
        compose.screenshot("askuser-light", dark = false, dir = live.shots, prepare = {
            waitForQuestion(chat, COLOR_QUESTION)
            onNodeWithText("Cancel").performClick()
            waitForIdle()
        }) { screen(chat) }
        println("LIVE screenshot ${File(live.shots, "askuser-light.png").absolutePath}")
        val colors = LightFactoryColors
        val title = contrast(colors.textPrimary, colors.surfaceRaised)
        val body = contrast(colors.textSecondary, colors.surfaceRaised)
        println("LIVE lane 10 contrast title=%.1f body=%.1f".format(title, body))
        listOf(EXIT_TITLE, EXIT_BODY, STAY, ABORT).forEach { compose.onNodeWithText(it).assertExists() }
        assertTrue(title >= 4.5 && body >= 4.5)
    }

    private val apiKey: String get() = System.getenv("FACTORY_API_KEY")

    @Composable
    private fun screen(chat: ChatController) {
        back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
        ChatScreen(chat, "Live AskUser", onBack = { screenBacks++ })
    }

    /** A new session whose droid was asked to call AskUser, with the app's controller for it. */
    private fun asked(live: LiveDaemon, title: String, prompt: String): Pair<String, ChatController> {
        val id = live.newSession(title).sessionId
        val chat = live.chat(id)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        send(live, id, prompt)
        return id to chat
    }

    private fun send(live: LiveDaemon, id: String, text: String) {
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, text)) }
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }

    /** Every question that reaches the phone's broker, from any session. */
    private fun watchQuestions(live: LiveDaemon): List<AskUserRequest> {
        val seen = CopyOnWriteArrayList<AskUserRequest>()
        scope().launch {
            live.broker.pending.collect { pending ->
                pending.filterIsInstance<PendingRequest.Question>().forEach { if (seen.none { s -> s.requestId == it.requestId }) seen += it.request }
            }
        }
        return seen
    }

    /** Approves every permission and answers the orchestrator's own questions, as a hands-off user would; a worker's question waits. */
    private fun answerOrchestrator(live: LiveDaemon, orchestratorId: String) {
        scope().launch {
            live.broker.pending.collect { pending ->
                pending.forEach { request ->
                    when (request) {
                        is PendingRequest.Permission -> {
                            val values = request.request.options.map { it.value }
                            val pick = values.firstOrNull { it == "proceed_once" } ?: values.firstOrNull { it.startsWith("proceed") } ?: values.first()
                            println("LIVE permission ${request.sessionId} ${request.request.toolUses.map { it.toolUse.name }} -> $pick")
                            live.broker.answer(LIVE_MACHINE, request.requestId, PermissionAnswer(pick))
                        }
                        is PendingRequest.Question -> if (request.sessionId == orchestratorId) {
                            println("LIVE orchestrator ask_user ${request.request.questions.map { it.question }}")
                            val answers = request.request.questions.map { AskUserAnswer.Answer(it.index, it.question, NO_PREFERENCE) }
                            live.broker.answer(LIVE_MACHINE, request.requestId, AskUserAnswer(answers))
                        }
                    }
                }
            }
        }
    }

    private fun orchestrator(live: LiveDaemon): String {
        val id = UUID.randomUUID().toString()
        val result = runBlocking {
            live.connection.call(
                DaemonMethods.InitializeSession,
                InitializeSessionParams(
                    cwd = live.folder.path,
                    token = apiKey,
                    sessionId = id,
                    autonomyLevel = "high",
                    interactionMode = MODE_MISSION,
                    modelId = LIVE_MODEL,
                    reasoningEffort = "off",
                    title = "anDroid live askuser worker",
                    tags = listOf(SessionTag(MISSION_TAG, mapOf("role" to ROLE_ORCHESTRATOR, "missionId" to id))),
                    decompSessionType = ROLE_ORCHESTRATOR,
                    missionSettings = MissionSettings(
                        workerModel = LIVE_MODEL,
                        workerReasoningEffort = "off",
                        validationWorkerModel = LIVE_MODEL,
                        validationWorkerReasoningEffort = "off",
                        skipScrutiny = true,
                        skipUserTesting = true,
                    ),
                ),
            )
        }
        cleanups += {
            val sessions = sessionsIn(live)
            sessions.forEach { runCatching { runBlocking { live.connection.call(DaemonMethods.InterruptSession, SessionIdParams(it)) } } }
            sessions.forEach { archive(live, it) }
        }
        assertEquals(MODE_MISSION, result.settings.interactionMode)
        return id
    }

    private fun workerDone(live: LiveDaemon, workerId: String) = opened(live, workerId)?.workingState.let { it == null || it == IDLE }

    private fun opened(live: LiveDaemon, id: String) =
        runBlocking { live.connection.call(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams()) }.sessions.firstOrNull { it.sessionId == id }

    private fun sessionsIn(live: LiveDaemon) = runBlocking {
        live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 50)).sessions
    }.filter { it.cwd == live.folder.path }.map { it.sessionId }

    private fun subagentsOf(live: LiveDaemon, id: String) = runBlocking {
        live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 50)).sessions
    }.filter { it.callingSessionId == id }.map { it.sessionId }

    private fun archive(live: LiveDaemon, id: String) {
        runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true)) }
    }

    private fun messages(live: LiveDaemon, id: String): List<JsonObject> =
        raw(live, "daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })
            .getValue("session").jsonObject.getValue("messages").jsonArray.map { it.jsonObject }

    private fun blocks(live: LiveDaemon, id: String) = messages(live, id).flatMap { it["content"]?.jsonArray.orEmpty() }.map { it.jsonObject }

    private fun toolUses(live: LiveDaemon, id: String, tool: String) = blocks(live, id)
        .filter { it.text("type") == "tool_use" && it.text("name") == tool }
        .mapNotNull { it.text("id") }

    /** The stored result of tool call [toolUseId] as text, or null while there is none. */
    private fun toolResult(live: LiveDaemon, id: String, toolUseId: String): String? = blocks(live, id)
        .firstOrNull { it.text("type") == "tool_result" && it.text("toolUseId") == toolUseId }
        ?.let { block -> block.text("content") ?: block["content"]?.toString() }
        ?.takeUnless { it == PENDING_RESULT }

    /** The stored result of the session's AskUser call, or null while it waits. */
    private fun askResult(live: LiveDaemon, id: String): String? = toolUses(live, id, "AskUser").firstOrNull()?.let { toolResult(live, id, it) }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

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

    /** Waits until the last stored message is the droid's and the session is idle; returns that state. */
    private fun settle(live: LiveDaemon, id: String): String {
        val deadline = System.nanoTime() + TURN_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            val load = raw(live, "daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })
            val state = load["workingState"]?.jsonPrimitive?.contentOrNull ?: IDLE
            val running = load["isAgentLoopInProgress"]?.jsonPrimitive?.booleanOrNull == true
            val last = load.getValue("session").jsonObject.getValue("messages").jsonArray.lastOrNull()?.jsonObject
            if (last?.text("role") == "assistant" && !running && state == IDLE) return state
            Thread.sleep(1_000)
        }
        error("Session $id did not settle within $TURN_MS ms")
    }

    private fun ComposeContentTestRule.ready(chat: ChatController) = waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }

    private fun ComposeContentTestRule.waitForQuestion(chat: ChatController, question: String) {
        waitUntil(TURN_MS) { chat.state.value.pendingQuestions.isNotEmpty() }
        val asked = chat.state.value.pendingQuestions.single().questions.map { it.question }
        println("LIVE asked $asked")
        assertTrue("the droid asked $asked", asked.any { it.contains(question) })
        waitForText(question)
    }

    private fun ComposeContentTestRule.waitForText(text: String) = waitUntil(LOAD_MS) { count(text) > 0 }

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun contrast(a: Color, b: Color): Double {
        val (light, dark) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (light + 0.05) / (dark + 0.05)
    }

    private fun git(folder: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(folder).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    private companion object {
        const val EXIT_TITLE = "Exit AskUser?"
        const val EXIT_BODY = "What would you like to do?"
        const val STAY = "Cancel (Stay)"
        const val ABORT = "Abort Message"
        const val OFFLINE_NOTE = "Offline. Reconnect to answer."
        const val COLOR_QUESTION = "Which color should the lane use?"
        const val MULTI_QUESTION = "Which languages should the lane use?"
        const val COLOR_PROMPT = "This is an automated test of a phone app. Call the AskUser tool exactly once with one question: " +
            "topic Color, question \"Which color should the lane use?\", options Red and Blue. Do not use any other tool. " +
            "After you get the answer, or if the question is cancelled, reply with only the word done."
        const val MULTI_PROMPT = "This is an automated test of a phone app. Call the AskUser tool exactly once with one multi-select question " +
            "that allows several answers: topic Languages, question \"Which languages should the lane use?\", options Kotlin, Rust, and Go. " +
            "Do not use any other tool. After you get the answer, reply with only the word done."
        const val SUBAGENT_PROMPT = "This is an automated test of a phone app. Use the Task tool exactly once to start a subagent with subagent_type asker. " +
            "Give the subagent this task: 'Call the AskUser tool exactly once with one question. Topic Color. Question: Which color should the lane use? " +
            "Options Red and Blue. Then reply with the answer and stop.' Do not call AskUser yourself. After the subagent returns, reply with only the word done."
        const val ASKER_DROID = "---\nname: asker\ndescription: Asks the user one question with the AskUser tool.\nmodel: inherit\ntools: [\"AskUser\"]\n---\n" +
            "Ask the user exactly the question you are given with the AskUser tool, then reply with the answer.\n"
        val MISSION_GOAL = listOf(
            "This is an automated test of AskUser in mission workers. Do not ask me any questions. Propose the mission right away.",
            "The mission has exactly one milestone named m1 with exactly one feature and no validation features.",
            "Feature 1, id ask-color: the worker must call the AskUser tool exactly once with the question \"Which color should the lane use?\" and the options Red and Blue, then create color.txt containing the answer.",
            "Keep everything minimal. After the proposal is accepted, start the mission run immediately.",
        ).joinToString(" ")
        const val NO_PREFERENCE = "No preference. Use your best judgment and proceed."
        const val IDLE = "idle"
        const val PENDING_RESULT = "__TOOL_RESULT_PENDING__"
        const val RAW_ATTEMPTS = 3
        const val QUIET_MS = 3_000L
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
        const val ASK_MS = 240_000L
        const val PLAN_MS = 240_000L
        const val WORKER_MS = 420_000L
    }
}
