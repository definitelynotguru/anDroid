package dev.parthd.android.live

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.Forked
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/** The session menu against a real daemon: `scripts/live-lanes.sh run <port> '*SessionMenuLiveTest*'`. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class SessionMenuLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        try {
            cleanups.asReversed().forEach { it() }
        } finally {
            opened?.close()
        }
    }

    /** The app's wiring: a session list and chats whose renames and archives reach it. */
    private class App(val sessions: SessionsRepository, val chats: ChatSessions)

    private fun app(live: LiveDaemon): App {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)).also { scope -> cleanups += { scope.cancel() } }
        val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scope -> cleanups += { scope.cancel() } }
        val sessions = SessionsRepository(repoScope, live.connections, MutableStateFlow(emptyMap()))
        val chats = ChatSessions(chatScope, live.connections, live.credentials, live.broker, onRenamed = sessions::markRenamed, onArchived = sessions::markArchived)
        return App(sessions, chats)
    }

    /** A session with one message, so the daemon lists it. */
    private fun listedSession(live: LiveDaemon, title: String): String {
        val id = live.newSession(title).sessionId
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, "Kept so the session is listed", skipAgentLoop = true)) }
        return id
    }

    private fun show(chat: ChatController, onArchived: () -> Unit = {}, onOpenSession: (Forked) -> Unit = {}) {
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(400.dp).background(FactoryTheme.colors.page)) {
                    ChatScreen(chat, "Session menu lane", onBack = {}, onOpenSession = onOpenSession, machineName = "cachyos", onArchived = onArchived)
                }
            }
        }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        compose.waitForIdle()
    }

    private fun shot(live: LiveDaemon, name: String) {
        compose.waitForIdle()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        live.shots.mkdirs()
        val file = File(live.shots, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("LIVE screenshot ${file.absolutePath}")
    }

    private fun openMenu() {
        compose.onNodeWithContentDescription("Session menu").performClick()
        compose.waitForIdle()
    }

    private fun pick(item: String) {
        compose.onNodeWithText(item).performClick()
        compose.waitForIdle()
    }

    private fun SessionsRepository.titleOf(id: String): String? =
        (state.value as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }?.firstOrNull { it.id == id }?.title

    private fun SessionsRepository.lists(id: String) = (state.value as? SessionsState.Loaded)?.groups?.any { g -> g.sessions.any { it.id == id } } == true

    private fun daemonSession(live: LiveDaemon, id: String) = live.raw(
        "daemon.list_available_sessions",
        buildJsonObject {
            put("limit", 60)
            put("includeArchived", true)
        },
    ).getValue("sessions").jsonArray.map { it.jsonObject }.firstOrNull { it["sessionId"]?.jsonPrimitive?.content == id }

    @Test
    fun lane01TheMenuListsDesktopsSixItemsOnceTheSessionLoads() {
        val live = live()
        val app = app(live)
        val id = listedSession(live, "anDroid menu lane")
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        show(chat)

        openMenu()
        shot(live, "session-menu-live-menu")
        listOf("Rename", "Fork", "Archive", "Copy Session ID", "Copy Working Directory", "Session details").forEach { compose.onNodeWithText(it).assertExists() }
        assertEquals(0, compose.onAllNodes(hasText("Available once the session loads")).fetchSemanticsNodes().size)
    }

    @Test
    fun lane02RenameReachesTheDaemonAndTheSessionListAtOnce() {
        val live = live()
        val app = app(live)
        val id = listedSession(live, "anDroid rename lane")
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        compose.waitUntil(LOAD_MS) { app.sessions.lists(id) }
        show(chat)

        openMenu()
        pick("Rename")
        val renamed = "anDroid renamed from the menu"
        compose.onNode(hasSetTextAction() and hasText("anDroid rename lane")).performTextReplacement(renamed)
        shot(live, "session-menu-live-rename")
        pick("Save")
        compose.waitUntil(CALL_MS) { chat.state.value.title == renamed }
        val started = System.nanoTime()
        compose.waitUntil(AT_ONCE_MS) { app.sessions.titleOf(id) == renamed }
        println("LIVE rename reached the session list in %.2f s".format((System.nanoTime() - started) / 1e9))
        shot(live, "session-menu-live-renamed")
        assertEquals(renamed, daemonSession(live, id)?.get("title")?.jsonPrimitive?.content)
    }

    @Test
    fun lane03ForkOpensACopyInTheSameFolder() {
        val live = live()
        val app = app(live)
        val id = listedSession(live, "anDroid fork lane")
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        val forks = ConcurrentLinkedQueue<String>()
        cleanups += {
            runBlocking { forks.forEach { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(it, force = true), LiveDaemon.CALL_TIMEOUT) } }
        }
        show(chat, onOpenSession = { forks += it.sessionId })

        openMenu()
        pick("Fork")
        shot(live, "session-menu-live-fork")
        pick("Fork")
        compose.waitUntil(CALL_MS) { forks.isNotEmpty() }
        val fork = forks.single()
        println("LIVE forked $id into $fork")
        assertTrue(fork != id)
        assertEquals(live.folder.path, live.rawLoadSession(fork)["cwd"]?.jsonPrimitive?.content)
        assertEquals("[Fork] anDroid fork lane", daemonSession(live, fork)?.get("title")?.jsonPrimitive?.content)
    }

    @Test
    fun lane04ArchiveClosesTheSessionAndItLeavesTheListForGood() {
        val live = live()
        val app = app(live)
        val eventsOnlyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)).also { scope -> cleanups += { scope.cancel() } }
        val eventsOnly = SessionsRepository(eventsOnlyScope, live.connections, MutableStateFlow(emptyMap()))
        val events = ConcurrentLinkedQueue<SessionEvent.ArchiveStateChanged>()
        val listener = CoroutineScope(Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }
        listener.launch { live.connection.events.filterIsInstance<SessionEvent.ArchiveStateChanged>().collect { events += it } }
        val id = listedSession(live, "anDroid archive lane")
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        compose.waitUntil(LOAD_MS) { app.sessions.lists(id) && eventsOnly.lists(id) }
        var closed = 0
        show(chat, onArchived = {
            closed++
            app.sessions.refresh()
        })

        openMenu()
        pick("Archive")
        shot(live, "session-menu-live-archive-confirm")
        pick("Archive")
        compose.waitUntil(CALL_MS) { closed == 1 }
        compose.waitUntil(AT_ONCE_MS) { !app.sessions.lists(id) && !eventsOnly.lists(id) }
        println("LIVE archive events=${events.map { it.sessionId to it.archivedAt }}")
        assertNotNull(daemonSession(live, id)?.get("archivedAt")?.jsonPrimitive?.content)
        app.sessions.refresh()
        eventsOnly.refresh()
        compose.waitUntil(LOAD_MS) { !app.sessions.refreshing.value && !eventsOnly.refreshing.value }
        assertTrue("archived session came back", !app.sessions.lists(id) && !eventsOnly.lists(id))
        assertTrue(events.any { it.sessionId == id && it.archivedAt != null })
    }

    @Test
    fun lane05ArchiveWhileATurnWaitsIsRefusedAndTheSessionStays() {
        val live = live()
        val app = app(live)
        val id = live.newSession("anDroid busy archive lane").sessionId
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        var closed = 0
        show(chat, onArchived = { closed++ })

        compose.onNode(hasSetTextAction()).performTextInput("Run the shell command `sleep 45` and nothing else.")
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitUntil(TURN_MS) { chat.state.value.working || chat.state.value.pendingPermissions.isNotEmpty() }
        openMenu()
        pick("Archive")
        pick("Archive")
        compose.waitUntil(CALL_MS) { chat.state.value.items.any { it is TranscriptItem.Error } }
        val error = chat.state.value.items.filterIsInstance<TranscriptItem.Error>().last().message
        println("LIVE busy archive refused: $error")
        shot(live, "session-menu-live-archive-refused")
        Thread.sleep(1_000)
        assertEquals(0, closed)
        assertEquals(null, daemonSession(live, id)?.get("archivedAt")?.jsonPrimitive?.content)
    }

    @Test
    fun lane06DetailsShowTheDaemonVersionAndFolder() {
        val live = live()
        val app = app(live)
        val id = listedSession(live, "anDroid details lane")
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        show(chat)

        openMenu()
        pick("Session details")
        compose.waitUntil(LOAD_MS) { chat.daemonVersion.value != null }
        val version = checkNotNull(chat.daemonVersion.value)
        println("LIVE details daemon version=$version folder=${chat.state.value.cwd}")
        shot(live, "session-menu-live-details")
        assertTrue(version, Regex("""\d+\.\d+\.\d+.*""").matches(version))
        listOf(id, "cachyos", live.folder.path, version).forEach { compose.onNodeWithText(it).assertExists() }
    }

    private companion object {
        const val LOAD_MS = 30_000L
        const val CALL_MS = 15_000L
        const val TURN_MS = 60_000L

        // Well under the 15 s opened poll, so the list changed because of the menu, not a poll.
        const val AT_ONCE_MS = 3_000L
    }
}
