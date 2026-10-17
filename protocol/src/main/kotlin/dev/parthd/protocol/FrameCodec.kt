package dev.parthd.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

object FrameCodec {
    const val JSONRPC_VERSION = "2.0"
    const val FACTORY_API_VERSION = "1.0.0"

    // Droid 0.244.0 (protocol 1.269.0) accepts any client version and only reports the mismatch in error data.
    const val FACTORY_PROTOCOL_VERSION = "1.201.1"

    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    fun encode(frame: Frame): String {
        val obj = when (frame) {
            is Frame.Request -> envelope("request") {
                put("id", frame.id)
                put("method", frame.method)
                put("params", frame.params ?: JsonObject(emptyMap()))
            }
            is Frame.Response -> envelope("response") {
                put("id", frame.id?.let(::JsonPrimitive) ?: JsonNull)
                if (frame.error != null) {
                    put("error", json.encodeToJsonElement(RpcError.serializer(), frame.error))
                } else {
                    put("result", frame.result ?: JsonObject(emptyMap()))
                }
            }
            is Frame.Notification -> envelope("notification") {
                put("method", frame.method)
                frame.params?.let { put("params", it) }
            }
            is Frame.RelayAuthOk -> buildJsonObject {
                put("type", RELAY_AUTH_OK)
                put("clientId", frame.clientId)
            }
            is Frame.RelayAuthError -> buildJsonObject {
                put("type", RELAY_AUTH_ERROR)
                put("message", frame.message)
            }
        }
        return obj.toString()
    }

    /** The relay handshake frame. It has no JSON-RPC envelope. */
    fun relayAuthenticate(token: String): String = buildJsonObject {
        put("method", "relay.authenticate")
        put("token", token)
    }.toString()

    /** @throws SerializationException for any text that is not a valid frame. */
    fun decode(text: String): Frame {
        val obj = json.parseToJsonElement(text) as? JsonObject ?: throw SerializationException("frame is not a JSON object")
        return when (val type = obj.string("type")) {
            "request" -> Frame.Request(
                id = obj.string("id") ?: throw SerializationException("request without id"),
                method = obj.string("method") ?: throw SerializationException("request without method"),
                params = obj["params"] as? JsonObject,
            )
            "response" -> Frame.Response(
                id = obj.string("id"),
                result = obj["result"]?.takeUnless { it is JsonNull },
                error = (obj["error"] as? JsonObject)?.let { json.decodeFromJsonElement(RpcError.serializer(), it) },
            )
            "notification" -> Frame.Notification(
                method = obj.string("method") ?: throw SerializationException("notification without method"),
                params = obj["params"] as? JsonObject,
            )
            RELAY_AUTH_OK -> Frame.RelayAuthOk(clientId = obj.string("clientId").orEmpty())
            RELAY_AUTH_ERROR -> Frame.RelayAuthError(
                message = obj.string("message") ?: obj.string("error") ?: text,
            )
            else -> throw SerializationException("unknown frame type: $type")
        }
    }

    private const val RELAY_AUTH_OK = "relay.auth_ok"
    private const val RELAY_AUTH_ERROR = "relay.auth_error"

    private fun envelope(type: String, body: JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject {
            put("jsonrpc", JSONRPC_VERSION)
            put("factoryApiVersion", FACTORY_API_VERSION)
            put("factoryProtocolVersion", FACTORY_PROTOCOL_VERSION)
            put("type", type)
            body()
        }
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
