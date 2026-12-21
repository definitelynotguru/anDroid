package dev.parthd.android.chat

import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.platform.LocalContext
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
import dev.parthd.android.MachineId
import dev.parthd.android.PanelPlacement
import dev.parthd.android.R
import dev.parthd.android.SessionKey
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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

internal data class SpillKey(
    val taskId: Int,
    val machineHash: String,
    val sessionHash: String,
    val snapshot: String,
) {
    init {
        require(taskId >= 0) { "taskId must be non-negative" }
        require(HEX16.matches(machineHash)) { "invalid machineHash" }
        require(HEX16.matches(sessionHash)) { "invalid sessionHash" }
        require(HEX16.matches(snapshot)) { "invalid snapshot" }
    }

    val fileName: String get() = "t$taskId-$machineHash-$sessionHash-$snapshot.json"

    companion object {
        private val HEX16 = Regex("^[0-9a-f]{16}$")
        private val FILE_NAME = Regex("""^t(\d+)-([0-9a-f]{16})-([0-9a-f]{16})-([0-9a-f]{16})\.json$""")

        fun create(taskId: Int, session: SessionKey, snapshot: String = newSnapshot()): SpillKey =
            SpillKey(taskId.coerceAtLeast(0), hash16(session.machineId.value), hash16(session.sessionId), snapshot)

        fun parse(fileName: String): SpillKey? {
            val match = FILE_NAME.matchEntire(fileName) ?: return null
            val rawTask = match.groupValues[1]
            val taskId = rawTask.toIntOrNull()?.takeIf { it >= 0 && it.toString() == rawTask } ?: return null
            return SpillKey(taskId, match.groupValues[2], match.groupValues[3], match.groupValues[4])
        }

        private fun newSnapshot(): String = UUID.randomUUID().toString().replace("-", "").take(16)

        private fun hash16(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }
}

internal data class SavedPanelEntry(val values: ArrayList<String>, val spillKey: SpillKey?)

/** Off-main-thread storage and ownership tracking for panel file draft spills, keyed by task, machine, session, and snapshot. */
internal object PanelDraftSpills {
    internal const val DEBOUNCE_MS = 300L

    @Volatile
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    @Suppress("DetachedCoroutineScope") // Process-lifetime singleton scope so draft spill writes survive Activity recreation.
    private val ioScope = CoroutineScope(SupervisorJob())
    private val ioLock = Any()
    internal val inFlightWrites = ConcurrentHashMap<String, Job>()

    private val pinsLock = Any()
    private val pinnedByOwner = WeakHashMap<Any, Set<SpillKey>>()
    private val detachedSavedByTask = HashMap<Int, Set<SpillKey>>()

    @Suppress("DEPRECATION")
    fun recentTaskId(info: ActivityManager.RecentTaskInfo?): Int? =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info?.taskId else info?.persistentId)?.takeIf { it >= 0 }

    private fun fileFor(dir: File, key: SpillKey): File = File(dir, key.fileName)

    internal fun setPins(owner: Any, keys: Set<SpillKey>) = synchronized(pinsLock) {
        if (keys.isEmpty()) pinnedByOwner.remove(owner) else pinnedByOwner[owner] = keys
    }

    internal fun attachTracker(owner: Any, taskId: Int, isTaskRoot: Boolean, restoredKeys: Set<SpillKey>) = synchronized(pinsLock) {
        if (restoredKeys.isEmpty()) pinnedByOwner.remove(owner) else pinnedByOwner[owner] = restoredKeys
        if (isTaskRoot) detachedSavedByTask.remove(taskId)
    }

    internal fun parkDetachedTaskSpills(owner: Any, taskId: Int, keys: Set<SpillKey>) = synchronized(pinsLock) {
        pinnedByOwner.remove(owner)
        if (keys.isNotEmpty()) detachedSavedByTask[taskId] = detachedSavedByTask[taskId].orEmpty() + keys
    }

    internal fun releaseDetachedTask(taskId: Int): Set<SpillKey> = synchronized(pinsLock) {
        detachedSavedByTask.remove(taskId).orEmpty()
    }

    internal fun pruneDetachedTasks(liveTaskIds: Set<Int>) = synchronized(pinsLock) {
        detachedSavedByTask.keys.retainAll(liveTaskIds)
    }

    internal fun isPinned(key: SpillKey): Boolean = synchronized(pinsLock) {
        pinnedByOwner.values.any { key in it } || detachedSavedByTask.values.any { key in it }
    }

    private fun <T> enqueue(target: File, block: () -> T): Deferred<T> {
        val key = target.absolutePath
        val dispatcher = ioDispatcher
        lateinit var next: Deferred<T>
        synchronized(ioLock) {
            val prev = inFlightWrites[key]
            next = ioScope.async(dispatcher, start = CoroutineStart.LAZY) {
                prev?.runCatching { join() }
                block()
            }
            inFlightWrites[key] = next
        }
        next.invokeOnCompletion {
            synchronized(ioLock) {
                if (inFlightWrites[key] === next) inFlightWrites.remove(key)
            }
        }
        next.start()
        return next
    }

    private fun writeToDisk(target: File, file: SavedOpenFile): Boolean = runCatching {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            tmp.writeText(Json.encodeToString(SavedOpenFile.serializer(), file))
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return@runCatching false
            }
            true
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }.getOrDefault(false)

    fun writeAsync(dir: File, key: SpillKey, file: SavedOpenFile): Deferred<Boolean> {
        val target = fileFor(dir, key)
        return enqueue(target) { writeToDisk(target, file) }
    }

    suspend fun read(dir: File, key: SpillKey): SavedOpenFile? {
        val target = fileFor(dir, key)
        return enqueue(target) {
            if (!target.isFile) null
            else runCatching { Json.decodeFromString(SavedOpenFile.serializer(), target.readText()) }.getOrNull()
        }.await()
    }

    fun deleteIfUnreferenced(dir: File, key: SpillKey) {
        val target = fileFor(dir, key)
        if (isPinned(key)) return
        enqueue(target) {
            if (isPinned(key)) return@enqueue
            target.delete()
            File(dir, "${key.fileName}.tmp").delete()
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
            val key = SpillKey.parse(baseName)
            if (key != null && key.taskId in unloadedTaskIds) continue
            val activeKey = file.absolutePath.removeSuffix(".tmp")
            if (inFlightWrites.containsKey(activeKey) || (key != null && isPinned(key))) continue
            file.delete()
        }
    }
}

