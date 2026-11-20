package dev.parthd.android.chat

import android.content.Context
import androidx.core.content.edit
import dev.parthd.protocol.LoadSessionResult
import dev.parthd.protocol.SessionSettings
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * A first message New session sent, from Send until the daemon has it. The app keeps it, not a screen, and stores each step
 * before it goes out, so it outlives the process. [attempt] is new for each Send and goes as the message's `messageId`, so the
 * session can be asked later whether the daemon took it. A message the daemon took leaves no record.
 */
@Serializable
data class FirstTurn(
    val attempt: String,
    val text: String,
    val machineId: String,
    val cwd: String,
    val settings: SessionSettings? = null,
    val phase: FirstTurnPhase,
)

@Serializable
sealed interface FirstTurnPhase {
    /** `daemon.initialize_session` is out, asking for [sessionId]. */
    @Serializable
    @SerialName("creating")
    data class Creating(val sessionId: String) : FirstTurnPhase

    /** The session exists, and the message waits for it to load. */
    @Serializable
    @SerialName("created")
    data class Created(val sessionId: String) : FirstTurnPhase

    /** `daemon.add_user_message` is out. */
    @Serializable
    @SerialName("delivering")
    data class Delivering(val sessionId: String) : FirstTurnPhase

    /** Not sent, so the message waits in that session's composer. */
    @Serializable
    @SerialName("refused")
    data class Refused(val sessionId: String, val reason: String) : FirstTurnPhase

    /** The session was never made, so the message waits in New session's composer. */
    @Serializable
    @SerialName("failed")
    data class Failed(val reason: String) : FirstTurnPhase

    /** Whether the daemon has it is not known, as after the process died or an answer was lost. [created] when the session surely exists. */
    @Serializable
    @SerialName("unknown")
    data class Unknown(val sessionId: String, val created: Boolean) : FirstTurnPhase
}

/** The try New session shows: the newest one still starting or that could not start. */
fun List<FirstTurn>.onNewSession(): FirstTurn? = lastOrNull { it.phase is FirstTurnPhase.Creating || it.phase is FirstTurnPhase.Failed }

/** The first message that waits in [sessionId]'s composer. */
internal fun List<FirstTurn>.waitingIn(machineId: String, sessionId: String): FirstTurn? =
    lastOrNull { it.machineId == machineId && (it.phase as? FirstTurnPhase.Refused)?.sessionId == sessionId }

/** A step that may not have finished when the process died is not known to have happened. */
internal fun FirstTurn.afterRestart(): FirstTurn = when (val step = phase) {
    is FirstTurnPhase.Creating -> copy(phase = FirstTurnPhase.Unknown(step.sessionId, created = false))
    is FirstTurnPhase.Created -> copy(phase = FirstTurnPhase.Unknown(step.sessionId, created = true))
    is FirstTurnPhase.Delivering -> copy(phase = FirstTurnPhase.Unknown(step.sessionId, created = true))
    else -> this
}

/** Messages past the loaded page mean the session has had a turn, so the first message went in. */
internal fun LoadSessionResult.holds(messageId: String): Boolean =
    hasOlderMessages || session.messages.any { it["id"]?.jsonPrimitive?.contentOrNull == messageId }

/** Where the first messages are kept between launches. */
interface FirstTurnStorage {
    fun load(): List<FirstTurn>

    fun save(turns: List<FirstTurn>)

    class Memory(private var saved: List<FirstTurn> = emptyList()) : FirstTurnStorage {
        override fun load(): List<FirstTurn> = saved

        override fun save(turns: List<FirstTurn>) {
            saved = turns
        }
    }
}

/** Plain preferences, written at once, so a process killed right after a step finds that step on the next launch. */
class FirstTurnStore(context: Context) : FirstTurnStorage {
    private val prefs = context.getSharedPreferences("first_turns", Context.MODE_PRIVATE)

    override fun load(): List<FirstTurn> =
        prefs.getString(TURNS, null)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()

    override fun save(turns: List<FirstTurn>) = prefs.edit(commit = true) { putString(TURNS, json.encodeToString(serializer, turns)) }

    private companion object {
        const val TURNS = "turns"
        val serializer = ListSerializer(FirstTurn.serializer())
        val json = Json { ignoreUnknownKeys = true }
    }
}
