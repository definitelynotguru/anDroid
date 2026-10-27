package dev.parthd.android.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.AttachButton
import dev.parthd.android.chat.Composer
import dev.parthd.android.chat.ComposerPicker
import dev.parthd.android.chat.ComposerPrompt
import dev.parthd.android.chat.LoadingChips
import dev.parthd.android.chat.ModelChip
import dev.parthd.android.chat.PickerContent
import dev.parthd.android.chat.SendBlock
import dev.parthd.android.chat.SessionSettingsChip
import dev.parthd.android.chat.SessionSettingsList
import dev.parthd.android.chat.StatusMode
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.SkillInfo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val sampleModels = listOf(
    ModelInfo("droid-auto", "Droid Auto", modelProvider = "factory", kind = "router"),
    ModelInfo("claude-opus-5-5", "Claude Opus 5.5", "Opus 5.5", "anthropic", listOf("low", "medium", "high", "xhigh", "max"), "high"),
    ModelInfo("glm-5.3", "GLM-5.3", modelProvider = "factory", supportedReasoningEfforts = listOf("none", "high")),
    ModelInfo("claude-sonnet-5", "Claude Sonnet 5", "Sonnet 5", "anthropic", listOf("low", "medium", "high")),
    ModelInfo("gpt-6-sol", "GPT-6 Sol", modelProvider = "openai", supportedReasoningEfforts = listOf("off", "low", "medium", "high")),
    ModelInfo("gemini-4-pro", "Gemini 4 Pro", modelProvider = "google"),
    ModelInfo("grok-5", "Grok 5", modelProvider = "xai"),
    ModelInfo("my-llama", "My Llama 70B", modelProvider = "generic-chat-completion-api", isCustom = true),
)

private val normal = SessionSettings("claude-opus-5-5", "high", interactionMode = "auto", autonomyLevel = "low")
private val spec = normal.copy(interactionMode = "spec", autonomyLevel = "high")

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1400dp-xxhdpi")
class ComposerScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun composerDark() = compose.screenshot("composer-dark") { States() }

    @Test
    fun composerLight() = compose.screenshot("composer-light", dark = false) { States() }

    @Test
    fun settingsSheetDark() = compose.screenshot("composer-settings-dark") { Settings() }

    @Test
    fun settingsSheetLight() = compose.screenshot("composer-settings-light", dark = false) { Settings() }

    @Test
    fun modelSheetDark() = compose.screenshot("composer-models-dark") { Models() }

    @Test
    fun modelSheetLight() = compose.screenshot("composer-models-light", dark = false) { Models() }
}

@Composable
private fun States() {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Composer(
            draft = rememberTextFieldState(),
            prompt = ComposerPrompt.NewSession,
            status = StatusMode.Idle,
            queued = 0,
            working = false,
            block = SendBlock.Empty,
            onSend = {},
            onStop = {},
            controls = { Controls(normal) },
            rotatePhrases = false,
        )
        Composer(
            draft = rememberTextFieldState("Also run the lint task before you push"),
            prompt = ComposerPrompt.FollowUp,
            status = StatusMode.Pondering,
            queued = 2,
            working = true,
            block = null,
            onSend = {},
            onStop = {},
            controls = { Controls(spec) },
            rotatePhrases = false,
        )
        Composer(
            draft = rememberTextFieldState(),
            prompt = ComposerPrompt.SelectOption,
            status = StatusMode.Waiting,
            queued = 0,
            working = true,
            block = SendBlock.PendingPermission,
            onSend = {},
            onStop = {},
            controls = { Controls(normal.copy(modelId = "glm-5.3", reasoningEffort = "none")) },
            rotatePhrases = false,
        )
        Composer(
            draft = rememberTextFieldState(),
            prompt = ComposerPrompt.WaitingForSession,
            status = StatusMode.Idle,
            queued = 0,
            working = false,
            block = SendBlock.NotReady,
            onSend = {},
            onStop = {},
            controls = {
                AttachButton {}
                LoadingChips()
            },
            rotatePhrases = false,
        )
    }
}

@Composable
private fun RowScope.Controls(settings: SessionSettings) {
    AttachButton {}
    ModelChip(settings, sampleModels, {}, {}, Modifier.weight(1f, fill = false))
    SessionSettingsChip(settings) {}
}

@Composable
private fun Settings() {
    Column(Modifier.fillMaxWidth().background(FactoryTheme.colors.surfaceRaised)) {
        SessionSettingsList(
            spec,
            listOf(SessionEvent.McpServer("linear", "connected"), SessionEvent.McpServer("db", "connecting")),
            listOf(SkillInfo("review"), SkillInfo("commit")),
        ) {}
    }
}

@Composable
private fun Models() {
    Column(Modifier.fillMaxWidth().background(FactoryTheme.colors.surfaceRaised)) {
        PickerContent(ComposerPicker.Model, normal, sampleModels, emptyList(), emptyList(), {}, {}, {})
    }
}
