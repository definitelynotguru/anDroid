package dev.parthd.android.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.MachineId
import dev.parthd.android.MachineIdSaver
import dev.parthd.android.R
import dev.parthd.android.chat.Choice
import dev.parthd.android.chat.ChoiceList
import dev.parthd.android.chat.ComposerPicker
import dev.parthd.android.chat.PickerContent
import dev.parthd.android.chat.autonomyDescription
import dev.parthd.android.chat.autonomyLabel
import dev.parthd.android.chat.effortLabel
import dev.parthd.android.chat.modelLabel
import dev.parthd.android.home.Account
import dev.parthd.android.home.AccountBadge
import dev.parthd.android.home.Connection
import dev.parthd.android.home.connectionText
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.FilterChip
import dev.parthd.android.missions.MissionTopBar
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.components.SwitchRow
import dev.parthd.android.ui.theme.AppearancePreset
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.SessionSettings

/** Where the Org group sends the user, since the app has no data source for organization settings. */
const val ORG_SETTINGS_URL = "https://app.factory.ai/settings/organization"

@OptIn(ExperimentalLayoutApi::class)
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
    val colors = FactoryTheme.colors
    Page(stringResource(R.string.settings_title), onBack, rememberScrollState()) {
        Row(
            Modifier
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .fillMaxWidth()
                .background(colors.surfaceRaised, FactoryTheme.shapes.control)
                .border(1.dp, colors.borderOuter, FactoryTheme.shapes.control)
                .clickable(role = Role.Button, onClick = onGeneral)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AccountBadge(account, size = 36)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                BasicText(account.name, style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicText(stringResource(R.string.settings_account_subtitle), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            }
            Chevron()
        }
        GroupLabel(stringResource(R.string.settings_this_device))
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { StatusDot(connectionColor(connection)) }
            Spacer(Modifier.width(12.dp))
            FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    stringResource(R.string.settings_connection),
                    Modifier.padding(end = 8.dp),
                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    connectionText(connection),
                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        NavRow(R.drawable.ic_bell, stringResource(R.string.settings_notifications), onNotifications, help = stringResource(R.string.settings_notifications_help), external = true)
        NavRow(R.drawable.ic_palette, stringResource(R.string.settings_appearance), onAppearance, value = settings.appearance.preset(dark).label)
        Box(Modifier.padding(start = 44.dp, end = 16.dp)) {
            // The stored flag keeps desktop's negative name, while the switch reads on for the statuses showing.
            SwitchRow(
                label = stringResource(R.string.settings_dynamic_statuses),
                help = stringResource(R.string.settings_dynamic_statuses_help),
                checked = !settings.disableDynamicLoadingStatuses,
                onChange = { onDisableDynamicLoadingStatuses(!it) },
            )
        }
        exportRows()
        GroupLabel(stringResource(R.string.settings_org))
        NavRow(R.drawable.ic_globe, stringResource(R.string.settings_manage_on_web), { onOpenWeb(ORG_SETTINGS_URL) }, external = true)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GeneralScreen(
    account: Account,
    machines: List<MachineUi>,
    online: Set<MachineId>,
    defaults: Map<MachineId, MachineDefaults>,
    onLoad: (machineId: MachineId) -> Unit,
    onWrite: (Source, DefaultsWrite) -> Unit,
    onBack: () -> Unit,
    onLogOut: (() -> Unit)? = null,
) {
    val colors = FactoryTheme.colors
    var picked by rememberSaveable(stateSaver = MachineIdSaver) { mutableStateOf<MachineId?>(null) }
    var confirmLogOut by rememberSaveable { mutableStateOf(false) }
    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull { it.machine.id in online } ?: machines.firstOrNull()
    val machineId = machine?.machine?.id
    val reachable = machineId != null && machineId in online
    LaunchedEffect(machineId, reachable) { if (machineId != null && reachable) onLoad(machineId) }
    val shown = machineId?.let { defaults[it] }
    val loaded = shown as? MachineDefaults.Loaded
    val live = reachable && loaded?.live == true
    val editable = live && loaded?.saving == null
    // Holds the id of the source whose values it opened on, so no other computer or connection, restored or not, gets its pick.
    @Suppress("UnkeyedEntityState")
    var open by rememberSaveable { mutableStateOf<Pair<String, DefaultField>?>(null) }
    LaunchedEffect(live) { if (!live) open = null }
    val logOutOpen = confirmLogOut && onLogOut != null
    val pickerField = open?.takeIf { !logOutOpen && loaded != null && it.first == loaded.source.id && editable }?.second
    val parentFocus = LocalSurfaceFocus.current
    val covered = parentFocus.covered || pickerField != null || logOutOpen
    // Tracks focus across the whole screen (account plus machine picker), not per-machine state.
    @Suppress("UnkeyedEntityState")
    var contentFocused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    Box(Modifier.fillMaxSize()) {
        LaunchedEffect(covered) { if (covered && contentFocused) focusManager.clearFocus() }
        // Page scroll covers the whole screen (account plus machine picker), so switching machines keeps scroll in place.
        @Suppress("UnkeyedEntityState")
        val scroll = rememberScrollState()
        CompositionLocalProvider(
            LocalSurfaceFocus provides SurfaceFocus(covered = covered, autoFocusApprovals = false),
        ) {
            Page(
                stringResource(R.string.settings_general),
                onBack,
                scroll,
                modifier = Modifier
                    .then(if (covered) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
                    .onFocusChanged { contentFocused = it.hasFocus }
                    .focusProperties { onEnter = { if (covered) cancelFocusChange() } }
                    .focusGroup(),
            ) {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Heading(stringResource(R.string.settings_your_account))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        AccountBadge(account, size = 40)
                        Spacer(Modifier.width(12.dp))
                        BasicText(
                            account.name,
                            Modifier.weight(1f),
                            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (onLogOut != null) {
                            Spacer(Modifier.width(8.dp))
                            FactoryButton(
                                stringResource(R.string.home_log_out),
                                {
                                    open = null
                                    confirmLogOut = true
                                },
                                style = ButtonStyle.Secondary,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Heading(stringResource(R.string.settings_session_defaults))
                    BasicText(stringResource(R.string.settings_session_defaults_help), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                    if (machines.size > 1) {
                        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (ui in machines) FilterChip(ui.machine.name, ui.machine.id == machineId) { picked = ui.machine.id }
                        }
                    }
                    if (machine == null) Caption(stringResource(R.string.account_no_computers))
                    if (machine != null && !reachable) Caption(stringResource(R.string.settings_defaults_offline, machine.machine.name))
                    when (shown) {
                        is MachineDefaults.Loaded -> {
                            Column {
                                for (field in DefaultField.entries) {
                                    val opens = editable && !shown.managed(field) && hasChoices(field, shown)
                                    DefaultRow(
                                        field,
                                        shown,
                                        onClick = if (opens) {
                                            {
                                                confirmLogOut = false
                                                open = shown.source.id to field
                                            }
                                        } else {
                                            null
                                        },
                                    )
                                }
                            }
                            shown.refused?.let { refusal ->
                                val reason = when (refusal) {
                                    is Refusal.Refused -> refusal.message
                                    is Refusal.Disconnected -> stringResource(R.string.settings_default_disconnected, machine?.machine?.name.orEmpty())
                                }
                                BasicText(
                                    stringResource(R.string.settings_default_refused, fieldName(refusal.field), reason).trim(),
                                    style = FactoryTheme.type.caption.copy(color = colors.errorText),
                                )
                            }
                            if (reachable) shown.refreshFailed?.let { FailedRead(it) { onLoad(machineId) } }
                        }
                        is MachineDefaults.Failed -> if (reachable) FailedRead(shown.message) { onLoad(machineId) }
                        MachineDefaults.Loading, null -> if (reachable) {
                            Row(Modifier.heightIn(min = 48.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Spinner()
                                Caption(stringResource(R.string.settings_defaults_loading))
                            }
                        }
                    }
                }
            }
        }
        BottomSheet(
            pickerField != null && loaded != null,
            onDismiss = { open = null },
            scroll = if (pickerField != DefaultField.Model) {
                { key(machineId) { rememberScrollState() } }
            } else {
                null
            },
        ) {
            if (pickerField == null || loaded == null) return@BottomSheet
            key(machineId) {
                DefaultPicker(pickerField, loaded) { write ->
                    open = null
                    if (write.value != loaded.value(pickerField)) onWrite(loaded.source, write)
                }
            }
        }
        BottomSheet(logOutOpen, onDismiss = { confirmLogOut = false }, scroll = null) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(stringResource(R.string.home_log_out_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
                BasicText(stringResource(R.string.home_log_out_body), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    FactoryButton(stringResource(R.string.cancel), { confirmLogOut = false }, style = ButtonStyle.Secondary)
                    FactoryButton(stringResource(R.string.home_log_out), {
                        confirmLogOut = false
                        onLogOut?.invoke()
                    })
                }
            }
        }
    }
}

@Composable
fun AppearanceScreen(settings: AppSettings, dark: Boolean, onPickPreset: (String) -> Unit, onBack: () -> Unit) {
    val colors = FactoryTheme.colors
    val current = settings.appearance.preset(dark)
    var listing by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = !LocalSurfaceFocus.current.covered && listing) { listing = false }
    Page(stringResource(R.string.settings_appearance), onBack, rememberScrollState()) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Heading(stringResource(if (dark) R.string.settings_dark_theme else R.string.settings_light_theme))
            val label = stringResource(R.string.settings_preset_field, current.label)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(role = Role.DropdownList) { listing = !listing }
                    .semantics(mergeDescendants = true) { contentDescription = label },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(stringResource(R.string.settings_preset), Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                Field {
                    Swatch(current, dark)
                    BasicText(current.label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1)
                    Image(
                        painterResource(if (listing) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down),
                        null,
                        Modifier.size(14.dp),
                        colorFilter = ColorFilter.tint(colors.textSecondary),
                    )
                }
            }
            if (listing) {
                Column(Modifier.fillMaxWidth().border(1.dp, colors.borderInner, FactoryTheme.shapes.control).selectableGroup()) {
                    for (preset in settings.appearance.choices(dark)) {
                        PresetRow(preset, dark, selected = preset.id == current.id) {
                            listing = false
                            if (preset.id != current.id) onPickPreset(preset.id)
                        }
                    }
                }
            }
            Rule()
            val palette = current.palette(dark)
            ValueRow(stringResource(R.string.settings_accent), null) { ColorValue(palette.accent) }
            ValueRow(stringResource(R.string.settings_background), null) { ColorValue(palette.background) }
            ValueRow(stringResource(R.string.settings_bubble), stringResource(R.string.settings_bubble_help)) { ColorValue(palette.bubble) }
            ValueRow(stringResource(R.string.settings_contrast), stringResource(R.string.settings_contrast_help)) {
                BasicText(palette.contrast.toString(), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
            }
        }
    }
}

@Composable
private fun Page(
    title: String,
    onBack: () -> Unit,
    scroll: ScrollState,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(FactoryTheme.colors.page).then(modifier).safeDrawingPadding()) {
        MissionTopBar(title, onBack)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(bottom = 16.dp)) {
            Column(Modifier.widthIn(max = 720.dp), content = content)
        }
    }
}

@Composable
private fun GroupLabel(text: String) = SectionLabel(text, Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp))

@Composable
private fun Heading(text: String) =
    BasicText(text, Modifier.padding(top = 8.dp), style = FactoryTheme.type.ui.copy(color = FactoryTheme.colors.textPrimary, fontWeight = FontWeight.Medium))

@Composable
private fun Caption(text: String) = BasicText(text, style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textSecondary))

