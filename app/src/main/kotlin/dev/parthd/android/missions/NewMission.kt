package dev.parthd.android.missions

import dev.parthd.android.Fenced
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.describe
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.machines.isMissingFolder
import dev.parthd.android.machines.missingFolderMessage
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.CwdParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.MissionReadiness
import dev.parthd.protocol.NoParams
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.SessionTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.UUID

data class MissionDraft(val machineId: String, val cwd: String, val name: String, val goal: String)

sealed interface NewMissionState {
    data object Idle : NewMissionState

    /** `inspect_mission_readiness`, then initialize and the goal. */
    data object Starting : NewMissionState

    /**
     * The repository is not agent-ready; "Proceed anyway" continues with [draft]. [reportHint] is
     * set when running a readiness report would answer the warning.
     */
    data class NotReady(val draft: MissionDraft, val reason: String, val reportHint: Boolean = false) : NewMissionState

    data class Created(val machineId: String, val sessionId: String) : NewMissionState

    /** [unsent] is a mission that was created but never got its goal, so a retry can resend it. */
    data class Failed(val message: String, val unsent: UnsentGoal? = null) : NewMissionState
}

/** The orchestrator [draft] created as [sessionId], still waiting for its goal. */
data class UnsentGoal(val draft: MissionDraft, val sessionId: String)

private const val READINESS_RISK = " Missions can only run effectively when there are strong validation capabilities built into the project. " +
    "By proceeding, you are claiming that these capabilities exist or taking the risk that the Mission will incorrectly infer how to QA your application."

/** Desktop's readiness warnings, word for word. */
fun readinessReason(warning: MissionReadiness.ReadinessWarning): String = when (warning.state) {
    "low_score" -> "You are about to run a Mission on a repository that is not yet agent-ready enough for this. Your current score is a ${warning.level ?: 0}/5."
    "no_report" -> "You are about to run a Mission on a repository that has no agent readiness report yet, so we cannot confirm it is agent-ready enough for this."
    "no_remote" -> "You are about to run a Mission on a git repository that has no remote configured, so we cannot evaluate its agent readiness."
    "no_git" -> "You are about to run a Mission on a folder that is not a git repository, so we cannot evaluate its agent readiness."
    else -> "You are about to run a Mission on a repository that may not be agent-ready enough for this."
} + READINESS_RISK

/** A report can be run, or run again, only where desktop can score the repository. */
private fun canReport(warning: MissionReadiness.ReadinessWarning) = warning.state == "no_report" || warning.state == "low_score"

/**
 * Desktop's Missions v1 start: a readiness check, then `initialize_session` in mission mode as an
 * orchestrator tagged with its own session id as the mission id, then the goal as the first message.
 */
