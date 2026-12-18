package dev.parthd.android.chat

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.SkillInfo

/** A custom model's name starts with its provider, as in "DroidProxy: GPT 6.1 Sol", which the chip has no room for. */
internal fun chipModelLabel(modelId: String, models: List<ModelInfo>): String {
    val label = modelLabel(modelId, models)
    if (models.none { it.id == modelId && it.isCustom }) return label
    return label.substringAfter(": ").ifBlank { label }
}

/** Autonomy and mode in one chip, so the model chip keeps the rest of a phone's row. It opens [SessionSettingsList]. */
@Composable
internal fun SessionSettingsChip(settings: SessionSettings, enabled: Boolean = true, onClick: () -> Unit) {
    val level = settings.autonomyLevel
    val label = when {
        isMission(settings) -> stringResource(R.string.session_settings_mission)
        isSpec(settings) -> stringResource(R.string.session_settings_spec)
        level == null -> stringResource(R.string.session_settings_normal)
        else -> null
    }
    val autonomy = level?.let { stringResource(R.string.session_settings_autonomy, autonomyLabel(it)) }
    val description = stringResource(R.string.session_settings_chip, listOfNotNull(autonomy, modeLabel(settings)).joinToString(", "))
    val highlighted = isSpec(settings) || isMission(settings)
    Row(
        Modifier
            .heightIn(min = 40.dp)
            .then(if (highlighted) Modifier.modeChipFrame(true) else Modifier)
            .alpha(if (enabled) 1f else 0.5f)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (level != null) Bars(autonomyBars(level), 3)
        if (label != null) BasicText(label, style = chipText(), maxLines = 1)
    }
}

/** The settings chip's sheet. A row hands the sheet over to that setting's own list. */
@Composable
internal fun ColumnScope.SessionSettingsList(
    settings: SessionSettings,
    mcpServers: List<SessionEvent.McpServer>?,
    skills: List<SkillInfo>?,
    onOpen: (ComposerPicker) -> Unit,
) {
    val colors = FactoryTheme.colors
    SectionLabel(stringResource(R.string.session_settings), Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp))
    settings.autonomyLevel?.let { level ->
        SettingRow(stringResource(R.string.chat_autonomy), autonomyLabel(level), mark = { Bars(autonomyBars(level), 3) }) { onOpen(ComposerPicker.Autonomy) }
    }
    SettingRow(stringResource(R.string.mode_title), modeLabel(settings), onClick = if (isMission(settings)) null else ({ onOpen(ComposerPicker.Mode) }))
    mcpServers?.let { servers ->
        val dot = when {
            mcpFailed(servers) -> colors.errorText
            mcpConnected(servers) > 0 -> colors.accentFill
            else -> colors.textTertiary
        }
        SettingRow(
            stringResource(R.string.mcp),
            servers.size.takeIf { it > 0 }?.toString(),
            mark = { Box(Modifier.size(6.dp).background(dot, CircleShape)) },
        ) { onOpen(ComposerPicker.Mcp) }
    }
    SettingRow(
        stringResource(R.string.skills),
        skills?.size?.takeIf { it > 0 }?.toString(),
        muted = skills == null,
        onClick = if (skills == null) null else ({ onOpen(ComposerPicker.Skills) }),
    )
    Spacer(Modifier.height(8.dp))
}

/** The composer's "+" sheet (artboard H): Connectors, Skills, Spec Mode toggle, Add photos, Add files, Take a photo. */
@Composable
internal fun ColumnScope.ComposerMenuSheet(
    settings: SessionSettings?,
    mcpServers: List<SessionEvent.McpServer>?,
    skills: List<SkillInfo>?,
    ready: Boolean,
    onOpenPicker: (ComposerPicker) -> Unit,
    onToggleSpec: (Boolean) -> Unit,
    onAddPhotos: () -> Unit,
    onAddFiles: () -> Unit,
    onTakePhoto: () -> Unit,
) {
    val colors = FactoryTheme.colors
    var hasTop = false
    mcpServers?.let { servers ->
        hasTop = true
        MenuActionRow(
            icon = R.drawable.ic_link,
            label = stringResource(R.string.composer_menu_connectors),
            trailing = servers.size.takeIf { it > 0 }?.toString(),
            enabled = true,
            onClick = { onOpenPicker(ComposerPicker.Mcp) },
        )
    }
    skills?.let { list ->
        hasTop = true
        MenuActionRow(
            icon = R.drawable.ic_file_text,
            label = stringResource(R.string.skills),
            trailing = list.size.takeIf { it > 0 }?.toString(),
            enabled = true,
            onClick = { onOpenPicker(ComposerPicker.Skills) },
        )
    }
    if (settings != null && !isMission(settings)) {
        if (hasTop) MenuDivider()
        val spec = isSpec(settings)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .alpha(if (ready) 1f else 0.4f)
                .toggleable(value = spec, enabled = ready, role = Role.Switch, onValueChange = onToggleSpec)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(painterResource(R.drawable.ic_list), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
            BasicText(
                stringResource(R.string.mode_spec),
                Modifier.weight(1f),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
            )
            CompactSwitch(checked = spec)
        }
        MenuDivider()
    } else if (hasTop) {
        MenuDivider()
    }
    MenuActionRow(
        icon = R.drawable.ic_paperclip,
        label = stringResource(R.string.composer_menu_add_photos),
        onClick = onAddPhotos,
    )
    MenuActionRow(
        icon = R.drawable.ic_file_plus,
        label = stringResource(R.string.composer_menu_add_files),
        onClick = onAddFiles,
    )
    MenuActionRow(
        icon = R.drawable.ic_camera,
        label = stringResource(R.string.composer_menu_take_photo),
        onClick = onTakePhoto,
    )
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun MenuActionRow(
    @DrawableRes icon: Int,
    label: String,
    trailing: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        BasicText(label, Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1)
        trailing?.let { BasicText(it, style = FactoryTheme.type.mono.copy(color = colors.textTertiary), maxLines = 1) }
    }
}

@Composable
private fun CompactSwitch(checked: Boolean) {
    val colors = FactoryTheme.colors
    val track = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .size(width = 36.dp, height = 20.dp)
            .then(
                if (checked) {
                    Modifier.background(colors.accentFill, track)
                } else {
                    Modifier.background(colors.hover, track).border(1.dp, colors.borderStrong, track)
                },
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset(x = if (checked) 18.dp else 3.dp)
                .size(14.dp)
                .background(if (checked) colors.onAccent else colors.textSecondary, CircleShape),
        )
    }
}

@Composable
private fun MenuDivider() = Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp).height(1.dp).background(FactoryTheme.colors.borderOuter))

@Composable
private fun modeLabel(settings: SessionSettings) = stringResource(
    when {
        isMission(settings) -> R.string.mode_mission
        isSpec(settings) -> R.string.mode_spec
        else -> R.string.mode_normal
    },
)

@Composable
private fun SettingRow(
    label: String,
    value: String?,
    muted: Boolean = false,
    mark: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)?,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier.semantics(mergeDescendants = true) {})
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(label, Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = if (muted) colors.textTertiary else colors.textPrimary), maxLines = 1)
        mark?.invoke()
        if (value != null) BasicText(value, style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 1)
    }
}