@Composable
private fun FailedRead(message: String, onRetry: () -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    BasicText(message, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.errorText))
    FactoryButton(stringResource(R.string.retry), onRetry, style = ButtonStyle.Text)
}

@Composable
private fun Chevron() = Image(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(FactoryTheme.colors.textTertiary))

@Composable
private fun NavRow(icon: Int, label: String, onClick: () -> Unit, help: String? = null, value: String? = null, external: Boolean = false) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            BasicText(label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
            help?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary)) }
        }
        value?.let { BasicText(it, Modifier.padding(horizontal = 8.dp), style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 1) }
        if (external) {
            Image(painterResource(R.drawable.ic_external_link), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
        } else {
            Chevron()
        }
    }
}

@Composable
private fun connectionColor(connection: Connection): Color = when (connection) {
    is Connection.One, is Connection.Many -> FactoryTheme.colors.successFill
    Connection.Connecting -> FactoryTheme.colors.warningFill
    Connection.Offline, Connection.NoComputers -> FactoryTheme.colors.textTertiary
}

@Composable
private fun Field(content: @Composable () -> Unit) {
    Row(
        Modifier
            .heightIn(min = 36.dp)
            .background(FactoryTheme.colors.surface, FactoryTheme.shapes.control)
            .border(1.dp, FactoryTheme.colors.borderInner, FactoryTheme.shapes.control)
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
private fun Rule() = Box(Modifier.fillMaxWidth().height(1.dp).background(FactoryTheme.colors.borderOuter))

@Composable
private fun ValueRow(label: String, help: String?, value: @Composable () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
            help?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary)) }
        }
        value()
    }
    Rule()
}

