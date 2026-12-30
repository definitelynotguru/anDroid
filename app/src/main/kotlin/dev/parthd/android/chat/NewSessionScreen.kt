package dev.parthd.android.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.FolderKey
import dev.parthd.android.FolderKeySaver
import dev.parthd.android.LocalSidebarToggle
import dev.parthd.android.MachineId
import dev.parthd.android.MachineIdSaver
import dev.parthd.android.MachineIdSetSaver
import dev.parthd.android.MachineStringMapSaver
import dev.parthd.android.R
import dev.parthd.android.SidebarToggle
import dev.parthd.android.StartNotice
import dev.parthd.android.machines.MachineProjectPicker
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.machines.normalizeProjectPath
import dev.parthd.android.missions.lastSegment
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import kotlinx.serialization.Serializable

internal const val NEW_SESSION_MACHINE_TAG = "new session machine"
internal const val NEW_SESSION_FOLDER_TAG = "new session folder"

private sealed interface StartPicker {
    data object Place : StartPicker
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
    defaults: (machineId: MachineId) -> SessionDefaults?,
    onLoadDefaults: (machineId: MachineId) -> Unit,
    turn: FirstTurn?,
    onStart: (machineId: MachineId, cwd: String, settings: SessionSettings?, message: String, retiringAttempt: String?) -> Boolean,
    onCheckFolders: (MachineUi) -> Unit = {},
    legacyOverrides: (machineId: MachineId) -> List<String> = { emptyList() },
    onKeepLegacy: (machineId: MachineId, ModelInfo) -> Unit = { _, _ -> },
    notices: List<StartNotice> = emptyList(),
    onOpenNotice: (StartNotice) -> Unit = {},
    turns: List<FirstTurn> = listOfNotNull(turn),
    onDiscardTurn: (attempt: String) -> Boolean = { true },
    onRetryUnknown: (attempt: String) -> Boolean = { true },
) {
    val colors = FactoryTheme.colors
    var picked by rememberSaveable(stateSaver = MachineIdSaver) { mutableStateOf<MachineId?>(null) }
    var failedTurnMachine by rememberSaveable(stateSaver = MachineIdSaver) { mutableStateOf<MachineId?>(null) }
    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()?.takeIf { failedTurnMachine == null }
    val machineId = machine?.machine?.id
    val suggestions = machine?.let(folders).orEmpty()
    @Suppress("UnkeyedEntityState")
    val draft = rememberTextFieldState()
    @Suppress("UnkeyedEntityState")
    val folder = rememberTextFieldState()
    val placeFolder = rememberMachineFolder(folder, machineId, suggestions, lockAutoFill = draft.text.isNotBlank())
    LaunchedEffect(machineId) {
        if (machine != null) {
            onLoadDefaults(machine.machine.id)
            onCheckFolders(machine)
        }
    }
    val loaded = machineId?.let(defaults)
    @Suppress("UnkeyedEntityState")
    var picks by rememberSaveable(stateSaver = picksSaver) { mutableStateOf(mapOf<MachineId, SettingPicks>()) }
    @Suppress("UnkeyedEntityState")
    var editedSinceSend by rememberSaveable(stateSaver = MachineIdSetSaver) { mutableStateOf(setOf<MachineId>()) }
    @Suppress("UnkeyedEntityState")
    var restoredSettingsAttempt by rememberSaveable { mutableStateOf<String?>(null) }
    @Suppress("UnkeyedEntityState")
    var attempted by rememberSaveable(stateSaver = FolderKeySaver) { mutableStateOf<FolderKey?>(null) }
    @Suppress("UnkeyedEntityState")
    var recovered by rememberSaveable { mutableStateOf<String?>(null) }
    @Suppress("UnkeyedEntityState")
    var recoveredInComposer by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(draft) {
        snapshotFlow { draft.text.isBlank() }.collect { blank -> if (blank) recoveredInComposer = null }
    }
    @Suppress("UnkeyedEntityState")
    var saveFailed by rememberSaveable { mutableStateOf(false) }
    val failedTurns = turns.failedOnNewSession()
    val activeFailed = turn?.takeIf { it.phase is FirstTurnPhase.Failed } ?: failedTurns.firstOrNull()
    val composerTurn = failedTurns.firstOrNull { it.attempt == recoveredInComposer }
    val unknownTurns = turns.unknownTurns()
    val machinePicks = machineId?.let(picks::get)
    val restoredTurn = activeRestoredTurn(composerTurn, draft.text.toString(), restoredSettingsAttempt, machineId)
    val chosen = loaded?.let {
        if (restoredTurn != null) restoredTurn.settings.applyTo(it) else (machinePicks ?: SettingPicks()).applyTo(it)
    }
    val pick = { update: SettingPicks.() -> SettingPicks ->
        machineId?.let { id ->
            picks = picks + (id to (picks[id] ?: SettingPicks()).update())
            editedSinceSend = editedSinceSend + id
            if (composerTurn?.machineId == id.value) restoredSettingsAttempt = null
        }
    }
    LaunchedEffect(activeFailed) {
        val failed = activeFailed ?: run {
            recovered = null
            return@LaunchedEffect
        }
        if (failed.attempt == recovered) return@LaunchedEffect
        recovered = failed.attempt
        saveFailed = false
        val failedMachine = MachineId(failed.machineId)
        if (composerTurn == null && draft.text.isBlank()) {
            draft.setTextAndPlaceCursorAtEnd(failed.text)
            recoveredInComposer = failed.attempt
            picked = failedMachine
            failedTurnMachine = failedMachine
            placeFolder.place(failedMachine, failed.cwd)
            if (failedMachine !in editedSinceSend) {
                picks = when (val savedSettings = failed.settings) {
                    null -> picks - failedMachine
                    else -> {
                        val existing = picks[failedMachine]
                        if (existing?.forStart(defaults(failedMachine)) == savedSettings) picks
                        else picks + (failedMachine to savedSettings.toSettingPicks())
                    }
                }
                restoredSettingsAttempt = failed.attempt
            }
        }
        attempted = FolderKey(failedMachine, failed.cwd)
    }
    val creating = turn?.phase is FirstTurnPhase.Creating
    @Suppress("UnkeyedEntityState")
    var picker by remember { mutableStateOf<StartPicker?>(null) }
    @Suppress("UnkeyedEntityState")
    var lastPicker by remember { mutableStateOf<StartPicker?>(null) }
    picker?.let { lastPicker = it }
    LaunchedEffect(picker) {
        val placeClosed = picker == null && lastPicker == StartPicker.Place
        val currentFolder = machineId?.let { FolderKey(it, folder.text.toString()) }
        if (placeClosed && attempted != currentFolder) attempted = null
    }
    val discardFailed = { failed: FirstTurn, failure: FirstTurnPhase.Failed ->
        if (onDiscardTurn(failed.attempt)) {
            saveFailed = false
            val failedMachine = MachineId(failed.machineId)
            val wasInComposer = recoveredInComposer == failed.attempt
            if (wasInComposer) {
                if (draft.text.toString() == failed.text) draft.clearText()
                recoveredInComposer = null
            }
            if (restoredSettingsAttempt == failed.attempt) {
                restoredSettingsAttempt = null
            }
            if (failure.missingFolder) {
                val fallback = if (machineId == failedMachine) {
                    suggestions.firstOrNull { normalizeProjectPath(it) != normalizeProjectPath(failed.cwd) }
                } else {
                    null
                }
                placeFolder.clearIf(failedMachine, failed.cwd, fallback)
            }
            val failedFolderMatchesAttempted = attempted?.let {
                it.machineId == failedMachine && normalizeProjectPath(it.path) == normalizeProjectPath(failed.cwd)
            } == true
            if (wasInComposer || failedFolderMatchesAttempted) {
                attempted = null
            }
            if (wasInComposer || failedTurnMachine == failedMachine) {
                failedTurnMachine = null
            }
        } else {
            saveFailed = true
        }
    }
    val start = {
        machine?.takeIf { draft.text.isNotBlank() }?.let {
            val text = draft.text.toString()
            // Only the try's own text retires it. An edit can replace the whole text without the composer ever being seen empty.
            val retiringTurn = composerTurn?.takeIf { turn -> turn.text == text }
            val retiring = retiringTurn?.attempt
            val restored = activeRestoredTurn(composerTurn, text, restoredSettingsAttempt, it.machine.id)
            val startSettings = if (restored != null) restored.settings else machinePicks?.forStart(loaded)
            if (onStart(it.machine.id, folder.text.toString(), startSettings, text, retiring)) {
                saveFailed = false
                attempted = FolderKey(it.machine.id, folder.text.toString())
                failedTurnMachine = null
                recoveredInComposer = null
                editedSinceSend = editedSinceSend - it.machine.id
                restoredSettingsAttempt = null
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
            val compactHeight = maxHeight < 360.dp
            val topOffset = if (compactHeight) 0.dp else ((maxHeight - 460.dp) / 2).coerceAtLeast(0.dp)
            @Suppress("UnkeyedEntityState")
            val scroll = rememberScrollState()
            @Suppress("UnkeyedEntityState")
            var composerFocused by remember { mutableStateOf(false) }
            @Suppress("UnkeyedEntityState")
            val composerRequester = remember { BringIntoViewRequester() }
            @Suppress("UnkeyedEntityState")
            val placeRowRequester = remember { BringIntoViewRequester() }
            @Suppress("UnkeyedEntityState")
            val separateFailureRequester = remember { BringIntoViewRequester() }
            @Suppress("UnkeyedEntityState")
            val inlineFailureRequester = remember { BringIntoViewRequester() }
            val density = LocalDensity.current
            val imeBottom = WindowInsets.ime.getBottom(density)
            val failure = activeFailed?.phase as? FirstTurnPhase.Failed
            val separateFailed = activeFailed?.takeIf { failure != null && recovered == it.attempt && recoveredInComposer != it.attempt }
            val showInlineFailure = failure != null && attempted != null && separateFailed == null
            LaunchedEffect(composerFocused, imeBottom, maxHeight) {
                if (composerFocused) {
                    withFrameNanos { }
                    placeRowRequester.bringIntoView()
                    composerRequester.bringIntoView()
                }
            }
            val failureTarget = when {
                separateFailed != null -> "separate:${separateFailed.attempt}"
                showInlineFailure -> "inline:${activeFailed.attempt}:${failure.reason}"
                saveFailed -> "save"
                else -> null
            }
            LaunchedEffect(failureTarget, imeBottom, maxHeight) {
                if (failureTarget != null) {
                    withFrameNanos { }
                    if (separateFailed != null) {
                        separateFailureRequester.bringIntoView()
                    } else {
                        inlineFailureRequester.bringIntoView()
                    }
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(
                        start = 12.dp,
                        top = (if (compactHeight) 8.dp else 24.dp) + topOffset,
                        end = 12.dp,
                        bottom = if (compactHeight) 12.dp else 24.dp,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (!compactHeight) {
                    Image(painterResource(R.drawable.ic_factory_mark), null, Modifier.size(64.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
                    Spacer(Modifier.height(20.dp))
                }
                BasicText(
                    stringResource(R.string.new_session_title),
                    style = FactoryTheme.type.title.copy(color = colors.textPrimary, fontSize = 24.sp, lineHeight = 30.sp, textAlign = TextAlign.Center),
                )
                Spacer(Modifier.height(if (compactHeight) 8.dp else 24.dp))
                Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                    if (separateFailed != null && failure != null) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .bringIntoViewRequester(separateFailureRequester)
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
                                        if (onStart(MachineId(separateFailed.machineId), separateFailed.cwd, separateFailed.settings, separateFailed.text, separateFailed.attempt)) {
                                            saveFailed = false
                                        } else {
                                            saveFailed = true
                                        }
                                    },
                                    style = ButtonStyle.Text,
                                )
                                FactoryButton(
                                    stringResource(R.string.first_turn_discard),
                                    { discardFailed(separateFailed, failure) },
                                    style = ButtonStyle.Text,
                                )
                            }
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .bringIntoViewRequester(composerRequester)
                            .onFocusChanged { composerFocused = it.hasFocus },
                    ) {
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
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .bringIntoViewRequester(placeRowRequester)
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (machine != null) {
                            PlaceChip(
                                R.drawable.ic_monitor,
                                machine.machine.name,
                                stringResource(R.string.new_session_machine_chip, machine.machine.name),
                                Modifier.weight(1f, fill = false),
                                NEW_SESSION_MACHINE_TAG,
                            ) { picker = StartPicker.Place }
                            val path = folder.text.toString()
                            PlaceChip(
                                R.drawable.ic_folder,
                                lastSegment(path).ifEmpty { stringResource(R.string.new_session_folder) },
                                stringResource(R.string.new_session_folder_chip, path.ifEmpty { stringResource(R.string.new_session_no_folder) }),
                                Modifier.weight(1f, fill = false),
                                NEW_SESSION_FOLDER_TAG,
                            ) { picker = StartPicker.Place }
                        } else if (failedTurnMachine != null && machines.isNotEmpty()) {
                            PlaceChip(
                                R.drawable.ic_monitor,
                                stringResource(R.string.new_session_machine_offline),
                                stringResource(R.string.new_session_machine_offline_chip),
                                Modifier.weight(1f, fill = false),
                                NEW_SESSION_MACHINE_TAG,
                            ) { picker = StartPicker.Place }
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
                    if (saveFailed || showInlineFailure) {
                        Column(Modifier.fillMaxWidth().bringIntoViewRequester(inlineFailureRequester)) {
                            if (saveFailed) {
                                BasicText(
                                    stringResource(R.string.first_turn_save_failed),
                                    Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    style = FactoryTheme.type.caption.copy(color = colors.errorText),
                                )
                            }
                            if (showInlineFailure) {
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
                                        { discardFailed(activeFailed, failure) },
                                        style = ButtonStyle.Text,
                                    )
                                }
                            }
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
                                when {
                                    checkError == null -> stringResource(R.string.first_turn_checking)
                                    unknown.created -> stringResource(R.string.first_turn_check_session_failed, checkError)
                                    else -> stringResource(R.string.first_turn_check_failed, checkError)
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
                                        { if (onRetryUnknown(pending.attempt)) saveFailed = false },
                                        style = ButtonStyle.Text,
                                    )
                                }
                                FactoryButton(
                                    stringResource(R.string.first_turn_discard),
                                    { saveFailed = !onDiscardTurn(pending.attempt) },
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
            StartPicker.Place -> MachineProjectPicker(
                machines = machines,
                selectedMachineId = machineId,
                projects = suggestions,
                selectedProject = folder.text.toString().takeIf { it.isNotBlank() },
                onSelectMachine = { ui ->
                    if (ui.machine.id != machineId && attempted != null) attempted = null
                    picked = ui.machine.id
                    failedTurnMachine = null
                },
                onSelectProject = { path ->
                    folder.setTextAndPlaceCursorAtEnd(path)
                    if (attempted != machineId?.let { FolderKey(it, path) }) attempted = null
                    picker = null
                },
            )
            is StartPicker.Setting -> if (loaded != null && settings != null) {
                val pickModel = { model: ModelInfo ->
                    val overrideRetired = machinePicks?.modelId != null && machinePicks.modelId != model.id
                    if (model.id != settings.modelId || overrideRetired) {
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
                        legacyOverrides = legacyOverrides(machineId),
                        onKeepLegacy = { model ->
                            onKeepLegacy(machineId, model)
                            pickModel(model)
                        },
                    )
                }
            }
            null -> {}
        }
    }
}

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

private fun activeRestoredTurn(
    composerTurn: FirstTurn?,
    draftText: String,
    restoredSettingsAttempt: String?,
    machineId: MachineId?,
): FirstTurn? = composerTurn?.takeIf {
    it.text == draftText &&
        restoredSettingsAttempt == it.attempt &&
        it.machineId == machineId?.value
}

private fun SessionSettings?.applyTo(defaults: SessionDefaults): SessionSettings {
    if (this == null) return defaults.settings
    return defaults.settings.copy(
        modelId = modelId.ifEmpty { defaults.settings.modelId },
        reasoningEffort = reasoningEffort.ifEmpty { defaults.settings.reasoningEffort },
        autonomyLevel = autonomyLevel?.ifEmpty { null } ?: defaults.settings.autonomyLevel,
        interactionMode = interactionMode?.ifEmpty { null } ?: defaults.settings.interactionMode,
    )
}

private fun SessionSettings.toSettingPicks(): SettingPicks = SettingPicks(
    modelId = modelId.ifEmpty { null },
    reasoningEffort = reasoningEffort.ifEmpty { null },
    reasoningFromModel = false,
    autonomyLevel = autonomyLevel?.ifEmpty { null },
    interactionMode = interactionMode?.ifEmpty { null },
)

private val picksSaver = Saver<Map<MachineId, SettingPicks>, ArrayList<String>>(
    save = { picks -> ArrayList(picks.flatMap { (id, settings) -> listOf(id.value, FrameCodec.json.encodeToString(SettingPicks.serializer(), settings)) }) },
    restore = { saved ->
        saved.chunked(2).mapNotNull { entry ->
            val id = entry.getOrNull(0)?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val json = entry.getOrNull(1) ?: return@mapNotNull null
            MachineId(id) to FrameCodec.json.decodeFromString(SettingPicks.serializer(), json)
        }.toMap()
    },
)

internal class MachineFolder(
    val place: (machineId: MachineId, path: String) -> Unit,
    val reset: (machineId: MachineId?, path: String?) -> Unit,
    val clearIf: (machineId: MachineId, path: String, fallback: String?) -> Unit = { _, _, _ -> },
)

/**
 * Keeps [folder] on the folder of [machineId], the machine the screen shows, which changes without a tap when the picked one goes
 * offline. Each machine keeps its own text, so one that drops out and comes back gets back what was typed or picked for it, and
 * a machine with none starts at its first suggestion. A fill the user has not edited since moves to the first of [suggestions]
 * once it drops out of them while [lockAutoFill] is false, as a folder its machine reports missing does. A folder the user typed
 * or picked stays. [MachineFolder.place] updates one machine without discarding other machines' folders; [MachineFolder.reset]
 * clears all others; [MachineFolder.clearIf] drops one machine's pinned folder back to an auto-filled fallback only when it still
 * matches the confirmed missing path.
 */
@Suppress("UnkeyedEntityState")
@Composable
internal fun rememberMachineFolder(
    folder: TextFieldState,
    machineId: MachineId?,
    suggestions: List<String>,
    lockAutoFill: Boolean = false,
): MachineFolder {
    var filled by rememberSaveable { mutableStateOf<String?>(null) }
    var kept by rememberSaveable(stateSaver = MachineStringMapSaver) { mutableStateOf(mapOf<MachineId, String>()) }
    var fills by rememberSaveable(stateSaver = MachineIdSetSaver) { mutableStateOf(setOf<MachineId>()) }
    var shown by rememberSaveable(stateSaver = MachineIdSaver) { mutableStateOf<MachineId?>(null) }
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
    LaunchedEffect(machineId, suggestions, seeds, lockAutoFill) {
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
        if (!lockAutoFill && path !in suggestions && folder.text.toString() == path) fill(suggestions.firstOrNull())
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
        clearIf = { id, path, fallback ->
            val target = normalizeProjectPath(path)
            if (target.isNotEmpty()) {
                if (shown == id) {
                    if (normalizeProjectPath(folder.text.toString()) == target) {
                        kept = kept - id
                        fills = fills - id
                        fill(fallback)
                        seeds++
                    }
                } else if (kept[id]?.let(::normalizeProjectPath) == target) {
                    kept = kept - id
                    fills = fills - id
                }
            }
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
