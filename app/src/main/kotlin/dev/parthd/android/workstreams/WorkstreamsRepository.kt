package dev.parthd.android.workstreams

import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.cloud.CloudFeed
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.MissionSession
import dev.parthd.protocol.Workstream
import dev.parthd.protocol.workstreams
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Desktop's Workstreams (Beta), from its REST mission list. Read-only. */
class WorkstreamsRepository(
    scope: CoroutineScope,
    credentials: CredentialSource,
    client: OkHttpClient,
    baseUrl: String = "https://api.factory.ai",
    debug: DebugLog = DebugLog.None,
    interval: Duration = INTERVAL,
) : CloudFeed<List<Workstream>>(scope, credentials, client, baseUrl, debug, interval, "workstreams", { workstreams(it.allMissionSessions()) }) {
    companion object {
        val INTERVAL = 30.seconds

        /** 1,000 sessions at 50 a page. */
        const val MAX_PAGES = 20
    }
}

/** Every page, since an agent can be listed a page away from its orchestrator. A cursor that repeats ends the list. */
private suspend fun FactoryRest.allMissionSessions(): List<MissionSession> {
    val all = mutableListOf<MissionSession>()
    var cursor: String? = null
    repeat(WorkstreamsRepository.MAX_PAGES) {
        val page = listMissionSessions(cursor)
        all += page.sessions
        val next = page.nextCursor
        if (!page.hasMore || next == null || next == cursor) return all
        cursor = next
    }
    return all
}
