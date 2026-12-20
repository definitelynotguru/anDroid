package dev.parthd.protocol

import kotlinx.serialization.Serializable

/** One of the user's automations, or one shared with the org, from `GET /api/v0/automations`. */
@Serializable
data class Automation(
    val id: String,
    val name: String,
    val description: NullableNonBlankString = null,
    val prompt: String? = null,
    /** `schedule`, `ci`, `slack`, `webhook`, or `automation`. */
    val triggerType: String = "schedule",
    /** A cron expression, for a scheduled automation. */
    val schedule: NullableNonBlankString = null,
    /** `active`, `paused`, or `degraded`. */
    val status: String? = null,
    /** `private` or `organization`. Desktop's Shared tab lists `organization`. */
    val privacyLevel: String? = null,
    val model: NullableNonBlankString = null,
    val reasoningEffort: String? = null,
    val computerId: NullableNonBlankString = null,
    val computerName: NullableNonBlankString = null,
    val workstreamId: String? = null,
    val lastRunAt: String? = null,
    val lastRunStatus: String? = null,
    val runCount: Int? = null,
    /** Unix epoch milliseconds. */
    val createdAt: WireTimestamp? = null,
    /** Unix epoch milliseconds. */
    val updatedAt: WireTimestamp? = null,
)

/** A GitHub workflow that runs Droid, from `GET /api/v0/automations/ci/scan`. Desktop lists it under Shared. */
@Serializable
data class CiWorkflow(
    /** `owner/repo`. */
    val repoFullName: String,
    val filePath: String,
    val workflowName: String,
    /** GitHub events, such as `pull_request_target`. */
    val triggerEvents: List<String> = emptyList(),
    val scheduleCron: NullableNonBlankString = null,
    val githubUrl: NullableNonBlankString = null,
    val authoredBy: GithubAuthor? = null,
    /** `admin`, `write`, or `read`. */
    val userPermission: String? = null,
    val factoryAutomationId: String? = null,
)

@Serializable
data class GithubAuthor(
    val login: NullableNonBlankString = null,
    val name: NullableNonBlankString = null,
    val avatarUrl: NullableNonBlankString = null,
)

@Serializable
data class CiScan(val workflows: List<CiWorkflow> = emptyList(), val integration: CiIntegration = CiIntegration())

@Serializable
data class CiIntegration(val connected: Boolean = false)

/** A pending edit of a workflow, from `GET /api/v0/automations/ci/jobs`. */
@Serializable
data class CiJob(
    val id: String,
    val repoFullName: String,
    val filePath: String,
    val action: String? = null,
    /** `pending`, `ready` once its PR is open, `failed`, or `closed`. */
    val status: String? = null,
    val prUrl: NullableNonBlankString = null,
    val error: NullableNonBlankString = null,
    /** Unix epoch milliseconds. */
    val createdAt: WireTimestamp? = null,
    /** Unix epoch milliseconds. */
    val updatedAt: WireTimestamp? = null,
)

@Serializable
internal data class AutomationList(val automations: List<Automation> = emptyList())

@Serializable
internal data class CiJobList(val jobs: List<CiJob> = emptyList())
