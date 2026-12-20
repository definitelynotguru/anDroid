package dev.parthd.android.chat.files

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.Loadable
import dev.parthd.android.R
import dev.parthd.android.chat.diff.languageForPath
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val FILE_EDITOR_TAG = "file-editor"
internal const val FILE_SEARCH_TAG = "file-search"

private val SearchBoxShape = RoundedCornerShape(6.dp)

internal fun projectFolderName(cwd: String?, fallback: String): String {
    val trimmed = cwd?.trim()?.trimEnd('/', '\\').orEmpty()
    if (trimmed.isEmpty()) return fallback
    val last = trimmed.substringAfterLast('/').substringAfterLast('\\')
    return last.ifEmpty { fallback }
}

/** The Files tab (artboard S): project header, rounded search, tree with git marks, or open file viewer/editor. */
@Composable
fun FilesPane(controller: FilesController, marks: GitMarks, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsStateWithLifecycle()
    val open = state.open
    BackHandler(enabled = !LocalSurfaceFocus.current.covered && open != null && !open.editing, onBack = controller::close)
    Column(modifier.fillMaxSize().background(FactoryTheme.colors.page)) {
        if (open != null) {
            FileViewer(controller, open, state.offline)
        } else {
            Browser(controller, state, marks)
        }
    }
}

@Composable
private fun ColumnScope.Browser(controller: FilesController, state: FilesState, marks: GitMarks) {
    val colors = FactoryTheme.colors
    LaunchedEffect(controller) { snapshotFlow { controller.searchField.text.toString() }.collect(controller::search) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 14.dp, end = 4.dp, top = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painterResource(R.drawable.ic_folder),
            null,
            Modifier.size(15.dp),
            colorFilter = ColorFilter.tint(colors.textSecondary),
        )
        BasicText(
            projectFolderName(state.cwd, stringResource(R.string.panel_files)),
            Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(fontWeight = FontWeight.Medium, color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        VisibilityMenu(state.showHidden, controller::showHidden)
    }
    Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
        FileSearchField(controller)
    }
    Box(Modifier.fillMaxWidth().weight(1f)) {
        if (state.query.isNotBlank()) {
            SearchResults(state.search, onPick = controller::pick, onRetry = controller::retry)
        } else {
            when (val listing = state.listing) {
                is Loadable.Offline -> {
                    val cached = listing.cached
                    if (cached == null) {
                        Message(stringResource(R.string.files_offline_list))
                    } else {
                        TreeContent(cached, state.expanded, state.showHidden, marks, controller)
                    }
                }
                is Loadable.Failed -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Message(stringResource(R.string.files_list_failed))
                    FactoryButton(stringResource(R.string.retry), controller::retry, style = ButtonStyle.Text)
                }
                Loadable.Loading -> Spinner(Modifier.align(Alignment.Center))
                is Loadable.Content -> Column(Modifier.fillMaxSize()) {
                    if (listing.refreshError != null) {
                        Row(
                            Modifier.fillMaxWidth().background(colors.surface).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                stringResource(R.string.files_list_failed),
                                Modifier.weight(1f),
                                style = FactoryTheme.type.caption.copy(color = colors.errorText),
                            )
                            FactoryButton(stringResource(R.string.retry), controller::retry, style = ButtonStyle.Text)
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
                    }
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        TreeContent(listing.data, state.expanded, state.showHidden, marks, controller)
                    }
                }
            }
        }
    }
}

@Composable
private fun TreeContent(
    listing: TreeListing,
    expanded: Set<String>,
    showHidden: Boolean,
    marks: GitMarks,
    controller: FilesController,
) {
    val colors = FactoryTheme.colors
    val tree = listing.tree
    if (tree.files.isEmpty()) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Message(stringResource(R.string.files_empty))
            if (!showHidden) FactoryButton(stringResource(R.string.files_show_hidden), { controller.showHidden(true) }, style = ButtonStyle.Text)
        }
        return
    }
    val rows = remember(tree, expanded) { tree.rows(expanded) }
    LazyColumn(Modifier.fillMaxSize()) {
        if (listing.truncated) {
            // Workspace paths never start with a slash, so this key cannot match a row's.
            item(key = "/truncated") {
                val note = listing.totalFiles?.let { total ->
                    pluralStringResource(R.plurals.files_truncated, total, listing.shownFiles, total)
                } ?: pluralStringResource(R.plurals.files_truncated_unknown_total, listing.shownFiles, listing.shownFiles)
                BasicText(
                    note,
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                )
            }
        }
        items(rows, key = { it.path }) { row ->
            TreeRowView(row, marks, onClick = { if (row.folder) controller.toggle(row.path) else controller.open(row.path) })
        }
    }
}

