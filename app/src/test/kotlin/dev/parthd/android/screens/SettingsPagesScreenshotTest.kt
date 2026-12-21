package dev.parthd.android.screens

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.Screen
import dev.parthd.android.SidebarState
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.home.ExportRows
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.settings.AppSettings
import dev.parthd.android.settings.AppearanceScreen
import dev.parthd.android.settings.GeneralScreen
import dev.parthd.android.settings.shownDefaults
import dev.parthd.android.settings.SettingsScreen
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.DefaultsManagement
import dev.parthd.protocol.Managed
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Settings' index, General and Appearance on a phone and a large window, written to build/screenshots/settings for comparison with the Paper artboards V, W and X. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsPagesScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val account = Account("ada@example.com")
    private fun machine(id: String, name: String, status: MachineStatus) =
        MachineUi(Machine(MachineId(id), name, Kind.BYOM, "", "", listOf("/work/app"), null, ConnectionMode.RELAY), status)

    private val machines = listOf(machine("box", "Workstation", MachineStatus.Online), machine("laptop", "Laptop", MachineStatus.Offline))
    private val models = listOf(
        ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "medium", "high")),
        ModelInfo("m2", NonBlankString("Model Two")),
    )
    private val defaults = mapOf(
        MachineId("box") to shownDefaults(
            "box",
            DefaultSettings(
                modelId = "m1",
                reasoningEffort = "high",
                autonomyLevel = "medium",
                availableAutonomyLevels = listOf("off", "low", "medium", "high"),
                management = DefaultsManagement(autonomyLevel = Managed(disabled = true, source = "org")),
            ),
            models,
        ),
    )

    private fun shot(name: String, width: Int, height: Int, dark: Boolean = true, open: Screen, prepare: () -> Unit = {}) =
        compose.screenshot(
            "w$width-$name-${if (dark) "dark" else "light"}",
            dark = dark,
            dir = File("build/screenshots/settings"),
            width = width.dp,
            prepare = { prepare() },
        ) {
            Box(Modifier.size(width.dp, height.dp)) {
                AdaptiveNav(
                    router = remember(open) { NavRouter(NavStack(listOf(Screen.Settings, open).distinct())) },
                    sidebarState = remember { SidebarState() },
                    sidebar = { toggle -> ShotSidebar(SessionsState.Loaded(emptyList()), toggle) },
                    home = {},
                    screen = { Page(it, dark) },
                )
            }
        }

    @Composable
    private fun Page(screen: Screen, dark: Boolean) {
        when (screen) {
            Screen.SettingsGeneral -> GeneralScreen(account, machines, setOf(MachineId("box")), defaults, {}, { _, _ -> }, {})
            Screen.SettingsAppearance -> AppearanceScreen(AppSettings(), dark, {}, {})
            else -> SettingsScreen(
                account, Connection.One("Workstation"), AppSettings(), dark, {}, {}, {}, {}, {},
                exportRows = { ExportRows(ExportState.Idle, exportOpenUnhandled = false, shown = true, {}, {}, {}, {}) },
                onBack = {},
            )
        }
    }

    @Test @Config(qualifiers = "w412dp-h915dp") fun phoneIndex() = shot("index", 412, 915, open = Screen.Settings)
    @Test @Config(qualifiers = "w412dp-h915dp") fun phoneIndexLight() = shot("index", 412, 915, dark = false, open = Screen.Settings)
    @Test @Config(qualifiers = "w412dp-h915dp") fun phoneGeneral() = shot("general", 412, 915, open = Screen.SettingsGeneral)
    @Test @Config(qualifiers = "w412dp-h915dp") fun phoneAppearance() = shot("appearance", 412, 915, open = Screen.SettingsAppearance)
    @Test @Config(qualifiers = "w412dp-h915dp") fun phoneAppearanceLight() = shot("appearance", 412, 915, dark = false, open = Screen.SettingsAppearance)

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun phoneAppearanceListing() = shot("appearance-listing", 412, 915, open = Screen.SettingsAppearance) {
        compose.onNodeWithContentDescription("Preset, Midnight").performClick()
    }

    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeIndex() = shot("index", 1280, 800, open = Screen.Settings)
    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeGeneral() = shot("general", 1280, 800, open = Screen.SettingsGeneral)
    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeAppearance() = shot("appearance", 1280, 800, open = Screen.SettingsAppearance)
}