class MissionCreator(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, ReadyStretch>>,
    private val credentials: CredentialSource,
    private val debug: DebugLog = DebugLog.None,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val onTurnStarted: () -> Unit = {},
) {
    private data class MissionCore(
        val state: NewMissionState = NewMissionState.Idle,
        val closed: Boolean = false,
    )

    private val _state = MutableStateFlow<NewMissionState>(NewMissionState.Idle)
    val state: StateFlow<NewMissionState> = _state.asStateFlow()

    private val holder: Fenced<MissionCore> = Fenced(MissionCore()) { _state.update { holder.value.state } }

    private val jobLock = Any()
    private var running: Job? = null

    fun start(draft: MissionDraft) {
        val clean = draft.copy(cwd = draft.cwd.trim(), name = draft.name.trim(), goal = draft.goal.trim())
        if (clean.name.isEmpty() || clean.goal.isEmpty() || clean.cwd.isEmpty()) {
            holder.invalidateIf({ !it.closed && it.state != NewMissionState.Starting }) { core ->
                val unsent = (core.state as? NewMissionState.Failed)?.unsent
                core.copy(state = NewMissionState.Failed("Name the mission, describe its goal, and choose a folder.", unsent))
            }
            return
        }
        var reused: UnsentGoal? = null
        val ticket = holder.beginIf({ !it.closed && it.state != NewMissionState.Starting }) { core ->
            val unsent = (core.state as? NewMissionState.Failed)?.unsent
            reused = unsent?.takeIf { it.draft.copy(goal = clean.goal) == clean }
            core.copy(state = NewMissionState.Starting)
        } ?: return
        val resend = reused
        if (resend != null) {
            launchWork(ticket, clean, keep = resend) { connection -> sendGoal(connection, clean, resend.sessionId) }
        } else {
            launchWork(ticket, clean) { connection ->
                // Desktop treats a readiness check that fails as ok, so it never blocks a mission, unless the folder is missing.
                val warning = try {
                    connection.call(DaemonMethods.InspectMissionReadiness, CwdParams(clean.cwd)).warning
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    debug.record(Category.Sessions, "inspect_mission_readiness failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                    if (isMissingFolder(e)) return@launchWork NewMissionState.Failed(missingFolderMessage(clean.cwd))
                    null
                }
                if (warning != null && warning.state != "ok") NewMissionState.NotReady(clean, readinessReason(warning), canReport(warning)) else launch(connection, clean)
            }
        }
    }

    /** "Proceed anyway": acknowledges the warning for the folder and starts the mission. */
    fun proceed() {
        var draft: MissionDraft? = null
        val ticket = holder.beginIf({ !it.closed && it.state is NewMissionState.NotReady }) { core ->
            draft = (core.state as NewMissionState.NotReady).draft
            core.copy(state = NewMissionState.Starting)
        } ?: return
        val chosen = draft ?: return
        launchWork(ticket, chosen) { connection ->
            try {
                connection.call(DaemonMethods.AcknowledgeMissionReadinessWarning, CwdParams(chosen.cwd))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "acknowledge_mission_readiness_warning failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            }
            launch(connection, chosen)
        }
    }

    fun acknowledge() {
        holder.invalidateIf({ !it.closed }) { it.copy(state = NewMissionState.Idle) }
    }

    fun close() {
        holder.invalidate { MissionCore(state = NewMissionState.Idle, closed = true) }
        val active = synchronized(jobLock) { running.also { running = null } }
        active?.cancel()
    }

    /** [keep] is the unsent mission a failure still owes its goal to, so the next retry does not create another. */
    private fun launchWork(ticket: Fenced.Ticket, draft: MissionDraft, keep: UnsentGoal? = null, block: suspend (ReadyStretch) -> NewMissionState) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val next = try {
                block(connections.value[draft.machineId] ?: throw IOException("The machine is not connected."))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "new mission failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                NewMissionState.Failed(if (isMissingFolder(e)) missingFolderMessage(draft.cwd) else describe(e), keep)
            }
            holder.commit(ticket) { it.copy(state = next) }
        }
        val admitted = synchronized(jobLock) {
            if (holder.isCurrent(ticket)) {
                running = job
                true
            } else {
                false
            }
        }
        if (!admitted) {
            job.cancel()
            return
        }
        // Taken before the readiness check, which the user may not wait out in the app.
        onTurnStarted()
        job.start()
    }

    private suspend fun launch(stretch: ReadyStretch, draft: MissionDraft): NewMissionState {
        val credential = credentials.freshCredential(forceRefresh = false) ?: throw IOException("You are signed out.")
        val autonomy = try {
            stretch.call(DaemonMethods.GetDefaultSettings, NoParams).autonomyLevel
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        // Desktop picks the session id itself, so the orchestrator tag can name it as the mission.
        val sessionId = newId()
        val result = stretch.call(
            DaemonMethods.InitializeSession,
            InitializeSessionParams(
                cwd = draft.cwd,
                token = credential.bearer,
                sessionId = sessionId,
                autonomyLevel = autonomy,
                interactionMode = MODE_MISSION,
                title = draft.name,
                decompSessionType = ROLE_ORCHESTRATOR,
                tags = listOf(SessionTag(MISSION_TAG, mapOf("role" to ROLE_ORCHESTRATOR, "missionId" to sessionId))),
            ),
        )
        // A droid without missions answers with a plain session, which must not pass as a mission.
        // Any droid that runs missions knows the mode setting, so a session that reports none is plain too.
        val mode = result.settings.interactionMode
        if (mode != MODE_MISSION) {
            debug.record(Category.Sessions, "mission started out of mission mode", data = buildJsonObject { put("interactionMode", mode) })
            return NewMissionState.Failed("The machine started a plain session instead of a mission. Its droid may not support missions yet.")
        }
        return sendGoal(stretch, draft, result.sessionId)
    }

    private suspend fun sendGoal(stretch: ReadyStretch, draft: MissionDraft, sessionId: String): NewMissionState = try {
        stretch.call(DaemonMethods.AddUserMessage, AddUserMessageParams(sessionId, draft.goal))
        NewMissionState.Created(draft.machineId, sessionId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        debug.record(Category.Sessions, "mission goal failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
        NewMissionState.Failed("The mission was created but its goal was not sent. ${describe(e)}", UnsentGoal(draft, sessionId))
    }
}
