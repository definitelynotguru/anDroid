package dev.parthd.android.chat.files

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest

/** An unsaved edit: the file, its text, and the read it started from, whose [fingerprint] a save sends as its base. */
@Serializable
data class FileDraft(val path: String, val text: String, val base: String, val fingerprint: String?)

/** Where one session's unsaved edit waits for the next process. */
interface FileDrafts {
    fun read(): FileDraft?

    /** Null forgets the draft. */
    fun write(draft: FileDraft?)

    object None : FileDrafts {
        override fun read(): FileDraft? = null

        override fun write(draft: FileDraft?) = Unit
    }
}

/**
 * One file per machine and session in [dir]. A draft is written beside it and renamed over it, so a
 * process killed mid-write leaves the draft before. Kept on disk, since an edit can near 1 MB, which a
 * saved-state Bundle cannot carry.
 */
class FileDraftStore(private val dir: File, machineId: String, sessionId: String) : FileDrafts {
    private val file = File(dir, "${sha256("$machineId\n$sessionId")}.json")

    override fun read(): FileDraft? = try {
        Json.decodeFromString(FileDraft.serializer(), file.readText())
    } catch (e: FileNotFoundException) {
        null
    } catch (e: SerializationException) {
        null
    }

    override fun write(draft: FileDraft?) {
        if (draft == null) {
            file.delete()
            return
        }
        dir.mkdirs()
        val next = File(dir, "${file.name}.next")
        next.writeText(Json.encodeToString(FileDraft.serializer(), draft))
        if (!next.renameTo(file)) throw IOException("Could not write ${file.path}")
    }
}

private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

