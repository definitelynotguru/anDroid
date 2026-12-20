package dev.parthd.android.chat

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.chat.diff.diffStat
import dev.parthd.android.missions.lastSegment
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.truncateCodePoints

/** The session top bar's overflow menu (artboard Q), grouped into session actions and copy/details. */
internal enum class SessionAction(val label: Int, val icon: Int, val group: Int) {
    Rename(R.string.session_rename, R.drawable.ic_pen_line, 0),
    Fork(R.string.session_fork, R.drawable.ic_git_fork, 0),
    Archive(R.string.session_archive, R.drawable.ic_archive, 0),
    OpenTerminal(R.string.session_open_terminal, R.drawable.ic_terminal, 0),
    CopyDirectory(R.string.session_copy_directory, R.drawable.ic_folder, 1),
    CopyId(R.string.session_copy_id, R.drawable.ic_copy, 1),
    CopyMarkdown(R.string.session_copy_markdown, R.drawable.ic_file_text, 1),
    Details(R.string.session_details, R.drawable.ic_info, 1),
}

/**
 * Why [action] cannot run now, or null. Rename, Fork, and Archive need the session loaded; Copy
 * Working Directory needs a known folder.
 */
internal fun transcriptHasText(items: List<TranscriptItem>): Boolean = items.any { item ->
    when (item) {
        is TranscriptItem.UserMessage -> item.text.isNotBlank()
        is TranscriptItem.AssistantText -> item.text.isNotBlank()
        else -> false
    }
}

internal fun sessionActionBlocked(
    action: SessionAction,
    ready: Boolean,
    cwd: String?,
    hasTranscript: Boolean = true,
): Int? = when (action) {
    SessionAction.Rename, SessionAction.Fork, SessionAction.Archive -> if (ready) null else R.string.session_action_not_ready
    SessionAction.CopyDirectory -> if (cwd.isNullOrBlank()) R.string.session_no_directory else null
    SessionAction.CopyMarkdown -> if (hasTranscript) null else R.string.session_no_transcript
    SessionAction.OpenTerminal, SessionAction.CopyId, SessionAction.Details -> null
}

private const val MAX_CLIPBOARD_CHARS = 250_000
private const val CLIPBOARD_TRUNCATED_SUFFIX = "\n\n...(truncated for clipboard)"

/** Caps clipboard payloads safely below Android's 1 MiB Binder transaction limit. */
internal fun clipSafeText(text: String, maxChars: Int = MAX_CLIPBOARD_CHARS): String {
    if (text.length <= maxChars) return text
    val keep = (maxChars - CLIPBOARD_TRUNCATED_SUFFIX.length).coerceAtLeast(0)
    return text.truncateCodePoints(keep, CLIPBOARD_TRUNCATED_SUFFIX)
}

/** Renders the loaded transcript as plain Markdown for Copy as Markdown. */
internal fun transcriptAsMarkdown(title: String?, items: List<TranscriptItem>): String {
    if (!transcriptHasText(items)) return ""
    return buildString {
        if (!title.isNullOrBlank()) append("# ").append(title.trim()).append("\n\n")
        items.forEach { item ->
            when (item) {
                is TranscriptItem.UserMessage -> if (item.text.isNotBlank()) append("## User\n\n").append(item.text.trim()).append("\n\n")
                is TranscriptItem.AssistantText -> if (item.text.isNotBlank()) append("## Assistant\n\n").append(item.text.trim()).append("\n\n")
                else -> Unit
            }
        }
    }.trimEnd()
}

