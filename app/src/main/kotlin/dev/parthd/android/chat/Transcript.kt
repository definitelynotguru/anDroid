package dev.parthd.android.chat

import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.parseGitActionMarker
import dev.parthd.android.chat.diff.FileDiff
import dev.parthd.android.chat.diff.toolDiff
import dev.parthd.protocol.truncateCodePoints
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** [Declined] is a call the user turned down, such as a spec they chose to keep iterating on. */
enum class ToolStatus { Pending, Running, Done, Error, Declined, Cancelled }

/** The droid's result for a spec the user chose to keep iterating on. It comes as an error result. */
private const val SPEC_KEPT_ITERATING = "Plan not approved - remaining in Spec Mode."

/** How a settled call reads. As on desktop, any successful result means no [error]. */
internal fun settledStatus(name: String, error: Boolean, text: String?): ToolStatus = when {
    !error -> ToolStatus.Done
    name == "ExitSpecMode" && text?.contains(SPEC_KEPT_ITERATING) == true -> ToolStatus.Declined
    else -> ToolStatus.Error
}

/** One row of a session's chat. [key] is unique within a transcript and stable while it streams. */
sealed interface TranscriptItem {
    val key: String

    /** [pending] while the daemon has not echoed it back yet. */
    data class UserMessage(
        override val key: String,
        val text: String,
        val pending: Boolean = false,
        val images: List<MessageImage> = emptyList(),
        val files: List<MessageFile> = emptyList(),
    ) : TranscriptItem

    data class AssistantText(override val key: String, val messageId: String, val text: String, val streaming: Boolean) : TranscriptItem

    data class Thinking(
        override val key: String,
        val messageId: String,
        val text: String,
        val streaming: Boolean,
        val durationMs: Long? = null,
        val startedAtMs: Long? = null,
    ) : TranscriptItem

    /** [key] is the tool use id. [title] is desktop's verb or display name, [header] its arguments. */
    data class ToolRun(
        override val key: String,
        val name: String,
        val title: String,
        val header: String,
        val status: ToolStatus,
        val result: String? = null,
        val messageId: String? = null,
        /** What an Edit, MultiEdit, Create, or ApplyPatch call changes, for the inline diff card. */
        val diff: List<FileDiff> = emptyList(),
        /** A TodoWrite call's list, for the plan strip above the composer. Null for any other tool. */
        val plan: List<PlanStep>? = null,
        /** A TodoWrite of a message hidden from user views, which shows no row but still sets the plan. */
        val hidden: Boolean = false,
    ) : TranscriptItem

    /** Consecutive Read, Grep, Glob, and LS runs, shown as one row. */
    data class ExploredGroup(override val key: String, val runs: List<ToolRun>) : TranscriptItem {
        val count: Int get() = runs.size
        val allReads: Boolean get() = runs.all { it.name == "Read" }
        val running: Boolean get() = runs.any { it.status == ToolStatus.Pending || it.status == ToolStatus.Running }
    }

    /** A git action started from the Changes tab; [running] while the turn it began is still going. */
    data class GitActionRow(override val key: String, val action: GitAction, val running: Boolean = false) : TranscriptItem

    data class Interrupted(override val key: String) : TranscriptItem

    /** A note the droid or a client shows only to the user, such as the legacy model notice. Nobody typed it, so it is no user message. */
    data class Notice(override val key: String, val text: String) : TranscriptItem

    data class Error(override val key: String, val message: String) : TranscriptItem
}

/** An `image` block of a user message; [data] is base64. */
data class MessageImage(val data: String, val mediaType: String)

/** A `document` block of a user message. */
data class MessageFile(val name: String?, val mediaType: String?)

internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

