package dev.parthd.android.chat.diff

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Line-anchored, so a unified diff that adds a line mentioning these headers still parses as one. */
private val envelopeHeader = Regex("^\\*\\*\\* (?:Begin Patch|Add File: |Update File: |Delete File: )", RegexOption.MULTILINE)

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

/**
 * `*** Begin Patch` envelopes, the format ApplyPatch takes besides plain unified diffs: one
 * `*** Add File:`, `*** Update File:`, or `*** Delete File:` section per file, with `@@` anchors
 * and `+`, `-`, and space prefixed lines. Line numbers are unknown, so none are set.
 */
internal fun parsePatchEnvelope(text: String): List<FileDiff> {
    val files = mutableListOf<FileDiff>()
    var path: String? = null
    var status = "modified"
    var lines = mutableListOf<DiffLine>()
    fun flush() {
        path?.let { files += FileDiff(path = it, status = status, lines = lines.toList()) }
        path = null
        lines = mutableListOf()
    }
    for (line in text.split('\n')) {
        when {
            line.startsWith("*** Add File: ") -> { flush(); path = line.removePrefix("*** Add File: ").trim(); status = "added" }
            line.startsWith("*** Update File: ") -> { flush(); path = line.removePrefix("*** Update File: ").trim(); status = "modified" }
            line.startsWith("*** Delete File: ") -> { flush(); path = line.removePrefix("*** Delete File: ").trim(); status = "deleted" }
            line.startsWith("*** Move to: ") -> { path = line.removePrefix("*** Move to: ").trim(); status = "renamed" }
            line.startsWith("*** ") -> {}
            path == null -> {}
            line.startsWith("@@") -> lines += DiffLine(LineKind.Hunk, line)
            line.startsWith("+") -> lines += DiffLine(LineKind.Added, line.substring(1))
            line.startsWith("-") -> lines += DiffLine(LineKind.Removed, line.substring(1))
            line.startsWith(" ") -> lines += DiffLine(LineKind.Context, line.substring(1))
        }
    }
    flush()
    return files
}

/** The change an Edit, MultiEdit, Create, or ApplyPatch call makes, read from its input. */
fun toolDiff(name: String, input: JsonObject): List<FileDiff> {
    val path = input.text("file_path").orEmpty()
    return when (name) {
        "Edit" -> {
            val old = input.text("old_str") ?: return emptyList()
            val new = input.text("new_str") ?: return emptyList()
            listOf(FileDiff(path, lines = lineDiff(old, new)))
        }
        "MultiEdit" -> {
            val edits = (input["edits"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            // Each edit's position in the file is unknown, so its numbers would restart at 1; drop them.
            val lines = edits.flatMapIndexed { index, edit ->
                val hunk = lineDiff(edit.text("old_str").orEmpty(), edit.text("new_str").orEmpty())
                    .map { it.copy(oldLine = null, newLine = null) }
                if (index == 0) hunk else listOf(DiffLine(LineKind.Hunk, "@@")) + hunk
            }
            if (lines.isEmpty()) emptyList() else listOf(FileDiff(path, lines = lines))
        }
        "Create" -> {
            val content = input.text("content") ?: return emptyList()
            listOf(FileDiff(path, status = "added", lines = content.removeSuffix("\n").split('\n').mapIndexed { i, line -> DiffLine(LineKind.Added, line, newLine = i + 1) }))
        }
        "ApplyPatch" -> {
            val patch = input.text("patch") ?: input.text("input") ?: return emptyList()
            if (envelopeHeader.containsMatchIn(patch)) {
                parsePatchEnvelope(patch)
            } else {
                parseUnifiedDiff(patch)
            }
        }
        else -> emptyList()
    }
}
