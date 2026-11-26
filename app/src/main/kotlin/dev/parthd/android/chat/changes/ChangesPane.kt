package dev.parthd.android.chat.changes

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.chat.diff.DiffRow
import dev.parthd.android.chat.diff.FileDiff
import dev.parthd.android.chat.diff.LineKind
import dev.parthd.android.chat.diff.diffStat
import dev.parthd.android.chat.diff.languageForPath
import dev.parthd.android.chat.diff.numberWidth
import dev.parthd.android.chat.markdown.highlight
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Files past this many diff lines stay plain, so one huge file does not stall highlighting. */
private const val HIGHLIGHT_LINE_LIMIT = 3_000

@DrawableRes
internal fun gitActionIcon(action: GitAction): Int = when {
    action.opensRequest -> R.drawable.ic_git_pull_request_arrow
    action.mutates -> R.drawable.ic_git_commit_horizontal
    else -> R.drawable.ic_external_link
}

@Composable
internal fun gitActionLabel(action: GitAction, abbreviation: String): String = when (action) {
    GitAction.Commit -> stringResource(R.string.git_action_commit)
    GitAction.CommitAndPush -> stringResource(R.string.git_action_commit_and_push)
    GitAction.Push -> stringResource(R.string.git_action_push)
    GitAction.CreatePullRequest -> stringResource(R.string.git_action_create_request, abbreviation)
    GitAction.CreateDraftPullRequest -> stringResource(R.string.git_action_create_draft_request, abbreviation)
    GitAction.CreateStackedPullRequest -> stringResource(R.string.git_action_create_stacked_request, abbreviation)
    GitAction.CreateStackedDraftPullRequest -> stringResource(R.string.git_action_create_stacked_draft_request, abbreviation)
    GitAction.ViewPullRequest -> stringResource(R.string.git_action_view_request, abbreviation)
}

/** The transcript row title desktop shows for a git action message. */
@Composable
internal fun gitMessageTitle(action: GitAction): String = when (action) {
    GitAction.Commit -> stringResource(R.string.git_message_commit)
    GitAction.CommitAndPush -> stringResource(R.string.git_message_commit_and_push)
    GitAction.Push -> stringResource(R.string.git_message_push)
    GitAction.CreatePullRequest -> stringResource(R.string.git_message_create_request)
    GitAction.CreateDraftPullRequest -> stringResource(R.string.git_message_create_draft_request)
    GitAction.CreateStackedPullRequest -> stringResource(R.string.git_message_create_stacked_request)
    GitAction.CreateStackedDraftPullRequest -> stringResource(R.string.git_message_create_stacked_draft_request)
    GitAction.ViewPullRequest -> stringResource(R.string.git_action_view_request, Provider.GitHub.abbreviation)
}

@Composable
internal fun gitMessageBody(action: GitAction): String = when (action) {
    GitAction.Commit -> stringResource(R.string.git_message_commit_body)
    GitAction.CommitAndPush -> stringResource(R.string.git_message_commit_and_push_body)
    GitAction.Push -> stringResource(R.string.git_message_push_body)
    GitAction.CreatePullRequest -> stringResource(R.string.git_message_create_request_body)
    GitAction.CreateDraftPullRequest -> stringResource(R.string.git_message_create_draft_request_body)
    GitAction.CreateStackedPullRequest -> stringResource(R.string.git_message_create_stacked_request_body)
    GitAction.CreateStackedDraftPullRequest -> stringResource(R.string.git_message_create_stacked_draft_request_body)
    GitAction.ViewPullRequest -> ""
}

/** Desktop's tooltip for a disabled action, or null when [action] can run. */
@Composable
internal fun disabledReason(action: GitAction, availability: GitAvailability, working: Boolean): String? {
    if (availability.allows(action) && !(working && action.mutates)) return null
    if (working && action.mutates) return stringResource(R.string.git_disabled_running)
    val request = availability.abbreviation
    if (action.aboutRequest) {
        if (availability.remote == null) return stringResource(R.string.git_disabled_unsupported_remote, Provider.GitHub.abbreviation)
        when (availability.requestState) {
            RequestState.Unknown -> return stringResource(R.string.git_disabled_lookup_pending, request)
            RequestState.Unavailable -> return stringResource(R.string.git_disabled_lookup_failed, request)
            else -> {}
        }
    }
    return when (action) {
        GitAction.Commit, GitAction.CommitAndPush -> stringResource(R.string.git_unavailable_commit)
        GitAction.Push -> stringResource(R.string.git_unavailable_push)
        GitAction.CreatePullRequest, GitAction.CreateDraftPullRequest, GitAction.CreateStackedPullRequest, GitAction.CreateStackedDraftPullRequest ->
            stringResource(R.string.git_unavailable_request, request)
        GitAction.ViewPullRequest -> stringResource(R.string.git_unavailable_view, request)
    }
}

