package dev.parthd.android.chat

import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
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
import androidx.compose.runtime.snapshotFlow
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.parthd.android.PanelPlacement
import dev.parthd.android.R
import dev.parthd.android.WindowClass
import dev.parthd.android.chat.diff.diffStat
import dev.parthd.android.chat.files.FileView
import dev.parthd.android.chat.files.FilesController
import dev.parthd.android.chat.files.SavedOpenFile
import dev.parthd.android.chat.terminal.TerminalController
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.GitDiff
import java.io.File
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    var tabs by mutableStateOf(tabs.distinct())
        private set
    var shown by mutableStateOf(shown?.takeIf { it in this.tabs })
        private set
    private var lastShown: PanelTab? = lastShown?.takeIf { it in this.tabs } ?: this.shown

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

internal data class SavedPanelEntry(val values: ArrayList<String>, val spillName: String?)

/** Off-main-thread storage for panel file draft spills, keyed by task, machine, session, and snapshot. */
internal object PanelDraftSpills {
    internal const val DEBOUNCE_MS = 300L
    private val SPILL_NAME = Regex("""^t(\d+)-[0-9a-f]{16}-[0-9a-f]{16}-[0-9a-f]{16}\.json$""")

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val inFlightWrites = ConcurrentHashMap<String, Deferred<Boolean>>()

    fun spillName(taskId: Int, machineId: String, sessionId: String): String {
        val snapshot = UUID.randomUUID().toString().replace("-", "").take(16)
        return "t${taskId.coerceAtLeast(0)}-${hash16(machineId)}-${hash16(sessionId)}-$snapshot.json"
    }

    fun taskIdOf(name: String): Int? = SPILL_NAME.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()

    @Suppress("DEPRECATION")
    fun recentTaskId(info: ActivityManager.RecentTaskInfo?): Int? =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info?.taskId else info?.persistentId)?.takeIf { it >= 0 }

    private fun hash16(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    internal fun isSafeName(name: String): Boolean =
        name.isNotEmpty() && File(name).name == name

    private fun safeFile(dir: File, name: String): File? =
        if (!isSafeName(name)) null else File(dir, name)

    internal fun writeSync(dir: File, name: String, file: SavedOpenFile): Boolean {
        val target = safeFile(dir, name) ?: return false
        return runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$name.tmp")
            try {
                tmp.writeText(Json.encodeToString(SavedOpenFile.serializer(), file))
                if (!tmp.renameTo(target)) {
                    target.writeText(tmp.readText())
                    tmp.delete()
                }
                true
            } catch (e: Throwable) {
                tmp.delete()
                throw e
            }
        }.getOrDefault(false)
    }

    fun writeAsync(dir: File, name: String, file: SavedOpenFile): Deferred<Boolean> {
        val target = safeFile(dir, name) ?: return CompletableDeferred(false)
        val key = target.absolutePath
        val deferred = ioScope.async(start = CoroutineStart.LAZY) { writeSync(dir, name, file) }
        inFlightWrites[key] = deferred
        deferred.invokeOnCompletion { inFlightWrites.remove(key, deferred) }
        deferred.start()
        return deferred
    }

    suspend fun read(dir: File, name: String): SavedOpenFile? = withContext(Dispatchers.IO) {
        val target = safeFile(dir, name) ?: return@withContext null
        inFlightWrites[target.absolutePath]?.let { runCatching { it.await() } }
        if (!target.isFile) return@withContext null
        runCatching { Json.decodeFromString(SavedOpenFile.serializer(), target.readText()) }.getOrNull()
    }

    fun deleteAsync(dir: File, name: String) {
        val target = safeFile(dir, name) ?: return
        val key = target.absolutePath
        ioScope.launch {
            inFlightWrites[key]?.let { runCatching { it.await() } }
            target.delete()
            File(dir, "$name.tmp").delete()
        }
    }

    fun reapDeadTaskSpillsAsync(dir: File, keepTaskIds: Set<Int>) {
        ioScope.launch { reapDeadTaskSpills(dir, keepTaskIds) }
    }

    internal suspend fun reapDeadTaskSpills(dir: File, keepTaskIds: Set<Int>) = withContext(Dispatchers.IO) {
        val files = dir.listFiles() ?: return@withContext
        for (file in files) {
            val task = taskIdOf(file.name)
            if (task != null && task in keepTaskIds) continue
            val activeKey = file.absolutePath.removeSuffix(".tmp")
            if (inFlightWrites.containsKey(activeKey)) continue
            file.delete()
        }
    }
}

