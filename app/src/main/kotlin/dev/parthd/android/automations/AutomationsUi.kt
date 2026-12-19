package dev.parthd.android.automations

import dev.parthd.protocol.Automation
import dev.parthd.protocol.CiJob
import dev.parthd.protocol.CiWorkflow
import java.net.URI

internal const val AUTOMATIONS_WEB_URL = "https://app.factory.ai/automations"

internal enum class AutomationsTab {
    Private,
    Shared,
}

internal enum class TriggerFilter {
    All,
    Schedule,
    GitHub,
    Slack,
    Webhook,
    Automation,
}

internal enum class StatusFilter {
    All,
    Active,
    Paused,
    Degraded,
}

internal enum class AutomationStatus {
    Active,
    Paused,
    Degraded,
}

internal sealed interface AutomationItem {
    val key: String
    val title: String
    val triggerFilter: TriggerFilter
    val status: AutomationStatus
    val lastRunFailed: Boolean get() = false

    data class Managed(val automation: Automation) : AutomationItem {
        override val key: String = "automation:${automation.id}"
        override val title: String = automation.name
        override val triggerFilter: TriggerFilter = triggerFilterFor(automation.triggerType)
        override val status: AutomationStatus = automationStatusFor(automation.status)
        override val lastRunFailed: Boolean = isFailedRunStatus(automation.lastRunStatus)
    }

    data class Workflow(val workflow: CiWorkflow, val jobs: List<CiJob>) : AutomationItem {
        override val key: String = "workflow:${workflow.repoFullName}:${workflow.filePath}"
        override val title: String = workflow.workflowName
        override val triggerFilter: TriggerFilter = TriggerFilter.GitHub
        // CiJob tracks pending workflow edits/PRs, not workflow runs, so edit failures stay in Recent jobs.
        override val status: AutomationStatus = AutomationStatus.Active
    }
}

internal fun AutomationLists.itemsFor(tab: AutomationsTab): List<AutomationItem> = when (tab) {
    AutomationsTab.Private -> unshared.map(AutomationItem::Managed)
    AutomationsTab.Shared -> {
        val jobsByWorkflow = ciJobs.groupBy { it.repoFullName to it.filePath }
        val sharedItems = shared.map(AutomationItem::Managed)
        val workflowItems = ciWorkflows.map { workflow ->
            val matched = jobsByWorkflow[workflow.repoFullName to workflow.filePath]
                .orEmpty()
                .sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }
            AutomationItem.Workflow(workflow, matched)
        }
        sharedItems + workflowItems
    }
}.distinctBy { it.key }

internal fun AutomationLists.countFor(tab: AutomationsTab): Int = itemsFor(tab).size

internal fun AutomationItem.runsOnLabel(cloudLabel: String, computerLabel: String): String = when (this) {
    is AutomationItem.Managed -> automation.computerName?.trim()?.takeIf { it.isNotEmpty() }
        ?: automation.computerId?.trim()?.takeIf { it.isNotEmpty() }?.let { computerLabel }
        ?: cloudLabel
    is AutomationItem.Workflow -> workflow.repoFullName.trim().ifEmpty { cloudLabel }
}

internal fun AutomationItem.matches(
    query: String,
    trigger: TriggerFilter,
    status: StatusFilter,
    cloudLabel: String,
    computerLabel: String,
): Boolean {
    if (trigger != TriggerFilter.All && triggerFilter != trigger) return false
    if (!matchesStatus(status)) return false
    val q = query.trim()
    if (q.isEmpty()) return true
    val fields = when (this) {
        is AutomationItem.Managed -> listOfNotNull(
            automation.name,
            automation.description,
            automation.triggerType,
            triggerSearchKeyword(triggerFilter),
            automation.schedule,
            automation.schedule?.let(::formatSchedule),
            runsOnLabel(cloudLabel, computerLabel),
            automation.model,
        )
        is AutomationItem.Workflow -> listOfNotNull(
            workflow.workflowName,
            workflow.repoFullName,
            workflow.filePath,
            "github",
            workflow.scheduleCron,
            workflow.scheduleCron?.let(::formatSchedule),
            workflow.authoredBy?.name,
            workflow.authoredBy?.login,
        ) + workflow.triggerEvents + workflow.triggerEvents.map(::formatEventName)
    }
    return fields.any { it.contains(q, ignoreCase = true) }
}

private fun AutomationItem.matchesStatus(filter: StatusFilter): Boolean = when (filter) {
    StatusFilter.All -> true
    StatusFilter.Active -> status == AutomationStatus.Active
    StatusFilter.Paused -> status == AutomationStatus.Paused
    StatusFilter.Degraded -> status == AutomationStatus.Degraded
}

