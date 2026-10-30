package dev.parthd.android.chat.files

import dev.parthd.android.ui.theme.DarkFactoryColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileTreeTest {
    private val tree = FileTree(listOf("src/deep/deeper/x.py", "src/hello.kt", "docs/a.md", "README.md", "Zeta.txt", "app/Main.kt"))

    private fun List<TreeRow>.drawn() = map { "  ".repeat(it.depth) + it.name + if (it.folder) (if (it.open) "/ open" else "/") else "" }

    @Test
    fun aClosedTreeShowsTheRootFoldersFirstThenItsFilesByName() {
        assertEquals(listOf("app/", "docs/", "src/", "README.md", "Zeta.txt"), tree.rows(emptySet()).drawn())
    }

    @Test
    fun anOpenFolderShowsItsChildrenUnderItAndAClosedOneHidesThem() {
        assertEquals(
            listOf("app/", "docs/", "src/ open", "  deep/", "  hello.kt", "README.md", "Zeta.txt"),
            tree.rows(setOf("src")).drawn(),
        )
        assertEquals(
            listOf("app/", "docs/", "src/ open", "  deep/ open", "    deeper/ open", "      x.py", "  hello.kt", "README.md", "Zeta.txt"),
            tree.rows(setOf("src", "src/deep", "src/deep/deeper")).drawn(),
        )
        // An open folder under a closed one stays hidden.
        assertEquals(listOf("app/", "docs/", "src/", "README.md", "Zeta.txt"), tree.rows(setOf("src/deep")).drawn())
    }

    @Test
    fun rowsCarryTheirWorkspacePaths() {
        val rows = tree.rows(setOf("src"))
        assertEquals(TreeRow("src/deep", "deep", 1, folder = true, open = false), rows[3])
        assertEquals(TreeRow("src/hello.kt", "hello.kt", 1, folder = false, open = false), rows[4])
    }

    @Test
    fun aFolderListingAddsItsFilesToTheTree() {
        val more = FileTree(listOf("big/a.txt", "top.txt")).with(listOf("big/a.txt", "big/more/b.txt"))
        assertEquals(setOf("big/a.txt", "top.txt", "big/more/b.txt"), more.files)
        assertEquals(listOf("big/ open", "  more/", "  a.txt", "top.txt"), more.rows(setOf("big")).drawn())
    }

    @Test
    fun aSearchResultOpensEveryFolderAboveIt() {
        assertEquals(setOf("src", "src/deep"), foldersTo("src/deep/"))
        assertEquals(setOf("src", "src/deep"), foldersTo("src/deep/x.py"))
        assertEquals(emptySet<String>(), foldersTo("README.md"))
    }

    @Test
    fun aFinalNewlineAddsNoLine() {
        assertEquals(listOf("a", "b"), fileLines("a\nb\n"))
        assertEquals(listOf("a", "", "b"), fileLines("a\n\nb"))
        assertEquals(listOf(""), fileLines(""))
    }

    @Test
    fun eachLineIsHighlightedWithTheChangesDiffPalette() {
        val colors = DarkFactoryColors
        val lines = highlightedFileLines("fun main() {}\nval x = \"hi\"\n", "kt", colors)!!
        assertEquals(listOf("fun main() {}", "val x = \"hi\""), lines.map { it.text })
        val keyword = lines[1].spanStyles.first { lines[1].text.substring(it.start, it.end) == "val" }
        assertEquals(colors.accentFill, keyword.item.color)
        val string = lines[1].spanStyles.first { lines[1].text.substring(it.start, it.end).contains("hi") }
        assertEquals(colors.successText, string.item.color)
    }

    @Test
    fun plainFilesAndFilesOver2000LinesAreNotHighlighted() {
        val colors = DarkFactoryColors
        assertNull(highlightedFileLines("# notes\n", "", colors))
        assertNull(highlightedFileLines("val x = 1\n".repeat(2_001), "kt", colors))
        assertEquals(2_000, highlightedFileLines("val x = 1\n".repeat(2_000), "kt", colors)!!.size)
    }
}
