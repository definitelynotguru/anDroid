package dev.parthd.android.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.LocalSidebarToggle
import dev.parthd.android.R
import dev.parthd.android.SidebarToggle
import dev.parthd.android.StartNotice
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.lastSegment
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
import kotlinx.serialization.Serializable

internal const val NEW_SESSION_MACHINE_TAG = "new session machine"
internal const val NEW_SESSION_FOLDER_TAG = "new session folder"

private sealed interface StartPicker {
    data object Machine : StartPicker
    data object Folder : StartPicker
    data class Setting(val picker: ComposerPicker) : StartPicker
}

/**
 * Desktop's start screen: the mark, "What should we work on?", the composer with the model, autonomy, and mode chips, and a
 * machine and a folder chip under it. Send starts a session on that machine in that folder with the message as its first turn.
 * The machine, folder, and settings pickers open as sheets over the screen.
 */
@Composable
fun NewSessionScreen(
    machines: List<MachineUi>,
    folders: (MachineUi) -> List<String>,
    defaults: (machineId: String) -> SessionDefaults?,
    onLoadDefaults: (machineId: String) -> Unit,
    turn: FirstTurn?,
    onStart: (machineId: String, cwd: String, settings: SessionSettings?, message: String, retiringAttempt: String?) -> Boolean,
    onCheckFolders: (MachineUi) -> Unit = {},
    legacyOverrides: (machineId: String) -> List<String> = { emptyList() },
    onKeepLegacy: (machineId: String, ModelInfo) -> Unit = { _, _ -> },
    notices: List<StartNotice> = emptyList(),
    onOpenNotice: (StartNotice) -> Unit = {},
    turns: List<FirstTurn> = listOfNotNull(turn),
    onDiscardTurn: (attempt: String) -> Boolean = { true },
    onRetryUnknown: (attempt: String) -> Boolean = { true },
) {
    val colors = FactoryTheme.colors
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    // The machine a message that came back was written for, so it goes nowhere else until the user picks another.
    var intended by rememberSaveable { mutableStateOf<String?>(null) }
    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()?.takeIf { intended == null }
    val machineId = machine?.machine?.id
    val suggestions = machine?.let(folders).orEmpty()
    @Suppress("UnkeyedEntityState")
    val folder = rememberTextFieldState()
    val placeFolder = rememberMachineFolder(folder, machineId, suggestions)
    LaunchedEffect(machineId) {
        if (machine != null) {
            onLoadDefaults(machine.machine.id)
            onCheckFolders(machine)
        }
    }
    val loaded = machineId?.let(defaults)
    // Only the fields the user picked per machine, kept across switches and rotation, so unpicked fields follow fresh defaults.
    @Suppress("UnkeyedEntityState")
    var picks by rememberSaveable(stateSaver = picksSaver) { mutableStateOf(mapOf<String, SettingPicks>()) }
    val machinePicks = machineId?.let(picks::get)
    val chosen = loaded?.let { (machinePicks ?: SettingPicks()).applyTo(it) }
    val pick = { update: SettingPicks.() -> SettingPicks ->
        machineId?.let { id -> picks = picks + (id to (picks[id] ?: SettingPicks()).update()) }
    }
    @Suppress("UnkeyedEntityState")
    val draft = rememberTextFieldState()
    // The machine and folder a start went to. Its failure shows until the user picks another, so a folder that moves on by
    // itself while the start runs keeps the reason beside the message it gave back.
    @Suppress("UnkeyedEntityState")
    var attempted by rememberSaveable { mutableStateOf<String?>(null) }
    // The try whose failure was handled once, and the try whose text the composer holds. They differ once an older failure
    // shows while the composer still holds a newer one, so the composer's try is never also offered as a Retry row.
    @Suppress("UnkeyedEntityState")
    var recovered by rememberSaveable { mutableStateOf<String?>(null) }
    @Suppress("UnkeyedEntityState")
    var recoveredInComposer by rememberSaveable { mutableStateOf<String?>(null) }
    // Emptying the composer lets go of its try at once, so the try shows as its own row while the user types something else.
    LaunchedEffect(draft) {
        snapshotFlow { draft.text.isBlank() }.collect { blank -> if (blank) recoveredInComposer = null }
    }
    @Suppress("UnkeyedEntityState")
    var saveFailed by rememberSaveable { mutableStateOf(false) }
    val failedTurns = turns.failedOnNewSession()
    val activeFailed = turn?.takeIf { it.phase is FirstTurnPhase.Failed } ?: failedTurns.firstOrNull()
    val composerTurn = failedTurns.firstOrNull { it.attempt == recoveredInComposer }
    val unknownTurns = turns.unknownTurns()
    LaunchedEffect(activeFailed) {
        val failed = activeFailed ?: run {
            recovered = null
            return@LaunchedEffect
        }
        if (failed.attempt == recovered) return@LaunchedEffect
        recovered = failed.attempt
        saveFailed = false
        if (composerTurn == null && draft.text.isBlank()) {
            draft.setTextAndPlaceCursorAtEnd(failed.text)
            recoveredInComposer = failed.attempt
            picked = failed.machineId
            intended = failed.machineId
            placeFolder.place(failed.machineId, failed.cwd)
        }
        attempted = "${failed.machineId}\n${failed.cwd}"
    }
    val creating = turn?.phase is FirstTurnPhase.Creating
    @Suppress("UnkeyedEntityState")
    var picker by remember { mutableStateOf<StartPicker?>(null) }
    @Suppress("UnkeyedEntityState")
    var lastPicker by remember { mutableStateOf<StartPicker?>(null) }
    picker?.let { lastPicker = it }
    LaunchedEffect(picker) {
        val placeClosed = picker == null && (lastPicker == StartPicker.Machine || lastPicker == StartPicker.Folder)
        if (placeClosed && attempted != "$machineId\n${folder.text}") attempted = null
    }
    val start = {
        machine?.takeIf { draft.text.isNotBlank() }?.let {
            val text = draft.text.toString()
            // Only the try's own text retires it. An edit can replace the whole text without the composer ever being seen empty.
            val retiring = composerTurn?.takeIf { turn -> turn.text == text }?.attempt
            if (onStart(it.machine.id, folder.text.toString(), machinePicks?.forStart(loaded), text, retiring)) {
                saveFailed = false
                attempted = "${it.machine.id}\n${folder.text}"
                intended = null
                recoveredInComposer = null
                draft.clearText()
            } else {
                saveFailed = true
            }
        }
    }

    Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            LocalSidebarToggle.current?.let { SidebarToggle(it) }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            // Anchor the hero and editor to viewport height alone so wrapping chips grow downward without shifting the editor.
            val topOffset = ((maxHeight - 460.dp) / 2).coerceAtLeast(0.dp)
            @Suppress("UnkeyedEntityState")
            val scroll = rememberScrollState()
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(start = 12.dp, top = 24.dp + topOffset, end = 12.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(painterResource(R.drawable.ic_factory_mark), null, Modifier.size(64.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
                Spacer(Modifier.height(20.dp))
                BasicText(
                    stringResource(R.string.new_session_title),
                    style = FactoryTheme.type.title.copy(color = colors.textPrimary, fontSize = 24.sp, lineHeight = 30.sp, textAlign = TextAlign.Center),
                )
                Spacer(Modifier.height(24.dp))
                val failure = activeFailed?.phase as? FirstTurnPhase.Failed
                val separateFailed = activeFailed?.takeIf { failure != null && recovered == it.attempt && recoveredInComposer != it.attempt }
                Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                    if (separateFailed != null && failure != null) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .background(colors.surfaceRaised, FactoryTheme.shapes.control)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            BasicText(
                                stringResource(R.string.new_session_failed, failure.reason),
                                style = FactoryTheme.type.caption.copy(color = colors.errorText),
                            )
                            SelectionContainer {
                                BasicText(
                                    separateFailed.text,
                                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (failedTurns.size > 1) {
                                val more = failedTurns.size - 1
                                BasicText(
                                    pluralStringResource(R.plurals.new_session_more_failed, more, more),
                                    style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                FactoryButton(
                                    stringResource(R.string.retry),
                                    {
                                        if (onStart(separateFailed.machineId, separateFailed.cwd, separateFailed.settings, separateFailed.text, separateFailed.attempt)) {
                                            saveFailed = false
                                        } else {
                                            saveFailed = true
                                        }
                                    },
                                    style = ButtonStyle.Text,
                                )
                                FactoryButton(
                                    stringResource(R.string.first_turn_discard),
                                    {
                                        if (onDiscardTurn(separateFailed.attempt)) {
                                            saveFailed = false
                                        } else {
                                            saveFailed = true
                                        }
                                    },
                                    style = ButtonStyle.Text,
                                )
                            }
                        }
                    }
                    Composer(
                        draft = draft,
                        prompt = ComposerPrompt.Task,
                        status = StatusMode.Idle,
                        queued = 0,
                        working = false,
                        block = when {
                            creating -> SendBlock.NotReady
                            draft.text.isBlank() -> SendBlock.Empty
                            machine == null || folder.text.isBlank() -> SendBlock.NotReady
                            else -> null
                        },
                        onSend = { start() },
                        onStop = {},
                        controls = {
                            val settings = chosen
                            if (loaded != null && settings != null) {
                                SettingsChips(
                                    settings,
                                    loaded.models,
                                    onOpen = { picker = StartPicker.Setting(it) },
                                    onCycleEffort = {
                                        val model = loaded.models.firstOrNull { it.id == settings.modelId }
                                        nextEffort(settings.reasoningEffort, model?.supportedReasoningEfforts.orEmpty())?.let {
                                            pick { copy(reasoningEffort = it, reasoningFromModel = false) }
                                        }
                                    },
                                    onCycleAutonomy = {
                                        val next = nextAutonomy(settings.autonomyLevel, settings.availableAutonomyLevels)
                                        if (next != settings.autonomyLevel) pick { copy(autonomyLevel = next) }
                                    },
                                )
                            } else if (machine != null) {
                                LoadingChips()
                            }
                        },
                    )
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (machine != null) {
                            PlaceChip(
                                R.drawable.ic_monitor,
                                machine.machine.name,
                                stringResource(R.string.new_session_machine_chip, machine.machine.name),
                                Modifier.weight(1f, fill = false),
                                NEW_SESSION_MACHINE_TAG,
                            ) { picker = StartPicker.Machine }
                            val path = folder.text.toString()
                            PlaceChip(
                                R.drawable.ic_folder,
                                lastSegment(path).ifEmpty { stringResource(R.string.new_session_folder) },
                                stringResource(R.string.new_session_folder_chip, path.ifEmpty { stringResource(R.string.new_session_no_folder) }),
                                Modifier.weight(1f, fill = false),
                                NEW_SESSION_FOLDER_TAG,
                            ) { picker = StartPicker.Folder }
                        } else if (intended != null && machines.isNotEmpty()) {
                            PlaceChip(
                                R.drawable.ic_monitor,
                                stringResource(R.string.new_session_machine_offline),
                                stringResource(R.string.new_session_machine_offline_chip),
                                Modifier.weight(1f, fill = false),
                                NEW_SESSION_MACHINE_TAG,
                            ) { picker = StartPicker.Machine }
                        } else {
                            BasicText(
                                stringResource(R.string.new_session_no_machine),
                                Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            )
                        }
                    }
                    if (creating) {
                        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spinner()
                            BasicText(stringResource(R.string.new_session_creating), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
                        }
                    }
                    if (saveFailed) {
                        BasicText(
                            stringResource(R.string.first_turn_save_failed),
                            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = FactoryTheme.type.caption.copy(color = colors.errorText),
                        )
                    }
                    if (failure != null && attempted != null && separateFailed == null) {
                        Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                BasicText(
                                    stringResource(R.string.new_session_failed, failure.reason),
                                    style = FactoryTheme.type.caption.copy(color = colors.errorText),
                                )
                                if (failedTurns.size > 1) {
                                    val more = failedTurns.size - 1
                                    BasicText(
                                        pluralStringResource(R.plurals.new_session_more_failed, more, more),
                                        style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
                                    )
                                }
                            }
                            FactoryButton(
                                stringResource(R.string.retry),
                                { start() },
                                style = ButtonStyle.Text,
                                enabled = !creating && machine != null && folder.text.isNotBlank() && draft.text.isNotBlank(),
                            )
                            FactoryButton(
                                stringResource(R.string.first_turn_discard),
                                {
                                    if (onDiscardTurn(activeFailed.attempt)) {
                                        saveFailed = false
                                        if (recoveredInComposer == activeFailed.attempt) {
                                            if (draft.text.toString() == activeFailed.text) draft.clearText()
                                            recoveredInComposer = null
                                        }
                                        attempted = null
                                        intended = null
                                    } else {
                                        saveFailed = true
                                    }
                                },
                                style = ButtonStyle.Text,
                            )
                        }
                    }
                    unknownTurns.forEach { pending ->
                        val unknown = pending.phase as FirstTurnPhase.Unknown
                        val checkError = unknown.error
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .background(colors.surfaceRaised, FactoryTheme.shapes.control)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            BasicText(
                                if (checkError == null) {
                                    stringResource(R.string.first_turn_checking)
                                } else {
                                    stringResource(R.string.first_turn_check_failed, checkError)
                                },
                                style = FactoryTheme.type.caption.copy(color = if (checkError == null) colors.textSecondary else colors.errorText),
                            )
                            SelectionContainer {
                                BasicText(
                                    pending.text,
                                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                if (checkError != null) {
                                    FactoryButton(
                                        stringResource(R.string.retry),
                                        { if (!onRetryUnknown(pending.attempt)) saveFailed = true },
                                        style = ButtonStyle.Text,
                                    )
                                }
                                FactoryButton(
                                    stringResource(R.string.first_turn_discard),
                                    { if (!onDiscardTurn(pending.attempt)) saveFailed = true },
                                    style = ButtonStyle.Text,
                                )
                            }
                        }
                    }
                    notices.forEach { notice ->
                        Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            val text = when (notice) {
                                is StartNotice.MissionFailed -> stringResource(R.string.mission_failed, notice.message)
                                StartNotice.MissionNotReady -> stringResource(R.string.mission_not_ready)
                            }
                            BasicText(text, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                            FactoryButton(stringResource(R.string.open), { onOpenNotice(notice) }, style = ButtonStyle.Text)
                        }
                    }
                }
            }
        }
    }

    val settings = chosen
    val shown = picker ?: lastPicker
    // Hosts StartPicker.Machine itself, so switching machines cannot tear down the sheet's exit animation.
    BottomSheet(
        picker != null,
        onDismiss = { picker = null },
        scroll = if ((shown as? StartPicker.Setting)?.picker?.let(::pickerScrolls) ?: true) {
            {
                @Suppress("UnkeyedEntityState")
                val sheetScroll = rememberScrollState()
                sheetScroll
            }
        } else {
            null
        },
    ) {
        when (shown) {
            StartPicker.Machine -> Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionLabel(stringResource(R.string.new_session_machine), Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
                machines.forEach { ui ->
                    dev.parthd.android.machines.MachineCardRow(ui, selected = ui == machine, onClick = {
                        picked = ui.machine.id
                        intended = null
                        picker = null
                    })
                }
            }
            StartPicker.Folder -> Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(stringResource(R.string.new_session_folder), Modifier.padding(horizontal = 4.dp))
                FactoryTextField(folder, placeholder = stringResource(R.string.new_session_folder_hint), keyboardType = KeyboardType.Uri)
                if (suggestions.isNotEmpty()) {
                    SectionLabel(stringResource(R.string.new_session_recent), Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp))
                    suggestions.forEach { path ->
                        dev.parthd.android.machines.ProjectPickRow(path, selected = folder.text.toString() == path, onClick = {
                            folder.setTextAndPlaceCursorAtEnd(path)
                            picker = null
                        })
                    }
                }
            }
            is StartPicker.Setting -> if (loaded != null && settings != null) {
                val pickModel = { model: ModelInfo ->
                    if (model.id != settings.modelId) {
                        pick {
                            val current = if (!reasoningFromModel && reasoningEffort != null) settings.copy(reasoningEffort = reasoningEffort) else settings
                            val forced = modelChange(current, model)
                            copy(modelId = model.id, reasoningEffort = forced ?: reasoningEffort, reasoningFromModel = if (forced != null) true else reasoningFromModel)
                        }
                    }
                    picker = null
                }
                key(machineId) {
                    PickerContent(
                        picker = shown.picker,
                        settings = settings,
                        models = loaded.models,
                        skills = emptyList(),
                        mcpServers = emptyList(),
                        onModel = pickModel,
                        onAutonomy = {
                            if (it != settings.autonomyLevel) pick { copy(autonomyLevel = it) }
                            picker = null
                        },
                        onMode = {
                            val current = if (isSpec(settings)) MODE_SPEC else MODE_NORMAL
                            if (it != current) pick { copy(interactionMode = it) }
                            picker = null
                        },
                        legacyOverrides = machineId?.let(legacyOverrides).orEmpty(),
                        onKeepLegacy = { model ->
                            machineId?.let { onKeepLegacy(it, model) }
                            pickModel(model)
                        },
                    )
                }
            }
            null -> {}
        }
    }
}

