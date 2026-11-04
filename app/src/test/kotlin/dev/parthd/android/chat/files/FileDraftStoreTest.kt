package dev.parthd.android.chat.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileDraftStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val draft = FileDraft("src/a.kt", "new text", "old text", "f1")

    @Test
    fun aDraftOneStoreWritesIsReadByTheNextForItsSessionOnly() {
        val dir = folder.newFolder("drafts")
        FileDraftStore(dir, "box", "s1").write(draft)

        assertEquals(draft, FileDraftStore(dir, "box", "s1").read())
        assertNull(FileDraftStore(dir, "box", "s2").read())
        assertNull(FileDraftStore(dir, "other", "s1").read())

        FileDraftStore(dir, "box", "s1").write(null)
        assertNull(FileDraftStore(dir, "box", "s1").read())
    }

    @Test
    fun aDraftFileCutShortReadsAsNoDraft() {
        val dir = folder.newFolder("drafts")
        FileDraftStore(dir, "box", "s1").write(draft)
        val written = dir.listFiles().orEmpty().single()
        written.writeText(written.readText().take(10))

        assertNull(FileDraftStore(dir, "box", "s1").read())
    }
}