@Composable
internal fun ColumnScope.SessionMenu(
    ready: Boolean,
    cwd: String?,
    hasTranscript: Boolean = true,
    onAction: (SessionAction) -> Unit,
) {
    val colors = FactoryTheme.colors
    Column(Modifier.padding(top = 4.dp, bottom = 12.dp)) {
        var previousGroup: Int? = null
        SessionAction.entries.forEach { action ->
            if (previousGroup != null && previousGroup != action.group) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .height(1.dp)
                        .background(colors.borderOuter),
                )
            }
            previousGroup = action.group
            val blocked = sessionActionBlocked(action, ready, cwd, hasTranscript)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .alpha(if (blocked == null) 1f else 0.4f)
                    .clickable(enabled = blocked == null, role = Role.Button) { onAction(action) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(painterResource(action.icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
                Column(Modifier.weight(1f)) {
                    BasicText(stringResource(action.label), style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    blocked?.let { BasicText(stringResource(it), style = FactoryTheme.type.caption.copy(color = colors.textTertiary)) }
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.RenameSession(title: TextFieldState, current: String?, onSave: (String) -> Unit, onCancel: () -> Unit) {
    val trimmed = title.text.toString().trim()
    TitleSheet(R.string.session_rename_title, title, R.string.save, trimmed.isNotEmpty() && trimmed != current?.trim(), onSave, onCancel)
}

/** Desktop's "Fork Session" modal: the copy's title, which starts as [ChatController.forkTitle]. */
@Composable
internal fun ColumnScope.ForkSession(title: TextFieldState, onFork: (String) -> Unit, onCancel: () -> Unit) {
    TitleSheet(R.string.session_fork_title, title, R.string.session_fork, title.text.isNotBlank(), onFork, onCancel)
}

@Composable
private fun TitleSheet(heading: Int, title: TextFieldState, action: Int, canSubmit: Boolean, onSubmit: (String) -> Unit, onCancel: () -> Unit) {
    val trimmed = title.text.toString().trim()
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BasicText(stringResource(heading), style = FactoryTheme.type.title.copy(color = FactoryTheme.colors.textPrimary))
        FactoryTextField(
            title,
            stringResource(R.string.session_rename_placeholder),
            Modifier.focusRequester(focus),
            onDone = { if (canSubmit) onSubmit(trimmed) },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            FactoryButton(stringResource(R.string.cancel), onCancel, style = ButtonStyle.Text)
            FactoryButton(stringResource(action), { onSubmit(trimmed) }, enabled = canSubmit)
        }
    }
}

/** Asked before Archive leaves the session, since the phone has no way to unarchive it. */
@Composable
internal fun ColumnScope.ArchiveConfirm(onArchive: () -> Unit, onCancel: () -> Unit) {
    val colors = FactoryTheme.colors
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BasicText(stringResource(R.string.session_archive_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
        BasicText(stringResource(R.string.session_archive_body), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            FactoryButton(stringResource(R.string.cancel), onCancel, style = ButtonStyle.Text)
            FactoryButton(stringResource(R.string.session_archive), onArchive)
        }
    }
}

internal data class SessionFacts(
    val sessionId: String,
    val machine: String?,
    val directory: String?,
    val daemonVersion: String?,
    val model: String?,
)

/** Session panel sheet (artboard P): title + rename, Environment rows, context usage, and session facts. */
@Composable
internal fun ColumnScope.SessionDetails(
    facts: SessionFacts,
    onContextUsage: () -> Unit,
    title: String? = null,
    branch: String? = null,
    additions: Int? = null,
    deletions: Int? = null,
    canRename: Boolean = false,
    onRename: (() -> Unit)? = null,
    onOpenChanges: (() -> Unit)? = null,
) {
    val colors = FactoryTheme.colors
    val unknown = stringResource(R.string.session_unknown)
    val dir = facts.directory?.takeIf { it.isNotBlank() }
    val project = dir?.let(::lastSegment)?.takeIf { it.isNotBlank() }
    val heading = title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.session_details)
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(heading, style = FactoryTheme.type.title.copy(color = colors.textPrimary), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (dir != null) {
                    val subtitle = if (project != null && project != dir) "$project · $dir" else dir
                    BasicText(subtitle, style = FactoryTheme.type.mono.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (onRename != null) {
                val renameLabel = stringResource(R.string.session_rename)
                Box(
                    Modifier
                        .size(40.dp)
                        .alpha(if (canRename) 1f else 0.4f)
                        .clickable(enabled = canRename, role = Role.Button, onClickLabel = renameLabel, onClick = onRename),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painterResource(R.drawable.ic_pen_line),
                        contentDescription = renameLabel,
                        modifier = Modifier.size(16.dp),
                        colorFilter = ColorFilter.tint(colors.textSecondary),
                    )
                }
            }
        }
        SectionLabel(stringResource(R.string.session_panel_environment), Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        EnvironmentRow(
            icon = R.drawable.ic_monitor,
            label = stringResource(R.string.session_detail_machine),
            value = facts.machine?.takeIf { it.isNotBlank() } ?: unknown,
        )
        if (onOpenChanges != null) {
            val stat = if (additions != null && deletions != null && (additions > 0 || deletions > 0)) diffStat(additions, deletions) else null
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clickable(role = Role.Button, onClick = onOpenChanges)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(painterResource(R.drawable.ic_file_diff), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
                BasicText(stringResource(R.string.session_panel_changes), Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1)
                if (stat != null) BasicText(stat, style = FactoryTheme.type.mono, maxLines = 1)
                Image(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
            }
        }
        if (!branch.isNullOrBlank()) {
            EnvironmentRow(
                icon = R.drawable.ic_git_branch,
                label = branch,
                value = null,
                monoLabel = true,
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(role = Role.Button, onClick = onContextUsage)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(painterResource(R.drawable.ic_info), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
            BasicText(stringResource(R.string.session_detail_context), Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1)
            Image(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .height(1.dp)
                .background(colors.borderOuter),
        )
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                R.string.session_detail_id to facts.sessionId,
                R.string.session_detail_directory to facts.directory,
                R.string.session_detail_daemon to facts.daemonVersion,
                R.string.session_detail_model to facts.model,
            ).forEach { (label, value) ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SectionLabel(stringResource(label))
                    BasicText(
                        value?.takeIf { it.isNotBlank() } ?: unknown,
                        style = FactoryTheme.type.mono.copy(color = colors.textSecondary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun EnvironmentRow(
    @DrawableRes icon: Int,
    label: String,
    value: String?,
    monoLabel: Boolean = false,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        BasicText(
            label,
            Modifier.weight(1f),
            style = (if (monoLabel) FactoryTheme.type.mono else FactoryTheme.type.ui).copy(color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (value != null) {
            BasicText(
                value,
                style = FactoryTheme.type.mono.copy(color = colors.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
