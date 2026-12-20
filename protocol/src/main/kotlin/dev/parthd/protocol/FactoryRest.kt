package dev.parthd.protocol

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class FactoryRestException(val status: Int, val body: String) : IOException("HTTP $status: ${body.truncateCodePoints(300, ellipsis = "")}")

/**
 * Factory's REST API. It has no streaming and cannot answer permission prompts, so the app uses
 * it for the machine list, offline history, and waking computers.
 */
class FactoryRest(
    private val apiKey: String,
    private val client: OkHttpClient,
    baseUrl: String = "https://api.factory.ai",
) {
    private val root: HttpUrl = baseUrl.toHttpUrl()
    private val api: HttpUrl = root.newBuilder().addPathSegments("api/v0").build()

    /** [includeUnlisted] adds the mission computers workstreams run on, which the account's machine list leaves out. */
    suspend fun listComputers(includeUnlisted: Boolean = false): List<Computer> {
        val url = url("computers").newBuilder().apply {
            if (includeUnlisted) addQueryParameter("includeUnlisted", "true")
        }.build()
        return get(url, ComputerList.serializer()).computers
    }

    suspend fun listSessions(limit: Int? = null, cursor: String? = null): SessionPage {
        val url = url("sessions").newBuilder().apply {
            limit?.let { addQueryParameter("limit", it.toString()) }
            cursor?.let { addQueryParameter("cursor", it) }
        }.build()
        return get(url, SessionPage.serializer())
    }

    /** Newest first. Works while the session's machine is off. */
    suspend fun getSessionMessages(sessionId: String): MessagePage =
        get(url("sessions", sessionId, "messages"), MessagePage.serializer())

    /** [computerId] is required for sessions that run on a Droid Computer. */
    suspend fun getSession(sessionId: String, computerId: String? = null): RestSession {
        val url = url("sessions", sessionId).newBuilder().apply {
            computerId?.let { addQueryParameter("computerId", it) }
        }.build()
        return get(url, RestSession.serializer())
    }

    suspend fun createSession(computerId: String, cwd: String): RestSession =
        post(url("sessions"), CreateSessionBody.serializer(), CreateSessionBody(computerId, cwd), RestSession.serializer())

    /** Without [computerId] the API answers 404. */
    suspend fun sendMessage(sessionId: String, computerId: String, text: String): SentMessage =
        post(url("sessions", sessionId, "messages"), SendMessageBody.serializer(), SendMessageBody(computerId, text), SentMessage.serializer())

    /** Wakes a paused managed computer. It took about 13 s from paused. */
    suspend fun restartComputer(computerId: String): RestartResult =
        post(url("computers", computerId, "restart"), null, null, RestartResult.serializer())

    /** Advances a managed computer's idle clock. Send it as a keep-alive while a session is open. */
    suspend fun recordActivity(computerId: String): ActivityResult =
        post(url("computers", computerId, "activity"), null, null, ActivityResult.serializer())

    /**
     * Desktop's hosted full-text search. It answers 400 for a query under 3 characters, caps
     * [limit] at 100, leaves archived sessions out, and names no machine.
     */
    suspend fun searchSessions(query: String, limit: Int): SearchSessionsResult {
        val url = root.newBuilder().addPathSegments("api/sessions/search")
            .addQueryParameter("query", query)
            .addQueryParameter("limit", limit.toString())
            .build()
        return get(url, SearchSessionsResult.serializer())
    }

    /** Asks for the session without its transcript, which can run to megabytes. */
    suspend fun getSessionHost(sessionId: String): SessionHost {
        val url = root.newBuilder().addPathSegments("api/sessions/v2").addPathSegment(sessionId).addQueryParameter("lite", "true").build()
        return get(url, SessionHost.serializer())
    }

    /** One page of desktop's mission list, newest first, with desktop's query. [cursor] is the last page's [MissionSessionPage.nextCursor]. */
    suspend fun listMissionSessions(cursor: String? = null): MissionSessionPage {
        val url = root.newBuilder().addPathSegments("api/sessions/v2")
            .addQueryParameter("limit", MISSION_PAGE_SIZE.toString())
            .addQueryParameter("lite", "true")
            .addQueryParameter("missionSessions", "true")
            .addQueryParameter("missionVersion", "v2")
            .addQueryParameter("includeChildSessions", "true")
            .addQueryParameter("includeAttention", "true")
            .apply { cursor?.let { addQueryParameter("cursor", it) } }
            .build()
        return get(url, MissionSessionPageWire.serializer()).parse()
    }

    suspend fun listAutomations(): List<Automation> =
        get(url("automations"), AutomationList.serializer()).automations

    /** The GitHub workflows that run Droid in the repositories Factory's GitHub app can see. */
    suspend fun scanCiWorkflows(): CiScan =
        get(url("automations", "ci", "scan"), CiScan.serializer())

    suspend fun listCiJobs(): List<CiJob> =
        get(url("automations", "ci", "jobs"), CiJobList.serializer()).jobs

    private fun url(vararg segments: String): HttpUrl =
        api.newBuilder().apply { segments.forEach(::addPathSegment) }.build()

    private suspend fun <T> get(url: HttpUrl, result: KSerializer<T>): T =
        execute(Request.Builder().url(url).get(), result)

    private suspend fun <B, T> post(url: HttpUrl, bodySerializer: KSerializer<B>?, body: B?, result: KSerializer<T>): T {
        val text = if (bodySerializer != null && body != null) FrameCodec.json.encodeToString(bodySerializer, body) else ""
        return execute(Request.Builder().url(url).post(text.toRequestBody(JSON)), result)
    }

    private suspend fun <T> execute(builder: Request.Builder, result: KSerializer<T>): T {
        val request = builder.header("Authorization", "Bearer $apiKey").header("Accept", "application/json").build()
        return FrameCodec.json.decodeFromString(result, client.newCall(request).awaitBody())
    }

    /** Reads the body on OkHttp's thread, so cancelling also ends a body that is still arriving. */
    private suspend fun Call.awaitBody(): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val text = response.use { it.body.string() }
                        if (!response.isSuccessful) throw FactoryRestException(response.code, text)
                        continuation.resume(text)
                    } catch (e: IOException) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            },
        )
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val MISSION_PAGE_SIZE = 50
    }
}

