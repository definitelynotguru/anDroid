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
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/** Off-main-thread storage and ownership tracking for panel file draft spills, keyed by task, machine, session, and snapshot. */
internal object PanelDraftSpills {
    internal const val DEBOUNCE_MS = 300L
    private val SPILL_NAME = Regex("""^t(\d+)-[0-9a-f]{16}-[0-9a-f]{16}-[0-9a-f]{16}\.json$""")

    @Volatile
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val ioScope = CoroutineScope(SupervisorJob())
    internal val inFlightWrites = ConcurrentHashMap<String, Deferred<Boolean>>()

    private val pinsLock = Any()
    private val pinnedByOwner = WeakHashMap<Any, Set<String>>()
    private val detachedSavedByTask = HashMap<Int, Set<String>>()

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

    internal fun setPins(owner: Any, names: Set<String>) = synchronized(pinsLock) {
        if (names.isEmpty()) pinnedByOwner.remove(owner) else pinnedByOwner[owner] = names
    }

    internal fun attachTracker(owner: Any, taskId: Int, isTaskRoot: Boolean, restoredNames: Set<String>) = synchronized(pinsLock) {
        if (restoredNames.isEmpty()) pinnedByOwner.remove(owner) else pinnedByOwner[owner] = restoredNames
        if (isTaskRoot) detachedSavedByTask.remove(taskId)
    }

    internal fun parkDetachedTaskSpills(owner: Any, taskId: Int, names: Set<String>) = synchronized(pinsLock) {
        pinnedByOwner.remove(owner)
        if (names.isNotEmpty()) {
            detachedSavedByTask[taskId] = detachedSavedByTask[taskId].orEmpty() + names
        }
    }

    internal fun pruneDetachedTasks(liveTaskIds: Set<Int>) = synchronized(pinsLock) {
        detachedSavedByTask.keys.retainAll(liveTaskIds)
    }

    internal fun isPinned(name: String): Boolean = synchronized(pinsLock) {
        pinnedByOwner.values.any { name in it } || detachedSavedByTask.values.any { name in it }
    }

    private fun writeToDisk(dir: File, name: String, file: SavedOpenFile): Boolean {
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
        val dispatcher = ioDispatcher
        val deferred = ioScope.async(dispatcher, start = CoroutineStart.LAZY) { writeToDisk(dir, name, file) }
        inFlightWrites[key] = deferred
        deferred.invokeOnCompletion { inFlightWrites.remove(key, deferred) }
        deferred.start()
        return deferred
    }

    suspend fun read(dir: File, name: String): SavedOpenFile? = withContext(ioDispatcher) {
        val target = safeFile(dir, name) ?: return@withContext null
        inFlightWrites[target.absolutePath]?.let { runCatching { it.await() } }
        if (!target.isFile) return@withContext null
        runCatching { Json.decodeFromString(SavedOpenFile.serializer(), target.readText()) }.getOrNull()
    }

    fun deleteIfUnreferenced(dir: File, name: String) {
        val target = safeFile(dir, name) ?: return
        if (isPinned(name)) return
        val key = target.absolutePath
        ioScope.launch(ioDispatcher) {
            inFlightWrites[key]?.let { runCatching { it.await() } }
            if (isPinned(name)) return@launch
            target.delete()
            File(dir, "$name.tmp").delete()
        }
    }

    fun reapUnreferencedSpillsAsync(dir: File, unloadedTaskIds: Set<Int>) {
        val dispatcher = ioDispatcher
        ioScope.launch(dispatcher) { reapUnreferencedSpills(dir, unloadedTaskIds, dispatcher) }
    }

    internal suspend fun reapUnreferencedSpills(
        dir: File,
        unloadedTaskIds: Set<Int>,
        dispatcher: CoroutineDispatcher = ioDispatcher,
    ) = withContext(dispatcher) {
        val files = dir.listFiles() ?: return@withContext
        for (file in files) {
            val baseName = file.name.removeSuffix(".tmp")
            val task = taskIdOf(baseName)
            if (task != null && task in unloadedTaskIds) continue
            val activeKey = file.absolutePath.removeSuffix(".tmp")
            if (inFlightWrites.containsKey(activeKey) || isPinned(baseName)) continue
            file.delete()
        }
    }
}

