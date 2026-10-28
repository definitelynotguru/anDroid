package dev.parthd.android.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.HomeScreen
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class SettingsScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }

    /** The bottom right corner, which only the page background fills. */
    private fun cornerPixel(): String {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        return "#%06x".format(bitmap.getPixel(bitmap.width - 2, bitmap.height - 2) and 0xFFFFFF)
    }

    @Test
    fun pickingDraculaRecolorsTheScreenAtOnceAndKeepsIt() {
        val store = SettingsStore.open(scope) { File(folder.root, "settings.preferences_pb") }
        compose.setContent {
            val settings by store.state.collectAsState()
            settings?.let { s ->
                AppTheme(s, dark = true) {
                    SettingsScreen(s, dark = true, onPickPreset = { store.pickPreset(it, dark = true) }, onDisableDynamicLoadingStatuses = store::setDisableDynamicLoadingStatuses, onBack = {})
                }
            }
        }
        compose.waitUntil(5_000) { store.state.value != null }
        compose.waitForIdle()
        assertEquals("#060505", cornerPixel())
        compose.onNodeWithText("Dark Theme").assertIsDisplayed()
        compose.onNodeWithText("Midnight").assertIsSelected()

        compose.onNodeWithText("Dracula").performScrollTo().performClick()
        compose.waitUntil(5_000) { store.state.value?.appearance?.dark == "dracula" }
        compose.waitForIdle()

        assertEquals("#282a36", cornerPixel())
        compose.onNodeWithText("Dracula").assertIsSelected()
        compose.onNodeWithText("Midnight").assertIsNotSelected()
        assertEquals(Appearance(light = "midnight", dark = "dracula"), store.state.value?.appearance)
    }

    @Test
    fun lightModeListsOnlyThePresetsLightAllowsPlusTheOneInUse() {
        compose.setContent { FactoryTheme(dark = false) { SettingsScreen(AppSettings(), dark = false, onPickPreset = {}, onDisableDynamicLoadingStatuses = {}, onBack = {}) } }
        compose.onNodeWithText("Light Theme").assertIsDisplayed()
        compose.onNodeWithText("Midnight").assertIsSelected()
        for (gone in listOf("Obsidian", "OLED", "Dracula", "Tokyo Night", "Synthwave '84")) compose.onAllNodesWithText(gone).assertCountEquals(0)
        for (shown in listOf("Factory", "Paper", "Ayu", "Gruvbox", "Sorbet", "Catppuccin")) compose.onAllNodesWithText(shown).assertCountEquals(1)
    }

    @Test
    fun darkModeLeavesOutTheLightOnlyPresets() {
        compose.setContent { FactoryTheme(dark = true) { SettingsScreen(AppSettings(), dark = true, onPickPreset = {}, onDisableDynamicLoadingStatuses = {}, onBack = {}) } }
        for (gone in listOf("Paper", "Ayu", "Gruvbox", "Sorbet")) compose.onAllNodesWithText(gone).assertCountEquals(0)
        compose.onAllNodesWithText("Synthwave '84").assertCountEquals(1)
    }

    @Test
    fun theDynamicStatusesSwitchCopiesDesktop() {
        var settings by mutableStateOf(AppSettings())
        compose.setContent {
            FactoryTheme(dark = true) {
                SettingsScreen(settings, dark = true, onPickPreset = {}, onDisableDynamicLoadingStatuses = { settings = settings.copy(disableDynamicLoadingStatuses = it) }, onBack = {})
            }
        }
        compose.onNodeWithText("Choose whether Droid shows dynamic loading messages.").performScrollTo().assertIsDisplayed()
        val switch = compose.onNodeWithText("Disable dynamic loading statuses")
        switch.assertIsOff()
        switch.performClick()
        switch.assertIsOn()
        assertEquals(true, settings.disableDynamicLoadingStatuses)
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp-xxhdpi")
    fun at320dpAndTwiceTheTextTheSwitchAndPresetsStayOnScreen() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                FactoryTheme(dark = true) { SettingsScreen(AppSettings(), dark = true, onPickPreset = {}, onDisableDynamicLoadingStatuses = {}, onBack = {}) }
            }
        }
        val width = compose.onRoot().getUnclippedBoundsInRoot().right
        val switch = compose.onNodeWithText("Disable dynamic loading statuses").performScrollTo()
        switch.assertIsDisplayed()
        assertTrue(switch.getUnclippedBoundsInRoot().right <= width)
        val synthwave = compose.onNodeWithText("Synthwave '84").performScrollTo()
        synthwave.assertIsDisplayed()
        assertTrue(synthwave.getUnclippedBoundsInRoot().right <= width)
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp-xxhdpi")
    fun homeOpensSettingsFromBesideLogOutAt320dpAndTwiceTheText() {
        var opened = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                FactoryTheme(dark = true) {
                    HomeScreen(
                        machines = emptyList(), loaded = true, notice = null, onMachine = {}, onWake = {}, onRetry = {},
                        exportState = ExportState.Idle, exportOpenUnhandled = false, onExport = {}, onShareExport = {}, onOpenExport = {},
                        onDismissExport = {}, onShareDiagnostics = {}, onLogOut = {}, sessions = SessionsState.Loaded(emptyList()),
                        onSession = {}, onNewSession = {}, onSettings = { opened = true },
                    )
                }
            }
        }
        val width = compose.onRoot().getUnclippedBoundsInRoot().right
        val logOut = compose.onNodeWithText("Log out")
        logOut.assertIsDisplayed()
        assertTrue(logOut.getUnclippedBoundsInRoot().right <= width)
        compose.onNodeWithText("Settings").assertIsDisplayed().performClick()
        assertTrue(opened)
    }
}
