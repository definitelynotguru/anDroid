package dev.parthd.android.chat.files

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

sealed interface FileView {
    data object Loading : FileView

    /** [fingerprint] is the one the read returned, sent back as `baseFingerprint` on save. */
    data class Text(val content: String, val fingerprint: String?) : FileView

    data object Binary : FileView

    data object TooLarge : FileView

    data object Unreadable : FileView
}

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
)

data class FilesState(
    val tree: FileTree? = null,
    val listFailed: Boolean = false,
    /** The daemon stopped the listing short; [totalFiles] is how many there are. */
    val truncated: Boolean = false,
    val totalFiles: Int = 0,
    val shownFiles: Int = 0,
    val expanded: Set<String> = emptySet(),
    val query: String = "",
    /** Null while no answer for [query] has come. */
    val results: List<String>? = null,
    val searchFailed: Boolean = false,
    val open: OpenFile? = null,
    val offline: Boolean = true,
)

/**
 * The Files tab of one session: its tree, search, and the file open in the viewer or editor.
 * Nothing is asked of the daemon until [show] first opens the tab. The tree loads each time the
 * tab opens, and again when the session reconnects while it shows.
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

    private val shown = MutableStateFlow(false)
    private val queries = MutableStateFlow("")

    /** Folders listed on their own because the root listing was cut short. */
    private val listed = ConcurrentHashMap.newKeySet<String>()
    private var listing: Job? = null
    private var reading: Job? = null

    init {
        scope.launch { ready.collect { ready -> _state.update { it.copy(offline = !ready) } } }
        scope.launch {
            combine(shown, ready) { shown, ready -> shown && ready }
                .distinctUntilChanged()
                .collect { if (it) loadTree() }
        }
        scope.launch { queries.collectLatest(::runSearch) }
    }

    fun show(shown: Boolean) {
        this.shown.value = shown
    }

    private fun loadTree() {
        listing?.cancel()
        _state.update { it.copy(listFailed = false) }
        listing = scope.launch {
            try {
                val list = connection().call(DaemonMethods.ListFiles, ListFilesParams(sessionId))
                val tree = withContext(Dispatchers.Default) { FileTree(list.files) }
                listed.clear()
                _state.update {
                    it.copy(tree = tree, truncated = list.truncated, totalFiles = list.totalFiles ?: list.files.size, shownFiles = list.files.size)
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

    /** A cut-short root listing may hold only part of [folder], so it is listed on its own once. */
    private fun listFolder(folder: String) {
        if (!_state.value.truncated || !listed.add(folder)) return
        scope.launch {
            try {
                val list = connection().call(DaemonMethods.ListFiles, ListFilesParams(sessionId, path = folder))
                withContext(Dispatchers.Default) { _state.update { it.copy(tree = it.tree?.with(list.files)) } }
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
        queries.value = query
    }

    private suspend fun runSearch(query: String) {
        if (query.isBlank()) return
        delay(SEARCH_DELAY_MS)
        val (files, failed) = try {
            connection().call(DaemonMethods.SearchFiles, SearchFilesParams(sessionId, query, maxResults = SEARCH_LIMIT)).files to false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            record("search_files failed", e)
            emptyList<String>() to true
        }
        _state.update { if (it.query == query) it.copy(results = files, searchFailed = failed) else it }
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
        _state.update { it.copy(open = OpenFile(path)) }
        read(path, keepEditing = false)
    }

    fun close() {
        reading?.cancel()
        _state.update { it.copy(open = null) }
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
        return if (file.isBinary) FileView.Binary else FileView.Text(file.content, file.fingerprint)
    }

    fun edit() {
        val open = _state.value.open ?: return
        val view = open.view as? FileView.Text ?: return
        editor.replaceWith(view.content)
        _state.update { it.copy(open = open.copy(editing = true, conflict = false, saveError = null, reloadFound = null)) }
    }

    /** Waits out a save, whose answer may still need the edit. */
    fun cancelEdit() = _state.update { state ->
        val open = state.open?.takeUnless { it.saving } ?: return@update state
        state.copy(open = open.copy(editing = false, reloading = false, conflict = false, saveError = null, reloadFound = null))
    }

    /** Writes the edit with the fingerprint of the read it started from. */
    fun save() = write(withBase = true)

    /** After a conflict, writes the edit over whatever the file holds now. */
    fun overwrite() = write(withBase = false)

    /** After a conflict, puts the file on disk in the field. */
    fun reload() {
        val open = _state.value.open ?: return
        if (_state.value.offline || !open.editing || open.saving || open.reloading) return
        updateOpen(open.path) { it.copy(reloading = true) }
        read(open.path, keepEditing = true)
    }

    private fun write(withBase: Boolean) {
        val current = _state.value
        val open = current.open ?: return
        val view = open.view as? FileView.Text ?: return
        if (!open.editing || open.saving || open.reloading || current.offline) return
        val text = editor.text.toString()
        _state.update { it.copy(open = open.copy(saving = true, saveError = null)) }
        scope.launch {
            val change = try {
                val base = view.fingerprint.takeIf { withBase }
                val result = connection().call(DaemonMethods.WriteWorkspaceFileContent, WriteFileContentParams(sessionId, open.path, text, base))
                fun(file: OpenFile) = file.copy(view = FileView.Text(text, result.fingerprint), editing = false, saving = false, conflict = false, reloadFound = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                record("write_workspace_file_content failed", e)
                val conflict = e is DaemonError && e.code == DaemonError.CONFLICT
                fun(file: OpenFile) = if (conflict) file.copy(saving = false, conflict = true) else file.copy(saving = false, saveError = describe(e))
            }
            updateOpen(open.path, change)
        }
    }

    private fun record(message: String, e: Exception) =
        debug.record(Category.Sessions, message, data = buildJsonObject { put("message", describe(e)) }, error = e)

    private fun TextFieldState.replaceWith(text: String) = edit {
        replace(0, length, text)
        placeCursorBeforeCharAt(0)
    }

    companion object {
        /** Desktop's search delay and result count. */
        const val SEARCH_DELAY_MS = 250L
        const val SEARCH_LIMIT = 200

        /** Larger files read "This file is too large to preview" instead of loading into the phone. */
        const val MAX_PREVIEW_BYTES = 1_000_000L
    }
}
