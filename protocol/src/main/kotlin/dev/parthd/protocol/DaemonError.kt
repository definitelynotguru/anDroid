package dev.parthd.protocol

import kotlinx.serialization.json.JsonElement
import java.io.IOException

/** A JSON-RPC error the daemon returned for a request. */
class DaemonError(
    val code: Int,
    override val message: String,
    val data: JsonElement? = null,
) : Exception("$code $message") {
    companion object {
        /** Also returned when `daemon.authenticate` is sent without `metadata`. */
        const val PARSE_ERROR = -32700
        const val METHOD_NOT_FOUND = -32601

        /** Also what a working directory missing on the daemon's machine fails with. */
        const val INVALID_PARAMS = -32602
        const val INTERNAL_ERROR = -32603
        const val AUTHENTICATION_ERROR = -32001

        /** What load_session answers for a session the machine no longer has. */
        const val ENTITY_NOT_FOUND = -32004

        /** A write whose `baseFingerprint` no longer matches the file on disk. */
        const val CONFLICT = -32006

        /** Daemon error text when a working directory does not exist on the machine. */
        const val DIRECTORY_NOT_FOUND = "Directory not found"
    }
}

/** The socket closed or failed while a call was waiting for its response. */
class ConnectionLostException(message: String) : IOException(message)
