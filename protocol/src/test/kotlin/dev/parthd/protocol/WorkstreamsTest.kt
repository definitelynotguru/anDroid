package dev.parthd.protocol

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Fixtures under `rest/` are real answers with fake ids and invented names. */
class WorkstreamsTest {
    private val server = MockWebServer()
    private lateinit var rest: FactoryRest

    @Before
    fun setUp() {
        server.start()
        rest = FactoryRest("test-key", OkHttpClient(), server.url("/").toString().removeSuffix("/"))
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun serve(fixture: String) {
        val body = checkNotNull(javaClass.getResource("/rest/$fixture")) { "no fixture $fixture" }.readText()
        server.enqueue(MockResponse.Builder().body(body).addHeader("Content-Type", "application/json").build())
    }

    private fun page(fixture: String): MissionSessionPage = runBlocking {
        serve(fixture)
        rest.listMissionSessions()
    }

    private fun pageOf(vararg sessions: String): MissionSessionPage = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"sessions":[${sessions.joinToString(",")}]}""").addHeader("Content-Type", "application/json").build())
        rest.listMissionSessions()
    }

    private fun List<Workstream>.named(title: String) = single { it.title?.value == title }

    @Test
    fun theRealPageGroupsIntoTwoWorkstreamsWithTheirAgents() {
        val found = workstreams(page("mission-sessions.json").sessions)

        assertEquals(listOf("Harbor", "Lantern"), found.map { it.title?.value })
        val harbor = found.named("Harbor")
        assertEquals(listOf("Agent 1"), harbor.agents.map { it.title?.value })
        assertEquals(
            WorkstreamSettings(
                symbol = "terminal",
                spaceId = "00000000-0000-4000-8000-000000000004",
                cloudSync = "on",
                agentModel = "auto",
                agentReasoningEffort = "none",
                defaultMachineLabel = "example-environment",
                machines = listOf(
                    WorkstreamMachine(
                        label = "example-environment",
                        target = MachineTarget.Template("00000000-0000-4000-8000-000000000005"),
                        description = "This is the environment your own computer was created from, so agents here get the same setup as you. Prefer it unless another machine fits the work better.",
                    ),
                ),
            ),
            harbor.settings,
        )
        assertEquals("00000000-0000-4000-8000-000000000003", harbor.orchestrator.computerId)
        assertEquals("00000000-0000-4000-8000-000000000008", harbor.agents.single().computerId)
        val lantern = found.named("Lantern")
        assertEquals(listOf("Agent 2", "Agent 3", "Agent 4"), lantern.agents.map { it.title?.value })
        assertEquals(emptyList<WorkstreamMachine>(), lantern.settings.machines)
        assertEquals("deepseek-v4.1-flash-1017", lantern.settings.agentModel)
        assertEquals("max", lantern.settings.agentReasoningEffort)
        assertTrue(lantern.agents.all { it.computerId == null && it.machineConnectionType == "tui" })
        assertEquals(213979.0, harbor.orchestrator.factoryCredits)
        assertEquals(listOf(536388.0, 861186.0, 462038.0), lantern.agents.map { it.factoryCredits })
    }

    @Test
    fun anOrchestratorKeepsItsTwoLiveAgentsAndDropsItsArchivedOne() {
        val found = workstreams(page("mission-sessions-edge.json").sessions)

        assertEquals(listOf("First agent", "Second agent"), found.named("Two agents").agents.map { it.title?.value })
    }

    @Test
    fun anArchivedOrchestratorIsNoWorkstreamAndTakesItsAgentsWithIt() {
        val sessions = page("mission-sessions-edge.json").sessions
        val archived = sessions.single { it.session.title?.value == "Archived" }

        assertTrue(archived.archived)
        assertTrue(archived.tag is MissionTag.Orchestrator)
        val found = workstreams(sessions)
        assertTrue(found.none { it.title?.value == "Archived" })
        assertTrue(found.flatMap { it.agents }.none { it.title?.value == "Agent of archived" })
    }

    @Test
    fun anAgentWhoseOrchestratorIsNotListedBelongsToNoWorkstream() {
        val sessions = page("mission-sessions-edge.json").sessions

        assertEquals(MissionTag.Agent("00000000-0000-4000-9000-999999999999"), sessions.single { it.session.title?.value == "Orphan agent" }.tag)
        assertTrue(workstreams(sessions).flatMap { it.agents }.none { it.title?.value == "Orphan agent" })
    }

    @Test
    fun aMachinesStringThatIsNotJsonGivesNoMachinesAndTheWorkstreamStillLists() {
        val malformed = workstreams(page("mission-sessions-edge.json").sessions).named("Malformed machines")

        assertEquals(emptyList<WorkstreamMachine>(), malformed.settings.machines)
        assertEquals("example-environment", malformed.settings.defaultMachineLabel)
    }

    @Test
    fun unknownOrMalformedTagsReadAsNoTagAndAreNoWorkstream() {
        val sessions = page("mission-sessions-edge.json").sessions
        val odd = listOf("Rewind tag", "Odd tags", "Listener kind", "No tags", "Tags not a list")

        assertEquals(odd.map { null }, odd.map { title -> sessions.single { it.session.title?.value == title }.tag })
        assertEquals(listOf("Two agents", "Malformed machines"), workstreams(sessions).map { it.title?.value })
    }

    @Test
    fun aPageWithMoreBehindItNamesTheCursorAndTheNextAskSendsIt() = runBlocking {
        serve("mission-sessions-edge.json")
        val first = rest.listMissionSessions()
        serve("mission-sessions.json")
        val last = rest.listMissionSessions(cursor = first.nextCursor)

        assertEquals("cGFnZTI" to true, first.nextCursor to first.hasMore)
        assertEquals(null to false, last.nextCursor to last.hasMore)
        val query = "limit=50&lite=true&missionSessions=true&missionVersion=v2&includeChildSessions=true&includeAttention=true"
        val asked = List(2) { checkNotNull(server.takeRequest(10, TimeUnit.SECONDS)) }
        assertEquals(listOf("/api/sessions/v2?$query", "/api/sessions/v2?$query&cursor=cGFnZTI"), asked.map { it.target })
        assertEquals("Bearer test-key", asked.first().headers["Authorization"])
    }

    @Test
    fun anOrchestratorWithACallerIsNoWorkstream() {
        val called = MissionSession(SessionRef("o1", title = NonBlankString("Called")), MissionTag.Orchestrator("o1", WorkstreamSettings()), callingSessionId = "p1")
        val agent = MissionSession(SessionRef("a1"), MissionTag.Agent("o1"), callingSessionId = "o1")

        assertEquals(emptyList<Workstream>(), workstreams(listOf(called, agent)))
    }

    @Test
    fun anOrchestratorWhoseMissionIsAnotherSessionIsNoWorkstream() {
        val stray = MissionSession(SessionRef("o1", title = NonBlankString("Stray")), MissionTag.Orchestrator("o2", WorkstreamSettings()))
        val agent = MissionSession(SessionRef("a1"), MissionTag.Agent("o1"), callingSessionId = "o1")

        assertEquals(emptyList<Workstream>(), workstreams(listOf(stray, agent)))
    }

    @Test
    fun aMachineThatDoesNotReadIsSkippedAndTheRestAreKept() {
        val machines = """[{\"label\":\"good\",\"target\":{\"kind\":\"template\",\"templateId\":\"t1\"}},{\"label\":\"no target\"}]"""
        val sessions = pageOf("""{"id":"o1","title":"Mixed","tags":[{"name":"mission-v2","metadata":{"kind":"orchestrator","missionId":"o1","machines":"$machines"}}]}""").sessions

        assertEquals(listOf(WorkstreamMachine("good", MachineTarget.Template("t1"))), workstreams(sessions).named("Mixed").settings.machines)
    }

    @Test
    fun aBlankMissionIdOrKindReadsAsNoTag() {
        val sessions = pageOf(
            """{"id":"o1","title":"Blank mission","tags":[{"name":"mission-v2","metadata":{"kind":"orchestrator","missionId":"  "}}]}""",
            """{"id":"o2","title":"Blank kind","tags":[{"name":"mission-v2","metadata":{"kind":" ","missionId":"o2"}}]}""",
        ).sessions

        assertEquals(listOf(null, null), sessions.map { it.tag })
        assertEquals(emptyList<Workstream>(), workstreams(sessions))
    }

    @Test
    fun workstreamsSpanPagesAndASessionListedTwiceCountsOnce() {
        val first = page("mission-sessions.json").sessions
        val agentFirst = first.filter { it.tag is MissionTag.Agent }
        val orchestratorsLater = first.filter { it.tag is MissionTag.Orchestrator }

        val found = workstreams(agentFirst + orchestratorsLater + first)

        assertEquals(listOf(1, 3), found.map { it.agents.size })
    }
}