@Composable
private fun ColorValue(color: Color) = Row(
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Box(Modifier.size(14.dp).background(color, FactoryTheme.shapes.control).border(1.dp, FactoryTheme.colors.borderInner, FactoryTheme.shapes.control))
    BasicText("#%06X".format(color.toArgb() and 0xFFFFFF), style = FactoryTheme.type.mono.copy(color = FactoryTheme.colors.textTertiary))
}

@Composable
private fun fieldLabel(field: DefaultField) = stringResource(
    when (field) {
        DefaultField.Model -> R.string.settings_default_model
        DefaultField.Reasoning -> R.string.settings_default_reasoning
        DefaultField.Autonomy -> R.string.settings_default_autonomy
    },
)

@Composable
private fun fieldName(field: DefaultField) = stringResource(
    when (field) {
        DefaultField.Model -> R.string.settings_field_model
        DefaultField.Reasoning -> R.string.settings_field_reasoning
        DefaultField.Autonomy -> R.string.settings_field_autonomy
    },
)

private fun efforts(loaded: MachineDefaults.Loaded): List<String> =
    loaded.models.firstOrNull { it.id == loaded.value(DefaultField.Model) }?.supportedReasoningEfforts.orEmpty()

private fun hasChoices(field: DefaultField, loaded: MachineDefaults.Loaded): Boolean = when (field) {
    DefaultField.Model -> loaded.models.isNotEmpty()
    DefaultField.Reasoning -> efforts(loaded).isNotEmpty()
    DefaultField.Autonomy -> true
}

