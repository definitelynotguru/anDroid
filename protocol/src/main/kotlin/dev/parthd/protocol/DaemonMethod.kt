package dev.parthd.protocol

import kotlinx.serialization.KSerializer

/** A daemon method: its wire name and how its params and result are encoded. */
class DaemonMethod<P, R>(
    val name: String,
    val params: KSerializer<P>,
    val result: KSerializer<R>,
) {
    override fun toString(): String = name
}

object DaemonMethods {
    // Declared first: the method vals below register themselves during initialization.
    private val registry = mutableMapOf<String, DaemonMethod<*, *>>()

    /** Every method, keyed by wire name. */
    val all: Map<String, DaemonMethod<*, *>> get() = registry

    val Authenticate = method("daemon.authenticate", AuthenticateParams.serializer(), AuthenticateResult.serializer())
    val GetDefaultSettings = method("daemon.get_default_settings", NoParams.serializer(), DefaultSettings.serializer())
    val UpdateSessionDefaults =
        method("daemon.update_session_defaults", UpdateSessionDefaultsParams.serializer(), UpdateSessionDefaultsResult.serializer())
    val ListModels = method("daemon.list_models", ListModelsParams.serializer(), ListModelsResult.serializer())
    val ListAvailableSessions =
        method("daemon.list_available_sessions", ListAvailableSessionsParams.serializer(), ListAvailableSessionsResult.serializer())
    val ListOpenedSessions =
        method("daemon.list_opened_sessions", ListOpenedSessionsParams.serializer(), ListOpenedSessionsResult.serializer())
    val InitializeSession =
        method("daemon.initialize_session", InitializeSessionParams.serializer(), InitializeSessionResult.serializer())
    val LoadSession = method("daemon.load_session", LoadSessionParams.serializer(), LoadSessionResult.serializer())
    val AddUserMessage = method("daemon.add_user_message", AddUserMessageParams.serializer(), EmptyResult.serializer())
    val InterruptSession = method("daemon.interrupt_session", SessionIdParams.serializer(), EmptyResult.serializer())
    val UpdateSessionSettings =
        method("daemon.update_session_settings", UpdateSessionSettingsParams.serializer(), EmptyResult.serializer())
    val GetSessionMessages =
        method("daemon.get_session_messages", GetSessionMessagesParams.serializer(), GetSessionMessagesResult.serializer())
    val RenameSession = method("daemon.rename_session", RenameSessionParams.serializer(), SuccessResult.serializer())
    val ForkSession = method("daemon.fork_session", ForkSessionParams.serializer(), ForkSessionResult.serializer())
    val ExecuteRewind = method("daemon.execute_rewind", ExecuteRewindParams.serializer(), ExecuteRewindResult.serializer())
    val CompactSession = method("daemon.compact_session", CompactSessionParams.serializer(), CompactSessionResult.serializer())
    val ArchiveSession = method("daemon.archive_session", ArchiveSessionParams.serializer(), ArchiveSessionResult.serializer())
    val SearchSessions = method("daemon.search_sessions", SearchSessionsParams.serializer(), SearchSessionsResult.serializer())
    val GetContextBreakdown = method("daemon.get_context_breakdown", SessionIdParams.serializer(), ContextBreakdown.serializer())
    val ListCommands = method("daemon.list_commands", SessionIdParams.serializer(), ListCommandsResult.serializer())
    val ListSkills = method("daemon.list_skills", SessionIdParams.serializer(), ListSkillsResult.serializer())

    val InspectMissionReadiness =
        method("daemon.inspect_mission_readiness", CwdParams.serializer(), MissionReadiness.serializer())
    val ValidateWorkingDirectory =
        method("daemon.validate_working_directory", WorkingDirectoryParams.serializer(), WorkingDirectoryCheck.serializer())
    val AcknowledgeMissionReadinessWarning =
        method("daemon.acknowledge_mission_readiness_warning", CwdParams.serializer(), EmptyResult.serializer())
    val KillWorkerSession = method("daemon.kill_worker_session", KillWorkerSessionParams.serializer(), EmptyResult.serializer())

    val GetGitDiff = method("daemon.get_git_diff", GetGitDiffParams.serializer(), GetGitDiffResult.serializer())
    val ListGitBranches = method("daemon.list_git_branches", ListGitBranchesParams.serializer(), GitBranches.serializer())
    val GetGitBranchDivergence =
        method("daemon.get_git_branch_divergence", GetGitBranchDivergenceParams.serializer(), BranchDivergence.serializer())
    val GitCommit = method("daemon.git_commit", GitCommitParams.serializer(), SuccessResult.serializer())
    val GitPush = method("daemon.git_push", SessionIdParams.serializer(), SuccessResult.serializer())
    val CreatePr = method("daemon.create_pr", CreatePrParams.serializer(), CreatePrResult.serializer())
    val ResolvePullRequestStatuses = method(
        "daemon.resolve_pull_request_statuses",
        ResolvePullRequestStatusesParams.serializer(),
        ResolvePullRequestStatusesResult.serializer(),
    )

    val ListFiles = method("daemon.list_files", ListFilesParams.serializer(), FileList.serializer())
    val SearchFiles = method("daemon.search_files", SearchFilesParams.serializer(), FileSearchResult.serializer())
    val GetWorkspaceFileContent =
        method("daemon.get_workspace_file_content", GetFileContentParams.serializer(), FileContent.serializer())
    val WriteWorkspaceFileContent =
        method("daemon.write_workspace_file_content", WriteFileContentParams.serializer(), WriteFileContentResult.serializer())

    val CreateTerminal = method("daemon.create_terminal", CreateTerminalParams.serializer(), CreateTerminalResult.serializer())
    val WriteTerminalData = method("daemon.write_terminal_data", WriteTerminalDataParams.serializer(), SuccessResult.serializer())
    val ResizeTerminal = method("daemon.resize_terminal", ResizeTerminalParams.serializer(), SuccessResult.serializer())
    val CloseTerminal = method("daemon.close_terminal", TerminalParams.serializer(), SuccessResult.serializer())
    val ListTerminals = method("daemon.list_terminals", SessionIdParams.serializer(), ListTerminalsResult.serializer())

    private fun <P, R> method(name: String, params: KSerializer<P>, result: KSerializer<R>): DaemonMethod<P, R> =
        DaemonMethod(name, params, result).also { registry[name] = it }
}
