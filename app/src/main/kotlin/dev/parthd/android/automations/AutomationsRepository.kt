package dev.parthd.android.automations

import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.cloud.CloudFeed
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.Automation
import dev.parthd.protocol.CiJob
import dev.parthd.protocol.CiWorkflow
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What desktop's Automations page lists. */
data class AutomationLists(
    val automations: List<Automation>,
    /** Desktop lists them under Shared. */
    val ciWorkflows: List<CiWorkflow>,
    val ciJobs: List<CiJob>,
    /** Whether Factory's GitHub app is installed, without which the scan finds nothing. */
    val githubConnected: Boolean,
) {
    /** Desktop's Shared tab, beside [ciWorkflows]. */
    val shared: List<Automation> = automations.filter { it.privacyLevel == SHARED }

    /** Desktop's Private tab. */
    val unshared: List<Automation> = automations.filter { it.privacyLevel != SHARED }

    private companion object {
        const val SHARED = "organization"
    }
}

/** The user's automations and the org's shared ones, with the GitHub workflows that run Droid. Read-only. */
class AutomationsRepository(
    scope: CoroutineScope,
    credentials: CredentialSource,
    client: OkHttpClient,
    baseUrl: String = "https://api.factory.ai",
    debug: DebugLog = DebugLog.None,
    interval: Duration = INTERVAL,
) : CloudFeed<AutomationLists>(scope, credentials, client, baseUrl, debug, interval, "automations", { it.automationLists() }) {
    companion object {
        val INTERVAL = 30.seconds
    }
}

private suspend fun FactoryRest.automationLists(): AutomationLists = coroutineScope {
    val automations = async { listAutomations() }
    val jobs = async { listCiJobs() }
    val scan = scanCiWorkflows()
    AutomationLists(automations.await(), scan.workflows, jobs.await(), scan.integration.connected)
}
