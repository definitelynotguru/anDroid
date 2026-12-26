package dev.parthd.android.machines

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.MachineId
import dev.parthd.android.R
import dev.parthd.android.chat.SheetSearchField
import dev.parthd.android.home.KindBadge
import dev.parthd.android.home.statusColor
import dev.parthd.android.home.statusText
import dev.parthd.android.missions.lastSegment
import dev.parthd.android.missions.shortPath
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.Endpoint
import kotlinx.coroutines.launch

private val CardShape = RoundedCornerShape(8.dp)

/**
 * A bottom sheet over Home. [machine] null hides it; the last machine stays on screen while the
 * sheet slides out.
 */
@Composable
fun MachineSheet(
    machine: MachineUi?,
    prefs: MachinePrefs,
    endpoint: Endpoint?,
    onSave: (MachinePrefs) -> Unit,
    onDismiss: () -> Unit,
) {
    var shown by remember { mutableStateOf(machine) }
    if (machine != null) shown = machine
    BottomSheet(visible = machine != null, onDismiss = onDismiss) {
        shown?.let { key(it.machine.id) { SheetBody(it, prefs, endpoint, onSave, onDismiss) } }
    }
}

@Composable
private fun SheetBody(
    ui: MachineUi,
    prefs: MachinePrefs,
    endpoint: Endpoint?,
    onSave: (MachinePrefs) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = FactoryTheme.colors
    var mode by rememberSaveable(ui.machine.id) { mutableStateOf(prefs.mode) }
    val address = rememberTextFieldState(prefs.directUrl.orEmpty())
    val typed = address.text.toString()
    val normalized = normalizeDirectUrl(typed)
    val needsAddress = mode != ConnectionMode.RELAY
    val valid = !needsAddress || normalized != null
    val next = MachinePrefs(mode, if (typed.isBlank()) null else normalized ?: typed.trim())
    val changed = next != prefs

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.selected, CardShape)
                .border(1.dp, colors.borderInner, CardShape)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painterResource(if (ui.machine.kind == Kind.MANAGED) R.drawable.ic_cloud else R.drawable.ic_monitor),
                null,
                Modifier.size(18.dp),
                colorFilter = ColorFilter.tint(colors.textSecondary),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        ui.machine.name,
                        Modifier.weight(1f, fill = false),
                        style = FactoryTheme.type.title.copy(color = colors.textPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(8.dp))
                    KindBadge(ui.machine.kind)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(statusColor(ui.status))
                    Spacer(Modifier.width(6.dp))
                    val using = when (endpoint) {
                        is Endpoint.Direct -> stringResource(R.string.machine_using_direct, endpoint.url)
                        is Endpoint.Relay -> stringResource(R.string.machine_using_relay)
                        null -> null
                    }
                    BasicText(
                        text = listOfNotNull(statusText(ui.status), using, ui.machine.remoteUser.takeIf { it.isNotEmpty() }).joinToString("  ·  "),
                        style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        statusExplanation(ui.status)?.let {
            BasicText(stringResource(it, ui.machine.name), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }

        SectionLabel(stringResource(R.string.machine_connection), Modifier.padding(top = 4.dp))
        ModePicker(mode) { mode = it }
        BasicText(
            text = stringResource(
                when (mode) {
                    ConnectionMode.RELAY -> R.string.machine_mode_relay_body
                    ConnectionMode.DIRECT -> R.string.machine_mode_direct_body
                    ConnectionMode.AUTO -> R.string.machine_mode_auto_body
                },
            ),
            style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
        )

        if (needsAddress) {
            SectionLabel(stringResource(R.string.machine_address), Modifier.padding(top = 4.dp))
            FactoryTextField(state = address, placeholder = "ws://192.168.1.20:47125", keyboardType = KeyboardType.Uri)
            if (typed.isNotBlank() && normalized == null) {
                BasicText(stringResource(R.string.machine_address_invalid), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            }
            if (normalized != null && normalized.startsWith("ws://")) {
                BasicText(
                    text = stringResource(R.string.machine_plain_ws_warning),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, colors.warningFill, CardShape)
                        .padding(10.dp),
                    style = FactoryTheme.type.caption.copy(color = colors.warningText),
                )
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth()) {
            FactoryButton(stringResource(R.string.cancel), onDismiss, style = ButtonStyle.Text)
            FactoryButton(
                stringResource(R.string.save),
                {
                    onSave(next)
                    onDismiss()
                },
                enabled = changed && valid,
            )
        }
    }
}

@Composable
private fun ModePicker(mode: ConnectionMode, onChange: (ConnectionMode) -> Unit) {
    val colors = FactoryTheme.colors
    val innerShape = RoundedCornerShape(6.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, CardShape)
            .border(1.dp, colors.borderInner, CardShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ConnectionMode.entries.forEach { option ->
            val selected = option == mode
            val fill by animateColorAsState(if (selected) colors.selected else Color.Transparent, tween(100), label = "mode fill")
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clip(innerShape)
                    .background(fill, innerShape)
                    .semantics { this.selected = selected }
                    .clickable(role = Role.Tab) { onChange(option) },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = stringResource(
                        when (option) {
                            ConnectionMode.RELAY -> R.string.machine_mode_relay
                            ConnectionMode.DIRECT -> R.string.machine_mode_direct
                            ConnectionMode.AUTO -> R.string.machine_mode_auto
                        },
                    ),
                    style = FactoryTheme.type.ui.copy(
                        color = if (selected) colors.textPrimary else colors.textSecondary,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
        }
    }
}

@Composable
internal fun MachineCardRow(
    ui: MachineUi,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FactoryTheme.colors
    val subtitle = stringResource(
        if (ui.machine.kind == Kind.MANAGED) R.string.machine_kind_cloud_body else R.string.machine_kind_local_body,
    )
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(CardShape)
            .background(if (selected) colors.selected else Color.Transparent, CardShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painterResource(if (ui.machine.kind == Kind.MANAGED) R.drawable.ic_cloud else R.drawable.ic_monitor),
            null,
            Modifier.size(16.dp),
            colorFilter = ColorFilter.tint(colors.textSecondary),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                ui.machine.name,
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                subtitle,
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) Box(Modifier.size(7.dp).background(colors.accentFill, CircleShape))
    }
}

private fun projectRawParent(path: String): String? {
    val trimmed = path.trimEnd('/', '\\')
    val slash = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
    if (slash < 0) return null
    return if (slash == 0) trimmed.substring(0, 1) else trimmed.substring(0, slash)
}

private data class ProjectRow(
    val path: String,
    val label: String,
    val subtitle: String?,
    val shortFullPath: String,
)

@Composable
internal fun ProjectPickRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
) {
    val colors = FactoryTheme.colors
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(CardShape)
            .background(if (selected) colors.selected else Color.Transparent, CardShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                label,
                style = FactoryTheme.type.ui.copy(color = if (selected) colors.textPrimary else colors.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                BasicText(
                    subtitle,
                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) Box(Modifier.size(7.dp).background(colors.accentFill, CircleShape))
    }
}

private fun isValidProjectPath(path: String): Boolean {
    if (path.isEmpty() || path.any { it == '\u0000' || it == '\n' || it == '\r' }) return false
    return path.startsWith("/") ||
        path == "~" ||
        path.startsWith("~/") ||
        path.startsWith("~\\") ||
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '/' || path[2] == '\\'))
}

