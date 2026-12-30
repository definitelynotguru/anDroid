package dev.parthd.android.chat

import dev.parthd.android.MachineId

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import dev.parthd.android.FoldPosture
import dev.parthd.android.LocalFoldPosture
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.milliseconds
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ChatTranscriptTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    private fun messages(count: Int) = (0 until count).map { TranscriptItem.UserMessage("m$it", "Message $it") }

    private fun showTranscript(items: () -> List<TranscriptItem>) = compose.setContent {
        FactoryTheme { Box(Modifier.size(360.dp, 640.dp)) { Transcript(items(), showWorking = false, workingState = SessionState.IDLE) } }
    }

    @Test
    fun onlyRunningAndFailedToolRowsCarryAStatusMarker() {
        var status by mutableStateOf(ToolStatus.Running)
        compose.setContent {
            FactoryTheme { Box(Modifier.width(360.dp)) { TranscriptRow(TranscriptItem.ToolRun("t1", "Execute", "Execute", "ls", status, "ok")) } }
        }
        compose.onAllNodesWithTag(ROW_STATUS_TAG, useUnmergedTree = true).assertCountEquals(1)
        status = ToolStatus.Done
        compose.onAllNodesWithTag(ROW_STATUS_TAG, useUnmergedTree = true).assertCountEquals(0)
        status = ToolStatus.Cancelled
        compose.onAllNodesWithTag(ROW_STATUS_TAG, useUnmergedTree = true).assertCountEquals(0)
        status = ToolStatus.Error
        compose.onAllNodesWithTag(ROW_STATUS_TAG, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun aShortTranscriptStartsAtTheTopOldestFirst() {
        showTranscript { messages(2) }
        val first = compose.onNodeWithText("Message 0").getBoundsInRoot()
        val second = compose.onNodeWithText("Message 1").getBoundsInRoot()
        assertTrue("first row at ${first.top}", first.top < 40.dp)
        assertTrue(first.top < second.top)
    }

    @Test
    fun aLongTranscriptOpensAtTheNewestMessage() {
        showTranscript { messages(60) }
        compose.onNodeWithText("Message 59").assertIsDisplayed()
        compose.onNodeWithText("Message 0").assertDoesNotExist()
    }

    @Test
    fun sendingFromScrollbackJumpsToTheNewMessageButOtherOutputDoesNot() {
        var items by mutableStateOf<List<TranscriptItem>>(messages(60))
        showTranscript { items }
        repeat(3) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown() } }
        compose.onNodeWithText("Message 59").assertIsNotDisplayed()

        items = items + TranscriptItem.AssistantText("a1/0", "a1", "Streaming reply", streaming = true)
        compose.waitForIdle()
        compose.onNodeWithText("Message 59").assertIsNotDisplayed()

        items = items + TranscriptItem.UserMessage("sent", "Just sent", pending = true)
        compose.onNodeWithText("Just sent").assertIsDisplayed()
    }

    @Test
    fun jumpToLatestAppearsInScrollbackAndReturnsToNewestMessage() {
        var items by mutableStateOf<List<TranscriptItem>>(messages(60))
        showTranscript { items }
        compose.onNodeWithText("Message 59").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Jump to latest").assertCountEquals(0)

        repeat(3) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown() } }
        compose.waitForIdle()
        compose.onNodeWithText("Message 59").assertIsNotDisplayed()
        compose.onNodeWithContentDescription("Jump to latest").assertIsDisplayed()

        items = items + TranscriptItem.AssistantText("a1/0", "a1", "New output below", streaming = true)
        compose.waitForIdle()
        compose.onNodeWithText("New output below").assertIsNotDisplayed()
        compose.onNodeWithContentDescription("Jump to latest, new output").assertIsDisplayed()

        compose.onNodeWithContentDescription("Jump to latest, new output").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("New output below").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Jump to latest").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Jump to latest, new output").assertCountEquals(0)

        items = items + TranscriptItem.AssistantText("a2/0", "a2", "Followed after jump", streaming = true)
        compose.waitForIdle()
        compose.onNodeWithText("Followed after jump").assertIsDisplayed()
    }

    @Test
    fun unreadIndicatorUpdatesOnThinkingStreamingToolGroupGrowthAndToolRunCompletion() {
        val base = messages(60)
        var items by mutableStateOf<List<TranscriptItem>>(
            base + TranscriptItem.Thinking("th1", "a1", "Initial thought", streaming = true),
        )
        showTranscript { items }
        repeat(3) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown() } }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest").assertIsDisplayed()

        // Streaming thinking text under the same row key must light up the unread semantics.
        items = base + TranscriptItem.Thinking("th1", "a1", "Initial thought, checking more files", streaming = true)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest, new output").assertIsDisplayed().performClick()
        compose.waitForIdle()

        // Growing an ExploredGroup under the same key while scrolled up must light up unread semantics.
        val read1 = TranscriptItem.ToolRun("r1", "Read", "Read", "a.kt", ToolStatus.Running)
        val grep1 = TranscriptItem.ToolRun("g1", "Grep", "Grep", "foo", ToolStatus.Running)
        items = base + TranscriptItem.ExploredGroup("eg1", listOf(read1))
        compose.waitForIdle()
        repeat(3) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown() } }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest").assertIsDisplayed()

        items = base + TranscriptItem.ExploredGroup("eg1", listOf(read1.copy(status = ToolStatus.Done), grep1))
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest, new output").assertIsDisplayed().performClick()
        compose.waitForIdle()

        // Completing a ToolRun under the same key while scrolled up must light up unread semantics.
        val tool = TranscriptItem.ToolRun("t1", "Execute", "Execute", "gradle test", ToolStatus.Running)
        items = base + tool
        compose.waitForIdle()
        repeat(3) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown() } }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest").assertIsDisplayed()

        items = base + tool.copy(status = ToolStatus.Done, result = "BUILD SUCCESSFUL")
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest, new output").assertIsDisplayed()
    }

    @Test
    fun unreadIndicatorTracksNonTailToolCompletionAndIgnoresInitialHistoryLoad() {
        var items by mutableStateOf<List<TranscriptItem>>(emptyList())
        var follow by mutableStateOf(false)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    Transcript(
                        items = items,
                        showWorking = false,
                        workingState = SessionState.IDLE,
                        follow = follow,
                        onFollowChange = { follow = it },
                    )
                }
            }
        }
        compose.waitForIdle()

        // Initial empty-to-loaded history load must not falsely mark unread output.
        val toolA = TranscriptItem.ToolRun("t-a", "Execute", "Execute", "lint", ToolStatus.Running)
        val toolB = TranscriptItem.ToolRun("t-b", "Execute", "Execute", "test", ToolStatus.Running)
        val loaded = messages(60) + toolA + toolB
        items = loaded
        compose.waitForIdle()
        repeat(3) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown() } }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Jump to latest, new output").assertCountEquals(0)

        // Completing a concurrent non-tail tool call while scrolled up must light up unread semantics.
        items = messages(60) + toolA.copy(status = ToolStatus.Done, result = "0 errors") + toolB
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest, new output").assertIsDisplayed()
    }

    @Test
    fun transcriptOutputSignatureDetectsSameLengthGroupedAndToolOutputChanges() {
        val run1 = TranscriptItem.ToolRun("r1", "Read", "Read", "a.kt", ToolStatus.Done, result = "TEXT1")
        val run2 = run1.copy(result = "TEXT2")
        assertTrue(
            "same-length ExploredGroup result change must alter signature",
            transcriptOutputSignature(listOf(TranscriptItem.ExploredGroup("eg1", listOf(run1)))) !=
                transcriptOutputSignature(listOf(TranscriptItem.ExploredGroup("eg1", listOf(run2)))),
        )

        val unsampled1 = TranscriptItem.ToolRun("r2", "Read", "Read", "b.kt", ToolStatus.Done, result = "a1bcdefg")
        val unsampled2 = unsampled1.copy(result = "a2bcdefg")
        assertTrue(
            "unsampled same-length ExploredGroup result change must alter signature",
            transcriptOutputSignature(listOf(TranscriptItem.ExploredGroup("eg1", listOf(unsampled1)))) !=
                transcriptOutputSignature(listOf(TranscriptItem.ExploredGroup("eg1", listOf(unsampled2)))),
        )
        assertTrue(
            "unsampled same-length ToolRun result change must alter signature",
            transcriptOutputSignature(listOf(unsampled1)) != transcriptOutputSignature(listOf(unsampled2)),
        )

        val user1 = TranscriptItem.UserMessage("u1", "a1bcdefg")
        val user2 = user1.copy(text = "a2bcdefg")
        assertTrue(
            "unsampled same-length UserMessage text change must alter signature",
            transcriptOutputSignature(listOf(user1)) != transcriptOutputSignature(listOf(user2)),
        )
    }

    @Test
    fun aReaderInScrollbackStaysThereAcrossRecreation() {
        var items by mutableStateOf<List<TranscriptItem>>(messages(60))
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            FactoryTheme { Box(Modifier.size(360.dp, 640.dp)) { Transcript(items, showWorking = false, workingState = SessionState.IDLE) } }
        }
        repeat(3) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown() } }
        compose.onNodeWithText("Message 59").assertIsNotDisplayed()
        compose.onNodeWithText("Message 0").assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        items = items + TranscriptItem.AssistantText("a1/0", "a1", "Newest reply", streaming = true)
        compose.waitForIdle()

        compose.onNodeWithText("Message 0").assertIsDisplayed()
        compose.onNodeWithText("Message 59").assertIsNotDisplayed()
        compose.onNodeWithText("Newest reply").assertIsNotDisplayed()
    }

    @Test
    fun theHeaderSkipsPlaceholderTitles() {
        val items = listOf(TranscriptItem.UserMessage("u1", "\n  Fix the login race\nand add a test"))
        assertEquals("Live", headerTitle("Live", "Listed", items))
        assertEquals("Listed", headerTitle("New Session", "Listed", items))
        assertEquals("Fix the login race", headerTitle("New Session", "Untitled", items))
        assertEquals("Fix the login race", headerTitle(null, null, items))
        assertNull(headerTitle(" ", null, emptyList()))
        assertEquals("Listed", headerTitle("  NEW SESSION  ", "Listed", items))
        assertEquals("Fix the login race", headerTitle("Untitled ", " untitled", items))
        assertEquals("Listed", headerTitle("   ", "Listed", items))
    }

    @Test
    fun theSettingsChipsHoldTheirPlaceUntilTheSessionLoads() {
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val controller = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        compose.setContent { FactoryTheme { ChatScreen(controller, "Title", onBack = {}) } }
        compose.onAllNodesWithContentDescription("Loading session settings").assertCountEquals(2)
        controller.close()
    }

    @Test
    fun aFailedLoadDropsTheSettingsPlaceholders() {
        val broker = ApprovalsBroker()
        DaemonHarness(broker).use { daemons ->
            val connection = runBlocking { daemons.connect(ScriptedDaemon("[]", failLoads = 1)) }
            val controller = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
            runBlocking { controller.status.await { it is ChatStatus.Failed } }
            compose.setContent { FactoryTheme { ChatScreen(controller, "Title", onBack = {}) } }
            compose.onAllNodesWithContentDescription("Loading session settings").assertCountEquals(0)
            controller.close()
        }
    }

    @Test
    fun aLongDraftSurvivesRecreation() {
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val controller = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        val store = SessionDraftStore("acct-a")
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            FactoryTheme {
                CompositionLocalProvider(LocalSessionDraftStore provides store) {
                    ChatScreen(controller, "Title", onBack = {})
                }
            }
        }
        val draft = (1..400).joinToString(" ") { "word$it" } + "\n" + "x".repeat(2_000)
        compose.onNode(hasSetTextAction()).performTextInput(draft)
        assertEquals(draft, editableText())

        restoration.emulateSavedInstanceStateRestore()
        assertEquals(draft, editableText())
        controller.close()
    }

    @Test
    fun theCompressedNoticeDoesNotReturnAfterRecreation() {
        val broker = ApprovalsBroker()
        DaemonHarness(broker).use { daemons ->
            val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.compact_session" to """{"newSessionId":"$SESSION","removedCount":10}"""))
            val connection = runBlocking { daemons.connect(daemon) }
            val controller = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
            runBlocking { controller.status.await { it == ChatStatus.Ready } }
            val restoration = StateRestorationTester(compose)
            restoration.setContent { FactoryTheme { ChatScreen(controller, "Title", onBack = {}) } }
            compose.onNode(hasSetTextAction()).performTextReplacement("/compress")
            compose.onNodeWithContentDescription("Send").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText(COMPRESSED).fetchSemanticsNodes().isNotEmpty() }

            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText(COMPRESSED).assertDoesNotExist()
            controller.close()
        }
    }

    @Test
    fun aPdfOnAModelThatCannotReadPdfsDimsSendWithTheReason() = sendIsHeldForAPdf(""","supportsPDFs":false""")

    @Test
    fun aPdfOnAModelThatLeavesOutPdfSupportDimsSendAsTheDaemonSkipsIt() = sendIsHeldForAPdf("")

    private fun sendIsHeldForAPdf(pdfField: String) = withPdfAttached(pdfField) { daemon ->
        val reason = "GLM-5.3-Flash can't read PDFs. Remove them or pick another model."
        compose.onNodeWithText(reason).assertIsDisplayed()
        compose.onNode(hasContentDescription("Send") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, reason)).assertIsNotEnabled()
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitForIdle()
        assertEquals(0, daemon.calls.count { it.first == "daemon.add_user_message" })
    }

    @Test
    fun aPdfOnAModelThatReadsPdfsSends() {
        withPdfAttached(""","supportsPDFs":true""") { daemon ->
            assertEquals(0, compose.onAllNodesWithText("GLM-5.3-Flash can't read PDFs. Remove them or pick another model.").fetchSemanticsNodes().size)
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            compose.waitUntil(5_000) { daemon.calls.any { it.first == "daemon.add_user_message" } }
            val files = daemon.calls.first { it.first == "daemon.add_user_message" }.second.getValue("files").jsonArray
            assertEquals("application/pdf", files.single().jsonObject.getValue("mediaType").jsonPrimitive.content)
        }
    }

    @Test
    fun aTextFileOnAModelThatCannotReadPdfsSends() {
        withPdfAttached(""","supportsPDFs":false""", PickedFile("notes.txt", "text/plain", 5) { "notes".toByteArray() }) { daemon ->
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            compose.waitUntil(5_000) { daemon.calls.any { it.first == "daemon.add_user_message" } }
        }
    }

    @Test
    fun aLongDraftAndNoImagesOutrankNoPdfs() {
        assertEquals(SendBlock.Attaching, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, hasAttachments = true, attaching = true, tooLong = true, noPdfs = true))
        assertEquals(SendBlock.TooLong, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, hasAttachments = true, tooLong = true, noPdfs = true))
        assertEquals(SendBlock.NoImageSupport, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, hasAttachments = true, noImages = true, noPdfs = true))
    }

    @Test
    fun onlyAPdfDocumentCountsAsAPdf() {
        assertTrue(isPdf(Attachment.Document("a", "report.pdf", DocumentKind.Pdf, ByteArray(0))))
        assertFalse(isPdf(Attachment.Document("b", "notes.txt", DocumentKind.Text, ByteArray(0))))
        assertFalse(isPdf(Attachment.Image("c", ByteArray(0), 1, 1, ByteArray(0))))
    }

    /** A chat on m1, listed with [pdfField], with [file] attached and a question typed. */
    private fun withPdfAttached(
        pdfField: String,
        file: PickedFile = PickedFile("report.pdf", "application/pdf", 8) { "%PDF-1.1".toByteArray() },
        check: (ScriptedDaemon) -> Unit,
    ) {
        val broker = ApprovalsBroker()
        DaemonHarness(broker).use { daemons ->
            val models = """{"models":[{"id":"m1","displayName":"GLM-5.3-Flash","supportedReasoningEfforts":["low","high"]$pdfField}]}"""
            val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.list_models" to models))
            val controller = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })), syntheticCredentials, broker, scope)
            runBlocking { controller.status.await { it == ChatStatus.Ready } }
            runBlocking { controller.models.await { it.isNotEmpty() } }
            compose.setContent { FactoryTheme { ChatScreen(controller, "Title", onBack = {}) } }
            controller.attach(listOf(file))
            compose.waitUntil(5_000) { controller.draft.value.items.size == 1 && controller.draft.value.pending == 0 }
            compose.onNode(hasSetTextAction()).performTextReplacement("What is the title of the attached PDF?")
            compose.waitForIdle()
            check(daemon)
            controller.close()
        }
    }

    @Test
    fun unreachableLoadFailureShowsUnreachableCardWithoutBannerAndOpensSessionDetails() {
        val broker = ApprovalsBroker()
        val never = CountDownLatch(1)
        DaemonHarness(broker).use { daemons ->
            val daemon = ScriptedDaemon("[]")
            daemon.deferUntil = { method, _ -> if (method == "daemon.load_session") never else null }
            val controller = ChatController(
                "box",
                SESSION,
                MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })),
                syntheticCredentials,
                broker,
                scope,
                loadTimeout = 150.milliseconds,
            )
            try {
                runBlocking { controller.status.await { it is ChatStatus.Failed } }
                compose.setContent { FactoryTheme { ChatScreen(controller, "Title", onBack = {}) } }
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Can't reach your computer").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Can't reach your computer").assertIsDisplayed()
                compose.onAllNodesWithText("Retry").assertCountEquals(1)
                compose.onNodeWithText("Connection settings").performScrollTo().performClick()
                compose.waitUntil(5_000) { compose.onAllNodesWithText("SESSION ID").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("SESSION ID").assertIsDisplayed()
            } finally {
                never.countDown()
                controller.close()
            }
        }
    }

    @Test
    fun chatScreenWiresOnReconnectAndOnOpenSettingsWhenProvided() {
        val broker = ApprovalsBroker()
        val never = CountDownLatch(1)
        DaemonHarness(broker).use { daemons ->
            val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
            val controller = ChatController(
                "box",
                SESSION,
                connections,
                syntheticCredentials,
                broker,
                scope,
                loadTimeout = 150.milliseconds,
            )
            var reconnected = 0
            var openedSettings = 0
            try {
                compose.setContent {
                    FactoryTheme {
                        ChatScreen(
                            controller,
                            "Title",
                            onBack = {},
                            onReconnect = { reconnected++ },
                            onOpenSettings = { openedSettings++ },
                        )
                    }
                }
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Retry now").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Retry now").performClick()
                assertEquals(1, reconnected)

                val daemon = ScriptedDaemon("[]")
                daemon.deferUntil = { method, _ -> if (method == "daemon.load_session") never else null }
                connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Can't reach your computer").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Connection settings").performScrollTo().performClick()
                assertEquals(1, openedSettings)
                assertEquals(0, compose.onAllNodesWithText("SESSION ID").fetchSemanticsNodes().size)
            } finally {
                never.countDown()
                controller.close()
            }
        }
    }

    @Test
    fun pendingUserMessageShowsSendingWhileQueuedStripShowsOfflineOrOnlineQueuedCaption() {
        var offline by mutableStateOf(true)
        compose.setContent {
            FactoryTheme {
                androidx.compose.foundation.layout.Column {
                    TranscriptRow(TranscriptItem.UserMessage("u1", "In flight", pending = true))
                    QueuedStrip(listOf(QueuedMessage("q1", "Waiting in daemon queue")), offline = offline)
                }
            }
        }
        compose.onNodeWithText("Sending…").assertIsDisplayed()
        compose.onNodeWithText("Queued. Sends when you're back online").assertIsDisplayed()
        assertEquals(1, compose.onAllNodesWithText("Queued. Sends when you're back online").fetchSemanticsNodes().size)

        offline = false
        compose.waitForIdle()
        compose.onNodeWithText("Sending…").assertIsDisplayed()
        compose.onNodeWithText("Queued").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Queued. Sends when you're back online").fetchSemanticsNodes().size)
    }

    @Test
    fun expandingTallToolAndThinkingRowsNearTopKeepsHeadersVisible() {
        val longOutput = (1..60).joinToString("\n") { "output line $it" }
        val longThought = (1..60).joinToString("\n\n") { "Reasoning step $it with enough text to fill the panel." }
        val tool = TranscriptItem.ToolRun("t-tall", "Execute", "Execute", "cat big.log", ToolStatus.Done, result = longOutput)
        val thinking = TranscriptItem.Thinking("th-tall", "m1", longThought, streaming = false, durationMs = 4_000L)
        val items = messages(30) + tool + thinking + messages(5).mapIndexed { i, m -> m.copy(key = "tail-$i", text = "Tail $i") }
        showTranscript { items }
        compose.waitForIdle()

        val toolNode = compose.onNodeWithText("Execute cat big.log")
        val toolBefore = toolNode.getBoundsInRoot()
        assertTrue("expected tool header near top, was at ${toolBefore.top}", toolBefore.top >= 0.dp && toolBefore.top < 200.dp)
        toolNode.performClick()
        compose.waitForIdle()
        val toolAfter = toolNode.getBoundsInRoot()
        assertTrue("tool header pushed off top: before=${toolBefore.top}, after=${toolAfter.top}", toolAfter.top >= 0.dp)
        assertTrue(
            "tool header drifted on expand: before=${toolBefore.top}, after=${toolAfter.top}",
            kotlin.math.abs((toolAfter.top - toolBefore.top).value) < 4f,
        )

        toolNode.performClick()
        compose.waitForIdle()
        val toolCollapsed = toolNode.getBoundsInRoot()
        assertTrue(
            "tool header drifted on collapse: before=${toolBefore.top}, after=${toolCollapsed.top}",
            kotlin.math.abs((toolCollapsed.top - toolBefore.top).value) < 4f,
        )

        val thoughtNode = compose.onNodeWithText("Thought for 4s")
        val thoughtBefore = thoughtNode.getBoundsInRoot()
        assertTrue("expected thought header near top, was at ${thoughtBefore.top}", thoughtBefore.top >= 0.dp && thoughtBefore.top < 200.dp)
        thoughtNode.performClick()
        compose.waitForIdle()
        val thoughtAfter = thoughtNode.getBoundsInRoot()
        assertTrue("thought header pushed off top: before=${thoughtBefore.top}, after=${thoughtAfter.top}", thoughtAfter.top >= 0.dp)
        assertTrue(
            "thought header drifted on expand: before=${thoughtBefore.top}, after=${thoughtAfter.top}",
            kotlin.math.abs((thoughtAfter.top - thoughtBefore.top).value) < 4f,
        )
    }

    @Test
    fun expandingDisclosureNearBottomWithNewerMessagesBelowKeepsHeaderAndExpandedBodyVisible() {
        val longOutput = (1..40).joinToString("\n") { "bottom output line $it" }
        val longThought = (1..40).joinToString("\n\n") { "Bottom reasoning step $it with detail." }
        val tool = TranscriptItem.ToolRun("t-bottom", "Execute", "Execute", "cat tail.log", ToolStatus.Done, result = longOutput)
        val thinking = TranscriptItem.Thinking("th-bottom", "m-tail", longThought, streaming = false, durationMs = 3_000L)
        val tail = (0 until 8).map { TranscriptItem.UserMessage("tail-$it", "Newest $it") }
        val items = messages(25) + thinking + tool + tail
        showTranscript { items }
        compose.waitForIdle()

        val viewport = compose.onNodeWithTag(TRANSCRIPT_TAG).getBoundsInRoot()
        compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown(startY = 120f, endY = 460f, durationMillis = 400L) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Newest 7").assertCountEquals(0)

        val toolNode = compose.onNodeWithText("Execute cat tail.log")
        val toolBefore = toolNode.assertIsDisplayed().getBoundsInRoot()
        assertTrue(
            "expected tool header near viewport bottom with newer messages below: tool=$toolBefore viewport=$viewport",
            toolBefore.top > viewport.bottom - 120.dp && toolBefore.bottom <= viewport.bottom,
        )
        toolNode.performClick()
        compose.waitForIdle()

        val toolBounds = toolNode.getBoundsInRoot()
        val bodyBounds = compose.onNodeWithText("bottom output line 1", substring = true).assertIsDisplayed().getBoundsInRoot()
        assertTrue(
            "bottom tool header must stay inside viewport top and shift up: before=$toolBefore after=$toolBounds viewport=$viewport",
            toolBounds.top >= viewport.top && toolBounds.top < toolBefore.top - 100.dp,
        )
        assertTrue(
            "expanded tool body must stay visible inside viewport: header=$toolBounds body=$bodyBounds viewport=$viewport",
            bodyBounds.top >= toolBounds.bottom && bodyBounds.bottom <= viewport.bottom && (bodyBounds.bottom - bodyBounds.top) >= 200.dp,
        )

        toolNode.performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown(startY = 100f, endY = 410f, durationMillis = 1_200L) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Newest 7").assertCountEquals(0)

        val thoughtNode = compose.onNodeWithText("Thought for 3s")
        val thoughtBefore = thoughtNode.assertIsDisplayed().getBoundsInRoot()
        assertTrue(
            "expected thought header near viewport bottom with newer messages below: thought=$thoughtBefore viewport=$viewport",
            thoughtBefore.top > viewport.bottom - 160.dp && thoughtBefore.bottom <= viewport.bottom,
        )
        thoughtNode.performClick()
        compose.waitForIdle()

        val thoughtBounds = thoughtNode.getBoundsInRoot()
        val thoughtBodyBounds = compose.onNodeWithText("Bottom reasoning step 1 with detail.").assertIsDisplayed().getBoundsInRoot()
        assertTrue(
            "bottom thought header must stay inside viewport top and shift up: before=$thoughtBefore after=$thoughtBounds viewport=$viewport",
            thoughtBounds.top >= viewport.top && thoughtBounds.top < thoughtBefore.top - 80.dp,
        )
        assertTrue(
            "expanded thought body must stay visible inside viewport: header=$thoughtBounds body=$thoughtBodyBounds viewport=$viewport",
            thoughtBodyBounds.top >= thoughtBounds.bottom && thoughtBodyBounds.bottom <= viewport.bottom,
        )
    }

    @Test
    fun dragDuringActiveDisclosureExpansionCancelsAnchor() {
        val longOutput = (1..50).joinToString("\n") { "drag output line $it" }
        val tool = TranscriptItem.ToolRun("t-drag", "Execute", "Execute", "cat drag.log", ToolStatus.Done, result = longOutput)
        val tail = (0 until 6).map { TranscriptItem.UserMessage("tail-$it", "Tail $it") }
        val items = messages(25) + tool + tail
        showTranscript { items }
        compose.waitForIdle()

        val toolNode = compose.onNodeWithText("Execute cat drag.log")
        val preSwipeY = toolNode.assertIsDisplayed().getBoundsInRoot().top
        assertTrue("expected tool header in upper half before swipe, was $preSwipeY", preSwipeY >= 0.dp && preSwipeY < 320.dp)

        var postSwipeY = preSwipeY
        compose.mainClock.autoAdvance = false
        try {
            toolNode.performClick()
            compose.mainClock.advanceTimeBy(48L)
            compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown(startY = 360f, endY = 560f, durationMillis = 1_200L) }
            postSwipeY = toolNode.getBoundsInRoot().top
            compose.mainClock.advanceTimeBy(600L)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()

        val settledY = toolNode.getBoundsInRoot().top
        assertTrue("swipe should move header downward: pre=$preSwipeY post=$postSwipeY", postSwipeY > preSwipeY + 60.dp)
        assertTrue(
            "anchor should not pull header back toward pre-swipe Y: pre=$preSwipeY post=$postSwipeY settled=$settledY",
            settledY > preSwipeY + 60.dp && kotlin.math.abs((settledY - postSwipeY).value) < 24f,
        )
    }

    @Test
    fun rapidAlternatingDisclosureTapsSettleWithoutOscillation() {
        val longOutput = (1..40).joinToString("\n") { "run output line $it" }
        val toolA = TranscriptItem.ToolRun("t-a", "Execute", "Execute", "cmd alpha", ToolStatus.Done, result = longOutput)
        val toolB = TranscriptItem.ToolRun("t-b", "Execute", "Execute", "cmd beta", ToolStatus.Done, result = longOutput)
        val items = messages(30) + toolA + toolB + messages(4).mapIndexed { i, m -> m.copy(key = "tail-$i", text = "Tail $i") }
        showTranscript { items }
        compose.waitForIdle()

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Execute cmd alpha").performClick()
            compose.mainClock.advanceTimeBy(48L)
            compose.onNodeWithText("Execute cmd beta").performClick()
            compose.mainClock.advanceTimeBy(48L)
            compose.onNodeWithText("Execute cmd alpha").performClick()
            compose.mainClock.advanceTimeBy(600L)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()

        val betaHeader = compose.onNodeWithText("Execute cmd beta").assertIsDisplayed().getBoundsInRoot()
        assertTrue("second disclosure header stayed inside viewport: $betaHeader", betaHeader.top >= 0.dp && betaHeader.bottom <= 640.dp)
        val settledY = betaHeader.top
        compose.mainClock.advanceTimeBy(200L)
        compose.waitForIdle()
        val afterY = compose.onNodeWithText("Execute cmd beta").getBoundsInRoot().top
        assertTrue("disclosure kept oscillating after settling: before=$settledY after=$afterY", kotlin.math.abs((afterY - settledY).value) < 1f)
    }

    @Test
    fun jumpToLatestDuringActiveDisclosureExpansionIsNotUndoneByAnchor() {
        val longOutput = (1..50).joinToString("\n") { "scrollback line $it" }
        val tool = TranscriptItem.ToolRun("t-jump", "Execute", "Execute", "cat jump.log", ToolStatus.Done, result = longOutput)
        val tail = (0 until 12).map { TranscriptItem.UserMessage("tail-$it", "Newest $it") }
        val items = messages(20) + tool + tail
        showTranscript { items }
        compose.waitForIdle()

        compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown(startY = 120f, endY = 420f) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest").assertIsDisplayed()
        compose.onNodeWithText("Execute cat jump.log").assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Execute cat jump.log").performClick()
            compose.mainClock.advanceTimeBy(64L)
            compose.onNodeWithContentDescription("Jump to latest").performClick()
            compose.mainClock.advanceTimeBy(600L)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()

        compose.onNodeWithText("Newest 11").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Jump to latest").assertCountEquals(0)
    }

    @Test
    fun stoppedThinkingRowPreservesElapsedDuration() {
        var now = 10_000L
        var state by mutableStateOf(reduce(SessionState(), SessionEvent.ThinkingTextDelta("s1", "m1", 0, "Checking files"), nowMs = now))
        compose.setContent {
            CompositionLocalProvider(LocalThinkingClock provides { now }) {
                FactoryTheme { Box(Modifier.width(360.dp)) { TranscriptRow(state.items.filterIsInstance<TranscriptItem.Thinking>().single()) } }
            }
        }
        compose.onNodeWithText("Thinking").assertIsDisplayed()

        now += 4_000L
        compose.mainClock.advanceTimeBy(4_000L)
        compose.waitForIdle()
        compose.onNodeWithText("Thinking for 4s").assertIsDisplayed()

        now += 200L
        state = reduce(state, SessionEvent.AgentTurnCompleted("s1", "cancelled"), nowMs = now)
        compose.waitForIdle()
        compose.onNodeWithText("Thought for 4s").assertIsDisplayed()

        now += 10_000L
        compose.mainClock.advanceTimeBy(2_000L)
        compose.waitForIdle()
        compose.onNodeWithText("Thought for 4s").assertIsDisplayed()
    }

    @Test
    fun stoppedThinkingUnderOneSecondAndHistoricalThinkingShowPlainThought() {
        var now = 10_000L
        var shortState by mutableStateOf(reduce(SessionState(), SessionEvent.ThinkingTextDelta("s1", "m1", 0, "Quick"), nowMs = now))
        val historical = TranscriptItem.Thinking("th-hist", "m2", "Loaded from disk", streaming = false, durationMs = null)
        compose.setContent {
            CompositionLocalProvider(LocalThinkingClock provides { now }) {
                FactoryTheme {
                    Column(Modifier.width(360.dp)) {
                        TranscriptRow(shortState.items.single())
                        TranscriptRow(historical)
                    }
                }
            }
        }
        now += 400L
        shortState = reduce(shortState, SessionEvent.ThinkingTextComplete("s1", "m1", 0, durationMs = null), nowMs = now)
        compose.waitForIdle()
        compose.onAllNodesWithText("Thought").assertCountEquals(2)
    }

    @Test
    fun scrollingAwayAndReturningToThinkingRowPreservesStartAndFinalDuration() {
        var now = 10_000L
        var state by mutableStateOf(reduce(SessionState(items = messages(40)), SessionEvent.ThinkingTextDelta("s1", "m-live", 0, "Deep trace"), nowMs = now))
        compose.setContent {
            CompositionLocalProvider(LocalThinkingClock provides { now }) {
                FactoryTheme { Box(Modifier.size(360.dp, 640.dp)) { Transcript(state.transcript, showWorking = false, workingState = "thinking") } }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Thinking").assertIsDisplayed()

        repeat(4) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeDown() } }
        compose.waitForIdle()
        compose.onAllNodesWithText("Thinking", substring = true).assertCountEquals(0)

        now += 5_000L
        repeat(4) { compose.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeUp() } }
        compose.waitForIdle()
        compose.onNodeWithText("Thinking for 5s").assertIsDisplayed()

        now += 2_000L
        state = reduce(state, SessionEvent.AgentTurnCompleted("s1", "cancelled"), nowMs = now)
        compose.waitForIdle()
        compose.onNodeWithText("Thought for 7s").assertIsDisplayed()
    }

    @Test
    fun stoppingThinkingWhileChangesPaneIsOpenFreezesDurationAtStopTime() {
        var now = 10_000L
        val broker = ApprovalsBroker()
        DaemonHarness(broker).use { daemons ->
            val diff = """{"success":true,"data":{"diff":"","branch":"main","baseBranch":"main","unstagedFiles":[{"path":"A.kt","additions":1,"deletions":0,"status":"modified"}],"unstagedTotalAdditions":1,"unstagedTotalDeletions":0}}"""
            val daemon = ScriptedDaemon("[]", gitDiff = diff)
            val connection = runBlocking { daemons.connect(daemon) }
            val controller = ChatController(
                "box",
                SESSION,
                MutableStateFlow(mapOf(MachineId("box") to connection)),
                syntheticCredentials,
                broker,
                scope,
                thinkingClock = { now },
            )
            try {
                runBlocking { controller.status.await { it == ChatStatus.Ready } }
                compose.setContent {
                    val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
                    FactoryTheme(dark = true) {
                        CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                            Box(Modifier.size(841.dp, 673.dp)) {
                                ChatScreen(controller, "Thinking while Changes open", onBack = {})
                            }
                        }
                    }
                }
                compose.waitForIdle()

                daemon.notify("""{"type":"thinking_text_delta","messageId":"m-hide","blockIndex":0,"textDelta":"Inspecting diff"}""")
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Thinking").fetchSemanticsNodes().isNotEmpty() }

                compose.waitUntil(5_000) { compose.onAllNodesWithTag(TABLETOP_CHANGES_TAG).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag(TABLETOP_CHANGES_TAG).performClick()
                compose.waitForIdle()
                compose.onAllNodesWithText("Thinking", substring = true).assertCountEquals(0)

                now += 4_000L
                daemon.notify("""{"type":"agent_turn_completed","reason":"cancelled","turnId":"t-hide"}""")
                compose.waitUntil(5_000) {
                    controller.state.value.items.filterIsInstance<TranscriptItem.Thinking>().singleOrNull()?.streaming == false
                }

                now += 30_000L
                compose.onNodeWithText("Chat").performClick()
                compose.waitForIdle()
                compose.onNodeWithText("Thought for 4s").assertIsDisplayed()
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun scrollableToolOutputShowsBottomFadeOnlyWhenMoreContentLiesBelow() {
        val longOutput = (1..80).joinToString("\n") { "tool output line $it" }
        val longRun = TranscriptItem.ToolRun("t-long", "Execute", "Execute", "cat long.txt", ToolStatus.Done, result = longOutput)
        val shortRun = TranscriptItem.ToolRun("t-short", "Execute", "Execute", "echo hi", ToolStatus.Done, result = "hi")
        compose.setContent {
            FactoryTheme {
                Column(Modifier.size(360.dp, 800.dp)) {
                    TranscriptRow(shortRun)
                    TranscriptRow(longRun)
                }
            }
        }

        compose.onNodeWithText("Execute echo hi").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithTag(SCROLL_FADE_TAG, useUnmergedTree = true).assertCountEquals(0)

        compose.onNodeWithText("Execute cat long.txt").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithTag(SCROLL_FADE_TAG, useUnmergedTree = true).assertCountEquals(1)

        val scrollable = compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().last()
        scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, 10_000f)
        compose.waitForIdle()
        compose.onAllNodesWithTag(SCROLL_FADE_TAG, useUnmergedTree = true).assertCountEquals(0)
    }

    private fun editableText(): String = compose.onNode(hasSetTextAction()).fetchSemanticsNode()
        .config[SemanticsProperties.EditableText].text

    private companion object {
        const val COMPRESSED = "Compressed 10 messages."
    }
}
