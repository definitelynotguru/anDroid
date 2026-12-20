package dev.parthd.android.auth

import dev.parthd.protocol.truncateCodePoints
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A sign-in step failed in a way the user should read. */
class SignInException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A WorkOS refresh that can never succeed (revoked or expired session). */
class RefreshRejectedException(val status: Int, body: String) : IOException("refresh rejected: HTTP $status ${body.truncateCodePoints(200, ellipsis = "")}")

@Serializable
data class DeviceAuthorization(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("verification_uri_complete") val verificationUriComplete: String? = null,
    @SerialName("expires_in") val expiresInSeconds: Long,
    @SerialName("interval") val intervalSeconds: Long = 5,
)

@Serializable
internal data class TokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
)

@Serializable
internal data class TokenError(val error: String = "unknown")

@Serializable
internal data class CliOrgs(val workosOrgIds: List<String> = emptyList())

/**
 * The device-code sign-in that `droid /login` runs, against the same WorkOS client. It mirrors the
 * CLI: poll `/authenticate` until approval, refresh with `grant_type=refresh_token`, and when the
 * token carries no organization, ask Factory for the user's WorkOS orgs and refresh into the first.
 */
class WorkOsAuth(
    private val client: OkHttpClient,
    private val workOsBaseUrl: String = "https://api.workos.com/user_management",
    private val factoryBaseUrl: String = "https://api.factory.ai",
    private val clientId: String = FACTORY_CLI_CLIENT_ID,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun start(): DeviceAuthorization {
        val response = post("authorize/device", FormBody.Builder().add("client_id", clientId).build())
        if (response.code !in 200..299) throw SignInException("Factory sign-in is unavailable right now (HTTP ${response.code}).")
        return decode(DeviceAuthorization.serializer(), response.body)
    }

    /**
     * Polls until the user approves in the browser. Calls [onInterval] when WorkOS asks to slow
     * down. Throws [SignInException] when the code expires or the user denies it. At expiry the
     * message names the last poll failure: Factory being unavailable, or Factory being unreachable.
     */
    suspend fun awaitApproval(authorization: DeviceAuthorization, onInterval: (Long) -> Unit = {}): Credential.WorkOs {
        val deadline = clock() + authorization.expiresInSeconds * 1000
        var interval = authorization.intervalSeconds
        var lastFailure: IOException? = null
        while (true) {
            if (clock() >= deadline) {
                throw when (lastFailure) {
                    null -> SignInException(EXPIRED)
                    is SignInException -> lastFailure
                    else -> SignInException(EXPIRED_UNREACHABLE, lastFailure)
                }
            }
            // The browser sends the app to the background mid-flow, where Android may cut its network
            // for a while. A failed poll is retried until the code expires, so an approval is not lost.
            val response = try {
                post(
                    "authenticate",
                    FormBody.Builder()
                        .add("grant_type", DEVICE_CODE_GRANT)
                        .add("device_code", authorization.deviceCode)
                        .add("client_id", clientId)
                        .build(),
                )
            } catch (e: IOException) {
                lastFailure = e
                sleep(interval * 1000)
                continue
            }
            if (response.code in 200..299) return credential(decode(TokenResponse.serializer(), response.body))
            if (response.code >= 500 || response.code == 429) {
                lastFailure = SignInException("Factory sign-in is unavailable right now (HTTP ${response.code}).")
                sleep(interval * 1000)
                continue
            }
            lastFailure = null
            val error = try {
                json.decodeFromString(TokenError.serializer(), response.body).error
            } catch (e: SerializationException) {
                "unknown"
            }
            when (error) {
                "authorization_pending" -> Unit
                // RFC 8628 section 3.5 adds 5 seconds. The CLI adds 1, which WorkOS also accepts.
                "slow_down" -> {
                    interval += 5
                    onInterval(interval)
                }
                "expired_token" -> throw SignInException(EXPIRED)
                "access_denied" -> throw SignInException("Sign-in was denied in the browser.")
                else -> throw SignInException("Sign-in failed ($error).")
            }
            sleep(interval * 1000)
        }
    }

    /** Throws [RefreshRejectedException] for a 4xx other than 429, which means signing in again. */
    suspend fun refresh(refreshToken: String, organizationId: String? = null): Credential.WorkOs {
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", clientId)
            .apply { organizationId?.let { add("organization_id", it) } }
            .build()
        val response = post("authenticate", body)
        if (response.code in 200..299) return credential(decode(TokenResponse.serializer(), response.body))
        if (response.code in 400..499 && response.code != 429) throw RefreshRejectedException(response.code, response.body)
        throw IOException("token refresh failed: HTTP ${response.code}")
    }

    /**
     * The CLI's `/login` follow-up: a token without `org_id` cannot reach org resources, so it
     * looks up `GET /api/cli/org` and refreshes into the first org.
     */
    suspend fun withOrganization(credential: Credential.WorkOs): Credential.WorkOs {
        if (jwtClaim(credential.accessToken, "org_id") != null) return credential
        val request = Request.Builder()
            .url("${factoryBaseUrl.trimEnd('/')}/api/cli/org")
            .header("Authorization", "Bearer ${credential.accessToken}")
            .get()
            .build()
        val response = execute(request)
        if (response.code !in 200..299) return credential
        val orgs = try {
            json.decodeFromString(CliOrgs.serializer(), response.body).workosOrgIds
        } catch (e: SerializationException) {
            emptyList()
        }
        val org = orgs.firstOrNull() ?: return credential
        return refresh(credential.refreshToken, org)
    }

    private fun credential(tokens: TokenResponse): Credential.WorkOs {
        // An unreadable expiry counts as expired, so the next use refreshes, as the CLI does.
        val exp = jwtClaim(tokens.accessToken, "exp")?.toLongOrNull()
        return Credential.WorkOs(tokens.accessToken, tokens.refreshToken, exp?.let { it * 1000 } ?: clock())
    }

    private class TextResponse(val code: Int, val body: String)

    private suspend fun post(path: String, form: FormBody): TextResponse =
        execute(Request.Builder().url("${workOsBaseUrl.trimEnd('/')}/$path").post(form).build())

    private suspend fun execute(request: Request): TextResponse = client.newCall(request).await().use {
        TextResponse(it.code, it.body.string())
    }

    private fun <T> decode(serializer: KSerializer<T>, body: String): T = try {
        json.decodeFromString(serializer, body)
    } catch (e: SerializationException) {
        throw SignInException("Factory sign-in sent an unexpected reply.", e)
    } catch (e: IllegalArgumentException) {
        throw SignInException("Factory sign-in sent an unexpected reply.", e)
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onResponse(call: Call, response: Response) = continuation.resume(response)

                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            },
        )
    }

    companion object {
        /** Factory CLI's production WorkOS client. Factory can revoke third-party use of it. */
        const val FACTORY_CLI_CLIENT_ID = "client_01HNM792M5G5G1A2THWPXKFMXB"
        const val DEVICE_CODE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
        private const val EXPIRED = "The sign-in code expired. Start again."
        private const val EXPIRED_UNREACHABLE =
            "The sign-in code expired before Factory could be reached. Check your connection and try again."
        private val json = Json { ignoreUnknownKeys = true }

        /** Reads one claim from a JWT payload without verifying it. Null for anything that is not a JWT. */
        fun jwtClaim(token: String, name: String): String? = try {
            val parts = token.split('.')
            if (parts.size != 3) {
                null
            } else {
                val payload = Base64.getUrlDecoder().decode(parts[1].trimEnd('=')).decodeToString()
                val value = json.parseToJsonElement(payload).jsonObject[name]?.takeIf { it !is JsonNull }?.jsonPrimitive
                value?.longOrNull?.toString() ?: value?.content
            }
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: SerializationException) {
            null
        }
    }
}
