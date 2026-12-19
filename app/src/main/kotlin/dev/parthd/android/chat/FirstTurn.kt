package dev.parthd.android.chat

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import dev.parthd.protocol.LoadSessionResult
import dev.parthd.protocol.SessionSettings
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
    val accountId: String? = null,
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

    /** Whether the daemon has it is not known, as after the process died or an answer was lost. [created] when the session surely exists; [resume] when a live start cutoff should open and deliver if the session was made; [error] when a live start check timed out waiting for the user to retry it. */
    @Serializable
    @SerialName("unknown")
    data class Unknown(val sessionId: String, val created: Boolean, val resume: Boolean = false, val error: String? = null) : FirstTurnPhase
}

/** The start currently creating, else the oldest failed start, else the oldest unverified turn on New session. */
fun List<FirstTurn>.onNewSession(): FirstTurn? =
    lastOrNull { it.phase is FirstTurnPhase.Creating }
        ?: firstOrNull { it.phase is FirstTurnPhase.Failed }
        ?: firstOrNull { it.phase is FirstTurnPhase.Unknown }

/** Every failed start waiting on New session, oldest first. */
fun List<FirstTurn>.failedOnNewSession(): List<FirstTurn> = filter { it.phase is FirstTurnPhase.Failed }

/** Every unverified first message waiting for reconciliation, oldest first. */
fun List<FirstTurn>.unknownTurns(): List<FirstTurn> = filter { it.phase is FirstTurnPhase.Unknown }

/** The oldest refused first message waiting in [sessionId]'s composer. */
internal fun List<FirstTurn>.waitingIn(machineId: String, sessionId: String): FirstTurn? =
    firstOrNull { it.machineId == machineId && (it.phase as? FirstTurnPhase.Refused)?.sessionId == sessionId }

/** The oldest unverified first message for [sessionId]. */
internal fun List<FirstTurn>.unknownIn(machineId: String, sessionId: String): FirstTurn? =
    firstOrNull { it.machineId == machineId && (it.phase as? FirstTurnPhase.Unknown)?.sessionId == sessionId }

/** A step that may not have finished when the process died is not known to have happened. */
internal fun FirstTurn.afterRestart(): FirstTurn = when (val step = phase) {
    is FirstTurnPhase.Creating -> copy(phase = FirstTurnPhase.Unknown(step.sessionId, created = false))
    is FirstTurnPhase.Created -> copy(phase = FirstTurnPhase.Unknown(step.sessionId, created = true))
    is FirstTurnPhase.Delivering -> copy(phase = FirstTurnPhase.Unknown(step.sessionId, created = true))
    is FirstTurnPhase.Unknown -> if (step.resume || step.error != null) copy(phase = step.copy(resume = false, error = null)) else this
    else -> this
}

internal fun JsonObject.matchesMessageId(messageId: String): Boolean =
    this["id"]?.jsonPrimitive?.contentOrNull == messageId ||
        this["messageId"]?.jsonPrimitive?.contentOrNull == messageId

/** True only when the exact [messageId] is in the loaded transcript or queue. Never infers from pagination. */
internal fun LoadSessionResult.holdsExact(messageId: String): Boolean =
    session.messages.any { it.matchesMessageId(messageId) } ||
        queuedMessages.any { it.matchesMessageId(messageId) }

/** Where the first messages are kept between launches. [save] reports whether the write committed. */
interface FirstTurnStorage {
    fun load(): List<FirstTurn>

    fun save(turns: List<FirstTurn>): Boolean

    /** Durably removes records foreign to [accountId]; adopts untagged legacy records only when [adoptLegacy] is true. */
    fun prepare(accountId: String, adoptLegacy: Boolean): Boolean {
        val kept = load().mapNotNull { turn ->
            when (turn.accountId) {
                accountId -> turn
                null -> if (adoptLegacy) turn.copy(accountId = accountId) else null
                else -> null
            }
        }
        return save(kept)
    }

    /** Durably removes untagged legacy records while keeping account-tagged expiry drafts. */
    fun purgeUntagged(): Boolean = save(load().filter { it.accountId != null })

    class Memory(private var saved: List<FirstTurn> = emptyList()) : FirstTurnStorage {
        override fun load(): List<FirstTurn> = saved

        override fun save(turns: List<FirstTurn>): Boolean {
            saved = turns
            return true
        }
    }
}

/** Plain preferences, written synchronously with [android.content.SharedPreferences.Editor.commit] so callers can reject failed writes. */
class FirstTurnStore(private val prefs: SharedPreferences) : FirstTurnStorage {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    // SharedPreferencesImpl keeps failed commit() edits in memory, so load() and prepare() read only this last-committed snapshot.
    private var committed: List<FirstTurn> = readFromPrefs()

    override fun load(): List<FirstTurn> = synchronized(this) { committed }

    // KTX SharedPreferences.edit(commit = true) returns Unit and discards commit()'s boolean result.
    @SuppressLint("UseKtx")
    override fun save(turns: List<FirstTurn>): Boolean = synchronized(this) {
        val editor = prefs.edit()
        if (turns.isEmpty()) editor.remove(TURNS) else editor.putString(TURNS, json.encodeToString(serializer, turns))
        val ok = editor.commit()
        if (ok) committed = turns.toList()
        ok
    }

    override fun prepare(accountId: String, adoptLegacy: Boolean): Boolean = synchronized(this) {
        super.prepare(accountId, adoptLegacy)
    }

    override fun purgeUntagged(): Boolean = synchronized(this) {
        super.purgeUntagged()
    }

    private fun readFromPrefs(): List<FirstTurn> =
        prefs.getString(TURNS, null)
            ?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }
            .orEmpty()
            .filter { it.machineId.isNotEmpty() }

    internal companion object {
        const val PREFS_NAME = "first_turns"
        const val TURNS = "turns"
        val serializer = ListSerializer(FirstTurn.serializer())
        val json = Json { ignoreUnknownKeys = true }
    }
}