@Composable
private fun valueLabel(field: DefaultField, loaded: MachineDefaults.Loaded): String {
    val value = loaded.value(field) ?: return stringResource(R.string.settings_default_unset)
    return when (field) {
        DefaultField.Model -> modelLabel(value, loaded.models)
        DefaultField.Reasoning -> effortLabel(value)
        DefaultField.Autonomy -> autonomyLabel(value)
    }
}

@Composable
private fun DefaultRow(field: DefaultField, loaded: MachineDefaults.Loaded, onClick: (() -> Unit)?) {
    val colors = FactoryTheme.colors
    val saving = loaded.saving?.field == field
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.DropdownList, onClick = onClick) else Modifier.semantics(mergeDescendants = true) {})
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(fieldLabel(field), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
            if (loaded.managed(field)) BasicText(stringResource(R.string.settings_default_managed), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }
        if (saving) Spinner(Modifier.padding(end = 8.dp))
        Field {
            BasicText(
                valueLabel(field, loaded),
                Modifier.widthIn(max = 180.dp),
                style = FactoryTheme.type.ui.copy(color = if (onClick != null || saving) colors.textPrimary else colors.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (onClick != null) Image(painterResource(R.drawable.ic_chevron_down), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        }
    }
    Rule()
}

@Composable
private fun ColumnScope.DefaultPicker(field: DefaultField, loaded: MachineDefaults.Loaded, onPick: (DefaultsWrite) -> Unit) {
    val settings = loaded.settings
    val session = SessionSettings(
        modelId = settings.modelId.orEmpty(),
        reasoningEffort = settings.reasoningEffort.orEmpty(),
        autonomyLevel = settings.autonomyLevel,
        availableAutonomyLevels = settings.availableAutonomyLevels,
    )
    when (field) {
        DefaultField.Model -> PickerContent(
            ComposerPicker.Model, session, loaded.models, emptyList(), emptyList(),
            onModel = { onPick(DefaultsWrite(field, it.id)) }, onAutonomy = {}, onMode = {}, legacyOverrides = settings.legacyModelOverrides,
            onKeepLegacy = { onPick(DefaultsWrite(field, it.id, keepLegacy = true)) },
        )
        DefaultField.Autonomy -> PickerContent(
            ComposerPicker.Autonomy, session, loaded.models, emptyList(), emptyList(),
            onModel = {}, onAutonomy = { onPick(DefaultsWrite(field, it)) }, onMode = {},
        )
        DefaultField.Reasoning -> ChoiceList(fieldLabel(field), efforts(loaded).map { Choice(it, effortLabel(it), null) }, settings.reasoningEffort) {
            onPick(DefaultsWrite(field, it))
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
            .background(if (selected) colors.selected else Color.Transparent)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp),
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
