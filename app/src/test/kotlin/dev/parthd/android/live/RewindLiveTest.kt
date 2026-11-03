package dev.parthd.android.live

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.Rewind
import dev.parthd.android.chat.Rewound
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.ArchiveSessionResult
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ExecuteRewindParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

/** Rewind against a real daemon: `scripts/live-lanes.sh run <port> '*RewindLiveTest*'`. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class RewindLiveTest {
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

    private class App(val sessions: SessionsRepository, val chats: ChatSessions)

    private fun app(live: LiveDaemon): App {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)).also { scope -> cleanups += { scope.cancel() } }
        val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scope -> cleanups += { scope.cancel() } }
        val sessions = SessionsRepository(repoScope, live.connections, MutableStateFlow(emptyMap()))
        val chats = ChatSessions(chatScope, live.connections, live.credentials, live.broker, onArchived = sessions::markArchived)
        return App(sessions, chats)
    }

    /** Sessions a rewind made, which LiveDaemon did not create and so does not archive. */
    private fun archiveAfterwards(live: LiveDaemon, made: Collection<Rewound>) {
        cleanups += {
            runBlocking { made.forEach { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(it.sessionId, force = true), LiveDaemon.CALL_TIMEOUT) } }
        }
    }

    private fun show(chat: ChatController, onRewound: ((Rewound) -> Unit)?) = show(mutableStateOf(chat), onRewound)

    /** Shows whichever chat [shown] holds, as MainActivity swaps the open session. */
    private fun show(shown: State<ChatController>, onRewound: ((Rewound) -> Unit)?) {
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(400.dp).background(FactoryTheme.colors.page)) {
                    val chat = shown.value
                    key(chat.sessionId) { ChatScreen(chat, "Rewind lane", onBack = {}, onRewound = onRewound) }
                }
            }
        }
        compose.waitUntil(LOAD_MS) { shown.value.status.value == ChatStatus.Ready }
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

    /** Sends [text] through the app and waits for the turn to end with [answers] replies in the transcript. */
    private fun turn(chat: ChatController, text: String, answers: Int) {
        assertTrue(chat.send(text))
        compose.waitUntil(TURN_MS) {
            val state = chat.state.value
            !state.working && state.items.count { it is TranscriptItem.AssistantText } >= answers &&
                state.items.none { it is TranscriptItem.UserMessage && it.pending }
        }
    }

    private fun longPress(text: String) {
        compose.onNodeWithText(text).performTouchInput { longClick() }
        compose.waitForIdle()
    }

    private fun daemonSession(live: LiveDaemon, id: String) = live.raw(
        "daemon.list_available_sessions",
        buildJsonObject {
            put("limit", 60)
            put("includeArchived", true)
        },
    ).getValue("sessions").jsonArray.map { it.jsonObject }.firstOrNull { it["sessionId"]?.jsonPrimitive?.content == id }

    private fun texts(load: JsonObject, role: String) = load.getValue("session").jsonObject.getValue("messages").jsonArray.map { it.jsonObject }
        .filter { it["role"]?.jsonPrimitive?.content == role && it["visibility"]?.jsonPrimitive?.content != "llm_only" }
        .flatMap { message -> message["content"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content } }

    @Test
    fun lane01RewindOpensASessionWithTheEarlierTurnsAndTheMessageInItsComposer() {
        val live = live()
        val app = app(live)
        val id = live.newSession("anDroid rewind lane").sessionId
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        val made = ConcurrentLinkedQueue<Rewound>()
        archiveAfterwards(live, made)
        val shown = mutableStateOf(chat)
        show(shown) { rewound ->
            made += rewound
            cleanups += { app.chats.close(LIVE_MACHINE, rewound.sessionId) }
            app.chats.rewound(LIVE_MACHINE, id, rewound)
            shown.value = app.chats.open(LIVE_MACHINE, rewound.sessionId)
        }
        turn(chat, FIRST, answers = 1)
        turn(chat, SECOND, answers = 2)
        val title = chat.state.value.title
        println("LIVE source $id title=$title items=${chat.state.value.items.map { it::class.simpleName }}")

        longPress(SECOND)
        compose.onNodeWithText(ITEM).assertIsEnabled()
        shot(live, "rewind-live-menu")
        compose.onNodeWithText(ITEM).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Rewind Conversation").assertExists()
        shot(live, "rewind-live-confirm")
        val started = System.nanoTime()
        compose.onNodeWithText("Rewind").performClick()
        compose.waitUntil(CALL_MS) { made.isNotEmpty() }
        println("LIVE rewind answered in %.0f ms".format((System.nanoTime() - started) / 1e6))
        val rewound = made.single()
        assertEquals(SECOND, rewound.text)
        assertTrue(rewound.sessionId != id)

        val load = live.rawLoadSession(rewound.sessionId)
        println("LIVE rewound ${rewound.sessionId} user=${texts(load, "user")} assistant=${texts(load, "assistant")}")
        assertEquals(listOf(FIRST), texts(load, "user"))
        assertEquals(1, texts(load, "assistant").size)
        assertEquals(live.folder.path, load["cwd"]?.jsonPrimitive?.content)
        val listed = checkNotNull(daemonSession(live, rewound.sessionId))
        assertEquals(title ?: "Untitled", listed["title"]?.jsonPrimitive?.content)
        val tag = listed["tags"]?.jsonArray?.map { it.jsonObject }?.single { it["name"]?.jsonPrimitive?.content == "rewind" }
        assertEquals(id, tag?.get("metadata")?.jsonObject?.get("rewoundFromSessionId")?.jsonPrimitive?.content)
        assertNull(listed["archivedAt"]?.jsonPrimitive?.content)
        compose.waitUntil(CALL_MS) { daemonSession(live, id)?.get("archivedAt")?.jsonPrimitive?.content != null }

        val next = shown.value
        assertEquals(rewound.sessionId, next.sessionId)
        compose.waitUntil(LOAD_MS) { next.status.value == ChatStatus.Ready }
        compose.waitUntil(CALL_MS) { compose.onAllNodes(hasSetTextAction() and hasText(SECOND)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(FIRST).assertExists()
        shot(live, "rewind-live-new-session")
        assertEquals(1, next.state.value.items.count { it is TranscriptItem.UserMessage })

        turn(next, "Reply with just the word four.", answers = 2)
        val replies = next.state.value.items.filterIsInstance<TranscriptItem.AssistantText>().map { it.text }
        println("LIVE rewound session replies=$replies")
        shot(live, "rewind-live-new-turn")
    }

    @Test
    fun lane02WhileATurnRunsTheItemSaysToWait() {
        val live = live()
        val app = app(live)
        val id = live.newSession("anDroid rewind busy lane").sessionId
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        val made = ConcurrentLinkedQueue<Rewound>()
        archiveAfterwards(live, made)
        show(chat) { made += it }

        turn(chat, FIRST, answers = 1)
        assertTrue(chat.send("Run the shell command `sleep 45` and nothing else."))
        compose.waitUntil(TURN_MS) { chat.state.value.working }
        longPress(FIRST)
        compose.onNodeWithText("Rewind is only available while Droid is idle.").assertExists()
        compose.onNodeWithText(ITEM).assertIsNotEnabled()
        shot(live, "rewind-live-busy")
        assertTrue(made.isEmpty())
        chat.stop()
    }

    @Test
    fun lane03ARewindTheDaemonRefusesStaysOnTheSourceAndSaysWhy() {
        val live = live()
        val app = app(live)
        val id = live.newSession("anDroid rewind refused lane").sessionId
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        val made = ConcurrentLinkedQueue<Rewound>()
        archiveAfterwards(live, made)
        show(chat) { made += it }
        turn(chat, FIRST, answers = 1)

        assertTrue(chat.rewind(TranscriptItem.UserMessage("not-a-message-${System.nanoTime()}", "Gone")))
        compose.waitUntil(CALL_MS) { chat.rewind.value is Rewind.Failed }
        val failure = chat.rewind.value as Rewind.Failed
        println("LIVE refused rewind: ${failure.message}")
        assertNotNull(failure.message)
        assertTrue(made.isEmpty())
        assertNull(daemonSession(live, id)?.get("archivedAt")?.jsonPrimitive?.content)
    }

    /** What the source's plain `archive_session` answered: the result, or the error the call threw. */
    private fun plainArchive(live: LiveDaemon, id: String): Result<ArchiveSessionResult> =
        runCatching { runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id), LiveDaemon.CALL_TIMEOUT) } }

    private fun describe(result: Result<ArchiveSessionResult>) = result.fold(
        { "result success=${it.success} archivedAt=${it.archivedAt}" },
        { if (it is DaemonError) "error code=${it.code} message=${it.message} data=${it.data}" else "error ${it::class.simpleName}: ${it.message}" },
    )

    private fun rewindRaw(live: LiveDaemon, id: String, message: TranscriptItem.UserMessage, made: MutableCollection<Rewound>): String {
        val created = runBlocking {
            live.connection.call(DaemonMethods.ExecuteRewind, ExecuteRewindParams(id, message.key, forkTitle = "anDroid rewind probe"), LiveDaemon.CALL_TIMEOUT)
        }.newSessionId
        made += Rewound(created, message.text)
        return created
    }

    @Test
    fun lane04APlainArchiveRightAfterARewindArchivesTheIdleSource() {
        val live = live()
        val app = app(live)
        val id = live.newSession("anDroid rewind plain archive lane").sessionId
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        val made = ConcurrentLinkedQueue<Rewound>()
        archiveAfterwards(live, made)
        show(chat) { made += it }
        turn(chat, FIRST, answers = 1)
        turn(chat, SECOND, answers = 2)
        val second = chat.state.value.items.filterIsInstance<TranscriptItem.UserMessage>().single { it.text == SECOND }

        val created = rewindRaw(live, id, second, made)
        val archive = plainArchive(live, id)
        println("LIVE plain archive right after execute_rewind on an idle source: ${describe(archive)}")
        println("LIVE source listed after: ${daemonSession(live, id)?.let { "archivedAt=${it["archivedAt"]}" }} new=$created")
        val archived = archive.getOrThrow()
        assertTrue(archived.success)
        assertEquals(archived.archivedAt, daemonSession(live, id)?.get("archivedAt")?.jsonPrimitive?.content)
    }

    @Test
    fun lane05APlainArchiveIsRefusedWhileTheSourceRunsATurn() {
        val live = live()
        val app = app(live)
        val id = live.newSession("anDroid rewind busy archive lane").sessionId
        val chat = app.chats.open(LIVE_MACHINE, id).also { cleanups += { app.chats.close(LIVE_MACHINE, id) } }
        val made = ConcurrentLinkedQueue<Rewound>()
        archiveAfterwards(live, made)
        show(chat) { made += it }
        turn(chat, FIRST, answers = 1)
        val first = chat.state.value.items.filterIsInstance<TranscriptItem.UserMessage>().single { it.text == FIRST }
        cleanups += { chat.stop() }
        assertTrue(chat.send("Run the shell command `sleep 45` and nothing else."))
        compose.waitUntil(TURN_MS) { chat.state.value.working }
        val opened = live.raw("daemon.list_opened_sessions").getValue("sessions").jsonArray.map { it.jsonObject }
            .firstOrNull { it["sessionId"]?.jsonPrimitive?.content == id }
        println("LIVE source while busy: workingState=${opened?.get("workingState")} app working=${chat.state.value.working}")

        val created = rewindRaw(live, id, first, made)
        val archive = plainArchive(live, id)
        println("LIVE plain archive after execute_rewind on a working source: ${describe(archive)}")
        println("LIVE source listed after: ${daemonSession(live, id)?.let { "archivedAt=${it["archivedAt"]}" }} new=$created app working=${chat.state.value.working}")
        val refusal = archive.exceptionOrNull() as? DaemonError
        assertEquals(-32006, refusal?.code)
        assertEquals("Session is still working", refusal?.message)
        assertNull(daemonSession(live, id)?.get("archivedAt")?.jsonPrimitive?.content)
    }

    private companion object {
        const val ITEM = "Rewind conversation to this message"
        const val FIRST = "Reply with just the word one."
        const val SECOND = "Reply with just the word two."
        const val LOAD_MS = 30_000L
        const val CALL_MS = 15_000L
        const val TURN_MS = 90_000L
    }
}
