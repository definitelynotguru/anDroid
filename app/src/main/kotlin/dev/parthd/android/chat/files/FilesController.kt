package dev.parthd.android.chat.files

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import dev.parthd.android.chat.SessionExit
import dev.parthd.android.chat.describe
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.GetFileContentParams
import dev.parthd.protocol.ListFilesParams
import dev.parthd.protocol.SearchFilesParams
import dev.parthd.protocol.WriteFileContentParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

sealed interface FileView {
    data object Loading : FileView

    /** [fingerprint] is the one the read returned, sent back as `baseFingerprint` on save. */
    data class Text(val content: String, val fingerprint: String?) : FileView

    data object Binary : FileView

    data object TooLarge : FileView

    data object Unreadable : FileView
}

@Serializable
data class SavedOpenFile(
    val path: String,
    val editing: Boolean,
    val originalContent: String? = null,
    val fingerprint: String? = null,
    val draft: String? = null,
)

data class OpenFile(
    val path: String,
    val view: FileView = FileView.Loading,
    val editing: Boolean = false,
    val saving: Boolean = false,
    /** A Reload's read is in flight. */
    val reloading: Boolean = false,
    /** The save met `-32006`: the file changed on disk after the edit started. */
    val conflict: Boolean = false,
    val saveError: String? = null,
    /** What a Reload found in place of text, such as [FileView.TooLarge]. The edit and the prompt stay. */
    val reloadFound: FileView? = null,
) {
    /** True while an edited draft is being read back from disk before the editor can show it. */
    val restoring: Boolean get() = editing && view == FileView.Loading
}

/**
 * A way out held by the unsaved-edit prompt: out of the session by [exit], or with a null [exit] only out of the editor.
 * It lives with the controller, so a rotation keeps it and a save that lands while no screen waits still lets the session go.
 * [failed] is the prompt's own Save not writing the edit. [go] lets the screen take [exit].
 */
data class PendingLeave(val exit: SessionExit?, val failed: Boolean = false, val go: Boolean = false)

private data class SearchAsk(val query: String, val showHidden: Boolean, val revision: Int)

private data class HiddenAsk(val show: Boolean, val revision: Int)

data class FilesState(
    val tree: FileTree? = null,
    val listFailed: Boolean = false,
    /** The daemon stopped the listing short; [totalFiles] is null when the daemon stopped without a full count. */
    val truncated: Boolean = false,
    val totalFiles: Int? = null,
    val shownFiles: Int = 0,
    val expanded: Set<String> = emptySet(),
    val query: String = "",
    /** Null while no answer for [query] has come. */
    val results: List<String>? = null,
    val searchFailed: Boolean = false,
    val open: OpenFile? = null,
    val offline: Boolean = true,
    /** Desktop's "Show hidden files", sent as `showHidden` on every listing and search. */
    val showHidden: Boolean = false,
    val leave: PendingLeave? = null,
)

/**
 * The Files tab of one session: its tree, search, and the file open in the viewer or editor.
 * Nothing is asked of the daemon until [show] first opens the tab. The tree loads each time the
 * tab opens, and again when the session reconnects while it shows or hidden files are turned on or off.
 */
