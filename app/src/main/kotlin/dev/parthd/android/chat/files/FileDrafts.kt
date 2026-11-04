package dev.parthd.android.chat.files

import kotlinx.serialization.Serializable
import java.io.File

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

@Suppress("UNUSED_PARAMETER")
class FileDraftStore(dir: File, machineId: String, sessionId: String) : FileDrafts {
    override fun read(): FileDraft? = null

    override fun write(draft: FileDraft?) = Unit
}
