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
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
import java.util.UUID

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
    state: NewSessionState,
    onStart: (machineId: String, cwd: String, settings: SessionSettings?, message: String) -> Unit,
    onCheckFolders: (MachineUi) -> Unit = {},
    legacyOverrides: (machineId: String) -> List<String> = { emptyList() },
    onKeepLegacy: (machineId: String, ModelInfo) -> Unit = { _, _ -> },
    notices: List<StartNotice> = emptyList(),
    onOpenNotice: (StartNotice) -> Unit = {},
    appLaunch: String = currentAppLaunch,
    pendingStart: PendingStart = rememberSaveable(saver = PendingStart.Saver) { PendingStart() },
) {
    val colors = FactoryTheme.colors
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()
    val machineId = machine?.machine?.id
    val suggestions = machine?.let(folders).orEmpty()
    val folder = rememberTextFieldState()
    rememberMachineFolder(folder, machineId, suggestions)
    LaunchedEffect(machineId) {
        if (machine != null) {
            onLoadDefaults(machine.machine.id)
            onCheckFolders(machine)
        }
    }
    val loaded = machineId?.let(defaults)
    // The user's picks over each machine's defaults, kept per machine across switches and rotation.
    var picks by rememberSaveable(stateSaver = picksSaver) { mutableStateOf(mapOf<String, SessionSettings>()) }
    val chosen = machineId?.let(picks::get) ?: loaded?.settings
    val pick = { settings: SessionSettings -> machineId?.let { picks = picks + (it to settings) } }
    val draft = rememberTextFieldState()
    // The machine and folder a start went to. Its failure shows until the user picks another, so a folder that moves on by
    // itself while the start runs keeps the reason beside the message it gave back.
    var attempted by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state) {
        pendingStart.settle(state, appLaunch)?.let { draft.setTextAndPlaceCursorAtEnd(restoredDraft(draft.text.toString(), it)) }
    }
    val creating = state == NewSessionState.Creating
    var picker by remember { mutableStateOf<StartPicker?>(null) }
    var lastPicker by remember { mutableStateOf<StartPicker?>(null) }
    picker?.let { lastPicker = it }
    LaunchedEffect(picker) {
        val placeClosed = picker == null && (lastPicker == StartPicker.Machine || lastPicker == StartPicker.Folder)
        if (placeClosed && attempted != "$machineId\n${folder.text}") attempted = null
    }
    val start = {
        machine?.takeIf { draft.text.isNotBlank() }?.let {
            val text = draft.text.toString()
            attempted = "${it.machine.id}\n${folder.text}"
            pendingStart.took(text, appLaunch)
            draft.clearText()
            onStart(it.machine.id, folder.text.toString(), chosen, text)
        }
    }

    Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            LocalSidebarToggle.current?.let { SidebarToggle(it) }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = maxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(painterResource(R.drawable.ic_factory_mark), null, Modifier.size(64.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
                Spacer(Modifier.height(20.dp))
                BasicText(
                    stringResource(R.string.new_session_title),
                    style = FactoryTheme.type.title.copy(color = colors.textPrimary, fontSize = 24.sp, lineHeight = 30.sp, textAlign = TextAlign.Center),
                )
                Spacer(Modifier.height(24.dp))
                Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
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
                                        nextEffort(settings.reasoningEffort, model?.supportedReasoningEfforts.orEmpty())?.let { pick(settings.copy(reasoningEffort = it)) }
                                    },
                                    onCycleAutonomy = { pick(settings.copy(autonomyLevel = nextAutonomy(settings.autonomyLevel, settings.availableAutonomyLevels))) },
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
                    if (state is NewSessionState.Failed && attempted != null) {
                        BasicText(
                            stringResource(R.string.new_session_failed, state.message),
                            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = FactoryTheme.type.caption.copy(color = colors.errorText),
                        )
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
    BottomSheet(picker != null, onDismiss = { picker = null }, scrollable = (shown as? StartPicker.Setting)?.picker?.let(::pickerScrolls) ?: true) {
        when (shown) {
            StartPicker.Machine -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(stringResource(R.string.new_session_machine))
                machines.forEach { ui ->
                    PickRow(ui.machine.name, selected = ui == machine) {
                        picked = ui.machine.id
                        picker = null
                    }
                }
            }
            StartPicker.Folder -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(stringResource(R.string.new_session_folder))
                FactoryTextField(folder, placeholder = stringResource(R.string.new_session_folder_hint), keyboardType = KeyboardType.Uri)
                if (suggestions.isNotEmpty()) {
                    SectionLabel(stringResource(R.string.new_session_recent), Modifier.padding(top = 8.dp))
                    suggestions.forEach { path ->
                        PickRow(path, selected = folder.text.toString() == path) {
                            folder.setTextAndPlaceCursorAtEnd(path)
                            picker = null
                        }
                    }
                }
            }
            is StartPicker.Setting -> if (loaded != null && settings != null) {
                val pickModel = { model: ModelInfo ->
                    pick(settings.copy(modelId = model.id, reasoningEffort = modelChange(settings, model) ?: settings.reasoningEffort))
                    picker = null
                }
                PickerContent(
                    picker = shown.picker,
                    settings = settings,
                    models = loaded.models,
                    skills = emptyList(),
                    mcpServers = emptyList(),
                    onModel = pickModel,
                    onAutonomy = {
                        pick(settings.copy(autonomyLevel = it))
                        picker = null
                    },
                    onMode = {
                        pick(settings.copy(interactionMode = it))
                        picker = null
                    },
                    legacyOverrides = machineId?.let(legacyOverrides).orEmpty(),
                    onKeepLegacy = { model ->
                        machineId?.let { onKeepLegacy(it, model) }
                        pickModel(model)
                    },
                )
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

/**
 * The message a start took, with the app launch that took it, until the start ends. The app holds it above the New session
 * screen and clears it on success, so a start that succeeds while another screen covers that one is not given back later.
 */
class PendingStart {
    private var sent: SentStart? = null

    fun took(message: String, appLaunch: String) {
        sent = SentStart(message, appLaunch)
    }

    /** Ends the start once [state] has settled it, with the message to give back to the composer, if any. */
    fun settle(state: NewSessionState, appLaunch: String): String? {
        val start = sent ?: return null
        val giveBack = when (state) {
            NewSessionState.Creating -> return null
            is NewSessionState.Created -> false
            // Idle in the same launch means the start ended where this screen did not see it; in another, the process died first.
            NewSessionState.Idle -> start.appLaunch != appLaunch
            is NewSessionState.Failed -> true
        }
        sent = null
        return start.message.takeIf { giveBack }
    }

    fun clear() {
        sent = null
    }

    companion object {
        val Saver = Saver<PendingStart, ArrayList<String>>(
            save = { pending -> pending.sent?.let { arrayListOf(it.message, it.appLaunch) } ?: arrayListOf() },
            restore = { saved -> PendingStart().also { if (saved.size == 2) it.took(saved[0], saved[1]) } },
        )
    }
}

private data class SentStart(val message: String, val appLaunch: String)

/** New in each process, so a start saved under another launch is known to have died with its process. */
private val currentAppLaunch = UUID.randomUUID().toString()

private val picksSaver = Saver<Map<String, SessionSettings>, ArrayList<String>>(
    save = { picks -> ArrayList(picks.flatMap { (id, settings) -> listOf(id, FrameCodec.json.encodeToString(SessionSettings.serializer(), settings)) }) },
    restore = { saved -> saved.chunked(2).associate { (id, json) -> id to FrameCodec.json.decodeFromString(SessionSettings.serializer(), json) } },
)

/**
 * Keeps [folder] on the folder of [machineId], the machine the screen shows, which changes without a tap when the picked one goes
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
