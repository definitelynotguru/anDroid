package dev.parthd.android.chat

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.parthd.android.PanelPlacement
import dev.parthd.android.R
import dev.parthd.android.WindowClass
import dev.parthd.android.chat.diff.diffStat
import dev.parthd.android.chat.files.FilesController
import dev.parthd.android.chat.files.SavedOpenFile
import dev.parthd.android.chat.terminal.TerminalController
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.GitDiff
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json

/** A tab of the session panel, in the order the Open panel sheet lists them. */
internal enum class PanelTab(@StringRes val label: Int, @StringRes val description: Int, @DrawableRes val icon: Int) {
    Changes(R.string.panel_changes, R.string.panel_changes_description, R.drawable.ic_file_diff),
    Files(R.string.panel_files, R.string.panel_files_description, R.drawable.ic_file),
    Terminal(R.string.panel_terminal, R.string.panel_terminal_description, R.drawable.ic_terminal),
}

/**
 * A session panel's open [tabs] and the one [shown], null while the panel is closed. Closing keeps the tabs, so the next
 * opening finds them. The chat holds one above its layout, so every window class draws the same panel.
 */
@Stable
internal class PanelState(
    tabs: List<PanelTab> = emptyList(),
    shown: PanelTab? = null,
    lastShown: PanelTab? = shown,
) {
    var tabs by mutableStateOf(tabs)
        private set
    var shown by mutableStateOf(shown)
        private set
    private var lastShown: PanelTab? = lastShown ?: shown

    /** Shows [tab], adding its tab first when the panel has none. */
    fun open(tab: PanelTab) {
        if (tab !in tabs) tabs = tabs + tab
        shown = tab
        lastShown = tab
    }

    /** Reopens the last shown tab when the panel already has tabs, returning false when it has none. */
    fun reopen(): Boolean {
        val target = lastShown ?: tabs.lastOrNull() ?: return false
        open(target)
        return true
    }

    fun close() {
        shown = null
    }

    companion object {
        private fun tabOrNull(name: String): PanelTab? = PanelTab.entries.firstOrNull { it.name == name }

        /** The tab shown, the last tab shown, then the open tabs. */
        val Saver = Saver<PanelState, ArrayList<String>>(
            save = { panel ->
                ArrayList(listOf(panel.shown?.name.orEmpty(), panel.lastShown?.name.orEmpty()) + panel.tabs.map { it.name })
            },
            restore = { saved ->
                val shown = saved.getOrNull(0)?.let(::tabOrNull)
                val last = saved.getOrNull(1)?.let(::tabOrNull)
                PanelState(saved.drop(2).mapNotNull(::tabOrNull), shown, last)
            },
        )
    }
}

internal const val PANEL_DRAFTS_DIR = "panel-drafts"

