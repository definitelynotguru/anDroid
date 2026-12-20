package dev.parthd.android.chat

import dev.parthd.android.MachineId

import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.RequestState
import dev.parthd.android.chat.changes.availabilityOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A stacked PR from the menu to the new PR on the Changes tab, with the daemon scripted where a live lane would open a real PR:
 * the droid's turn moves the session to the child branch and pushes it, and the lookup then names the child's PR.
 */
class StackedPrCreationTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun diff(branch: String, pullRequest: String, unstaged: String) =
        """{"success":true,"data":{"diff":"","branch":"$branch","baseBranch":"main","defaultBranch":"main",""" +
            """"remoteUrl":"git@github.com:owner/repo.git","unstagedFiles":[$unstaged],"pullRequestStatus":$pullRequest}}"""

    @Test
    fun aStackedPrMadeByTheDroidShowsAsTheOpenPrOfItsNewBranch() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.gitDiff = diff("feature", """{"state":"open","url":"https://github.com/owner/repo/pull/7"}""", """{"path":"a.kt","additions":1,"deletions":0,"status":"modified"}""")
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        chat.status.await { it == ChatStatus.Ready }
        val before = chat.changes.state.await { it.diff != null }.diff
        assertTrue(GitAction.CreateStackedPullRequest in availabilityOf(before).menu)

        assertTrue(chat.runGitAction(GitAction.CreateStackedPullRequest))
        val sent = withTimeout(5_000) {
            while (daemon.calls.count { it.first == "daemon.add_user_message" } < 2) delay(10)
            daemon.calls.filter { it.first == "daemon.add_user_message" }.map { it.second.getValue("text").jsonPrimitive.content }
        }
        assertEquals("<factory-git-action>\ncreate-stacked-pull-request\n</factory-git-action>", sent[0])
        assertTrue(sent[1].contains("`gh pr create --base=feature`"))

        daemon.notify("""{"type":"droid_working_state_changed","newState":"executing_tool"}""")
        chat.state.await { it.working }
        daemon.gitDiff = diff("feature-stacked", "null", "")
        daemon.answers = mapOf(
            "daemon.resolve_pull_request_statuses" to
                """{"statuses":[{"subject":{"kind":"branch","sessionId":"$SESSION"},"branch":"feature-stacked",""" +
                """"status":{"state":"open","url":"https://github.com/owner/repo/pull/8"},"resolvedAt":1,"staleAfterMs":300000,""" +
                """"provider":"github","remoteUrl":"git@github.com:owner/repo.git"}]}""",
        )
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")

        val after = chat.changes.state.await { it.diff?.branch == "feature-stacked" && it.diff?.pullRequestStatus != null }.diff
        val availability = availabilityOf(after)
        assertEquals(RequestState.Open, availability.requestState)
        assertEquals("https://github.com/owner/repo/pull/8", availability.requestUrl)
        assertTrue(GitAction.ViewPullRequest in availability.menu)
        assertEquals(
            listOf("""{"lookups":[{"subject":{"sessionId":"$SESSION","kind":"branch"},"invalidate":true,"reason":"git_action_completed"}]}"""),
            daemon.calls.filter { it.first == "daemon.resolve_pull_request_statuses" }.map { it.second.toString() },
        )
        chat.close()
    }
}