class FilesController(
    private val sessionId: String,
    private val connection: () -> DaemonConnection,
    ready: Flow<Boolean>,
    private val scope: CoroutineScope,
    private val debug: DebugLog = DebugLog.None,
) {
    private val _state = MutableStateFlow(FilesState())
    val state: StateFlow<FilesState> = _state.asStateFlow()

    /** The edit in progress. It lives here, not in the screen, so a rotation keeps it. */
    val editor = TextFieldState()

    /** The search box, kept here for the same reason. */
    val searchField = TextFieldState()

    /**
     * Which opening of the tab shows, or null while it is hidden. A Boolean would let a quick leave and
     * return reach the collector as one unchanged value, since a StateFlow keeps only the latest.
     */
    private val shown = MutableStateFlow<Int?>(null)
    private var openings = 0

    /** Numbered for the same reason as [shown], so a search back to the last query or visibility still runs. */
    private val searches = MutableStateFlow(SearchAsk("", showHidden = false, revision = 0))

    /** Numbered for the same reason, so turning hidden files on and off before the tree reloads still reloads it. */
    private val hidden = MutableStateFlow(HiddenAsk(show = false, revision = 0))

    /** Folders listed on their own because the root listing was cut short, since [folders] last started. */
    private val listed = ConcurrentHashMap.newKeySet<String>()
    private var listing: Job? = null
    private var reading: Job? = null

    /** Parent of the folder listings for the current root listing, which [generation] numbers. */
    @Volatile private var folders = SupervisorJob(scope.coroutineContext[Job])
    private val generation = AtomicInteger()
    private val spillRestoreToken = AtomicInteger()
    private val spillRestoreListeners = mutableListOf<() -> Unit>()

    init {
        val connected = ready.distinctUntilChanged()
        scope.launch {
            connected.collect { ready ->
                _state.update { it.copy(offline = !ready) }
                if (ready) readAgain()
            }
        }
        scope.launch {
            combine(shown, connected, hidden) { opening, ready, hidden -> (opening to hidden).takeIf { opening != null && ready } }
                .distinctUntilChanged()
                .collect { if (it != null) loadTree() }
        }
        scope.launch {
            combine(searches, connected) { ask, ready -> ask.takeIf { ready } }
                .collectLatest { ask -> if (ask != null) runSearch(ask) }
        }
    }

    fun show(shown: Boolean) {
        this.shown.update { if (!shown) null else it ?: ++openings }
    }

    fun showHidden(show: Boolean) {
        if (hidden.value.show == show) return
        _state.update { it.copy(showHidden = show, results = null, searchFailed = false) }
        hidden.update { HiddenAsk(show, it.revision + 1) }
        searches.update { it.copy(showHidden = show, revision = it.revision + 1) }
    }

    /** Lists the tree again, and runs the current search again when it failed. */
    fun retry() {
        if (shown.value == null || _state.value.offline) return
        if (_state.value.searchFailed) {
            _state.update { it.copy(results = null, searchFailed = false) }
            searches.update { it.copy(revision = it.revision + 1) }
        }
        if (_state.value.listFailed) loadTree()
    }

    private fun loadTree() {
        listing?.cancel()
        restartFolders()
        _state.update { it.copy(listFailed = false) }
        val showHidden = hidden.value.show
        listing = scope.launch {
            try {
                val list = connection().call(DaemonMethods.ListFiles, ListFilesParams(sessionId, showHidden = showHidden))
                val tree = withContext(Dispatchers.Default) { FileTree(list.files) }
                restartFolders()
                _state.update {
                    it.copy(
                        tree = tree,
                        truncated = list.truncated,
                        totalFiles = list.totalFiles?.takeIf { total -> total > list.files.size },
                        shownFiles = list.files.size,
                    )
                }
                _state.value.expanded.forEach(::listFolder)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                record("list_files failed", e)
                _state.update { it.copy(listFailed = true) }
            }
        }
    }

    fun toggle(folder: String) {
        val opening = folder !in _state.value.expanded
        _state.update { it.copy(expanded = if (opening) it.expanded + folder else it.expanded - folder) }
        if (opening) listFolder(folder)
    }

    /** Drops the folder listings in flight, whose answers belong to the tree before. */
    private fun restartFolders() {
        folders.cancel()
        folders = SupervisorJob(scope.coroutineContext[Job])
        generation.incrementAndGet()
        listed.clear()
    }

    /** A cut-short root listing may hold only part of [folder], so it is listed on its own once. */
    private fun listFolder(folder: String) {
        if (!_state.value.truncated || !listed.add(folder)) return
        val listingOf = generation.get()
        val showHidden = hidden.value.show
        scope.launch(folders) {
            try {
                val list = connection().call(DaemonMethods.ListFiles, ListFilesParams(sessionId, showHidden = showHidden, path = folder))
                withContext(Dispatchers.Default) {
                    _state.update { if (generation.get() == listingOf) it.copy(tree = it.tree?.with(list.files)) else it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                listed.remove(folder)
                record("list_files for a folder failed", e)
            }
        }
    }

    fun search(query: String) {
        if (query == _state.value.query) return
        _state.update { it.copy(query = query, results = null, searchFailed = false) }
        searches.update { it.copy(query = query, revision = it.revision + 1) }
    }

    private suspend fun runSearch(ask: SearchAsk) {
        if (ask.query.isBlank()) return
        delay(SEARCH_DELAY_MS)
        val (files, failed) = try {
            connection().call(DaemonMethods.SearchFiles, SearchFilesParams(sessionId, ask.query, maxResults = SEARCH_LIMIT, showHidden = ask.showHidden)).files to false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            record("search_files failed", e)
            emptyList<String>() to true
        }
        // The state names its query before the revision moves on, so an answer checks both.
        _state.update { if (searches.value.revision == ask.revision && it.query == ask.query && it.showHidden == ask.showHidden) it.copy(results = files, searchFailed = failed) else it }
    }

    /** A folder result opens that folder in the tree; a file result opens the file. */
    fun pick(result: String) {
        if (!result.endsWith('/')) return open(result)
        val folders = foldersTo(result)
        searchField.clearText()
        search("")
        _state.update { it.copy(expanded = it.expanded + folders) }
        folders.forEach(::listFolder)
    }

    fun open(path: String) {
        cancelSpillRestore()
        _state.update { it.copy(open = OpenFile(path)) }
        read(path, keepEditing = false)
    }

    /** Captures the open file and any unsaved edit for process-death state saving. */
    fun snapshot(): SavedOpenFile? {
        val open = _state.value.open ?: return null
        val view = open.view as? FileView.Text
        if (open.editing && view != null) {
            val text = editor.text.toString()
            val draft = text.takeIf { it != view.content }
            return SavedOpenFile(open.path, editing = true, originalContent = view.content, fingerprint = view.fingerprint, draft = draft)
        }
        return SavedOpenFile(open.path, editing = false)
    }

    /** Restores a file saved before process death when this controller has none open yet. */
    fun restore(saved: SavedOpenFile) {
        if (_state.value.open != null) return
        if (saved.editing && saved.originalContent != null) {
            editor.replaceWith(saved.draft ?: saved.originalContent)
            _state.update {
                if (it.open != null) it
                else it.copy(open = OpenFile(saved.path, view = FileView.Text(saved.originalContent, saved.fingerprint), editing = true))
            }
        } else if (_state.value.offline) {
            _state.update { if (it.open != null) it else it.copy(open = OpenFile(saved.path)) }
        } else {
            open(saved.path)
        }
    }

    /** Restores an edited file from a spill loaded off the main thread when no file is open yet. */
    internal fun restoreSpill(path: String, load: suspend () -> SavedOpenFile?, onFinished: () -> Unit) {
        if (_state.value.open != null) {
            onFinished()
            return
        }
        val token = spillRestoreToken.incrementAndGet()
        synchronized(spillRestoreListeners) { spillRestoreListeners += onFinished }
        _state.update { if (it.open != null) it else it.copy(open = OpenFile(path, editing = true)) }
        reading?.cancel()
        reading = scope.launch {
            try {
                val saved = load()
                if (spillRestoreToken.get() != token) return@launch
                if (saved != null && saved.editing && saved.originalContent != null && saved.path == path) {
                    withContext(Dispatchers.Main.immediate) {
                        if (spillRestoreToken.get() != token) return@withContext
                        editor.replaceWith(saved.draft ?: saved.originalContent)
                        _state.update {
                            if (it.open?.path != path || !it.open.restoring) it
                            else it.copy(open = OpenFile(saved.path, view = FileView.Text(saved.originalContent, saved.fingerprint), editing = true))
                        }
                        settleLeave()
                    }
                } else {
                    _state.update {
                        if (it.open?.path != path || !it.open.restoring) it
                        else it.copy(open = OpenFile(path, editing = false))
                    }
                    settleLeave()
                    if (!_state.value.offline && _state.value.open?.path == path) {
                        reading = null
                        read(path, keepEditing = false)
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    val listeners = synchronized(spillRestoreListeners) {
                        spillRestoreListeners.toList().also { spillRestoreListeners.clear() }
                    }
                    listeners.forEach { it() }
                }
            }
        }
    }

    internal fun onSpillRestoreFinished(listener: () -> Unit) {
        val runNow = synchronized(spillRestoreListeners) {
            if (_state.value.open?.restoring == true) {
                spillRestoreListeners += listener
                false
            } else {
                true
            }
        }
        if (runNow) listener()
    }

    private fun cancelSpillRestore() {
        spillRestoreToken.incrementAndGet()
    }

    fun close() {
        cancelSpillRestore()
        reading?.cancel()
        _state.update { it.copy(open = null) }
        settleLeave()
    }

    /** After a reconnect, a file shown but not edited is read again when its read never landed. */
    private fun readAgain() {
        val open = _state.value.open ?: return
        if (!open.editing && (open.view == FileView.Unreadable || open.view == FileView.Loading)) read(open.path, keepEditing = false)
    }

    private fun read(path: String, keepEditing: Boolean) {
        reading?.cancel()
        reading = scope.launch {
            val view = try {
                fetch(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                record("get_workspace_file_content failed", e)
                FileView.Unreadable
            }
            val keep = keepEditing && _state.value.open?.let { it.path == path && it.editing } == true
            if (keep && view !is FileView.Text) {
                // The edit keeps its last text view, so Overwrite can still write it.
                updateOpen(path) { it.copy(reloading = false, reloadFound = view) }
                return@launch
            }
            // The field belongs to the UI thread, which a click's own edits run on.
            if (keep) withContext(Dispatchers.Main.immediate) { editor.replaceWith((view as FileView.Text).content) }
            updateOpen(path) { it.copy(view = view, editing = keep, reloading = false, conflict = false, saveError = null, reloadFound = null) }
            settleLeave()
        }
    }

    private fun updateOpen(path: String, change: (OpenFile) -> OpenFile) =
        _state.update { state -> state.open?.takeIf { it.path == path }?.let { state.copy(open = change(it)) } ?: state }

    /** The size comes first, so a file too large to show is never downloaded. */
    private suspend fun fetch(path: String): FileView {
        val meta = connection().call(DaemonMethods.GetWorkspaceFileContent, GetFileContentParams(sessionId, path, metadataOnly = true))
        if (meta.isBinary) return FileView.Binary
        if (meta.byteLength > MAX_PREVIEW_BYTES) return FileView.TooLarge
        val file = connection().call(DaemonMethods.GetWorkspaceFileContent, GetFileContentParams(sessionId, path))
        return when {
            file.isBinary -> FileView.Binary
            // The file may have grown since the size was asked.
            maxOf(file.byteLength, file.content.length.toLong()) > MAX_PREVIEW_BYTES -> FileView.TooLarge
            else -> FileView.Text(file.content, file.fingerprint)
        }
    }

    /** Starts the edit with the cursor at the start of [line], the viewer's top line in view. */
    fun edit(line: Int = 0) {
        val open = _state.value.open ?: return
        val view = open.view as? FileView.Text ?: return
        editor.edit {
            replace(0, length, view.content)
            placeCursorBeforeCharAt(lineStart(view.content, line))
        }
        _state.update { it.copy(open = open.copy(editing = true, conflict = false, saveError = null, reloadFound = null)) }
    }

    /** Writes the edit with the fingerprint of the read it started from. */
    fun save() {
        write(withBase = true)
    }

    /** After a conflict, writes the edit over whatever the file holds now. */
    fun overwrite() {
        write(withBase = false)
    }

    /** An edit whose text differs from the read it started from. */
    fun hasUnsavedEdit(): Boolean {
        val open = _state.value.open ?: return false
        val view = open.view as? FileView.Text ?: return false
        return open.editing && editor.text.toString() != view.content
    }

    /**
     * True when [exit] may go now. Otherwise the prompt holds it, and a newer request replaces it, until
     * [stay], [discardAndLeave], or the edit is saved or left with nothing to save.
     */
    fun requestLeave(exit: SessionExit): Boolean = hold(exit)

    /** Cancel or Back in the editor: returns to the viewer, asking first when the buffer differs from the file. */
    fun closeEditor() {
        if (hold(null)) discardAndLeave()
    }

    private fun hold(exit: SessionExit?): Boolean {
        if (!hasUnsavedEdit() && _state.value.open?.restoring != true) return true
        _state.update { it.copy(leave = PendingLeave(exit)) }
        // A save or spill restore may have landed between the check and the update.
        settleLeave()
        return false
    }

    fun stay() = _state.update { it.copy(leave = null) }

    /** Drops the edit, which lets the held way out go. While a save waits, the edit stays and so does the prompt. */
    fun discardAndLeave() {
        val wasRestoring = _state.value.open?.restoring == true
        if (wasRestoring) {
            cancelSpillRestore()
            reading?.cancel()
        }
        var reloadPath: String? = null
        _state.update { state ->
            val open = state.open?.takeUnless { it.saving } ?: return@update state
            if (wasRestoring && open.view == FileView.Loading) reloadPath = open.path
            state.copy(open = open.copy(editing = false, reloading = false, conflict = false, saveError = null, reloadFound = null))
        }
        settleLeave()
        val path = reloadPath
        if (path != null && !_state.value.offline && _state.value.open?.path == path && _state.value.open?.editing == false) {
            read(path, keepEditing = false)
        }
    }

    /** Writes the edit like [save]; the held way out goes once it lands. */
    fun saveAndLeave() {
        _state.update { state -> state.leave?.let { state.copy(leave = it.copy(failed = false)) } ?: state }
        if (!write(withBase = true)) settleLeave(saveFailed = true)
    }

    /** The held way out of the session once it may go, handed out once. */
    fun takeLeave(): SessionExit? {
        while (true) {
            val state = _state.value
            val leave = state.leave?.takeIf { it.go } ?: return null
            if (_state.compareAndSet(state, state.copy(leave = null))) return leave.exit
        }
    }

    /** Lets a held way out go once nothing is left to save. */
    private fun settleLeave(saveFailed: Boolean = false) {
        val clean = !hasUnsavedEdit() && _state.value.open?.restoring != true
        _state.update { state ->
            val leave = state.leave?.takeUnless { it.go } ?: return@update state
            when {
                clean && leave.exit == null -> state.copy(leave = null, open = state.open?.copy(editing = false, conflict = false, saveError = null, reloadFound = null))
                clean -> state.copy(leave = leave.copy(go = true))
                saveFailed -> state.copy(leave = leave.copy(failed = true))
                else -> state
            }
        }
    }

    /** After a conflict, puts the file on disk in the field. */
    fun reload() {
        val open = _state.value.open ?: return
        if (_state.value.offline || !open.editing || open.saving || open.reloading) return
        updateOpen(open.path) { it.copy(reloading = true) }
        read(open.path, keepEditing = true)
    }

    /** False when the edit cannot be written now. A held way out learns whether the write landed, whichever Save started it. */
    private fun write(withBase: Boolean): Boolean {
        val current = _state.value
        val open = current.open ?: return false
        val view = open.view as? FileView.Text ?: return false
        if (!open.editing || open.saving || open.reloading || current.offline) return false
        val text = editor.text.toString()
        _state.update { it.copy(open = open.copy(saving = true, saveError = null)) }
        scope.launch {
            val failed = try {
                val base = view.fingerprint.takeIf { withBase }
                val result = connection().call(DaemonMethods.WriteWorkspaceFileContent, WriteFileContentParams(sessionId, open.path, text, base))
                updateOpen(open.path) { it.copy(view = FileView.Text(text, result.fingerprint), editing = false, saving = false, conflict = false, reloadFound = null) }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                record("write_workspace_file_content failed", e)
                val conflict = e is DaemonError && e.code == DaemonError.CONFLICT
                updateOpen(open.path) { if (conflict) it.copy(saving = false, conflict = true) else it.copy(saving = false, saveError = describe(e)) }
                true
            }
            settleLeave(saveFailed = failed)
        }
        return true
    }

    private fun record(message: String, e: Exception) =
        debug.record(Category.Sessions, message, data = buildJsonObject { put("message", describe(e)) }, error = e)

    private fun TextFieldState.replaceWith(text: String) = edit {
        replace(0, length, text)
        placeCursorBeforeCharAt(0)
    }

    private fun lineStart(text: String, line: Int): Int {
        var at = 0
        repeat(line) {
            val next = text.indexOf('\n', at)
            if (next < 0) return at
            at = next + 1
        }
        return at
    }

    companion object {
        /** Desktop's search delay and result count. */
        const val SEARCH_DELAY_MS = 250L
        const val SEARCH_LIMIT = 200

        /** Larger files read "This file is too large to preview" instead of loading into the phone. */
        const val MAX_PREVIEW_BYTES = 1_000_000L
    }
}