@Composable
private fun scopeLabel(scope: DiffScope) = when (scope) {
    DiffScope.Uncommitted -> stringResource(R.string.diff_scope_uncommitted)
    DiffScope.Local -> stringResource(R.string.diff_scope_local)
    DiffScope.Committed -> stringResource(R.string.diff_scope_committed)
    DiffScope.Branch -> stringResource(R.string.diff_scope_branch)
}

@Composable
private fun scopeCount(scope: DiffScope, count: Int) = when (scope) {
    DiffScope.Uncommitted -> pluralStringResource(R.plurals.diff_count_uncommitted, count, count)
    DiffScope.Local -> pluralStringResource(R.plurals.diff_count_local, count, count)
    DiffScope.Committed -> pluralStringResource(R.plurals.diff_count_committed, count, count)
    DiffScope.Branch -> pluralStringResource(R.plurals.diff_count_branch, count, count)
}

@Composable
private fun scopeEmpty(scope: DiffScope) = when (scope) {
    DiffScope.Uncommitted -> stringResource(R.string.diff_empty_uncommitted)
    DiffScope.Local -> stringResource(R.string.diff_empty_local)
    DiffScope.Committed -> stringResource(R.string.diff_empty_committed)
    DiffScope.Branch -> stringResource(R.string.diff_empty_branch)
}

@Composable
private fun unavailableText(state: ChangesState): String = state.unavailableMessage ?: when (state.unavailableReason) {
    "missing_session_cwd" -> stringResource(R.string.diff_unavailable_missing_cwd)
    "not_git_repository" -> stringResource(R.string.diff_unavailable_not_git)
    "git_not_available" -> stringResource(R.string.diff_unavailable_no_git)
    else -> stringResource(R.string.diff_unavailable_unknown)
}

/**
 * The Changes tab: desktop's diff viewer for a phone. A source selector, the files with their
 * highlighted hunks, a direct commit for uncommitted work, and the git action split button.
 */
@Composable
fun ChangesPane(
    state: ChangesState,
    working: Boolean,
    onRefresh: () -> Unit,
    onCommit: (message: String, onDone: () -> Unit) -> Unit,
    onAction: (GitAction) -> Unit,
    onOpenMenu: () -> Unit,
    modifier: Modifier = Modifier,
    /** The scope the user picked, null for the default one. */
    pickedScope: MutableState<DiffScope?> = rememberSaveable { mutableStateOf(null) },
) {
    val colors = FactoryTheme.colors
    var picked by pickedScope
    // Above the lazy list, so the draft outlives the commit row while another scope is shown.
    val commitMessage = rememberTextFieldState()
    val scope = picked ?: if ((state.diff?.unstagedFiles?.size ?: 0) > 0 || state.diff == null) DiffScope.Uncommitted else DiffScope.Branch
    Column(modifier.fillMaxSize()) {
        ScopeBar(state, scope, onSelect = { picked = it }, onRefresh = onRefresh)
        if (state.diff != null && state.error != null) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(state.error, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                FactoryButton(stringResource(R.string.retry), onRefresh, style = ButtonStyle.Text)
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            val diff = state.diff
            when {
                state.unavailable -> Notice(stringResource(R.string.diff_unavailable), unavailableText(state))
                diff == null && state.error != null -> Notice(stringResource(R.string.diff_unavailable), state.error, onRetry = onRefresh)
                diff == null -> Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    BasicText(stringResource(R.string.diff_loading), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                }
                else -> ScopeBody(state, scope, working, commitMessage, onCommit)
            }
        }
        if (state.diff != null) ActionBar(availabilityOf(state.diff), working, onAction, onOpenMenu)
    }
}

@Composable
private fun ScopeBar(state: ChangesState, selected: DiffScope, onSelect: (DiffScope) -> Unit, onRefresh: () -> Unit) {
    val colors = FactoryTheme.colors
    val diff = state.diff
    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DiffScope.entries.forEach { scope ->
                val count = when (scope) {
                    DiffScope.Uncommitted -> diff?.unstagedFiles?.size
                    DiffScope.Local -> diff?.localFiles?.size
                    DiffScope.Committed -> diff?.committedFiles?.size
                    DiffScope.Branch -> diff?.files?.size
                } ?: 0
                val active = scope == selected
                Box(
                    Modifier.heightIn(min = 44.dp).clickable(role = Role.Tab) { onSelect(scope) },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier
                            .background(if (active) colors.selected else colors.page, FactoryTheme.shapes.control)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(scopeLabel(scope), style = FactoryTheme.type.ui.copy(color = if (active) colors.textPrimary else colors.textSecondary))
                        if (count > 0) BasicText(count.toString(), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
                    }
                }
            }
        }
        val refresh = stringResource(R.string.diff_refresh)
        Box(
            Modifier.size(48.dp).semantics { contentDescription = refresh }.clickable(role = Role.Button, onClick = onRefresh),
            contentAlignment = Alignment.Center,
        ) {
            if (state.loading) {
                Spinner()
            } else {
                Image(painterResource(R.drawable.ic_refresh_cw), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
            }
        }
    }
}