@Serializable
data class Computer(
    val id: String,
    val name: String,
    /** `byom` for the user's own machine, anything else (for example `e2b`) is managed. */
    val providerType: String,
    /** `provisioning`, `active`, or `error`. Optional in Factory's own schema. */
    val status: String? = null,
    /** Optional in Factory's own schema, so a computer that is still provisioning can omit it. */
    val relayClientUrl: String? = null,
    val remoteUser: String? = null,
    /** Managed computers only. */
    val clonedRepoDirectories: List<String> = emptyList(),
    val hostId: String? = null,
    val createdAt: WireTimestamp? = null,
    /** False for a mission computer, which only `listComputers(includeUnlisted = true)` lists. */
    val isListed: Boolean = true,
) {
    val relayUrl: String get() = relayClientUrl ?: "wss://relay.factory.ai/v0/computer/$id/client"
}

@Serializable
internal data class ComputerList(val computers: List<Computer>)

@Serializable
data class RestSession(
    val sessionId: String,
    val title: NullableNonBlankString = null,
    /** `idle`, ... */
    val status: String? = null,
    /** Unix epoch milliseconds. */
    val createdAt: WireTimestamp? = null,
    /** Unix epoch milliseconds. */
    val updatedAt: WireTimestamp? = null,
    /** Null for sessions that ran outside a Droid Computer. */
    val computerId: String? = null,
    val messageCount: Int? = null,
    val factoryCredits: Double? = null,
    @SerialName("parent_session_id") val parentSessionId: String? = null,
)

/** Where a session ran, from `GET /api/sessions/v2/{id}?lite=true`. */
@Serializable
data class SessionHost(
    val hostId: String? = null,
    /** Null for a session that ran on a BYOM machine. */
    val computerId: String? = null,
)

@Serializable
data class Pagination(val nextCursor: String? = null, val hasMore: Boolean = false)

@Serializable
data class SessionPage(val sessions: List<RestSession>, val pagination: Pagination = Pagination())

/** Messages have the same shape as the daemon's and are rendered by the chat screen. */
@Serializable
data class MessagePage(val messages: List<JsonObject>, val pagination: Pagination = Pagination())

@Serializable
data class SentMessage(val messageId: String, val status: String? = null)

@Serializable
data class RestartResult(val wasRestarted: Boolean)

@Serializable
data class ActivityResult(
    /** Unix epoch milliseconds. */
    val lastActiveAt: WireTimestamp,
)

@Serializable
internal data class CreateSessionBody(val computerId: String, val cwd: String)

@Serializable
internal data class SendMessageBody(val computerId: String, val text: String)
