package dev.parthd.android.chat.changes

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Desktop waits 30 s (`CHc`) before it asks again on its own for a PR status that went unanswered. */
class ChangesCooldownTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @Volatile private var now = 1_000_000L

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun diff(branch: String = "feature", status: String = "null") =
        """{"success":true,"data":{"diff":"","branch":"$branch","baseBranch":"main","defaultBranch":"main",""" +
            """"remoteUrl":"git@github.com:owner/repo.git","unstagedFiles":[],"pullRequestStatus":$status}}"""

    private fun changes(daemon: ScriptedDaemon, status: String = "null"): ChangesController {
        daemon.gitDiff = diff(status = status)
        val connection = runBlocking { daemons.connect(daemon) }
        return ChangesController(SESSION, { connection }, scope, clock = { now })
    }

    /** One refresh, waited out with the PR lookup it starts, so the next one finds its answer recorded. */
    private fun ChangesController.settledRefresh(manual: Boolean = false) {
        refresh(statsOnly = true, manual = manual)
        runBlocking { withTimeout(5_000) { scope.coroutineContext.job.children.toList().joinAll() } }
    }

    private fun ScriptedDaemon.lookups() = calls.filter { it.first == "daemon.resolve_pull_request_statuses" }.map { it.second.toString() }

    private fun ScriptedDaemon.reasons() = lookups().map { Regex("\"reason\":\"([a-z_]+)\"").find(it)?.groupValues?.get(1) }

    private val empty = """{"statuses":[]}"""

    @Test
    fun anEmptyAnswerHoldsTheNextAutomaticLookupsFor30Seconds() {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to empty))
        val changes = changes(daemon)
        repeat(3) { changes.settledRefresh() }
        assertEquals("three refreshes within the hold", 1, daemon.lookups().size)

        now += 29_999
        changes.settledRefresh()
        assertEquals(1, daemon.lookups().size)

        now += 1
        changes.settledRefresh()
        assertEquals("30 s after the empty answer", 2, daemon.lookups().size)
    }

    @Test
    fun aFailedLookupHoldsThemToo() {
        val daemon = ScriptedDaemon("[]", errors = mapOf("daemon.resolve_pull_request_statuses" to """{"code":-32000,"message":"boom"}"""))
        val changes = changes(daemon)
        repeat(3) { changes.settledRefresh() }
        assertEquals(1, daemon.lookups().size)
    }

    @Test
    fun anAnswerForAnotherBranchHoldsThemToo() {
        val other = """{"statuses":[{"subject":{"kind":"branch","sessionId":"$SESSION"},"branch":"other","status":{"state":"none"},"resolvedAt":1,"staleAfterMs":60000}]}"""
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to other))
        val changes = changes(daemon)
        repeat(2) { changes.settledRefresh() }
        assertEquals(1, daemon.lookups().size)
    }

    @Test
    fun aRefreshTapOrAFinishedGitActionStillAsksAtOnce() {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to empty))
        val changes = changes(daemon)
        changes.settledRefresh()
        changes.settledRefresh(manual = true)
        changes.gitActionCompleted()
        changes.settledRefresh()
        assertEquals(listOf("branch_resolved", "manual_refresh", "git_action_completed"), daemon.lookups().map { Regex("\"reason\":\"([a-z_]+)\"").find(it)?.groupValues?.get(1) })
    }

    @Test
    fun aFailedInvalidationRetriesOnlyAfterTheHoldButAFreshTapStillAsksAtOnce() {
        val daemon = ScriptedDaemon("[]", errors = mapOf("daemon.resolve_pull_request_statuses" to """{"code":-32000,"message":"boom"}"""))
        val changes = changes(daemon, status = """{"state":"none"}""")
        changes.transcriptLinked()
        repeat(3) { changes.settledRefresh() }
        assertEquals("three refreshes within the hold", listOf("transcript_link"), daemon.reasons())

        now += 29_999
        changes.settledRefresh()
        assertEquals(listOf("transcript_link"), daemon.reasons())

        now += 1
        changes.settledRefresh()
        assertEquals("30 s after the failure", listOf("transcript_link", "transcript_link"), daemon.reasons())

        changes.settledRefresh(manual = true)
        assertEquals("a fresh tap inside the next hold", listOf("transcript_link", "transcript_link", "manual_refresh"), daemon.reasons())
    }

    @Test
    fun anotherBranchAsksAtOnce() {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to empty))
        val changes = changes(daemon)
        changes.settledRefresh()
        daemon.gitDiff = diff(branch = "next")
        changes.settledRefresh()
        assertEquals(2, daemon.lookups().size)
    }
}