@Composable
internal fun ColumnScope.MachineProjectPicker(
    machines: List<MachineUi>,
    selectedMachineId: MachineId?,
    projects: List<String>,
    selectedProject: String?,
    onSelectMachine: (MachineUi) -> Unit,
    onSelectProject: (String) -> Unit,
    onValidateProject: (suspend (String) -> String?)? = null,
) {
    val colors = FactoryTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        machines.forEach { ui ->
            MachineCardRow(
                ui = ui,
                selected = ui.machine.id == selectedMachineId,
                onClick = { onSelectMachine(ui) },
            )
        }
        if (selectedMachineId != null) {
            if (machines.isNotEmpty()) {
                Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(1.dp).background(colors.borderOuter))
            }
            key(selectedMachineId) {
                val query = rememberTextFieldState()
                var adding by rememberSaveable { mutableStateOf(false) }
                val customPath = rememberTextFieldState()
                val pathFocus = remember { FocusRequester() }
                val scope = rememberCoroutineScope()
                var validationError by remember { mutableStateOf<String?>(null) }
                var validating by remember { mutableStateOf(false) }

                val filter = query.text.toString().trim()
                val trimmed = customPath.text.toString().trim()

                LaunchedEffect(adding) {
                    if (adding) {
                        withFrameNanos { }
                        pathFocus.requestFocus()
                    }
                }
                LaunchedEffect(trimmed) {
                    if (adding) validationError = null
                }
                LaunchedEffect(filter) {
                    if (!adding) validationError = null
                }

                fun submitPath(path: String, clearCustom: Boolean) {
                    val clean = path.trim()
                    if (!isValidProjectPath(clean) || validating) return
                    if (onValidateProject == null) {
                        onSelectProject(clean)
                        if (clearCustom) {
                            customPath.setTextAndPlaceCursorAtEnd("")
                            adding = false
                        }
                        return
                    }
                    validating = true
                    validationError = null
                    scope.launch {
                        val error = try {
                            onValidateProject(clean)
                        } finally {
                            validating = false
                        }
                        if (error != null) {
                            validationError = error
                        } else {
                            onSelectProject(clean)
                            if (clearCustom) {
                                customPath.setTextAndPlaceCursorAtEnd("")
                                adding = false
                            }
                        }
                    }
                }

                SheetSearchField(query, stringResource(R.string.machine_search_projects), Modifier.padding(bottom = 6.dp))
                val allProjects = remember(projects, selectedProject) {
                    val current = selectedProject?.trim().orEmpty()
                    if (current.isNotEmpty() && current !in projects) listOf(current) + projects else projects
                }
                val projectRows = remember(allProjects) {
                    val entries = allProjects.map { path ->
                        val label = lastSegment(path).ifBlank { path }
                        val rawParent = projectRawParent(path)
                        val shortParent = rawParent?.let(::shortPath)
                        Triple(path, label, rawParent to shortParent)
                    }
                    val colliding = entries
                        .groupBy { (_, label, parents) -> label to parents.second }
                        .filterValues { group -> group.mapTo(mutableSetOf()) { it.first }.size > 1 }
                        .keys
                    entries.map { (path, label, parents) ->
                        val (rawParent, shortParent) = parents
                        ProjectRow(
                            path = path,
                            label = label,
                            subtitle = if ((label to shortParent) in colliding) rawParent else shortParent,
                            shortFullPath = shortPath(path),
                        )
                    }
                }
                val shownProjects = if (filter.isEmpty()) {
                    projectRows
                } else {
                    projectRows.filter { row ->
                        row.path.contains(filter, ignoreCase = true) ||
                            row.shortFullPath.contains(filter, ignoreCase = true) ||
                            row.label.contains(filter, ignoreCase = true) ||
                            row.subtitle?.contains(filter, ignoreCase = true) == true
                    }
                }
                val directPath = filter.takeIf {
                    isValidProjectPath(it) && shownProjects.none { row -> row.path == it || row.shortFullPath == it }
                }

                if (!adding) {
                    if (directPath != null) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                                .clip(CardShape)
                                .clickable(role = Role.Button, enabled = !validating) {
                                    submitPath(directPath, clearCustom = false)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Image(painterResource(R.drawable.ic_plus), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.accentFill))
                            BasicText(
                                stringResource(R.string.machine_use_project_path, directPath),
                                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        validationError?.let { error ->
                            BasicText(
                                error,
                                Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                                style = FactoryTheme.type.caption.copy(color = colors.errorText),
                            )
                        }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(CardShape)
                            .clickable(role = Role.Button) {
                                if (customPath.text.isBlank() && directPath != null) {
                                    customPath.setTextAndPlaceCursorAtEnd(directPath)
                                }
                                validationError = null
                                adding = true
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(painterResource(R.drawable.ic_plus), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
                        BasicText(stringResource(R.string.machine_add_project), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                    }
                } else {
                    val pathInvalid = trimmed.isNotEmpty() && !isValidProjectPath(trimmed)
                    val errorText = validationError ?: if (pathInvalid) stringResource(R.string.machine_project_path_invalid) else null
                    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FactoryTextField(
                            state = customPath,
                            placeholder = stringResource(R.string.new_session_folder_hint),
                            modifier = Modifier.focusRequester(pathFocus),
                            keyboardType = KeyboardType.Uri,
                            onDone = { submitPath(trimmed, clearCustom = true) },
                        )
                        if (errorText != null) {
                            BasicText(errorText, style = FactoryTheme.type.caption.copy(color = colors.errorText))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                            FactoryButton(
                                stringResource(R.string.cancel),
                                {
                                    validationError = null
                                    adding = false
                                },
                                style = ButtonStyle.Text,
                            )
                            FactoryButton(
                                stringResource(R.string.save),
                                { submitPath(trimmed, clearCustom = true) },
                                enabled = trimmed.isNotEmpty() && !pathInvalid && !validating,
                            )
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(1.dp).background(colors.borderOuter))
                if (shownProjects.isNotEmpty()) {
                    shownProjects.forEach { row ->
                        ProjectPickRow(
                            label = row.label,
                            selected = row.path == selectedProject,
                            onClick = { onSelectProject(row.path) },
                            subtitle = row.subtitle,
                        )
                    }
                } else if (filter.isNotEmpty()) {
                    BasicText(
                        stringResource(R.string.machine_no_matching_projects),
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                    )
                }
            }
        }
    }
}
