package dev.parthd.android.chat.files

import androidx.compose.foundation.text.input.TextFieldState
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the viewer shows for the open file. */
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
    /** The save met `-32006`: the file changed on disk after the edit started. */
    val conflict: Boolean = false,
    val saveError: String? = null,
)

data class FilesState(
    val tree: FileTree? = null,
    val loading: Boolean = false,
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

/** The Files tab of one session: its tree, search, and the file open in the viewer or editor. */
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

    fun show(shown: Boolean) {}

    fun toggle(folder: String) {}

    fun search(query: String) {}

    fun pick(result: String) {}

    fun open(path: String) {}

    fun close() {}

    fun edit() {}

    fun cancelEdit() {}

    fun save() {}

    fun reload() {}

    fun overwrite() {}
}