/** Tracks saved panel spills for one Activity and deletes them once superseded or when the Activity finishes. */
internal class ActivitySpillTracker private constructor(
    activity: ComponentActivity,
    private val spillDir: File,
) {
    private val activeProviders = LinkedHashMap<String, () -> SavedPanelEntry>()
    private val unconsumedRestored = LinkedHashMap<String, ArrayList<String>>()
    private var lastSavedSpills: Set<String> = emptySet()

    init {
        val registry = activity.savedStateRegistry
        val restored = registry.consumeRestoredStateForKey(REGISTRY_KEY)
        if (restored != null) {
            for (key in restored.keySet()) {
                restored.getStringArrayList(key)?.let { unconsumedRestored[key] = it }
            }
        }
        registry.registerSavedStateProvider(REGISTRY_KEY, ::saveAll)
        activity.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) {
                    trackers.remove(activity)
                    if (activity.isFinishing) deleteTrackedSpills()
                }
            },
        )
    }

    fun consume(key: String): ArrayList<String>? = unconsumedRestored.remove(key)

    fun register(key: String, provider: () -> SavedPanelEntry) {
        activeProviders[key] = provider
    }

    fun unregister(key: String) {
        activeProviders.remove(key)
    }

    fun isReferencedBySavedState(spillName: String): Boolean = spillName in lastSavedSpills

    private fun saveAll(): Bundle {
        val out = Bundle()
        val nextSpills = mutableSetOf<String>()
        for ((key, provider) in activeProviders) {
            val entry = provider()
            out.putStringArrayList(key, entry.values)
            entry.spillName?.let { nextSpills += it }
        }
        for ((key, values) in unconsumedRestored) {
            if (key !in activeProviders) {
                out.putStringArrayList(key, values)
                spillNameFrom(values)?.let { nextSpills += it }
            }
        }
        val obsolete = lastSavedSpills - nextSpills
        lastSavedSpills = nextSpills
        for (name in obsolete) PanelDraftSpills.deleteAsync(spillDir, name)
        return out
    }

    private fun deleteTrackedSpills() {
        val toDelete = LinkedHashSet<String>()
        toDelete += lastSavedSpills
        for (values in unconsumedRestored.values) {
            spillNameFrom(values)?.let { toDelete += it }
        }
        lastSavedSpills = emptySet()
        unconsumedRestored.clear()
        for (name in toDelete) PanelDraftSpills.deleteAsync(spillDir, name)
    }

    companion object {
        private const val REGISTRY_KEY = "session-panel-saved-all"
        private val trackers = IdentityHashMap<ComponentActivity, ActivitySpillTracker>()

        fun forActivity(activity: ComponentActivity, spillDir: File): ActivitySpillTracker =
            trackers.getOrPut(activity) { ActivitySpillTracker(activity, spillDir) }

        internal fun spillNameFrom(values: List<String>): String? =
            if (values.getOrNull(2) == "1") values.getOrNull(3)?.takeIf { it.isNotEmpty() } else null
    }
}