@Composable
private fun FileSearchField(controller: FilesController) {
    val colors = FactoryTheme.colors
    val placeholder = stringResource(R.string.files_search)
    val clearLabel = stringResource(R.string.files_clear_search)
    BasicTextField(
        state = controller.searchField,
        modifier = Modifier.fillMaxWidth().testTag(FILE_SEARCH_TAG),
        textStyle = FactoryTheme.type.ui.copy(color = colors.textPrimary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
        lineLimits = TextFieldLineLimits.SingleLine,
        cursorBrush = SolidColor(colors.accentFill),
        decorator = { inner ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .background(colors.surface, SearchBoxShape)
                    .border(1.dp, colors.borderInner, SearchBoxShape)
                    .padding(start = 10.dp, end = if (controller.searchField.text.isNotEmpty()) 0.dp else 10.dp),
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
                    if (controller.searchField.text.isEmpty()) {
                        BasicText(placeholder, style = FactoryTheme.type.ui.copy(color = colors.textTertiary))
                    }
                    inner()
                }
                if (controller.searchField.text.isNotEmpty()) {
                    Box(
                        Modifier
                            .size(44.dp)
                            .clickable(role = Role.Button, onClickLabel = clearLabel) { controller.searchField.clearText() }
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
            }
        },
    )
}

/** Desktop's "File visibility options" menu, which holds "Show hidden files". */
@Composable
private fun VisibilityMenu(showHidden: Boolean, onChange: (Boolean) -> Unit) {
    val colors = FactoryTheme.colors
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.files_visibility)
    Box {
        Box(
            Modifier.size(44.dp).clickable(role = Role.Button, onClickLabel = label) { open = true }.semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(R.drawable.ic_settings),
                null,
                Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(if (showHidden) colors.accentText else colors.textSecondary),
            )
        }
        if (open) {
            val shape = FactoryTheme.shapes.surface
            Popup(alignment = Alignment.TopEnd, onDismissRequest = { open = false }, properties = PopupProperties(focusable = true)) {
                Row(
                    Modifier
                        .background(colors.surfaceRaised, shape)
                        .border(1.dp, colors.borderInner, shape)
                        .heightIn(min = 44.dp)
                        .toggleable(showHidden, role = Role.Checkbox) {
                            open = false
                            onChange(it)
                        }
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(14.dp)) {
                        if (showHidden) Image(painterResource(R.drawable.ic_check), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.accentFill))
                    }
                    BasicText(stringResource(R.string.files_show_hidden), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                }
            }
        }
    }
}

