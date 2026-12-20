package dev.parthd.android.chat.files

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import dev.parthd.android.Fenced
import dev.parthd.android.FencedJob
import dev.parthd.android.LatestQuery
import dev.parthd.android.Loadable
import dev.parthd.android.dataOrNull
import dev.parthd.android.chat.SessionExit
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethod
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.GetFileContentParams
import dev.parthd.protocol.ListFilesParams
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.SearchFilesParams
import dev.parthd.protocol.WriteFileContentParams
import dev.parthd.protocol.runRpcOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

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

private data class HiddenAsk(val show: Boolean, val revision: Int)

private class FolderBatch(
    val ticket: Fenced.Ticket<TreeSlice>,
    val scope: CoroutineScope,
    val showHidden: Boolean,
    val listed: MutableSet<String> = ConcurrentHashMap.newKeySet(),
)

private data class TreeSlice(
    val listing: Loadable<TreeListing> = Loadable.Loading,
    val folders: FolderBatch? = null,
)

private data class SearchSlice(
    val query: String = "",
    val showHidden: Boolean = false,
    val results: Loadable<List<String>> = Loadable.Loading,
)

private data class UiSlice(
    val expanded: Set<String> = emptySet(),
    val offline: Boolean = true,
    val leave: PendingLeave? = null,
    val cwd: String? = null,
)

data class TreeListing(
    val tree: FileTree,
    /** The daemon stopped the listing short; [totalFiles] is null when the daemon stopped without a full count. */
    val truncated: Boolean = false,
    val totalFiles: Int? = null,
    val shownFiles: Int = tree.files.size,
)

