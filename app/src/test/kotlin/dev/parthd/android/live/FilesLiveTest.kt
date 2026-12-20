package dev.parthd.android.live

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.Loadable
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.closePanel
import dev.parthd.android.chat.files.FILE_EDITOR_TAG
import dev.parthd.android.chat.files.FILE_SEARCH_TAG
import dev.parthd.android.chat.showPanel
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid
import java.io.File
import java.security.MessageDigest

/**
 * The Files tab against a real daemon's workspace, run with `scripts/live-lanes.sh run <port> '*FilesLiveTest*'`.
 * Each lane seeds the session's folder, drives the tab through [ChatScreen], and checks the disk
 * and what the daemon says against what the tab shows.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class FilesLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.let { e -> e.message ?: e.toString() } }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun lane1TheTreeShowsTheWorkspaceFoldersFirst() {
        val (live, sessionId) = openFiles()
        val listed = live.raw("daemon.list_files", buildJsonObject { put("sessionId", sessionId) })
        val paths = listed.getValue("files").jsonArray.map { it.jsonPrimitive.content }.toSet()
        println("LIVE list_files ${paths.sorted()}")
        assertEquals(SEEDED.keys, paths)
        awaitText("README.md")
        val tops = listOf("docs", "src", "build.gradle.kts", "README.md").map { top(it) }
        assertEquals("folders first, then files by name: $tops", tops.sorted(), tops)
        compose.onNodeWithText("src").performClick()
        awaitText("util.kt")
        awaitText("main")
        capture("files-live-tree")
    }

    @Test
    fun lane2SearchFindsAFileAndOpensIt() {
        openFiles()
        awaitText("README.md")
        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextInput("guide")
        awaitText("docs/guide.md")
        capture("files-live-search")
        compose.onNodeWithText("docs/guide.md").performClick()
        awaitText("# Guide")
    }

    @Test
    fun lane3AFileOpensWithItsTextAndLineNumbers() {
        openFile()
        for (line in SEEDED.getValue(UTIL).lines().filter { it.isNotEmpty() }) awaitText(line)
        compose.onNodeWithText(UTIL).assertExists()
        compose.onNodeWithText("4").assertExists()
        awaitUntil("the comment to be highlighted") { spans("/* Greets someone. */") > 0 }
        capture("files-live-viewer")
    }

    @Test
    fun lane4EditAndSaveChangesTheFileOnDisk() {
        val (live, sessionId) = openFile()
        compose.onNodeWithText("Edit").performClick()
        val edited = "fun greet(name: String) = \"Hello, \$name!\"\n\nfun main() = println(greet(\"phone\"))\n"
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement(edited)
        capture("files-live-edit")
        compose.onNodeWithText("Save").performClick()
        awaitText("Edit")
        awaitText("fun main() = println(greet(\"phone\"))")
        assertEquals(edited, File(live.folder, UTIL).readText())
        val read = live.raw("daemon.get_workspace_file_content", buildJsonObject {
            put("sessionId", sessionId)
            put("filePath", UTIL)
        })
        assertEquals(sha256(edited), read.getValue("fingerprint").jsonPrimitive.content)
        capture("files-live-saved")
    }

    @Test
    fun lane5AChangeOnDiskMidEditOffersReloadAndOverwrite() {
        val (live, _) = openFile()
        val file = File(live.folder, UTIL)
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine\n")
        file.writeText("theirs\n")
        compose.onNodeWithText("Save").performClick()
        awaitText(CONFLICT)
        assertEquals("theirs\n", file.readText())
        capture("files-live-conflict")

        compose.onNodeWithText("Reload").performClick()
        awaitUntil("the file on disk in the field") { chat.files.editor.text.toString() == "theirs\n" }
        awaitGone(CONFLICT)
        capture("files-live-reloaded")

        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("mine again\n")
        file.writeText("theirs again\n")
        compose.onNodeWithText("Save").performClick()
        awaitText(CONFLICT)
        compose.onNodeWithText("Overwrite").performClick()
        awaitText("mine again")
        awaitGone(CONFLICT)
        assertEquals("mine again\n", file.readText())
        capture("files-live-overwritten")
    }

    @Test
    fun lane6ShowHiddenFilesListsAndSearchesDotFiles() {
        val (live, sessionId) = openFiles(extra = HIDDEN)
        fun listed(showHidden: Boolean) = live.raw("daemon.list_files", buildJsonObject {
            put("sessionId", sessionId)
            put("showHidden", showHidden)
        }).getValue("files").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val plain = listed(false)
        val all = listed(true)
        println("LIVE list_files showHidden=false ${plain.sorted()} showHidden=true ${all.sorted()}")
        assertTrue("hidden files left out: $plain", plain.none { it in HIDDEN })
        assertTrue("hidden files listed: $all", all.containsAll(HIDDEN.keys))
        awaitText("README.md")
        assertTrue(compose.onAllNodesWithText(".env.example").fetchSemanticsNodes().isEmpty())

        compose.onNode(hasContentDescription("File visibility options")).performClick()
        awaitText("Show hidden files")
        compose.onNodeWithText("Show hidden files").performClick()
        awaitText(".env.example")
        awaitText(".github")
        capture("files-live-hidden")
        compose.onNodeWithTag(FILE_SEARCH_TAG).performTextInput("ci.yml")
        awaitText(".github/workflows/ci.yml")
        val searched = live.raw("daemon.search_files", buildJsonObject {
            put("sessionId", sessionId)
            put("query", "ci.yml")
        }).getValue("files").jsonArray.map { it.jsonPrimitive.content }
        println("LIVE search_files ci.yml without showHidden $searched")
    }

    @Test
    fun lane7LeavingWithAnUnsavedEditAsksAndSaveWritesTheFile() {
        var left = false
        val (live, _) = openFile(onBack = { left = true })
        val file = File(live.folder, UTIL)
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("saved on the way out\n")
        compose.closePanel()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitText("Save changes before leaving this session?")
        awaitText("Your edits to $UTIL are not saved.")
        capture("files-live-leave-prompt")
        assertFalse(left)
        assertEquals(SEEDED.getValue(UTIL), file.readText())
        compose.onNodeWithText("Save").performClick()
        awaitUntil("the session to close") { left }
        assertEquals("saved on the way out\n", file.readText())
    }

    private lateinit var chat: ChatController

    /** A session in a seeded folder with the Files tab open and its first listing in. */
    private fun openFiles(extra: Map<String, String> = emptyMap(), onBack: () -> Unit = {}): Pair<LiveDaemon, String> {
        val live = LiveDaemon().also { opened = it }
        (SEEDED + extra).forEach { (path, text) -> File(live.folder, path).apply { parentFile?.mkdirs() }.writeText(text) }
        val sessionId = live.newSession("anDroid files lane").sessionId
        chat = live.chat(sessionId)
        cleanups += { chat.close() }
        // The library's init provider does not run under Robolectric.
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme(dark = true) {
                Box(Modifier.width(400.dp).background(FactoryTheme.colors.page)) { ChatScreen(chat, "Live files", onBack = onBack) }
            }
        }
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        compose.showPanel("Files")
        awaitUntil("the first listing", LOAD_MS) { chat.files.state.value.listing.let { it is Loadable.Content || it is Loadable.Failed } }
        assertEquals(false, chat.files.state.value.listing is Loadable.Failed)
        return live to sessionId
    }

    private fun openFile(onBack: () -> Unit = {}): Pair<LiveDaemon, String> {
        val opened = openFiles(onBack = onBack)
        awaitText("src")
        compose.onNodeWithText("src").performClick()
        awaitText("util.kt")
        compose.onNodeWithText("util.kt").performClick()
        awaitText(SEEDED.getValue(UTIL).lineSequence().first())
        return opened
    }

    private fun spans(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().sumOf { node ->
        node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.sumOf { it.spanStyles.size }
    }

    private fun top(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top

    private fun capture(name: String) = save(name, compose.onRoot())

    private fun save(name: String, node: SemanticsNodeInteraction) {
        compose.waitForIdle()
        val bitmap: Bitmap = node.captureToImage().asAndroidBitmap()
        val shots = checkNotNull(opened).shots.apply { mkdirs() }
        val file = File(shots, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("LIVE screenshot ${file.absolutePath}")
    }

    private fun awaitText(text: String) = awaitUntil("\"$text\" to show") { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun awaitGone(text: String) = awaitUntil("\"$text\" to go") { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }

    private fun awaitUntil(what: String, timeoutMs: Long = TIMEOUT_MS, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            compose.waitForIdle()
            if (done()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(100)
        }
    }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val UTIL = "src/util.kt"
        const val CONFLICT = "File changed since the edit started"
        val HIDDEN = mapOf(".env.example" to "TOKEN=\n", ".github/workflows/ci.yml" to "on: push\n")
        val SEEDED = mapOf(
            "README.md" to "# Files lane\n",
            "build.gradle.kts" to "plugins { kotlin(\"jvm\") }\n",
            "docs/guide.md" to "# Guide\n",
            "src/main/App.kt" to "fun app() = Unit\n",
            UTIL to "/* Greets someone. */\nfun greet(name: String) = \"Hello, \$name\"\n\nfun main() = println(greet(\"lane\"))\n",
        )
        const val TIMEOUT_MS = 15_000L
        const val LOAD_MS = 60_000L
    }
}
