package dev.parthd.android.screens

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.MODE_NORMAL
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.NewSessionState
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionDefaults
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.settings.AppSettings
import dev.parthd.android.settings.SettingsScreen
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Settings, New session, and Chat in Midnight and Dracula, written to build/screenshots for review. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h800dp-xxhdpi")
class SettingsScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    private val dracula = Appearance(dark = "dracula")

    private fun cornerPixel(): String {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        return "#%06x".format(bitmap.getPixel(bitmap.width - 2, bitmap.height - 2) and 0xFFFFFF)
    }

    private fun settings(name: String, appearance: Appearance, dark: Boolean, bottom: Boolean = false) = compose.screenshot(
        name,
        dark = dark,
        appearance = appearance,
        prepare = { if (bottom) onNodeWithText("Dynamic loading statuses").performScrollTo() },
    ) {
        Box(Modifier.size(400.dp, 800.dp)) { SettingsScreen(AppSettings(appearance), dark = dark, onPickPreset = {}, onDisableDynamicLoadingStatuses = {}, onBack = {}) }
    }

    @Test fun settingsMidnightDark() = settings("settings-midnight-dark", Appearance(), dark = true)

    @Test fun settingsMidnightLight() = settings("settings-midnight-light", Appearance(), dark = false)

    @Test fun settingsDraculaDark() = settings("settings-dracula-dark", dracula, dark = true)

    @Test fun settingsDraculaDarkPreferences() = settings("settings-dracula-dark-preferences", dracula, dark = true, bottom = true)

    private fun home(name: String, appearance: Appearance, dark: Boolean) = compose.screenshot(name, dark = dark, appearance = appearance) {
        val machine = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", listOf("/work/app"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val defaults = SessionDefaults(SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"), listOf(ModelInfo("m1", "Model One")))
        Box(Modifier.size(400.dp, 800.dp)) {
            NewSessionScreen(listOf(machine), { it.machine.repoDirs }, { defaults }, {}, NewSessionState.Idle, { _, _, _, _ -> })
        }
    }

    @Test fun homeMidnightDark() = home("home-midnight-dark", Appearance(), dark = true)

    @Test fun homeMidnightLight() = home("home-midnight-light", Appearance(), dark = false)

    @Test
    fun homeDraculaDark() {
        home("home-dracula-dark", dracula, dark = true)
        assertEquals("#282a36", cornerPixel())
    }

    private val transcript = """[
        {"id":"u1","role":"user","content":[{"type":"text","text":"Why does the login test fail on CI?"}]},
        {"id":"a1","role":"assistant","content":[
          {"type":"thinking","thinking":"The test races the token refresh.","durationMs":12000},
          {"type":"text","text":"The test races the **token refresh**. Await it first:\n\n```kotlin\nval token = auth.refresh().await()\n```"}
        ]}
    ]"""

    private fun chat(name: String, appearance: Appearance, dark: Boolean) {
        val connection = runBlocking { daemons.connect(ScriptedDaemon(transcript)) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf("box" to connection)), syntheticCredentials, ApprovalsBroker(), scope)
        cleanups += { chat.close() }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        runBlocking { chat.state.await { it.items.size >= 3 } }
        compose.screenshot(name, dark = dark, appearance = appearance) {
            Box(Modifier.size(400.dp, 800.dp)) { ChatScreen(chat, "Fix the login race", onBack = {}) }
        }
    }

    @Test fun chatMidnightDark() = chat("chat-midnight-dark", Appearance(), dark = true)

    @Test fun chatMidnightLight() = chat("chat-midnight-light", Appearance(), dark = false)

    @Test fun chatDraculaDark() = chat("chat-dracula-dark", dracula, dark = true)
}
