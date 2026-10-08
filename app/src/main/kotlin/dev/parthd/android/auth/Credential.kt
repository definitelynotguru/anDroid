package dev.parthd.android.auth

import dev.parthd.protocol.DaemonCredential
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface Credential {
    /** Sent as `Authorization: Bearer` to the REST API and as the relay `token`. */
    val bearer: String

    @Serializable
    @SerialName("api_key")
    data class ApiKey(val key: String) : Credential {
        override val bearer: String get() = key

        override fun toString() = "ApiKey(***)"
    }

    @Serializable
    @SerialName("workos")
    data class WorkOs(
        val accessToken: String,
        val refreshToken: String,
        /** From the access token's JWT `exp`. */
        val expiresAtMillis: Long,
    ) : Credential {
        override val bearer: String get() = accessToken

        override fun toString() = "WorkOs(***, expiresAtMillis=$expiresAtMillis)"
    }
}

fun Credential.toDaemonCredential(): DaemonCredential = when (this) {
    is Credential.ApiKey -> DaemonCredential.ApiKey(key)
    is Credential.WorkOs -> DaemonCredential.AccessToken(accessToken)
}
