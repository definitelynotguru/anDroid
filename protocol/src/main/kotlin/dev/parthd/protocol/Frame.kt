package dev.parthd.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
data class RpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

sealed interface Frame {
    data class Request(val id: String, val method: String, val params: JsonObject?) : Frame

    data class Response(val id: String?, val result: JsonElement?, val error: RpcError?) : Frame

    data class Notification(val method: String, val params: JsonObject?) : Frame

    data class RelayAuthOk(val clientId: String) : Frame

    data class RelayAuthError(val message: String) : Frame
}
