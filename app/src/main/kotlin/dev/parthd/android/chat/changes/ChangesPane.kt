package dev.parthd.android.chat.changes

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.parthd.android.Loadable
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
import dev.parthd.protocol.GitDiff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val HIGHLIGHT_LINE_LIMIT = 3_000

private const val FILE_PREVIEW_LINES = 20

private val SplitButtonShape = RoundedCornerShape(6.dp)
private val FilterShape = RoundedCornerShape(6.dp)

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

@Composable
internal fun disabledReason(action: GitAction, availability: GitAvailability, working: Boolean): String? {
    if (availability.allows(action) && !(working && action.mutates)) return null
    if (working && action.mutates) return stringResource(R.string.git_disabled_running)
    val request = availability.abbreviation
    if (action.aboutRequest) {
        if (!availability.hasRemote) return stringResource(R.string.git_disabled_no_remote_request, Provider.GitHub.abbreviation)
        if (availability.remote == null) return stringResource(R.string.git_disabled_unsupported_remote, Provider.GitHub.abbreviation)
        when (availability.requestState) {
            RequestState.Unknown -> return stringResource(R.string.git_disabled_lookup_pending, request)
            RequestState.Unavailable -> return stringResource(R.string.git_disabled_lookup_failed, request)
            else -> {}
        }
    }
    if ((action == GitAction.CommitAndPush || action == GitAction.Push) && !availability.hasRemote) {
        return stringResource(R.string.git_disabled_no_remote_push)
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

private fun scopeStats(diff: GitDiff, scope: DiffScope): Triple<Int, Int, Int> = when (scope) {
    DiffScope.Uncommitted -> Triple(diff.unstagedFiles.size, diff.unstagedTotalAdditions, diff.unstagedTotalDeletions)
    DiffScope.Local -> Triple(diff.localFiles.size, diff.localTotalAdditions, diff.localTotalDeletions)
    DiffScope.Committed -> Triple(diff.committedFiles.size, diff.committedTotalAdditions, diff.committedTotalDeletions)
    DiffScope.Branch -> Triple(diff.files.size, diff.totalAdditions, diff.totalDeletions)
}

@Composable
private fun unavailableText(unavailable: DiffContent.Unavailable): String = unavailable.message ?: when (unavailable.reason) {
    "missing_session_cwd" -> stringResource(R.string.diff_unavailable_missing_cwd)
    "not_git_repository" -> stringResource(R.string.diff_unavailable_not_git)
    "git_not_available" -> stringResource(R.string.diff_unavailable_no_git)
    else -> stringResource(R.string.diff_unavailable_unknown)
}

/**
 * The Changes tab: branch row with the accented git action split button,
 * scope and summary bar with overflow and file filter, optional direct commit box, and file diff
 * accordions.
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
    val commitMessage = rememberTextFieldState()
    var showCommitBox by rememberSaveable { mutableStateOf(false) }
    var commitRevealTick by remember { mutableIntStateOf(0) }
    var filterOpen by rememberSaveable { mutableStateOf(false) }
    var filterFocusTick by remember { mutableIntStateOf(0) }
    val filterField = rememberTextFieldState()
    val scope = picked ?: if ((state.diff?.unstagedFiles?.size ?: 0) > 0 || state.diff == null) DiffScope.Uncommitted else DiffScope.Branch
    val diff = state.diff
    val scopeFiles = state.scopes[scope]?.diffs.orEmpty()
    val filterQuery = if (filterOpen) filterField.text.toString().trim() else ""
    val visibleFiles = remember(scopeFiles, filterQuery) {
        if (filterQuery.isEmpty()) scopeFiles else scopeFiles.filter { it.path.contains(filterQuery, ignoreCase = true) }
    }
    var collapsed by remember(scope, scopeFiles) { mutableStateOf(emptySet<String>()) }
    val allCollapsed = visibleFiles.isNotEmpty() && visibleFiles.all { it.path in collapsed }
    val hasUnstaged = (diff?.unstagedFiles?.size ?: 0) > 0
    val commitPinned = commitMessage.text.isNotEmpty() || state.committing || state.commitError != null
    val commitVisible = scope == DiffScope.Uncommitted && hasUnstaged && (showCommitBox || commitPinned)

    Column(modifier.fillMaxSize().background(colors.page)) {
        if (diff != null) {
            BranchActionBar(
                branch = shortBranch(diff.branch),
                availability = availabilityOf(diff),
                working = working,
                onAction = onAction,
                onOpenMenu = onOpenMenu,
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
            ScopeSummaryBar(
                state = state,
                diff = diff,
                scope = scope,
                onSelect = { picked = it },
                onRefresh = onRefresh,
                hasFiles = visibleFiles.isNotEmpty(),
                allCollapsed = allCollapsed,
                onToggleCollapseAll = {
                    val paths = visibleFiles.map { it.path }.toSet()
                    collapsed = if (allCollapsed) collapsed - paths else collapsed + paths
                },
                canToggleCommit = scope == DiffScope.Uncommitted && hasUnstaged && !commitPinned,
                commitShown = showCommitBox,
                onToggleCommit = {
                    val next = !showCommitBox
                    showCommitBox = next
                    if (next) commitRevealTick++
                },
                filterActive = filterOpen || filterField.text.isNotEmpty(),
                onToggleFilter = {
                    if (filterOpen) {
                        filterField.clearText()
                        filterOpen = false
                    } else {
                        filterOpen = true
                        filterFocusTick++
                    }
                },
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
            if (filterOpen) {
                FileFilterBar(
                    field = filterField,
                    focusTick = filterFocusTick,
                    onClose = {
                        filterField.clearText()
                        filterOpen = false
                    },
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
            }
        }
        val refreshError = state.error
        if (diff != null && refreshError != null) {
            Row(
                Modifier.fillMaxWidth().background(colors.surface).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(refreshError, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                FactoryButton(stringResource(R.string.retry), onRefresh, style = ButtonStyle.Text)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
        }
        val renderContent: @Composable (DiffContent) -> Unit = { content ->
            when (content) {
                is DiffContent.Unavailable -> Notice(stringResource(R.string.diff_unavailable), unavailableText(content), onRetry = onRefresh)
                is DiffContent.Available -> ScopeBody(
                    state = state,
                    diff = content.diff,
                    scope = scope,
                    visibleFiles = visibleFiles,
                    working = working,
                    commitVisible = commitVisible,
                    commitRevealTick = commitRevealTick,
                    commitMessage = commitMessage,
                    filterQuery = filterQuery,
                    collapsed = collapsed,
                    onToggleFile = { path -> collapsed = if (path in collapsed) collapsed - path else collapsed + path },
                    onCommit = { message, done ->
                        onCommit(message) {
                            done()
                            showCommitBox = false
                        }
                    },
                )
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (val body = state.body) {
                Loadable.Loading -> Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    BasicText(stringResource(R.string.diff_loading), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                }
                is Loadable.Offline -> body.cached?.let { renderContent(it) }
                    ?: Notice(stringResource(R.string.diff_unavailable), stringResource(R.string.diff_unavailable_unknown), onRetry = onRefresh)
                is Loadable.Failed -> Notice(stringResource(R.string.diff_unavailable), body.message ?: stringResource(R.string.diff_unavailable_unknown), onRetry = onRefresh)
                is Loadable.Content -> renderContent(body.data)
            }
        }
    }
}

@Composable
private fun BranchActionBar(
    branch: String,
    availability: GitAvailability,
    working: Boolean,
    onAction: (GitAction) -> Unit,
    onOpenMenu: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val primary = availability.primary
    val reason = disabledReason(primary, availability, working)
    val select = stringResource(R.string.git_actions_select)
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        BranchActionLayout(
            branch = {
                Row(
                    Modifier.heightIn(min = 44.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painterResource(R.drawable.ic_git_branch),
                        null,
                        Modifier.size(14.dp),
                        colorFilter = ColorFilter.tint(colors.textSecondary),
                    )
                    BasicText(
                        branch.ifEmpty { "HEAD" },
                        Modifier.weight(1f, fill = false),
                        style = FactoryTheme.type.mono.copy(color = colors.textPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            action = {
                Row(
                    Modifier
                        .heightIn(min = 44.dp)
                        .clip(SplitButtonShape)
                        .background(colors.accentFill),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier
                            .weight(1f, fill = false)
                            .heightIn(min = 44.dp)
                            .alpha(if (reason == null) 1f else 0.4f)
                            .clickable(enabled = reason == null, role = Role.Button) { onAction(primary) }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painterResource(gitActionIcon(primary)),
                            null,
                            Modifier.size(14.dp),
                            colorFilter = ColorFilter.tint(colors.onAccent),
                        )
                        BasicText(
                            gitActionLabel(primary, availability.abbreviation),
                            style = FactoryTheme.type.ui.copy(fontWeight = FontWeight.Medium, color = colors.onAccent),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(Modifier.width(1.dp).height(20.dp).background(colors.onAccent.copy(alpha = 0.22f)))
                    Box(
                        Modifier
                            .size(44.dp)
                            .semantics { contentDescription = select }
                            .clickable(role = Role.Button, onClick = onOpenMenu),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painterResource(R.drawable.ic_chevron_down),
                            null,
                            Modifier.size(14.dp),
                            colorFilter = ColorFilter.tint(colors.onAccent),
                        )
                    }
                }
            },
        )
        reason?.let {
            BasicText(
                it,
                Modifier.padding(top = 4.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BranchActionLayout(
    branch: @Composable () -> Unit,
    action: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { branch() }
            Box { action() }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val gapPx = 10.dp.roundToPx()
        val rowGapPx = 6.dp.roundToPx()
        val minBranchPx = 72.dp.roundToPx()
        val actionIntrinsic = measurables[1].maxIntrinsicWidth(constraints.maxHeight)
        val branchNeed = minOf(measurables[0].maxIntrinsicWidth(constraints.maxHeight), minBranchPx)
        val width = constraints.maxWidth
        if (actionIntrinsic + gapPx + branchNeed <= width) {
            val maxActionWidth = (width - gapPx - branchNeed).coerceAtLeast(0)
            val actionPlaceable = measurables[1].measure(
                constraints.copy(minWidth = 0, maxWidth = maxActionWidth),
            )
            val maxBranchWidth = (width - actionPlaceable.width - gapPx).coerceAtLeast(0)
            val branchPlaceable = measurables[0].measure(
                constraints.copy(minWidth = 0, maxWidth = maxBranchWidth),
            )
            val height = maxOf(branchPlaceable.height, actionPlaceable.height)
            layout(width, height) {
                branchPlaceable.placeRelative(0, (height - branchPlaceable.height) / 2)
                actionPlaceable.placeRelative(width - actionPlaceable.width, (height - actionPlaceable.height) / 2)
            }
        } else {
            val branchPlaceable = measurables[0].measure(
                constraints.copy(minWidth = 0, maxWidth = width),
            )
            val actionPlaceable = measurables[1].measure(
                constraints.copy(minWidth = 0, maxWidth = width),
            )
            val height = branchPlaceable.height + rowGapPx + actionPlaceable.height
            layout(width, height) {
                branchPlaceable.placeRelative(0, 0)
                actionPlaceable.placeRelative(0, branchPlaceable.height + rowGapPx)
            }
        }
    }
}

@Composable
private fun ScopeSummaryBar(
    state: ChangesState,
    diff: GitDiff,
    scope: DiffScope,
    onSelect: (DiffScope) -> Unit,
    onRefresh: () -> Unit,
    hasFiles: Boolean,
    allCollapsed: Boolean,
    onToggleCollapseAll: () -> Unit,
    canToggleCommit: Boolean,
    commitShown: Boolean,
    onToggleCommit: () -> Unit,
    filterActive: Boolean,
    onToggleFilter: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val stats = scopeStats(diff, scope)
    var scopeMenuOpen by remember { mutableStateOf(false) }
    var moreMenuOpen by remember { mutableStateOf(false) }
    val selectScopeLabel = stringResource(R.string.diff_scope_select)
    val moreLabel = stringResource(R.string.diff_more_actions)
    val filterLabel = stringResource(R.string.diff_filter_files)

    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier
                    .heightIn(min = 44.dp)
                    .clickable(role = Role.DropdownList, onClickLabel = selectScopeLabel) { scopeMenuOpen = true }
                    .padding(end = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    scopeCount(scope, stats.first),
                    Modifier.weight(1f, fill = false),
                    style = FactoryTheme.type.ui.copy(fontWeight = FontWeight.Medium, color = colors.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Image(
                    painterResource(R.drawable.ic_chevron_down),
                    null,
                    Modifier.size(12.dp),
                    colorFilter = ColorFilter.tint(colors.textTertiary),
                )
                if (stats.first > 0 && (stats.second > 0 || stats.third > 0)) {
                    BasicText(
                        diffStat(stats.second, stats.third),
                        style = FactoryTheme.type.mono,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            if (scopeMenuOpen) {
                val shape = FactoryTheme.shapes.surface
                Popup(alignment = Alignment.TopStart, onDismissRequest = { scopeMenuOpen = false }, properties = PopupProperties(focusable = true)) {
                    Column(
                        Modifier
                            .widthIn(min = 188.dp)
                            .background(colors.surfaceRaised, shape)
                            .border(1.dp, colors.borderInner, shape)
                            .padding(vertical = 4.dp),
                    ) {
                        DiffScope.entries.forEach { entry ->
                            val count = scopeStats(diff, entry).first
                            val active = entry == scope
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 44.dp)
                                    .background(if (active) colors.selected else colors.surfaceRaised)
                                    .clickable(role = Role.Button) {
                                        scopeMenuOpen = false
                                        onSelect(entry)
                                    }
                                    .padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                                    if (active) {
                                        Image(
                                            painterResource(R.drawable.ic_check),
                                            null,
                                            Modifier.size(14.dp),
                                            colorFilter = ColorFilter.tint(colors.accentFill),
                                        )
                                    }
                                }
                                BasicText(
                                    scopeLabel(entry),
                                    Modifier.weight(1f),
                                    style = FactoryTheme.type.ui.copy(color = if (active) colors.textPrimary else colors.textSecondary),
                                )
                                BasicText(
                                    count.toString(),
                                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                                )
                            }
                        }
                    }
                }
            }
        }

        Box {
            Box(
                Modifier
                    .size(44.dp)
                    .clickable(role = Role.Button, onClickLabel = moreLabel) { moreMenuOpen = true }
                    .semantics { contentDescription = moreLabel },
                contentAlignment = Alignment.Center,
            ) {
                if (state.loading) {
                    Spinner()
                } else {
                    Image(
                        painterResource(R.drawable.ic_ellipsis),
                        null,
                        Modifier.size(16.dp),
                        colorFilter = ColorFilter.tint(colors.textSecondary),
                    )
                }
            }
            if (moreMenuOpen) {
                val shape = FactoryTheme.shapes.surface
                Popup(alignment = Alignment.TopEnd, onDismissRequest = { moreMenuOpen = false }, properties = PopupProperties(focusable = true)) {
                    Column(
                        Modifier
                            .widthIn(min = 196.dp)
                            .background(colors.surfaceRaised, shape)
                            .border(1.dp, colors.borderInner, shape)
                            .padding(vertical = 4.dp),
                    ) {
                        if (canToggleCommit) {
                            OverflowMenuItem(
                                icon = R.drawable.ic_git_commit_horizontal,
                                label = stringResource(if (commitShown) R.string.diff_hide_commit else R.string.diff_show_commit),
                            ) {
                                moreMenuOpen = false
                                onToggleCommit()
                            }
                        }
                        OverflowMenuItem(
                            icon = R.drawable.ic_refresh_cw,
                            label = stringResource(R.string.diff_refresh),
                        ) {
                            moreMenuOpen = false
                            onRefresh()
                        }
                        if (hasFiles) {
                            OverflowMenuItem(
                                icon = if (allCollapsed) R.drawable.ic_chevron_down else R.drawable.ic_chevron_up,
                                label = stringResource(if (allCollapsed) R.string.diff_expand_all else R.string.diff_collapse_all),
                            ) {
                                moreMenuOpen = false
                                onToggleCollapseAll()
                            }
                        }
                    }
                }
            }
        }

        Box(
            Modifier
                .size(44.dp)
                .clickable(role = Role.Button, onClickLabel = filterLabel, onClick = onToggleFilter)
                .semantics { contentDescription = filterLabel },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(R.drawable.ic_search),
                null,
                Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(if (filterActive) colors.accentText else colors.textSecondary),
            )
        }
    }
}

@Composable
private fun OverflowMenuItem(@DrawableRes icon: Int, label: String, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        BasicText(label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
    }
}

@Composable
private fun FileFilterBar(field: TextFieldState, focusTick: Int, onClose: () -> Unit) {
    val colors = FactoryTheme.colors
    val placeholder = stringResource(R.string.diff_filter_files)
    val clearLabel = stringResource(R.string.diff_clear_filter)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(focusTick) {
        if (focusTick > 0) focusRequester.requestFocus()
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        BasicTextField(
            state = field,
            modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            textStyle = FactoryTheme.type.ui.copy(color = colors.textPrimary),
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = SolidColor(colors.accentFill),
            decorator = { inner ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .background(colors.surface, FilterShape)
                        .border(1.dp, colors.borderInner, FilterShape)
                        .padding(start = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painterResource(R.drawable.ic_search),
                        null,
                        Modifier.size(14.dp),
                        colorFilter = ColorFilter.tint(colors.textTertiary),
                    )
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (field.text.isEmpty()) {
                            BasicText(placeholder, style = FactoryTheme.type.ui.copy(color = colors.textTertiary))
                        }
                        inner()
                    }
                    Box(
                        Modifier
                            .size(44.dp)
                            .clickable(role = Role.Button, onClickLabel = clearLabel, onClick = onClose)
                            .semantics { contentDescription = clearLabel },
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painterResource(R.drawable.ic_x),
                            null,
                            Modifier.size(14.dp),
                            colorFilter = ColorFilter.tint(colors.textTertiary),
                        )
                    }
                }
            },
        )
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
private fun ScopeBody(
    state: ChangesState,
    diff: GitDiff,
    scope: DiffScope,
    visibleFiles: List<FileDiff>,
    working: Boolean,
    commitVisible: Boolean,
    commitRevealTick: Int,
    commitMessage: TextFieldState,
    filterQuery: String,
    collapsed: Set<String>,
    onToggleFile: (String) -> Unit,
    onCommit: (String, () -> Unit) -> Unit,
) {
    val colors = FactoryTheme.colors
    val changes = state.scopes[scope]
    val stats = scopeStats(diff, scope)
    val allFiles = changes?.diffs.orEmpty()
    val query = filterQuery
    val files = visibleFiles
    val highlights = rememberHighlights(allFiles)
    var expandedTail by remember(scope, allFiles) { mutableStateOf(emptySet<String>()) }
    val listState = rememberLazyListState()
    LaunchedEffect(commitRevealTick) {
        if (commitRevealTick > 0) listState.scrollToItem(0)
    }

    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        if (scope == DiffScope.Branch || scope == DiffScope.Committed) {
            item(key = "branch-compare") {
                val (branch, base) = comparedBranches(diff)
                BasicText(
                    if (branch == base) stringResource(R.string.diff_no_base, branch) else stringResource(R.string.diff_comparing, branch, base),
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (commitVisible) {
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
        } else if (changes != null && files.isEmpty() && query.isNotEmpty()) {
            item(key = "no-filter-match") {
                BasicText(
                    stringResource(R.string.diff_no_matching_files),
                    Modifier.fillMaxWidth().padding(24.dp),
                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                )
            }
        }
        files.forEach { file ->
            val open = file.path !in collapsed
            stickyHeader(key = "file/${file.path}") {
                FileHeader(file, open) { onToggleFile(file.path) }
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
                val truncated = file.lines.size > FILE_PREVIEW_LINES && file.path !in expandedTail
                val visibleCount = if (truncated) FILE_PREVIEW_LINES else file.lines.size
                items(visibleCount, key = { "line/${file.path}/$it" }) { index ->
                    DiffRow(file.lines[index], code?.getOrNull(index), width)
                }
                if (truncated) {
                    val hiddenCount = file.lines.size - visibleCount
                    item(key = "more/${file.path}") {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 36.dp)
                                .background(colors.surface)
                                .clickable(role = Role.Button) { expandedTail = expandedTail + file.path }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                pluralStringResource(R.plurals.diff_show_more_lines, hiddenCount, hiddenCount),
                                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            )
                        }
                    }
                }
            }
            item(key = "gap/${file.path}") {
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
            }
        }
    }
}

@Composable
private fun FileHeader(file: FileDiff, open: Boolean, onToggle: () -> Unit) {
    val colors = FactoryTheme.colors
    val chevron by animateFloatAsState(if (open) 0f else -90f, tween(200), label = "file chevron")
    val dir = file.path.substringBeforeLast('/', "")
    val name = file.path.substringAfterLast('/')
    Column(Modifier.fillMaxWidth().background(colors.surface)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(horizontal = 12.dp),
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
                    withStyle(SpanStyle(color = if (file.status == "deleted") colors.errorText else colors.textPrimary, fontWeight = FontWeight.Medium)) { append(name) }
                    file.oldPath?.let { withStyle(SpanStyle(color = colors.textTertiary)) { append("  ← ${it.substringAfterLast('/')}") } }
                },
                Modifier.weight(1f),
                style = FactoryTheme.type.ui,
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
            if (file.binary) {
                BasicText(
                    stringResource(R.string.diff_binary_stat),
                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                    maxLines = 1,
                    softWrap = false,
                )
            } else {
                BasicText(diffStat(file.additions, file.deletions), style = FactoryTheme.type.mono, maxLines = 1, softWrap = false)
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    }
}

@Composable
private fun CommitBox(state: ChangesState, working: Boolean, message: TextFieldState, onCommit: (String, () -> Unit) -> Unit) {
    val colors = FactoryTheme.colors
    val canCommit = message.text.isNotBlank() && !state.committing && !working
    Column(Modifier.fillMaxWidth().background(colors.surface).padding(horizontal = 12.dp, vertical = 8.dp)) {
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
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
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
