package dev.parthd.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A cloud session as desktop's mission list names it. */
data class SessionRef(
    val id: String,
    val title: NonBlankString? = null,
    /** `idle`, `running`, ... */
    val droidStatus: String? = null,
    /** The computer whose relay opens it live. Null for a session that ran in the `droid` TUI. */
    val computerId: String? = null,
    val hostId: String? = null,
    /** `computer` or `tui`. */
    val machineConnectionType: String? = null,
    /** `private` or `organization`. */
    val privacyLevel: String? = null,
    /** Unix epoch milliseconds. */
    val createdAt: Long? = null,
    /** Unix epoch milliseconds. */
    val updatedAt: Long? = null,
    val messagesCount: Int? = null,
    /** The usage the list reports for this session. */
    val factoryCredits: Double? = null,
)

/** Where a workstream's agents can run. */
sealed interface MachineTarget {
    data object Local : MachineTarget

    data class Computer(val computerId: String) : MachineTarget

    data class Template(val templateId: String) : MachineTarget
}

data class WorkstreamMachine(val label: String, val target: MachineTarget, val description: String? = null)

/** An orchestrator's `mission-v2` tag metadata, which desktop's "This Workstream" pane shows. */
data class WorkstreamSettings(
    /** A Lucide icon name, such as `terminal`. */
    val symbol: String? = null,
    val spaceId: String? = null,
    /** `on` or `off`. */
    val cloudSync: String? = null,
    val agentModel: String? = null,
    val agentReasoningEffort: String? = null,
    val defaultMachineLabel: String? = null,
    val machines: List<WorkstreamMachine> = emptyList(),
)

/** A session's `mission-v2` tag. */
sealed interface MissionTag {
    val missionId: String

    data class Orchestrator(override val missionId: String, val settings: WorkstreamSettings) : MissionTag

    data class Agent(override val missionId: String) : MissionTag
}

/** One session of the mission list. [tag] is null when it has no `mission-v2` tag that reads as an orchestrator or an agent. */
data class MissionSession(
    val session: SessionRef,
    val tag: MissionTag?,
    val callingSessionId: String? = null,
    val archived: Boolean = false,
)

data class MissionSessionPage(
    val sessions: List<MissionSession>,
    /** The `cursor` for the next, older page. */
    val nextCursor: String?,
    val hasMore: Boolean,
)

/** Desktop's Workstream: a live orchestrator session and its live agents. */
data class Workstream(
    val orchestrator: SessionRef,
    /** In list order. */
    val agents: List<SessionRef>,
    val settings: WorkstreamSettings,
) {
    val id: String get() = orchestrator.id
    val title: NonBlankString? get() = orchestrator.title
}

/**
 * The workstreams among [sessions], which may span pages, in list order. Desktop's linking rule:
 * an orchestrator's `missionId` is its own id and it has no caller, and an agent's `missionId` and
 * `callingSessionId` are its orchestrator's id. Archived sessions are left out.
 */
fun workstreams(sessions: List<MissionSession>): List<Workstream> {
    val live = sessions.filterNot { it.archived }.distinctBy { it.session.id }
    val agents = live
        .mapNotNull { row -> (row.tag as? MissionTag.Agent)?.takeIf { row.callingSessionId == it.missionId }?.let { it.missionId to row.session } }
        .groupBy({ it.first }, { it.second })
    return live.mapNotNull { row ->
        val tag = row.tag as? MissionTag.Orchestrator ?: return@mapNotNull null
        if (tag.missionId != row.session.id || row.callingSessionId != null) return@mapNotNull null
        Workstream(row.session, agents[row.session.id].orEmpty(), tag.settings)
    }
}

@Serializable
internal data class MissionSessionPageWire(val sessions: List<MissionSessionWire>, val pagination: BeforePagination = BeforePagination()) {
    fun parse() = MissionSessionPage(sessions.map { it.parse() }, pagination.nextBefore, pagination.hasMore)
}

@Serializable
internal data class BeforePagination(val nextBefore: String? = null, val hasMore: Boolean = false)

/** `tags` stays untyped so a tag of any shape reads as no tag instead of failing the page. */
@Serializable
internal data class MissionSessionWire(
    val id: String,
    val title: NullableNonBlankString = null,
    val droidStatus: String? = null,
    val computerId: String? = null,
    val hostId: String? = null,
    val machineConnectionType: String? = null,
    val privacyLevel: String? = null,
    val createdAt: WireTimestamp? = null,
    val updatedAt: WireTimestamp? = null,
    val messagesCount: Int? = null,
    val factoryCredits: Double? = null,
    val callingSessionId: String? = null,
    val archivedAt: JsonElement? = null,
    val tags: JsonElement? = null,
) {
    fun parse() = MissionSession(
        session = SessionRef(id, title, droidStatus, computerId, hostId, machineConnectionType, privacyLevel, createdAt, updatedAt, messagesCount, factoryCredits),
        tag = (tags as? JsonArray)?.firstNotNullOfOrNull { tag ->
            (tag as? JsonObject)?.takeIf { it.textAt("name") == MISSION_TAG }?.let { it["metadata"] as? JsonObject }?.missionTag()
        },
        callingSessionId = callingSessionId,
        archived = archivedAt != null && archivedAt != JsonNull,
    )
}

private const val MISSION_TAG = "mission-v2"

private fun JsonObject.missionTag(): MissionTag? {
    val missionId = textAt("missionId") ?: return null
    return when (textAt("kind")) {
        "orchestrator" -> MissionTag.Orchestrator(
            missionId,
            WorkstreamSettings(
                symbol = textAt("symbol"),
                spaceId = textAt("spaceId"),
                cloudSync = textAt("cloudSync"),
                agentModel = textAt("agentModel"),
                agentReasoningEffort = textAt("agentReasoningEffort"),
                defaultMachineLabel = textAt("defaultMachineLabel"),
                machines = machines(textAt("machines")),
            ),
        )
        "agent" -> MissionTag.Agent(missionId)
        else -> null
    }
}

/** `machines` is a JSON string inside the metadata. One that does not parse gives no machines, and an entry that does not read is skipped. */
private fun machines(text: String?): List<WorkstreamMachine> {
    val parsed = try {
        text?.let(FrameCodec.json::parseToJsonElement)
    } catch (_: SerializationException) {
        null
    }
    return (parsed as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.machine() }
}

private fun JsonObject.machine(): WorkstreamMachine? {
    val label = textAt("label") ?: return null
    val target = get("target") as? JsonObject ?: return null
    val kind = when (target.textAt("kind")) {
        "local" -> MachineTarget.Local
        "computer" -> MachineTarget.Computer(target.textAt("computerId") ?: return null)
        "template" -> MachineTarget.Template(target.textAt("templateId") ?: return null)
        else -> return null
    }
    return WorkstreamMachine(label, kind, textAt("description"))
}

/** A string with more than whitespace in it, as desktop's trimmed `min(1)` asks. */
private fun JsonObject.textAt(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
