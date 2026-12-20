package dev.parthd.android.automations

import dev.parthd.protocol.Automation
import dev.parthd.protocol.CiJob
import dev.parthd.protocol.CiWorkflow
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.GithubAuthor
import dev.parthd.protocol.NonBlankString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationsUiTest {
    private val privateSchedule = Automation(
        id = "a1",
        name = "Nightly gate on main",
        description = NonBlankString("Runs the full build gate overnight"),
        prompt = "Run all checks and post failures.",
        triggerType = "schedule",
        schedule = NonBlankString("0 2 * * *"),
        status = "active",
        privacyLevel = "private",
        computerName = NonBlankString("build-runner"),
    )

    private val privateGithub = Automation(
        id = "a2",
        name = "Triage new GitHub issues",
        description = NonBlankString("issue opened"),
        triggerType = "ci",
        status = "paused",
        privacyLevel = "private",
    )

    private val sharedSlack = Automation(
        id = "a3",
        name = "Escalation summary",
        triggerType = "slack",
        status = "active",
        privacyLevel = "organization",
        lastRunStatus = "failed",
    )

    private val workflow = CiWorkflow(
        repoFullName = "example-org/example-repo",
        filePath = ".github/workflows/droid-review.yml",
        workflowName = "Droid Review",
        triggerEvents = listOf("pull_request_target", "issue_comment"),
        githubUrl = NonBlankString("https://github.com/example-org/example-repo/blob/main/.github/workflows/droid-review.yml"),
        authoredBy = GithubAuthor(login = NonBlankString("example-author"), name = NonBlankString("Example Author")),
        userPermission = "write",
    )

    private val failedJob = CiJob(
        id = "j1",
        repoFullName = "example-org/example-repo",
        filePath = ".github/workflows/droid-review.yml",
        action = "update",
        status = "failed",
        error = NonBlankString("Branch protection rejected push"),
        updatedAt = 2_000L,
    )

    private val olderReadyJob = CiJob(
        id = "j0",
        repoFullName = "example-org/example-repo",
        filePath = ".github/workflows/droid-review.yml",
        action = "create",
        status = "ready",
        prUrl = NonBlankString("https://github.com/example-org/example-repo/pull/12"),
        updatedAt = 1_000L,
    )

    @Test
    fun itemsForSplitsPrivateAndSharedWithMatchedCiJobs() {
        val lists = AutomationLists(
            automations = listOf(privateSchedule, privateGithub, sharedSlack),
            ciWorkflows = listOf(workflow),
            ciJobs = listOf(olderReadyJob, failedJob),
            githubConnected = true,
        )

        val priv = lists.itemsFor(AutomationsTab.Private)
        assertEquals(listOf("Nightly gate on main", "Triage new GitHub issues"), priv.map { it.title })

        val shared = lists.itemsFor(AutomationsTab.Shared)
        assertEquals(listOf("Escalation summary", "Droid Review"), shared.map { it.title })

        // Failed CI edit jobs attach to the workflow for detail display without marking the running workflow degraded.
        val wfItem = shared[1] as AutomationItem.Workflow
        assertEquals(listOf("j1", "j0"), wfItem.jobs.map { it.id })
        assertEquals(AutomationStatus.Active, wfItem.status)
    }

    @Test
    fun runsOnLabelUsesComputerFallbackWhenComputerIdPresentAndRepoForWorkflows() {
        val computerIdOnly = privateGithub.copy(id = "a4", computerId = NonBlankString("comp-42"), computerName = null)
        val blankComputerName = FrameCodec.json.decodeFromString(
            Automation.serializer(),
            """{"id":"a5","name":"Issue triage","computerId":"comp-42","computerName":"   "}""",
        )
        val blankComputerId = FrameCodec.json.decodeFromString(
            Automation.serializer(),
            """{"id":"a6","name":"Issue triage","computerId":"   "}""",
        )

        assertEquals("build-runner", AutomationItem.Managed(privateSchedule).runsOnLabel("Cloud", "Computer"))
        assertEquals("Computer", AutomationItem.Managed(computerIdOnly).runsOnLabel("Cloud", "Computer"))
        assertEquals("Computer", AutomationItem.Managed(blankComputerName).runsOnLabel("Cloud", "Computer"))
        assertEquals("Cloud", AutomationItem.Managed(blankComputerId).runsOnLabel("Cloud", "Computer"))
        assertEquals("Cloud", AutomationItem.Managed(privateGithub).runsOnLabel("Cloud", "Computer"))
        assertEquals("example-org/example-repo", AutomationItem.Workflow(workflow, emptyList()).runsOnLabel("Cloud", "Computer"))

        val computerItem = AutomationItem.Managed(computerIdOnly)
        assertTrue(computerItem.matches("computer", TriggerFilter.All, StatusFilter.All, "Cloud", "Computer"))
        assertFalse(computerItem.matches("cloud", TriggerFilter.All, StatusFilter.All, "Cloud", "Computer"))
    }

    @Test
    fun formatScheduleHandlesCommonCronPatternsAndKeepsComplexVerbatim() {
        assertEquals("every day 02:00", formatSchedule("0 2 * * *"))
        assertEquals("weekdays 09:30", formatSchedule("30 9 * * 1-5"))
        assertEquals("every hour", formatSchedule("0 * * * *"))
        assertEquals("every 15m", formatSchedule("*/15 * * * *"))
        assertEquals("every 4h", formatSchedule("0 */4 * * *"))
        assertEquals("0 9 1 * *", formatSchedule("0 9 1 * *"))
        assertEquals("custom expr", formatSchedule("custom expr"))
    }

    @Test
    fun triggerAndStatusMappingsCoverApiValuesAndStayDisjoint() {
        assertEquals(TriggerFilter.Schedule, triggerFilterFor("schedule"))
        assertEquals(TriggerFilter.Schedule, triggerFilterFor("cron"))
        assertEquals(TriggerFilter.GitHub, triggerFilterFor("ci"))
        assertEquals(TriggerFilter.GitHub, triggerFilterFor("GitHub"))
        assertEquals(TriggerFilter.Webhook, triggerFilterFor("Webhook"))
        assertEquals(TriggerFilter.Slack, triggerFilterFor(" slack "))
        assertEquals(TriggerFilter.Automation, triggerFilterFor("automation"))
        assertEquals(TriggerFilter.Automation, triggerFilterFor("custom"))

        assertEquals(AutomationStatus.Paused, automationStatusFor("disabled"))
        assertEquals(AutomationStatus.Paused, automationStatusFor("paused"))
        assertEquals(AutomationStatus.Degraded, automationStatusFor("degraded"))
        assertEquals(AutomationStatus.Degraded, automationStatusFor("failed"))
        assertEquals(AutomationStatus.Degraded, automationStatusFor("error"))
        assertEquals(AutomationStatus.Active, automationStatusFor(null))
        assertEquals(AutomationStatus.Active, automationStatusFor("active"))

        // An active automation whose last run failed stays Active while still flagging lastRunFailed separately.
        val failedRunItem = AutomationItem.Managed(sharedSlack)
        assertEquals(AutomationStatus.Active, failedRunItem.status)
        assertTrue(failedRunItem.lastRunFailed)
        assertTrue(failedRunItem.matches("", TriggerFilter.Slack, StatusFilter.Active, "Cloud", "Computer"))
        assertFalse(failedRunItem.matches("", TriggerFilter.Slack, StatusFilter.Degraded, "Cloud", "Computer"))
        assertFalse(failedRunItem.matches("", TriggerFilter.Webhook, StatusFilter.All, "Cloud", "Computer"))

        val degradedItem = AutomationItem.Managed(sharedSlack.copy(status = "degraded"))
        assertEquals(AutomationStatus.Degraded, degradedItem.status)
        assertTrue(degradedItem.matches("", TriggerFilter.Slack, StatusFilter.Degraded, "Cloud", "Computer"))
        assertFalse(degradedItem.matches("", TriggerFilter.Slack, StatusFilter.Active, "Cloud", "Computer"))
    }

    @Test
    fun matchesFiltersByTriggerStatusAndQuery() {
        val scheduleItem = AutomationItem.Managed(privateSchedule)
        val pausedItem = AutomationItem.Managed(privateGithub)
        val wfItem = AutomationItem.Workflow(workflow, listOf(failedJob))

        assertTrue(scheduleItem.matches("nightly", TriggerFilter.Schedule, StatusFilter.Active, "Cloud", "Computer"))
        assertTrue(scheduleItem.matches("02:00", TriggerFilter.All, StatusFilter.All, "Cloud", "Computer"))
        assertTrue(scheduleItem.matches("build-runner", TriggerFilter.All, StatusFilter.All, "Cloud", "Computer"))
        assertFalse(scheduleItem.matches("nightly", TriggerFilter.GitHub, StatusFilter.All, "Cloud", "Computer"))
        assertFalse(scheduleItem.matches("nightly", TriggerFilter.All, StatusFilter.Paused, "Cloud", "Computer"))

        assertTrue(pausedItem.matches("cloud", TriggerFilter.GitHub, StatusFilter.Paused, "Cloud", "Computer"))
        assertFalse(pausedItem.matches("cloud", TriggerFilter.GitHub, StatusFilter.Active, "Cloud", "Computer"))

        assertTrue(wfItem.matches("pull request target", TriggerFilter.GitHub, StatusFilter.Active, "Cloud", "Computer"))
        assertFalse(wfItem.matches("pull request target", TriggerFilter.GitHub, StatusFilter.Degraded, "Cloud", "Computer"))
        assertTrue(wfItem.matches("example-author", TriggerFilter.All, StatusFilter.All, "Cloud", "Computer"))
    }

    @Test
    fun trustedUrlValidationRestrictsHostsUserInfoAndPaths() {
        assertEquals(
            "https://github.com/example-org/example-repo/blob/main/.github/workflows/ci.yml",
            trustedGithubWorkflowUrl("https://github.com/example-org/example-repo/blob/main/.github/workflows/ci.yml"),
        )
        assertEquals(
            "https://github.com/example-org/example-repo/actions/workflows/ci.yml",
            trustedGithubWorkflowUrl("https://github.com/example-org/example-repo/actions/workflows/ci.yml"),
        )
        assertNull(trustedGithubWorkflowUrl("https://github.com@evil.example/org/repo/blob/main/.github/workflows/ci.yml"))
        assertNull(trustedGithubWorkflowUrl("https://evil.example/org/repo/blob/main/.github/workflows/ci.yml"))
        assertNull(trustedGithubWorkflowUrl("http://github.com/org/repo/blob/main/.github/workflows/ci.yml"))
        assertNull(trustedGithubWorkflowUrl("javascript:alert(1)"))
        assertNull(trustedGithubWorkflowUrl("https://github.com:8443/org/repo/blob/main/ci.yml"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/../../evil"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/./evil"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/.%2e/evil"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/%2e./evil"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/%2e%2e/evil"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/%2E%2E/evil"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/a%2fb.yml"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/a%2Fb.yml"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/a%5cb.yml"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/blob/main/a%5Cb.yml"))
        assertNull(trustedGithubWorkflowUrl("https://github.com/org/repo/pull/1"))
        assertNull(trustedGithubWorkflowUrl(null))

        assertEquals(
            "https://github.com/example-org/example-repo/pull/12",
            trustedGithubPrUrl("https://github.com/example-org/example-repo/pull/12"),
        )
        assertNull(trustedGithubPrUrl("https://github.com@evil.example/org/repo/pull/12"))
        assertNull(trustedGithubPrUrl("https://evil.example/org/repo/pull/12"))
        assertNull(trustedGithubPrUrl("http://github.com/org/repo/pull/12"))
        assertNull(trustedGithubPrUrl("https://github.com/org/repo/issues/12"))
        assertNull(trustedGithubPrUrl("https://github.com/org/repo/pull/12/../../evil"))
        assertNull(trustedGithubPrUrl("https://github.com/org/repo/pull/12/.%2e/evil"))
        assertNull(trustedGithubPrUrl("https://github.com/org/repo/pull/12/%2e./evil"))
        assertNull(trustedGithubPrUrl("https://github.com/org/repo/pull/12/%2e%2e/evil"))
        assertNull(trustedGithubPrUrl("https://github.com/org/repo/pull/12/%2f/evil"))
        assertNull(trustedGithubPrUrl("https://github.com/org/repo/pull/12/%5c/evil"))
        assertNull(trustedGithubPrUrl("https://github.com/org/repo/pull/12 with space"))

        assertEquals("https://app.factory.ai/automations/a1", trustedFactoryWebUrl("https://app.factory.ai/automations/a1"))
        assertNull(trustedFactoryWebUrl("https://app.factory.ai/automations/."))
        assertNull(trustedFactoryWebUrl("https://app.factory.ai/automations/.."))
        assertNull(trustedFactoryWebUrl("https://app.factory.ai/automations/.%2e"))
        assertNull(trustedFactoryWebUrl("https://app.factory.ai@evil.example/automations/a1"))
        assertNull(trustedFactoryWebUrl("https://evil.example/automations/a1"))

        assertEquals("https://app.factory.ai/automations/auto_1-2.3", automationWebUrl("auto_1-2.3"))
        assertEquals("https://app.factory.ai/automations", automationWebUrl("."))
        assertEquals("https://app.factory.ai/automations", automationWebUrl(".."))
        assertEquals("https://app.factory.ai/automations", automationWebUrl("../escape"))
        assertEquals("https://app.factory.ai/automations", automationWebUrl("  "))
    }
}
