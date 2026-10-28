package dev.parthd.android.chat.files

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.R
import dev.parthd.android.chat.diff.languageForPath
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val FILE_EDITOR_TAG = "file-editor"
internal const val FILE_SEARCH_TAG = "file-search"

/** The Files tab: the tree and search, or the open file. */
@Composable
fun FilesPane(controller: FilesController, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsStateWithLifecycle()
    val open = state.open
    BackHandler(enabled = open != null && !open.editing, onBack = controller::close)
    Column(modifier.fillMaxSize()) {
        if (open != null) {
            FileViewer(controller, open, state.offline)
        } else {
            Browser(controller, state)
        }
    }
}

@Composable
private fun ColumnScope.Browser(controller: FilesController, state: FilesState) {
    val colors = FactoryTheme.colors
    LaunchedEffect(controller) { snapshotFlow { controller.searchField.text.toString() }.collect(controller::search) }
    FactoryTextField(
        controller.searchField,
        stringResource(R.string.files_search),
        Modifier.padding(horizontal = 12.dp, vertical = 8.dp).testTag(FILE_SEARCH_TAG),
    )
    val tree = state.tree
    Box(Modifier.fillMaxWidth().weight(1f)) {
        when {
            state.query.isNotBlank() -> SearchResults(state, onPick = controller::pick)
            state.listFailed -> Message(stringResource(R.string.files_list_failed))
            tree == null -> Spinner(Modifier.align(Alignment.Center))
            tree.files.isEmpty() -> Message(stringResource(R.string.files_empty))
            else -> {
                val rows = remember(tree, state.expanded) { tree.rows(state.expanded) }
                LazyColumn(Modifier.fillMaxSize()) {
                    if (state.truncated) {
                        // Workspace paths never start with a slash, so this key cannot match a row's.
                        item(key = "/truncated") {
                            BasicText(
                                pluralStringResource(R.plurals.files_truncated, state.totalFiles, state.shownFiles, state.totalFiles),
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            )
                        }
                    }
                    items(rows, key = { it.path }) { row ->
                        TreeRowView(row, onClick = { if (row.folder) controller.toggle(row.path) else controller.open(row.path) })
                    }
                }
            }
        }
    }
}

@Composable
private fun TreeRowView(row: TreeRow, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val chevron by animateFloatAsState(if (row.open) 0f else -90f, tween(200), label = "folder chevron")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 12.dp + 16.dp * row.depth, end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.folder) {
            Image(painterResource(R.drawable.ic_chevron_down), null, Modifier.size(12.dp).rotate(chevron), colorFilter = ColorFilter.tint(colors.textTertiary))
        } else {
            Spacer(Modifier.width(12.dp))
        }
        Image(
            painterResource(if (row.folder) R.drawable.ic_folder else R.drawable.ic_file),
            null,
            Modifier.size(14.dp),
            colorFilter = ColorFilter.tint(colors.textSecondary),
        )
        BasicText(row.name, style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SearchResults(state: FilesState, onPick: (String) -> Unit) {
    val colors = FactoryTheme.colors
    val results = state.results
    when {
        state.searchFailed -> Message(stringResource(R.string.files_list_failed))
        results == null -> Box(Modifier.fillMaxSize()) { Spinner(Modifier.align(Alignment.Center)) }
        results.isEmpty() -> Message(stringResource(R.string.files_no_results))
        else -> LazyColumn(Modifier.fillMaxSize()) {
            items(results, key = { it }) { path ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clickable(role = Role.Button) { onPick(path) }
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painterResource(if (path.endsWith('/')) R.drawable.ic_folder else R.drawable.ic_file),
                        null,
                        Modifier.size(14.dp),
                        colorFilter = ColorFilter.tint(colors.textSecondary),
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
    val locked = offline || open.saving || open.reloading
    ViewerBar(controller, open, locked)
    (open.saveError ?: open.reloadFound?.let { unshownText(it) })?.let {
        BasicText(it, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), style = FactoryTheme.type.caption.copy(color = colors.errorText))
    }
    if (open.conflict) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            BasicText(stringResource(R.string.files_conflict), style = FactoryTheme.type.ui.copy(color = colors.warningText))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FactoryButton(stringResource(R.string.files_reload), controller::reload, style = ButtonStyle.Secondary, enabled = !locked)
                FactoryButton(stringResource(R.string.files_overwrite), controller::overwrite, style = ButtonStyle.Secondary, enabled = !locked)
            }
        }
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
            is FileView.Text -> if (open.editing) Editor(controller, readOnly = open.saving || open.reloading) else Lines(open.path, view.content)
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
private fun ViewerBar(controller: FilesController, open: OpenFile, locked: Boolean) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(end = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (open.editing) {
            FactoryButton(
                stringResource(R.string.cancel),
                controller::cancelEdit,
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
                    Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(colors.textSecondary),
                )
            }
        }
        BasicText(
            open.path,
            Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.StartEllipsis,
        )
        if (open.editing) {
            FactoryButton(stringResource(if (open.saving) R.string.files_saving else R.string.save), controller::save, enabled = !locked)
        } else if (open.view is FileView.Text) {
            FactoryButton(stringResource(R.string.files_edit), controller::edit, style = ButtonStyle.Secondary)
        }
    }
}

@Composable
private fun Editor(controller: FilesController, readOnly: Boolean) {
    val colors = FactoryTheme.colors
    BasicTextField(
        controller.editor,
        Modifier.fillMaxSize().testTag(FILE_EDITOR_TAG).padding(horizontal = 12.dp, vertical = 8.dp),
        readOnly = readOnly,
        textStyle = FactoryTheme.type.mono.copy(color = colors.textPrimary),
        cursorBrush = SolidColor(colors.accentFill),
    )
}

/** The file's lines, numbered, highlighted once the highlighter answers. */
@Composable
private fun Lines(path: String, content: String) {
    val colors = FactoryTheme.colors
    val mono = FactoryTheme.type.mono
    val lines = remember(content) { fileLines(content) }
    val highlighted by produceState<List<AnnotatedString>?>(null, content, path, colors) {
        value = withContext(Dispatchers.Default) { highlightedFileLines(content, languageForPath(path), colors) }
    }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val numbers = remember(lines.size, mono, density) {
        with(density) { measurer.measure("9".repeat(lines.size.toString().length), mono).size.width.toDp() }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(lines.size) { index ->
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BasicText((index + 1).toString(), Modifier.width(numbers), style = mono.copy(color = colors.textTertiary, textAlign = TextAlign.End))
                BasicText(highlighted?.getOrNull(index) ?: AnnotatedString(lines[index]), Modifier.weight(1f), style = mono.copy(color = colors.textPrimary))
            }
        }
    }
}
