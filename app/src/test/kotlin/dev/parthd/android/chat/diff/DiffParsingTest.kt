package dev.parthd.android.chat.diff

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffParsingTest {
    private val gitDiff = """
        diff --git a/src/App.kt b/src/App.kt
        index 1111111..2222222 100644
        --- a/src/App.kt
        +++ b/src/App.kt
        @@ -10,4 +10,5 @@ class App {
             val a = 1
        -    val b = 2
        +    val b = 3
        +    val c = 4
             val d = 5
        \ No newline at end of file
        diff --git a/docs/new.md b/docs/new.md
        new file mode 100644
        --- /dev/null
        +++ b/docs/new.md
        @@ -0,0 +1,2 @@
        +# Title
        +Body
        diff --git a/old.txt b/old.txt
        deleted file mode 100644
        --- a/old.txt
        +++ /dev/null
        @@ -1 +0,0 @@
        -gone
        diff --git a/a.png b/a.png
        Binary files a/a.png and b/a.png differ
        diff --git a/from.kt b/to.kt
        similarity index 100%
        rename from from.kt
        rename to to.kt
    """.trimIndent()

    @Test
    fun parsesFilesHunksAndLineNumbers() {
        val files = parseUnifiedDiff(gitDiff)
        assertEquals(listOf("src/App.kt", "docs/new.md", "old.txt", "a.png", "to.kt"), files.map { it.path })
        val app = files[0]
        assertEquals("modified", app.status)
        assertEquals(2, app.additions)
        assertEquals(1, app.deletions)
        val kinds = app.lines.map { it.kind }
        assertEquals(listOf(LineKind.Hunk, LineKind.Context, LineKind.Removed, LineKind.Added, LineKind.Added, LineKind.Context, LineKind.Note), kinds)
        assertEquals(10 to 10, app.lines[1].oldLine to app.lines[1].newLine)
        assertEquals(11, app.lines[2].oldLine)
        assertEquals(12, app.lines[4].newLine)
        assertEquals(12 to 13, app.lines[5].oldLine to app.lines[5].newLine)
        assertEquals("added", files[1].status)
        assertEquals("deleted", files[2].status)
        assertTrue(files[3].binary)
        assertEquals("renamed", files[4].status)
        assertEquals("from.kt", files[4].oldPath)
    }

    @Test
    fun emptyDiffHasNoFiles() {
        assertEquals(emptyList<FileDiff>(), parseUnifiedDiff(""))
        assertEquals(emptyList<FileDiff>(), parseUnifiedDiff("  \n\t\n"))
    }

    @Test
    fun headerOnlyFilesKeepTheirStatusWithNoLines() {
        val files = parseUnifiedDiff(
            """
            diff --git a/empty.txt b/empty.txt
            new file mode 100644
            diff --git a/gone.txt b/gone.txt
            deleted file mode 100644
            --- a/gone.txt
            +++ /dev/null
            """.trimIndent(),
        )
        assertEquals(listOf("empty.txt" to "added", "gone.txt" to "deleted"), files.map { it.path to it.status })
        assertTrue(files.all { it.lines.isEmpty() && !it.binary })
    }

    @Test
    fun applyPatchWithAUnifiedDiffParsesLikeGit() {
        val unified = """
            --- a/src/a.kt
            +++ b/src/a.kt
            @@ -3,2 +3,2 @@
             keep
            -// *** Update File: not a header
            +*** Begin Patch is just text here
        """.trimIndent()
        val file = toolDiff("ApplyPatch", JsonObject(mapOf("patch" to JsonPrimitive(unified)))).single()
        assertEquals("src/a.kt", file.path)
        assertEquals(listOf(LineKind.Hunk, LineKind.Context, LineKind.Removed, LineKind.Added), file.lines.map { it.kind })
        assertEquals(3 to 3, file.lines[1].oldLine to file.lines[1].newLine)
    }

    @Test
    fun lineDiffKeepsThreeLinesOfContext() {
        val old = (1..20).joinToString("\n") { "line $it" }
        val new = old.replace("line 10", "line ten")
        val lines = lineDiff(old, new)
        assertEquals(1, lines.count { it.kind == LineKind.Added })
        assertEquals(1, lines.count { it.kind == LineKind.Removed })
        assertEquals(6, lines.count { it.kind == LineKind.Context })
        assertEquals(listOf(LineKind.Removed, LineKind.Added), lines.filter { it.kind != LineKind.Context }.map { it.kind })
        assertEquals("line 7", lines.first().text)
        assertEquals(7, lines.first().oldLine)
        assertEquals("line 13", lines.last().text)
    }

    @Test
    fun lineDiffOfIdenticalTextIsEmpty() {
        assertEquals(emptyList<DiffLine>(), lineDiff("same\ntext", "same\ntext"))
    }

    @Test
    fun patchEnvelopeSplitsFiles() {
        val patch = """
            *** Begin Patch
            *** Update File: src/a.kt
            @@ fun main
            -old
            +new
             keep
            *** Add File: src/b.kt
            +hello
            *** Delete File: src/c.kt
            *** End Patch
        """.trimIndent()
        val files = parsePatchEnvelope(patch)
        assertEquals(listOf("src/a.kt" to "modified", "src/b.kt" to "added", "src/c.kt" to "deleted"), files.map { it.path to it.status })
        assertEquals(listOf(LineKind.Hunk, LineKind.Removed, LineKind.Added, LineKind.Context), files[0].lines.map { it.kind })
    }

    @Test
    fun toolDiffReadsEditCreateAndApplyPatch() {
        fun input(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })
        val edit = toolDiff("Edit", input("file_path" to "a.kt", "old_str" to "x = 1", "new_str" to "x = 2"))
        assertEquals(1, edit.single().additions)
        assertEquals(1, edit.single().deletions)

        val create = toolDiff("Create", input("file_path" to "b.kt", "content" to "one\ntwo\n"))
        assertEquals("added", create.single().status)
        assertEquals(2, create.single().additions)

        val multi = toolDiff(
            "MultiEdit",
            JsonObject(
                mapOf(
                    "file_path" to JsonPrimitive("c.kt"),
                    "edits" to JsonArray(listOf(input("old_str" to "a", "new_str" to "b"), input("old_str" to "c", "new_str" to "d"))),
                ),
            ),
        )
        assertEquals(2, multi.single().additions)
        // Where each edit sits in the file is unknown, so no section claims line numbers.
        assertTrue(multi.single().lines.all { it.oldLine == null && it.newLine == null })

        val patch = toolDiff("ApplyPatch", input("patch" to "*** Begin Patch\n*** Add File: d.kt\n+hi\n*** End Patch"))
        assertEquals("d.kt", patch.single().path)
        assertEquals(emptyList<FileDiff>(), toolDiff("Read", input("file_path" to "a.kt")))
    }
}