/** Desktop's unsaved-edit prompt, shown while [FilesController.requestLeave] holds a way out. [onStay] follows a Cancel. */
@Composable
fun LeaveWithEditSheet(controller: FilesController, onStay: () -> Unit) {
    val colors = FactoryTheme.colors
    val state by controller.state.collectAsStateWithLifecycle()
    val saving = state.open?.saving == true
    val leave = state.leave
    // The prompt keeps its title while it slides away, after the leave it asked about is gone.
    val last = remember { mutableStateOf(leave) }
    SideEffect { if (leave != null) last.value = leave }
    val asked = leave ?: last.value
    val stay = {
        controller.stay()
        onStay()
    }
    BottomSheet(leave != null && !leave.go, onDismiss = { if (!saving) stay() }) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(stringResource(if (asked?.exit == null) R.string.files_close_title else R.string.files_leave_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            BasicText(stringResource(R.string.files_leave_body, state.open?.path.orEmpty()), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
            if (leave?.failed == true) BasicText(stringResource(R.string.files_leave_failed), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FactoryButton(stringResource(R.string.cancel), stay, style = ButtonStyle.Secondary, enabled = !saving)
                FactoryButton(stringResource(R.string.files_discard), controller::discardAndLeave, style = ButtonStyle.Secondary, enabled = !saving)
                FactoryButton(
                    stringResource(if (saving) R.string.files_saving else R.string.save),
                    controller::saveAndLeave,
                    enabled = !saving && state.open?.reloading != true && state.open?.restoring != true && !state.offline,
                )
            }
        }
    }
}

@Composable
private fun TreeRowView(row: TreeRow, marks: GitMarks, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val mark = if (row.folder) null else marks.statusOf(row.path)?.let(FileMark::of)
    val markColor = if (mark == FileMark.Added) colors.successText else colors.warningText
    val chevron by animateFloatAsState(if (row.open) 0f else -90f, tween(200), label = "folder chevron")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 14.dp + 18.dp * row.depth, end = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            if (row.folder) {
                Image(
                    painterResource(R.drawable.ic_chevron_down),
                    null,
                    Modifier.size(12.dp).rotate(chevron),
                    colorFilter = ColorFilter.tint(colors.textTertiary),
                )
            } else {
                Image(
                    painterResource(R.drawable.ic_file),
                    null,
                    Modifier.size(13.dp),
                    colorFilter = ColorFilter.tint(colors.textTertiary),
                )
            }
        }
        BasicText(
            row.name,
            Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(color = if (mark != null) markColor else colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (mark != null) {
            val label = stringResource(mark.label)
            BasicText(mark.letter, Modifier.semantics { contentDescription = label }, style = FactoryTheme.type.mono.copy(color = markColor))
        } else if (row.folder && marks.holdsChanges(row.path)) {
            val label = stringResource(R.string.files_git_holds_changes)
            Box(Modifier.size(6.dp).background(colors.warningText, CircleShape).semantics { contentDescription = label })
        }
    }
}

/**
 * The letters `git status` uses, for the statuses `get_git_diff` names. Another status reads as modified.
 * A deleted file has no letter, since the tree lists only files on disk.
 */
private enum class FileMark(val status: String, val letter: String, val label: Int) {
    Added("added", "A", R.string.files_git_added),
    Modified("modified", "M", R.string.files_git_modified),
    Renamed("renamed", "R", R.string.files_git_renamed);

    companion object {
        fun of(status: String) = entries.firstOrNull { it.status == status } ?: Modified
    }
}

@Composable
private fun SearchResults(search: Loadable<List<String>>, onPick: (String) -> Unit, onRetry: () -> Unit) {
    when (search) {
        is Loadable.Offline -> {
            val cached = search.cached
            if (cached == null) Message(stringResource(R.string.files_offline_list)) else SearchResultsList(cached, onPick)
        }
        is Loadable.Failed -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Message(stringResource(R.string.files_list_failed))
            FactoryButton(stringResource(R.string.retry), onRetry, style = ButtonStyle.Text)
        }
        Loadable.Loading -> Box(Modifier.fillMaxSize()) { Spinner(Modifier.align(Alignment.Center)) }
        is Loadable.Content -> SearchResultsList(search.data, onPick)
    }
}

@Composable
private fun SearchResultsList(results: List<String>, onPick: (String) -> Unit) {
    val colors = FactoryTheme.colors
    if (results.isEmpty()) {
        Message(stringResource(R.string.files_no_results))
    } else {
        LazyColumn(Modifier.fillMaxSize()) {
            items(results, key = { it }) { path ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clickable(role = Role.Button) { onPick(path) }
                        .padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painterResource(if (path.endsWith('/')) R.drawable.ic_folder else R.drawable.ic_file),
                        null,
                        Modifier.size(14.dp),
                        colorFilter = ColorFilter.tint(colors.textTertiary),
                    )
                    BasicText(path, style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.StartEllipsis)
                }
            }
        }
    }
}