/** Saves the open file edit and selected remote shell across process death, with draft I/O off the main thread. */
internal class SessionPanelSaved(
    private val spillDir: File,
    private val machineId: String = "",
    private val sessionId: String = "",
    private val taskId: Int = 0,
    private val tracker: ActivitySpillTracker? = null,
    private var pendingFile: SavedOpenFile? = null,
    private var pendingSpill: PendingSpill? = null,
    private var pendingTerminal: String? = null,
) {
    internal data class PendingSpill(val path: String, val spillName: String)
    private data class StagedSpill(val name: String, val snapshot: SavedOpenFile)

    private var files: FilesController? = null
    private var terminals: TerminalController? = null
    private var staged: StagedSpill? = null
    private var lastSaved: StagedSpill? = null
    private var inFlightRestore: PendingSpill? = null
    private var reSavedInFlight = false

    fun attach(files: FilesController, terminals: TerminalController) {
        this.files = files
        this.terminals = terminals
        pendingTerminal?.let {
            terminals.restoreSelection(it)
            pendingTerminal = null
        }
        val spill = pendingSpill
        if (spill != null) {
            pendingSpill = null
            val open = files.state.value.open
            val finishRestore = {
                inFlightRestore = null
                val keep = reSavedInFlight || tracker?.isReferencedBySavedState(spill.spillName) == true
                reSavedInFlight = false
                if (!keep) PanelDraftSpills.deleteAsync(spillDir, spill.spillName)
            }
            when {
                open != null && open.restoring && open.path == spill.path -> {
                    inFlightRestore = spill
                    reSavedInFlight = false
                    files.onSpillRestoreFinished(finishRestore)
                }
                open != null -> {
                    if (tracker?.isReferencedBySavedState(spill.spillName) != true) {
                        PanelDraftSpills.deleteAsync(spillDir, spill.spillName)
                    }
                }
                else -> {
                    inFlightRestore = spill
                    reSavedInFlight = false
                    files.restoreSpill(
                        path = spill.path,
                        load = { PanelDraftSpills.read(spillDir, spill.spillName) },
                        onFinished = finishRestore,
                    )
                }
            }
            return
        }
        pendingFile?.let {
            files.restore(it)
            pendingFile = null
        }
    }

    /** Persists unsaved edits off the main thread after a short debounce so state save only records the filename. */
    suspend fun persistEdits(files: FilesController) {
        if (sessionId.isEmpty()) return
        combine(
            files.state.map { state ->
                val open = state.open
                if (open != null && open.editing && open.view is FileView.Text) open.path to open.view else null
            }.distinctUntilChanged(),
            snapshotFlow { files.editor.text.toString() }.distinctUntilChanged(),
        ) { editing, text -> editing?.let { it to text } }.distinctUntilChanged().collectLatest { current ->
            if (current == null) {
                clearStaged()
                return@collectLatest
            }
            delay(PanelDraftSpills.DEBOUNCE_MS)
            val snap = files.snapshot() ?: return@collectLatest
            if (!snap.editing || snap.originalContent == null) {
                clearStaged()
                return@collectLatest
            }
            if (staged?.snapshot == snap) return@collectLatest
            if (lastSaved?.snapshot == snap) {
                clearStaged()
                return@collectLatest
            }
            val nextName = PanelDraftSpills.spillName(taskId, machineId, sessionId)
            val ok = try {
                PanelDraftSpills.writeAsync(spillDir, nextName, snap).await()
            } catch (e: CancellationException) {
                PanelDraftSpills.deleteAsync(spillDir, nextName)
                throw e
            }
            if (!ok) return@collectLatest
            if (lastSaved?.snapshot == snap || files.snapshot() != snap) {
                if (tracker?.isReferencedBySavedState(nextName) != true) {
                    PanelDraftSpills.deleteAsync(spillDir, nextName)
                }
                return@collectLatest
            }
            val previous = staged
            staged = StagedSpill(nextName, snap)
            if (previous != null && previous.name != nextName && tracker?.isReferencedBySavedState(previous.name) != true) {
                PanelDraftSpills.deleteAsync(spillDir, previous.name)
            }
        }
    }

    fun clearStaged() {
        val old = staged ?: return
        staged = null
        if (tracker?.isReferencedBySavedState(old.name) != true) {
            PanelDraftSpills.deleteAsync(spillDir, old.name)
        }
    }

    fun save(): SavedPanelEntry {
        val terminal = terminals?.savedSelection() ?: pendingTerminal
        val open = files?.state?.value?.open
        val activeRestore = when {
            pendingSpill != null && open == null -> pendingSpill
            inFlightRestore != null && open?.restoring == true && open.path == inFlightRestore?.path -> inFlightRestore
            else -> null
        }
        if (activeRestore != null) {
            if (activeRestore === inFlightRestore) reSavedInFlight = true
            val values = ArrayList<String>().apply {
                add(terminal.orEmpty())
                add(activeRestore.path)
                add("1")
                add(activeRestore.spillName)
            }
            return SavedPanelEntry(values, activeRestore.spillName)
        }
        val file = files?.snapshot() ?: pendingFile
        var spillName: String? = null
        val values = ArrayList<String>().apply {
            add(terminal.orEmpty())
            val chosen = if (file != null && file.editing && file.originalContent != null && sessionId.isNotEmpty()) {
                when {
                    staged?.snapshot == file -> {
                        val adopted = staged!!
                        staged = null
                        adopted
                    }
                    lastSaved?.snapshot == file -> {
                        clearStaged()
                        lastSaved!!
                    }
                    else -> {
                        clearStaged()
                        val name = PanelDraftSpills.spillName(taskId, machineId, sessionId)
                        if (PanelDraftSpills.writeSync(spillDir, name, file)) StagedSpill(name, file) else null
                    }
                }
            } else {
                clearStaged()
                null
            }
            lastSaved = chosen
            spillName = chosen?.name
            if (file != null) {
                add(file.path)
                add(if (chosen != null) "1" else "0")
                add(chosen?.name.orEmpty())
            }
        }
        return SavedPanelEntry(values, spillName)
    }

    companion object {
        fun restore(
            saved: List<String>,
            spillDir: File,
            machineId: String,
            sessionId: String,
            taskId: Int = 0,
            tracker: ActivitySpillTracker? = null,
        ): SessionPanelSaved {
            val terminal = saved.getOrNull(0)?.takeIf { it.isNotEmpty() }
            val path = saved.getOrNull(1)?.takeIf { it.isNotEmpty() }
            if (path == null) {
                return SessionPanelSaved(pendingTerminal = terminal, spillDir = spillDir, machineId = machineId, sessionId = sessionId, taskId = taskId, tracker = tracker)
            }
            val editing = saved.getOrNull(2) == "1"
            val spillName = saved.getOrNull(3)?.takeIf { PanelDraftSpills.isSafeName(it) }
            return if (editing && spillName != null) {
                SessionPanelSaved(
                    pendingSpill = PendingSpill(path, spillName),
                    pendingTerminal = terminal,
                    spillDir = spillDir,
                    machineId = machineId,
                    sessionId = sessionId,
                    taskId = taskId,
                    tracker = tracker,
                )
            } else {
                SessionPanelSaved(
                    pendingFile = SavedOpenFile(path, editing = false),
                    pendingTerminal = terminal,
                    spillDir = spillDir,
                    machineId = machineId,
                    sessionId = sessionId,
                    taskId = taskId,
                    tracker = tracker,
                )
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
