package dev.parthd.android.automations

import dev.parthd.protocol.Automation
import dev.parthd.protocol.CiJob
import dev.parthd.protocol.CiWorkflow
import dev.parthd.protocol.GithubAuthor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationsUiTest {
    private val privateSchedule = Automation(
        id = "a1",
        name = "Nightly gate on main",
        description = "Runs the full build gate overnight",
        prompt = "Run all checks and post failures.",
        triggerType = "schedule",
        schedule = "0 2 * * *",
        status = "active",
        privacyLevel = "private",
        computerName = "build-runner",
    )

    private val privateGithub = Automation(
        id = "a2",
        name = "Triage new GitHub issues",
        description = "issue opened",
        triggerType = "ci",
        status = "paused",
        privacyLevel = "private",
    )

    private val sharedSlack = Automation(
        id = "a3",
        name = "Escalation summary",
        triggerType = "slack",
        status = "degraded",
        privacyLevel = "organization",
        lastRunStatus = "failed",
    )

    private val workflow = CiWorkflow(
        repoFullName = "example-org/example-repo",
        filePath = ".github/workflows/droid-review.yml",
        workflowName = "Droid Review",
        triggerEvents = listOf("pull_request_target", "issue_comment"),
        githubUrl = "https://github.com/example-org/example-repo/blob/main/.github/workflows/droid-review.yml",
        authoredBy = GithubAuthor(login = "example-author", name = "Example Author"),
        userPermission = "write",
    )

    private val failedJob = CiJob(
        id = "j1",
        repoFullName = "example-org/example-repo",
        filePath = ".github/workflows/droid-review.yml",
        action = "update",
        status = "failed",
        error = "Branch protection rejected push",
        updatedAt = 2_000L,
    )

    private val olderReadyJob = CiJob(
        id = "j0",
        repoFullName = "example-org/example-repo",
        filePath = ".github/workflows/droid-review.yml",
        action = "create",
        status = "ready",
        prUrl = "https://github.com/example-org/example-repo/pull/12",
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

        val wfItem = shared[1] as AutomationItem.Workflow
        assertEquals(listOf("j1", "j0"), wfItem.jobs.map { it.id })
        assertEquals(AutomationStatus.Degraded, wfItem.status)
        assertTrue(wfItem.hasFailureIndicator())
    }

    @Test
    fun runsOnLabelFallsBackToCloudAndUsesRepoForWorkflows() {
        assertEquals("build-runner", AutomationItem.Managed(privateSchedule).runsOnLabel("Cloud"))
        assertEquals("Cloud", AutomationItem.Managed(privateGithub).runsOnLabel("Cloud"))
        assertEquals("example-org/example-repo", AutomationItem.Workflow(workflow, emptyList()).runsOnLabel("Cloud"))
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
    fun matchesFiltersByTriggerStatusAndQuery() {
        val scheduleItem = AutomationItem.Managed(privateSchedule)
        val pausedItem = AutomationItem.Managed(privateGithub)
        val wfItem = AutomationItem.Workflow(workflow, listOf(failedJob))

        assertTrue(scheduleItem.matches("nightly", TriggerFilter.Schedule, StatusFilter.Active, "Cloud"))
        assertTrue(scheduleItem.matches("02:00", TriggerFilter.All, StatusFilter.All, "Cloud"))
        assertTrue(scheduleItem.matches("build-runner", TriggerFilter.All, StatusFilter.All, "Cloud"))
        assertFalse(scheduleItem.matches("nightly", TriggerFilter.GitHub, StatusFilter.All, "Cloud"))
        assertFalse(scheduleItem.matches("nightly", TriggerFilter.All, StatusFilter.Paused, "Cloud"))

        assertTrue(pausedItem.matches("cloud", TriggerFilter.GitHub, StatusFilter.Paused, "Cloud"))
        assertFalse(pausedItem.matches("cloud", TriggerFilter.GitHub, StatusFilter.Active, "Cloud"))

        assertTrue(wfItem.matches("pull request target", TriggerFilter.GitHub, StatusFilter.Degraded, "Cloud"))
        assertTrue(wfItem.matches("example-author", TriggerFilter.All, StatusFilter.All, "Cloud"))
    }

    @Test
    fun urlValidationAllowsHttpsOnlyAndSanitizesAutomationIds() {
        assertTrue(isSafeWebUrl("https://app.factory.ai/automations/a1"))
        assertTrue(isSafeWebUrl("https://github.com/example-org/example-repo/pull/1"))
        assertFalse(isSafeWebUrl("http://example.com"))
        assertFalse(isSafeWebUrl("javascript:alert(1)"))
        assertFalse(isSafeWebUrl("file:///etc/passwd"))
        assertFalse(isSafeWebUrl("https://"))
        assertFalse(isSafeWebUrl("https://example.com/with space"))
        assertFalse(isSafeWebUrl(null))

        assertEquals("https://app.factory.ai/automations/auto_1-2.3", automationWebUrl("auto_1-2.3"))
        assertEquals("https://app.factory.ai/automations", automationWebUrl("../escape"))
        assertEquals("https://app.factory.ai/automations", automationWebUrl("  "))
    }
}