/** Desktop hides a message only when the flag is the JSON boolean true. */
internal val JsonObject.hiddenFromUserViews: Boolean
    get() = (this["hiddenFromUserViews"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

private fun JsonObject.blocks(): List<JsonObject> = (this["content"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

/** Long tool output is cut so a transcript of many runs stays small in memory. */
const val RESULT_PREVIEW_CHARS = 4_000

/** A tool result is a string or a list of content blocks. Only the text survives. */
fun resultText(content: JsonElement?): String? {
    val text = when (content) {
        is JsonPrimitive -> content.contentOrNull
        is JsonArray -> content.mapNotNull { (it as? JsonObject)?.takeIf { block -> block.string("type") == "text" }?.string("text") }
            .joinToString("\n")
        else -> null
    } ?: return null
    return text.truncateCodePoints(RESULT_PREVIEW_CHARS, ellipsis = "")
}

fun toolRun(id: String, name: String, input: JsonObject, status: ToolStatus, messageId: String? = null): TranscriptItem.ToolRun {
    val display = toolDisplay(name)
    return TranscriptItem.ToolRun(id, name, display.title, display.header(input), status, messageId = messageId, diff = toolDiff(name, input), plan = planOf(name, input))
}

/** One TodoWrite entry. [status] is `pending`, `in_progress`, or `completed`. */
data class PlanStep(val content: String, val status: String) {
    val done: Boolean get() = status == COMPLETED
    val active: Boolean get() = status == IN_PROGRESS

    companion object {
        const val COMPLETED = "completed"
        const val IN_PROGRESS = "in_progress"
        const val PENDING = "pending"
    }
}

/** TodoWrite's `todos`, which droid 0.249.0 sends as one string, read as its daemon reads them. */
internal fun planOf(name: String, input: JsonObject): List<PlanStep>? {
    if (name != TODO_WRITE) return null
    return when (val todos = input["todos"]) {
        is JsonArray -> stepsOf(todos)
        is JsonPrimitive -> if (todos.isString) stepsOf(todos.content) else null
        else -> null
    }
}

private fun stepsOf(todos: JsonArray): List<PlanStep> {
    if ((todos.firstOrNull() as? JsonPrimitive)?.isString == true) {
        return stepsOf(todos.joinToString("\n") { (it as? JsonPrimitive)?.contentOrNull.orEmpty() })
    }
    return todos.mapNotNull { entry ->
        val todo = entry as? JsonObject ?: return@mapNotNull null
        val content = todo.string("content")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        PlanStep(content, todo.string("status") ?: PlanStep.PENDING)
    }
}

/** A string that looks like JSON but does not parse as an array is an empty plan, as the daemon has it. */
private fun stepsOf(todos: String): List<PlanStep> {
    val text = todos.trim()
    val jsonLike = jsonStart.containsMatchIn(text)
    if (jsonLike || text.startsWith("[")) {
        val parsed = try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            null
        }
        if (parsed is JsonArray) return stepsOf(parsed)
        if (jsonLike) return emptyList()
    }
    return text.split(lineBreak).filter { it.isNotBlank() }.map(::stepOf)
}

private fun stepOf(line: String): PlanStep {
    val text = line.trim()
    fun described(content: String) = content.trim().ifEmpty { NO_DESCRIPTION }
    marked.matchEntire(text)?.let { return PlanStep(described(it.groupValues[2]), it.groupValues[1]) }
    checked.matchEntire(text)?.let { return PlanStep(described(it.groupValues[1]), PlanStep.COMPLETED) }
    unchecked.matchEntire(text)?.let { return PlanStep(described(it.groupValues[1]), PlanStep.PENDING) }
    (numbered.matchEntire(text) ?: bulleted.matchEntire(text))?.let { return PlanStep(it.groupValues[1].trim(), PlanStep.PENDING) }
    return PlanStep(text, PlanStep.PENDING)
}

private const val TODO_WRITE = "TodoWrite"
private const val NO_DESCRIPTION = "(no description)"
private val jsonStart = Regex("""^(?:\[\s*[{"]|\{\s*["}])""")
// The daemon also splits on an escaped newline, but only before a numbered step with a marker.
private val lineBreak = Regex("""\n|\\n(?=[ \t]*\d+[.)][ \t]*\[(?:pending|in_progress|completed)])""")
private const val LEAD = """(?:\d+[.)]\s*|[-*]\s+)?"""
private val marked = Regex("""$LEAD\[(completed|in_progress|pending)]\s*(.*)""")
private val checked = Regex("""$LEAD\[[xX]]\s*(.*)""")
private val unchecked = Regex("""$LEAD\[\s*]\s*(.*)""")
private val numbered = Regex("""\d+[.)]\s+(.+)""")
private val bulleted = Regex("""[-*]\s+(.+)""")

/**
 * The plan of the latest TodoWrite in [newestFirst] whose call did not fail, as
 * `daemon.get_session_messages` pages them. [failed] and [succeeded] carry the tool use ids of
 * newer pages' error and success results. As on desktop, a call with any success did not fail.
 */
internal fun latestPlan(newestFirst: List<JsonObject>, failed: MutableSet<String>, succeeded: MutableSet<String> = mutableSetOf()): List<PlanStep>? {
    for (message in newestFirst) {
        toolResults(message).forEach { (id, _, error) -> if (error) failed += id else succeeded += id }
        if (message.string("role") != "assistant") continue
        val runs = messageItems(message, "").filterIsInstance<TranscriptItem.ToolRun>()
        runs.lastOrNull { it.plan != null && (it.key !in failed || it.key in succeeded) }?.let { return it.plan }
    }
    return null
}

private val interruptedTexts = setOf("Request interrupted by user", "Request cancelled by user")

private fun JsonObject.isInterrupt(): Boolean =
    string("role") == "system" && blocks().mapNotNull { it.string("text") }.joinToString(" ").trim() in interruptedTexts

private val hiddenTags: List<Pair<String, String>> = listOf(
    "system-reminder",
    "system-notification",
    "remote-delegation-instructions",
    "user-delegation-instructions",
    "slack-thread",
    "slack-image-manifest",
).map { "<$it>" to "</$it>" }

private fun stripHiddenTags(text: String): String {
    var rest = text
    for (i in hiddenTags.indices) {
        if (rest.indexOf('<') < 0) break
        val (open, close) = hiddenTags[i]
        rest = strip(rest, open, close)
    }
    return if (rest === text) text else rest.trim()
}

private fun strip(text: String, open: String, close: String): String {
    var start = text.indexOf(open)
    if (start < 0) return text
    val out = StringBuilder(text.length)
    var from = 0
    while (start >= 0) {
        val end = text.indexOf(close, start + open.length)
        if (end < 0) break
        var next = text.indexOf(open, start + open.length)
        while (next in 0 until end) {
            start = next
            next = text.indexOf(open, start + open.length)
        }
        out.append(text, from, start)
        from = end + close.length
        start = next
    }
    return out.append(text, from, text.length).toString()
}

/**
 * The rows one message contributes, before tool results are matched to their runs. A [streaming]
 * message keeps its text untrimmed so later deltas continue it exactly.
 */
internal fun messageItems(message: JsonObject, fallbackId: String, streaming: Boolean = false): List<TranscriptItem> {
    val items = rowsOf(message, fallbackId, streaming)
    if (!message.hiddenFromUserViews) return items
    // Desktop builds its todo list from every message, before its transcript filter drops hidden ones.
    return items.mapNotNull { item -> (item as? TranscriptItem.ToolRun)?.takeIf { it.plan != null }?.copy(hidden = true) }
}

private fun rowsOf(message: JsonObject, fallbackId: String, streaming: Boolean): List<TranscriptItem> {
    val id = message.string("id") ?: fallbackId
    val blocks = message.blocks()
    return when (message.string("role")) {
        "user" -> {
            if (message.string("visibility") == "llm_only") return emptyList()
            val text = blocks.filter { it.string("type") == "text" }.mapNotNull { it.string("text")?.let(::stripHiddenTags) }.filter { it.isNotBlank() }
            val joined = text.joinToString("\n\n").trim()
            // Only the app records user_only messages, so typed or pasted marker text stays a plain message.
            val action = if (message.string("visibility") == "user_only" && text.size == 1) parseGitActionMarker(joined) else null
            val images = blocks.filter { it.string("type") == "image" }.mapNotNull { block ->
                val source = block["source"] as? JsonObject ?: return@mapNotNull null
                MessageImage(source.string("data")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null, source.string("mediaType") ?: "image/jpeg")
            }
            val files = blocks.filter { it.string("type") == "document" }.mapNotNull { block ->
                val source = block["source"] as? JsonObject ?: return@mapNotNull null
                // An empty text file is sent as "", so only a missing payload drops the block.
                if (source.string("data") == null) return@mapNotNull null
                MessageFile(source.string("name")?.takeIf { it.isNotBlank() }, source.string("mediaType"))
            }
            when {
                action != null -> listOf(TranscriptItem.GitActionRow(id, action))
                text.isEmpty() && images.isEmpty() && files.isEmpty() -> emptyList()
                // The model never sees a user-only message, so the user did not write it to the droid.
                message.string("visibility") == "user_only" && images.isEmpty() && files.isEmpty() -> listOf(TranscriptItem.Notice(id, joined))
                else -> listOf(TranscriptItem.UserMessage(id, joined, images = images, files = files))
            }
        }
        "assistant" -> blocks.mapIndexedNotNull { index, block ->
            fun text(name: String) = block.string(name)?.let { if (streaming) it else it.trim() }?.takeIf { it.isNotEmpty() }
            when (block.string("type")) {
                "text" -> text("text")?.let { TranscriptItem.AssistantText("$id/$index", id, it, streaming) }
                "thinking" -> text("thinking")?.let {
                    val duration = (block["durationMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                    TranscriptItem.Thinking("$id/$index", id, it, streaming, durationMs = duration)
                }
                "tool_use" -> {
                    val toolId = block.string("id") ?: "$id/$index"
                    toolRun(toolId, block.string("name") ?: "Tool", block["input"] as? JsonObject ?: JsonObject(emptyMap()), ToolStatus.Running, id)
                }
                else -> null
            }
        }
        "system" -> when {
            message.isInterrupt() -> listOf(TranscriptItem.Interrupted("interrupted/$id"))
            // The CLI's own notes to the user, such as the legacy model notice, which desktop shows as notices.
            message.string("visibility") == "user_only" -> blocks.filter { it.string("type") == "text" }.mapNotNull { it.string("text")?.trim() }
                .filter { it.isNotEmpty() }.joinToString("\n\n").takeIf { it.isNotEmpty() }?.let { listOf(TranscriptItem.Notice(id, it)) }.orEmpty()
            else -> emptyList()
        }
        else -> emptyList()
    }
}

/** `tool_use_id` in older stored sessions, `toolUseId` now. */
internal fun toolResults(message: JsonObject): List<Triple<String, String?, Boolean>> =
    if (message.string("role") != "tool" && message.string("role") != "user") {
        emptyList()
    } else {
        message.blocks().filter { it.string("type") == "tool_result" }.mapNotNull { block ->
            val id = block.string("toolUseId") ?: block.string("tool_use_id") ?: return@mapNotNull null
            Triple(id, resultText(block["content"]), (block["isError"] as? JsonPrimitive)?.contentOrNull == "true")
        }
    }

internal const val MAX_RETIRED_TOOL_RESULTS = 256
internal const val MAX_SETTLED_INTERRUPT_IDS = 256

private fun <T> LinkedHashSet<T>.addBounded(entry: T, maxSize: Int) {
    remove(entry)
    add(entry)
    if (size <= maxSize) return
    val iterator = iterator()
    while (size > maxSize && iterator.hasNext()) {
        iterator.next()
        iterator.remove()
    }
}

/**
 * A tool run's settled and still-streaming result outcomes. A streamed tool_result event arrives
 * before its message reports whether user views hide it, so [pending] keeps those outputs in
 * arrival order until their message confirms or drops them.
 */
data class ToolOutcome(
    val latestText: String? = null,
    val shownText: String? = null,
    val anySuccess: Boolean = false,
    val pending: List<Pair<String, String?>> = emptyList(),
) {
    internal fun recordStreamed(messageId: String, text: String?, isError: Boolean): ToolOutcome = ToolOutcome(
        latestText = text,
        shownText = shownText,
        anySuccess = anySuccess || !isError,
        pending = pending.filterNot { it.first == messageId } + (messageId to text),
    )

    internal fun recordMessage(messageId: String, text: String?, isError: Boolean, hidden: Boolean): Pair<ToolOutcome, List<String>> {
        val index = pending.indexOfFirst { it.first == messageId }
        return if (index >= 0) {
            val superseded = if (hidden || index == 0) emptyList() else pending.subList(0, index).map { it.first }
            ToolOutcome(
                latestText = latestText,
                shownText = if (hidden) shownText else text,
                anySuccess = anySuccess || !isError,
                pending = if (hidden) pending.filterIndexed { i, _ -> i != index } else pending.drop(index + 1),
            ) to superseded
        } else {
            val superseded = if (hidden || pending.isEmpty()) emptyList() else pending.map { it.first }
            ToolOutcome(
                latestText = text,
                shownText = if (hidden) shownText else text,
                anySuccess = anySuccess || !isError,
                pending = if (hidden) pending else emptyList(),
            ) to superseded
        }
    }

    internal fun applyTo(run: TranscriptItem.ToolRun): TranscriptItem.ToolRun = run.copy(
        status = settledStatus(run.name, !anySuccess, latestText),
        result = if (run.hidden) latestText else if (pending.isEmpty()) shownText else pending.last().second,
    )
}

internal fun messageIdOf(item: TranscriptItem): String? = when (item) {
    is TranscriptItem.AssistantText -> item.messageId
    is TranscriptItem.Thinking -> item.messageId
    is TranscriptItem.ToolRun -> item.messageId
    else -> null
}

internal fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

internal fun freezeThinkingDuration(startedAtMs: Long?, nowMs: Long?): Long? {
    if (startedAtMs == null || nowMs == null) return null
    return (nowMs - startedAtMs).coerceAtLeast(0L).takeIf { it >= 1_000L }
}

internal fun settleItem(item: TranscriptItem, nowMs: Long? = null): TranscriptItem = when (item) {
    is TranscriptItem.AssistantText -> if (item.streaming) item.copy(streaming = false) else item
    is TranscriptItem.Thinking -> if (item.streaming) {
        item.copy(
            streaming = false,
            durationMs = item.durationMs ?: freezeThinkingDuration(item.startedAtMs, nowMs),
            startedAtMs = null,
        )
    } else {
        item
    }
    is TranscriptItem.ToolRun -> if (item.status == ToolStatus.Pending || item.status == ToolStatus.Running) item.copy(status = ToolStatus.Cancelled) else item
    is TranscriptItem.UserMessage -> if (item.pending) item.copy(pending = false) else item
    else -> item
}

private fun toolUseIds(message: JsonObject): List<String> = message.blocks().mapNotNull { block ->
    block.takeIf { it.string("type") == "tool_use" }?.string("id")
}

internal data class TranscriptProjection(
    val items: List<TranscriptItem> = emptyList(),
    val toolOutcomes: Map<String, ToolOutcome> = emptyMap(),
    val retiredToolResults: Set<Pair<String, String>> = emptySet(),
    val settledInterruptIds: Set<String> = emptySet(),
) {
    fun applyMessage(
        message: JsonObject,
        fallbackId: String,
        streaming: Boolean = false,
        defaultToolStatus: ToolStatus = ToolStatus.Pending,
        nowMs: Long? = null,
    ): TranscriptProjection = TranscriptAccumulator(items, toolOutcomes, retiredToolResults, settledInterruptIds)
        .apply { applyMessage(message, fallbackId, streaming, defaultToolStatus, nowMs) }
        .snapshot()

    fun applyToolCall(id: String, name: String, input: JsonObject): TranscriptProjection =
        TranscriptAccumulator(items, toolOutcomes, retiredToolResults, settledInterruptIds)
            .apply { applyToolCall(id, name, input) }
            .snapshot()

    fun applyToolResult(messageId: String, toolUseId: String, content: JsonElement?, isError: Boolean): TranscriptProjection =
        TranscriptAccumulator(items, toolOutcomes, retiredToolResults, settledInterruptIds)
            .apply { applyToolResult(messageId, toolUseId, content, isError) }
            .snapshot()

    fun settle(nowMs: Long? = null): TranscriptProjection {
        val settledItems = items.map { settleItem(it, nowMs) }
        val retainedOutcomes = if (toolOutcomes.isEmpty()) {
            emptyMap()
        } else {
            val runIds = settledItems.mapNotNullTo(HashSet()) { (it as? TranscriptItem.ToolRun)?.key }
            toolOutcomes.filterKeys { it in runIds }
        }
        return copy(items = settledItems, toolOutcomes = retainedOutcomes)
    }
}

private class TranscriptAccumulator(
    initialItems: List<TranscriptItem> = emptyList(),
    initialOutcomes: Map<String, ToolOutcome> = emptyMap(),
    initialRetiredToolResults: Set<Pair<String, String>> = emptySet(),
    initialSettledInterruptIds: Set<String> = emptySet(),
) {
    private val items = initialItems.toMutableList()
    private val toolOutcomes = initialOutcomes.toMutableMap()
    private val retiredToolResults = LinkedHashSet(initialRetiredToolResults)
    private val settledInterruptIds = LinkedHashSet(initialSettledInterruptIds)
    private val keyToIndex = HashMap<String, Int>(initialItems.size * 2)
    private val messageIds = HashSet<String>(initialItems.size)

    init {
        rebuildIndices()
    }

    fun snapshot(dropUnmatched: Boolean = false): TranscriptProjection {
        val retained = if (toolOutcomes.isEmpty()) {
            emptyMap()
        } else {
            val runsById = HashMap<String, TranscriptItem.ToolRun>()
            for (item in items) {
                if (item is TranscriptItem.ToolRun) runsById[item.key] = item
            }
            toolOutcomes.filter { (id, outcome) ->
                val run = runsById[id] ?: return@filter !dropUnmatched
                outcome.pending.isNotEmpty() || run.messageId == null
            }
        }
        return TranscriptProjection(
            items = items.toList(),
            toolOutcomes = retained,
            retiredToolResults = retiredToolResults.toSet(),
            settledInterruptIds = settledInterruptIds.toSet(),
        )
    }

    fun applyToolCall(id: String, name: String, input: JsonObject) {
        val run = toolRun(id, name, input, ToolStatus.Pending)
        val index = keyToIndex[run.key]
        val existing = index?.let { items[it] as? TranscriptItem.ToolRun }
        if (existing == null) {
            append(toolOutcomes[run.key]?.applyTo(run) ?: run)
        } else {
            val updated = existing.copy(
                title = run.title,
                header = run.header,
                diff = run.diff.ifEmpty { existing.diff },
                plan = run.plan ?: existing.plan,
            )
            items[index] = toolOutcomes[run.key]?.applyTo(updated) ?: updated
        }
    }

    fun applyToolResult(messageId: String, toolUseId: String, content: JsonElement?, isError: Boolean) {
        if ((toolUseId to messageId) in retiredToolResults) return
        val next = priorOutcome(toolUseId).recordStreamed(messageId, resultText(content), isError)
        toolOutcomes[toolUseId] = next
        applyOutcomeToRun(toolUseId, next)
    }

    fun applyMessage(
        message: JsonObject,
        fallbackId: String,
        streaming: Boolean = false,
        defaultToolStatus: ToolStatus = ToolStatus.Pending,
        nowMs: Long? = null,
    ) {
        val id = message.string("id") ?: fallbackId
        val hidden = message.hiddenFromUserViews
        val newlyRetired = mutableListOf<Pair<String, String>>()
        for ((toolUseId, text, isError) in toolResults(message)) {
            if ((toolUseId to id) in retiredToolResults) {
                if (!isError) markToolSucceeded(toolUseId)
                continue
            }
            val (next, superseded) = priorOutcome(toolUseId).recordMessage(id, text, isError, hidden)
            toolOutcomes[toolUseId] = next
            applyOutcomeToRun(toolUseId, next)
            for (staleId in superseded) newlyRetired += toolUseId to staleId
            newlyRetired += toolUseId to id
        }
        for (entry in newlyRetired) {
            retiredToolResults.addBounded(entry, MAX_RETIRED_TOOL_RESULTS)
        }
        val isInterrupt = message.isInterrupt()
        val duplicateInterrupt = isInterrupt && (id in settledInterruptIds || "interrupted/$id" in keyToIndex)
        if (isInterrupt && !duplicateInterrupt) {
            settledInterruptIds.addBounded(id, MAX_SETTLED_INTERRUPT_IDS)
            for (i in items.indices) items[i] = settleItem(items[i], nowMs)
        }
        val incoming = messageItems(message, id, streaming)
        if (message.string("role") == "assistant") {
            val merged = incoming.map { item ->
                when (item) {
                    is TranscriptItem.ToolRun -> {
                        val outcome = toolOutcomes[item.key]
                        val existing = keyToIndex[item.key]?.let { items[it] as? TranscriptItem.ToolRun }
                        when {
                            outcome != null -> outcome.applyTo(item)
                            existing != null -> item.copy(status = existing.status, result = existing.result)
                            else -> item.copy(status = defaultToolStatus)
                        }
                    }
                    is TranscriptItem.Thinking -> {
                        val existing = keyToIndex[item.key]?.let { items[it] as? TranscriptItem.Thinking }
                        when {
                            existing == null -> if (item.streaming) item.copy(startedAtMs = item.startedAtMs ?: nowMs) else item
                            item.streaming -> item.copy(
                                durationMs = item.durationMs ?: existing.durationMs,
                                startedAtMs = existing.startedAtMs ?: item.startedAtMs ?: nowMs,
                            )
                            else -> item.copy(
                                durationMs = item.durationMs ?: existing.durationMs ?: freezeThinkingDuration(existing.startedAtMs, nowMs),
                                startedAtMs = null,
                            )
                        }
                    }
                    else -> item
                }
            }
            val toolIds = toolUseIds(message)
            if (toolOutcomes.isNotEmpty() && toolIds.isNotEmpty()) {
                val mergedKeys = merged.mapTo(HashSet()) { it.key }
                for (toolId in toolIds) {
                    if (toolId !in mergedKeys) toolOutcomes.remove(toolId)
                }
            }
            val hasStale = id in messageIds || merged.any { it.key in keyToIndex } || toolIds.any { it in keyToIndex }
            if (!hasStale) {
                for (item in merged) append(item)
            } else {
                val replaced = buildSet(merged.size + toolIds.size) {
                    merged.forEach { add(it.key) }
                    addAll(toolIds)
                }
                fun stale(item: TranscriptItem) = messageIdOf(item) == id || item.key in replaced
                val first = items.indexOfFirst(::stale)
                val kept = items.filterNot(::stale)
                val at = if (first < 0) kept.size else first
                items.clear()
                items.addAll(kept.subList(0, at))
                items.addAll(merged)
                items.addAll(kept.subList(at, kept.size))
                rebuildIndices()
            }
        } else {
            for (item in incoming) {
                if (item is TranscriptItem.Interrupted) {
                    if (duplicateInterrupt || item.key in keyToIndex) continue
                    while (items.lastOrNull() is TranscriptItem.Interrupted) {
                        val removed = items.removeAt(items.lastIndex)
                        keyToIndex.remove(removed.key)
                    }
                    append(item)
                } else {
                    replaceOrAppend(item)
                }
            }
        }
    }

    private fun markToolSucceeded(toolUseId: String) {
        val existingOutcome = toolOutcomes[toolUseId]
        if (existingOutcome != null) {
            if (!existingOutcome.anySuccess) {
                val updated = existingOutcome.copy(anySuccess = true)
                toolOutcomes[toolUseId] = updated
                applyOutcomeToRun(toolUseId, updated)
            }
            return
        }
        val index = keyToIndex[toolUseId] ?: return
        val run = items[index] as? TranscriptItem.ToolRun ?: return
        if (run.status == ToolStatus.Error || run.status == ToolStatus.Declined) {
            items[index] = run.copy(status = ToolStatus.Done)
        }
    }

    private fun applyOutcomeToRun(toolUseId: String, outcome: ToolOutcome) {
        val index = keyToIndex[toolUseId] ?: return
        val run = items[index] as? TranscriptItem.ToolRun ?: return
        items[index] = outcome.applyTo(run)
    }

    private fun priorOutcome(toolUseId: String): ToolOutcome = toolOutcomes[toolUseId] ?: run {
        val existing = keyToIndex[toolUseId]?.let { items[it] as? TranscriptItem.ToolRun } ?: return@run ToolOutcome()
        when (existing.status) {
            ToolStatus.Done -> ToolOutcome(latestText = existing.result, shownText = if (existing.hidden) null else existing.result, anySuccess = true)
            ToolStatus.Error, ToolStatus.Declined -> ToolOutcome(latestText = existing.result, shownText = if (existing.hidden) null else existing.result, anySuccess = false)
            ToolStatus.Pending, ToolStatus.Running, ToolStatus.Cancelled -> ToolOutcome()
        }
    }

    private fun append(item: TranscriptItem) {
        keyToIndex[item.key] = items.size
        messageIdOf(item)?.let { messageIds += it }
        items += item
    }

    private fun replaceOrAppend(item: TranscriptItem) {
        val index = keyToIndex[item.key]
        if (index != null) {
            items[index] = item
            messageIdOf(item)?.let { messageIds += it }
        } else {
            append(item)
        }
    }

    private fun rebuildIndices() {
        keyToIndex.clear()
        messageIds.clear()
        items.forEachIndexed { index, item ->
            keyToIndex[item.key] = index
            messageIdOf(item)?.let { messageIds += it }
        }
    }
}

internal fun projectTranscript(messages: List<JsonObject>, inProgress: Boolean = false, nowMs: Long? = null): TranscriptProjection {
    val acc = TranscriptAccumulator()
    val lastAssistant = if (inProgress) messages.indexOfLast { it.string("role") == "assistant" } else -1
    val defaultToolStatus = if (inProgress) ToolStatus.Running else ToolStatus.Cancelled
    messages.forEachIndexed { position, message ->
        acc.applyMessage(
            message = message,
            fallbackId = "#$position",
            streaming = position == lastAssistant,
            defaultToolStatus = defaultToolStatus,
            nowMs = nowMs,
        )
    }
    return acc.snapshot(dropUnmatched = true)
}

/**
 * [messages] oldest first, as `daemon.load_session` returns them. While [inProgress], the text of
 * the last assistant message is still streaming and a tool with no result yet is Running, unless
 * an interrupt came after them; otherwise text is settled and such a tool Cancelled.
 */
fun transcriptOf(messages: List<JsonObject>, inProgress: Boolean = false): List<TranscriptItem> =
    projectTranscript(messages, inProgress).items

/**
 * Back-to-back interruptions show as the newest one. A cancelled turn stores "Request cancelled by user" and then
 * "Request interrupted by user", and a load that starts between the two holds only the second, so its row keeps
 * the same key whatever the load's first message is.
 */
internal fun List<TranscriptItem>.dedupeInterrupted(): List<TranscriptItem> =
    filterIndexed { index, item -> !(item is TranscriptItem.Interrupted && getOrNull(index + 1) is TranscriptItem.Interrupted) }

/** Folds runs of two or more consecutive explore tools into [TranscriptItem.ExploredGroup]. */
fun foldExplored(items: List<TranscriptItem>): List<TranscriptItem> {
    val out = mutableListOf<TranscriptItem>()
    val run = mutableListOf<TranscriptItem.ToolRun>()
    fun flush() {
        when (run.size) {
            0 -> {}
            1 -> out += run.single()
            else -> out += TranscriptItem.ExploredGroup("explored/${run.first().key}", run.toList())
        }
        run.clear()
    }
    for (item in items) {
        if (item is TranscriptItem.ToolRun && item.name in exploreTools) {
            run += item
        } else {
            flush()
            out += item
        }
    }
    flush()
    return out
}

/** While [working], the newest git action row spins until a later user message takes over. */
fun markRunningGitAction(items: List<TranscriptItem>, working: Boolean): List<TranscriptItem> {
    if (!working) return items
    val last = items.indexOfLast { it is TranscriptItem.GitActionRow || it is TranscriptItem.UserMessage }
    val row = items.getOrNull(last) as? TranscriptItem.GitActionRow ?: return items
    return items.toMutableList().also { it[last] = row.copy(running = true) }
}
