package dev.parthd.android.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings

/**
 * Picks a connected machine, a folder, and the composer's model, autonomy, and mode, then starts a
 * session there. The pickers open in place of the form, since a sheet cannot stack on a sheet.
 */
@Composable
fun NewSessionSheet(
    visible: Boolean,
    machines: List<MachineUi>,
    folders: (MachineUi) -> List<String>,
    defaults: (machineId: String) -> SessionDefaults?,
    onLoadDefaults: (machineId: String) -> Unit,
    state: NewSessionState,
    onStart: (machineId: String, cwd: String, settings: SessionSettings?) -> Unit,
    onDismiss: () -> Unit,
    onCheckFolders: (MachineUi) -> Unit = {},
    legacyOverrides: (machineId: String) -> List<String> = { emptyList() },
    onKeepLegacy: (machineId: String, ModelInfo) -> Unit = { _, _ -> },
) {
    val colors = FactoryTheme.colors
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()
    val suggestions = machine?.let(folders).orEmpty()
    val folder = rememberTextFieldState()
    val machineId = machine?.machine?.id
    rememberMachineFolder(folder, machineId, suggestions)
    val creating = state == NewSessionState.Creating
    LaunchedEffect(visible, machineId) {
        if (visible && machine != null) {
            onLoadDefaults(machine.machine.id)
            onCheckFolders(machine)
        }
    }
    val loaded = machineId?.let(defaults)
    // The user's picks over the machine's defaults. They survive rotation and are dropped when the sheet closes.
    var picks by rememberSaveable(machineId, stateSaver = settingsSaver) { mutableStateOf<SessionSettings?>(null) }
    val chosen = picks ?: loaded?.settings
    var picker by remember { mutableStateOf<ComposerPicker?>(null) }
    // A failure names the folder it was for, so it shows only while that machine and folder are chosen.
    var attempted by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(visible) {
        if (!visible) {
            picks = null
            picker = null
            attempted = null
        }
    }

    val picking = picker != null && loaded != null && chosen != null
    // The form scrolls its body itself, so Cancel and Start stay pinned under any number of folders.
    BottomSheet(visible, onDismiss = { if (picker != null) picker = null else onDismiss() }, scrollable = picking && pickerScrolls(picker)) {
        val open = picker
        val settings = chosen
        if (open != null && loaded != null && settings != null) {
            BackHandler { picker = null }
            val pickModel = { model: ModelInfo ->
                picks = settings.copy(modelId = model.id, reasoningEffort = modelChange(settings, model) ?: settings.reasoningEffort)
                picker = null
            }
            PickerContent(
                picker = open,
                settings = settings,
                models = loaded.models,
                skills = emptyList(),
                mcpServers = emptyList(),
                onModel = pickModel,
                onAutonomy = {
                    picks = settings.copy(autonomyLevel = it)
                    picker = null
                },
                onMode = {
                    picks = settings.copy(interactionMode = it)
                    picker = null
                },
                legacyOverrides = machineId?.let(legacyOverrides).orEmpty(),
                onKeepLegacy = { model ->
                    machineId?.let { onKeepLegacy(it, model) }
                    pickModel(model)
                },
            )
            return@BottomSheet
        }
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(start = 16.dp, top = 16.dp, end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(stringResource(R.string.new_session), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            SectionLabel(stringResource(R.string.new_session_machine), Modifier.padding(top = 8.dp))
            if (machines.isEmpty()) {
                BasicText(stringResource(R.string.new_session_no_machine), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            }
            machines.forEach { ui ->
                PickRow(ui.machine.name, selected = ui == machine) { picked = ui.machine.id }
            }
            SectionLabel(stringResource(R.string.new_session_folder), Modifier.padding(top = 8.dp))
            FactoryTextField(folder, placeholder = stringResource(R.string.new_session_folder_hint), keyboardType = KeyboardType.Uri)
            if (suggestions.isNotEmpty()) {
                SectionLabel(stringResource(R.string.new_session_recent), Modifier.padding(top = 8.dp))
                suggestions.forEach { path ->
                    PickRow(path, selected = folder.text.toString() == path) { folder.setTextAndPlaceCursorAtEnd(path) }
                }
            }
            if (loaded != null && settings != null) {
                // A horizontal scroll gives the model chip unbounded width, which collapses its weighted name to nothing.
                FlowRow(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsChips(
                        settings,
                        loaded.models,
                        onOpen = { picker = it },
                        onCycleEffort = {
                            val model = loaded.models.firstOrNull { it.id == settings.modelId }
                            nextEffort(settings.reasoningEffort, model?.supportedReasoningEfforts.orEmpty())?.let { picks = settings.copy(reasoningEffort = it) }
                        },
                        onCycleAutonomy = { picks = settings.copy(autonomyLevel = nextAutonomy(settings.autonomyLevel, settings.availableAutonomyLevels)) },
                    )
                }
            }
        }
        Column(Modifier.padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state is NewSessionState.Failed && attempted == "$machineId\n${folder.text}") {
                BasicText(stringResource(R.string.new_session_failed, state.message), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (creating) {
                    Spinner()
                    BasicText(stringResource(R.string.new_session_creating), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
                }
                FactoryButton(stringResource(R.string.cancel), onDismiss, style = ButtonStyle.Text)
                FactoryButton(
                    stringResource(R.string.new_session_start),
                    {
                        machine?.let {
                            attempted = "${it.machine.id}\n${folder.text}"
                            onStart(it.machine.id, folder.text.toString(), chosen)
                        }
                    },
                    enabled = machine != null && folder.text.isNotBlank() && !creating,
                )
            }
        }
    }
}

private val settingsSaver = Saver<SessionSettings?, String>(
    save = { settings -> settings?.let { FrameCodec.json.encodeToString(SessionSettings.serializer(), it) } },
    restore = { FrameCodec.json.decodeFromString(SessionSettings.serializer(), it) },
)

/**
 * Keeps [folder] on the folder of [machineId], the machine the sheet shows, which changes without a tap when the picked one goes
 * offline. Each machine keeps its own text, so one that drops out and comes back gets back what was typed or picked for it, and
 * a machine with none starts at its first suggestion. A fill the user has not edited since moves to the first of [suggestions]
 * once it drops out of them, as a folder its machine reports missing does. A folder the user typed or picked stays.
 * Returns what gives a machine its folder before it shows, and clears the rest.
 */
@Composable
internal fun rememberMachineFolder(folder: TextFieldState, machineId: String?, suggestions: List<String>): (machineId: String?, path: String?) -> Unit {
    var filled by rememberSaveable { mutableStateOf<String?>(null) }
    var kept by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    var fills by rememberSaveable { mutableStateOf(setOf<String>()) }
    var shown by rememberSaveable { mutableStateOf<String?>(null) }
    var seeds by rememberSaveable { mutableIntStateOf(0) }
    fun fill(path: String?) {
        if (path == null) folder.clearText() else folder.setTextAndPlaceCursorAtEnd(path)
        filled = path
    }
    fun type(path: String) {
        folder.setTextAndPlaceCursorAtEnd(path)
        filled = null
    }
    LaunchedEffect(folder) { snapshotFlow { folder.text.toString() }.collect { if (it != filled) filled = null } }
    // One effect, so a machine's switch is settled before its suggestions can move the field.
    LaunchedEffect(machineId, suggestions, seeds) {
        if (machineId != shown) {
            shown?.let {
                kept = kept + (it to folder.text.toString())
                fills = if (filled == folder.text.toString()) fills + it else fills - it
            }
            val own = machineId?.let(kept::get)
            when {
                own == null -> fill(suggestions.firstOrNull())
                machineId in fills -> fill(own)
                else -> type(own)
            }
            shown = machineId
        }
        val path = filled ?: return@LaunchedEffect
        if (path !in suggestions && folder.text.toString() == path) fill(suggestions.firstOrNull())
    }
    return { id, path ->
        kept = if (id != null && path != null) mapOf(id to path) else emptyMap()
        fills = emptySet()
        if (path != null) type(path) else fill(null)
        shown = null
        seeds++
    }
}

@Composable
internal fun PickRow(text: String, selected: Boolean, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    BasicText(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .background(if (selected) colors.selected else colors.surfaceRaised, FactoryTheme.shapes.control)
            .padding(horizontal = 10.dp, vertical = 12.dp),
        style = FactoryTheme.type.mono.copy(color = if (selected) colors.textPrimary else colors.textSecondary),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
