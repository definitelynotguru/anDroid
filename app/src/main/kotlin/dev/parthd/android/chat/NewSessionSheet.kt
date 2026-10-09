package dev.parthd.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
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

/** Picks a connected machine and a folder, then starts a session there. */
@Composable
fun NewSessionSheet(
    visible: Boolean,
    machines: List<MachineUi>,
    folders: (MachineUi) -> List<String>,
    state: NewSessionState,
    onStart: (machineId: String, cwd: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = FactoryTheme.colors
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()
    val suggestions = machine?.let(folders).orEmpty()
    val folder = rememberTextFieldState()
    LaunchedEffect(machine?.machine?.id) {
        if (folder.text.isBlank()) suggestions.firstOrNull()?.let(folder::setTextAndPlaceCursorAtEnd)
    }
    val creating = state == NewSessionState.Creating

    BottomSheet(visible, onDismiss) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(stringResource(R.string.new_session), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            SectionLabel(stringResource(R.string.new_session_machine), Modifier.padding(top = 8.dp))
            if (machines.isEmpty()) {
                BasicText(stringResource(R.string.new_session_no_machine), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            }
            machines.forEach { ui ->
                PickRow(ui.machine.name, selected = ui == machine) {
                    if (ui != machine) {
                        picked = ui.machine.id
                        folders(ui).firstOrNull()?.let(folder::setTextAndPlaceCursorAtEnd)
                    }
                }
            }
            SectionLabel(stringResource(R.string.new_session_folder), Modifier.padding(top = 8.dp))
            FactoryTextField(folder, placeholder = stringResource(R.string.new_session_folder_hint), keyboardType = KeyboardType.Uri)
            if (suggestions.isNotEmpty()) {
                SectionLabel(stringResource(R.string.new_session_recent), Modifier.padding(top = 8.dp))
                suggestions.forEach { path ->
                    PickRow(path, selected = folder.text.toString() == path) { folder.setTextAndPlaceCursorAtEnd(path) }
                }
            }
            if (state is NewSessionState.Failed) {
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
                    { machine?.let { onStart(it.machine.id, folder.text.toString()) } },
                    enabled = machine != null && folder.text.isNotBlank() && !creating,
                )
            }
        }
    }
}

@Composable
private fun PickRow(text: String, selected: Boolean, onClick: () -> Unit) {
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