private fun triggerSearchKeyword(filter: TriggerFilter): String = when (filter) {
    TriggerFilter.All -> ""
    TriggerFilter.Schedule -> "schedule"
    TriggerFilter.GitHub -> "github"
    TriggerFilter.Slack -> "slack"
    TriggerFilter.Webhook -> "webhook"
    TriggerFilter.Automation -> "automation"
}

internal fun triggerFilterFor(triggerType: String): TriggerFilter = when (triggerType.trim().lowercase()) {
    "schedule", "scheduled", "cron" -> TriggerFilter.Schedule
    "ci", "github" -> TriggerFilter.GitHub
    "slack" -> TriggerFilter.Slack
    "webhook" -> TriggerFilter.Webhook
    "automation" -> TriggerFilter.Automation
    else -> TriggerFilter.Automation
}

internal fun automationStatusFor(status: String?): AutomationStatus =
    when (status?.trim()?.lowercase()) {
        "paused", "disabled" -> AutomationStatus.Paused
        "degraded", "failed", "error" -> AutomationStatus.Degraded
        else -> AutomationStatus.Active
    }

internal fun isFailedRunStatus(lastRunStatus: String?): Boolean =
    lastRunStatus?.trim()?.lowercase() in FAILURE_STATUSES

internal fun formatEventName(event: String): String =
    event.trim().replace('_', ' ')

/** Converts common 5-field cron expressions to compact readable copy; returns other expressions verbatim. */
internal fun formatSchedule(cron: String): String {
    val trimmed = cron.trim()
    val parts = trimmed.split(WHITESPACE)
    if (parts.size != 5) return trimmed
    val (minute, hour, dom, month, dow) = parts
    if (dom != "*" || month != "*") return trimmed
    if (minute == "0" && hour == "*" && dow == "*") return "every hour"
    if (minute.startsWith("*/") && hour == "*" && dow == "*") {
        val step = minute.removePrefix("*/").toIntOrNull()
        if (step != null && step in 1..59) return "every ${step}m"
    }
    if (minute == "0" && hour.startsWith("*/") && dow == "*") {
        val step = hour.removePrefix("*/").toIntOrNull()
        if (step != null && step in 1..23) return "every ${step}h"
    }
    val m = minute.toIntOrNull()
    val h = hour.toIntOrNull()
    if (m != null && m in 0..59 && h != null && h in 0..23) {
        val time = "%02d:%02d".format(h, m)
        return when (dow) {
            "*" -> "every day $time"
            "1-5" -> "weekdays $time"
            else -> trimmed
        }
    }
    return trimmed
}

internal fun trustedGithubWorkflowUrl(url: String?): String? =
    trustedHttpsUrl(url, host = "github.com", pathPattern = GITHUB_WORKFLOW_PATH)

internal fun trustedGithubPrUrl(url: String?): String? =
    trustedHttpsUrl(url, host = "github.com", pathPattern = GITHUB_PR_PATH)

internal fun trustedFactoryWebUrl(url: String?): String? =
    trustedHttpsUrl(url, host = "app.factory.ai", pathPattern = FACTORY_AUTOMATION_PATH)

private fun trustedHttpsUrl(url: String?, host: String, pathPattern: Regex): String? {
    val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val rawPath = uri.rawPath.orEmpty()
    val decodedPath = uri.path.orEmpty()
    val hasUnsafePath = rawPath.contains('\\') ||
        decodedPath.contains('\\') ||
        ENCODED_TRAVERSAL_CHARS.containsMatchIn(rawPath) ||
        rawPath.split('/').any { it == "." || it == ".." } ||
        decodedPath.split('/').any { it == "." || it == ".." }
    val ok = uri.scheme?.equals("https", ignoreCase = true) == true &&
        uri.rawUserInfo == null &&
        uri.port == -1 &&
        uri.host?.lowercase() == host &&
        !hasUnsafePath &&
        pathPattern.matches(rawPath)
    return if (ok) uri.toString() else null
}

internal fun automationWebUrl(id: String): String {
    val safeId = id.trim()
    if (safeId.isEmpty() || safeId == "." || safeId == ".." || !SAFE_PATH_SEGMENT.matches(safeId)) return AUTOMATIONS_WEB_URL
    return "$AUTOMATIONS_WEB_URL/$safeId"
}

private val FAILURE_STATUSES = setOf("failed", "error", "degraded")
private val ENCODED_TRAVERSAL_CHARS = Regex("%(?:2e|2f|5c)", RegexOption.IGNORE_CASE)
private val WHITESPACE = Regex("\\s+")
private val SAFE_PATH_SEGMENT = Regex("[A-Za-z0-9._-]+")
private val GITHUB_WORKFLOW_PATH = Regex("^/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/(?:blob|tree|actions)/.+$")
private val GITHUB_PR_PATH = Regex("^/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/pull/\\d+(?:/.*)?$")
private val FACTORY_AUTOMATION_PATH = Regex("^/automations(?:/[A-Za-z0-9._-]+)?$")
