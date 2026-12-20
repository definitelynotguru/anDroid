package dev.parthd.protocol

import kotlinx.serialization.Serializable

@Serializable
data class ListFilesParams(
    val sessionId: String,
    val showHidden: Boolean? = null,
    /** Workspace-relative directory to list. Older daemons ignore it and list the root. */
    val path: String? = null,
)

@Serializable
data class FileList(
    val files: List<String>,
    val totalFiles: Int? = null,
    val truncated: Boolean = false,
    val directories: List<String> = emptyList(),
    val completeDepth: Int? = null,
)

@Serializable
data class SearchFilesParams(
    val sessionId: String,
    val query: String,
    /** The daemon defaults to 60. */
    val maxResults: Int? = null,
    val showHidden: Boolean? = null,
)

@Serializable
data class FileSearchResult(val files: List<String>, val totalFiles: Int = 0)

@Serializable
data class GetFileContentParams(
    val sessionId: String,
    val filePath: String,
    val metadataOnly: Boolean? = null,
    /** `utf8` (default) or `base64`. */
    val encoding: String? = null,
)

@Serializable
data class FileContent(
    val content: String,
    val byteLength: Long,
    val encoding: String? = null,
    val mimeType: String? = null,
    val isBinary: Boolean = false,
    /** SHA-256 hex of the content. Pass it back as [WriteFileContentParams.baseFingerprint]. */
    val fingerprint: String? = null,
)

@Serializable
data class WriteFileContentParams(
    val sessionId: String,
    val filePath: String,
    val content: String,
    /** When it no longer matches the file on disk the daemon fails with [DaemonError.CONFLICT]. */
    val baseFingerprint: String? = null,
)

@Serializable
data class WriteFileContentResult(val byteLength: Long, val fingerprint: String)

@Serializable
data class CreateTerminalParams(
    val sessionId: String,
    /** Chosen by the client. Later terminal calls and notifications use it. */
    val terminalId: String,
    val cols: Int? = null,
    val rows: Int? = null,
    val cwd: String? = null,
    val env: Map<String, String>? = null,
)

@Serializable
data class CreateTerminalResult(val success: Boolean, val error: NullableNonBlankString = null)

@Serializable
data class WriteTerminalDataParams(val sessionId: String, val terminalId: String, val data: String)

@Serializable
data class ResizeTerminalParams(val sessionId: String, val terminalId: String, val cols: Int, val rows: Int)

@Serializable
data class TerminalParams(val sessionId: String, val terminalId: String)

@Serializable
data class ListTerminalsResult(val terminals: List<TerminalInfo>)

@Serializable
data class TerminalInfo(
    val id: String,
    val pid: Long? = null,
    val cols: Int,
    val rows: Int,
    val createdAt: String? = null,
    val state: TerminalScreen? = null,
)

/** The terminal screen, for restoring it after a reconnect. */
@Serializable
data class TerminalScreen(
    val serialized: String,
    val plainText: String,
    val cols: Int,
    val rows: Int,
    val cursorHidden: Boolean = false,
)
