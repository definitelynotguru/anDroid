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
) {
    val colors = FactoryTheme.colors
    var picked by rememberSaveable { mutableStateOf(initialMachineId) }
    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()
    val suggestions = machine?.let(folders).orEmpty()
    val name = rememberTextFieldState()
    val goal = rememberTextFieldState()
    val folder = rememberTextFieldState(initialFolder.orEmpty())
    LaunchedEffect(machine?.machine?.id) {
        if (folder.text.isBlank()) suggestions.firstOrNull()?.let(folder::setTextAndPlaceCursorAtEnd)
    }
    // The sheet stays composed while hidden, so closing clears the form and the next opening takes
    // its origin's machine and folder. A form restored after rotation is not blank, so it is kept.
    LaunchedEffect(visible) {
        if (!visible) {
            picked = null
            name.clearText()
            goal.clearText()
            folder.clearText()
        } else if (picked == null && folder.text.isBlank()) {
            picked = initialMachineId
            val start = machines.firstOrNull { it.machine.id == initialMachineId } ?: machines.firstOrNull()
            (initialFolder ?: start?.let(folders)?.firstOrNull())?.let(folder::setTextAndPlaceCursorAtEnd)
        }
    }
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
                PickRow(ui.machine.name, selected = ui == machine) {
                    if (ui != machine) {
                        picked = ui.machine.id
                        folders(ui).firstOrNull()?.let(folder::setTextAndPlaceCursorAtEnd)
                    }
                }
            }
            SectionLabel(stringResource(R.string.mission_folder), Modifier.padding(top = 8.dp))
            FactoryTextField(folder, placeholder = stringResource(R.string.new_session_folder_hint), keyboardType = KeyboardType.Uri)
            suggestions.forEach { path ->
                PickRow(path, selected = folder.text.toString() == path) { folder.setTextAndPlaceCursorAtEnd(path) }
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
                FactoryButton(stringResource(R.string.cancel), onDismiss, style = ButtonStyle.Text)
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