/** Saves the open file edit and selected remote shell across process death. */
internal class SessionPanelSaved(
    private var pendingFile: SavedOpenFile? = null,
    private var pendingTerminal: String? = null,
) {
    private var files: FilesController? = null
    private var terminals: TerminalController? = null

    fun attach(files: FilesController, terminals: TerminalController) {
        this.files = files
        this.terminals = terminals
        pendingFile?.let {
            files.restore(it)
            pendingFile = null
        }
        pendingTerminal?.let {
            terminals.restoreSelection(it)
            pendingTerminal = null
        }
    }

    companion object {
        private const val MAX_INLINE_CHARS = 128_000
        internal const val STALE_SPILL_MS = 24L * 60 * 60 * 1000

        fun deleteSpill(dir: File, sessionId: String) {
            spillFile(dir, sessionId).delete()
        }

        fun clearStaleSpills(dir: File, nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = STALE_SPILL_MS) {
            val cutoff = nowMs - maxAgeMs
            dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        }

        fun saver(spillDir: File? = null, sessionId: String = "") = Saver<SessionPanelSaved, ArrayList<String>>(
            save = { state ->
                val terminal = state.terminals?.savedSelection() ?: state.pendingTerminal
                val file = state.files?.snapshot() ?: state.pendingFile
                ArrayList<String>().apply {
                    add(terminal.orEmpty())
                    if (file == null) {
                        if (spillDir != null && sessionId.isNotEmpty()) deleteSpill(spillDir, sessionId)
                        add("0")
                    } else if (needsSpill(file)) {
                        val spilled = if (spillDir != null && sessionId.isNotEmpty()) writeSpill(spillDir, sessionId, file) else null
                        if (spilled != null) {
                            add("2")
                            add(spilled.name)
                        } else {
                            if (spillDir != null && sessionId.isNotEmpty()) deleteSpill(spillDir, sessionId)
                            appendInline(file.copy(editing = false, originalContent = null, fingerprint = null, draft = null))
                        }
                    } else {
                        if (spillDir != null && sessionId.isNotEmpty()) deleteSpill(spillDir, sessionId)
                        appendInline(file)
                    }
                }
            },
            restore = { saved ->
                val terminal = saved.getOrNull(0)?.takeIf { it.isNotEmpty() }
                val file = when (saved.getOrNull(1)) {
                    "1" -> if (saved.size >= 10) {
                        SavedOpenFile(
                            path = saved[2],
                            editing = saved[3] == "1",
                            originalContent = saved[5].takeIf { saved[4] == "1" },
                            fingerprint = saved[7].takeIf { saved[6] == "1" },
                            draft = saved[9].takeIf { saved[8] == "1" },
                        )
                    } else {
                        null
                    }
                    "2" -> if (spillDir != null) saved.getOrNull(2)?.let { readAndDeleteSpill(spillDir, it) } else null
                    else -> null
                }
                SessionPanelSaved(file, terminal)
            },
        )

        private fun needsSpill(file: SavedOpenFile): Boolean =
            (file.originalContent?.length ?: 0) + (file.draft?.length ?: 0) > MAX_INLINE_CHARS

        private fun ArrayList<String>.appendInline(file: SavedOpenFile) {
            add("1")
            add(file.path)
            add(if (file.editing) "1" else "0")
            add(if (file.originalContent != null) "1" else "0")
            add(file.originalContent.orEmpty())
            add(if (file.fingerprint != null) "1" else "0")
            add(file.fingerprint.orEmpty())
            add(if (file.draft != null) "1" else "0")
            add(file.draft.orEmpty())
        }

        private fun spillFile(dir: File, sessionId: String): File {
            val digest = MessageDigest.getInstance("SHA-256").digest(sessionId.toByteArray())
            val hex = digest.joinToString("") { "%02x".format(it) }
            return File(dir, "$hex.json")
        }

        private fun writeSpill(dir: File, sessionId: String, file: SavedOpenFile): File? = runCatching {
            dir.mkdirs()
            val target = spillFile(dir, sessionId)
            target.writeText(Json.encodeToString(SavedOpenFile.serializer(), file))
            target
        }.getOrNull()

        private fun readAndDeleteSpill(dir: File, name: String): SavedOpenFile? {
            val file = File(dir, File(name).name)
            return try {
                if (!file.isFile) null else Json.decodeFromString(SavedOpenFile.serializer(), file.readText())
            } catch (_: Throwable) {
                null
            } finally {
                file.delete()
            }
        }
    }
}

internal const val PANEL_TAG = "session panel"
internal const val PANEL_TABS_TAG = "session panel tabs"

/** The chat keeps at least this much beside a panel on Large. */
private val ChatMinWidth = 480.dp
private val PanelWidth = 460.dp

/** Measures to [width] of the incoming max width, so the panel and the chat beside it split the room without a subcomposition. */
internal fun Modifier.widthOf(width: (available: Dp) -> Dp) = layout { measurable, constraints ->
    val px = width(constraints.maxWidth.toDp()).roundToPx().coerceIn(0, constraints.maxWidth)
    val placeable = measurable.measure(constraints.copy(minWidth = px, maxWidth = px))
    layout(px, placeable.height) { placeable.place(0, 0) }
}

/** The panel's width in a chat [available] wide, its border left out. */
internal fun panelWidth(window: WindowClass, available: Dp): Dp = when (window.panel) {
    PanelPlacement.Page -> available
    PanelPlacement.Overlay -> minOf(PanelWidth, available * 0.85f)
    PanelPlacement.Beside -> if (window == WindowClass.Large) minOf(PanelWidth, available - ChatMinWidth - 1.dp) else PanelWidth
}

/**
 * The open panel: its tabs, a plus for the Open panel sheet, and [content] for the tab shown. A page gets a back arrow at the
 * start of its header; an overlay or a column beside the chat gets a close button at the end.
 */
