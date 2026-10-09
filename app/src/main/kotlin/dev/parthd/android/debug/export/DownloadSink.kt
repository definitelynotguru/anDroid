package dev.parthd.android.debug.export

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A zip sitting in Downloads. */
data class PublishedExport(val displayName: String, val uri: Uri)

/** Where the finished zip goes. The seam lets tests capture the MediaStore values instead of touching a device. */
fun interface DownloadSink {
    suspend fun publish(zip: File): PublishedExport
}

private const val MIME = "application/zip"
private const val RELATIVE_PATH = "Download/anDroid"

/**
 * Publishes through MediaStore.Downloads. The system calls are constructor lambdas so a test can
 * fake them and read the values back; the [android] factory wires the real content resolver.
 */
class MediaStoreDownloadSink(
    private val insert: (ContentValues) -> Uri?,
    private val write: (Uri, File) -> Unit,
    private val update: (Uri, ContentValues) -> Unit,
    private val discard: (Uri) -> Unit,
    /** Pre-API-29 Downloads home; MediaStore.Downloads does not exist there. Unused on 29+. */
    private val legacyDir: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : DownloadSink {
    override suspend fun publish(zip: File): PublishedExport = withContext(Dispatchers.IO) {
        val name = fileName(clock())
        // RELATIVE_PATH and IS_PENDING exist from API 29; below that the row goes into
        // MediaStore.Files with an explicit DATA path, visible as soon as it is written.
        val pending = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, MIME)
            if (pending) {
                put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.Downloads.IS_PENDING, 1)
            } else {
                val dir = legacyDir ?: throw IOException("No Downloads directory for this Android version")
                @Suppress("DEPRECATION")
                put(MediaStore.MediaColumns.DATA, File(dir, name).absolutePath)
            }
        }
        val uri = insert(values) ?: throw IOException("MediaStore refused the export")
        try {
            write(uri, zip)
            if (pending) {
                update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) })
            }
        } catch (e: Exception) {
            // A half-written row would sit in Downloads forever.
            discard(uri)
            throw e
        }
        PublishedExport(name, uri)
    }

    companion object {
        fun fileName(epochMillis: Long): String =
            "anDroid-debug-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(epochMillis)) + ".zip"

        fun android(context: Context): MediaStoreDownloadSink {
            val resolver = context.contentResolver
            @Suppress("DEPRECATION")
            val legacyDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "anDroid")
            return MediaStoreDownloadSink(
                insert = { values ->
                    val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    } else {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                            throw IOException("Allow storage access to save logs to Downloads")
                        }
                        // The provider does not create directories for DATA paths.
                        legacyDir.mkdirs()
                        MediaStore.Files.getContentUri("external")
                    }
                    resolver.insert(collection, values)
                },
                write = { uri, zip ->
                    resolver.openOutputStream(uri, "w")?.use { out -> zip.inputStream().use { it.copyTo(out) } }
                        ?: throw IOException("Could not open the export for writing")
                },
                update = { uri, values -> resolver.update(uri, values, null, null) },
                discard = { uri -> resolver.delete(uri, null, null) },
                legacyDir = legacyDir,
            )
        }
    }
}
