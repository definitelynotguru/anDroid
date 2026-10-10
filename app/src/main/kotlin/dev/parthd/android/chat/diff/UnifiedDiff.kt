package dev.parthd.android.chat.diff

import androidx.compose.runtime.Immutable

enum class LineKind { Context, Added, Removed, Hunk, Note }

/** One row of a diff. Line numbers are null where the side has no line, and for hunk and note rows. */
@Immutable
data class DiffLine(val kind: LineKind, val text: String, val oldLine: Int? = null, val newLine: Int? = null)

@Immutable
data class FileDiff(
    val path: String,
    /** Set when the file was renamed or copied. */
    val oldPath: String? = null,
    val status: String = "modified",
    val lines: List<DiffLine> = emptyList(),
    val binary: Boolean = false,
) {
    val additions: Int get() = lines.count { it.kind == LineKind.Added }
    val deletions: Int get() = lines.count { it.kind == LineKind.Removed }
}

private val hunkHeader = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@(.*)$""")

private fun unquote(path: String): String = path.removeSurrounding("\"")

private fun stripPrefix(path: String): String? = when {
    path == "/dev/null" -> null
    path.startsWith("a/") || path.startsWith("b/") -> path.substring(2)
    else -> path
}

/** Parses `git diff` output into files, hunks, and numbered lines. */
fun parseUnifiedDiff(text: String): List<FileDiff> {
    if (text.isBlank()) return emptyList()
    val files = mutableListOf<FileDiff>()
    var current: FileDiff? = null
    var lines = mutableListOf<DiffLine>()
    var oldLine = 0
    var newLine = 0
    var inHunk = false
    fun flush() {
        current?.let { files += it.copy(lines = lines.toList()) }
        current = null
        lines = mutableListOf()
        inHunk = false
    }
    for (raw in text.split('\n')) {
        val line = raw.removeSuffix("\r")
        when {
            line.startsWith("diff --git ") -> {
                flush()
                val parts = line.removePrefix("diff --git ").split(" b/", limit = 2)
                val path = parts.getOrNull(1)?.let(::unquote) ?: unquote(parts[0]).removePrefix("a/")
                current = FileDiff(path = path)
            }
            !inHunk && line.startsWith("new file mode") -> current = current?.copy(status = "added")
            !inHunk && line.startsWith("deleted file mode") -> current = current?.copy(status = "deleted")
            !inHunk && line.startsWith("rename from ") -> current = current?.copy(oldPath = line.removePrefix("rename from "), status = "renamed")
            !inHunk && line.startsWith("rename to ") -> current = current?.copy(path = line.removePrefix("rename to "))
            !inHunk && line.startsWith("Binary files ") -> current = current?.copy(binary = true)
            !inHunk && line.startsWith("--- ") -> {
                if (current == null) current = FileDiff(path = "")
                val old = stripPrefix(unquote(line.removePrefix("--- ").substringBefore('\t')))
                if (old == null) current = current?.copy(status = "added")
                if (current?.path.isNullOrEmpty() && old != null) current = current?.copy(path = old)
            }
            !inHunk && line.startsWith("+++ ") -> {
                val new = stripPrefix(unquote(line.removePrefix("+++ ").substringBefore('\t')))
                if (new == null) current = current?.copy(status = "deleted") else current = current?.copy(path = new)
            }
            line.startsWith("@@") -> {
                val match = hunkHeader.matchEntire(line) ?: continue
                if (current == null) current = FileDiff(path = "")
                oldLine = match.groupValues[1].toInt()
                newLine = match.groupValues[3].toInt()
                inHunk = true
                lines += DiffLine(LineKind.Hunk, line)
            }
            inHunk && line.startsWith("+") -> lines += DiffLine(LineKind.Added, line.substring(1), newLine = newLine++)
            inHunk && line.startsWith("-") -> lines += DiffLine(LineKind.Removed, line.substring(1), oldLine = oldLine++)
            inHunk && line.startsWith(" ") -> lines += DiffLine(LineKind.Context, line.substring(1), oldLine++, newLine++)
            inHunk && line.startsWith("\\") -> lines += DiffLine(LineKind.Note, line.removePrefix("\\ "))
            inHunk && line.isEmpty() -> {}
            else -> inHunk = false
        }
    }
    flush()
    return files
}

/**
 * The line diff between two texts, as one hunk with [context] unchanged lines around each change.
 * Used for Edit and Create tool calls, which carry the old and new text rather than a patch.
 */
fun lineDiff(old: String, new: String, startLine: Int = 1, context: Int = 3): List<DiffLine> {
    val a = if (old.isEmpty()) emptyList() else old.split('\n')
    val b = if (new.isEmpty()) emptyList() else new.split('\n')
    // Trim the common head and tail first so the quadratic table stays small for typical edits.
    var head = 0
    while (head < a.size && head < b.size && a[head] == b[head]) head++
    var tail = 0
    while (tail < a.size - head && tail < b.size - head && a[a.size - 1 - tail] == b[b.size - 1 - tail]) tail++
    val midA = a.subList(head, a.size - tail)
    val midB = b.subList(head, b.size - tail)
    val ops = mutableListOf<DiffLine>()
    var oldNo = startLine
    var newNo = startLine
    for (i in 0 until head) ops += DiffLine(LineKind.Context, a[i], oldNo++, newNo++)
    if (midA.size * midB.size > 4_000_000) {
        midA.forEach { ops += DiffLine(LineKind.Removed, it, oldLine = oldNo++) }
        midB.forEach { ops += DiffLine(LineKind.Added, it, newLine = newNo++) }
    } else {
        val lcs = Array(midA.size + 1) { IntArray(midB.size + 1) }
        for (i in midA.indices.reversed()) for (j in midB.indices.reversed()) {
            lcs[i][j] = if (midA[i] == midB[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
        }
        var i = 0
        var j = 0
        while (i < midA.size || j < midB.size) {
            when {
                i < midA.size && j < midB.size && midA[i] == midB[j] -> {
                    ops += DiffLine(LineKind.Context, midA[i++], oldNo++, newNo++)
                    j++
                }
                // Removals go first on a tie, as git prints them.
                i < midA.size && (j == midB.size || lcs[i + 1][j] >= lcs[i][j + 1]) -> ops += DiffLine(LineKind.Removed, midA[i++], oldLine = oldNo++)
                else -> ops += DiffLine(LineKind.Added, midB[j++], newLine = newNo++)
            }
        }
    }
    for (k in a.size - tail until a.size) ops += DiffLine(LineKind.Context, a[k], oldNo++, newNo++)
    return trimContext(ops, context)
}

/** Keeps [context] lines around each change and drops the rest. */
internal fun trimContext(lines: List<DiffLine>, context: Int): List<DiffLine> {
    val changed = lines.indices.filter { lines[it].kind == LineKind.Added || lines[it].kind == LineKind.Removed }
    if (changed.isEmpty()) return emptyList()
    val keep = BooleanArray(lines.size)
    for (index in changed) for (k in (index - context).coerceAtLeast(0)..(index + context).coerceAtMost(lines.lastIndex)) keep[k] = true
    return lines.filterIndexed { index, _ -> keep[index] }
}
