package dev.parthd.android.chat

import dev.parthd.android.MachineId

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import dev.parthd.android.OpenSession
import dev.parthd.android.R
import dev.parthd.android.onSameMachine
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SessionMenuTest {
    @get:Rule val compose = createComposeRule()

    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        repoScope.cancel()
        chatScope.cancel()
        daemons.close()
    }

    private fun ready(daemon: ScriptedDaemon): ChatController = runBlocking {
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, chatScope)
        chat.status.await { it == ChatStatus.Ready }
        chat
    }

    @Test
    fun archiveAsksTheDaemonWithoutForceAndThenClosesTheSession() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}"""))
        val chat = ready(daemon)

        chat.archive()
        withTimeout(5_000) { chat.archived.first() }
        val params = daemon.calls.single { it.first == "daemon.archive_session" }.second
        assertEquals(SESSION, params.getValue("sessionId").jsonPrimitive.content)
        assertNull(params["force"])
    }

    @Test
    fun aRefusedArchiveStaysOpenAndSaysWhy() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.archive_session"))
        val chat = ready(daemon)

        chat.archive()
        val error = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }.items.filterIsInstance<TranscriptItem.Error>().single()
        assertEquals("daemon.archive_session refused", error.message)
        assertNull(withTimeoutOrNull(300) { chat.archived.first() })
    }

    @Test
    fun renameAndForkNeedTheSessionLoadedAndCopyDirectoryAKnownFolder() {
        assertEquals(R.string.session_action_not_ready, sessionActionBlocked(SessionAction.Archive, ready = false, cwd = "/repo"))
        assertEquals(R.string.session_action_not_ready, sessionActionBlocked(SessionAction.Rename, ready = false, cwd = "/repo"))
        assertNull(sessionActionBlocked(SessionAction.CopyId, ready = false, cwd = null))
        assertEquals(R.string.session_no_directory, sessionActionBlocked(SessionAction.CopyDirectory, ready = true, cwd = null))
        assertNull(sessionActionBlocked(SessionAction.CopyDirectory, ready = true, cwd = "/repo"))
        assertEquals(R.string.session_action_not_ready, sessionActionBlocked(SessionAction.Fork, ready = false, cwd = "/repo"))
        assertEquals(R.string.session_no_directory, sessionActionBlocked(SessionAction.CopyDirectory, ready = true, cwd = "  "))
        assertNull(sessionActionBlocked(SessionAction.Details, ready = false, cwd = null))
    }

    @Test
    fun renameStaysDimForABlankTitleOrTheSameTitleWithSpaces() {
        val field = TextFieldState("Fix the build")
        compose.setContent { FactoryTheme { Column { RenameSession(field, current = "Fix the build", onSave = {}, onCancel = {}) } } }
        compose.onNode(hasSetTextAction()).performTextReplacement("   ")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("  Fix the build  ")
        compose.onNodeWithText("Save").assertIsNotEnabled()
    }

    @Test
    fun renameAnUntitledSessionSavesAnyTitle() {
        val saved = mutableListOf<String>()
        val field = TextFieldState("")
        compose.setContent { FactoryTheme { Column { RenameSession(field, current = null, onSave = { saved += it }, onCancel = {}) } } }
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("First title")
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        assertEquals(listOf("First title"), saved)
    }

    @Test
    fun blankFactsReadUnknown() {
        compose.setContent {
            FactoryTheme { Column { SessionDetails(SessionFacts(SESSION, machine = " ", directory = "", daemonVersion = null, model = "  "), onContextUsage = {}) } }
        }
        assertEquals(4, compose.onAllNodesWithText("Unknown").fetchSemanticsNodes().size)
    }

    @Test
    fun theDaemonVersionFollowsConnectionStatus() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val chat = ready(daemon)
        assertNull(chat.daemonVersion.value)
        checkNotNull(daemon.socket).send("""{"jsonrpc":"2.0","type":"notification","method":"daemon.connection_status","params":{"droidCLIVersion":"0.245.0"}}""")
        assertEquals("0.245.0", chat.daemonVersion.await { it != null })
    }

    @Test
    fun renameSavesTheTrimmedTitleAndStaysDimUntilItChanges() {
        val saved = mutableListOf<String>()
        val field = TextFieldState("Fix the build")
        compose.setContent { FactoryTheme { Column { RenameSession(field, current = "Fix the build", onSave = { saved += it }, onCancel = {}) } } }

        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("  Fix the flaky build ")
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        assertEquals(listOf("Fix the flaky build"), saved)
    }

    @Test
    fun detailsListEveryFactAndNameWhatIsNotKnown() {
        compose.setContent {
            FactoryTheme {
                Column { SessionDetails(SessionFacts(SESSION, machine = "cachyos", directory = "/repo", daemonVersion = null, model = "Claude Opus 4.5"), onContextUsage = {}) }
            }
        }
        listOf(SESSION, "cachyos", "/repo", "Unknown", "Claude Opus 4.5", "View context usage").forEach { compose.onNodeWithText(it).assertExists() }
    }

    private fun screen(chat: ChatController, onArchived: () -> Unit = {}, onOpenSession: (Forked) -> Unit = {}): @Composable () -> Unit = {
        FactoryTheme { ChatScreen(chat, "Fix the build", onBack = {}, onOpenSession = onOpenSession, machineName = "cachyos", onArchived = onArchived) }
    }

    private fun openMenu(item: String) {
        compose.onNodeWithContentDescription("Session menu").performClick()
        compose.onNodeWithText(item).performClick()
        compose.waitForIdle()
    }

    private fun shownIds(state: SessionsState) = (state as? SessionsState.Loaded)?.groups?.flatMap { g -> g.sessions.map { it.id } }

    @Test
    fun archiveFromTheMenuClosesTheScreenAndTakesTheRowOffHome() = runBlocking {
        val pages = AtomicInteger()
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""", "daemon.list_opened_sessions" to """{"sessions":[]}"""))
        daemon.answerFor = { method, _ ->
            when {
                method != "daemon.list_available_sessions" -> null
                pages.incrementAndGet() == 1 -> """{"sessions":[{"sessionId":"other","updatedAt":1700000200,"title":"Other","cwd":"/repo"},{"sessionId":"$SESSION","updatedAt":1700000100,"title":"Fix the build","cwd":"/repo"}],"hasMore":false}"""
                else -> """{"sessions":[{"sessionId":"other","updatedAt":1700000200,"title":"Other","cwd":"/repo"}],"hasMore":true,"nextCursor":1700000200}"""
            }
        }
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to daemons.connect(daemon)))
        val repository = SessionsRepository(repoScope, connections, MutableStateFlow(emptyMap()), openedInterval = 1_000.seconds, availableInterval = 1_000.seconds)
        val chats = ChatSessions(chatScope, connections, syntheticCredentials, broker, onArchived = repository::markArchived)
        withTimeout(5_000) { repository.state.first { shownIds(it) == listOf("other", SESSION) } }
        val chat = chats.open("box", SESSION)
        chat.status.await { it == ChatStatus.Ready }
        var closed = 0
        compose.setContent(screen(chat, onArchived = {
            closed++
            repository.refresh()
        }))

        openMenu("Archive")
        compose.onNodeWithText("Archive").performClick()
        compose.waitUntil(5_000) { closed == 1 }
        withTimeout(5_000) { repository.refreshing.first { !it } }
        assertEquals(listOf("other"), withTimeout(5_000) { shownIds(repository.state.first { shownIds(it) == listOf("other") }) })
        assertEquals(2, pages.get())
    }

    @Test
    fun archiveFromTheMenuAsksFirstAndCancelArchivesNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}"""))
        val chat = ready(daemon)
        var closed = 0
        compose.setContent(screen(chat, onArchived = { closed++ }))

        openMenu("Archive")
        compose.onNodeWithText("Archive this session?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Archive this session?").assertDoesNotExist()
        assertTrue(daemon.calls.none { it.first == "daemon.archive_session" })

        openMenu("Archive")
        compose.onNodeWithText("Archive").performClick()
        compose.waitUntil(5_000) { closed == 1 }
        assertEquals(1, daemon.calls.count { it.first == "daemon.archive_session" })
    }

    @Test
    fun anArchiveTheDaemonAnswersWithoutSuccessStaysOpenAndSaysWhy() = runBlocking {
        val chat = ready(ScriptedDaemon("[]", answers = mapOf("daemon.archive_session" to """{"success":false,"archivedAt":""}""")))

        chat.archive()
        val error = chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }.items.filterIsInstance<TranscriptItem.Error>().single()
        assertEquals(ChatController.FAILED_TO_ARCHIVE, error.message)
        assertNull(withTimeoutOrNull(300) { chat.archived.first() })
    }

    @Test
    fun bothCopiesPutTheirValueOnTheClipboard() {
        val chat = ready(ScriptedDaemon("[]", loadExtra = ""","cwd":"/repo""""))
        compose.setContent(screen(chat))
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        fun copied() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()

        openMenu("Copy Session ID")
        compose.waitUntil(5_000) { copied() == SESSION }
        compose.waitUntil(5_000) { chat.state.value.cwd == "/repo" }
        openMenu("Copy Working Directory")
        compose.waitUntil(5_000) { copied() == "/repo" }
    }

    @Test
    fun forkFromTheMenuOpensTheCopyOnTheSameMachine() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.fork_session" to """{"newSessionId":"s-fork"}"""))
        val chat = ready(daemon)
        val opened = mutableListOf<Forked>()
        compose.setContent(screen(chat, onOpenSession = { opened += it }))

        openMenu("Fork")
        compose.onNodeWithText("Fork").performClick()
        compose.waitUntil(5_000) { opened.isNotEmpty() }
        assertEquals(listOf(Forked("s-fork", "[Fork] Fix the build")), opened)
        assertEquals(
            OpenSession(MachineId("box-2"), "s-fork", "[Fork] Fix the build"),
            OpenSession(MachineId("box-2"), SESSION, "Fix the build").onSameMachine(opened.single()),
        )
    }

    @Test
    fun forkFromTheMenuOffersATitleThatMarksTheCopyAndSendsTheOneTyped() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.fork_session" to """{"newSessionId":"s-fork"}"""))
        val chat = ready(daemon)
        val opened = mutableListOf<Forked>()
        compose.setContent(screen(chat, onOpenSession = { opened += it }))

        openMenu("Fork")
        compose.onNodeWithText("Fork session").assertExists()
        assertTrue(daemon.calls.none { it.first == "daemon.fork_session" })
        compose.onNode(hasSetTextAction() and hasText("[Fork] Fix the build")).performTextReplacement("Try the other fix")
        compose.onNodeWithText("Fork").performClick()
        compose.waitUntil(5_000) { opened.isNotEmpty() }
        assertEquals(listOf(Forked("s-fork", "Try the other fix")), opened)
        assertEquals("Try the other fix", daemon.calls.single { it.first == "daemon.fork_session" }.second.getValue("title").jsonPrimitive.content)
    }

    @Test
    fun forkStaysDimAndSendsNothingWhileItsTitleIsBlank() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.fork_session" to """{"newSessionId":"s-fork"}"""))
        val chat = ready(daemon)
        compose.setContent(screen(chat))

        openMenu("Fork")
        compose.onNode(hasSetTextAction() and hasText("[Fork] Fix the build")).assertIsFocused().performTextClearance()
        compose.onNodeWithText("Fork").assertIsNotEnabled().performClick()
        compose.onNode(hasSetTextAction() and isFocused()).performTextReplacement("   ")
        compose.onNodeWithText("Fork").assertIsNotEnabled().performClick()
        compose.waitForIdle()
        assertTrue(daemon.calls.none { it.first == "daemon.fork_session" })
    }

    @Test
    fun transcriptAsMarkdownOmitsBlankTitleAndNonTextItems() {
        val items = listOf(
            TranscriptItem.Thinking("th1", "m1", "internal reasoning", streaming = false),
            TranscriptItem.ToolRun("t1", "Read", "Read", "a.kt", ToolStatus.Done, result = "secret"),
            TranscriptItem.UserMessage("u1", "Hi"),
        )
        assertEquals("## User\n\nHi", transcriptAsMarkdown(null, items))
        assertEquals("## User\n\nHi", transcriptAsMarkdown("   ", items))
        assertEquals("", transcriptAsMarkdown("Only tools", items.dropLast(1)))
    }

    @Test
    fun detailsFromTheMenuNameTheMachineAndTheSession() {
        val chat = ready(ScriptedDaemon("[]"))
        compose.setContent(screen(chat))

        openMenu("Session details")
        listOf(SESSION, "cachyos").forEach { compose.onNodeWithText(it).assertExists() }
    }

    @Test
    fun renameFromTheMenuSendsTheNewTitleAndTheBarShowsIt() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.rename_session" to """{"success":true}"""))
        val chat = ready(daemon)
        compose.setContent(screen(chat))

        openMenu("Rename")
        compose.onNode(hasSetTextAction() and hasText("Fix the build")).performTextReplacement("Fix the flaky build")
        compose.onNodeWithText("Save").performClick()
        chat.state.await { it.title == "Fix the flaky build" }
        compose.waitForIdle()
        compose.onNodeWithText("Rename session").assertDoesNotExist()
        compose.onNodeWithText("Fix the flaky build").assertExists()
        assertEquals("Fix the flaky build", daemon.calls.single { it.first == "daemon.rename_session" }.second.getValue("title").jsonPrimitive.content)
    }

    @Test
    fun renameAndForkFocusTheirFieldWithTheWholeTitleSelected() {
        val chat = ready(ScriptedDaemon("[]"))
        compose.setContent(screen(chat))
        fun field(title: String) = compose.onNode(hasSetTextAction() and hasText(title)).assertIsFocused()
            .fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

        openMenu("Rename")
        assertEquals(TextRange(0, "Fix the build".length), field("Fix the build"))
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()

        openMenu("Fork")
        assertEquals(TextRange(0, "[Fork] Fix the build".length), field("[Fork] Fix the build"))
    }

    @Test
    fun anOpenRenameKeepsItsTextAcrossRotation() {
        val chat = ready(ScriptedDaemon("[]"))
        val restoration = StateRestorationTester(compose)
        restoration.setContent(screen(chat))

        openMenu("Rename")
        compose.onNode(hasSetTextAction() and hasText("Fix the build")).performTextReplacement("Half typed")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Rename session").assertExists()
        compose.onNode(hasSetTextAction() and hasText("Half typed")).assertExists()
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test
    fun theMenuWaitsForTheMachineBeforeRenameForkOrArchive() {
        val chat = ChatController("box", SESSION, MutableStateFlow(emptyMap()), syntheticCredentials, broker, chatScope)
        compose.setContent(screen(chat))

        compose.onNodeWithContentDescription("Session menu").performClick()
        listOf("Rename", "Fork", "Archive").forEach { compose.onNodeWithText(it).assertIsNotEnabled() }
        assertEquals(3, compose.onAllNodesWithText("Available once the session loads").fetchSemanticsNodes().size)
        listOf("Copy Session ID", "Session details").forEach { compose.onNodeWithText(it).assertIsEnabled() }
    }
}