@Composable
private fun Notice(title: String, body: String, onRetry: (() -> Unit)? = null) {
    val colors = FactoryTheme.colors
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        BasicText(title, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
        Spacer(Modifier.height(4.dp))
        BasicText(body, style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        if (onRetry != null) FactoryButton(stringResource(R.string.retry), onRetry, style = ButtonStyle.Text)
    }
}

/** Each file's lines highlighted on their own, off the main thread, keyed by path. */
@Composable
private fun rememberHighlights(files: List<FileDiff>): Map<String, List<AnnotatedString>> {
    val colors = FactoryTheme.colors
    val result by produceState(emptyMap<String, List<AnnotatedString>>(), files, colors) {
        value = withContext(Dispatchers.Default) {
            files.filter { it.lines.size <= HIGHLIGHT_LINE_LIMIT && languageForPath(it.path).isNotEmpty() }.associate { file ->
                val language = languageForPath(file.path)
                file.path to file.lines.map { line ->
                    if (line.kind == LineKind.Hunk || line.kind == LineKind.Note) AnnotatedString(line.text) else highlight(line.text, language, colors)
                }
            }
        }
    }
    return result
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScopeBody(state: ChangesState, scope: DiffScope, working: Boolean, commitMessage: TextFieldState, onCommit: (String, () -> Unit) -> Unit) {
    val colors = FactoryTheme.colors
    val diff = state.diff ?: return
    val changes = state.scopes[scope]
    val stats = when (scope) {
        DiffScope.Uncommitted -> Triple(diff.unstagedFiles.size, diff.unstagedTotalAdditions, diff.unstagedTotalDeletions)
        DiffScope.Local -> Triple(diff.localFiles.size, diff.localTotalAdditions, diff.localTotalDeletions)
        DiffScope.Committed -> Triple(diff.committedFiles.size, diff.committedTotalAdditions, diff.committedTotalDeletions)
        DiffScope.Branch -> Triple(diff.files.size, diff.totalAdditions, diff.totalDeletions)
    }
    val files = changes?.diffs.orEmpty()
    val highlights = rememberHighlights(files)
    var collapsed by remember(scope, files) { mutableStateOf(emptySet<String>()) }
    val allCollapsed = files.isNotEmpty() && collapsed.size == files.size

    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "summary") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                if (scope == DiffScope.Branch || scope == DiffScope.Committed) {
                    val (branch, base) = comparedBranches(diff)
                    BasicText(
                        if (branch == base) stringResource(R.string.diff_no_base, branch) else stringResource(R.string.diff_comparing, branch, base),
                        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        buildAnnotatedString {
                            append(scopeCount(scope, stats.first))
                            if (stats.first > 0) {
                                append("  ")
                                append(diffStat(stats.second, stats.third))
                            }
                        },
                        Modifier.weight(1f),
                        style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
                    )
                    if (files.isNotEmpty()) {
                        FactoryButton(
                            stringResource(if (allCollapsed) R.string.diff_expand_all else R.string.diff_collapse_all),
                            onClick = { collapsed = if (allCollapsed) emptySet() else files.map { it.path }.toSet() },
                            style = ButtonStyle.Text,
                        )
                    }
                }
            }
        }
        if (scope == DiffScope.Uncommitted && stats.first > 0) {
            item(key = "commit") { CommitBox(state, working, commitMessage, onCommit) }
        }
        if (stats.first == 0) {
            item(key = "empty") {
                BasicText(
                    scopeEmpty(scope),
                    Modifier.fillMaxWidth().padding(24.dp),
                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                )
            }
        }
        files.forEach { file ->
            val open = file.path !in collapsed
            stickyHeader(key = "file/${file.path}") {
                FileHeader(file, open) { collapsed = if (open) collapsed + file.path else collapsed - file.path }
            }
            if (!open) return@forEach
            if (file.binary || file.lines.isEmpty()) {
                item(key = "note/${file.path}") {
                    BasicText(
                        stringResource(
                            when {
                                file.binary -> R.string.diff_binary
                                file.status == "renamed" -> R.string.diff_renamed_only
                                else -> R.string.diff_no_content
                            },
                        ),
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                    )
                }
            } else {
                val width = numberWidth(file.lines)
                val code = highlights[file.path]
                items(file.lines.size, key = { "line/${file.path}/$it" }) { index ->
                    DiffRow(file.lines[index], code?.getOrNull(index), width)
                }
            }
            item(key = "gap/${file.path}") { Spacer(Modifier.height(8.dp)) }
        }
    }
}