@Composable
private fun Message(text: String) {
    BasicText(
        text,
        Modifier.fillMaxWidth().padding(24.dp),
        style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary, textAlign = TextAlign.Center),
    )
}

@Composable
private fun ColumnScope.FileViewer(controller: FilesController, open: OpenFile, offline: Boolean) {
    val colors = FactoryTheme.colors
    val locked = offline || open.saving || open.reloading || open.restoring
    // Outlives the editor, so Cancel and Save come back to the lines in view.
    val lines = rememberSaveable(open.path, saver = LazyListState.Saver) { LazyListState() }
    ViewerBar(controller, open, locked) { controller.edit(lines.firstVisibleItemIndex) }
    (open.saveError ?: open.reloadFound?.let { unshownText(it) })?.let {
        BasicText(it, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), style = FactoryTheme.type.caption.copy(color = colors.errorText))
    }
    if (open.conflict) {
        Column(Modifier.fillMaxWidth().background(colors.surface).padding(horizontal = 12.dp, vertical = 8.dp)) {
            BasicText(stringResource(R.string.files_conflict), style = FactoryTheme.type.ui.copy(color = colors.warningText))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FactoryButton(stringResource(R.string.files_reload), controller::reload, style = ButtonStyle.Secondary, enabled = !locked)
                FactoryButton(stringResource(R.string.files_overwrite), controller::overwrite, style = ButtonStyle.Secondary, enabled = !locked)
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    }
    if (open.editing && offline) {
        BasicText(
            stringResource(R.string.files_offline),
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            style = FactoryTheme.type.caption.copy(color = colors.warningText),
        )
    }
    Box(Modifier.fillMaxWidth().weight(1f)) {
        when (val view = open.view) {
            FileView.Loading -> Spinner(Modifier.align(Alignment.Center))
            is FileView.Text -> if (open.editing) Editor(controller, readOnly = open.saving || open.reloading) else Lines(open.path, view.content, lines)
            else -> unshownText(view)?.let { Message(it) }
        }
    }
}

@Composable
private fun unshownText(view: FileView): String? = when (view) {
    FileView.Binary -> stringResource(R.string.files_binary)
    FileView.TooLarge -> stringResource(R.string.files_too_large)
    FileView.Unreadable -> stringResource(R.string.files_unreadable)
    FileView.Loading, is FileView.Text -> null
}

@Composable
private fun ViewerBar(controller: FilesController, open: OpenFile, locked: Boolean, onEdit: () -> Unit) {
    val colors = FactoryTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.surface)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (open.editing) {
                FactoryButton(
                    stringResource(R.string.cancel),
                    controller::closeEditor,
                    Modifier.padding(start = 8.dp),
                    style = ButtonStyle.Text,
                    enabled = !open.saving && !open.reloading,
                )
            } else {
                Box(
                    Modifier.size(48.dp).clickable(role = Role.Button, onClick = controller::close),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painterResource(R.drawable.ic_chevron_left),
                        stringResource(R.string.files_back),
                        Modifier.size(18.dp),
                        colorFilter = ColorFilter.tint(colors.textSecondary),
                    )
                }
            }
            BasicText(
                open.path,
                Modifier.weight(1f),
                style = FactoryTheme.type.mono.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
            if (open.editing) {
                FactoryButton(stringResource(if (open.saving) R.string.files_saving else R.string.save), controller::save, enabled = !locked && controller.hasUnsavedEdit())
            } else if (open.view is FileView.Text) {
                FactoryButton(stringResource(R.string.files_edit), onEdit, style = ButtonStyle.Secondary)
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    }
}

@Composable
private fun Editor(controller: FilesController, readOnly: Boolean) {
    val colors = FactoryTheme.colors
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    val hanging = rememberHangingIndent()
    var width by remember { mutableIntStateOf(0) }
    // Compose indents a paragraph, not a line, and draws a blank row at each paragraph's edge, so the
    // field takes one indent for every line. It hangs past the deepest line that wraps, so no
    // continuation starts shallower than its own line's code.
    val indent by remember(hanging) {
        derivedStateOf { hanging.deepest(wrappingLeads(controller.editor.text, hanging.columns(width)), width) }
    }
    BasicTextField(
        controller.editor,
        Modifier
            .fillMaxSize()
            .testTag(FILE_EDITOR_TAG)
            .focusRequester(focus)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .onSizeChanged { width = it.width },
        readOnly = readOnly,
        textStyle = FactoryTheme.type.mono.copy(color = colors.textPrimary, textIndent = indent),
        cursorBrush = SolidColor(colors.accentFill),
    )
}

