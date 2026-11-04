package dev.parthd.android.chat.files

import android.os.Looper
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The Files controller on a paused dispatcher, so several changes can land before its collectors run. */
@RunWith(RobolectricTestRunner::class)
class FilesControllerTest {
    @get:Rule val folder = TemporaryFolder()

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
    private val daemons = DaemonHarness(ApprovalsBroker())
    private val daemon = ScriptedDaemon(
        "[]",
        answerFor = { method, params ->
            if (method == "daemon.search_files") """{"files":["${params.getValue("query").jsonPrimitive.content}.kt"]}""" else null
        },
    )

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun aSearchForAnotherQueryAndBackToTheFirstStillAnswersTheFirst() {
        val files = files()
        files.search("A")
        runUntil("A's results") { files.state.value.results == listOf("A.kt") }

        files.search("B")
        files.search("A")
        assertNull(files.state.value.results)
        runUntil("A's results again") { files.state.value.results == listOf("A.kt") }
    }

    @Test
    fun turningHiddenFilesOnAndOffBeforeTheSearchRunsStillAnswersIt() {
        val files = files()
        files.search("A")
        runUntil("A's results") { files.state.value.results == listOf("A.kt") }

        files.showHidden(true)
        files.showHidden(false)
        assertNull(files.state.value.results)
        runUntil("A's results again") { files.state.value.results == listOf("A.kt") }
        val asked = daemon.calls.filter { it.first == "daemon.search_files" }.map { it.second["showHidden"]?.jsonPrimitive?.booleanOrNull }
        assertEquals(false, asked.last())
    }

    @Test
    fun anAnswerForTheQueryBeforeIsNotShownUnderTheNewQuery() {
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, params -> held.takeIf { method == "daemon.search_files" && params["query"]?.jsonPrimitive?.content == "A" } }
        val files = files()
        files.search("A")
        scheduler.runCurrent()
        scheduler.advanceTimeBy(FilesController.SEARCH_DELAY_MS)
        scheduler.runCurrent()
        val deadline = System.nanoTime() + 5_000_000_000
        while (daemon.calls.none { it.first == "daemon.search_files" }) {
            check(System.nanoTime() < deadline) { "timed out waiting for A's search" }
            Thread.sleep(10)
        }

