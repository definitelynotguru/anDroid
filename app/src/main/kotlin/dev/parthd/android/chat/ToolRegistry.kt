package dev.parthd.android.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * How desktop names a tool in a row: [title] is the verb or display name in secondary text,
 * [header] builds the arguments shown after it in tertiary text.
 */
class ToolDisplay(val title: String, val header: (JsonObject) -> String = { "" })

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.number(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.content

private fun JsonObject.texts(name: String): List<String> = when (val value = this[name]) {
    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    is JsonPrimitive -> listOfNotNull(value.contentOrNull)
    else -> emptyList()
}

private fun joined(vararg parts: String?): String = parts.filterNotNull().filter { it.isNotBlank() }.joinToString(", ")

private fun quoted(value: String?): String? = value?.let { "\"$it\"" }

/** Desktop strips the shell wrapper from Execute headers. */
private val shellWrapper = Regex("""^(?:/bin/)?(?:ba|z)?sh\s+-l?c\s+(['"])(.*)\1\s*$""", RegexOption.DOT_MATCHES_ALL)

internal fun stripShell(command: String): String = shellWrapper.matchEntire(command.trim())?.groupValues?.get(2) ?: command.trim()

private fun todoSummary(input: JsonObject): String {
    val todos = (input["todos"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.text("status") } ?: return ""
    val pending = todos.count { it == "pending" }
    val active = todos.count { it == "in_progress" }
    val done = todos.count { it == "completed" }
    return "Updated: ${todos.size} total ($pending pending, $active in progress, $done completed)"
}

/** Copied from desktop's tool registry (UI reference 4.3). */
val toolRegistry: Map<String, ToolDisplay> = mapOf(
    "Execute" to ToolDisplay("Execute") { it.text("command")?.let(::stripShell).orEmpty() },
    "Read" to ToolDisplay("Read") { input ->
        joined(input.text("file_path"), input.number("offset")?.let { "offset: $it" }, input.number("limit")?.let { "limit: $it" })
    },
    "Edit" to ToolDisplay("Edit") { it.text("file_path").orEmpty() },
    "MultiEdit" to ToolDisplay("Multi Edit") { it.text("file_path").orEmpty() },
    "Create" to ToolDisplay("Create") { it.text("file_path").orEmpty() },
    "ApplyPatch" to ToolDisplay("Apply Patch"),
    "Grep" to ToolDisplay("Grepped for") { input ->
        val pattern = quoted(input.text("pattern")).orEmpty()
        val where = input.text("path")?.let { " in $it" }.orEmpty()
        joined(pattern + where, input.text("glob_pattern")?.let { "glob: $it" })
    },
    "Glob" to ToolDisplay("Searched files for") { input ->
        val patterns = input.texts("patterns").ifEmpty { input.texts("pattern") }.joinToString(", ")
        patterns + input.text("folder")?.let { " in $it" }.orEmpty()
    },
    "LS" to ToolDisplay("Listed content of") { it.text("directory_path") ?: it.text("path").orEmpty() },
    "TodoWrite" to ToolDisplay("Plan", ::todoSummary),
    "WebSearch" to ToolDisplay("Searched the web for") { quoted(it.text("query")).orEmpty() },
    "FetchUrl" to ToolDisplay("Web Fetch") { it.text("url").orEmpty() },
    "AskUser" to ToolDisplay("Ask User"),
    "ExitSpecMode" to ToolDisplay("Propose Specification"),
    "RecommendMission" to ToolDisplay("Recommend Mission"),
    "ProposeMission" to ToolDisplay("Propose Mission"),
    "StartMissionRun" to ToolDisplay("Start Mission Run"),
    "Task" to ToolDisplay("Task") { it.text("description").orEmpty() },
    "Skill" to ToolDisplay("Skill") { quoted(it.text("skill")).orEmpty() },
    "GenerateImage" to ToolDisplay("Generate Image"),
    "ConnectApp" to ToolDisplay("Connect App"),
    "WaitForScript" to ToolDisplay("Wait for Script"),
)

/** Read, Grep, Glob, and LS runs fold into one "Explored" row. */
val exploreTools = setOf("Read", "Grep", "Glob", "LS")

fun toolDisplay(name: String): ToolDisplay = toolRegistry[name] ?: ToolDisplay(name)