/** The widest a tab can draw, so a line counted with it is never thought shorter than it is. */
private const val TAB_COLUMNS = 8

/** The indents of the lines in [text] wider than [columns]. */
private fun wrappingLeads(text: CharSequence, columns: Int): Set<String> {
    val leads = HashSet<String>()
    var start = 0
    while (start < text.length) {
        var end = start
        var used = 0
        while (end < text.length && text[end] != '\n') {
            used += if (text[end] == '\t') TAB_COLUMNS else 1
            end++
        }
        if (used > columns) leads += leadOf(text, start, end)
        start = end + 1
    }
    return leads
}

private fun leadOf(text: CharSequence, start: Int, end: Int): String {
    var at = start
    while (at < end && (text[at] == ' ' || text[at] == '\t')) at++
    return text.substring(start, at)
}

/**
 * A wrapped code line's later rows start two columns past the line's own indent, so a continuation
 * never reads as a new line at a shallower depth. The hang stops at half of a row [widthPx] wide, so
 * a deeply indented line still has room for its text.
 */
private class HangingIndent(private val measurer: TextMeasurer, private val mono: TextStyle, private val density: Density) {
    private val prefixes = HashMap<String, Float>()
    private val column = measurer.measure("0", mono).size.width

    private fun prefix(lead: String): Float = prefixes.getOrPut(lead) {
        measurer.measure("$lead  0", mono).getHorizontalPosition(lead.length + 2, usePrimaryDirection = true)
    }

    fun of(lead: String, widthPx: Int): TextIndent = TextIndent(restLine = with(density) { minOf(prefix(lead), widthPx / 2f).toSp() })

    /** The hang of whichever of [leads] draws widest, since a tab draws narrower than the columns it counts for. */
    fun deepest(leads: Set<String>, widthPx: Int): TextIndent = of(leads.maxByOrNull(::prefix).orEmpty(), widthPx)

    /** How many columns a row [widthPx] wide holds, or 0 before the width is known. */
    fun columns(widthPx: Int): Int = if (column == 0) 0 else widthPx / column
}

@Composable
private fun rememberHangingIndent(): HangingIndent {
    val measurer = rememberTextMeasurer()
    val mono = FactoryTheme.type.mono
    val density = LocalDensity.current
    return remember(measurer, mono, density) { HangingIndent(measurer, mono, density) }
}

/** The file's lines, numbered, highlighted once the highlighter answers. */
@Composable
private fun Lines(path: String, content: String, state: LazyListState) {
    val colors = FactoryTheme.colors
    val mono = FactoryTheme.type.mono
    val lines = remember(content) { fileLines(content) }
    val highlighted by produceState<List<AnnotatedString>?>(null, content, path, colors) {
        value = withContext(Dispatchers.Default) { highlightedFileLines(content, languageForPath(path), colors) }
    }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val hanging = rememberHangingIndent()
    val numbers = remember(lines.size, mono, density) {
        with(density) { measurer.measure("9".repeat(lines.size.toString().length), mono).size.width.toDp() }
    }
    var width by remember { mutableIntStateOf(0) }
    LazyColumn(Modifier.fillMaxSize().onSizeChanged { width = it.width }, state) {
        items(lines.size) { index ->
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BasicText((index + 1).toString(), Modifier.width(numbers), style = mono.copy(color = colors.textTertiary, textAlign = TextAlign.End))
                BasicText(
                    highlighted?.getOrNull(index) ?: AnnotatedString(lines[index]),
                    Modifier.weight(1f),
                    style = mono.copy(color = colors.textPrimary, textIndent = hanging.of(leadOf(lines[index], 0, lines[index].length), width)),
                )
            }
        }
    }
}