        // Lands A's answer while the state already shows query B, before B's search is numbered.
        var underB: FilesState? = null
        val watcher = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).launch {
            files.state.collect { state ->
                if (state.query != "B" || underB != null) return@collect
                held.countDown()
                val landed = System.nanoTime() + 2_000_000_000
                while (files.state.value.results == null && System.nanoTime() < landed) {
                    scheduler.runCurrent()
                    Thread.sleep(10)
                }
                underB = files.state.value
            }
        }
        try {
            files.search("B")
            assertEquals("B", underB?.query)
            assertNull(underB?.results)
            runUntil("B's results") { files.state.value.results == listOf("B.kt") }
        } finally {
            watcher.cancel()
        }
    }
    @Test
    fun anUnsavedEditKeptWhenTheAppStopsComesBackInTheNextProcessOnTheReadItStartedFrom() {
        val drafts = KeptDrafts()
        val editing = editingDaemon()
        val first = files(editing, drafts)
        first.open("a.kt")
        runUntil("the read") { first.state.value.open?.view is FileView.Text }
        first.edit()
        first.editor.setTextAndPlaceCursorAtEnd("new text")
        first.keepDraft()
        waitFor("the kept draft") { drafts.kept != null }
        assertEquals(FileDraft("a.kt", "new text", "old text", "f1"), drafts.kept)

        val next = files(editing, drafts)
        waitFor("the restored draft") { next.state.value.open != null }
        assertEquals(OpenFile("a.kt", FileView.Text("old text", "f1"), editing = true), next.state.value.open)
        assertEquals("new text", next.editor.text.toString())
        runUntil("the connection") { !next.state.value.offline }
        next.save()
        runUntil("the save") { next.state.value.open?.editing == false }
        val write = editing.calls.last { it.first == "daemon.write_workspace_file_content" }.second
        assertEquals("new text", write["content"]?.jsonPrimitive?.content)
        assertEquals("f1", write["baseFingerprint"]?.jsonPrimitive?.content)
        waitFor("the draft forgotten") { drafts.kept == null }
    }

    @Test
    fun aDroppedEditLeavesNoDraftForTheNextProcess() {
        val drafts = KeptDrafts()
        val editing = editingDaemon()
        val first = files(editing, drafts)
        first.open("a.kt")
        runUntil("the read") { first.state.value.open?.view is FileView.Text }
        first.edit()
        first.editor.setTextAndPlaceCursorAtEnd("new text")
        first.keepDraft()
        waitFor("the kept draft") { drafts.kept != null }

        first.cancelEdit()
        waitFor("the draft forgotten") { drafts.kept == null }
        val next = files(editing, drafts)
        waitFor("the second read") { drafts.reads == 2 }
        assertNull(next.state.value.open)
    }

    @Test
    fun aKeptDraftIsReadOffTheMainThread() {
        val drafts = KeptDrafts()
        drafts.kept = FileDraft("a.kt", "new text", "old text", "f1")
        val files = files(editingDaemon(), drafts)
        waitFor("the restored draft") { files.state.value.open != null }

        assertNotEquals(Looper.getMainLooper().thread, drafts.readOn)
        assertEquals("new text", files.editor.text.toString())
    }

    @Test
    fun aDiscardQueuedJustBeforeTheChatClosesStillForgetsTheDraft() {
        val drafts = KeptDrafts()
        val chat = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val connection = runBlocking { daemons.connect(editingDaemon()) }
        val files = FilesController(SESSION, { connection }, MutableStateFlow(true), chat, drafts = drafts)
        files.open("a.kt")
        runUntil("the read") { files.state.value.open?.view is FileView.Text }
        files.edit()
        files.editor.setTextAndPlaceCursorAtEnd("new text")
        val release = drafts.holdWrites()
        files.keepDraft()
        assertTrue("the draft write started", drafts.writing.await(5, TimeUnit.SECONDS))

        files.cancelEdit()
        chat.cancel()
        release.countDown()
        waitFor("the draft forgotten") { drafts.kept == null }
    }

    @Test
    fun signingOutLeavesNoFileDraftForTheNextAccount() {
        val dir = folder.newFolder("file-drafts")
        FileDraftStore(dir, "box", "s2").write(FileDraft("b.kt", "theirs", "old", "f0"))
        val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val connections = MutableStateFlow(mapOf("box" to runBlocking { daemons.connect(editingDaemon()) }))
            val chats = ChatSessions(
                chatScope,
                connections,
                syntheticCredentials,
                ApprovalsBroker(),
                fileDrafts = { machineId, sessionId -> FileDraftStore(dir, machineId, sessionId) },
                clearFileDrafts = { dir.deleteRecursively() },
            )
            val chat = chats.open("box", SESSION)
            runBlocking { chat.status.await { it == ChatStatus.Ready } }
            chat.files.open("a.kt")
            waitFor("the read") { chat.files.state.value.open?.view is FileView.Text }
            chat.files.edit()
            chat.files.editor.setTextAndPlaceCursorAtEnd("new text")
            chat.files.keepDraft()

            runBlocking { chats.clearWhenSignedOut(flowOf(false)) }
            assertEquals(emptyList<String>(), dir.walk().filter { it.isFile }.map { it.name }.toList())
        } finally {
            chatScope.cancel()
        }
    }

    private class KeptDrafts : FileDrafts {
        @Volatile var kept: FileDraft? = null
        @Volatile var readOn: Thread? = null
        @Volatile var reads = 0
        val writing = CountDownLatch(1)
        @Volatile private var held: CountDownLatch? = null

        /** Holds each write until the latch it returns counts down. */
        fun holdWrites() = CountDownLatch(1).also { held = it }

        override fun read(): FileDraft? {
            readOn = Thread.currentThread()
            reads++
            return kept
        }

        override fun write(draft: FileDraft?) {
            writing.countDown()
            held?.await(5, TimeUnit.SECONDS)
            kept = draft
        }
    }

    private fun editingDaemon() = ScriptedDaemon(
        "[]",
        answers = mapOf(
            "daemon.get_workspace_file_content" to """{"content":"old text","byteLength":8,"fingerprint":"f1"}""",
            "daemon.write_workspace_file_content" to """{"byteLength":8,"fingerprint":"f2"}""",
        ),
    )

    private fun waitFor(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun turningHiddenFilesOnAndOffBeforeTheTreeReloadsStillReloadsIt() {
        daemon.failing = setOf("daemon.list_files")
        daemon.answers = mapOf("daemon.list_files" to """{"files":["a.kt"]}""")
        val files = files()
        files.show(true)
        runUntil("the failed listing") { files.state.value.listFailed }

        daemon.failing = emptySet()
        files.showHidden(true)
        files.showHidden(false)
        runUntil("the tree") { files.state.value.tree != null }
        assertEquals(2, daemon.calls.count { it.first == "daemon.list_files" })
    }

    private fun files(daemon: ScriptedDaemon = this.daemon, drafts: FileDrafts = FileDrafts.None): FilesController {
        val connection = runBlocking { daemons.connect(daemon) }
        return FilesController(SESSION, { connection }, MutableStateFlow(true), scope, drafts = drafts)
    }

    /**
     * Runs the paused dispatcher through the search delay, then until [done]. Time moves only once,
     * so the call's own timeout never runs out while the reply is on its way back over the socket.
     */
    private fun runUntil(what: String, done: () -> Boolean) {
        scheduler.runCurrent()
        scheduler.advanceTimeBy(FilesController.SEARCH_DELAY_MS)
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }
}
