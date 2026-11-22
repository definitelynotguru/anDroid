package dev.parthd.android.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.R
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.MissionTopBar
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.SwitchRow
import dev.parthd.android.ui.theme.AppearancePreset
import dev.parthd.android.ui.theme.FactoryTheme

@Composable
internal fun SettingsScreen(
    account: Account,
    connection: Connection,
    settings: AppSettings,
    dark: Boolean,
    onGeneral: () -> Unit,
    onAppearance: () -> Unit,
    onNotifications: () -> Unit,
    onOpenWeb: (String) -> Unit,
    onDisableDynamicLoadingStatuses: (Boolean) -> Unit,
    exportRows: @Composable () -> Unit,
    onBack: () -> Unit,
) {
}

@Composable
internal fun GeneralScreen(
    account: Account,
    machines: List<MachineUi>,
    online: Set<String>,
    defaults: Map<String, MachineDefaults>,
    onLoad: (machineId: String) -> Unit,
    onWrite: (machineId: String, DefaultsWrite) -> Unit,
    onBack: () -> Unit,
) {
}

@Composable
fun AppearanceScreen(
    settings: AppSettings,
    dark: Boolean,
    onPickPreset: (String) -> Unit,
    onBack: () -> Unit,
    onDisableDynamicLoadingStatuses: (Boolean) -> Unit = {},
) {
    val colors = FactoryTheme.colors
    val current = settings.appearance.preset(dark)
    Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding()) {
        MissionTopBar(stringResource(R.string.settings_title), onBack)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            SectionLabel(stringResource(R.string.settings_appearance), Modifier.padding(top = 8.dp, bottom = 8.dp))
            BasicText(
                stringResource(if (dark) R.string.settings_dark_theme else R.string.settings_light_theme),
                style = FactoryTheme.type.title.copy(color = colors.textPrimary),
            )
            BasicText(
                stringResource(R.string.settings_preset),
                Modifier.padding(top = 8.dp, bottom = 4.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
            )
            Column(Modifier.selectableGroup()) {
                for (preset in settings.appearance.choices(dark)) {
                    PresetRow(preset, dark, selected = preset.id == current.id) { if (preset.id != current.id) onPickPreset(preset.id) }
                }
            }
            SectionLabel(stringResource(R.string.settings_preferences), Modifier.padding(top = 24.dp, bottom = 8.dp))
            // The stored flag keeps desktop's negative name, while the switch reads on for the statuses showing.
            SwitchRow(
                label = stringResource(R.string.settings_dynamic_statuses),
                help = stringResource(R.string.settings_dynamic_statuses_help),
                checked = !settings.disableDynamicLoadingStatuses,
                onChange = { onDisableDynamicLoadingStatuses(!it) },
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun PresetRow(preset: AppearancePreset, dark: Boolean, selected: Boolean, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Swatch(preset, dark)
        BasicText(preset.label, Modifier.weight(1f).padding(horizontal = 12.dp), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
        Box(Modifier.width(16.dp)) {
            if (selected) {
                Image(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    colorFilter = ColorFilter.tint(colors.accentFill),
                )
            }
        }
    }
}

@Composable
private fun Swatch(preset: AppearancePreset, dark: Boolean) {
    val palette = preset.palette(dark)
    val shape = FactoryTheme.shapes.control
    Box(
        Modifier
            .defaultMinSize(minWidth = 28.dp, minHeight = 20.dp)
            .background(palette.background, shape)
            .border(1.dp, FactoryTheme.colors.borderInner, shape)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(stringResource(R.string.settings_swatch), style = FactoryTheme.type.label.copy(fontSize = 10.sp, color = palette.accent))
    }
}
