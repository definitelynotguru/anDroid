package dev.parthd.android.chat.files

import dev.parthd.android.Loadable
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.dataOrNull
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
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
        runUntil("A's results") { files.state.value.search.dataOrNull == listOf("A.kt") }

        files.search("B")
        files.search("A")
        assertNull(files.state.value.search.dataOrNull)
        runUntil("A's results again") { files.state.value.search.dataOrNull == listOf("A.kt") }
    }

    @Test
    fun turningHiddenFilesOnAndOffBeforeTheSearchRunsStillAnswersIt() {
        val files = files()
        files.search("A")
        runUntil("A's results") { files.state.value.search.dataOrNull == listOf("A.kt") }

        files.showHidden(true)
        files.showHidden(false)
        assertNull(files.state.value.search.dataOrNull)
        runUntil("A's results again") { files.state.value.search.dataOrNull == listOf("A.kt") }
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
                while (files.state.value.search.dataOrNull == null && System.nanoTime() < landed) {
                    scheduler.runCurrent()
                    Thread.sleep(10)
                }
                underB = files.state.value
            }
        }
        try {
            files.search("B")
            assertEquals("B", underB?.query)
            assertNull(underB?.search?.dataOrNull)
            runUntil("B's results") { files.state.value.search.dataOrNull == listOf("B.kt") }
        } finally {
            watcher.cancel()
        }
    }

    @Test
    fun turningHiddenFilesOnAndOffBeforeTheTreeReloadsStillReloadsIt() {
        daemon.failing = setOf("daemon.list_files")
        daemon.answers = mapOf("daemon.list_files" to """{"files":["a.kt"]}""")
        val files = files()
        files.show(true)
        runUntil("the failed listing") { files.state.value.listing is Loadable.Failed }

        daemon.failing = emptySet()
        files.showHidden(true)
        files.showHidden(false)
        runUntil("the tree") { files.state.value.listing.dataOrNull != null }
        assertEquals(2, daemon.calls.count { it.first == "daemon.list_files" })
    }

    @Test
    fun failedTreeRefreshPreservesCachedListingAndRetryKeepsItVisibleWhileReloading() {
        daemon.answers = mapOf("daemon.list_files" to """{"files":["a.kt","b.kt"]}""")
        val files = files()
        files.show(true)
        runUntil("initial listing") { files.state.value.listing.dataOrNull?.tree?.files == setOf("a.kt", "b.kt") }

        daemon.failing = setOf("daemon.list_files")
        files.show(false)
        scheduler.runCurrent()
        files.show(true)
        runUntil("refresh error while preserving cached listing") {
            val listing = files.state.value.listing
            daemon.calls.count { it.first == "daemon.list_files" } >= 2 &&
                ((listing is Loadable.Content && !listing.refreshing && listing.refreshError != null) || listing is Loadable.Failed)
        }
        val afterFail = files.state.value.listing
        assertTrue("Expected cached Loadable.Content with refreshError, got $afterFail", afterFail is Loadable.Content)
        val failedContent = afterFail as Loadable.Content
        assertEquals(setOf("a.kt", "b.kt"), failedContent.data.tree.files)
        assertFalse(failedContent.refreshing)
        assertNotNull(failedContent.refreshError)

        val retryGate = CountDownLatch(1)
        val retryAsked = CountDownLatch(1)
        daemon.failing = emptySet()
        daemon.answers = mapOf("daemon.list_files" to """{"files":["a.kt","c.kt"]}""")
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.list_files") {
                retryAsked.countDown()
                retryGate
            } else {
                null
            }
        }
        files.retry()
        runUntil("retry call to start") { retryAsked.count == 0L }
        val duringRetry = files.state.value.listing
        assertTrue("Expected cached Loadable.Content while retrying, got $duringRetry", duringRetry is Loadable.Content)
        val retryingContent = duringRetry as Loadable.Content
        assertEquals(setOf("a.kt", "b.kt"), retryingContent.data.tree.files)
        assertTrue(retryingContent.refreshing)
        assertNull(retryingContent.refreshError)

        retryGate.countDown()
        runUntil("recovered listing") {
            val listing = files.state.value.listing
            listing is Loadable.Content && !listing.refreshing && listing.data.tree.files == setOf("a.kt", "c.kt")
        }
        assertNull((files.state.value.listing as Loadable.Content).refreshError)
    }

    @Test
    fun openDuringSpillRestoreDropsLateSpillResult() {
        daemon.answers = mapOf(
            "daemon.get_workspace_file_content" to """{"path":"b.kt","content":"val b = 2\n","byteLength":10,"isBinary":false,"fingerprint":"fp-b"}""",
        )
        val files = files()
        val gate = CompletableDeferred<SavedOpenFile?>()
        var finished = false
        files.restoreSpill("a.kt", load = { gate.await() }, onFinished = { finished = true })
        scheduler.runCurrent()

        files.open("b.kt")
        gate.complete(SavedOpenFile("a.kt", editing = true, originalContent = "val a = 1\n", fingerprint = "fp-a", draft = "edited a\n"))
        runUntil("b.kt to load and restore to finish") {
            ShadowLooper.idleMainLooper()
            finished && files.state.value.open?.view is FileView.Text
        }

        assertEquals("b.kt", files.state.value.open?.path)
        assertFalse("late spill must not put the newly opened file into edit mode", files.state.value.open?.editing == true)
    }

    @Test
    fun closeEditorDuringSpillRestoreHoldsPromptInsteadOfSilentlyDroppingTheDraft() {
        val files = files()
        val gate = CompletableDeferred<SavedOpenFile?>()
        var finished = false
        files.restoreSpill("a.kt", load = { gate.await() }, onFinished = { finished = true })
        scheduler.runCurrent()

        assertTrue("restoring spill marks open file as editing so viewer Back is hidden", files.state.value.open?.editing == true)
        files.closeEditor()
        assertNotNull("closeEditor during spill restore holds the confirmation prompt", files.state.value.leave)
        assertFalse("restore must not be cancelled before the user discards", finished)

        gate.complete(SavedOpenFile("a.kt", editing = true, originalContent = "val a = 1\n", fingerprint = "fp-a", draft = "edited a\n"))
        runUntil("restored draft to land") {
            ShadowLooper.idleMainLooper()
            finished && files.state.value.open?.view is FileView.Text
        }
        assertEquals("edited a\n", files.editor.text.toString())
        assertNotNull("dirty restored draft keeps the confirmation prompt open", files.state.value.leave)
    }

    @Test
    fun discardDuringSpillRestoreCancelsRestoreAndLoadsTheCleanFile() {
        daemon.answers = mapOf(
            "daemon.get_workspace_file_content" to """{"path":"a.kt","content":"val clean = 1\n","byteLength":14,"isBinary":false,"fingerprint":"fp-a"}""",
        )
        val files = files()
        val gate = CompletableDeferred<SavedOpenFile?>()
        var finished = false
        files.restoreSpill("a.kt", load = { gate.await() }, onFinished = { finished = true })
        scheduler.runCurrent()

        files.closeEditor()
        assertNotNull(files.state.value.leave)
        files.discardAndLeave()
        gate.complete(SavedOpenFile("a.kt", editing = true, originalContent = "val a = 1\n", fingerprint = "fp-a", draft = "edited a\n"))
        runUntil("clean file loaded after discard") {
            ShadowLooper.idleMainLooper()
            finished && files.state.value.open?.view == FileView.Text("val clean = 1\n", "fp-a")
        }
        assertFalse(files.state.value.open?.editing == true)
        assertNull(files.state.value.leave)
    }

    @Test
    fun staleOpenDoesNotCancelReadStartedByReconnect() {
        daemon.answers = mapOf(
            "daemon.get_workspace_file_content" to """{"path":"a.kt","content":"val a = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-a"}""",
        )
        val ready = MutableStateFlow(false)
        val connection = runBlocking { daemons.connect(daemon).connection }
        val files = FilesController(SESSION, { connection }, ready, scope)
        scheduler.runCurrent()

        var reconnected = false
        val watcher = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).launch {
            files.state.collect { state ->
                if (state.open?.path == "a.kt" && !reconnected) {
                    reconnected = true
                    ready.value = true
                    scheduler.runCurrent()
                }
            }
        }
        try {
            files.open("a.kt")
            assertTrue("expected reconnect to run before open() registered its read", reconnected)
            runUntil("a.kt to load via readAgain") { files.state.value.open?.view == FileView.Text("val a = 1\n", "fp-a") }
        } finally {
            watcher.cancel()
        }
    }

    @Test
    fun staleTreeListingDoesNotCancelNewerTreesFolderLoads() {
        val folderGate = CountDownLatch(1)
        val folderAsked = CountDownLatch(1)
        val oldFolderGate = CountDownLatch(1)
        val oldFolderAsked = CountDownLatch(1)
        val treeDaemon = ScriptedDaemon(
            "[]",
            answerFor = { method, params ->
                if (method != "daemon.list_files") return@ScriptedDaemon null
                val path = params["path"]?.jsonPrimitive?.content
                val showHidden = params["showHidden"]?.jsonPrimitive?.booleanOrNull == true
                when {
                    path == null && !showHidden -> """{"files":["src/a.kt"],"truncated":true,"totalFiles":2}"""
                    path == null && showHidden -> """{"files":["src/h.kt"],"truncated":true,"totalFiles":2}"""
                    path == "src" && !showHidden -> """{"files":["src/a.kt","src/stale.kt"]}"""
                    path == "src" && showHidden -> """{"files":["src/h.kt","src/extra.kt"]}"""
                    else -> """{"files":[]}"""
                }
            },
        )
        treeDaemon.deferUntil = { method, params ->
            if (method == "daemon.list_files" && params["path"]?.jsonPrimitive?.content == "src") {
                if (params["showHidden"]?.jsonPrimitive?.booleanOrNull == true) {
                    folderAsked.countDown()
                    folderGate
                } else {
                    oldFolderAsked.countDown()
                    oldFolderGate
                }
            } else {
                null
            }
        }
        val connection = runBlocking { daemons.connect(treeDaemon).connection }
        val files = FilesController(SESSION, { connection }, MutableStateFlow(true), scope)
        files.toggle("src")
        files.show(true)
        runUntil("old tree folder load to start") { oldFolderAsked.count == 0L }

        files.showHidden(true)
        runUntil("new tree folder load to start") { folderAsked.count == 0L }
        oldFolderGate.countDown()
        folderGate.countDown()
        runUntil("newer tree folder contents to land") {
            files.state.value.listing.dataOrNull?.tree?.files?.contains("src/extra.kt") == true
        }
        val paths = files.state.value.listing.dataOrNull!!.tree.files
        assertTrue(paths.contains("src/extra.kt"))
        assertFalse(paths.contains("src/stale.kt"))
        val folderCallsBeforeToggle = treeDaemon.calls.count { it.first == "daemon.list_files" && it.second["path"]?.jsonPrimitive?.content == "src" }
        files.toggle("src")
        files.toggle("src")
        scheduler.runCurrent()
        assertEquals(
            folderCallsBeforeToggle,
            treeDaemon.calls.count { it.first == "daemon.list_files" && it.second["path"]?.jsonPrimitive?.content == "src" },
        )
    }

    private fun files(): FilesController {
        val connection = runBlocking { daemons.connect(daemon).connection }
        return FilesController(SESSION, { connection }, MutableStateFlow(true), scope)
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
