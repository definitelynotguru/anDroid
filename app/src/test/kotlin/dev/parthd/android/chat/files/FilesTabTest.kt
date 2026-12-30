package dev.parthd.android.chat.files

import dev.parthd.android.Loadable
import dev.parthd.android.MachineId
import dev.parthd.android.dataOrNull

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.closePanel
import dev.parthd.android.chat.showPanel
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import dev.parthd.android.screens.saveShot
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.OpenSession
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.Screen
import dev.parthd.android.SIDEBAR_TAG
import dev.parthd.android.SessionKey
import dev.parthd.android.SidebarState
import dev.parthd.android.requestSessionRowArchive
import dev.parthd.android.WindowClass
import dev.parthd.android.onSameMachine
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.RewindGate
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionActionError
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachineSheet
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.PermissionAnswer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
class FilesTabTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()

    /** The files on the scripted machine's disk, by workspace path. */
    private val disk = ConcurrentHashMap(mapOf("src/hello.kt" to "fun main() {}\n", "README.md" to "# probe\n", "docs/a.md" to "# a\n", "src/deep/deeper/x.py" to "print(1)\n"))
    private var listing = """{"files":["src/deep/deeper/x.py","src/hello.kt","docs/a.md","README.md"],"totalFiles":4,"truncated":false}"""
    /** The root listing asked with showHidden, when it differs from [listing]. */
    private var hiddenListing: String? = null
    private var folderListing: (String) -> String = { """{"files":[],"totalFiles":0,"truncated":false}""" }
    private var searchAnswer = """{"files":["src/hello.kt"],"totalFiles":4}"""
    private val sizes = ConcurrentHashMap<String, Long>()

    /** Sizes the full read reports, for a file that grew after its metadataOnly read. */
    private val fullSizes = ConcurrentHashMap<String, Long>()
    private val binaries = mutableSetOf<String>()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    @Test
    fun nothingIsListedUntilTheTabOpensAndEachOpeningListsAgain() {
        val daemon = openChat()
        Thread.sleep(QUIET_MS)
        assertEquals(0, calls(daemon, "daemon.list_files").size)

        compose.showPanel("Files")
        awaitCalls(daemon, "daemon.list_files", 1)
        awaitText("README.md")
        compose.closePanel()
        compose.showPanel("Files")
        awaitCalls(daemon, "daemon.list_files", 2)
        Thread.sleep(QUIET_MS)
        assertEquals(2, calls(daemon, "daemon.list_files").size)
        assertNull(calls(daemon, "daemon.list_files")[0]["path"])
    }

    @Test
    fun theTreeShowsFoldersFirstAndATapOpensAFolder() {
        openFiles()
        awaitText("README.md")
        assertTrue(compose.onAllNodesWithText("hello.kt").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("src").performClick()
        awaitText("hello.kt")
        compose.onNodeWithText("deep").assertIsDisplayed()
        compose.onNodeWithText("src").performClick()
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("hello.kt").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun projectFolderNameAndMissingCwdFallbackToFilesHeader() {
        assertEquals("Files", projectFolderName(null, "Files"))
        assertEquals("Files", projectFolderName("   ", "Files"))
        assertEquals("Files", projectFolderName("/", "Files"))
        assertEquals("repo", projectFolderName("/work/repo/", "Files"))

        val daemon = scripted()
        val connection = runBlocking { daemons.connect(daemon).connection }
        val folder = MutableStateFlow<String?>(null)
        val controller = FilesController(SESSION, { connection }, MutableStateFlow(true), scope, folder = folder)
        controller.show(true)
        runBlocking { controller.state.await { it.listing.dataOrNull != null } }
        compose.setContent { FactoryTheme { FilesPane(controller, GitMarks.None) } }
        awaitText("Files")
        compose.onNodeWithText("Files").assertIsDisplayed()

        // A folder arriving after FilesController starts still updates state.cwd and the header live.
        folder.value = "/work/repo"
        runBlocking { controller.state.await { it.cwd == "/work/repo" } }
        awaitText("repo")
        compose.onNodeWithText("repo").assertIsDisplayed()
    }

    @Test
    fun clearSearchButtonEmptiesTheFieldAndRestoresTheTree() {
        openFiles()
        awaitText("README.md")
        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextInput("zzz")
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Clear search").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithContentDescription("Clear search").fetchSemanticsNodes().isEmpty())
        assertEquals("", chat.files.searchField.text.toString())
        awaitText("README.md")
        compose.onNodeWithText("src").assertIsDisplayed()
    }

    @Test
    fun aFailedListingAndAnEmptyWorkspaceUseDesktopsCopy() {
        val daemon = openChat(daemon = scripted().apply { failing = setOf("daemon.list_files") })
        compose.showPanel("Files")
        awaitText("Could not load workspace files.")

        daemon.failing = emptySet()
        listing = """{"files":[],"totalFiles":0,"truncated":false}"""
        compose.closePanel()
        compose.showPanel("Files")
        awaitText("No files in this workspace.")
    }

    @Test
    fun aFailedListingOffersRetryThatListsAgain() {
        val daemon = openChat(daemon = scripted().apply { failing = setOf("daemon.list_files") })
        compose.showPanel("Files")
        awaitText("Could not load workspace files.")
        daemon.failing = emptySet()
        compose.onNodeWithText("Retry").performClick()
        awaitText("README.md")
    }

    @Test
    fun aFailedRefreshKeepsCachedTreeVisibleWithRetryBannerAndRecovers() {
        val daemon = openFiles()
        awaitText("README.md")
        daemon.failing = setOf("daemon.list_files")
        compose.closePanel()
        compose.showPanel("Files")
        awaitText("Could not load workspace files.")
        compose.onNodeWithText("README.md").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()

        daemon.failing = emptySet()
        listing = """{"files":["README.md","updated.md"],"totalFiles":2,"truncated":false}"""
        compose.onNodeWithText("Retry").performClick()
        awaitText("updated.md")
        assertTrue(compose.onAllNodesWithText("Could not load workspace files.").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun aFailedSearchOffersRetryThatSearchesAgain() {
        val daemon = openFiles()
        awaitText("README.md")
        daemon.failing = setOf("daemon.search_files")
        compose.onNodeWithText("Search files…").performTextInput("hel")
        awaitText("Could not load workspace files.")
        daemon.failing = emptySet()
        compose.onNodeWithText("Retry").performClick()
        awaitText("src/hello.kt")
    }

    @Test
    fun aSearchTypedOfflineSaysSoInPlaceOfTheSpinner() {
        val daemon = openFiles()
        awaitText("README.md")
        disconnect()
        compose.onNodeWithText("Search files…").performTextInput("hel")
        awaitText("Offline. Reconnect to see files.")
        reconnect(daemon)
        awaitText("src/hello.kt")
    }

    @Test
    fun aFailedListingThatGoesOfflineSaysSoInPlaceOfRetry() {
        val daemon = openFiles()
        awaitText("README.md")
        daemon.failing = setOf("daemon.list_files")
        compose.closePanel()
        compose.showPanel("Files")
        awaitText("Could not load workspace files.")
        disconnect()
        awaitText("Offline. Reconnect to see files.")
        daemon.failing = emptySet()
        reconnect(daemon)
        awaitText("README.md")
    }

    @Test
    fun theTabOpenedOfflineSaysSoInPlaceOfTheSpinnerAndListsOnceConnected() {
        val daemon = openChat()
        disconnect()
        compose.showPanel("Files")
        awaitText("Offline. Reconnect to see files.")
        reconnect(daemon)
        awaitText("README.md")
    }

    @Test
    fun disconnectingAfterLoadingKeepsCachedSearchAndTreeVisible() {
        openFiles()
        awaitText("README.md")
        compose.onNodeWithText("Search files…").performTextInput("hel")
        awaitText("src/hello.kt")

        disconnect()
        compose.waitForIdle()
        compose.onNodeWithText("src/hello.kt").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText("Offline. Reconnect to see files.").fetchSemanticsNodes().isEmpty())

        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextReplacement("")
        compose.waitForIdle()
        compose.onNodeWithText("README.md").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText("Offline. Reconnect to see files.").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun leavingTheTabAndComingStraightBackListsAgain() {
        val daemon = openFiles()
        awaitText("README.md")
        listing = """{"files":["new.md"],"totalFiles":1,"truncated":false}"""
        compose.runOnUiThread {
            chat.files.show(false)
            chat.files.show(true)
        }
        awaitCalls(daemon, "daemon.list_files", 2)
        awaitText("new.md")
    }

    @Test
    fun aListingCutShortSaysSoAndATapListsThatFolder() {
        listing = """{"files":["big/a.txt","top.txt"],"totalFiles":30000,"truncated":true}"""
        folderListing = { path -> if (path == "big") """{"files":["big/a.txt","big/more/b.txt"],"totalFiles":2,"truncated":false}""" else """{"files":[]}""" }
        val daemon = openFiles()
        awaitText("Showing 2 of 30,000 files. Search to find the rest.")
        compose.onNodeWithText("big").performClick()
        awaitCalls(daemon, "daemon.list_files", 2)
        assertEquals("big", calls(daemon, "daemon.list_files")[1]["path"]?.jsonPrimitive?.content)
        awaitText("more")
    }

    @Test
    fun aFailedFolderSublistingIsRetriedOnTheNextExpand() {
        listing = """{"files":["big/a.txt","top.txt"],"totalFiles":30000,"truncated":true}"""
        folderListing = { path -> if (path == "big") """{"files":["big/a.txt","big/more/b.txt"],"totalFiles":2,"truncated":false}""" else """{"files":[]}""" }
        val daemon = openFiles()
        awaitText("big")

        daemon.failing = setOf("daemon.list_files")
        compose.onNodeWithText("big").performClick()
        awaitCalls(daemon, "daemon.list_files", 2)
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("more").fetchSemanticsNodes().isEmpty())

        daemon.failing = emptySet()
        compose.onNodeWithText("big").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("big").performClick()
        awaitCalls(daemon, "daemon.list_files", 3)
        awaitText("more")
    }

    @Test
    fun aTruncatedListingWithoutATotalSaysShowingTheFirstFiles() {
        listing = """{"files":["big/a.txt","top.txt"],"truncated":true}"""
        openFiles()
        awaitText("Showing the first 2 files. Search to find the rest.")
        assertTrue(compose.onAllNodesWithText("Showing 2 of 2 files. Search to find the rest.").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun aTruncatedListingWhoseTotalMatchesShownSaysShowingTheFirstFiles() {
        listing = """{"files":["big/a.txt","top.txt"],"totalFiles":2,"truncated":true}"""
        openFiles()
        awaitText("Showing the first 2 files. Search to find the rest.")
        assertTrue(compose.onAllNodesWithText("Showing 2 of 2 files. Search to find the rest.").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun aReloadOfACutShortListingListsTheOpenFoldersAgain() {
        listing = """{"files":["big/a.txt","top.txt"],"totalFiles":30000,"truncated":true}"""
        folderListing = { path -> if (path == "big") """{"files":["big/a.txt","big/more/b.txt"],"totalFiles":2,"truncated":false}""" else """{"files":[]}""" }
        val daemon = openFiles()
        awaitText("big")
        compose.onNodeWithText("big").performClick()
        awaitText("more")
        compose.closePanel()
        compose.showPanel("Files")
        awaitCalls(daemon, "daemon.list_files", 4)
        assertEquals(listOf(null, "big", null, "big"), calls(daemon, "daemon.list_files").map { it["path"]?.jsonPrimitive?.content })
        awaitText("more")
    }

    @Test
    fun aRootFileNamedTruncatedDrawsBesideTheNote() {
        listing = """{"files":["truncated","top.txt"],"totalFiles":30000,"truncated":true}"""
        openFiles()
        awaitText("Showing 2 of 30,000 files. Search to find the rest.")
        compose.onNodeWithText("truncated").assertIsDisplayed()
        compose.onNodeWithText("top.txt").assertIsDisplayed()
    }

    @Test
    fun theTreeListsAgainAfterAReconnectWhileItShows() {
        val daemon = openFiles()
        awaitText("README.md")
        connections.value = emptyMap()
        runBlocking { chat.status.await { it != ChatStatus.Ready } }
        listing = """{"files":["new.md"],"totalFiles":1,"truncated":false}"""
        connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })
        awaitCalls(daemon, "daemon.list_files", 2)
        awaitText("new.md")
    }

    @Test
    fun searchAsksTheDaemonFor200AndATapOpensTheFile() {
        val daemon = openFiles()
        awaitText("README.md")
        compose.onNodeWithText("Search files…").performTextInput("hel")
        awaitCalls(daemon, "daemon.search_files", 1)
        val search = calls(daemon, "daemon.search_files").last()
        assertEquals("hel", search["query"]?.jsonPrimitive?.content)
        assertEquals(200, search["maxResults"]?.jsonPrimitive?.intOrNull)
        awaitText("src/hello.kt")
        compose.onNodeWithText("src/hello.kt").performClick()
        awaitText("fun main() {}")
        compose.onNodeWithText("1").assertIsDisplayed()
    }

    @Test
    fun aFolderResultOpensItInTheTreeAndNoResultsSaySo() {
        searchAnswer = """{"files":["src/deep/"],"totalFiles":4}"""
        openFiles()
        awaitText("README.md")
        compose.onNodeWithText("Search files…").performTextInput("deep")
        awaitText("src/deep/")
        compose.onNodeWithText("src/deep/").performClick()
        awaitText("deeper")
        compose.onNodeWithText("hello.kt").assertIsDisplayed()

        searchAnswer = """{"files":[],"totalFiles":4}"""
        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextReplacement("zzz")
        awaitText("No matching files")
    }

    @Test
    fun aFailedSearchSaysTheFilesCouldNotLoad() {
        val daemon = openFiles()
        awaitText("README.md")
        daemon.failing = setOf("daemon.search_files")
        compose.onNodeWithText("Search files…").performTextInput("x")
        awaitText("Could not load workspace files.")
    }

    @Test
    fun theViewerNumbersEachLineAndBackReturnsToTheTree() {
        disk["src/hello.kt"] = "fun main() {\n    println(1)\n}\n"
        openFile()
        awaitText("    println(1)")
        compose.onNodeWithText("2").assertIsDisplayed()
        compose.onNodeWithText("3").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText("4").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("src/hello.kt").assertIsDisplayed()
        compose.onNodeWithContentDescriptionText("Back to files").performClick()
        awaitText("README.md")
    }

    @Test
    fun aBinaryFileAndAFileOver1MBAreNotShown() {
        binaries += "README.md"
        sizes["docs/a.md"] = 1_000_001
        val daemon = openFiles()
        awaitText("README.md")
        compose.onNodeWithText("README.md").performClick()
        awaitText("This is a binary file and cannot be edited here.")
        compose.onNodeWithContentDescriptionText("Back to files").performClick()
        compose.onNodeWithText("docs").performClick()
        awaitText("a.md")
        compose.onNodeWithText("a.md").performClick()
        awaitText("This file is too large to preview")
        val reads = calls(daemon, "daemon.get_workspace_file_content").filter { it["filePath"]?.jsonPrimitive?.content == "docs/a.md" }
        assertEquals(listOf(true), reads.map { it["metadataOnly"]?.jsonPrimitive?.booleanOrNull })
    }

    @Test
    fun aBinaryFileIsFoundOnTheFullReadAndCannotBeEdited() {
        binaries += "README.md"
        val daemon = openFiles()
        awaitText("README.md")
        compose.onNodeWithText("README.md").performClick()
        awaitText("This is a binary file and cannot be edited here.")
        assertTrue(compose.onAllNodesWithText("Edit").fetchSemanticsNodes().isEmpty())
        val reads = calls(daemon, "daemon.get_workspace_file_content").filter { it["filePath"]?.jsonPrimitive?.content == "README.md" }
        assertEquals(listOf(true, null), reads.map { it["metadataOnly"]?.jsonPrimitive?.booleanOrNull })
    }

    @Test
    fun theTabListsAgainWhenTheAppComesBackToTheFront() {
        val daemon = openFiles()
        awaitText("README.md")
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        Thread.sleep(QUIET_MS)
        assertEquals(1, calls(daemon, "daemon.list_files").size)
        listing = """{"files":["new.md"],"totalFiles":1,"truncated":false}"""
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitCalls(daemon, "daemon.list_files", 2)
        awaitText("new.md")
    }

    @Test
    fun aSaveInFlightLocksTheFieldAndCancelSoTheConflictPromptStillWorks() {
        val daemon = openFile()
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.write_workspace_file_content" } }
        cleanups += { held.countDown() }
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        compose.onNodeWithTag(FILE_EDITOR_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, false))
        chat.files.discardAndLeave()
        held.countDown()
        awaitText("File changed since the edit started")
        assertEquals("mine\n", chat.files.editor.text.toString())
        daemon.deferUntil = { _, _ -> null }
        daemon.errors = emptyMap()
        compose.onNodeWithText("Reload").performClick()
        awaitGone("File changed since the edit started")
        assertEquals("fun main() {}\n", chat.files.editor.text.toString())
    }

    @Test
    fun aReloadInFlightLocksTheFieldSoNoTypingIsLost() {
        val daemon = openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        compose.onNodeWithText("Save").performClick()
        awaitText("File changed since the edit started")
        daemon.errors = emptyMap()
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.get_workspace_file_content" } }
        cleanups += { held.countDown() }
        val reads = calls(daemon, "daemon.get_workspace_file_content").size
        compose.onNodeWithText("Reload").performClick()
        awaitCalls(daemon, "daemon.get_workspace_file_content", reads + 1)
        compose.onNodeWithTag(FILE_EDITOR_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, false))
        for (label in listOf("Save", "Reload", "Overwrite")) compose.onNodeWithText(label).assertIsNotEnabled()
        daemon.deferUntil = { _, _ -> null }
        held.countDown()
        awaitGone("File changed since the edit started")
        compose.onNodeWithTag(FILE_EDITOR_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, true))
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine again\n")
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test
    fun aFailedReadSaysTheFileCouldNotBePreviewed() {
        val daemon = openFiles()
        awaitText("README.md")
        daemon.failing = setOf("daemon.get_workspace_file_content")
        compose.onNodeWithText("README.md").performClick()
        awaitText("We couldn’t preview this file")
    }

    @Test
    fun editAndSaveSendsTheTextWithTheReadsFingerprint() {
        val daemon = openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("fun main() { println(2) }\n")
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        val write = calls(daemon, "daemon.write_workspace_file_content").single()
        assertEquals("src/hello.kt", write["filePath"]?.jsonPrimitive?.content)
        assertEquals("fun main() { println(2) }\n", write["content"]?.jsonPrimitive?.content)
        assertEquals(fingerprintOf("fun main() {}\n"), write["baseFingerprint"]?.jsonPrimitive?.content)
        awaitText("fun main() { println(2) }")
        compose.onNodeWithText("Edit").assertIsDisplayed()
        assertEquals("fun main() { println(2) }\n", disk["src/hello.kt"])
    }

    @Test
    fun saveWaitsForAChangeAndGoesQuietWhenTheTextIsBackAsRead() {
        openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("fun main() { println(2) }\n")
        compose.onNodeWithText("Save").assertIsEnabled()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("fun main() {}\n")
        compose.onNodeWithText("Save").assertIsNotEnabled()
    }

    @Test
    fun editTakesTheKeyboardWithTheCursorOnTheTopLineInView() {
        disk["src/hello.kt"] = (1..200).joinToString("\n", postfix = "\n") { "line $it" }
        openFile()
        compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("line 1"))).performScrollToIndex(119)
        compose.onNodeWithText("Edit").performClick()
        val editor = compose.onNodeWithTag(FILE_EDITOR_TAG)
        editor.assertIsFocused()
        val start = disk.getValue("src/hello.kt").indexOf("line 120\n")
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(start)))
    }

    @Test
    fun editorDisablesAutocorrectAndAutoCapitalizationForCode() {
        openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsFocused()
        compose.waitForIdle()
        val info = EditorInfo()
        compose.runOnUiThread {
            val host = composeView(compose.activity.window.decorView) ?: error("no AndroidComposeView")
            host.onCreateInputConnection(info)
        }
        assertEquals(InputType.TYPE_CLASS_TEXT, info.inputType and InputType.TYPE_MASK_CLASS)
        assertEquals("autocorrect must be off for code", 0, info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        assertEquals("character autocap must be off", 0, info.inputType and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        assertEquals("word autocap must be off", 0, info.inputType and InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        assertEquals("sentence autocap must be off", 0, info.inputType and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        assertEquals("Unicode text input stays allowed", 0, info.imeOptions and EditorInfo.IME_FLAG_FORCE_ASCII)
    }
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun everyLineInTheViewerReachesTalkBackWithItsText() {
        val manager = compose.activity.getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        shadowOf(manager).setEnabledAccessibilityServiceList(listOf(android.accessibilityservice.AccessibilityServiceInfo()))
        disk["src/deep/deeper/x.py"] = STOPWATCH
        openPython()
        awaitUntil("the docstring to be highlighted") {
            compose.onAllNodesWithText(fileLines(STOPWATCH).first(), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
                ?.config?.getOrElseNullable(SemanticsProperties.Text) { null }?.firstOrNull()?.spanStyles?.isNotEmpty() == true
        }
        val read = fileLines(STOPWATCH).filter { it.isNotBlank() }.mapNotNull { line ->
            val nodes = compose.onAllNodesWithText(line, useUnmergedTree = true).fetchSemanticsNodes()
            nodes.firstOrNull()?.let { line to nodeInfo(it.id).text?.toString() }
        }
        val docstring = fileLines(STOPWATCH).first()
        assertEquals("the docstring line's text", docstring, read.firstOrNull { it.first == docstring }?.second)
        assertTrue("no lines on screen", read.size >= 10)
        assertEquals(read.map { it.first }, read.map { it.second })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aWrappedLineHangsBelowItsOwnIndentInTheViewerAndTheEditor() {
        val long = "        self.elapsed += time.perf_counter() - self._start + " + (1..12).joinToString(" + ") { "part$it" }
        disk["src/deep/deeper/x.py"] = "def stop(self):\n$long\n    return self.elapsed\n"
        openPython()
        val viewer = layoutOf(compose.onNodeWithText(long, useUnmergedTree = true))
        compose.saveShot("90-viewer")
        assertTrue("the line does not wrap", viewer.lineCount > 1)
        assertTrue(
            "the viewer's continuation starts at ${viewer.getHorizontalPosition(viewer.getLineStart(1), true)}, the code at ${viewer.getHorizontalPosition(8, true)}",
            viewer.getHorizontalPosition(viewer.getLineStart(1), true) > viewer.getHorizontalPosition(8, true),
        )
        compose.onNodeWithText("Edit").performClick()
        val editor = layoutOf(compose.onNodeWithTag(FILE_EDITOR_TAG))
        val start = disk.getValue("src/deep/deeper/x.py").indexOf(long)
        val next = editor.getLineStart(editor.getLineForOffset(start) + 1)
        assertTrue("the line does not wrap in the editor", next < start + long.length)
        assertTrue(
            "the editor's continuation starts at ${editor.getHorizontalPosition(next, true)}, the code at ${editor.getHorizontalPosition(start + 8, true)}",
            editor.getHorizontalPosition(next, true) > editor.getHorizontalPosition(start + 8, true),
        )
    }
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aWrappedLineInTheEditorAddsOnlyItsOwnRows() {
        val long = "        self.elapsed += time.perf_counter() - self._start + " + (1..12).joinToString(" + ") { "part$it" }
        val file = "    def stop(self):\n            return self.elapsed\n$long\n        self._start = None\n"
        disk["src/deep/deeper/x.py"] = file
        openPython()
        compose.onNodeWithText("Edit").performClick()
        val editor = layoutOf(compose.onNodeWithTag(FILE_EDITOR_TAG))
        compose.saveShot("116-editor")
        val start = file.indexOf(long)
        val first = editor.getLineForOffset(start)
        val last = editor.getLineForOffset(start + long.length - 1)
        assertTrue("the line does not wrap in the editor", last > first)
        val rows = listOf(0, file.indexOf("            return"), start, start + long.length - 1, file.indexOf("        self._start = None")).map { editor.getLineForOffset(it) }
        assertEquals("each line starts on the row after the one before it ends", listOf(0, 1, 2, last, last + 1), rows)
        for (line in listOf(0, 1, 2, last + 1)) {
            assertEquals("row $line, a line's first, starts at the edge", 0f, editor.getHorizontalPosition(editor.getLineStart(line), true), 0.5f)
        }
        assertEquals(
            "the continuation hangs two columns past its 8-column lead",
            editor.getHorizontalPosition(start + 10, true),
            editor.getHorizontalPosition(editor.getLineStart(first + 1), true),
            0.5f,
        )

        val deeper = "        $long"
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement(file.replace(long, deeper))
        val typed = layoutOf(compose.onNodeWithTag(FILE_EDITOR_TAG))
        val at = file.indexOf(long)
        assertEquals(
            "a deeper wrapping line typed in moves the hang two columns past its 16-column lead",
            typed.getHorizontalPosition(at + 18, true),
            typed.getHorizontalPosition(typed.getLineStart(typed.getLineForOffset(at) + 1), true),
            0.5f,
        )
    }
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theEditorHangsPastTheWrappingLeadThatDrawsDeepestWhenTabsAndSpacesMix() {
        val tail = "self.elapsed += time.perf_counter() - self._start + " + (1..12).joinToString(" + ") { "part$it" }
        val file = "\t$tail\n      $tail\n"
        disk["src/deep/deeper/x.py"] = file
        openPython()
        compose.onNodeWithText("Edit").performClick()
        val editor = layoutOf(compose.onNodeWithTag(FILE_EDITOR_TAG))
        val spaced = file.indexOf("      ")
        assertTrue(
            "a tab draws at ${editor.getHorizontalPosition(1, true)}, six spaces at ${editor.getHorizontalPosition(spaced + 6, true)}",
            editor.getHorizontalPosition(1, true) < editor.getHorizontalPosition(spaced + 6, true),
        )
        assertEquals(
            "the spaced line's continuation hangs two columns past its own six",
            editor.getHorizontalPosition(spaced + 8, true),
            editor.getHorizontalPosition(editor.getLineStart(editor.getLineForOffset(spaced) + 1), true),
            0.5f,
        )
    }
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theTreeMarksEachUncommittedFileAndTheFoldersThatHoldOne() {
        val daemon = scripted()
        daemon.gitDiff = """{"success":true,"data":{"diff":"","branch":"master","baseBranch":"master","unstagedFiles":[
            {"path":"README.md","additions":2,"deletions":1,"status":"modified"},
            {"path":"src/deep/deeper/x.py","additions":1,"deletions":0,"status":"added"}]}}"""
        openChat(daemon)
        compose.showPanel("Files")
        awaitUntil("README.md to read as modified") {
            compose.onAllNodes(hasText("README.md") and hasText("M") and hasContentDescription("Modified")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("src") and hasContentDescription("Holds changes")).assertExists()
        compose.onNode(hasText("docs") and hasContentDescription("Holds changes")).assertDoesNotExist()
        for (name in listOf("src", "deep", "deeper")) compose.onNodeWithText(name).performClick()
        awaitText("x.py")
        compose.onNode(hasText("x.py") and hasText("A") and hasContentDescription("Added")).assertExists()
        compose.onNode(hasText("hello.kt") and hasContentDescription("Holds changes")).assertDoesNotExist()
        compose.saveShot("92-tree")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aDeeplyIndentedWrappedLineStaysOnScreenInTheViewerAndTheEditor() {
        val deep = " ".repeat(48) + "value = compute(" + (1..10).joinToString(", ") { "argument$it" } + ")"
        disk["src/deep/deeper/x.py"] = "def f():\n$deep\n"
        openPython()
        val viewer = compose.onNodeWithText(deep, useUnmergedTree = true)
        val shown = layoutOf(viewer)
        val viewerWidth = viewer.fetchSemanticsNode().size.width
        assertTrue("the line does not wrap", shown.lineCount > 1)
        for (row in 1 until shown.lineCount) {
            val left = shown.getHorizontalPosition(shown.getLineStart(row), true)
            assertTrue("the viewer's row $row starts at $left, past the ${viewerWidth}px line", left < viewerWidth)
        }
        compose.onNodeWithText("Edit").performClick()
        val field = compose.onNodeWithTag(FILE_EDITOR_TAG)
        val edited = layoutOf(field)
        val editorWidth = field.fetchSemanticsNode().size.width
        val start = disk.getValue("src/deep/deeper/x.py").indexOf(deep)
        val first = edited.getLineForOffset(start)
        val last = edited.getLineForOffset(start + deep.length - 1)
        assertTrue("the line does not wrap in the editor", last > first)
        for (row in first + 1..last) {
            val left = edited.getHorizontalPosition(edited.getLineStart(row), true)
            assertTrue("the editor's row $row starts at $left, past the ${editorWidth}px field", left < editorWidth)
        }
    }

    @Test
    fun rotatingTheViewerKeepsTheLineInViewForEdit() {
        disk["src/hello.kt"] = (1..200).joinToString("\n", postfix = "\n") { "line $it" }
        lateinit var content: @Composable () -> Unit
        openFile { content = it }
        compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("line 1"))).performScrollToIndex(119)
        keepOnRecreate { content }
        compose.activityRule.scenario.recreate()
        awaitText("line 120")
        compose.onNodeWithText("Edit").performClick()
        val start = disk.getValue("src/hello.kt").indexOf("line 120\n")
        compose.onNodeWithTag(FILE_EDITOR_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(start)))
    }

    @Test
    fun cancelLeavesTheFileAsItWas() {
        val daemon = openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("thrown away")
        compose.onNodeWithText("Cancel").performClick()
        awaitText(CLOSE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitText("fun main() {}")
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    fun aConflictKeepsTheTextAndOverwriteWritesItWithoutAFingerprint() {
        val daemon = openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        compose.onNodeWithText("Save").performClick()
        awaitText("File changed since the edit started")
        assertEquals("mine\n", chat.files.editor.text.toString())
        compose.onNodeWithText("Reload").assertIsDisplayed()

        daemon.errors = emptyMap()
        compose.onNodeWithText("Overwrite").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 2)
        val overwrite = calls(daemon, "daemon.write_workspace_file_content")[1]
        assertEquals("mine\n", overwrite["content"]?.jsonPrimitive?.content)
        assertNull(overwrite["baseFingerprint"])
        awaitText("mine")
        assertTrue(compose.onAllNodesWithText("File changed since the edit started").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun reloadPutsTheFileOnDiskInTheFieldAndTheNextSaveUsesItsFingerprint() {
        val daemon = openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        disk["src/hello.kt"] = "changed on disk\n"
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        compose.onNodeWithText("Save").performClick()
        awaitText("File changed since the edit started")

        daemon.errors = emptyMap()
        compose.onNodeWithText("Reload").performClick()
        awaitGone("File changed since the edit started")
        assertEquals("changed on disk\n", chat.files.editor.text.toString())
        compose.onNodeWithText("Save").assertIsDisplayed()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("changed on disk\nplus mine\n")
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 2)
        assertEquals(fingerprintOf("changed on disk\n"), calls(daemon, "daemon.write_workspace_file_content")[1]["baseFingerprint"]?.jsonPrimitive?.content)
    }

    @Test
    fun aReloadThatFindsTheFileTooLargeKeepsTheTextAndThePrompt() {
        val daemon = openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        compose.onNodeWithText("Save").performClick()
        awaitText("File changed since the edit started")

        daemon.errors = emptyMap()
        sizes["src/hello.kt"] = 1_000_001
        compose.onNodeWithText("Reload").performClick()
        awaitText("This file is too large to preview")
        assertEquals("mine\n", chat.files.editor.text.toString())
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        compose.onNodeWithText("File changed since the edit started").assertIsDisplayed()
        compose.onNodeWithText("Overwrite").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 2)
        assertNull(calls(daemon, "daemon.write_workspace_file_content")[1]["baseFingerprint"])
        awaitGone("This file is too large to preview")
    }

    @Test
    fun anotherFailureShowsTheDaemonsMessageAndKeepsTheText() {
        val daemon = openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        daemon.errors = mapOf("daemon.write_workspace_file_content" to """{"code":-32603,"message":"Failed to stat file"}""")
        compose.onNodeWithText("Save").performClick()
        awaitText("Failed to stat file")
        assertEquals("mine\n", chat.files.editor.text.toString())
        assertTrue(compose.onAllNodesWithText("Overwrite").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun offlineLocksSaveAndKeepsTheText() {
        val daemon = openFile()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        connections.value = emptyMap()
        runBlocking { chat.status.await { it != ChatStatus.Ready } }
        awaitText("Offline. Reconnect to save.")
        compose.onNodeWithText("Save").performClick()
        Thread.sleep(QUIET_MS)
        compose.waitForIdle()
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
        assertEquals("mine\n", chat.files.editor.text.toString())
    }

    @Test
    fun rotatingWhileEditingKeepsTheTextAndTheTab() {
        lateinit var content: @Composable () -> Unit
        val daemon = openFile { content = it }
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("half done")
        keepOnRecreate { content }
        val lists = calls(daemon, "daemon.list_files").size

        compose.activityRule.scenario.recreate()
        awaitText("half done")
        compose.onNodeWithText("Save").assertIsDisplayed()
        Thread.sleep(QUIET_MS)
        assertEquals(lists, calls(daemon, "daemon.list_files").size)
    }

    @Test
    fun at320dpWithDoubleTextTheEditBarKeepsCancelAndSave() {
        disk["src/a-very-long-folder-name/with-a-longer-file-name-than-fits.kt"] = "val x = 1\n"
        listing = """{"files":["src/a-very-long-folder-name/with-a-longer-file-name-than-fits.kt"],"totalFiles":1,"truncated":false}"""
        searchAnswer = """{"files":["src/a-very-long-folder-name/with-a-longer-file-name-than-fits.kt"],"totalFiles":1}"""
        openChat(width = 320, fontScale = 2f)
        compose.showPanel("Files")
        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextInput("fits")
        awaitText("src/a-very-long-folder-name/with-a-longer-file-name-than-fits.kt")
        compose.onNodeWithText("src/a-very-long-folder-name/with-a-longer-file-name-than-fits.kt").performClick()
        awaitText("val x = 1")
        compose.onNodeWithText("Edit").assertIsDisplayed().performClick()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Save").assertIsDisplayed()
    }

    @Test
    fun at360dpWith13TextTheConflictPromptKeepsReloadAndOverwrite() {
        val daemon = openChat(fontScale = 1.3f)
        compose.showPanel("Files")
        awaitCalls(daemon, "daemon.list_files", 1)
        awaitText("src")
        compose.onNodeWithText("src").performClick()
        awaitText("hello.kt")
        compose.onNodeWithText("hello.kt").performClick()
        awaitText("fun main() {}")
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        compose.onNodeWithText("Save").performClick()
        awaitText("File changed since the edit started")
        for (label in listOf("Cancel", "Save", "Reload", "Overwrite")) compose.onNodeWithText(label).assertIsDisplayed()
    }

    @Test
    fun theViewerHighlightsTheFileOnceTheHighlighterAnswers() {
        disk["src/hello.kt"] = "/* a comment */\nfun main() {}\n"
        openFile()
        awaitUntil("the comment to be highlighted") {
            compose.onAllNodesWithText("/* a comment */").fetchSemanticsNodes().any { node ->
                node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.spanStyles.isNotEmpty() }
            }
        }
    }

    @Test
    fun leavingFromAnotherTabWithAnUnsavedEditAsksAndCancelStaysOnTheEdit() {
        editInSessionRoute()
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Your edits to src/hello.kt are not saved.").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText(HOME).fetchSemanticsNodes().isEmpty())
        pressBack()
        awaitGone(LEAVE_TITLE)
        assertTrue(compose.onAllNodesWithText(HOME).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()

        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        assertEquals("mine\n", chat.files.editor.text.toString())
        // Cancel brought back the Files tab, where Back asks only about closing the editor.
        pressBack()
        awaitText(CLOSE_TITLE)
    }

    @Test
    fun theHeaderBackWithAnUnsavedEditAsksAndDiscardLeavesWithoutWriting() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Back")).performClick()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitText(HOME)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
        assertEquals("fun main() {}\n", disk["src/hello.kt"])
    }

    @Test
    fun saveInTheLeavePromptWritesTheEditThenLeaves() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Save").performClick()
        awaitText(HOME)
        val write = calls(daemon, "daemon.write_workspace_file_content").single()
        assertEquals("mine\n", write["content"]?.jsonPrimitive?.content)
        assertEquals(fingerprintOf("fun main() {}\n"), write["baseFingerprint"]?.jsonPrimitive?.content)
        assertEquals("mine\n", disk["src/hello.kt"])
    }

    @Test
    fun aFailedSaveInTheLeavePromptStaysAndLeavesTheConflictOnTheFilesTab() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        pressBack()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Save").performClick()
        awaitText(LEAVE_FAILED)
        assertTrue(compose.onAllNodesWithText(HOME).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Cancel").performClick()
        awaitText("File changed since the edit started")
        assertEquals("mine\n", chat.files.editor.text.toString())
    }

    @Test
    fun aNotificationForAnotherSessionAsksAndCancelKeepsTheSessionAndTheEdit() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        notifyFor("s2")
        awaitText(LEAVE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        assertEquals("mine\n", chat.files.editor.text.toString())
        assertEquals(0, closes)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    fun saveInANotificationsPromptWritesFirstThenOpensThatSession() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        notifyFor("s2")
        awaitText(LEAVE_TITLE)
        val held = holdWrites(daemon)
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        idleFor(QUIET_MS)
        assertEquals(SESSION, routed?.sessionId)
        held.countDown()
        awaitText("Opened s2")
        assertEquals("mine\n", disk["src/hello.kt"])
        assertEquals(Screen.Session(OpenSession(MachineId("box"), "s2", "")), router.top)
        assertEquals(1, closes)
    }

    @Test
    fun discardInANotificationsPromptOpensThatSessionWithoutWriting() {
        val daemon = editInSessionRoute()
        notifyFor("s2")
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitText("Opened s2")
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
        assertEquals("fun main() {}\n", disk["src/hello.kt"])
    }

    @Test
    fun aRotationKeepsANotificationsPromptAndItsDestination() {
        lateinit var content: @Composable () -> Unit
        val daemon = editInSessionRoute(capture = { content = it })
        keepOnRecreate { content }
        compose.closePanel()
        notifyFor("s2")
        awaitText(LEAVE_TITLE)
        compose.activityRule.scenario.recreate()
        awaitText(LEAVE_TITLE)
        val held = holdWrites(daemon)
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        compose.activityRule.scenario.recreate()
        held.countDown()
        awaitText("Opened s2")
        assertEquals(Screen.Session(OpenSession(MachineId("box"), "s2", "")), router.top)
        assertEquals(1, closes)
    }

    @Test
    fun forkFromTheMenuAsksBeforeTheDaemonForksAndCancelForksNothing() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        openMenu("Fork")
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        idleFor(QUIET_MS)
        assertEquals(0, calls(daemon, "daemon.fork_session").size)
        assertEquals(SESSION, routed?.sessionId)

        compose.closePanel()
        openMenu("Fork")
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Save").performClick()
        awaitText("Opened forked")
        val methods = daemon.calls.map { it.first }
        assertTrue(methods.indexOf("daemon.write_workspace_file_content") < methods.indexOf("daemon.fork_session"))
        assertEquals("mine\n", disk["src/hello.kt"])
    }

    @Test
    fun archiveFromTheMenuAsksBeforeTheDaemonArchives() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        openMenu("Archive")
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        idleFor(QUIET_MS)
        assertEquals(0, calls(daemon, "daemon.archive_session").size)
        assertEquals("mine\n", chat.files.editor.text.toString())

        compose.closePanel()
        openMenu("Archive")
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitText(HOME)
        assertEquals(1, calls(daemon, "daemon.archive_session").size)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    fun rowArchiveWithUnsavedEditRunsLeaveGuardBeforeSendingArchiveRpc() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        compose.runOnUiThread { sidebar.toggle(WindowClass.Compact) }
        compose.waitForIdle()
        assertTrue(sidebar.drawerOpen)

        val key = SessionKey(MachineId("box"), SESSION)
        var startedImmediately = true
        compose.runOnUiThread {
            startedImmediately = requestSessionRowArchive(
                key = key,
                activeSession = router.session,
                chats = chats,
                taskId = 0,
                sidebar = sidebar,
            )
        }
        assertFalse("row archive must pause at unsaved-file leave guard before sending RPC", startedImmediately)
        assertFalse("drawer must close so the leave prompt is visible", sidebar.drawerOpen)
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        idleFor(QUIET_MS)
        assertEquals(0, calls(daemon, "daemon.archive_session").size)
        assertEquals("mine\n", chat.files.editor.text.toString())

        compose.closePanel()
        compose.runOnUiThread {
            startedImmediately = requestSessionRowArchive(
                key = key,
                activeSession = router.session,
                chats = chats,
                taskId = 0,
                sidebar = sidebar,
            )
        }
        assertFalse(startedImmediately)
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitText(HOME)
        assertEquals(1, calls(daemon, "daemon.archive_session").size)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    fun rowArchiveRefusesWithoutSendingRpcWhenAnotherTaskOrBuriedRouteHasUnsavedFileEdits() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        val key = SessionKey(MachineId("box"), SESSION)

        var startedFromBuried = true
        compose.runOnUiThread {
            startedFromBuried = requestSessionRowArchive(
                key = key,
                activeSession = null,
                chats = chats,
                taskId = 0,
                sidebar = sidebar,
            )
        }
        assertFalse("archive must be blocked when session has unsaved edits off-top", startedFromBuried)
        val buriedErr = chats.actionErrors.value.single()
        assertTrue(buriedErr is SessionActionError.UnsavedEdits)
        chats.acknowledgeActionError(buriedErr.id)
        idleFor(QUIET_MS)
        assertEquals(0, calls(daemon, "daemon.archive_session").size)

        val otherTaskFiles = chat.filesFor(2)
        otherTaskFiles.show(true)
        otherTaskFiles.open("README.md")
        runBlocking { otherTaskFiles.state.await { it.open?.view is FileView.Text } }
        otherTaskFiles.edit()
        otherTaskFiles.editor.edit { replace(0, length, "edited in second window\n") }

        chat.files.discardAndLeave()
        assertFalse(chat.files.hasUnsavedEdit())
        assertTrue(otherTaskFiles.hasUnsavedEdit())

        var startedWithOtherTaskDirty = true
        compose.runOnUiThread {
            startedWithOtherTaskDirty = requestSessionRowArchive(
                key = key,
                activeSession = router.session,
                chats = chats,
                taskId = 0,
                sidebar = sidebar,
            )
        }
        assertFalse("archive must be blocked when another task holds unsaved file edits", startedWithOtherTaskDirty)
        val multiTaskErr = chats.actionErrors.value.single()
        assertTrue(multiTaskErr is SessionActionError.UnsavedEdits)
        chats.acknowledgeActionError(multiTaskErr.id)
        idleFor(QUIET_MS)
        assertEquals(0, calls(daemon, "daemon.archive_session").size)

        otherTaskFiles.discardAndLeave()
        var startedOnceClean = false
        compose.runOnUiThread {
            startedOnceClean = requestSessionRowArchive(
                key = key,
                activeSession = router.session,
                chats = chats,
                taskId = 0,
                sidebar = sidebar,
            )
        }
        assertTrue(startedOnceClean)
        awaitText(HOME)
        assertEquals(1, calls(daemon, "daemon.archive_session").size)
    }

    @Test
    fun guardedRowArchiveSurvivesNavigatingAwayAfterResolvingLeavePrompt() {
        val daemon = editInSessionRoute()
        val held = holdArchives(daemon)
        compose.closePanel()
        val key = SessionKey(MachineId("box"), SESSION)

        compose.runOnUiThread {
            requestSessionRowArchive(
                key = key,
                activeSession = router.session,
                chats = chats,
                taskId = 0,
                sidebar = sidebar,
            )
        }
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitCalls(daemon, "daemon.archive_session", 1)

        compose.runOnUiThread { router.requestFromHome(null) }
        awaitText(HOME)
        held.countDown()

        runBlocking { chats.awaitWorkIdle() }
        assertTrue("account-scoped archive must complete even after controller closes", chats.archiveEvents.value.any { it.key == key })
        assertEquals(1, calls(daemon, "daemon.archive_session").size)
    }

    @Test
    fun guardedRowArchiveFailureSurfacesThroughActionErrorsWhenChatIsBuriedAndInTranscriptWhenVisible() {
        val daemon = editInSessionRoute()
        val held = holdArchives(daemon)
        daemon.answerFor = { method, _ ->
            if (method == "daemon.archive_session") """{"success":false,"archivedAt":""}""" else null
        }
        compose.closePanel()
        val key = SessionKey(MachineId("box"), SESSION)

        compose.runOnUiThread {
            requestSessionRowArchive(
                key = key,
                activeSession = router.session,
                chats = chats,
                taskId = 0,
                sidebar = sidebar,
            )
        }
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitCalls(daemon, "daemon.archive_session", 1)

        compose.runOnUiThread { router.requestPush(Screen.Settings) }
        awaitText("Opened Settings")
        assertEquals(2, router.screens.size)

        held.countDown()
        runBlocking { chats.awaitWorkIdle() }

        val buriedError = chats.actionErrors.value.single() as SessionActionError.Failed
        assertEquals(ChatController.FAILED_TO_ARCHIVE, buriedError.message)
        assertTrue(chats.acknowledgeActionError(buriedError.id))

        compose.runOnUiThread { router.requestBack() }
        awaitUntil("chat to become visible") { chat.isVisible }
        daemon.deferUntil = { _, _ -> null }
        val beforeErrors = chat.state.value.items.count { it is TranscriptItem.Error }
        chat.archive()
        runBlocking { chats.awaitWorkIdle() }
        assertEquals(beforeErrors + 1, chat.state.value.items.count { it is TranscriptItem.Error })
        assertTrue("visible chat must not duplicate transcript error into actionErrors", chats.actionErrors.value.isEmpty())
    }

    @Test
    fun aRewindAsksBeforeTheDaemonRewindsAndCancelClosesItAndKeepsTheEdit() {
        transcript = ONE_TURN
        val daemon = editInSessionRoute()
        openRewind()
        compose.onNodeWithText("Rewind").performClick()
        awaitText(LEAVE_TITLE)
        awaitGone(REWIND_TITLE)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        idleFor(QUIET_MS)
        assertEquals(0, calls(daemon, REWIND).size)
        assertTrue(compose.onAllNodesWithText(REWIND_TITLE).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        assertEquals("mine\n", chat.files.editor.text.toString())
    }

    @Test
    fun aRewindTheLeavePromptHeldDoesNotRunOnceTheListsShowASubagent() {
        transcript = ONE_TURN
        val daemon = editInSessionRoute()
        openRewind()
        compose.onNodeWithText("Rewind").performClick()
        awaitText(LEAVE_TITLE)
        rewindGate = RewindGate.Off
        compose.waitForIdle()
        compose.onNodeWithText("Discard").performClick()
        awaitGone(LEAVE_TITLE)
        idleFor(QUIET_MS)
        assertEquals(0, calls(daemon, REWIND).size)
        assertTrue(compose.onAllNodesWithText(REWIND_TITLE).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun saveInARewindsLeavePromptWritesTheEditThenRewinds() {
        transcript = ONE_TURN
        val daemon = editInSessionRoute()
        cleanups += { chats.close("box", "rewound") }
        openRewind()
        compose.onNodeWithText("Rewind").performClick()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Save").performClick()
        awaitText("Opened rewound")
        val methods = daemon.calls.map { it.first }
        assertTrue(methods.indexOf("daemon.write_workspace_file_content") < methods.indexOf(REWIND))
        assertEquals("mine\n", disk["src/hello.kt"])
    }

    @Test
    fun aSlashForkAsksOnceTheForkExists() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        compose.runOnUiThread { chat.submit("/fork") }
        awaitCalls(daemon, "daemon.fork_session", 1)
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        assertEquals("mine\n", chat.files.editor.text.toString())
    }

    @Test
    fun aSpecApprovedInANewChatAsksOnceTheNewSessionExistsAndSaveOpensIt() {
        val daemon = editInSessionRoute()
        cleanups += { chats.close("box", "s-new") }
        compose.closePanel()
        daemon.request(
            "req-1",
            "daemon.request_permission",
            """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t1","name":"ExitSpecMode","input":{}},"confirmationType":"exit_spec_mode",
                "details":{"type":"exit_spec_mode","plan":"## Plan","supportsClientStartedHandoff":true,"contextSavingsPercent":40}}],
                "options":[{"label":"","value":"proceed_once"},{"label":"","value":"proceed_new_session_medium"},{"label":"","value":"cancel"}]}""",
        )
        runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }
        assertTrue(chat.answer("req-1", PermissionAnswer("proceed_new_session_medium", clientStartsHandoffSession = true)))
        val handoffId = daemon.responses.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
            .getValue("result").jsonObject.getValue("specHandoffId").jsonPrimitive.content
        daemon.notify("""{"type":"spec_handoff_session_created","newSessionId":"s-new","initialPrompt":"Implement the approved spec","timestamp":1,"specHandoffId":"$handoffId"}""")
        awaitText(LEAVE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        compose.onNodeWithText("Save").performClick()
        awaitText("Opened s-new")
        assertEquals("mine\n", disk["src/hello.kt"])
    }

    @Test
    fun aMissionStartedFromTheSessionAsksAndSaveHandsTheMissionBack() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        val now = mutableListOf<Boolean>()
        compose.runOnUiThread {
            now += router.requestLandMission(OpenSession(MachineId("box"), "m1", ""), closeOrigin = Screen.Session(routed!!))
        }
        assertEquals(listOf(false), now)
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Save").performClick()
        awaitText("Opened m1")
        assertEquals(listOf(Screen.Missions, Screen.Mission(OpenSession(MachineId("box"), "m1", ""))), router.screens)
        assertEquals(1, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    fun aMissionLandingOverAnEditedWorkerSessionAsksBeforeTruncatingIt() {
        val daemon = editInSessionRoute(under = listOf(Screen.Missions, Screen.Mission(OpenSession(MachineId("box"), "m1", ""))))
        compose.closePanel()
        val now = mutableListOf<Boolean>()
        compose.runOnUiThread { now += router.requestLandMission(OpenSession(MachineId("box"), "m2", "")) }
        assertEquals(listOf(false), now)
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Save").performClick()
        awaitText("Opened m2")
        assertEquals(listOf(Screen.Missions, Screen.Mission(OpenSession(MachineId("box"), "m2", ""))), router.screens)
        assertEquals("mine\n", disk["src/hello.kt"])
        assertEquals(1, closes)
    }

    @Test
    fun aSaveStartedBeforeBackLeavesOnceItLands() {
        val daemon = editInSessionRoute()
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.write_workspace_file_content" } }
        cleanups += { held.countDown() }
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        held.countDown()
        awaitText(HOME)
        assertTrue(compose.onAllNodesWithText(LEAVE_FAILED).fetchSemanticsNodes().isEmpty())
        assertEquals(1, calls(daemon, "daemon.write_workspace_file_content").size)
        assertEquals(1, closes)
    }

    @Test
    fun aRotationKeepsTheLeavePromptAndItsSaveStillLeavesOnceTheWriteLands() {
        lateinit var content: @Composable () -> Unit
        val daemon = editInSessionRoute(capture = { content = it })
        keepOnRecreate { content }
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        compose.activityRule.scenario.recreate()
        awaitText(LEAVE_TITLE)

        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.write_workspace_file_content" } }
        cleanups += { held.countDown() }
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        compose.activityRule.scenario.recreate()
        held.countDown()
        awaitText(HOME)
        assertTrue(compose.onAllNodesWithText(LEAVE_FAILED).fetchSemanticsNodes().isEmpty())
        assertEquals(1, calls(daemon, "daemon.write_workspace_file_content").size)
        assertEquals("mine\n", disk["src/hello.kt"])
        assertEquals(1, closes)
    }

    @Test
    fun theLeavePromptLocksSaveWhileAReloadWaitsAndLeavesOnceTheReloadLeavesNothingToSave() {
        val daemon = editInSessionRoute()
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        compose.onNodeWithText("Save").performClick()
        awaitText("File changed since the edit started")
        daemon.errors = emptyMap()
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.get_workspace_file_content" } }
        cleanups += { held.countDown() }
        val reads = calls(daemon, "daemon.get_workspace_file_content").size
        compose.onNodeWithText("Reload").performClick()
        awaitCalls(daemon, "daemon.get_workspace_file_content", reads + 1)
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Save").assertIsNotEnabled()
        daemon.deferUntil = { _, _ -> null }
        held.countDown()
        awaitText(HOME)
        assertEquals(1, calls(daemon, "daemon.write_workspace_file_content").size)
        assertEquals(1, closes)
    }

    @Test
    fun anEditStartedWhileArchiveWaitsAsksAgainOnceTheSessionIsArchived() {
        val daemon = editInSessionRoute()
        val held = holdArchives(daemon)
        compose.closePanel()
        openMenu("Archive")
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.archive_session", 1)
        compose.showPanel("Files")
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("again\n")
        compose.closePanel()
        held.countDown()
        awaitText(LEAVE_TITLE)
        assertEquals(0, closes)
        compose.onNodeWithText("Discard").performClick()
        awaitText(HOME)
        assertEquals(1, calls(daemon, "daemon.archive_session").size)
        assertEquals("mine\n", disk["src/hello.kt"])
        assertEquals(1, closes)
    }

    @Test
    fun anEditStartedAfterArchiveFromACleanViewerAsksAndCancelKeepsIt() {
        val daemon = openSessionRoute()
        compose.showPanel("Files")
        openHello()
        compose.closePanel()
        val held = holdArchives(daemon)
        openMenu("Archive")
        awaitCalls(daemon, "daemon.archive_session", 1)
        assertTrue(compose.onAllNodesWithText(LEAVE_TITLE).fetchSemanticsNodes().isEmpty())
        compose.showPanel("Files")
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        compose.closePanel()
        held.countDown()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        idleFor(QUIET_MS)
        assertEquals(SESSION, routed?.sessionId)
        assertEquals(0, closes)
        assertEquals("mine\n", chat.files.editor.text.toString())
        assertEquals(1, calls(daemon, "daemon.archive_session").size)
    }

    @Test
    fun aSaveStartedBeforeBackThatFailsSaysSoInThePrompt() {
        val daemon = editInSessionRoute()
        daemon.errors = mapOf("daemon.write_workspace_file_content" to CONFLICT)
        val held = holdWrites(daemon)
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        held.countDown()
        awaitText(LEAVE_FAILED)
        assertTrue(compose.onAllNodesWithText(HOME).fetchSemanticsNodes().isEmpty())
        assertEquals(0, closes)
        assertEquals("mine\n", chat.files.editor.text.toString())
    }

    @Test
    fun aDiscardQueuedBehindThePromptsSaveLeavesOnlyOnceTheSaveLands() {
        val daemon = editInSessionRoute()
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        val held = holdWrites(daemon)
        // Two taps that land before the prompt recomposes reach both callbacks, with Discard not yet locked.
        compose.runOnUiThread {
            chat.files.saveAndLeave()
            chat.files.discardAndLeave()
        }
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        idleFor(QUIET_MS)
        assertEquals(SESSION, routed?.sessionId)
        assertEquals(0, closes)
        held.countDown()
        awaitText(HOME)
        assertEquals("mine\n", disk["src/hello.kt"])
        assertEquals(1, closes)
    }

    @Test
    fun aNewSessionStartedAfterLeavingNewSessionIsOnlyListed() {
        editInSessionRoute()
        var listed = 0
        compose.runOnUiThread { router.requestLandNewSession(OpenSession(MachineId("box"), "s-new", ""), startShown = false, onListed = { listed++ }) }
        idleFor(QUIET_MS)
        assertEquals(1, listed)
        assertEquals(SESSION, routed?.sessionId)
        assertTrue(compose.onAllNodesWithText(LEAVE_TITLE).fetchSemanticsNodes().isEmpty())
        assertEquals("mine\n", chat.files.editor.text.toString())
        assertEquals(0, closes)
    }

    @Test
    fun aNewSessionThatLandsOverAnUnsavedEditAsksAndSaveOpensIt() {
        editInSessionRoute()
        compose.closePanel()
        var listed = 0
        compose.runOnUiThread { router.requestLandNewSession(OpenSession(MachineId("box"), "s-new", ""), startShown = true, onListed = { listed++ }) }
        awaitText(LEAVE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        compose.onNodeWithText("Save").performClick()
        awaitText("Opened s-new")
        assertEquals(Screen.Session(OpenSession(MachineId("box"), "s-new", "")), router.top)
        assertEquals("mine\n", disk["src/hello.kt"])
        assertEquals(0, listed)
        assertEquals(1, closes)
    }

    @Test
    fun at320dpWithDoubleTextTheLeavePromptKeepsItsThreeButtons() {
        editInSessionRoute(width = 320, fontScale = 2f)
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        for (label in listOf("Cancel", "Discard", "Save")) compose.onNodeWithText(label).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesBackWithAnUnsavedEditAsksAndDiscardClosesTheSession() {
        val daemon = editInSessionRoute(width = 1280)
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        compose.onNodeWithText("Discard").performClick()
        awaitUntil("the session to close") { router.top == null }
        assertEquals(1, closes)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
        assertEquals("fun main() {}\n", disk["src/hello.kt"])
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aTapInHomeBesideAnUnsavedEditAsksAndCancelKeepsTheEditThenDiscardOpensTheTap() {
        val daemon = editInSessionRoute(width = 1280)
        compose.closePanel()
        compose.onNodeWithText(TAP_SETTINGS).performClick()
        awaitText(LEAVE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        idleFor(QUIET_MS)
        assertEquals(SESSION, routed?.sessionId)
        assertEquals(0, closes)
        assertEquals("mine\n", chat.files.editor.text.toString())

        compose.onNodeWithText(TAP_SETTINGS).performClick()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitText("Opened Settings")
        assertEquals(listOf<Screen>(Screen.Settings), router.screens)
        assertEquals(1, closes)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aSessionTappedInHomeBesideAnUnsavedEditOpensOnceSaveWritesTheEdit() {
        val daemon = editInSessionRoute(width = 1280)
        compose.closePanel()
        compose.onNodeWithText(TAP_S2).performClick()
        awaitText(LEAVE_TITLE)
        val held = holdWrites(daemon)
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        idleFor(QUIET_MS)
        assertEquals(SESSION, routed?.sessionId)
        held.countDown()
        awaitText("Opened s2")
        assertEquals(listOf<Screen>(Screen.Session(OpenSession(MachineId("box"), "s2", ""))), router.screens)
        assertEquals("mine\n", disk["src/hello.kt"])
        assertEquals(1, closes)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun reselectingTheCurrentSessionWhileBackIsHeldStillReturnsToInbox() {
        val daemon = editInSessionRoute(width = 1280, under = listOf(Screen.Inbox))
        compose.closePanel()
        pressBack()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText(TAP_ROUTED).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Discard").performClick()
        awaitText("Opened Inbox")
        assertEquals(listOf<Screen>(Screen.Inbox), router.screens)
        assertEquals(1, closes)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aRestoredPendingMoveCancelsWhenNoUnsavedEditRemains() {
        val daemon = scripted()
        connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })
        val chats = ChatSessions(scope, connections, syntheticCredentials, broker)
        this.chats = chats
        cleanups += { chats.close("box", SESSION) }
        val controller = chats.open("box", SESSION)
        chat = controller
        runBlocking { controller.status.await { it == ChatStatus.Ready } }
        val savedRouter = with(NavRouter.Saver) {
            androidx.compose.runtime.saveable.SaverScope { true }.save(
                NavRouter(
                    initial = NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), SESSION, "Title")))),
                    pending = dev.parthd.android.PendingMove.FromHome(Screen.Settings),
                ),
            )
        }!!
        router = NavRouter.Saver.restore(savedRouter)!!
        compose.setContent {
            FactoryTheme {
                AdaptiveNav(
                    router = router,
                    sidebarState = sidebar,
                    sidebar = { BasicText("Sidebar") },
                    home = { BasicText(HOME) },
                    screen = { screen -> RoutedScreen(screen) },
                )
            }
        }
        compose.waitForIdle()
        assertEquals(null, router.pending)
        assertEquals(SESSION, routed?.sessionId)
        assertTrue(compose.onAllNodesWithText(LEAVE_TITLE).fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aRestoredPendingMoveAfterProcessDeathReopensTheLeavePromptAndCompletes() {
        val daemon = scripted()
        connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })
        val chats = ChatSessions(scope, connections, syntheticCredentials, broker)
        this.chats = chats
        cleanups += { chats.close("box", SESSION) }
        val controller = chats.open("box", SESSION)
        chat = controller
        runBlocking { controller.status.await { it == ChatStatus.Ready } }
        controller.files.restore(
            SavedOpenFile(
                path = "src/hello.kt",
                editing = true,
                originalContent = "fun main() {}\n",
                fingerprint = "fp-1",
                draft = "mine\n",
            ),
        )
        val savedRouter = with(NavRouter.Saver) {
            androidx.compose.runtime.saveable.SaverScope { true }.save(
                NavRouter(
                    initial = NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), SESSION, "Title")))),
                    pending = dev.parthd.android.PendingMove.FromHome(Screen.Settings),
                ),
            )
        }!!
        router = NavRouter.Saver.restore(savedRouter)!!
        router.bind(
            closeChat = { machineId, sessionId ->
                events += "closed $sessionId"
                if (sessionId == SESSION) closes++
                chats.close(machineId.value, sessionId)
            },
        )
        compose.setContent {
            FactoryTheme {
                AdaptiveNav(
                    router = router,
                    sidebarState = sidebar,
                    sidebar = { BasicText("Sidebar") },
                    home = { BasicText(HOME) },
                    screen = { screen -> RoutedScreen(screen) },
                )
            }
        }
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitText("Opened Settings")
        assertEquals(listOf<Screen>(Screen.Settings), router.screens)
        assertEquals(1, closes)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun tappingTheCurrentSessionBesideAnOpenLeavePromptStillOpensTheHeldDestination() {
        val daemon = editInSessionRoute(width = 1280, under = listOf(Screen.Inbox))
        compose.closePanel()
        compose.onNodeWithText(TAP_S2).performClick()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText(TAP_ROUTED).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(TAP_ROUTED).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Discard").performClick()
        awaitText("Opened s2")
        assertEquals(listOf<Screen>(Screen.Session(OpenSession(MachineId("box"), "s2", ""))), router.screens)
        assertEquals(1, closes)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun tappingTheOpenSessionInHomeOverAnotherScreenKeepsTheEditWithoutAsking() {
        val daemon = editInSessionRoute(width = 1280, under = listOf(Screen.Inbox))
        compose.closePanel()
        compose.onNodeWithText(TAP_ROUTED).performClick()
        idleFor(QUIET_MS)
        assertTrue(compose.onAllNodesWithText(LEAVE_TITLE).fetchSemanticsNodes().isEmpty())
        assertEquals(listOf<Screen>(Screen.Session(OpenSession(MachineId("box"), SESSION, "Title"))), router.screens)
        assertEquals("mine\n", chat.files.editor.text.toString())
        assertEquals(0, closes)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    fun onAPhoneLogOutInTheDrawerClosesItSoTheUnsavedEditPromptIsNotCovered() {
        editInSessionRoute()
        compose.closePanel()
        compose.runOnUiThread { sidebar.toggle(WindowClass.Compact) }
        compose.waitForIdle()
        compose.onNodeWithText(TAP_LOG_OUT).performClick()
        awaitText(LEAVE_TITLE)
        compose.waitForIdle()
        assertFalse("the drawer must not cover the prompt", sidebar.drawerOpen)
        assertTrue(compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        assertEquals(emptyList<String>(), events.toList())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesLogOutBesideAnUnsavedEditAsksAndCancelKeepsTheSessionSignedIn() {
        val daemon = editInSessionRoute(width = 1280)
        compose.closePanel()
        compose.onNodeWithText(TAP_LOG_OUT).performClick()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Cancel").performClick()
        awaitGone(LEAVE_TITLE)
        idleFor(QUIET_MS)
        assertEquals(emptyList<String>(), events.toList())
        assertEquals(SESSION, routed?.sessionId)
        assertEquals("mine\n", chat.files.editor.text.toString())
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesLogOutBesideAnUnsavedEditSignsOutOnceSaveWritesTheEdit() {
        val daemon = editInSessionRoute(width = 1280)
        compose.closePanel()
        compose.onNodeWithText(TAP_LOG_OUT).performClick()
        awaitText(LEAVE_TITLE)
        val held = holdWrites(daemon)
        compose.onNodeWithText("Save").performClick()
        awaitCalls(daemon, "daemon.write_workspace_file_content", 1)
        idleFor(QUIET_MS)
        assertEquals(emptyList<String>(), events.toList())
        held.countDown()
        awaitUntil("the sign-out") { SIGNED_OUT in events }
        assertEquals(listOf(SIGNED_OUT, "closed $SESSION"), events.toList())
        assertEquals(NavStack(), router.stack)
        assertEquals("mine\n", disk["src/hello.kt"])
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesLogOutBesideAnUnsavedEditSignsOutOnDiscardWithoutWriting() {
        val daemon = editInSessionRoute(width = 1280)
        compose.closePanel()
        compose.onNodeWithText(TAP_LOG_OUT).performClick()
        awaitText(LEAVE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitUntil("the sign-out") { SIGNED_OUT in events }
        assertEquals(listOf(SIGNED_OUT, "closed $SESSION"), events.toList())
        assertEquals(NavStack(), router.stack)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
        assertEquals("fun main() {}\n", disk["src/hello.kt"])
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesLogOutClosesEveryOpenSessionAndMissionChatBeforeSigningOut() {
        openSessionRoute(width = 1280, under = listOf(Screen.Missions, Screen.Mission(OpenSession(MachineId("box"), "m1", ""))))
        val missionChat = chats.open("box", "m1")
        cleanups += { chats.close("box", "m1") }
        val sessionChat = chat
        compose.onNodeWithText(TAP_LOG_OUT).performClick()
        awaitUntil("the sign-out") { SIGNED_OUT in events }
        assertEquals(listOf(SIGNED_OUT, "closed m1", "closed $SESSION"), events.toList())
        assertEquals(NavStack(), router.stack)
        assertNotSame("the mission's chat must close", missionChat, chats.open("box", "m1"))
        assertNotSame("the session's chat must close", sessionChat, chats.open("box", SESSION))
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesBackClosesAHomeSheetOverAnUnsavedEditBeforeItAsks() {
        val daemon = editInSessionRoute(width = 1280, openedAfterHome = true)
        compose.runOnUiThread { machineSheet = true }
        awaitText("CONNECTION")
        pressBack()
        awaitGone("CONNECTION")
        idleFor(QUIET_MS)
        assertTrue(compose.onAllNodesWithText(LEAVE_TITLE).fetchSemanticsNodes().isEmpty())
        assertEquals(SESSION, routed?.sessionId)

        pressBack()
        awaitText(CLOSE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesBackClosesAHomeSheetBeforeALeavePromptThatOpensUnderIt() {
        val daemon = editInSessionRoute(width = 1280)
        compose.runOnUiThread { machineSheet = true }
        awaitText("CONNECTION")
        compose.onNodeWithText(TAP_S2).performClick()
        awaitText(LEAVE_TITLE)

        pressBack()
        awaitGone("CONNECTION")
        idleFor(QUIET_MS)
        compose.onNodeWithText(LEAVE_TITLE).assertExists()
        assertEquals(SESSION, routed?.sessionId)

        pressBack()
        awaitGone(LEAVE_TITLE)
        assertEquals(SESSION, routed?.sessionId)
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesBackAfterAHomeSheetClosesCancelsALegacyModelPromptToTheModelList() {
        models = """{"models":[{"id":"m1","displayName":"Model One","modelProvider":"anthropic","tokenMultiplier":1},""" +
            """{"id":"claude-opus-5-5","displayName":"Opus 5.5","shortDisplayName":"Opus 5.5","modelProvider":"anthropic","tokenMultiplier":1.6},""" +
            """{"id":"claude-opus-5","displayName":"Opus 5","shortDisplayName":"Opus 5","modelProvider":"anthropic","tokenMultiplier":2}]}"""
        openSessionRoute(width = 1280)
        runBlocking { chat.models.await { it.size == 3 } }
        compose.onNodeWithText("Model One").performClick()
        awaitText("Search Models")
        compose.onNodeWithText("Show legacy models (1)").performScrollTo().performClick()
        compose.onNodeWithText("Opus 5").performScrollTo().performClick()
        awaitText(SUPERSEDED)
        compose.runOnUiThread { machineSheet = true }
        awaitText("CONNECTION")
        pressBack()
        awaitGone("CONNECTION")
        compose.onNodeWithText(SUPERSEDED).assertExists()

        pressBack()
        awaitGone(SUPERSEDED)
        compose.onNodeWithText("Search Models").assertExists()
    }

    @Test
    fun anEditThatChangesNothingLeavesWithoutAsking() {
        openSessionRoute()
        compose.showPanel("Files")
        openHello()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        compose.closePanel()
        pressBack()
        awaitText(HOME)
    }

    @Test
    fun backInAnEditorThatChangedNothingReturnsToTheViewerWithoutAsking() {
        openSessionRoute()
        compose.showPanel("Files")
        openHello()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        pressBack()
        awaitText("Edit")
        assertTrue(compose.onAllNodesWithTag(FILE_EDITOR_TAG).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithText(CLOSE_TITLE).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithText(HOME).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun backInTheEditorWithAnUnsavedEditAsksAndDiscardReturnsToTheViewerThenTheTree() {
        val daemon = editInSessionRoute()
        pressBack()
        awaitText(CLOSE_TITLE)
        compose.onNodeWithText("Your edits to src/hello.kt are not saved.").assertIsDisplayed()
        compose.onNodeWithText("Discard").performClick()
        awaitGone(CLOSE_TITLE)
        awaitText("Edit")
        compose.onNodeWithText("fun main() {}").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText(HOME).fetchSemanticsNodes().isEmpty())
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)

        pressBack()
        awaitText("README.md")
        assertTrue(compose.onAllNodesWithText(HOME).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun saveInTheEditorsBackPromptWritesTheEditAndReturnsToTheViewer() {
        val daemon = editInSessionRoute()
        pressBack()
        awaitText(CLOSE_TITLE)
        compose.onAllNodesWithText("Save").onLast().performClick()
        awaitGone(CLOSE_TITLE)
        awaitText("Edit")
        compose.onNodeWithText("mine").assertIsDisplayed()
        assertEquals("mine\n", calls(daemon, "daemon.write_workspace_file_content").single()["content"]?.jsonPrimitive?.content)
        assertTrue(compose.onAllNodesWithText(HOME).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun cancelInTheEditorsBackPromptKeepsTheEdit() {
        editInSessionRoute()
        pressBack()
        awaitText(CLOSE_TITLE)
        compose.onAllNodesWithText("Cancel").onLast().performClick()
        awaitGone(CLOSE_TITLE)
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        assertEquals("mine\n", chat.files.editor.text.toString())
    }

    @Test
    fun cancelInTheEditorAsksWhenDirtyAndClosesDirectlyWhenClean() {
        val daemon = openSessionRoute()
        compose.showPanel("Files")
        openHello()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        awaitText("Edit")
        assertTrue(compose.onAllNodesWithText(CLOSE_TITLE).fetchSemanticsNodes().isEmpty())

        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        compose.onNodeWithText("Cancel").performClick()
        awaitText(CLOSE_TITLE)
        compose.onNodeWithText("Your edits to src/hello.kt are not saved.").assertIsDisplayed()
        compose.onAllNodesWithText("Cancel").onLast().performClick()
        awaitGone(CLOSE_TITLE)
        compose.onNodeWithTag(FILE_EDITOR_TAG).assertIsDisplayed()
        assertEquals("mine\n", chat.files.editor.text.toString())

        compose.onNodeWithText("Cancel").performClick()
        awaitText(CLOSE_TITLE)
        compose.onNodeWithText("Discard").performClick()
        awaitGone(CLOSE_TITLE)
        awaitText("Edit")
        compose.onNodeWithText("fun main() {}").assertIsDisplayed()
        assertEquals(0, calls(daemon, "daemon.write_workspace_file_content").size)

        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("saved\n")
        compose.onNodeWithText("Cancel").performClick()
        awaitText(CLOSE_TITLE)
        compose.onAllNodesWithText("Save").onLast().performClick()
        awaitGone(CLOSE_TITLE)
        awaitText("Edit")
        compose.onNodeWithText("saved").assertIsDisplayed()
        assertEquals("saved\n", calls(daemon, "daemon.write_workspace_file_content").single()["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun aFolderReplyFromAnOlderListingIsDropped() {
        listing = """{"files":["foo/a.txt","top.txt"],"totalFiles":30000,"truncated":true}"""
        val old = """{"files":["foo/a.txt","foo/b.txt"],"totalFiles":2,"truncated":false}"""
        folderListing = { old }
        val daemon = openFiles()
        awaitText("foo")
        val held = CountDownLatch(1)
        cleanups += { held.countDown() }
        daemon.deferUntil = { method, params -> held.takeIf { method == "daemon.list_files" && params["path"] != null } }
        compose.onNodeWithText("foo").performClick()
        awaitCalls(daemon, "daemon.list_files", 2)

        // foo is now a file, and its relisting answers empty before the old folder reply lands.
        daemon.deferUntil = { _, _ -> null }
        listing = """{"files":["foo","top.txt"],"totalFiles":30000,"truncated":true}"""
        folderListing = { """{"files":[]}""" }
        compose.closePanel()
        compose.showPanel("Files")
        awaitCalls(daemon, "daemon.list_files", 4)
        awaitText("top.txt")
        folderListing = { old }
        held.countDown()
        Thread.sleep(QUIET_MS)
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodesWithText("foo").fetchSemanticsNodes().size)
        assertTrue(compose.onAllNodesWithText("b.txt").fetchSemanticsNodes().isEmpty())
        assertEquals(setOf("foo", "top.txt"), chat.files.state.value.listing.dataOrNull?.tree?.files)
    }

    @Test
    fun aFailedSearchRunsAgainAfterAReconnect() {
        val daemon = openFiles()
        awaitText("README.md")
        daemon.failing = setOf("daemon.search_files")
        compose.onNodeWithText("Search files…").performTextInput("hel")
        awaitText("Could not load workspace files.")
        disconnect()
        daemon.failing = emptySet()
        reconnect(daemon)
        awaitText("src/hello.kt")
    }

    @Test
    fun aSearchTypedOfflineWaitsForTheConnection() {
        val scheduler = TestCoroutineScheduler()
        val searchScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        cleanups += { searchScope.cancel() }
        fun pumpUntil(what: String, done: () -> Boolean) = awaitUntil(what) {
            scheduler.runCurrent()
            done()
        }
        val daemon = openFiles(chatScope = searchScope, onIdle = { scheduler.runCurrent() })
        pumpUntil("\"README.md\" to show") { compose.onAllNodesWithText("README.md").fetchSemanticsNodes().isNotEmpty() }
        connections.value = emptyMap()
        pumpUntil("files offline") { chat.files.state.value.offline }
        compose.onNodeWithText("Search files…").performTextInput("hel")
        pumpUntil("query updated") { chat.files.state.value.query == "hel" }
        scheduler.runCurrent()
        scheduler.advanceTimeBy(FilesController.SEARCH_DELAY_MS + 100L)
        scheduler.runCurrent()
        compose.waitForIdle()
        assertFalse(chat.files.state.value.search is Loadable.Failed)
        assertTrue(compose.onAllNodesWithText("Could not load workspace files.").fetchSemanticsNodes().isEmpty())
        assertEquals(0, calls(daemon, "daemon.search_files").size)
        reconnect(daemon)
        pumpUntil("files online") { !chat.files.state.value.offline }
        scheduler.runCurrent()
        scheduler.advanceTimeBy(FilesController.SEARCH_DELAY_MS + 100L)
        scheduler.runCurrent()
        pumpUntil("\"src/hello.kt\" to show") { compose.onAllNodesWithText("src/hello.kt").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("hel"), calls(daemon, "daemon.search_files").map { it["query"]?.jsonPrimitive?.content })
    }

    @Test
    fun aFileThatFailedToReadOfflineIsReadAgainAfterAReconnect() {
        val daemon = openFiles()
        awaitText("README.md")
        disconnect()
        compose.onNodeWithText("README.md").performClick()
        awaitText("We couldn’t preview this file")
        reconnect(daemon)
        awaitText("# probe")
        compose.onNodeWithText("Edit").assertIsDisplayed()
    }

    @Test
    fun showHiddenFilesAsksForThemInTheTreeFoldersAndSearch() {
        listing = """{"files":["big/a.txt","top.txt"],"totalFiles":30000,"truncated":true}"""
        hiddenListing = """{"files":[".env.example","big/a.txt","top.txt"],"totalFiles":30001,"truncated":true}"""
        folderListing = { path -> if (path == "big") """{"files":["big/a.txt"],"totalFiles":1,"truncated":false}""" else """{"files":[]}""" }
        val daemon = openFiles()
        awaitText("top.txt")
        assertTrue(compose.onAllNodesWithText(".env.example").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("big").performClick()
        awaitCalls(daemon, "daemon.list_files", 2)
        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextInput("env")
        awaitCalls(daemon, "daemon.search_files", 1)
        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextReplacement("")
        awaitText("top.txt")

        compose.onNode(androidx.compose.ui.test.hasContentDescription("File visibility options")).performClick()
        compose.onNodeWithText("Show hidden files").performClick()
        awaitText(".env.example")
        awaitCalls(daemon, "daemon.list_files", 4)
        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextInput("env")
        awaitCalls(daemon, "daemon.search_files", 2)
        val lists = calls(daemon, "daemon.list_files").map { it["path"]?.jsonPrimitive?.content to it["showHidden"]?.jsonPrimitive?.booleanOrNull }
        assertEquals(listOf(null to false, "big" to false, null to true, "big" to true), lists)
        assertEquals(listOf(false, true), calls(daemon, "daemon.search_files").map { it["showHidden"]?.jsonPrimitive?.booleanOrNull })
    }

    @Test
    fun anEmptyTreeOffersShowHiddenFiles() {
        listing = """{"files":[],"totalFiles":0,"truncated":false}"""
        hiddenListing = """{"files":[".gitignore"],"totalFiles":1,"truncated":false}"""
        val daemon = openFiles()
        awaitText("No files in this workspace.")
        compose.onNodeWithText("Show hidden files").performClick()
        awaitText(".gitignore")
        assertEquals(true, calls(daemon, "daemon.list_files").last()["showHidden"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun aFileThatGrewPast1MBBeforeTheFullReadIsNotShown() {
        fullSizes["README.md"] = 1_000_001
        openFiles()
        awaitText("README.md")
        compose.onNodeWithText("README.md").performClick()
        awaitText("This file is too large to preview")
        assertTrue(compose.onAllNodesWithText("# probe").fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithText("Edit").fetchSemanticsNodes().isEmpty())
    }

    private lateinit var chat: ChatController
    private val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())

    /** The messages load_session answers with. */
    private var transcript = "[]"

    /** What list_models answers with, when not the scripted default. */
    private var models: String? = null

    private fun scripted() = ScriptedDaemon(transcript, answerFor = ::answer)

    private fun answer(method: String, params: JsonObject): String? = when (method) {
        "daemon.list_files" -> params["path"]?.jsonPrimitive?.content?.let(folderListing)
            ?: hiddenListing?.takeIf { params["showHidden"]?.jsonPrimitive?.booleanOrNull == true }
            ?: listing
        "daemon.search_files" -> searchAnswer
        "daemon.list_models" -> models
        "daemon.get_workspace_file_content" -> {
            val path = params.getValue("filePath").jsonPrimitive.content
            val content = disk[path]
            val size = sizes[path] ?: content?.length?.toLong() ?: 0
            when {
                content == null -> null
                // As measured, a metadataOnly answer flags no binary file; only the full read does.
                params["metadataOnly"]?.jsonPrimitive?.booleanOrNull == true -> """{"content":"","byteLength":$size,"encoding":"utf8"}"""
                path in binaries -> """{"content":"","byteLength":$size,"encoding":"utf8","isBinary":true}"""
                else -> """{"content":${JsonPrimitive(content)},"byteLength":${fullSizes[path] ?: size},"encoding":"utf8","fingerprint":"${fingerprintOf(content)}"}"""
            }
        }
        "daemon.fork_session" -> """{"newSessionId":"forked"}"""
        REWIND -> """{"newSessionId":"rewound"}"""
        "daemon.archive_session" -> """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}"""
        "daemon.write_workspace_file_content" -> {
            val content = params.getValue("content").jsonPrimitive.content
            disk[params.getValue("filePath").jsonPrimitive.content] = content
            """{"byteLength":${content.length},"fingerprint":"${fingerprintOf(content)}"}"""
        }
        else -> null
    }

    private fun openChat(
        daemon: ScriptedDaemon = scripted(),
        width: Int = 360,
        fontScale: Float = 1f,
        chatScope: CoroutineScope = scope,
        onIdle: () -> Unit = {},
        capture: (@Composable () -> Unit) -> Unit = {},
    ): ScriptedDaemon {
        val connection = runBlocking { daemons.connect(daemon) }
        connections.value = mapOf(MachineId("box") to connection)
        chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
        cleanups += { chat.close() }
        if (chatScope === scope) {
            runBlocking { chat.status.await { it == ChatStatus.Ready } }
        } else {
            val deadline = System.nanoTime() + 5_000_000_000
            while (chat.status.value != ChatStatus.Ready) {
                onIdle()
                check(System.nanoTime() < deadline) { "timed out waiting for chat ready" }
                Thread.sleep(10)
            }
        }
        val content: @Composable () -> Unit = {
            FactoryTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    Column(Modifier.width(width.dp)) { ChatScreen(chat, "Title", onBack = {}) }
                }
            }
        }
        capture(content)
        compose.setContent(content)
        return daemon
    }

    private fun openFiles(
        capture: (@Composable () -> Unit) -> Unit = {},
        chatScope: CoroutineScope = scope,
        onIdle: () -> Unit = {},
    ): ScriptedDaemon {
        val daemon = openChat(chatScope = chatScope, onIdle = onIdle, capture = capture)
        compose.showPanel("Files")
        awaitCalls(daemon, "daemon.list_files", 1, onIdle = onIdle)
        return daemon
    }

    /** src/deep/deeper/x.py open in the viewer. */
    private fun openPython() {
        openFiles()
        for (name in listOf("src", "deep", "deeper", "x.py")) {
            awaitText(name)
            compose.onNodeWithText(name).performClick()
        }
        awaitText(disk.getValue("src/deep/deeper/x.py").lineSequence().first())
    }

    private fun layoutOf(node: SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    /** What TalkBack and UIAutomator get for semantics node [id]: the platform node the Compose delegate builds. */
    private fun nodeInfo(id: Int): AccessibilityNodeInfo {
        val view = composeView(compose.activity.window.decorView) ?: error("no AndroidComposeView")
        return view.accessibilityNodeProvider.createAccessibilityNodeInfo(id) ?: error("no node $id")
    }

    private fun composeView(view: View): View? {
        if (view.javaClass.simpleName == "AndroidComposeView") return view
        if (view is ViewGroup) for (i in 0 until view.childCount) composeView(view.getChildAt(i))?.let { return it }
        return null
    }

    /** src/hello.kt open in the viewer. */
    private fun openFile(capture: (@Composable () -> Unit) -> Unit = {}): ScriptedDaemon {
        val daemon = openFiles(capture)
        awaitText("src")
        compose.onNodeWithText("src").performClick()
        awaitText("hello.kt")
        compose.onNodeWithText("hello.kt").performClick()
        awaitText(disk.getValue("src/hello.kt").lineSequence().first())
        return daemon
    }

    private lateinit var router: NavRouter

    /** What MainActivity's session lists say of the routed session's rewind. */
    private var rewindGate by mutableStateOf(RewindGate.On)

    /** The session on top, which MainActivity's notification and New session paths route over. */
    private val routed: OpenSession? get() = (router.top as? Screen.Session)?.open

    /** How often the routed session's chat closed. */
    private var closes = 0
    private lateinit var chats: ChatSessions

    /** Each chat [router] closed and each sign-out, in order. */
    private val events = CopyOnWriteArrayList<String>()

    /** Whether Home's machine sheet shows over [openSessionRoute]. */
    private var machineSheet by mutableStateOf(false)
    private val sidebar = SidebarState()

    /**
     * The session in MainActivity's [AdaptiveNav], beside a stand-in sidebar and over a stand-in New session screen, so Back and
     * the header's back really close it. [openedAfterHome] opens it once New session and its sheets are on screen, as a session
     * tapped after launch is.
     */
    private fun openSessionRoute(
        width: Int = 360,
        fontScale: Float = 1f,
        openedAfterHome: Boolean = false,
        under: List<Screen> = emptyList(),
        capture: (@Composable () -> Unit) -> Unit = {},
    ): ScriptedDaemon {
        val daemon = scripted()
        connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })
        val chats = ChatSessions(scope, connections, syntheticCredentials, broker)
        this.chats = chats
        cleanups += { chats.close("box", SESSION) }
        val sessionScreen = Screen.Session(OpenSession(MachineId("box"), SESSION, "Title"))
        val initial = if (openedAfterHome) NavStack() else NavStack(under + sessionScreen)
        router = NavRouter(
            initial = initial,
            closeChat = { machineId, sessionId ->
                events += "closed $sessionId"
                if (sessionId == SESSION) closes++
                chats.close(machineId.value, sessionId)
            },
            onLogOut = { events += SIGNED_OUT },
        )
        val content: @Composable () -> Unit = {
            FactoryTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    Column(Modifier.width(width.dp)) {
                        AdaptiveNav(
                            router = router,
                            sidebarState = sidebar,
                            overlayShown = machineSheet,
                            sidebar = {
                                Column {
                                    BasicText(TAP_SETTINGS, Modifier.clickable { router.requestFromHome(Screen.Settings, sidebar) })
                                    BasicText(TAP_S2, Modifier.clickable { router.requestFromHome(Screen.Session(OpenSession(MachineId("box"), "s2", "")), sidebar) })
                                    BasicText(TAP_ROUTED, Modifier.clickable { router.requestFromHome(Screen.Session(OpenSession(MachineId("box"), SESSION, "Title")), sidebar) })
                                    BasicText(TAP_LOG_OUT, Modifier.clickable { router.requestLogOut(sidebar) })
                                }
                            },
                            home = { BasicText(HOME) },
                            screen = { screen -> RoutedScreen(screen) },
                            overlay = {
                                MachineSheet(
                                    machine = MACHINE.takeIf { machineSheet },
                                    prefs = MachinePrefs(),
                                    endpoint = null,
                                    onSave = {},
                                    onDismiss = { machineSheet = false },
                                )
                            },
                        )
                    }
                }
            }
        }
        capture(content)
        compose.setContent(content)
        compose.waitForIdle()
        if (openedAfterHome) {
            compose.runOnUiThread { router.requestFromHome(sessionScreen) }
            compose.waitForIdle()
        }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        return daemon
    }

    @Composable
    private fun RoutedScreen(screen: Screen) {
        val session = (screen as? Screen.Session)?.open
        if (session == null || session.sessionId != SESSION) {
            BasicText("Opened ${session?.sessionId ?: (screen as? Screen.Mission)?.open?.sessionId ?: screen}")
            return
        }
        key(session.machineId, session.sessionId) {
            val controller = chats.open(session.machineId.value, session.sessionId)
            chat = controller
            // The same ways out as MainActivity's.
            ChatScreen(
                controller,
                "Title",
                onBack = { router.requestClose(screen) },
                onOpenSession = { forked -> router.requestShowSession(session.onSameMachine(forked)) },
                onArchived = { router.requestClose(screen) },
                onSpecHandoff = { handoff -> router.requestShowSession(session.onSameMachine(handoff.sessionId)) },
                onRewound = { rewound ->
                    chats.rewound(session.machineId.value, session.sessionId, rewound)
                    router.requestShowSession(session.onSameMachine(rewound.sessionId))
                },
                rewindGate = rewindGate,
            )
        }
    }
    /** src/hello.kt open in [openSessionRoute] with "mine" typed over it. */
    private fun editInSessionRoute(
        width: Int = 360,
        fontScale: Float = 1f,
        openedAfterHome: Boolean = false,
        under: List<Screen> = emptyList(),
        capture: (@Composable () -> Unit) -> Unit = {},
    ): ScriptedDaemon {
        val daemon = openSessionRoute(width, fontScale, openedAfterHome, under, capture)
        compose.showPanel("Files")
        openHello()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        return daemon
    }

    private fun openHello() {
        awaitText("src")
        compose.onNodeWithText("src").performClick()
        awaitText("hello.kt")
        compose.onNodeWithText("hello.kt").performClick()
        awaitText(disk.getValue("src/hello.kt").lineSequence().first())
    }

    /** A notification for [sessionId] tapped, as MainActivity hands it over. */
    private fun notifyFor(sessionId: String) {
        compose.runOnUiThread { router.requestShowSession(OpenSession(MachineId("box"), sessionId, "")) }
        compose.waitForIdle()
    }

    /** The rewind sheet for [ASKED], opened from the Chat tab. */
    private fun openRewind() {
        compose.closePanel()
        awaitText(ASKED)
        compose.onNodeWithText(ASKED).performTouchInput { longClick() }
        awaitText(REWIND_ITEM)
        compose.onNodeWithText(REWIND_ITEM).performClick()
        awaitText(REWIND_TITLE)
    }

    private fun openMenu(item: String) {
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Session menu")).performClick()
        awaitText(item)
        compose.onNodeWithText(item).performClick()
        // Fork and Archive ask in the session sheet before they leave.
        if (item == "Fork" || item == "Archive") {
            awaitText(if (item == "Fork") "Fork session" else "Archive this session?")
            compose.onNodeWithText(item).performClick()
        }
        compose.waitForIdle()
    }

    private fun holdWrites(daemon: ScriptedDaemon): CountDownLatch {
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.write_workspace_file_content" } }
        cleanups += { held.countDown() }
        return held
    }

    private fun holdArchives(daemon: ScriptedDaemon): CountDownLatch {
        val held = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.archive_session" } }
        cleanups += { held.countDown() }
        return held
    }

    /** Sets [content] again on each Activity a rotation recreates, as MainActivity's onCreate does. */
    private fun keepOnRecreate(content: () -> @Composable () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recreated = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (savedInstanceState != null) (activity as ComponentActivity).setContent(content = content())
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(recreated)
        cleanups += { app.unregisterActivityLifecycleCallbacks(recreated) }
    }

    private fun pressBack() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun disconnect() {
        connections.value = emptyMap()
        runBlocking { chat.status.await { it != ChatStatus.Ready } }
    }

    private fun reconnect(daemon: ScriptedDaemon) {
        connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })
    }

    private fun calls(daemon: ScriptedDaemon, method: String) = daemon.calls.filter { it.first == method }.map { it.second }

    /** Idles the UI first: Robolectric runs a click's effects only when the main looper idles. */
    private fun awaitCalls(daemon: ScriptedDaemon, method: String, count: Int, onIdle: () -> Unit = {}) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            onIdle()
            compose.waitForIdle()
            if (calls(daemon, method).size >= count) return
            check(System.nanoTime() < deadline) { "expected $count $method calls, got ${calls(daemon, method)}" }
            Thread.sleep(10)
        }
    }

    /** Keeps idling the UI, since the search delay only runs out while it idles. */
    private fun idleFor(ms: Long) {
        val deadline = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < deadline) {
            compose.waitForIdle()
            Thread.sleep(10)
        }
    }

    private fun awaitText(text: String) = awaitUntil("\"$text\" to show") { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun awaitGone(text: String) = awaitUntil("\"$text\" to go") { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }

    private fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            compose.waitForIdle()
            if (done()) return
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onNodeWithContentDescriptionText(label: String) =
        onNode(androidx.compose.ui.test.hasContentDescription(label))

    private companion object {
        const val QUIET_MS = 150L
        const val HOME = "Home stand-in"
        const val TAP_SETTINGS = "Settings in Home"
        const val TAP_S2 = "s2 in Home"
        const val TAP_ROUTED = "The routed session in Home"
        const val TAP_LOG_OUT = "Log out in Home"
        val MACHINE = MachineUi(Machine(MachineId("box"), "Workstation", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online)
        const val SIGNED_OUT = "signed out"
        const val LEAVE_TITLE = "Save changes before leaving this session?"
        const val CLOSE_TITLE = "Save changes before closing the editor?"
        const val SUPERSEDED = "This model is no longer the latest version"
        const val LEAVE_FAILED = "Could not save your edits. Try again or cancel."
        const val REWIND = "daemon.execute_rewind"
        const val REWIND_ITEM = "Rewind conversation to this message"
        const val REWIND_TITLE = "Rewind Conversation"
        const val ASKED = "Rename the helper"
        const val ONE_TURN = """[{"id":"u1","role":"user","content":[{"type":"text","text":"$ASKED"}]},
            {"id":"a1","role":"assistant","content":[{"type":"text","text":"Renamed it."}]}]"""
        const val CONFLICT = """{"code":-32006,"message":"File changed since the edit started","data":{"sessionId":"s1"}}"""

        fun fingerprintOf(content: String) = "fp-${content.hashCode()}"
    }
}

/** The QA run's file, whose docstring line went missing for TalkBack. */
private const val STOPWATCH = "\"\"\"A tiny stopwatch utility.\"\"\"\n\nimport time\n\n\nclass Stopwatch:\n    def __init__(self):\n        self._start = None\n        self.elapsed = 0.0\n\n    def start(self):\n        self._start = time.perf_counter()\n\n    def stop(self):\n        if self._start is None:\n            return self.elapsed\n        self.elapsed += time.perf_counter() - self._start\n        self._start = None\n        return self.elapsed\n"
