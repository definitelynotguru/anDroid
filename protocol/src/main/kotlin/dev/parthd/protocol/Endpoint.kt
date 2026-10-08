package dev.parthd.protocol

sealed interface Endpoint {
    val url: String

    /** `wss://relay.factory.ai/v0/computer/{id}/client`. [token] goes in `relay.authenticate`. */
    data class Relay(override val url: String, val token: String) : Endpoint

    /** A daemon address such as `ws://192.168.1.20:47125`. */
    data class Direct(override val url: String) : Endpoint
}

/** What `daemon.authenticate` presents. The relay takes [secret] as its `token` either way. */
sealed interface DaemonCredential {
    val secret: String

    /** A Factory API key, `fk-...`. Sent as `apiKey`. */
    data class ApiKey(val key: String) : DaemonCredential {
        override val secret get() = key
    }

    /** A WorkOS access token from the device-code sign-in. Sent as `token`, as the Factory CLI does. */
    data class AccessToken(val token: String) : DaemonCredential {
        override val secret get() = token
    }
}
