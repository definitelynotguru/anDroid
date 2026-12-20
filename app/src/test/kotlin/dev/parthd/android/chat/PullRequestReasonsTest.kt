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
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reason each PR lookup gives the daemon, as desktop's `ioe` names them. */
class PullRequestReasonsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun diff(status: String) =
        """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main","defaultBranch":"main",""" +
            """"remoteUrl":"git@github.com:owner/repo.git","unstagedFiles":[],"pullRequestStatus":$status}}"""

    private val resolved =
        """{"statuses":[{"subject":{"kind":"branch","sessionId":"$SESSION"},"branch":"feature","status":{"state":"open","url":"https://github.com/owner/repo/pull/8"},""" +
            """"resolvedAt":1,"staleAfterMs":300000,"provider":"github","remoteUrl":"git@github.com:owner/repo.git"}]}"""

    private suspend fun ready(daemon: ScriptedDaemon, status: String): ChatController {
        daemon.gitDiff = diff(status)
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        chat.status.await { it == ChatStatus.Ready }
        chat.changes.state.await { it.diff != null && !it.loading }
        return chat
    }

    private fun ScriptedDaemon.lookups() = calls.filter { it.first == "daemon.resolve_pull_request_statuses" }.map { it.second.toString() }

    private fun ScriptedDaemon.diffs() = calls.count { it.first == "daemon.get_git_diff" }

    private suspend fun ScriptedDaemon.turn(chat: ChatController, text: String) {
        val before = diffs()
        notify("""{"type":"droid_working_state_changed","newState":"streaming_assistant_message"}""")
        notify("""{"type":"assistant_text_delta","messageId":"a$before","blockIndex":0,"textDelta":${JsonPrimitive(text)}}""")
        chat.state.await { state -> state.working && state.items.any { it is TranscriptItem.AssistantText && it.text == text } }
        notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        withTimeout(5_000) { while (diffs() == before) delay(10) }
    }

    @Test
    fun anOrdinaryLookupSaysTheBranchResolvedWithoutSkippingTheCache() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to resolved))
        val chat = ready(daemon, "null")
        withTimeout(5_000) { while (daemon.lookups().isEmpty()) delay(10) }
        assertEquals(
            listOf("""{"lookups":[{"subject":{"sessionId":"$SESSION","kind":"branch"},"invalidate":false,"reason":"branch_resolved"}]}"""),
            daemon.lookups(),
        )
        chat.close()
    }

    @Test
    fun aPrLinkTheDroidWritesInATurnLooksThePrUpPastTheDaemonsCache() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to resolved))
        val chat = ready(daemon, """{"state":"none"}""")
        daemon.turn(chat, "Opened https://github.com/owner/repo/pull/8.")
        withTimeout(5_000) { while (daemon.lookups().isEmpty()) delay(10) }
        assertEquals(
            listOf("""{"lookups":[{"subject":{"sessionId":"$SESSION","kind":"branch"},"invalidate":true,"reason":"transcript_link"}]}"""),
            daemon.lookups(),
        )
        chat.changes.state.await { it.diff?.pullRequestStatus?.state == "open" }
        chat.close()
    }

    @Test
    fun aPrLinkWrittenInTheTurnRunningAsTheChatOpensLooksThePrUpPastTheDaemonsCache() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            loadExtra = ""","workingState":"streaming_assistant_message"""",
            answers = mapOf("daemon.resolve_pull_request_statuses" to resolved),
        )
        daemon.gitDiff = diff("""{"state":"none"}""")
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))), syntheticCredentials, broker, scope)
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.working }

        daemon.turn(chat, "Opened https://github.com/owner/repo/pull/8.")
        withTimeout(5_000) { while (daemon.lookups().isEmpty()) delay(10) }
        assertEquals(
            listOf("""{"lookups":[{"subject":{"sessionId":"$SESSION","kind":"branch"},"invalidate":true,"reason":"transcript_link"}]}"""),
            daemon.lookups(),
        )
        val availability = availabilityOf(chat.changes.state.await { it.diff?.pullRequestStatus?.state == "open" }.diff)
        assertEquals(RequestState.Open, availability.requestState)
        assertTrue(GitAction.ViewPullRequest in availability.menu)
        chat.close()
    }

    @Test
    fun aLinkAlreadyInTheTranscriptOrOneNotToAPrAsksNothing() = runBlocking {
        val earlier = """[{"id":"a0","role":"assistant","content":[{"type":"text","text":"See https://github.com/owner/repo/pull/8"}]}]"""
        val daemon = ScriptedDaemon(earlier, answers = mapOf("daemon.resolve_pull_request_statuses" to resolved))
        val chat = ready(daemon, """{"state":"none"}""")
        daemon.turn(chat, "Still https://github.com/owner/repo/pull/8, and https://github.com/owner/repo/issues/9 and https://example.com/owner/repo/pull/10")
        delay(300)
        assertEquals(emptyList<String>(), daemon.lookups())
        chat.close()
    }

    @Test
    fun blankRemoteUrlMatchesTheDiffWhileBlankBranchDoesNot() = runBlocking {
        val blankRemote =
            """{"statuses":[{"subject":{"kind":"branch","sessionId":"$SESSION"},"branch":"feature","status":{"state":"open","url":"https://github.com/owner/repo/pull/8"},""" +
                """"resolvedAt":1,"staleAfterMs":300000,"provider":"github","remoteUrl":"   "}]}"""
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to blankRemote))
        val chat = ready(daemon, "null")
        chat.changes.state.await { it.diff?.pullRequestStatus?.state == "open" }
        chat.close()

        val blankBranch =
            """{"statuses":[{"subject":{"kind":"branch","sessionId":"$SESSION"},"branch":"   ","status":{"state":"open","url":"https://github.com/owner/repo/pull/8"},""" +
                """"resolvedAt":1,"staleAfterMs":300000,"provider":"github","remoteUrl":"git@github.com:owner/repo.git"}]}"""
        val daemon2 = ScriptedDaemon("[]", answers = mapOf("daemon.resolve_pull_request_statuses" to blankBranch))
        val chat2 = ready(daemon2, "null")
        withTimeout(5_000) { while (daemon2.lookups().isEmpty()) delay(10) }
        delay(200)
        assertNull(chat2.changes.state.value.diff?.pullRequestStatus)
        chat2.close()
    }
}
