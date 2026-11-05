package dev.parthd.android.missions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.chat.PickRow
import dev.parthd.android.chat.rememberFolderFill
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme

/**
 * Desktop's New Mission dialog: a name, the goal, the orchestrator machine, and its working
 * directory, picked as New session picks one. A readiness warning replaces the form until the
 * user goes back or proceeds.
 */
@Composable
fun NewMissionSheet(
    visible: Boolean,
    machines: List<MachineUi>,
    folders: (MachineUi) -> List<String>,
    state: NewMissionState,
    onStart: (MissionDraft) -> Unit,
    onProceed: () -> Unit,
    onBackToForm: () -> Unit,
    onDismiss: () -> Unit,
    initialMachineId: String? = null,
    initialFolder: String? = null,
    onCheckFolders: (MachineUi) -> Unit = {},
) {
    val colors = FactoryTheme.colors
    var picked by rememberSaveable { mutableStateOf(initialMachineId) }
    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()
    val suggestions = machine?.let(folders).orEmpty().let(::missionFolders)
    val name = rememberTextFieldState()
    val goal = rememberTextFieldState()
    val folder = rememberTextFieldState(initialFolder.orEmpty())
    val fill = rememberFolderFill(folder, suggestions)
    var folderFor by rememberSaveable { mutableStateOf<String?>(null) }
    // The machine changes without a tap when the picked one goes offline. The last machine's folder
    // means nothing on the next, so it goes even when there is no suggestion.
    LaunchedEffect(machine?.machine?.id) {
        if (machine?.machine?.id != folderFor) {
            fill(suggestions.firstOrNull())
            folderFor = machine?.machine?.id
        }
    }
    LaunchedEffect(visible, machine?.machine?.id) { if (visible) machine?.let(onCheckFolders) }
    // The sheet stays composed while hidden. Back or the scrim keep a started draft for the next
    // opening; Cancel, a started mission, or closing with nothing written clear it, and the next
    // opening takes its origin's machine and folder.
    var seeded by rememberSaveable { mutableStateOf(false) }
    fun clear() {
        picked = null
        name.clearText()
        goal.clearText()
        folder.clearText()
        seeded = false
    }
    LaunchedEffect(visible) {
        if (!visible) {
            if (name.text.isBlank() && goal.text.isBlank()) clear()
        } else if (!seeded) {
            picked = initialMachineId
            val start = machines.firstOrNull { it.machine.id == initialMachineId } ?: machines.firstOrNull()
            if (initialFolder != null) {
                folder.setTextAndPlaceCursorAtEnd(initialFolder)
            } else {
                fill(start?.let(folders)?.let(::missionFolders)?.firstOrNull())
            }
            folderFor = start?.machine?.id
            seeded = true
        }
    }
    LaunchedEffect(state) { if (state is NewMissionState.Created) clear() }
    val starting = state == NewMissionState.Starting

    BottomSheet(visible, onDismiss = onDismiss) {
        if (state is NewMissionState.NotReady) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(stringResource(R.string.mission_not_ready), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
                BasicText(state.reason, style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
                if (state.reportHint) {
                    BasicText(stringResource(R.string.mission_readiness_hint), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
                }
                val uris = LocalUriHandler.current
                val docs = stringResource(R.string.mission_readiness_docs_url)
                FactoryButton(stringResource(R.string.mission_readiness_docs), { uris.openUri(docs) }, style = ButtonStyle.Text)
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    FactoryButton(stringResource(R.string.mission_back), onBackToForm, style = ButtonStyle.Text)
                    FactoryButton(stringResource(R.string.mission_proceed), onProceed)
                }
            }
            return@BottomSheet
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(stringResource(R.string.mission_new), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            SectionLabel(stringResource(R.string.mission_name), Modifier.padding(top = 8.dp))
            FactoryTextField(name, placeholder = stringResource(R.string.mission_name_hint))
            SectionLabel(stringResource(R.string.mission_goal), Modifier.padding(top = 8.dp))
            FactoryTextField(goal, placeholder = stringResource(R.string.mission_goal_hint), multiLine = true)
            SectionLabel(stringResource(R.string.mission_machine), Modifier.padding(top = 8.dp))
            if (machines.isEmpty()) {
                BasicText(stringResource(R.string.missions_no_machine), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            }
            machines.forEach { ui ->
                PickRow(ui.machine.name, selected = ui == machine) { picked = ui.machine.id }
            }
            SectionLabel(stringResource(R.string.mission_folder), Modifier.padding(top = 8.dp))
            FactoryTextField(folder, placeholder = stringResource(R.string.new_session_folder_hint), keyboardType = KeyboardType.Uri)
            suggestions.filter { it != folder.text.toString().trimEnd('/') }.forEach { path ->
                PickRow(path, selected = false) { folder.setTextAndPlaceCursorAtEnd(path) }
            }
            if (state is NewMissionState.Failed) {
                BasicText(stringResource(R.string.mission_failed, state.message), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            }
            if (starting) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    BasicText(stringResource(R.string.mission_starting), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FactoryButton(
                    stringResource(R.string.cancel),
                    {
                        clear()
                        onDismiss()
                    },
                    style = ButtonStyle.Text,
                )
                FactoryButton(
                    stringResource(R.string.mission_start),
                    {
                        machine?.let {
                            onStart(MissionDraft(it.machine.id, folder.text.toString(), name.text.toString(), goal.text.toString()))
                        }
                    },
                    enabled = machine != null && name.text.isNotBlank() && goal.text.isNotBlank() && folder.text.isNotBlank() && !starting,
                )
            }
        }
    }
}

private val scratchRoots = listOf("/tmp", "/private/tmp", "/var/folders", "/private/var/folders")
private val homeRoots = setOf("home", "Users")

/**
 * Folder suggestions without scratch space, droid's own state, or hidden folders in a home
 * directory, which recent sessions often ran in but are never where a mission belongs.
 */
internal fun missionFolders(paths: List<String>): List<String> = paths
    .map { if (it.length > 1) it.trimEnd('/') else it }
    .distinct()
    .filterNot { path ->
        val parts = path.split('/')
        scratchRoots.any { path == it || path.startsWith("$it/") } ||
            ".factory" in parts ||
            (parts.getOrNull(1) in homeRoots && parts.getOrNull(3)?.startsWith(".") == true) ||
            (parts.getOrNull(1) == "root" && parts.getOrNull(2)?.startsWith(".") == true)
    }