/** Tracks saved panel spills for one Activity and deletes them once superseded or when the Activity finishes. */
internal class ActivitySpillTracker private constructor(
    activity: ComponentActivity,
    private val spillDir: File,
) {
    private val taskId = activity.taskId.coerceAtLeast(0)
    private val activePanels = LinkedHashMap<String, SessionPanelSaved>()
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
        PanelDraftSpills.attachTracker(this, taskId, activity.isTaskRoot, unconsumedSpillNames())
        registry.registerSavedStateProvider(REGISTRY_KEY, ::saveAll)
        activity.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) {
                    trackers.remove(activity)
                    val panels = activePanels.values.toList()
                    activePanels.clear()
                    if (activity.isFinishing) {
                        val toDelete = currentSpillNames()
                        lastSavedSpills = emptySet()
                        unconsumedRestored.clear()
                        PanelDraftSpills.setPins(this, emptySet())
                        panels.forEach(SessionPanelSaved::dispose)
                        for (name in toDelete) PanelDraftSpills.deleteIfUnreferenced(spillDir, name)
                    } else {
                        PanelDraftSpills.parkDetachedTaskSpills(this, taskId, currentSpillNames())
                        panels.forEach(SessionPanelSaved::dispose)
                    }
                }
            },
        )
    }

    fun peek(key: String): ArrayList<String>? = unconsumedRestored[key]

    fun consume(key: String): ArrayList<String>? {
        val removed = unconsumedRestored.remove(key)
        if (removed != null) syncPins()
        return removed
    }

    fun register(key: String, panel: SessionPanelSaved) {
        activePanels[key] = panel
    }

    fun unregister(key: String) {
        activePanels.remove(key)
    }

    private fun unconsumedSpillNames(): Set<String> =
        unconsumedRestored.values.mapNotNull(::spillNameFrom).toSet()

    private fun currentSpillNames(): Set<String> = lastSavedSpills + unconsumedSpillNames()

    private fun syncPins() {
        PanelDraftSpills.setPins(this, currentSpillNames())
    }

    private fun saveAll(): Bundle {
        val out = Bundle()
        val nextSpills = mutableSetOf<String>()
        for ((key, panel) in activePanels) {
            val entry = panel.save()
            out.putStringArrayList(key, entry.values)
            entry.spillName?.let { nextSpills += it }
        }
        for ((key, values) in unconsumedRestored) {
            if (key !in activePanels) {
                out.putStringArrayList(key, values)
                spillNameFrom(values)?.let { nextSpills += it }
            }
        }
        val obsolete = lastSavedSpills - nextSpills
        lastSavedSpills = nextSpills
        syncPins()
        for (name in obsolete) PanelDraftSpills.deleteIfUnreferenced(spillDir, name)
        return out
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
    private var pendingFile: SavedOpenFile? = null,
    private var pendingSpill: PendingSpill? = null,
    private var pendingTerminal: String? = null,
) {
    internal data class PendingSpill(val path: String, val spillName: String)
    private data class Checkpoint(val name: String, val snapshot: SavedOpenFile, val write: Deferred<Boolean>? = null) {
        @OptIn(ExperimentalCoroutinesApi::class)
        fun hasFailed(): Boolean {
            val w = write ?: return false
            return w.isCompleted && runCatching { !w.getCompleted() }.getOrDefault(true)
        }
    }

    private var files: FilesController? = null
    private var terminals: TerminalController? = null
    private var checkpoint: Checkpoint? = null
    private var stagingName: String? = null
    private var lastSavedSpill: String? = null
    private var inFlightRestore: PendingSpill? = null

    init {
        syncPins()
    }

    private fun syncPins() {
        val pins = buildSet {
            checkpoint?.name?.let(::add)
            stagingName?.let(::add)
            lastSavedSpill?.let(::add)
            pendingSpill?.spillName?.let(::add)
            inFlightRestore?.spillName?.let(::add)
        }
        PanelDraftSpills.setPins(this, pins)
    }

    fun attach(files: FilesController, terminals: TerminalController) {
        this.files = files
        this.terminals = terminals
        pendingTerminal?.let {
            terminals.restoreSelection(it)
            pendingTerminal = null
        }
        val spill = pendingSpill
        if (spill != null) {
            val open = files.state.value.open
            val finishRestore = {
                inFlightRestore = null
                syncPins()
                PanelDraftSpills.deleteIfUnreferenced(spillDir, spill.spillName)
            }
            when {
                open != null && open.restoring && open.path == spill.path -> {
                    inFlightRestore = spill
                    pendingSpill = null
                    syncPins()
                    files.onSpillRestoreFinished(finishRestore)
                }
                open != null -> {
                    pendingSpill = null
                    syncPins()
                    PanelDraftSpills.deleteIfUnreferenced(spillDir, spill.spillName)
                }
                else -> {
                    inFlightRestore = spill
                    pendingSpill = null
                    syncPins()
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
                clearCheckpoint()
                return@collectLatest
            }
            delay(PanelDraftSpills.DEBOUNCE_MS)
            val snap = files.snapshot() ?: return@collectLatest
            if (!snap.editing || snap.originalContent == null) {
                clearCheckpoint()
                return@collectLatest
            }
            val existing = checkpoint
            if (existing != null && existing.snapshot == snap && !existing.hasFailed()) return@collectLatest
            val nextName = PanelDraftSpills.spillName(taskId, machineId, sessionId)
            stagingName = nextName
            syncPins()
            val write = PanelDraftSpills.writeAsync(spillDir, nextName, snap)
            val ok = try {
                write.await()
            } catch (e: CancellationException) {
                stagingName = null
                syncPins()
                PanelDraftSpills.deleteIfUnreferenced(spillDir, nextName)
                throw e
            }
            if (!ok) {
                stagingName = null
                syncPins()
                return@collectLatest
            }
            val currentCheckpoint = checkpoint
            if ((currentCheckpoint != null && currentCheckpoint.snapshot == snap && !currentCheckpoint.hasFailed()) || files.snapshot() != snap) {
                stagingName = null
                syncPins()
                PanelDraftSpills.deleteIfUnreferenced(spillDir, nextName)
                return@collectLatest
            }
            checkpoint = Checkpoint(nextName, snap, write)
            stagingName = null
            syncPins()
            if (currentCheckpoint != null && currentCheckpoint.name != nextName) {
                PanelDraftSpills.deleteIfUnreferenced(spillDir, currentCheckpoint.name)
            }
        }
    }

    private fun clearCheckpoint() {
        val old = checkpoint ?: return
        checkpoint = null
        syncPins()
        PanelDraftSpills.deleteIfUnreferenced(spillDir, old.name)
    }

    /** Drops non-restore pins owned by this panel and deletes any spills no longer referenced anywhere. */
    fun dispose() {
        val dropped = listOfNotNull(checkpoint?.name, stagingName, pendingSpill?.spillName, lastSavedSpill)
        checkpoint = null
        stagingName = null
        pendingSpill = null
        lastSavedSpill = null
        syncPins()
        for (name in dropped) PanelDraftSpills.deleteIfUnreferenced(spillDir, name)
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
            val prevSaved = lastSavedSpill
            lastSavedSpill = activeRestore.spillName
            syncPins()
            if (prevSaved != null && prevSaved != lastSavedSpill) {
                PanelDraftSpills.deleteIfUnreferenced(spillDir, prevSaved)
            }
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
                val current = checkpoint
                if (current != null && current.snapshot == file && !current.hasFailed()) {
                    current
                } else {
                    val name = PanelDraftSpills.spillName(taskId, machineId, sessionId)
                    checkpoint = Checkpoint(name, file)
                    syncPins()
                    val write = PanelDraftSpills.writeAsync(spillDir, name, file)
                    val next = Checkpoint(name, file, write)
                    checkpoint = next
                    if (current != null && current.name != name) {
                        PanelDraftSpills.deleteIfUnreferenced(spillDir, current.name)
                    }
                    next
                }
            } else {
                clearCheckpoint()
                null
            }
            val prevSaved = lastSavedSpill
            lastSavedSpill = chosen?.name
            syncPins()
            if (prevSaved != null && prevSaved != lastSavedSpill) {
                PanelDraftSpills.deleteIfUnreferenced(spillDir, prevSaved)
            }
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
        ): SessionPanelSaved {
            val terminal = saved.getOrNull(0)?.takeIf { it.isNotEmpty() }
            val path = saved.getOrNull(1)?.takeIf { it.isNotEmpty() }
            if (path == null) {
                return SessionPanelSaved(pendingTerminal = terminal, spillDir = spillDir, machineId = machineId, sessionId = sessionId, taskId = taskId)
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
                )
            } else {
                SessionPanelSaved(
                    pendingFile = SavedOpenFile(path, editing = false),
                    pendingTerminal = terminal,
                    spillDir = spillDir,
                    machineId = machineId,
                    sessionId = sessionId,
                    taskId = taskId,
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
