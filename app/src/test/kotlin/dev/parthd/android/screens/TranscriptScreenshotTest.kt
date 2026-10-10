package dev.parthd.android.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ToolStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.TranscriptRow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal val sampleTranscript = listOf(
    TranscriptItem.UserMessage("u1", "Fix the flaky login test and explain the cause."),
    TranscriptItem.Thinking("t1", "m1", "The test races the **token refresh**.", streaming = false, durationMs = 12_000),
    TranscriptItem.ExploredGroup(
        "g1",
        listOf(
            TranscriptItem.ToolRun("r1", "Read", "Read", "app/src/LoginTest.kt", ToolStatus.Done),
            TranscriptItem.ToolRun("r2", "Read", "Read", "app/src/Auth.kt", ToolStatus.Done),
        ),
    ),
    TranscriptItem.ToolRun("r3", "Grep", "Grepped for", "\"refreshToken\" in app/src", ToolStatus.Done),
    TranscriptItem.ToolRun("r4", "Execute", "Execute", "./gradlew test --tests LoginTest", ToolStatus.Error, result = "1 test failed"),
    TranscriptItem.ToolRun("r5", "Edit", "Edit", "app/src/Auth.kt", ToolStatus.Done),
    TranscriptItem.AssistantText("a1", "m1", "The refresh ran on a **second thread**. I now await it in `login()`.", streaming = false),
    TranscriptItem.ToolRun("r6", "Execute", "Execute", "./gradlew test", ToolStatus.Running),
    TranscriptItem.Interrupted("i1"),
)

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1400dp-xxhdpi")
class TranscriptScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun transcriptDark() = compose.screenshot("transcript-dark") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            sampleTranscript.forEach { TranscriptRow(it) }
        }
    }

    @Test
    fun transcriptLight() = compose.screenshot("transcript-light", dark = false) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            sampleTranscript.forEach { TranscriptRow(it) }
        }
    }
}
