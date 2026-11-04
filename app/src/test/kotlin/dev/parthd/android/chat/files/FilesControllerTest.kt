package dev.parthd.android.chat.files

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch

/** The Files controller on a paused dispatcher, so several changes can land before its collectors run. */
@RunWith(RobolectricTestRunner::class)
class FilesControllerTest {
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
        assertNull(files(editing, drafts).state.value.open)
    }

    private class KeptDrafts : FileDrafts {
        @Volatile var kept: FileDraft? = null

        override fun read() = kept

        override fun write(draft: FileDraft?) {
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
        while (!done()) {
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
            if (done()) return
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }
}
