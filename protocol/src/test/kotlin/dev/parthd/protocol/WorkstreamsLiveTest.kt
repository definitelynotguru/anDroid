package dev.parthd.protocol

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** Reads the real mission list and automations with FACTORY_API_KEY; skipped without it. Prints counts only, never titles or ids. */
class WorkstreamsLiveTest {
    private val apiKey = System.getenv("FACTORY_API_KEY")

    @Test
    fun listsWorkstreamsAndAutomations() = runBlocking {
        assumeNotNull("no FACTORY_API_KEY", apiKey)
        val rest = FactoryRest(apiKey!!, OkHttpClient())

        val sessions = mutableListOf<MissionSession>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = rest.listMissionSessions(cursor)
            sessions += page.sessions
            pages++
            cursor = page.nextCursor
        } while (page.hasMore && cursor != null && pages < 20)
        val found = workstreams(sessions)
        val computers = rest.listComputers(includeUnlisted = true).map { it.id }.toSet()
        val listed = rest.listComputers().map { it.id }.toSet()
        val onComputers = found.filter { it.orchestrator.computerId != null }

        println("live: pages=$pages sessions=${sessions.size} tagged=${sessions.count { it.tag != null }} workstreams=${found.size}")
        println("live: agents per workstream=${found.map { it.agents.size }} machines per workstream=${found.map { it.settings.machines.size }}")
        println(
            "live: orchestrators on a computer=${onComputers.size} found with includeUnlisted=${onComputers.count { it.orchestrator.computerId in computers }} " +
                "found without=${onComputers.count { it.orchestrator.computerId in listed }}",
        )
        val automations = rest.listAutomations()
        val scan = rest.scanCiWorkflows()
        println(
            "live: automations=${automations.size} shared=${automations.count { it.privacyLevel == "organization" }} " +
                "ciWorkflows=${scan.workflows.size} githubConnected=${scan.integration.connected} ciJobs=${rest.listCiJobs().size}",
        )
    }
}
