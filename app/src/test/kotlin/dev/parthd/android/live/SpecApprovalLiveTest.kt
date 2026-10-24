package dev.parthd.android.live

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ListOpenedSessionsParams
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The Approve Spec bar against a real daemon, run with `scripts/live-lanes.sh run <port> '*SpecApprovalLiveTest*'`.
 * Each lane puts a session in spec mode, has the droid call ExitSpecMode for real, answers on the
 * chat screen, and checks what the daemon stored.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class SpecApprovalLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun lane01ASpecTurnEndsInTheApproveSpecBar() {
        val live = live()
        val (_, chat) = specSession(live, "anDroid live spec bar")
        live.screenshot(compose, "spec-bar", prepare = { waitForSpec(chat) }) { ChatScreen(chat, "Live spec", onBack = {}) }
        val request = chat.state.value.pendingPermissions.single()
        val details = specDetails(request)
        println("LIVE lane 1 options=${request.options.map { it.value }} handoff=${details?.supportsClientStartedHandoff} savings=${details?.contextSavingsPercent}")
        assertNotNull("the request is not a spec review", details)
        compose.onNodeWithText(APPROVE).assertExists()
        compose.onNodeWithText(KEEP_ITERATING).assertExists()
        assertEquals("the numbered list shows too", 0, count("Proceed once"))
    }

    @Test
    fun lane02ApprovingInThisChatCarriesOutThePlan() {
        val live = live()
        val (id, chat) = specSession(live, "anDroid live spec this chat")
        live.screenshot(compose, "spec-this-chat", prepare = {
            waitForSpec(chat)
            tap(APPROVE)
            waitForIdle()
            snap(live, "spec-this-chat-sheet")
            tap(CONFIRM)
            waitUntil(TURN_MS) { File(live.folder, "hello.txt").exists() }
        }) { ChatScreen(chat, "Live spec", onBack = {}) }
        settle(live, id)
        val settings = load(live, id).getValue("settings").jsonObject
        val result = exitResult(live, id)
        println("LIVE lane 2 settings=$settings exitSpecResult=$result file=${File(live.folder, "hello.txt").readText().trim()}")
        assertEquals("auto", settings.text("interactionMode"))
        assertEquals(DEFAULT_LEVEL, settings.text("autonomyLevel"))
        assertTrue(File(live.folder, "hello.txt").readText().contains("hello"))
    }

    @Test
    fun lane03KeepIteratingStaysInSpecModeAndTheDroidGoesOn() {
        val live = live()
        val (id, chat) = specSession(live, "anDroid live spec keep iterating")
        live.screenshot(compose, "spec-keep-iterating", prepare = {
            waitForSpec(chat)
            val first = chat.state.value.pendingPermissions.single().requestId
            tap(KEEP_ITERATING)
            // The cancelled ExitSpecMode result ends the turn, with no reply after it.
            waitUntil(TURN_MS) { exitResult(live, id) != null && opened(live, id)?.workingState == IDLE }
            send(live, id, AGAIN_PROMPT)
            waitUntil(TURN_MS) { chat.state.value.pendingPermissions.any { it.requestId != first } }
            waitUntil(LOAD_MS) { count(APPROVE) > 0 }
        }) { ChatScreen(chat, "Live spec", onBack = {}) }
        val settings = load(live, id).getValue("settings").jsonObject
        val result = exitResult(live, id)
        println("LIVE lane 3 settings=$settings firstExitSpecResult=$result requests=${chat.state.value.pendingPermissions.map { it.requestId }}")
        assertTrue("the stored result does not read as kept in spec mode: $result", result.orEmpty().contains("remaining in Spec Mode"))
        assertEquals("spec", settings.text("interactionMode"))
        assertFalse("the plan was carried out", File(live.folder, "hello.txt").exists())
        assertNotNull(specDetails(chat.state.value.pendingPermissions.single()))
        compose.onNodeWithText(APPROVE).assertExists()
    }

    @Test
    fun lane04ANewChatOpensTheDaemonsSessionWithTheSpec() {
        val live = live()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }
        val chats = ChatSessions(scope, live.connections, live.credentials, live.broker)
        val oldId = specSessionId(live, "anDroid live spec new chat")
        val current = mutableStateOf(oldId)
        // The daemon makes the new session, so the lane archives it itself.
        cleanups += { current.value.takeIf { it != oldId }?.let { archive(live, it) } }
        val oldChat = chats.open(LIVE_MACHINE, oldId)
        compose.waitUntil(LOAD_MS) { oldChat.status.value == ChatStatus.Ready }
        send(live, oldId, PLAN_PROMPT)
        var advertised = false
        var starting = false
        live.screenshot(compose, "spec-new-chat", prepare = {
            waitForSpec(oldChat)
            advertised = specDetails(oldChat.state.value.pendingPermissions.single())?.supportsClientStartedHandoff == true
            tap(APPROVE)
            waitForIdle()
            if (!advertised) return@screenshot
            tap(NEW_CHAT)
            waitForIdle()
            snap(live, "spec-new-chat-sheet")
            tap(CONFIRM)
            waitUntil(LOAD_MS) { current.value != oldId || oldChat.startingNewChat.value }
            starting = oldChat.startingNewChat.value || current.value != oldId
            waitUntil(TURN_MS) { current.value != oldId }
            val next = chats.open(LIVE_MACHINE, current.value)
            waitUntil(LOAD_MS) { next.status.value == ChatStatus.Ready }
            waitUntil(TURN_MS) { File(live.folder, "hello.txt").exists() }
        }) { host(chats, current) }
        if (!advertised) {
            println("LIVE lane 4 supportsClientStartedHandoff absent, New chat not offered: continueIn=${count(CONTINUE_IN)} newChat=${count(NEW_CHAT)}")
            assertEquals(0, count(CONTINUE_IN))
            assertEquals(0, count(NEW_CHAT))
            return
        }
        val newId = current.value
        settle(live, newId)
        val firstUser = userTexts(live, newId).first()
        val newSettings = load(live, newId).getValue("settings").jsonObject
        val old = opened(live, oldId)
        println(
            "LIVE lane 4 old=$oldId new=$newId starting=$starting newSettings=$newSettings oldPending=${old?.pendingPermissionRequestCount} " +
                "oldState=${old?.workingState} oldExitSpecResult=${exitResult(live, oldId)} firstUser=${firstUser.take(300)}",
        )
        assertNotEquals(oldId, newId)
        assertTrue("Starting new chat never showed", starting)
        assertTrue("the new session does not start with the spec: $firstUser", firstUser.contains("hello.txt"))
        assertEquals("the new session got the prompt more than once", 1, userTexts(live, newId).count { it == firstUser })
        assertEquals(DEFAULT_LEVEL, newSettings.text("autonomyLevel"))
        assertEquals(0, old?.pendingPermissionRequestCount ?: 0)
        assertTrue(File(live.folder, "hello.txt").readText().contains("hello"))
    }

    @Test
    fun lane05ANewChatStillStartsWhenItsChatWasLeftRightAfterConfirm() {
        val live = live()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }
        val chats = ChatSessions(scope, live.connections, live.credentials, live.broker)
        val oldId = specSessionId(live, "anDroid live spec left chat")
        val newId = CompletableDeferred<String>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            live.connection.events.collect { if (it is SessionEvent.SpecHandoffSessionCreated && it.sessionId == oldId) newId.complete(it.newSessionId) }
        }
        cleanups += { if (newId.isCompleted) archive(live, newId.getCompleted()) }
        val oldChat = chats.open(LIVE_MACHINE, oldId)
        compose.waitUntil(LOAD_MS) { oldChat.status.value == ChatStatus.Ready }
        send(live, oldId, PLAN_PROMPT)
        val shown = mutableStateOf<String?>(oldId)
        var advertised = false
        var leftFirst = false
        var navigated = false
        live.screenshot(compose, "spec-left-chat", prepare = {
            waitForSpec(oldChat)
            advertised = specDetails(oldChat.state.value.pendingPermissions.single())?.supportsClientStartedHandoff == true
            tap(APPROVE)
            waitForIdle()
            if (!advertised) return@screenshot
            tap(NEW_CHAT)
            waitForIdle()
            tap(CONFIRM)
            // Left before the daemon could name the new session, so only the app is left to start it.
            leftFirst = !newId.isCompleted
            shown.value = null
            waitForIdle()
            chats.close(LIVE_MACHINE, oldId)
            waitUntil(TURN_MS) { newId.isCompleted }
            waitUntil(TURN_MS) { File(live.folder, "hello.txt").exists() }
            // The person opens it from the session list later.
            shown.value = newId.getCompleted()
            val next = chats.open(LIVE_MACHINE, newId.getCompleted())
            waitUntil(LOAD_MS) { next.status.value == ChatStatus.Ready }
        }) {
            when (val id = shown.value) {
                null -> {}
                oldId -> ChatScreen(oldChat, "Live spec", onBack = {}, onSpecHandoff = { navigated = true })
                else -> ChatScreen(chats.open(LIVE_MACHINE, id), "Live spec", onBack = {})
            }
        }
        if (!advertised) {
            println("LIVE lane 5 supportsClientStartedHandoff absent, New chat not offered")
            assertEquals(0, count(NEW_CHAT))
            return
        }
        val next = newId.getCompleted()
        settle(live, next)
        val texts = userTexts(live, next)
        println("LIVE lane 5 old=$oldId new=$next leftFirst=$leftFirst navigated=$navigated firstUser=${texts.firstOrNull()?.take(300)}")
        assertTrue("the daemon named the new session before the chat was left", leftFirst)
        assertFalse("the screen opened the new session after its chat was left", navigated)
        assertTrue("the new session does not start with the spec: ${texts.firstOrNull()}", texts.firstOrNull().orEmpty().contains("hello.txt"))
        assertEquals("the new session got the prompt more than once", 1, texts.count { it == texts.first() })
        assertTrue(File(live.folder, "hello.txt").readText().contains("hello"))
    }

    @Composable
    private fun host(chats: ChatSessions, current: MutableState<String>) {
        val id = current.value
        key(id) {
            ChatScreen(chats.open(LIVE_MACHINE, id), "Live spec", onBack = {}, onSpecHandoff = { handoff ->
                chats.close(LIVE_MACHINE, id)
                current.value = handoff.sessionId
            })
        }
    }

    private fun specSessionId(live: LiveDaemon, title: String): String {
        val id = live.newSession(title).sessionId
        runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, interactionMode = "spec", autonomyLevel = "medium")) }
        return id
    }

    /** A new session in spec mode whose droid was asked for a plan, with the app's controller for it. */
    private fun specSession(live: LiveDaemon, title: String): Pair<String, ChatController> {
        val id = specSessionId(live, title)
        val chat = live.chat(id)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        send(live, id, PLAN_PROMPT)
        return id to chat
    }

    private fun specDetails(request: PermissionRequest) =
        request.toolUses.firstOrNull { it.confirmationType == "exit_spec_mode" }?.details

    private fun ComposeContentTestRule.waitForSpec(chat: ChatController) {
        waitUntil(TURN_MS) { chat.state.value.pendingPermissions.isNotEmpty() }
        val request = chat.state.value.pendingPermissions.single()
        println("LIVE spec request tools=${request.toolUses.map { it.toolUse.name to it.confirmationType }} options=${request.options.map { it.value }}")
        waitUntil(LOAD_MS) { count(APPROVE) > 0 }
    }

    private fun tap(text: String) {
        val node = compose.onNodeWithText(text)
        runCatching { node.performScrollTo() }
        node.performClick()
    }

    private fun snap(live: LiveDaemon, name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        live.shots.mkdirs()
        val file = File(live.shots, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("LIVE screenshot ${file.absolutePath}")
    }

    private fun send(live: LiveDaemon, id: String, text: String) {
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, text)) }
    }

    private fun archive(live: LiveDaemon, id: String) {
        runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true)) }
    }

    private fun opened(live: LiveDaemon, id: String) =
        runBlocking { live.connection.call(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams()) }.sessions.firstOrNull { it.sessionId == id }

    /** [LiveDaemon.rawLoadSession], retried because an idle daemon's authenticate can fail on its own API call. */
    private fun load(live: LiveDaemon, id: String): JsonObject {
        repeat(RAW_ATTEMPTS - 1) {
            val result = runCatching { live.rawLoadSession(id) }
            result.getOrNull()?.let { return it }
            val failure = result.exceptionOrNull()!!
            if (failure.message?.startsWith("daemon.authenticate failed") != true) throw failure
            Thread.sleep(1_000)
        }
        return live.rawLoadSession(id)
    }

    private fun messages(live: LiveDaemon, id: String): List<JsonObject> =
        load(live, id).getValue("session").jsonObject.getValue("messages").jsonArray.map { it.jsonObject }

    /** What a person or client typed, without the reminders the daemon adds as user messages. */
    private fun userTexts(live: LiveDaemon, id: String) = messages(live, id)
        .filter { it.text("role") == "user" }
        .flatMap { it["content"]?.jsonArray.orEmpty() }
        .map { it.jsonObject }
        .filter { it.text("type") == "text" }
        .mapNotNull { it.text("text") }
        .filterNot { it.startsWith("<system-reminder>") }

    private fun blocks(live: LiveDaemon, id: String) = messages(live, id).flatMap { it["content"]?.jsonArray.orEmpty() }.map { it.jsonObject }

    /** The stored result of the session's first ExitSpecMode call, or null while it waits. */
    private fun exitResult(live: LiveDaemon, id: String): String? {
        val all = blocks(live, id)
        val use = all.firstOrNull { it.text("type") == "tool_use" && it.text("name") == "ExitSpecMode" }?.text("id") ?: return null
        return all.firstOrNull { it.text("type") == "tool_result" && it.text("toolUseId") == use }
            ?.let { block -> block.text("content") ?: block["content"]?.toString() }
            ?.takeUnless { it == PENDING_RESULT }
    }

    /** Waits until the last stored message is the droid's and the session is idle. */
    private fun settle(live: LiveDaemon, id: String) {
        val deadline = System.nanoTime() + TURN_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            val load = load(live, id)
            val state = load["workingState"]?.jsonPrimitive?.contentOrNull ?: IDLE
            val running = load["isAgentLoopInProgress"]?.jsonPrimitive?.booleanOrNull == true
            val last = load.getValue("session").jsonObject.getValue("messages").jsonArray.lastOrNull()?.jsonObject
            if (last?.text("role") == "assistant" && !running && state == IDLE) return
            Thread.sleep(1_000)
        }
        error("Session $id did not settle within $TURN_MS ms")
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private companion object {
        const val APPROVE = "Approve Spec"
        const val KEEP_ITERATING = "Keep iterating"
        const val CONFIRM = "Confirm"
        const val NEW_CHAT = "New chat"
        const val CONTINUE_IN = "Continue in"

        /** What Confirm picks unless changed, since the lanes run at Medium, as desktop does. */
        const val DEFAULT_LEVEL = "medium"
        const val PLAN_PROMPT = "This is an automated test of a phone app. Plan a change that creates a file named hello.txt " +
            "in the current folder containing only the word hello. Do not read or explore anything. Call ExitSpecMode right away " +
            "with a plan of two short bullet points. Once the plan is approved, create the file with the Create tool and reply with only the word done."
        const val AGAIN_PROMPT = "Call ExitSpecMode again right away with the same two-bullet plan. Do not use any other tool."
        const val IDLE = "idle"
        const val PENDING_RESULT = "__TOOL_RESULT_PENDING__"
        const val RAW_ATTEMPTS = 3
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
    }
}