@Composable
private fun FileHeader(file: FileDiff, open: Boolean, onToggle: () -> Unit) {
    val colors = FactoryTheme.colors
    val chevron by animateFloatAsState(if (open) 0f else -90f, tween(200), label = "file chevron")
    val dir = file.path.substringBeforeLast('/', "")
    val name = file.path.substringAfterLast('/')
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .background(colors.surface)
            .border(1.dp, colors.borderInner)
            .clickable(role = Role.Button, onClick = onToggle)
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painterResource(R.drawable.ic_chevron_down),
            null,
            Modifier.size(12.dp).rotate(chevron),
            colorFilter = ColorFilter.tint(colors.textTertiary),
        )
        BasicText(
            buildAnnotatedString {
                if (dir.isNotEmpty()) withStyle(SpanStyle(color = colors.textTertiary)) { append("$dir/") }
                withStyle(SpanStyle(color = if (file.status == "deleted") colors.errorText else colors.textPrimary)) { append(name) }
                file.oldPath?.let { withStyle(SpanStyle(color = colors.textTertiary)) { append("  ← ${it.substringAfterLast('/')}") } }
            },
            Modifier.weight(1f),
            style = FactoryTheme.type.ui,
            maxLines = 1,
            overflow = TextOverflow.StartEllipsis,
        )
        BasicText(diffStat(file.additions, file.deletions), style = FactoryTheme.type.mono)
    }
}

@Composable
private fun CommitBox(state: ChangesState, working: Boolean, message: TextFieldState, onCommit: (String, () -> Unit) -> Unit) {
    val colors = FactoryTheme.colors
    val canCommit = message.text.isNotBlank() && !state.committing && !working
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FactoryTextField(
                message,
                stringResource(R.string.diff_commit_message),
                Modifier.weight(1f),
                onDone = { if (canCommit) onCommit(message.text.toString()) { message.clearText() } },
            )
            FactoryButton(
                stringResource(R.string.git_action_commit),
                onClick = { onCommit(message.text.toString()) { message.clearText() } },
                style = ButtonStyle.Secondary,
                enabled = canCommit,
            )
        }
        BasicText(stringResource(R.string.diff_commit_hint), Modifier.padding(top = 4.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        state.commitError?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.errorText)) }
    }
}

/** Desktop's split button: the leading action, then a chevron for the rest. */
@Composable
private fun ActionBar(availability: GitAvailability, working: Boolean, onAction: (GitAction) -> Unit, onOpenMenu: () -> Unit) {
    val colors = FactoryTheme.colors
    val primary = availability.primary
    val reason = disabledReason(primary, availability, working)
    val shape = FactoryTheme.shapes.control
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .alpha(if (reason == null) 1f else 0.4f)
                    .background(colors.accentFill, shape)
                    .clickable(enabled = reason == null, role = Role.Button) { onAction(primary) }
                    .padding(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(painterResource(gitActionIcon(primary)), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.onAccent))
                BasicText(gitActionLabel(primary, availability.abbreviation), style = FactoryTheme.type.ui.copy(color = colors.onAccent))
            }
            Spacer(Modifier.width(1.dp))
            val select = stringResource(R.string.git_actions_select)
            Box(
                Modifier
                    .size(width = 44.dp, height = 40.dp)
                    .background(colors.accentFill, shape)
                    .semantics { contentDescription = select }
                    .clickable(role = Role.Button, onClick = onOpenMenu),
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(R.drawable.ic_chevron_down), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.onAccent))
            }
        }
        reason?.let {
            BasicText(it, Modifier.padding(top = 4.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }
    }
}

/** Every git action with desktop's reason beside the ones that cannot run. Drawn over the whole screen. */
@Composable
fun GitActionSheet(visible: Boolean, state: ChangesState, working: Boolean, onAction: (GitAction) -> Unit, onDismiss: () -> Unit) {
    val colors = FactoryTheme.colors
    val availability = availabilityOf(state.diff)
    BottomSheet(visible, onDismiss) {
        Column(Modifier.padding(vertical = 12.dp)) {
            SectionLabel(stringResource(R.string.git_actions_select), Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            availability.menu.forEach { action ->
                val why = disabledReason(action, availability, working)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .alpha(if (why == null) 1f else 0.4f)
                        .clickable(enabled = why == null, role = Role.Button) {
                            onDismiss()
                            onAction(action)
                        }
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(painterResource(gitActionIcon(action)), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
                    Column(Modifier.weight(1f)) {
                        BasicText(gitActionLabel(action, availability.abbreviation), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                        why?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary)) }
                    }
                }
            }
        }
    }
}
