package dev.parthd.android.chat

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.parthd.android.MachineId
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatComposerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    private val dirtyDiff =
        """{"success":true,"data":{"diff":"","branch":"main","baseBranch":"main","unstagedFiles":[{"path":"app/ChatScreen.kt","additions":12,"deletions":4,"status":"modified"}],"unstagedTotalAdditions":12,"unstagedTotalDeletions":4,"committedFiles":[],"committedTotalAdditions":0,"committedTotalDeletions":0}}"""

    private val planTranscript =
        """[{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t0","name":"TodoWrite","input":{"todos":[{"content":"Step 1 of the plan","status":"in_progress"},{"content":"Step 2 of the plan","status":"pending"}]}}]},{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t0","content":"TODO List Updated","isError":false}]}]"""

    private fun dispatchIme(imeDp: Int) {
        compose.runOnUiThread {
            val content: View = compose.activity.findViewById(android.R.id.content)
            val imePx = (imeDp * content.resources.displayMetrics.density).toInt()
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imePx))
                .setVisible(WindowInsetsCompat.Type.ime(), imePx > 0)
                .build()
            ViewCompat.dispatchApplyWindowInsets(content, insets)
        }
        compose.waitForIdle()
    }

    private fun openChat(
        daemon: ScriptedDaemon,
        fontScale: Float = 1f,
        waitForDiff: Boolean = false,
        waitForPlan: Boolean = false,
    ): ChatController {
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        cleanups += { chat.close() }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.settings != null && (!waitForPlan || it.plan != null) }
            if (waitForDiff) chat.changes.state.await { it.diff != null }
        }
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = fontScale)) {
                FactoryTheme { ChatScreen(chat, "Title", onBack = {}) }
            }
        }
        compose.waitForIdle()
        return chat
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp")
    fun landscapeWithImeHidesChangesAndPlanAndKeepsInputAndSendVisible() {
        val daemon = ScriptedDaemon(
            transcript = planTranscript,
            gitDiff = dirtyDiff,
        )
        openChat(daemon, waitForDiff = true, waitForPlan = true)
        compose.onNodeWithText("1 file changed").assertIsDisplayed()
        compose.onNodeWithText("Step 1 of the plan").assertIsDisplayed()
        compose.onNodeWithText("Step 1 of the plan").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Step 2 of the plan").assertIsDisplayed()

        val imeDp = 190
        dispatchIme(imeDp)
        assertEquals(0, compose.onAllNodesWithText("1 file changed").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Step 1 of the plan").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Step 2 of the plan").fetchSemanticsNodes().size)

        val visibleBottom = (360 - imeDp).dp
        val inputBounds = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val sendBounds = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("input height collapsed in landscape: $inputBounds", (inputBounds.bottom - inputBounds.top) >= 44.dp)
        assertTrue("input fell behind IME ($visibleBottom): $inputBounds", inputBounds.bottom <= visibleBottom + 1.dp)
        assertTrue("Send button fell behind IME ($visibleBottom): $sendBounds", sendBounds.bottom <= visibleBottom + 1.dp)
        assertTrue("Send button height collapsed: $sendBounds", (sendBounds.bottom - sendBounds.top) >= 40.dp)

        dispatchIme(0)
        compose.onNodeWithText("1 file changed").assertIsDisplayed()
        compose.onNodeWithText("Step 1 of the plan").assertIsDisplayed()
        compose.onNodeWithText("Step 2 of the plan").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun portraitWithImeAndSuggestionMenusKeepsComposerVisibleAboveKeyboard() {
        val skillsJson = (1..25).joinToString(",", "[", "]") { i ->
            """{"name":"skill$i","description":"Skill description $i"}"""
        }
        val filesJson = (1..25).joinToString(",", """{"files":[""", "]}") { i ->
            """"src/main/kotlin/File$i.kt""""
        }
        val daemon = ScriptedDaemon(
            transcript = "[]",
            gitDiff = dirtyDiff,
            skills = skillsJson,
            answers = mapOf(
                "daemon.list_files" to filesJson,
                "daemon.search_files" to filesJson,
            ),
        )
        openChat(daemon, waitForDiff = true)
        val imeDp = 280
        dispatchIme(imeDp)
        val visibleBottom = (640 - imeDp).dp

        compose.onNode(hasSetTextAction()).performTextInput("/")
        compose.waitForIdle()
        compose.onNodeWithText("/compress").assertIsDisplayed()
        val slashInput = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val slashSend = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("input collapsed under / menu: $slashInput", (slashInput.bottom - slashInput.top) >= 44.dp)
        assertTrue("input pushed behind IME under / menu: $slashInput", slashInput.bottom <= visibleBottom + 1.dp)
        assertTrue("Send pushed behind IME under / menu: $slashSend", slashSend.bottom <= visibleBottom + 1.dp)

        compose.onNode(hasSetTextAction()).performTextReplacement("@")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("src/main/kotlin/File1.kt").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText("src/main/kotlin/File1.kt").assertIsDisplayed()
        val mentionInput = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val mentionSend = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("input collapsed under @ menu: $mentionInput", (mentionInput.bottom - mentionInput.top) >= 44.dp)
        assertTrue("input pushed behind IME under @ menu: $mentionInput", mentionInput.bottom <= visibleBottom + 1.dp)
        assertTrue("Send pushed behind IME under @ menu: $mentionSend", mentionSend.bottom <= visibleBottom + 1.dp)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun largeFontPortraitWithImeKeepsInputAndSendVisible() {
        val daemon = ScriptedDaemon(transcript = "[]", gitDiff = dirtyDiff)
        openChat(daemon, fontScale = 2.0f, waitForDiff = true)
        val imeDp = 320
        dispatchIme(imeDp)
        val visibleBottom = (640 - imeDp).dp

        val inputBounds = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val sendBounds = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("2.0x input did not keep a full scaled line: $inputBounds", (inputBounds.bottom - inputBounds.top) >= 60.dp)
        assertTrue("2.0x input fell behind IME ($visibleBottom): $inputBounds", inputBounds.bottom <= visibleBottom + 1.dp)
        assertTrue("2.0x Send button fell behind IME ($visibleBottom): $sendBounds", sendBounds.bottom <= visibleBottom + 1.dp)
        assertTrue("2.0x Send button clipped: $sendBounds", (sendBounds.bottom - sendBounds.top) >= 40.dp)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun tightComposerDropsStatusLineBeforeStarvingInput() {
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(340.dp).height(96.dp)) {
                    Composer(
                        draft = rememberTextFieldState("Working draft"),
                        prompt = ComposerPrompt.FollowUp,
                        status = StatusMode.Pondering,
                        queued = 0,
                        working = true,
                        block = null,
                        onSend = {},
                        onStop = {},
                        controls = {},
                        rotatePhrases = false,
                    )
                }
            }
        }
        val inputBounds = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val sendBounds = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("input height starved by status line: $inputBounds", (inputBounds.bottom - inputBounds.top) >= 44.dp)
        assertTrue("Send button overflowed 96dp composer: $sendBounds", sendBounds.bottom <= 96.dp + 1.dp)
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp")
    fun landscapeWithImeAndOpenSuggestionMenusYieldsTopBarAndShowsTappableRows() {
        val skillsJson = (1..10).joinToString(",", "[", "]") { i ->
            """{"name":"skill$i","description":"Skill description $i"}"""
        }
        val filesJson = (1..10).joinToString(",", """{"files":[""", "]}") { i ->
            """"src/main/kotlin/File$i.kt""""
        }
        val daemon = ScriptedDaemon(
            transcript = "[]",
            skills = skillsJson,
            answers = mapOf(
                "daemon.list_files" to filesJson,
                "daemon.search_files" to filesJson,
            ),
        )
        openChat(daemon)
        val imeDp = 190
        dispatchIme(imeDp)
        val visibleBottom = (360 - imeDp).dp
        compose.onNodeWithText("Fix the build").assertIsDisplayed()

        compose.onNode(hasSetTextAction()).performTextInput("@")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("src/main/kotlin/File1.kt").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText("Fix the build").assertIsNotDisplayed()
        val mentionRow = compose.onNodeWithText("src/main/kotlin/File1.kt")
        mentionRow.assertIsDisplayed()
        val mentionRowBounds = mentionRow.getBoundsInRoot()
        assertTrue("@ suggestion row starved in landscape: $mentionRowBounds", (mentionRowBounds.bottom - mentionRowBounds.top) >= 44.dp)
        val mentionInput = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val mentionSend = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("input collapsed under landscape @ menu: $mentionInput", (mentionInput.bottom - mentionInput.top) >= 44.dp)
        assertTrue("input behind IME under landscape @ menu: $mentionInput", mentionInput.bottom <= visibleBottom + 1.dp)
        assertTrue("Send behind IME under landscape @ menu: $mentionSend", mentionSend.bottom <= visibleBottom + 1.dp)
        mentionRow.performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("@src/main/kotlin/File1.kt ")).fetchSemanticsNodes().size)
        compose.onNodeWithText("Fix the build").assertIsDisplayed()

        compose.onNode(hasSetTextAction()).performTextReplacement("/")
        compose.waitForIdle()
        compose.onNodeWithText("Fix the build").assertIsNotDisplayed()
        val slashRow = compose.onNodeWithText("/compress")
        slashRow.assertIsDisplayed()
        val slashInput = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        assertTrue("slash menu starved in landscape (input top ${slashInput.top})", slashInput.top >= 52.dp)
        assertTrue("input collapsed under landscape / menu: $slashInput", (slashInput.bottom - slashInput.top) >= 44.dp)
        assertTrue("input behind IME under landscape / menu: $slashInput", slashInput.bottom <= visibleBottom + 1.dp)
        slashRow.performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("/compress ")).fetchSemanticsNodes().size)
        compose.onNodeWithText("Fix the build").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun tightComposerWithAttachmentsKeepsAttachmentVisibleAndRemovable() {
        var draft by mutableStateOf(
            AttachmentDraft(items = listOf(Attachment.Document("d1", "notes.txt", DocumentKind.Text, "hello".toByteArray()))),
        )
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(340.dp).height(96.dp)) {
                    Composer(
                        draft = rememberTextFieldState("With file"),
                        prompt = ComposerPrompt.Message,
                        status = StatusMode.Pondering,
                        queued = 0,
                        working = true,
                        block = null,
                        onSend = {},
                        onStop = {},
                        controls = {},
                        rotatePhrases = false,
                        attachments = if (draft.items.isEmpty()) {
                            null
                        } else {
                            { AttachmentStrip(draft, noImagesModel = null, noPdfsModel = null, onRemove = { id -> draft = draft.copy(items = draft.items.filterNot { it.id == id }) }) }
                        },
                        hasAttachments = draft.items.isNotEmpty(),
                    )
                }
            }
        }
        compose.onNodeWithText("notes.txt").assertIsDisplayed()
        val removeNode = compose.onNodeWithContentDescription("Remove file notes.txt")
        removeNode.assertIsDisplayed()
        val removeBounds = removeNode.getBoundsInRoot()
        assertTrue("remove button collapsed: $removeBounds", (removeBounds.bottom - removeBounds.top) >= 24.dp)
        val sendBounds = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("Send button overflowed 96dp composer: $sendBounds", sendBounds.bottom <= 96.dp + 1.dp)

        removeNode.performClick()
        compose.waitForIdle()
        assertTrue(draft.items.isEmpty())
        assertEquals(0, compose.onAllNodesWithText("notes.txt").fetchSemanticsNodes().size)
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp")
    fun landscapeChatScreenWithImeAndAttachmentKeepsAttachmentAndInputVisible() {
        val daemon = ScriptedDaemon(transcript = "[]")
        val chat = openChat(daemon)
        chat.attach(listOf(PickedFile("report.txt", "text/plain", 6L) { "report".toByteArray() }))
        runBlocking { chat.draft.await { it.pending == 0 && it.items.size == 1 } }
        val imeDp = 190
        dispatchIme(imeDp)
        val visibleBottom = (360 - imeDp).dp

        compose.onNodeWithText("Fix the build").assertIsNotDisplayed()
        compose.onNodeWithText("report.txt").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove file report.txt").assertIsDisplayed()
        val inputBounds = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val sendBounds = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("input collapsed with attachment in landscape: $inputBounds", (inputBounds.bottom - inputBounds.top) >= 44.dp)
        assertTrue("input behind IME with attachment: $inputBounds", inputBounds.bottom <= visibleBottom + 1.dp)
        assertTrue("Send behind IME with attachment: $sendBounds", sendBounds.bottom <= visibleBottom + 1.dp)

        compose.onNodeWithContentDescription("Remove file report.txt").performClick()
        compose.waitForIdle()
        assertEquals(0, chat.draft.value.items.size)
        compose.onNodeWithText("Fix the build").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun compactAttachmentStripShowsSkippedFileNoticeAlongsideRemovableChip() {
        val draft = AttachmentDraft(
            items = listOf(Attachment.Document("d1", "notes.txt", DocumentKind.Text, "hello".toByteArray())),
            skipped = Skipped("huge.pdf", SkipReason.TooLarge),
        )
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(340.dp).height(96.dp)) {
                    Composer(
                        draft = rememberTextFieldState("With partial skip"),
                        prompt = ComposerPrompt.Message,
                        status = StatusMode.Idle,
                        queued = 0,
                        working = false,
                        block = null,
                        onSend = {},
                        onStop = {},
                        controls = {},
                        rotatePhrases = false,
                        attachments = { AttachmentStrip(draft, noImagesModel = null, noPdfsModel = null, onRemove = {}) },
                        hasAttachments = true,
                    )
                }
            }
        }
        compose.onNodeWithText("notes.txt").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove file notes.txt").assertIsDisplayed()
        compose.onNodeWithText("Skipped huge.pdf, over 5 MB").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp")
    fun landscapeWithImeAndAttachmentsAndQueuedMessagesKeepsSuggestionRowsTappable() {
        val skillsJson = (1..10).joinToString(",", "[", "]") { i ->
            """{"name":"skill$i","description":"Skill description $i"}"""
        }
        val filesJson = (1..10).joinToString(",", """{"files":[""", "]}") { i ->
            """"src/main/kotlin/File$i.kt""""
        }
        val daemon = ScriptedDaemon(
            transcript = "[]",
            skills = skillsJson,
            loadExtra = ""","queuedMessages":[{"id":"q-1","text":"Queued follow-up message"}]""",
            answers = mapOf(
                "daemon.list_files" to filesJson,
                "daemon.search_files" to filesJson,
            ),
        )
        val chat = openChat(daemon)
        runBlocking { chat.state.await { it.queued.isNotEmpty() } }

        val imeDp = 190
        dispatchIme(imeDp)
        val visibleBottom = (360 - imeDp).dp

        // Queued banner yields while a suggestion menu is open, then returns once the pick closes it.
        compose.onNodeWithText("Queued follow-up message").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("@")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("src/main/kotlin/File1.kt").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Queued follow-up message").fetchSemanticsNodes().size)
        compose.onNodeWithText("src/main/kotlin/File1.kt").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("@src/main/kotlin/File1.kt ")).fetchSemanticsNodes().size)
        compose.onNodeWithText("Queued follow-up message").assertIsDisplayed()

        // With an attachment also present, tight landscape shares space across attachment + input + >=1 tappable row.
        chat.attach(listOf(PickedFile("report.txt", "text/plain", 6L) { "report".toByteArray() }))
        runBlocking { chat.draft.await { it.pending == 0 && it.items.size == 1 } }
        compose.waitForIdle()

        compose.onNode(hasSetTextAction()).performTextReplacement("@")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("src/main/kotlin/File1.kt").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Queued follow-up message").fetchSemanticsNodes().size)
        val mentionRow = compose.onNodeWithText("src/main/kotlin/File1.kt")
        mentionRow.assertIsDisplayed()
        val mentionRowBounds = mentionRow.getBoundsInRoot()
        assertTrue("@ row starved beside attachment: $mentionRowBounds", (mentionRowBounds.bottom - mentionRowBounds.top) >= 44.dp)
        compose.onNodeWithText("report.txt").assertIsDisplayed()
        val mentionInput = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val mentionSend = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("input collapsed beside attachment and @ menu: $mentionInput", (mentionInput.bottom - mentionInput.top) >= 32.dp)
        assertTrue("input fell behind IME: $mentionInput", mentionInput.bottom <= visibleBottom + 1.dp)
        assertTrue("Send fell behind IME: $mentionSend", mentionSend.bottom <= visibleBottom + 1.dp)
        mentionRow.performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("@src/main/kotlin/File1.kt ")).fetchSemanticsNodes().size)

        compose.onNode(hasSetTextAction()).performTextReplacement("/")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Queued follow-up message").fetchSemanticsNodes().size)
        val slashRow = compose.onNodeWithText("/compress")
        slashRow.assertIsDisplayed()
        val slashRowBounds = slashRow.getBoundsInRoot()
        assertTrue("/ row starved beside attachment: $slashRowBounds", (slashRowBounds.bottom - slashRowBounds.top) >= 44.dp)
        compose.onNodeWithText("report.txt").assertIsDisplayed()
        val slashSend = compose.onNode(hasContentDescription("Send")).getBoundsInRoot()
        assertTrue("Send fell behind IME under / menu: $slashSend", slashSend.bottom <= visibleBottom + 1.dp)
        slashRow.performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("/compress ")).fetchSemanticsNodes().size)
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp")
    fun landscapeTightHeightPrioritizesSuggestionsOverRefusedFirstTurnBanner() {
        val filesJson = """{"files":["src/main/kotlin/File1.kt","src/main/kotlin/File2.kt"]}"""
        val daemon = ScriptedDaemon(
            transcript = "[]",
            answers = mapOf(
                "daemon.list_files" to filesJson,
                "daemon.search_files" to filesJson,
            ),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val turns = MutableStateFlow(
            listOf(FirstTurn("a1", "Earlier refused prompt", "box", "/repo", phase = FirstTurnPhase.Refused(SESSION, "daemon busy"))),
        )
        val chat = ChatController(
            "box",
            SESSION,
            MutableStateFlow(mapOf(MachineId("box") to connection)),
            syntheticCredentials,
            broker,
            scope,
            firstTurns = turns,
        )
        cleanups += { chat.close() }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.settings != null }
        }
        compose.setContent { FactoryTheme { ChatScreen(chat, "Title", onBack = {}) } }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasSetTextAction() and hasText("Earlier refused prompt")).fetchSemanticsNodes().isNotEmpty()
        }
        chat.attach(listOf(PickedFile("report.txt", "text/plain", 6L) { "report".toByteArray() }))
        runBlocking { chat.draft.await { it.pending == 0 && it.items.size == 1 } }
        // Clear the refused prompt so it becomes the tall separate Retry/Discard banner above the composer.
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        compose.waitForIdle()
        compose.onNodeWithText("Earlier refused prompt").assertIsDisplayed()

        val imeDp = 190
        dispatchIme(imeDp)
        val visibleBottom = (360 - imeDp).dp

        compose.onNode(hasSetTextAction()).performTextInput("/")
        compose.waitForIdle()
        val slashRow = compose.onNodeWithText("/compress")
        slashRow.assertIsDisplayed()
        val slashBounds = slashRow.getBoundsInRoot()
        assertTrue("/ row starved by refused-first-turn banner: $slashBounds", (slashBounds.bottom - slashBounds.top) >= 44.dp)
        assertTrue("/ row fell behind IME: $slashBounds", slashBounds.bottom <= visibleBottom + 1.dp)
        slashRow.performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("/compress ")).fetchSemanticsNodes().size)

        // Open `@` with the refused-first-turn banner competing for tight landscape height.
        compose.onNode(hasSetTextAction()).performTextReplacement("@")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("src/main/kotlin/File1.kt").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val mentionRow = compose.onNodeWithText("src/main/kotlin/File1.kt")
        mentionRow.assertIsDisplayed()
        val mentionBounds = mentionRow.getBoundsInRoot()
        assertTrue("@ row starved by refused-first-turn banner: $mentionBounds", (mentionBounds.bottom - mentionBounds.top) >= 44.dp)
        mentionRow.performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("@src/main/kotlin/File1.kt ")).fetchSemanticsNodes().size)
    }
}
