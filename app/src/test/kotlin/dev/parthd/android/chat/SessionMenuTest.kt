package dev.parthd.android.chat

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.foundation.layout.Column
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionMenuTest {
    @get:Rule val compose = createComposeRule()

    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        chatScope.cancel()
        daemons.close()
    }

    private fun ready(daemon: ScriptedDaemon): ChatController = runBlocking {
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf("box" to daemons.connect(daemon))), syntheticCredentials, broker, chatScope)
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
}