/** Tracks saved panel spills for one Activity and deletes them once superseded or when the Activity finishes. */
internal class ActivitySpillTracker private constructor(
    private val activity: ComponentActivity,
    private val spillDir: File,
) {
    var taskId: Int = activity.taskId.coerceAtLeast(0)
        private set
    var wasTaskRoot: Boolean = activity.isTaskRoot
        private set
    private val activePanels = LinkedHashMap<SessionKey, SessionPanelSaved>()
    private val unconsumedRestored = LinkedHashMap<SessionKey, ArrayList<String>>()
    private var lastSavedSpills: Set<SpillKey> = emptySet()

    init {
        val registry = activity.savedStateRegistry
        val restored = registry.consumeRestoredStateForKey(REGISTRY_KEY)
        if (restored != null) {
            for (rawKey in restored.keySet()) {
                val sessionKey = decodeKey(rawKey) ?: continue
                restored.getStringArrayList(rawKey)?.let { unconsumedRestored[sessionKey] = it }
            }
        }
        PanelDraftSpills.attachTracker(this, taskId, wasTaskRoot, unconsumedSpillKeys())
        registry.registerSavedStateProvider(REGISTRY_KEY, ::saveAll)
        activity.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_CREATE, Lifecycle.Event.ON_RESUME -> recordTaskState()
                    Lifecycle.Event.ON_DESTROY -> {
                        trackers.remove(activity)
                        val panels = activePanels.values.toList()
                        activePanels.clear()
                        if (activity.isFinishing) {
                            val detached = if (wasTaskRoot && taskId !in liveTaskIds()) PanelDraftSpills.releaseDetachedTask(taskId) else emptySet()
                            val toDelete = currentSpillKeys() + detached
                            lastSavedSpills = emptySet()
                            unconsumedRestored.clear()
                            PanelDraftSpills.setPins(this, emptySet())
                            panels.forEach(SessionPanelSaved::dispose)
                            for (key in toDelete) PanelDraftSpills.deleteIfUnreferenced(spillDir, key)
                        } else {
                            PanelDraftSpills.parkDetachedTaskSpills(this, taskId, currentSpillKeys())
                            panels.forEach(SessionPanelSaved::dispose)
                        }
                    }
                    else -> Unit
                }
            },
        )
    }

    fun recordTaskState() {
        if (activity.isFinishing) return
        taskId = activity.taskId.coerceAtLeast(0)
        wasTaskRoot = activity.isTaskRoot
    }

    fun peek(key: SessionKey): ArrayList<String>? = unconsumedRestored[key]

    fun consume(key: SessionKey): ArrayList<String>? {
        val removed = unconsumedRestored.remove(key)
        if (removed != null) syncPins()
        return removed
    }

    fun register(key: SessionKey, panel: SessionPanelSaved) {
        activePanels[key] = panel
    }

    fun unregister(key: SessionKey) {
        activePanels.remove(key)
    }

    private fun unconsumedSpillKeys(): Set<SpillKey> = unconsumedRestored.values.mapNotNull(::spillKeyFrom).toSet()

    private fun currentSpillKeys(): Set<SpillKey> = lastSavedSpills + unconsumedSpillKeys()

    private fun syncPins() = PanelDraftSpills.setPins(this, currentSpillKeys())

    private fun saveAll(): Bundle {
        val out = Bundle()
        val nextSpills = mutableSetOf<SpillKey>()
        for ((key, panel) in activePanels) {
            val entry = panel.save()
            out.putStringArrayList(encodeKey(key), entry.values)
            entry.spillKey?.let { nextSpills += it }
        }
        for ((key, values) in unconsumedRestored) {
            if (key !in activePanels) {
                out.putStringArrayList(encodeKey(key), values)
                spillKeyFrom(values)?.let { nextSpills += it }
            }
        }
        val obsolete = lastSavedSpills - nextSpills
        lastSavedSpills = nextSpills
        syncPins()
        for (key in obsolete) PanelDraftSpills.deleteIfUnreferenced(spillDir, key)
        return out
    }

    companion object {
        private const val REGISTRY_KEY = "session-panel-saved-all"
        private val trackers = IdentityHashMap<ComponentActivity, ActivitySpillTracker>()

        fun forActivity(activity: ComponentActivity, spillDir: File): ActivitySpillTracker =
            trackers.getOrPut(activity) { ActivitySpillTracker(activity, spillDir) }

        internal fun liveTaskIds(): Set<Int> = trackers.values.mapTo(mutableSetOf()) { it.taskId }

        internal fun liveRootTaskIds(): Set<Int> =
            trackers.values.mapNotNullTo(mutableSetOf()) { tracker -> tracker.taskId.takeIf { tracker.wasTaskRoot } }

        internal fun spillKeyFrom(values: List<String>): SpillKey? =
            if (values.getOrNull(2) == "1") values.getOrNull(3)?.let(SpillKey::parse) else null

        internal fun encodeKey(key: SessionKey): String =
            "${key.machineId.value.length}:${key.machineId.value}:${key.sessionId}"

        internal fun decodeKey(raw: String): SessionKey? {
            val colon = raw.indexOf(':')
            if (colon <= 0) return null
            val lenText = raw.substring(0, colon)
            val len = lenText.toIntOrNull() ?: return null
            if (len <= 0 || len.toString() != lenText) return null
            val start = colon + 1
            if (len > raw.length - start - 1) return null
            val sep = start + len
            if (raw[sep] != ':') return null
            return SessionKey(MachineId(raw.substring(start, sep)), raw.substring(sep + 1))
        }
    }
}

