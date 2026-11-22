package dev.parthd.android.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.theme.FactoryTheme

/** The session top bar's overflow menu, in desktop's order. */
internal enum class SessionAction(val label: Int, val icon: Int) {
    Rename(R.string.session_rename, R.drawable.ic_pen_line),
    Fork(R.string.session_fork, R.drawable.ic_git_fork),
    Archive(R.string.session_archive, R.drawable.ic_archive),
    OpenTerminal(R.string.session_open_terminal, R.drawable.ic_terminal),
    CopyId(R.string.session_copy_id, R.drawable.ic_copy),
    CopyDirectory(R.string.session_copy_directory, R.drawable.ic_folder),
    Details(R.string.session_details, R.drawable.ic_info),
}

/**
 * Why [action] cannot run now, or null. Rename, Fork, and Archive need the session loaded; Copy
 * Working Directory needs a known folder.
 */
internal fun sessionActionBlocked(action: SessionAction, ready: Boolean, cwd: String?): Int? = when (action) {
    SessionAction.Rename, SessionAction.Fork, SessionAction.Archive -> if (ready) null else R.string.session_action_not_ready
    SessionAction.CopyDirectory -> if (cwd.isNullOrBlank()) R.string.session_no_directory else null
    SessionAction.OpenTerminal, SessionAction.CopyId, SessionAction.Details -> null
}

@Composable
internal fun ColumnScope.SessionMenu(ready: Boolean, cwd: String?, onAction: (SessionAction) -> Unit) {
    val colors = FactoryTheme.colors
    Column(Modifier.padding(vertical = 12.dp)) {
        SessionAction.entries.forEach { action ->
            val blocked = sessionActionBlocked(action, ready, cwd)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .alpha(if (blocked == null) 1f else 0.4f)
                    .clickable(enabled = blocked == null, role = Role.Button) { onAction(action) }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(painterResource(action.icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
                Column(Modifier.weight(1f)) {
                    BasicText(stringResource(action.label), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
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

@Composable
internal fun ColumnScope.SessionDetails(facts: SessionFacts, onContextUsage: () -> Unit) {
    val colors = FactoryTheme.colors
    val unknown = stringResource(R.string.session_unknown)
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BasicText(stringResource(R.string.session_details), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
        listOf(
            R.string.session_detail_id to facts.sessionId,
            R.string.session_detail_machine to facts.machine,
            R.string.session_detail_directory to facts.directory,
            R.string.session_detail_daemon to facts.daemonVersion,
            R.string.session_detail_model to facts.model,
        ).forEach { (label, value) ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SectionLabel(stringResource(label))
                BasicText(value?.takeIf { it.isNotBlank() } ?: unknown, style = FactoryTheme.type.mono.copy(color = colors.textPrimary))
            }
        }
        FactoryButton(stringResource(R.string.session_detail_context), onContextUsage, style = ButtonStyle.Secondary)
    }
}
