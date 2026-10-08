package dev.parthd.android.debug.export

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.fail
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadSinkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val uri: Uri = Uri.parse("content://downloads/pending/1")

    @Test
    fun publishesToDownloadsWithPendingClearedAfterWrite() = runBlocking {
        val zip = tmp.newFile("export.zip").apply { writeText("zip-bytes") }
        var inserted: ContentValues? = null
        var updated: ContentValues? = null
        val written = ByteArrayOutputStream()
        var discarded = false
        val sink = MediaStoreDownloadSink(
            insert = { values -> inserted = values; uri },
            write = { target, file ->
                assertEquals(uri, target)
                written.writeBytes(file.readBytes())
            },
            update = { target, values ->
                assertEquals(uri, target)
                updated = values
            },
            discard = { discarded = true },
            clock = { 1_700_000_000_000L },
        )

        val published = sink.publish(zip)

        val values = inserted!!
        val name = values.getAsString(MediaStore.Downloads.DISPLAY_NAME)
        assertTrue(name, name.matches(Regex("anDroid-debug-\\d{8}-\\d{6}\\.zip")))
        assertEquals("application/zip", values.getAsString(MediaStore.Downloads.MIME_TYPE))
        assertEquals("Download/anDroid", values.getAsString(MediaStore.Downloads.RELATIVE_PATH))
        assertEquals(1, values.getAsInteger(MediaStore.Downloads.IS_PENDING))
        assertEquals(0, updated!!.getAsInteger(MediaStore.Downloads.IS_PENDING))
        assertEquals("zip-bytes", written.toString(Charsets.UTF_8))
        assertEquals(name, published.displayName)
        assertEquals(uri, published.uri)
        assertTrue(!discarded)
    }

    @Test
    @Config(sdk = [28])
    fun belowQTheRowCarriesADataPathInsteadOfPendingFlags() = runBlocking {
        val zip = tmp.newFile("export.zip").apply { writeText("zip-bytes") }
        var inserted: ContentValues? = null
        val legacyDir = File(tmp.root, "Download/anDroid")
        val sink = MediaStoreDownloadSink(
            insert = { values -> inserted = values; uri },
            write = { _, _ -> },
            update = { _, _ -> fail("nothing is pending below API 29") },
            discard = { fail("discard must not run on success") },
            legacyDir = legacyDir,
        )

        sink.publish(zip)

        val values = inserted!!
        val name = values.getAsString(MediaStore.Downloads.DISPLAY_NAME)
        assertTrue(name, name.matches(Regex("anDroid-debug-\\d{8}-\\d{6}\\.zip")))
        assertEquals("application/zip", values.getAsString(MediaStore.Downloads.MIME_TYPE))
        assertEquals(File(legacyDir, name).absolutePath, values.getAsString(MediaStore.MediaColumns.DATA))
        assertTrue(!values.containsKey(MediaStore.Downloads.RELATIVE_PATH))
        assertTrue(!values.containsKey(MediaStore.Downloads.IS_PENDING))
    }

    @Test
    fun aWriteFailureDiscardsTheRowAndFails() = runBlocking {
        val zip = tmp.newFile("export.zip").apply { writeText("zip-bytes") }
        var discarded: Uri? = null
        val sink = MediaStoreDownloadSink(
            insert = { uri },
            write = { _, _ -> throw IOException("disk full") },
            update = { _, _ -> fail("must not mark a failed write as ready") },
            discard = { discarded = it },
        )

        try {
            sink.publish(zip)
            fail("publish must rethrow the write failure")
        } catch (e: IOException) {
            assertEquals("disk full", e.message)
        }
        assertEquals(uri, discarded)
    }

    @Test
    fun aRefusedInsertFails() = runBlocking {
        val sink = MediaStoreDownloadSink(
            insert = { null },
            write = { _, _ -> fail("nothing to write without a row") },
            update = { _, _ -> },
            discard = { },
        )

        try {
            sink.publish(tmp.newFile("export.zip"))
            fail("publish must fail when MediaStore refuses the insert")
        } catch (e: IOException) {
            assertEquals("MediaStore refused the export", e.message)
        }
    }
}