/** Saves the open file edit and selected remote shell across process death, with draft I/O off the main thread. */
internal class SessionPanelSaved(
    private val spillDir: File,
    private val session: SessionKey,
    private val taskId: Int = 0,
    private var pendingFile: SavedOpenFile? = null,
    private var pendingSpill: PendingSpill? = null,
    private var pendingTerminal: String? = null,
) {
    internal data class PendingSpill(val path: String, val spillKey: SpillKey)
    private data class ActiveSpill(
        val key: SpillKey,
        val path: String,
        val snapshot: SavedOpenFile? = null,
        val write: Deferred<Boolean>? = null,
    ) {
        @OptIn(ExperimentalCoroutinesApi::class)
        val failed: Boolean get() = write?.let { it.isCompleted && runCatching { !it.getCompleted() }.getOrDefault(true) } == true
    }

    private val lock = Any()
    private var files: FilesController? = null
    private var terminals: TerminalController? = null
    private var activeSpill: ActiveSpill? = null
    private var inFlightRestore: PendingSpill? = null
    private var disposed = false

    init {
        syncPinsLocked()
    }

    private fun syncPinsLocked() {
        PanelDraftSpills.setPins(this, setOfNotNull(activeSpill?.key, pendingSpill?.spillKey, inFlightRestore?.spillKey))
    }

    private fun ensureSpilled(file: SavedOpenFile): ActiveSpill? {
        var replaced: SpillKey? = null
        val chosen = synchronized(lock) {
            if (disposed) return null
            val existing = activeSpill
            if (existing != null && existing.path == file.path && existing.snapshot == file && !existing.failed) {
                return existing
            }
            val key = if (existing != null && existing.path == file.path) {
                existing.key
            } else {
                replaced = existing?.key
                SpillKey.create(taskId, session)
            }
            // Pin before launching IO so a concurrent reap sees the slot as live.
            activeSpill = ActiveSpill(key, file.path, file)
            syncPinsLocked()
            val write = PanelDraftSpills.writeAsync(spillDir, key, file)
            ActiveSpill(key, file.path, file, write).also { activeSpill = it }
        }
        replaced?.let { PanelDraftSpills.deleteIfUnreferenced(spillDir, it) }
        return chosen
    }

    private fun clearActiveSpill() {
        val old = synchronized(lock) {
            val dropped = activeSpill ?: return
            activeSpill = null
            syncPinsLocked()
            dropped.key
        }
        PanelDraftSpills.deleteIfUnreferenced(spillDir, old)
    }

    fun attach(files: FilesController, terminals: TerminalController) {
        this.files = files
        this.terminals = terminals
        pendingTerminal?.let {
            terminals.restoreSelection(it)
            pendingTerminal = null
        }
        val open = files.state.value.open
        var startRestore: PendingSpill? = null
        var joinRestore: PendingSpill? = null
        var dropSpill: SpillKey? = null
        val handledSpill = synchronized(lock) {
            val spill = pendingSpill ?: return@synchronized false
            pendingSpill = null
            when {
                open == null -> {
                    inFlightRestore = spill
                    startRestore = spill
                }
                open.restoring && open.path == spill.path -> {
                    inFlightRestore = spill
                    joinRestore = spill
                }
                open.editing && open.path == spill.path -> activeSpill = ActiveSpill(spill.spillKey, spill.path)
                else -> dropSpill = spill.spillKey
            }
            syncPinsLocked()
            true
        }
        if (handledSpill) {
            dropSpill?.let { PanelDraftSpills.deleteIfUnreferenced(spillDir, it) }
            val restore = startRestore ?: joinRestore ?: return
            val finishRestore: () -> Unit = {
                val toDelete = synchronized(lock) {
                    inFlightRestore = null
                    val snap = if (!disposed) files.snapshot() else null
                    if (snap != null && snap.editing && snap.originalContent != null && snap.path == restore.path && activeSpill == null) {
                        activeSpill = ActiveSpill(restore.spillKey, restore.path)
                        syncPinsLocked()
                        null
                    } else {
                        syncPinsLocked()
                        restore.spillKey
                    }
                }
                if (toDelete != null) PanelDraftSpills.deleteIfUnreferenced(spillDir, toDelete)
            }
            if (startRestore != null) {
                files.restoreSpill(restore.path, load = { PanelDraftSpills.read(spillDir, restore.spillKey) }, onFinished = finishRestore)
            } else {
                files.onSpillRestoreFinished(finishRestore)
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
        if (session.sessionId.isEmpty()) return
        combine(
            files.state.map { state ->
                val open = state.open
                if (open != null && open.editing && open.view is FileView.Text) open.path to open.view else null
            }.distinctUntilChanged(),
            snapshotFlow { files.editor.text.toString() }.distinctUntilChanged(),
        ) { editing, text -> editing?.let { it to text } }.distinctUntilChanged().collectLatest { current ->
            if (current == null) {
                clearActiveSpill()
                return@collectLatest
            }
            delay(PanelDraftSpills.DEBOUNCE_MS)
            val snap = files.snapshot() ?: return@collectLatest
            if (!snap.editing || snap.originalContent == null) {
                clearActiveSpill()
                return@collectLatest
            }
            ensureSpilled(snap)
        }
    }

    /** Drops non-restore pins owned by this panel and deletes any spills no longer referenced anywhere. */
    fun dispose() {
        val dropped = synchronized(lock) {
            disposed = true
            val keys = listOfNotNull(activeSpill?.key, pendingSpill?.spillKey)
            activeSpill = null
            pendingSpill = null
            syncPinsLocked()
            keys
        }
        for (key in dropped) PanelDraftSpills.deleteIfUnreferenced(spillDir, key)
    }

    fun save(): SavedPanelEntry {
        val terminal = terminals?.savedSelection() ?: pendingTerminal
        val open = files?.state?.value?.open
        val activeRestore = synchronized(lock) {
            when {
                pendingSpill != null && open == null -> pendingSpill
                inFlightRestore != null && open?.restoring == true && open.path == inFlightRestore?.path -> inFlightRestore
                else -> null
            }
        }
        if (activeRestore != null) {
            return SavedPanelEntry(
                ArrayList(listOf(terminal.orEmpty(), activeRestore.path, "1", activeRestore.spillKey.fileName)),
                activeRestore.spillKey,
            )
        }
        val file = files?.snapshot() ?: pendingFile
        val chosen = if (file != null && file.editing && file.originalContent != null && session.sessionId.isNotEmpty()) {
            ensureSpilled(file)
        } else {
            clearActiveSpill()
            null
        }
        val values = ArrayList<String>().apply {
            add(terminal.orEmpty())
            if (file != null) {
                add(file.path)
                add(if (chosen != null) "1" else "0")
                add(chosen?.key?.fileName.orEmpty())
            }
        }
        return SavedPanelEntry(values, chosen?.key)
    }

    companion object {
        fun restore(
            saved: List<String>,
            spillDir: File,
            session: SessionKey,
            taskId: Int = 0,
        ): SessionPanelSaved {
            val terminal = saved.getOrNull(0)?.takeIf { it.isNotEmpty() }
            val path = saved.getOrNull(1)?.takeIf { it.isNotEmpty() }
                ?: return SessionPanelSaved(pendingTerminal = terminal, spillDir = spillDir, session = session, taskId = taskId)
            val editing = saved.getOrNull(2) == "1"
            val spillKey = saved.getOrNull(3)?.let(SpillKey::parse)
            return if (editing && spillKey != null) {
                SessionPanelSaved(pendingSpill = PendingSpill(path, spillKey), pendingTerminal = terminal, spillDir = spillDir, session = session, taskId = taskId)
            } else {
                SessionPanelSaved(pendingFile = SavedOpenFile(path, editing = false), pendingTerminal = terminal, spillDir = spillDir, session = session, taskId = taskId)
            }
        }
    }
}

/** Registers unsaved Files edits and terminal selection for this session on the Activity's spill tracker. */
@Composable
internal fun RememberSessionPanelSpill(controller: ChatController, files: FilesController, taskId: Int) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val spillDir = remember(context) { File(context.noBackupFilesDir, PANEL_DRAFTS_DIR) }
    val tracker = remember(activity, spillDir) {
        (activity as? ComponentActivity)?.let { ActivitySpillTracker.forActivity(it, spillDir) }
    }
    val session = controller.key
    // ActivitySpillTracker runs save only during onSaveInstanceState; rememberSaveable probes save() on mount.
    val savedPanel = remember(tracker, session, spillDir, taskId) {
        val restored = tracker?.peek(session)
        val saved = if (restored != null) {
            SessionPanelSaved.restore(restored, spillDir, session, taskId)
        } else {
            SessionPanelSaved(spillDir = spillDir, session = session, taskId = taskId)
        }
        tracker?.consume(session)
        saved
    }
    SideEffect { savedPanel.attach(files, controller.terminals) }
    if (tracker != null) {
        LaunchedEffect(savedPanel, files) { savedPanel.persistEdits(files) }
        DisposableEffect(tracker, session, savedPanel) {
            tracker.register(session, savedPanel)
            onDispose {
                tracker.unregister(session)
                savedPanel.dispose()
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
    placement: PanelPlacement,
    onAddPanel: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (PanelTab) -> Unit,
) {
    val shown = panel.shown ?: return
    val colors = FactoryTheme.colors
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
                PanelButton(R.drawable.ic_plus, stringResource(R.string.panel_add), onClick = onAddPanel)
                if (placement != PanelPlacement.Page) PanelButton(R.drawable.ic_panel_left, stringResource(R.string.panel_close), panel::close, mirrored = true)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
            Box(Modifier.fillMaxWidth().weight(1f)) { content(shown) }
        }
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