data class FilesState(
    val listing: Loadable<TreeListing> = Loadable.Offline(),
    val expanded: Set<String> = emptySet(),
    val query: String = "",
    val search: Loadable<List<String>> = Loadable.Offline(),
    val open: OpenFile? = null,
    val offline: Boolean = true,
    /** Desktop's "Show hidden files", sent as `showHidden` on every listing and search. */
    val showHidden: Boolean = false,
    val leave: PendingLeave? = null,
    val cwd: String? = null,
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
    folder: Flow<String?> = emptyFlow(),
) {
    private val tree = LatestQuery(scope, TreeSlice()) { publish() }
    private val search = Fenced(SearchSlice()) { publish() }
    private val open = Fenced<OpenFile?>(null) { publish() }
    private val ui = AtomicReference(UiSlice())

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

    /** Numbered for the same reason, so turning hidden files on and off before the tree reloads still reloads it. */
    private val hidden = MutableStateFlow(HiddenAsk(show = false, revision = 0))

    private val openJob = FencedJob()
    private val spillRestoreListeners = mutableListOf<() -> Unit>()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            folder.map { it?.takeIf(String::isNotBlank) }.distinctUntilChanged().collect { dir ->
                updateUi { it.copy(cwd = dir) }
            }
        }
        val connected = ready.distinctUntilChanged()
        scope.launch {
            connected.collect { ready ->
                updateUi { it.copy(offline = !ready) }
                if (ready) readAgain()
            }
        }
        scope.launch {
            combine(shown, connected, hidden) { opening, ready, hidden -> (opening to hidden).takeIf { opening != null && ready } }
                .distinctUntilChanged()
                .collect { if (it != null) loadTree() }
        }
        scope.launch {
            combine(search.tickets, connected) { ticket, ready -> ticket.takeIf { ready } }
                .collectLatest { ticket ->
                    if (ticket != null) {
                        val current = search.value
                        if (ticket.isCurrent && current.query.isNotBlank()) {
                            runSearch(current.query, current.showHidden, ticket)
                        }
                    }
                }
        }
    }

    private fun newFolderScope() = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    private fun <T> Loadable<T>.withConnectivity(offline: Boolean): Loadable<T> = when {
        !offline -> this
        this is Loadable.Content && refreshError == null -> Loadable.Offline(cached = data)
        this is Loadable.Offline -> this
        else -> Loadable.Offline()
    }

    private fun currentState(): FilesState {
        val t = tree.value
        val s = search.value
        val u = ui.get()
        return FilesState(
            listing = t.listing.withConnectivity(u.offline),
            expanded = u.expanded,
            query = s.query,
            search = s.results.withConnectivity(u.offline),
            open = open.value,
            offline = u.offline,
            showHidden = s.showHidden,
            leave = u.leave,
            cwd = u.cwd,
        )
    }

    private fun publish() {
        _state.update { currentState() }
    }

    private fun updateUi(transform: (UiSlice) -> UiSlice) {
        ui.updateAndGet(transform)
        publish()
    }

    fun show(shown: Boolean) {
        this.shown.update { if (!shown) null else it ?: ++openings }
    }

    fun showHidden(show: Boolean) {
        if (hidden.value.show == show) return
        search.begin { it.copy(showHidden = show, results = Loadable.Loading) }
        hidden.update { HiddenAsk(show, it.revision + 1) }
    }

    /** Lists the tree again, and runs the current search again when it failed. */
    fun retry() {
        if (shown.value == null || ui.get().offline) return
        if (search.value.results is Loadable.Failed) {
            search.begin { it.copy(results = Loadable.Loading) }
        }
        val listing = tree.value.listing
        if (listing is Loadable.Failed || (listing is Loadable.Content && listing.refreshError != null)) {
            loadTree()
        }
    }

    private fun loadTree() {
        val showHidden = hidden.value.show
        var replacedOnStart: FolderBatch? = null
        tree.run(
            onStart = {
                replacedOnStart = it.folders
                val next = when (val cur = it.listing) {
                    is Loadable.Content -> cur.copy(refreshing = true, refreshError = null)
                    is Loadable.Offline -> cur.cached?.let { cached -> Loadable.Content(cached, refreshing = true) } ?: Loadable.Loading
                    Loadable.Loading, is Loadable.Failed -> Loadable.Loading
                }
                TreeSlice(listing = next, folders = null)
            },
        ) { ticket ->
            when (val outcome = callOutcome(DaemonMethods.ListFiles, ListFilesParams(sessionId, showHidden = showHidden))) {
                is RpcOutcome.Ok -> {
                    val list = outcome.value
                    val built = withContext(Dispatchers.Default) { FileTree(list.files) }
                    val listing = TreeListing(
                        tree = built,
                        truncated = list.truncated,
                        totalFiles = list.totalFiles?.takeIf { total -> total > list.files.size },
                        shownFiles = list.files.size,
                    )
                    var committedFolders: FolderBatch? = null
                    var replacedOnCommit: FolderBatch? = null
                    val committed = ticket.commit {
                        val nextFolders = FolderBatch(ticket, newFolderScope(), showHidden)
                        committedFolders = nextFolders
                        replacedOnCommit = it.folders
                        TreeSlice(listing = Loadable.Content(listing), folders = nextFolders)
                    }
                    if (!committed) return@run
                    replacedOnCommit?.scope?.cancel()
                    val batch = committedFolders!!
                    ui.get().expanded.forEach { listFolder(it, batch) }
                }
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    recordOutcome("list_files failed", outcome)
                    val message = outcome.describeFailure()
                    ticket.commit { slice ->
                        val next = when (val cur = slice.listing) {
                            is Loadable.Content -> cur.copy(refreshing = false, refreshError = message)
                            is Loadable.Offline -> cur.cached?.let { Loadable.Content(it, refreshing = false, refreshError = message) } ?: Loadable.Failed(message)
                            Loadable.Loading, is Loadable.Failed -> Loadable.Failed(message)
                        }
                        TreeSlice(listing = next, folders = null)
                    }
                }
            }
        }
        replacedOnStart?.scope?.cancel()
    }

    fun toggle(folder: String) {
        val opening = folder !in ui.get().expanded
        updateUi { it.copy(expanded = if (opening) it.expanded + folder else it.expanded - folder) }
        if (opening) listFolder(folder)
    }

    /** A cut-short root listing may hold only part of [folder], so it is listed on its own once. */
    private fun listFolder(folder: String, batch: FolderBatch? = tree.value.folders) {
        val current = batch ?: return
        if (tree.value.listing.dataOrNull?.truncated != true || !current.ticket.isCurrent || !current.listed.add(folder)) return
        current.scope.launch {
            when (val outcome = callOutcome(DaemonMethods.ListFiles, ListFilesParams(sessionId, showHidden = current.showHidden, path = folder))) {
                is RpcOutcome.Ok -> {
                    val files = outcome.value.files
                    withContext(Dispatchers.Default) {
                        current.ticket.commit { slice ->
                            val content = slice.listing as? Loadable.Content ?: return@commit slice
                            slice.copy(listing = content.copy(data = content.data.copy(tree = content.data.tree.with(files))))
                        }
                    }
                }
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    current.listed.remove(folder)
                    recordOutcome("list_files for a folder failed", outcome)
                }
            }
        }
    }

    fun search(query: String) {
        if (query == search.value.query) return
        search.begin { it.copy(query = query, results = Loadable.Loading) }
    }

    private suspend fun runSearch(query: String, showHidden: Boolean, ticket: Fenced.Ticket<SearchSlice>) {
        if (!ticket.isCurrent || query.isBlank()) return
        delay(SEARCH_DELAY_MS)
        val next: Loadable<List<String>> = when (
            val outcome = callOutcome(DaemonMethods.SearchFiles, SearchFilesParams(sessionId, query, maxResults = SEARCH_LIMIT, showHidden = showHidden))
        ) {
            is RpcOutcome.Ok -> Loadable.Content(outcome.value.files)
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                recordOutcome("search_files failed", outcome)
                Loadable.Failed(null)
            }
        }
        ticket.commit { it.copy(results = next) }
    }

    /** A folder result opens that folder in the tree; a file result opens the file. */
    fun pick(result: String) {
        if (!result.endsWith('/')) return open(result)
        val folders = foldersTo(result)
        searchField.clearText()
        search("")
        updateUi { it.copy(expanded = it.expanded + folders) }
        folders.forEach(::listFolder)
    }

    fun open(path: String) {
        val ticket = open.begin { OpenFile(path) }
        read(path, keepEditing = false, ticket = ticket)
    }

    /** Captures the open file and any unsaved edit for process-death state saving. */
    fun snapshot(): SavedOpenFile? {
        val current = open.value ?: return null
        val view = current.view as? FileView.Text
        if (current.editing && view != null) {
            val text = editor.text.toString()
            val draft = text.takeIf { it != view.content }
            return SavedOpenFile(current.path, editing = true, originalContent = view.content, fingerprint = view.fingerprint, draft = draft)
        }
        return SavedOpenFile(current.path, editing = false)
    }

    /** Restores a file saved before process death when this controller has none open yet. */
    fun restore(saved: SavedOpenFile) {
        if (open.value != null) return
        if (saved.editing && saved.originalContent != null) {
            open.beginIf({ it == null }) {
                editor.replaceWith(saved.draft ?: saved.originalContent)
                OpenFile(saved.path, view = FileView.Text(saved.originalContent, saved.fingerprint), editing = true)
            }
        } else if (ui.get().offline) {
            open.beginIf({ it == null }) { OpenFile(saved.path) }
        } else {
            open(saved.path)
        }
    }

    /** Restores an edited file from a spill loaded off the main thread when no file is open yet. */
    internal fun restoreSpill(path: String, load: suspend () -> SavedOpenFile?, onFinished: () -> Unit) {
        val ticket = open.beginIf({ it == null }) { OpenFile(path, editing = true) }
        if (ticket == null) {
            onFinished()
            return
        }
        synchronized(spillRestoreListeners) { spillRestoreListeners += onFinished }
        scope.launch {
            try {
                val saved = load()
                if (!ticket.isCurrent) return@launch
                if (saved != null && saved.editing && saved.originalContent != null && saved.path == path) {
                    withContext(Dispatchers.Main.immediate) {
                        val committed = ticket.commit {
                            editor.replaceWith(saved.draft ?: saved.originalContent)
                            OpenFile(saved.path, view = FileView.Text(saved.originalContent, saved.fingerprint), editing = true)
                        }
                        if (committed) settleLeave()
                    }
                } else {
                    if (ticket.commit { OpenFile(path, editing = false) }) {
                        settleLeave()
                        if (!ui.get().offline) {
                            read(path, keepEditing = false, ticket = ticket)
                        }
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
            if (open.value?.restoring == true) {
                spillRestoreListeners += listener
                false
            } else {
                true
            }
        }
        if (runNow) listener()
    }

    fun close() {
        open.invalidate { null }
        openJob.cancelStale()
        settleLeave()
    }

    /** After a reconnect, a file shown but not edited is read again when its read never landed. */
    private fun readAgain() {
        val current = open.value ?: return
        if (!current.editing && (current.view == FileView.Unreadable || current.view == FileView.Loading)) {
            val ticket = open.beginIf({ it != null && it.path == current.path && !it.editing && (it.view == FileView.Unreadable || it.view == FileView.Loading) }) { it } ?: return
            read(current.path, keepEditing = false, ticket = ticket)
        }
    }

    private fun read(path: String, keepEditing: Boolean, ticket: Fenced.Ticket<OpenFile?>) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val view = fetch(path)
            if (!ticket.isCurrent) return@launch
            if (keepEditing && view !is FileView.Text) {
                // The edit keeps its last text view, so Overwrite can still write it.
                ticket.commit {
                    if (it != null && it.path == path && it.editing) it.copy(reloading = false, reloadFound = view) else it
                }
                return@launch
            }
            if (keepEditing) {
                // The field belongs to the UI thread, which a click's own edits run on.
                withContext(Dispatchers.Main.immediate) {
                    val committed = ticket.commit {
                        if (it != null && it.path == path && it.editing) {
                            editor.replaceWith((view as FileView.Text).content)
                            it.copy(view = view, editing = true, reloading = false, conflict = false, saveError = null, reloadFound = null)
                        } else {
                            it
                        }
                    }
                    if (committed) settleLeave()
                }
            } else {
                if (ticket.commit { it?.copy(view = view, editing = false, reloading = false, conflict = false, saveError = null, reloadFound = null) }) {
                    settleLeave()
                }
            }
        }
        openJob.start(ticket, job)
    }

    /** The size comes first, so a file too large to show is never downloaded. */
    private suspend fun fetch(path: String): FileView {
        val meta = when (val outcome = callOutcome(DaemonMethods.GetWorkspaceFileContent, GetFileContentParams(sessionId, path, metadataOnly = true))) {
            is RpcOutcome.Ok -> outcome.value
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                recordOutcome("get_workspace_file_content failed", outcome)
                return FileView.Unreadable
            }
        }
        if (meta.isBinary) return FileView.Binary
        if (meta.byteLength > MAX_PREVIEW_BYTES) return FileView.TooLarge
        val file = when (val outcome = callOutcome(DaemonMethods.GetWorkspaceFileContent, GetFileContentParams(sessionId, path))) {
            is RpcOutcome.Ok -> outcome.value
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                recordOutcome("get_workspace_file_content failed", outcome)
                return FileView.Unreadable
            }
        }
        return when {
            file.isBinary -> FileView.Binary
            // The file may have grown since the size was asked.
            maxOf(file.byteLength, file.content.length.toLong()) > MAX_PREVIEW_BYTES -> FileView.TooLarge
            else -> FileView.Text(file.content, file.fingerprint)
        }
    }

    /** Starts the edit with the cursor at the start of [line], the viewer's top line in view. */
    fun edit(line: Int = 0) {
        val current = open.value ?: return
        val view = current.view as? FileView.Text ?: return
        editor.edit {
            replace(0, length, view.content)
            placeCursorBeforeCharAt(lineStart(view.content, line))
        }
        if (open.beginIf({ it != null && it.path == current.path && it.view == view }) {
                it!!.copy(editing = true, conflict = false, saveError = null, reloadFound = null)
            } != null
        ) {
            openJob.cancelStale()
        }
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
        val current = open.value ?: return false
        val view = current.view as? FileView.Text ?: return false
        return current.editing && editor.text.toString() != view.content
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
        if (!hasUnsavedEdit() && open.value?.restoring != true) return true
        updateUi { it.copy(leave = PendingLeave(exit)) }
        // A save or spill restore may have landed between the check and the update.
        settleLeave()
        return false
    }

    fun stay() = updateUi { it.copy(leave = null) }

    /** Drops the edit, which lets the held way out go. While a save waits, the edit stays and so does the prompt. */
    fun discardAndLeave() {
        var reloadPath: String? = null
        val ticket = open.beginIf({ it != null && !it.saving }) { current ->
            val existing = current!!
            if (existing.restoring) reloadPath = existing.path
            existing.copy(editing = false, reloading = false, conflict = false, saveError = null, reloadFound = null)
        }
        if (ticket != null) openJob.cancelStale()
        settleLeave()
        val path = reloadPath
        if (ticket != null && path != null && !ui.get().offline) {
            read(path, keepEditing = false, ticket = ticket)
        }
    }

    /** Writes the edit like [save]; the held way out goes once it lands. */
    fun saveAndLeave() {
        updateUi { state -> state.leave?.let { state.copy(leave = it.copy(failed = false)) } ?: state }
        if (!write(withBase = true)) settleLeave(saveFailed = true)
    }

    /** The held way out of the session once it may go, handed out once. */
    fun takeLeave(): SessionExit? {
        while (true) {
            val current = ui.get()
            val leave = current.leave?.takeIf { it.go } ?: return null
            if (ui.compareAndSet(current, current.copy(leave = null))) {
                publish()
                return leave.exit
            }
        }
    }

    /** Lets a held way out go once nothing is left to save. */
    private fun settleLeave(saveFailed: Boolean = false) {
        val clean = !hasUnsavedEdit() && open.value?.restoring != true
        var exitEditor = false
        while (true) {
            val current = ui.get()
            val leave = current.leave?.takeUnless { it.go } ?: break
            val (next, closeEdit) = when {
                clean && leave.exit == null -> current.copy(leave = null) to true
                clean -> current.copy(leave = leave.copy(go = true)) to false
                saveFailed -> current.copy(leave = leave.copy(failed = true)) to false
                else -> break
            }
            if (ui.compareAndSet(current, next)) {
                exitEditor = closeEdit
                publish()
                break
            }
        }
        if (exitEditor) {
            open.beginIf({ it != null && it.editing }) {
                it!!.copy(editing = false, conflict = false, saveError = null, reloadFound = null)
            }
        }
    }

    /** After a conflict, puts the file on disk in the field. */
    fun reload() {
        val current = open.value ?: return
        if (ui.get().offline || !current.editing || current.saving || current.reloading) return
        val ticket = open.beginIf({ it != null && it.path == current.path && it.editing && !it.saving && !it.reloading }) {
            it!!.copy(reloading = true)
        } ?: return
        read(current.path, keepEditing = true, ticket = ticket)
    }

    /** False when the edit cannot be written now. A held way out learns whether the write landed, whichever Save started it. */
    private fun write(withBase: Boolean): Boolean {
        val current = open.value ?: return false
        val view = current.view as? FileView.Text ?: return false
        if (!current.editing || current.saving || current.reloading || ui.get().offline) return false
        val text = editor.text.toString()
        val ticket = open.beginIf({ it != null && it.editing && !it.saving && !it.reloading && it.view == view }) {
            it!!.copy(saving = true, saveError = null)
        } ?: return false
        scope.launch {
            val base = view.fingerprint.takeIf { withBase }
            val failed = when (
                val outcome = callOutcome(DaemonMethods.WriteWorkspaceFileContent, WriteFileContentParams(sessionId, current.path, text, base))
            ) {
                is RpcOutcome.Ok -> {
                    ticket.commit { it?.copy(view = FileView.Text(text, outcome.value.fingerprint), editing = false, saving = false, conflict = false, reloadFound = null) }
                    false
                }
                is RpcOutcome.Refused -> {
                    recordOutcome("write_workspace_file_content failed", outcome)
                    val conflict = outcome.code == DaemonError.CONFLICT
                    ticket.commit { cur ->
                        if (conflict) cur?.copy(saving = false, conflict = true) else cur?.copy(saving = false, saveError = outcome.describeFailure())
                    }
                    true
                }
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Transient -> {
                    recordOutcome("write_workspace_file_content failed", outcome)
                    ticket.commit { cur -> cur?.copy(saving = false, saveError = outcome.describeFailure()) }
                    true
                }
            }
            settleLeave(saveFailed = failed)
        }
        return true
    }

    private suspend fun <P, R> callOutcome(method: DaemonMethod<P, R>, params: P): RpcOutcome<R> =
        runRpcOutcome { connection().call(method, params) }

    private fun recordOutcome(message: String, outcome: RpcOutcome<Nothing>) =
        debug.record(
            Category.Sessions,
            message,
            data = buildJsonObject { put("message", outcome.describeFailure()) },
            error = outcome.causeOrNull(),
        )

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
