package dev.parthd.android.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ToolStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.TranscriptRow
import dev.parthd.android.Loadable
import dev.parthd.android.chat.changes.ChangesPane
import dev.parthd.android.chat.changes.ChangesState
import dev.parthd.android.chat.changes.DiffContent
import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.scopesOf
import dev.parthd.android.chat.diff.InlineDiff
import dev.parthd.android.chat.diff.lineDiff
import dev.parthd.android.chat.diff.FileDiff
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.PullRequestStatus
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val sampleUnstaged = """
diff --git a/app/src/main/kotlin/Auth.kt b/app/src/main/kotlin/Auth.kt
--- a/app/src/main/kotlin/Auth.kt
+++ b/app/src/main/kotlin/Auth.kt
@@ -12,7 +12,8 @@ class Auth(private val api: Api) {
     suspend fun login(user: String): Token {
-        val token = api.refresh(user)
-        scope.launch { cache.put(user, token) }
+        // Await the refresh so the cache never races a second login.
+        val token = api.refresh(user).await()
+        cache.put(user, token)
         return token
     }
 
diff --git a/docs/auth.md b/docs/auth.md
new file mode 100644
--- /dev/null
+++ b/docs/auth.md
@@ -0,0 +1,3 @@
+# Auth
+
+Login awaits the token refresh before caching it.
""".trimStart()

private val sampleDiff = GitDiff(
    diff = sampleUnstaged,
    branch = "fix/login-race",
    baseBranch = "main",
    defaultBranch = NonBlankString("main"),
    remoteUrl = NonBlankString("git@github.com:factory/app.git"),
    files = listOf(GitDiffFile("app/src/main/kotlin/Auth.kt", 3, 2, "modified"), GitDiffFile("docs/auth.md", 3, 0, "added")),
    totalAdditions = 6,
    totalDeletions = 2,
    unstagedDiff = sampleUnstaged,
    unstagedFiles = listOf(GitDiffFile("app/src/main/kotlin/Auth.kt", 3, 2, "modified"), GitDiffFile("docs/auth.md", 3, 0, "added")),
    unstagedTotalAdditions = 6,
    unstagedTotalDeletions = 2,
    pullRequestStatus = PullRequestStatus("none"),
)

private val sampleChanges = ChangesState(body = Loadable.Content(DiffContent.Available(sampleDiff, scopesOf(sampleDiff))))

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1400dp-xxhdpi")
class ChangesScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun changesDark() = compose.screenshot("changes-dark") { Pane() }

    @Test
    fun changesLight() = compose.screenshot("changes-light", dark = false) { Pane() }

    @Test
    fun gitTranscriptDark() = compose.screenshot("changes-transcript-dark") { GitTranscript() }

    @Test
    fun gitTranscriptLight() = compose.screenshot("changes-transcript-light", dark = false) { GitTranscript() }
}

@androidx.compose.runtime.Composable
private fun Pane() {
    Box(Modifier.height(820.dp)) {
        ChangesPane(sampleChanges, working = false, onRefresh = {}, onCommit = { _, _ -> }, onAction = {}, onOpenMenu = {})
    }
}

@androidx.compose.runtime.Composable
private fun GitTranscript() {
    val edit = FileDiff(
        "app/src/main/kotlin/Auth.kt",
        lines = lineDiff(
            "fun login(user: String): Token {\n    val token = api.refresh(user)\n    return token\n}",
            "fun login(user: String): Token {\n    val token = api.refresh(user).await()\n    return token\n}",
            startLine = 12,
        ),
    )
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TranscriptRow(TranscriptItem.ToolRun("e1", "Edit", "Edit", "app/src/main/kotlin/Auth.kt", ToolStatus.Done, diff = listOf(edit)))
        InlineDiff(edit, numbers = true)
        TranscriptRow(TranscriptItem.GitActionRow("g1", GitAction.CommitAndPush, running = true))
        TranscriptRow(TranscriptItem.GitActionRow("g2", GitAction.CreatePullRequest))
    }
}
