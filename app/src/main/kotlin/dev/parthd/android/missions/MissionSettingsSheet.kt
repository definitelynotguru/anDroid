package dev.parthd.android.missions

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.chat.effortLabel
import dev.parthd.android.chat.modelLabel
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.ModelInfo

/**
 * The orchestrator's worker and validator models and levels, and desktop's two validation
 * switches. Each change goes to [onChange] as only the fields it sets. The user's defaults show
 * read-only until the session's own values arrive.
 */
@Composable
fun MissionSettingsSheet(
    visible: Boolean,
    state: MissionSettingsState,
    models: List<ModelInfo>,
    onChange: (MissionSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = FactoryTheme.colors
    var open by rememberSaveable { mutableStateOf<MissionRole?>(null) }
    BottomSheet(visible, onDismiss) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText(stringResource(R.string.mission_settings), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            val settings = state.settings
            val editable = state.fromSession
            if (state.gone != null) {
                BasicText(stringResource(R.string.mission_settings_gone, state.gone).trim(), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            } else if (!editable) {
                Row(Modifier.heightIn(min = 48.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    BasicText(stringResource(R.string.mission_settings_loading), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                }
            }
            if (settings != null && state.gone == null) {
                for (role in MissionRole.entries) {
                    val modelId = if (role == MissionRole.Worker) settings.workerModel else settings.validationWorkerModel
                    val effort = if (role == MissionRole.Worker) settings.workerReasoningEffort else settings.validationWorkerReasoningEffort
                    ModelField(
                        label = stringResource(if (role == MissionRole.Worker) R.string.mission_worker_model else R.string.mission_validator_model),
                        modelId = modelId,
                        models = models,
                        expanded = editable && open == role,
                        enabled = editable,
                        onToggle = { open = if (open == role) null else role },
                        onPick = { model ->
                            open = null
                            if (model.id != modelId) onChange(modelPick(role, settings, model))
                        },
                    )
                    EffortField(
                        label = stringResource(if (role == MissionRole.Worker) R.string.mission_worker_level else R.string.mission_validator_level),
                        current = effort,
                        choices = effortsFor(modelId, models).ifEmpty { listOfNotNull(effort) },
                        enabled = editable,
                        onPick = { picked ->
                            if (picked != effort) {
                                onChange(if (role == MissionRole.Worker) MissionSettings(workerReasoningEffort = picked) else MissionSettings(validationWorkerReasoningEffort = picked))
                            }
                        },
                    )
                }
                SwitchRow(
                    label = stringResource(R.string.mission_skip_scrutiny),
                    help = stringResource(R.string.mission_skip_scrutiny_help),
                    checked = settings.skipScrutiny == true,
                    enabled = editable,
                    onChange = { onChange(MissionSettings(skipScrutiny = it)) },
                )
                SwitchRow(
                    label = stringResource(R.string.mission_skip_user_testing),
                    help = stringResource(R.string.mission_skip_user_testing_help),
                    checked = settings.skipUserTesting == true,
                    enabled = editable,
                    onChange = { onChange(MissionSettings(skipUserTesting = it)) },
                )
            }
            state.notRestored?.let {
                BasicText(stringResource(R.string.mission_settings_not_restored, it).trim(), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            }
            state.refused?.let {
                BasicText(stringResource(R.string.mission_settings_refused, it).trim(), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            }
        }
    }
}

@Composable
private fun ModelField(
    label: String,
    modelId: String?,
    models: List<ModelInfo>,
    expanded: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    onPick: (ModelInfo) -> Unit,
) {
    val colors = FactoryTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FieldLabel(label)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .border(1.dp, colors.borderInner, FactoryTheme.shapes.control)
                .clickable(enabled = enabled, role = Role.DropdownList, onClick = onToggle)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                modelId?.let { modelLabel(it, models) } ?: stringResource(R.string.mission_settings_unset),
                Modifier.weight(1f),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Image(
                painterResource(if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down),
                null,
                Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(colors.textSecondary),
            )
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().border(1.dp, colors.borderInner, FactoryTheme.shapes.control).selectableGroup()) {
                for (model in models) {
                    val current = model.id == modelId
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .background(if (current) colors.selected else colors.surfaceRaised)
                            .selectable(current, role = Role.RadioButton) { onPick(model) }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            modelLabel(model.id, models),
                            Modifier.weight(1f),
                            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (current) Image(painterResource(R.drawable.ic_check), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.accentText))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EffortField(label: String, current: String?, choices: List<String>, enabled: Boolean, onPick: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FieldLabel(label)
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (choice in choices) FilterChip(effortLabel(choice), choice == current, enabled = enabled) { onPick(choice) }
        }
    }
}

@Composable
private fun SwitchRow(label: String, help: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
            BasicText(help, style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
        }
        Spacer(Modifier.width(12.dp))
        Box(
            Modifier
                .size(width = 36.dp, height = 20.dp)
                .background(if (checked) colors.accentFill else colors.borderOuter, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(Modifier.offset(x = if (checked) 18.dp else 2.dp).size(16.dp).background(colors.page, CircleShape))
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    BasicText(text, style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textSecondary))
}