@Composable
internal fun SessionPanel(
    panel: PanelState,
    /** Keyed by tab, so each pane finds its scroll again when its pill is picked after another or the panel opens again. */
    panes: SaveableStateHolder,
    placement: PanelPlacement,
    modifier: Modifier = Modifier,
    content: @Composable (PanelTab) -> Unit,
) {
    val shown = panel.shown ?: return
    val colors = FactoryTheme.colors
    var adding by rememberSaveable { mutableStateOf(false) }
    val insets = if (placement == PanelPlacement.Page) WindowInsets.safeDrawing else WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Vertical)
    // An empty pointerInput makes blank panel space a hit target, so a tap there never reaches the scrim under an overlay.
    Box(modifier.background(colors.page).pointerInput(Unit) {}.testTag(PANEL_TAG)) {
        Column(Modifier.windowInsetsPadding(insets)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (placement == PanelPlacement.Page) PanelButton(R.drawable.ic_chevron_left, stringResource(R.string.panel_close), panel::close)
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp).testTag(PANEL_TABS_TAG),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    panel.tabs.forEach { tab -> PanelPill(tab, tab == shown) { panel.open(tab) } }
                }
                PanelButton(R.drawable.ic_plus, stringResource(R.string.panel_add), onClick = { adding = true })
                if (placement != PanelPlacement.Page) PanelButton(R.drawable.ic_panel_left, stringResource(R.string.panel_close), panel::close, mirrored = true)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
            Box(Modifier.fillMaxWidth().weight(1f)) { panes.SaveableStateProvider(shown.name) { content(shown) } }
        }
        NewPanelSheet(
            visible = adding,
            panel = panel,
            onPick = {
                adding = false
                panel.open(it)
            },
            onDismiss = { adding = false },
        )
    }
}

/** A 30dp pill inside a 48dp touch target, the one shown on the selected fill. */
@Composable
private fun PanelPill(tab: PanelTab, active: Boolean, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Box(Modifier.heightIn(min = 48.dp).selectable(active, role = Role.Tab, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(
            Modifier
                .height(30.dp)
                .background(if (active) colors.selected else colors.page, FactoryTheme.shapes.surface)
                .padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(painterResource(tab.icon), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(if (active) colors.textPrimary else colors.textTertiary))
            BasicText(stringResource(tab.label), style = FactoryTheme.type.ui.copy(color = if (active) colors.textPrimary else colors.textSecondary))
        }
    }
}

@Composable
internal fun PanelButton(@DrawableRes icon: Int, label: String, onClick: () -> Unit, mirrored: Boolean = false) {
    Box(
        Modifier.size(48.dp).clickable(role = Role.Button, onClickLabel = label, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painterResource(icon),
            null,
            Modifier.size(18.dp).graphicsLayer { if (mirrored) scaleX = -1f },
            colorFilter = ColorFilter.tint(FactoryTheme.colors.textSecondary),
        )
    }
}

/** Sheet U: the panels this session can open, each marked once it has a tab. */
@Composable
internal fun NewPanelSheet(visible: Boolean, panel: PanelState, onPick: (PanelTab) -> Unit, onDismiss: () -> Unit) {
    val colors = FactoryTheme.colors
    BottomSheet(visible, onDismiss) {
        Column(Modifier.padding(vertical = 8.dp)) {
            BasicText(
                stringResource(R.string.panel_sheet_title),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
            )
            PanelTab.entries.forEach { tab ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .background(if (tab == panel.shown) colors.selected else colors.surfaceRaised, FactoryTheme.shapes.surface)
                        .heightIn(min = 56.dp)
                        .clickable(role = Role.Button) { onPick(tab) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(painterResource(tab.icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
                    Column(Modifier.weight(1f)) {
                        BasicText(stringResource(tab.label), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                        BasicText(stringResource(tab.description), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                    }
                    if (tab in panel.tabs) BasicText(stringResource(R.string.panel_is_open), style = FactoryTheme.type.label.copy(color = colors.textTertiary))
                }
            }
        }
    }
}

private val ChipShape = RoundedCornerShape(8.dp)

/** C's chip under the reply: the uncommitted files and lines, with Review opening the Changes panel. */
@Composable
internal fun ChangesChip(diff: GitDiff, onReview: () -> Unit) {
    val colors = FactoryTheme.colors
    val count = diff.unstagedFiles.size
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(colors.surface, ChipShape)
            .border(1.dp, colors.borderInner, ChipShape)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.panel_review_changes), onClick = onReview)
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(R.drawable.ic_git_fork), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        BasicText(pluralStringResource(R.plurals.panel_files_changed, count, count), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
        BasicText(diffStat(diff.unstagedTotalAdditions, diff.unstagedTotalDeletions), style = FactoryTheme.type.mono)
        Spacer(Modifier.weight(1f))
        BasicText(stringResource(R.string.panel_review), style = FactoryTheme.type.ui.copy(color = colors.accentText))
    }
}
