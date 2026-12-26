package dev.parthd.android.settings

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import dev.parthd.android.MachineId
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.android.ui.theme.FACTORY
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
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

    private class Taps {
        var general = 0
        var appearance = 0
        var notifications = 0
        val opened = mutableListOf<String>()
    }

    @androidx.compose.runtime.Composable
    private fun Index(
        settings: AppSettings = AppSettings(),
        dark: Boolean = true,
        taps: Taps = Taps(),
        onDisable: (Boolean) -> Unit = {},
    ) = SettingsScreen(
        account = Account("ada@example.com"),
        connection = Connection.One("Box"),
        settings = settings,
        dark = dark,
        onGeneral = { taps.general++ },
        onAppearance = { taps.appearance++ },
        onNotifications = { taps.notifications++ },
        onOpenWeb = { taps.opened += it },
        onDisableDynamicLoadingStatuses = onDisable,
        exportRows = { BasicText("export rows here") },
        onBack = {},
    )

    @Test
    fun theIndexShowsTheAccountCardThenThisDeviceAndOrgGroups() {
        val taps = Taps()
        compose.setContent { FactoryTheme(dark = true) { Index(taps = taps) } }
        compose.onNodeWithText("ada@example.com").assertIsDisplayed()
        compose.onNodeWithText("General · account, session defaults").assertIsDisplayed()
        compose.onNodeWithText("THIS DEVICE").assertIsDisplayed()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        compose.onNodeWithText("Connected · Box").assertIsDisplayed()
        compose.onNodeWithText("Notifications").assertIsDisplayed()
        compose.onNodeWithText("Appearance").assertIsDisplayed()
        compose.onNodeWithText("Midnight").assertIsDisplayed()
        compose.onNodeWithText("Dynamic loading statuses").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("export rows here").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("ORG").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Manage on the web").performScrollTo().assertIsDisplayed()
        // The app keeps no haptics setting, so the group shows none.
        compose.onAllNodesWithText("Haptics", substring = true).assertCountEquals(0)

        compose.onNodeWithText("ada@example.com").performClick()
        compose.onNodeWithText("Appearance").performScrollTo().performClick()
        compose.onNodeWithText("Notifications").performScrollTo().performClick()
        compose.onNodeWithText("Manage on the web").performScrollTo().performClick()
        assertEquals(1, taps.general)
        assertEquals(1, taps.appearance)
        assertEquals(1, taps.notifications)
        assertEquals(listOf("https://app.factory.ai/settings/organization"), taps.opened)
    }

    @Test
    fun theIndexsDynamicStatusesSwitchDrivesTheStoredFlagAsBefore() {
        val store = SettingsStore.open(scope) { File(folder.root, "settings.preferences_pb") }
        compose.setContent {
            val settings by store.state.collectAsState()
            settings?.let { s -> AppTheme(s, dark = true) { Index(settings = s, onDisable = store::setDisableDynamicLoadingStatuses) } }
        }
        compose.waitUntil(5_000) { store.state.value != null }
        val switch = compose.onNodeWithText("Dynamic loading statuses").performScrollTo()
        switch.assertIsOn()
        switch.performClick()
        compose.waitUntil(5_000) { store.state.value?.disableDynamicLoadingStatuses == true }
        compose.onNodeWithText("Dynamic loading statuses").assertIsOff()
    }

    @Test
    fun theAppearanceRowNamesThePresetInUseForTheModeOnScreen() {
        compose.setContent { FactoryTheme(dark = true) { Index(settings = AppSettings(Appearance(light = "nord", dark = "dracula"))) } }
        compose.onNodeWithText("Dracula").assertIsDisplayed()
        compose.onAllNodesWithText("Nord").assertCountEquals(0)
    }

    private fun openPresets() = compose.onNodeWithContentDescription("Preset", substring = true).performClick()

    /** A preset's row in the open list, since the field above it names the one in use too. */
    private fun preset(name: String) = compose.onNode(hasText(name) and isSelectable())

    @Test
    fun pickingDraculaRecolorsTheScreenAtOnceAndKeepsIt() {
        val store = SettingsStore.open(scope) { File(folder.root, "settings.preferences_pb") }
        compose.setContent {
            val settings by store.state.collectAsState()
            settings?.let { s ->
                AppTheme(s, dark = true) {
                    AppearanceScreen(s, dark = true, onPickPreset = { store.pickPreset(it, dark = true) }, onBack = {})
                }
            }
        }
        compose.waitUntil(5_000) { store.state.value != null }
        compose.waitForIdle()
        assertEquals("#060505", cornerPixel())
        compose.onNodeWithText("Dark Theme").assertIsDisplayed()
        openPresets()
        preset("Midnight").assertIsSelected()

        preset("Dracula").performScrollTo().performClick()
        compose.waitUntil(5_000) { store.state.value?.appearance?.dark == "dracula" }
        compose.waitForIdle()

        assertEquals("#282a36", cornerPixel())
        openPresets()
        preset("Dracula").assertIsSelected()
        preset("Midnight").assertIsNotSelected()
        assertEquals(Appearance(light = FACTORY, dark = "dracula"), store.state.value?.appearance)
    }

    @Test
    fun appearanceShowsThePresetsValuesForTheModeReadOnly() {
        compose.setContent { FactoryTheme(dark = true) { AppearanceScreen(AppSettings(Appearance(dark = "factory")), dark = true, onPickPreset = {}, onBack = {}) } }
        compose.onNodeWithText("Factory").assertIsDisplayed()
        compose.onNodeWithText("Accent").assertIsDisplayed()
        compose.onNodeWithText("#FF5A00").assertIsDisplayed()
        compose.onNodeWithText("Background").assertIsDisplayed()
        compose.onNodeWithText("#121212").assertIsDisplayed()
        compose.onNodeWithText("User message bubble").assertIsDisplayed()
        compose.onNodeWithText("#212121").assertIsDisplayed()
        compose.onNodeWithText("Contrast").assertIsDisplayed()
        compose.onNodeWithText("50").assertIsDisplayed()
    }

    @Test
    fun lightModeListsOnlyThePresetsLightAllowsPlusTheOneInUse() {
        compose.setContent { FactoryTheme(dark = false) { AppearanceScreen(AppSettings(), dark = false, onPickPreset = {}, onBack = {}) } }
        compose.onNodeWithText("Light Theme").assertIsDisplayed()
        openPresets()
        preset("Factory").assertIsSelected()
        for (gone in listOf("Midnight", "Obsidian", "OLED", "Dracula", "Tokyo Night", "Synthwave '84")) compose.onAllNodesWithText(gone).assertCountEquals(0)
        for (shown in listOf("Paper", "Ayu", "Gruvbox", "Sorbet", "Catppuccin")) compose.onAllNodesWithText(shown).assertCountEquals(1)
    }

    @Test
    fun darkModeLeavesOutTheLightOnlyPresets() {
        compose.setContent { FactoryTheme(dark = true) { AppearanceScreen(AppSettings(), dark = true, onPickPreset = {}, onBack = {}) } }
        openPresets()
        for (gone in listOf("Paper", "Ayu", "Gruvbox", "Sorbet")) compose.onAllNodesWithText(gone).assertCountEquals(0)
        compose.onAllNodesWithText("Synthwave '84").assertCountEquals(1)
    }

    @Test
    fun theDynamicStatusesSwitchIsOnWhileTheyShowAndItsOffThumbStandsOutOnMidnight() {
        var settings by mutableStateOf(AppSettings())
        compose.setContent {
            FactoryTheme(dark = true) { Index(settings = settings, onDisable = { settings = settings.copy(disableDynamicLoadingStatuses = it) }) }
        }
        val switch = compose.onNodeWithText("Dynamic loading statuses").performScrollTo()
        switch.assertIsOn()
        switch.performClick()
        switch.assertIsOff()
        assertEquals(true, settings.disableDynamicLoadingStatuses)

        compose.waitForIdle()
        val row = switch.getUnclippedBoundsInRoot()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val px = { dp: Float -> (dp * bitmap.density / 160f) }
        val right = px(row.right.value)
        val centerY = px((row.top.value + row.bottom.value) / 2).toInt()
        val thumb = bitmap.getPixel((right - px(26f)).toInt(), centerY)
        val backdrop = bitmap.getPixel((right - px(1f)).toInt(), px(row.top.value + 1f).toInt())
        val ratio = contrast(thumb, backdrop)
        assertTrue("off thumb #%06x on #%06x is %.2f:1".format(thumb and 0xFFFFFF, backdrop and 0xFFFFFF, ratio), ratio >= 3.0)
    }

    private fun contrast(a: Int, b: Int): Double {
        fun luminance(color: Int) = listOf(16, 8, 0).map { shift ->
            val s = (color shr shift and 0xFF) / 255.0
            if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }.let { (r, g, b) -> 0.2126 * r + 0.7152 * g + 0.0722 * b }
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp-xxhdpi")
    fun at320dpAndTwiceTheTextTheSwitchAndPresetsStayOnScreen() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                FactoryTheme(dark = true) { Index() }
            }
        }
        val width = compose.onRoot().getUnclippedBoundsInRoot().right
        val switch = compose.onNodeWithText("Dynamic loading statuses").performScrollTo()
        switch.assertIsDisplayed()
        assertTrue(switch.getUnclippedBoundsInRoot().right <= width)
        val web = compose.onNodeWithText("Manage on the web").performScrollTo()
        web.assertIsDisplayed()
        assertTrue(web.getUnclippedBoundsInRoot().right <= width)
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp-xxhdpi")
    fun at320dpAndTwiceTheTextAppearancesPresetsStayOnScreen() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                FactoryTheme(dark = true) { AppearanceScreen(AppSettings(), dark = true, onPickPreset = {}, onBack = {}) }
            }
        }
        val width = compose.onRoot().getUnclippedBoundsInRoot().right
        openPresets()
        val synthwave = compose.onNodeWithText("Synthwave '84").performScrollTo()
        synthwave.assertIsDisplayed()
        assertTrue(synthwave.getUnclippedBoundsInRoot().right <= width)
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp-xxhdpi")
    fun theSidebarOpensSettingsFromItsFooterAt320dpAndTwiceTheText() {
        var opened = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                FactoryTheme(dark = true) {
                    Sidebar(
                        sessions = SessionsState.Loaded(emptyList()), account = Account("Ada"), connection = Connection.One("Workstation"),
                        inboxCount = 0, onToggle = {}, onNewSession = {}, onSearch = {}, onMissions = {}, onInbox = {}, onSession = {},
                        onAccount = {}, onSettings = { opened = true },
                    )
                }
            }
        }
        val width = compose.onRoot().getUnclippedBoundsInRoot().right
        val settings = compose.onNodeWithContentDescription("Settings")
        settings.assertIsDisplayed()
        assertTrue(settings.getUnclippedBoundsInRoot().right <= width)
        settings.performClick()
        assertTrue(opened)
    }

    @Test
    fun generalScreenLogOutConfirmsBeforeSigningOut() {
        var loggedOut = 0
        var back: OnBackPressedDispatcher? = null
        val boxId = MachineId("a")
        val box = MachineUi(Machine(boxId, "Box A", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online)
        val loaded = MachineDefaults.Loaded(
            settings = DefaultSettings(
                modelId = "m1",
                reasoningEffort = "high",
                autonomyLevel = "high",
                availableAutonomyLevels = listOf("off", "low", "medium", "high"),
            ),
            models = listOf(ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "medium", "high"))),
            source = Source.preview(boxId),
            live = true,
        )
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = listOf(box),
                    online = setOf(boxId),
                    defaults = mapOf(boxId to loaded),
                    onLoad = {},
                    onWrite = { _, _ -> },
                    onBack = {},
                    onLogOut = { loggedOut++ },
                )
            }
        }
        compose.onNode(hasText("Default reasoning level") and hasText("High")).performClick()
        compose.onNodeWithText("Medium").assertIsDisplayed()
        compose.onAllNodesWithText("Log out").assertCountEquals(0)
        compose.onAllNodesWithText("Your account").assertCountEquals(0)

        compose.runOnUiThread { back!!.onBackPressed() }
        compose.waitForIdle()
        compose.onAllNodesWithText("Medium").assertCountEquals(0)
        compose.onNodeWithText("Log out").assertIsDisplayed()

        compose.onNodeWithText("Log out").performClick()
        compose.onNodeWithText("Log out?").assertIsDisplayed()
        compose.onAllNodesWithText("Your account").assertCountEquals(0)
        compose.onAllNodesWithText("Log out").assertCountEquals(1)
        assertEquals(0, loggedOut)

        compose.runOnUiThread { back!!.onBackPressed() }
        compose.waitForIdle()
        compose.onAllNodesWithText("Log out?").assertCountEquals(0)
        compose.onNodeWithText("Your account").assertIsDisplayed()
        assertEquals(0, loggedOut)

        compose.onNodeWithText("Log out").performClick()
        compose.onNodeWithText("Log out?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onAllNodesWithText("Log out?").assertCountEquals(0)
        assertEquals(0, loggedOut)

        compose.onNodeWithText("Log out").performClick()
        compose.onNodeWithText("Log out?").assertIsDisplayed()
        compose.onNodeWithText("Log out").performClick()
        compose.onAllNodesWithText("Log out?").assertCountEquals(0)
        assertEquals(1, loggedOut)
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp-xxhdpi")
    fun at320dpAndTwiceTheTextConnectionLabelStaysSingleLineWithALongMachineName() {
        val longMachine = "Production Build Workstation East-01"
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                FactoryTheme(dark = true) {
                    SettingsScreen(
                        account = Account("ada@example.com"),
                        connection = Connection.One(longMachine),
                        settings = AppSettings(),
                        dark = true,
                        onGeneral = {},
                        onAppearance = {},
                        onNotifications = {},
                        onOpenWeb = {},
                        onDisableDynamicLoadingStatuses = {},
                        exportRows = {},
                        onBack = {},
                    )
                }
            }
        }
        val width = compose.onRoot().getUnclippedBoundsInRoot().right
        val label = compose.onNodeWithText("Connection", useUnmergedTree = true).assertIsDisplayed()
        val labelLayouts = mutableListOf<TextLayoutResult>()
        label.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(labelLayouts)
        val labelLayout = labelLayouts.single()
        assertEquals("Connection label must stay on one line", 1, labelLayout.lineCount)
        assertTrue("Connection label must not ellipsize", !labelLayout.isLineEllipsized(0))
        val labelBounds = label.getUnclippedBoundsInRoot()
        assertTrue("Connection label clipped past root width", labelBounds.right <= width)

        val status = compose.onNodeWithText("Connected · $longMachine", useUnmergedTree = true).assertIsDisplayed()
        val statusLayouts = mutableListOf<TextLayoutResult>()
        status.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(statusLayouts)
        assertEquals("Connection status must stay on one line", 1, statusLayouts.single().lineCount)
        val statusBounds = status.getUnclippedBoundsInRoot()
        assertTrue("Connection status clipped past root width", statusBounds.right <= width)
    }

    @Test
    fun pressingBackWhilePresetListIsOpenClosesTheListBeforeLeavingAppearance() {
        var left = 0
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            FactoryTheme(dark = true) {
                BackHandler(onBack = { left++ })
                AppearanceScreen(AppSettings(), dark = true, onPickPreset = {}, onBack = { left++ })
            }
        }
        openPresets()
        preset("Dracula").performScrollTo().assertIsDisplayed()

        compose.runOnUiThread { back!!.onBackPressed() }
        compose.waitForIdle()
        compose.onAllNodes(hasText("Dracula") and isSelectable()).assertCountEquals(0)
        assertEquals(0, left)

        compose.runOnUiThread { back!!.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, left)
    }

    @Test
    fun appearanceColorValuesAreReadOnlyAndDistinctFromTheInteractivePresetField() {
        compose.setContent {
            FactoryTheme(dark = true) {
                AppearanceScreen(AppSettings(Appearance(dark = FACTORY)), dark = true, onPickPreset = {}, onBack = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Preset", substring = true).assert(hasClickAction())
        for (text in listOf("Accent", "#FF5A00", "Background", "#121212", "User message bubble", "#212121")) {
            compose.onNodeWithText(text).assertIsDisplayed().assert(hasClickAction().not())
        }

        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val px = { dp: Float -> (dp * bitmap.density / 160f).toInt() }
        fun pixelHex(xDp: Float, yDp: Float): String = "#%06x".format(bitmap.getPixel(px(xDp), px(yDp)) and 0xFFFFFF)
        val page = cornerPixel()
        for (hex in listOf("#FF5A00", "#121212", "#212121")) {
            val bounds = compose.onNodeWithText(hex).getUnclippedBoundsInRoot()
            val above = pixelHex((bounds.left.value + bounds.right.value) / 2f, bounds.top.value - 4f)
            assertEquals("Read-only $hex should sit on page background without a Field box", page, above)
        }
    }
}
