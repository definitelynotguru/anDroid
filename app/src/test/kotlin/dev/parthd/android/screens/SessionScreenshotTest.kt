package dev.parthd.android.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.PermissionPrompt
import dev.parthd.android.chat.SessionSettingsChip
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The session screen's fixed states, written to build/screenshots/session for review. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class SessionScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val dir = File("build/screenshots/session")

    @Test
    fun modeChipsInDarkAndLightPresets() = compose.screenshot("mode-chips", dir = dir) {
        Column {
            for ((dark, appearance) in listOf(true to Appearance(), false to Appearance(), false to Appearance(light = "paper"), true to Appearance(dark = "dracula"))) {
                FactoryTheme(dark = dark, appearance = appearance) { Chips() }
            }
        }
    }

    @Composable
    private fun Chips() {
        Row(Modifier.background(FactoryTheme.colors.page).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (mode in listOf("auto", "spec", "mission")) SessionSettingsChip(SessionSettings("m", "high", interactionMode = mode, autonomyLevel = "high")) {}
        }
    }

    @Test
    fun pendingSpecAndEdit() = compose.screenshot("pending-spec-and-edit", dir = dir) {
        val request = PermissionRequest(
            "s1",
            "r1",
            toolUses = listOf(
                ToolConfirmation(ToolUse("t1", "ExitSpecMode", JsonObject(mapOf("plan" to JsonPrimitive("- one")))), "exit_spec_mode", ConfirmationDetails("exit_spec_mode")),
                ToolConfirmation(ToolUse("t2", "Edit", JsonObject(mapOf("file_path" to JsonPrimitive("a.kt")))), "edit", ConfirmationDetails("edit", impactLevel = "low")),
                ToolConfirmation(ToolUse("t3", "Execute", JsonObject(mapOf("command" to JsonPrimitive("ls"), "summary" to JsonPrimitive("List files")))), "exec", ConfirmationDetails("exec", impactLevel = "low")),
            ),
            options = listOf(PermissionOption(NonBlankString("Yes"), NonBlankString("proceed_once")), PermissionOption(NonBlankString("No"), NonBlankString("cancel"))),
        )
        Column(Modifier.padding(12.dp)) { PermissionPrompt(request, 1, 1, online = true) {} }
    }
}
