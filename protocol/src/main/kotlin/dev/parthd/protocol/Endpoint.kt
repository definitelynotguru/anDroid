package dev.parthd.protocol

sealed interface Endpoint {
    val url: String

    /** `wss://relay.factory.ai/v0/computer/{id}/client`. [token] goes in `relay.authenticate`. */
    data class Relay(override val url: String, val token: String) : Endpoint

    /** A daemon address such as `ws://192.168.1.20:47125`. */
    data class Direct(override val url: String) : Endpoint
}