/** A machine or folder under the composer: its icon, its name, and a chevron that says it opens a list. */
@Composable
private fun PlaceChip(icon: Int, label: String, description: String, modifier: Modifier, tag: String, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier
            .heightIn(min = 40.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .testTag(tag)
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        BasicText(label, Modifier.weight(1f, fill = false), style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Image(painterResource(R.drawable.ic_chevron_down), null, Modifier.size(12.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
    }
}

@Serializable
private data class SettingPicks(
    val modelId: String? = null,
    val reasoningEffort: String? = null,
    val reasoningFromModel: Boolean = false,
    val autonomyLevel: String? = null,
    val interactionMode: String? = null,
) {
    fun forStart(defaults: SessionDefaults?): SessionSettings? {
        val keptModel = modelId?.takeIf { id ->
            defaults == null || defaults.models.isEmpty() || defaults.models.any { it.id == id }
        }
        val modelDropped = modelId != null && keptModel == null
        val candidateEffort = if (modelDropped && reasoningFromModel) null else reasoningEffort
        val keptEffort = candidateEffort?.let { effort ->
            val targetId = keptModel ?: defaults?.settings?.modelId
            val model = defaults?.models?.firstOrNull { it.id == targetId }
            val supported = model?.supportedReasoningEfforts.orEmpty()
            when {
                supported.isEmpty() || effort in supported -> effort
                keptModel != null && keptModel != defaults?.settings?.modelId -> model?.defaultReasoningEffort
                else -> null
            }
        }
        if (keptModel == null && keptEffort == null && autonomyLevel == null && interactionMode == null) return null
        return SessionSettings(keptModel.orEmpty(), keptEffort.orEmpty(), interactionMode, autonomyLevel)
    }

    fun applyTo(defaults: SessionDefaults): SessionSettings {
        val sent = forStart(defaults)
        val merged = defaults.settings.copy(
            modelId = sent?.modelId?.ifEmpty { null } ?: defaults.settings.modelId,
            reasoningEffort = sent?.reasoningEffort?.ifEmpty { null } ?: defaults.settings.reasoningEffort,
            autonomyLevel = sent?.autonomyLevel ?: defaults.settings.autonomyLevel,
            interactionMode = sent?.interactionMode ?: defaults.settings.interactionMode,
        )
        val model = defaults.models.firstOrNull { it.id == merged.modelId } ?: return merged
        val supported = model.supportedReasoningEfforts
        if (supported.isEmpty() || merged.reasoningEffort in supported) return merged
        return merged.copy(reasoningEffort = model.defaultReasoningEffort ?: return merged)
    }
}

private val picksSaver = Saver<Map<String, SettingPicks>, ArrayList<String>>(
    save = { picks -> ArrayList(picks.flatMap { (id, settings) -> listOf(id, FrameCodec.json.encodeToString(SettingPicks.serializer(), settings)) }) },
    restore = { saved -> saved.chunked(2).associate { (id, json) -> id to FrameCodec.json.decodeFromString(SettingPicks.serializer(), json) } },
)

internal class MachineFolder(
    val place: (machineId: String, path: String) -> Unit,
    val reset: (machineId: String?, path: String?) -> Unit,
)

/**
 * Keeps [folder] on the folder of [machineId], the machine the screen shows, which changes without a tap when the picked one goes
 * offline. Each machine keeps its own text, so one that drops out and comes back gets back what was typed or picked for it, and
 * a machine with none starts at its first suggestion. A fill the user has not edited since moves to the first of [suggestions]
 * once it drops out of them, as a folder its machine reports missing does. A folder the user typed or picked stays.
 * [MachineFolder.place] updates one machine without discarding other machines' folders; [MachineFolder.reset] clears all others.
 */
@Suppress("UnkeyedEntityState")
@Composable
internal fun rememberMachineFolder(folder: TextFieldState, machineId: String?, suggestions: List<String>): MachineFolder {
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
    return MachineFolder(
        place = { id, path ->
            shown?.takeIf { it != id }?.let { prev ->
                kept = kept + (prev to folder.text.toString())
                fills = if (filled == folder.text.toString()) fills + prev else fills - prev
            }
            kept = kept + (id to path)
            fills = fills - id
            type(path)
            shown = id
            seeds++
        },
        reset = { id, path ->
            kept = if (id != null && path != null) mapOf(id to path) else emptyMap()
            fills = emptySet()
            if (path != null) type(path) else fill(null)
            shown = null
            seeds++
        },
    )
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
