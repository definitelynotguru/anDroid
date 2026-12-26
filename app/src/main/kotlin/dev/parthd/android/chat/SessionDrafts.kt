package dev.parthd.android.chat

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.savedstate.SavedStateRegistry
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey

internal data class SessionDraft(
    val text: String = "",
    val attachments: List<Attachment> = emptyList(),
    val retry: RetryAttempt? = null,
) {
    val isEmpty: Boolean get() = text.isEmpty() && attachments.isEmpty()

    companion object {
        val Empty = SessionDraft()
    }
}

internal val LocalSessionDraftStore = compositionLocalOf<SessionDraftStore?> { null }

/**
 * Keeps unsent per-session composer drafts (text + bounded in-memory attachments) scoped to one
 * signed-in [accountId]. Lives on [dev.parthd.android.AccountSession] so drafts survive navigation
 * and configuration changes while signing out clears memory and blocks writes from disposing screens.
 */
internal class SessionDraftStore(
    val accountId: String,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxSavedChars: Int = DEFAULT_MAX_SAVED_CHARS,
    private val maxAttachmentBytes: Long = DEFAULT_MAX_ATTACHMENT_BYTES,
) {
    private val lock = Any()
    private var closed = false
    private var allowSavedStateRestore = true
    private val drafts = LinkedHashMap<SessionKey, SessionDraft>(16, 0.75f, true)

    val isClosed: Boolean get() = synchronized(lock) { closed }

    /** Marks a fresh interactive sign-in so any stale Activity SavedState bundle is discarded. */
    fun disallowSavedStateRestore() {
        synchronized(lock) { allowSavedStateRestore = false }
    }

    fun get(key: SessionKey): SessionDraft = synchronized(lock) {
        if (closed) SessionDraft.Empty else drafts[key] ?: SessionDraft.Empty
    }

    fun put(key: SessionKey, draft: SessionDraft) {
        synchronized(lock) {
            if (closed) return
            val normalized = if (draft.attachments.isNotEmpty() && attachmentBytes(draft.attachments) > maxAttachmentBytes) {
                draft.copy(attachments = emptyList(), retry = null)
            } else {
                draft
            }
            if (normalized.isEmpty) {
                drafts.remove(key)
            } else {
                drafts[key] = normalized
                trimLocked()
            }
        }
    }

    fun put(key: SessionKey, text: String, attachments: List<Attachment> = emptyList(), retry: RetryAttempt? = null) =
        put(key, SessionDraft(text, attachments, retry))

    fun clear(key: SessionKey) {
        synchronized(lock) { drafts.remove(key) }
    }

    /** Clears all in-memory drafts and rejects subsequent writes, e.g. from disposing screens on logout. */
    fun close() {
        synchronized(lock) {
            closed = true
            drafts.clear()
        }
    }

    internal fun saveState(): Bundle {
        val out = Bundle()
        synchronized(lock) {
            if (closed || drafts.isEmpty()) return out
            // Save most-recently-used text entries first so older drafts drop first if the bundle budget fills.
            // Raw attachment bytes stay in memory only and never enter Binder-backed SavedState bundles.
            var remaining = maxSavedChars
            val order = ArrayList<String>()
            for ((key, draft) in drafts.entries.toList().asReversed()) {
                val text = draft.text
                if (text.isEmpty() || text.length > remaining) continue
                val encoded = encodeKey(key)
                out.putString(encoded, text)
                if (draft.attachments.isEmpty()) {
                    draft.retry?.let { retry ->
                        out.putString("$PREFIX_RETRY_ID$encoded", retry.messageId)
                        out.putString("$PREFIX_RETRY_FP$encoded", retry.fingerprint)
                    }
                }
                order.add(encoded)
                remaining -= text.length
            }
            if (order.isNotEmpty()) {
                order.reverse()
                out.putStringArrayList(KEY_ORDER, order)
                out.putString(KEY_ACCOUNT_ID, accountId)
            }
        }
        return out
    }

    internal fun restoreState(saved: Bundle) {
        synchronized(lock) {
            if (closed || !allowSavedStateRestore) return
            if (saved.getString(KEY_ACCOUNT_ID) != accountId) return
            val order = saved.getStringArrayList(KEY_ORDER) ?: return
            for (rawKey in order) {
                val key = decodeKey(rawKey) ?: continue
                val text = saved.getString(rawKey) ?: continue
                if (text.isNotEmpty() && key !in drafts) {
                    val retryId = saved.getString("$PREFIX_RETRY_ID$rawKey")
                    val retryFp = saved.getString("$PREFIX_RETRY_FP$rawKey")
                    val retry = if (!retryId.isNullOrEmpty() && !retryFp.isNullOrEmpty()) RetryAttempt(retryId, retryFp) else null
                    drafts[key] = SessionDraft(text = text, retry = retry)
                }
            }
            trimLocked()
        }
    }

    private fun trimLocked() {
        while (drafts.size > maxEntries) {
            val eldest = drafts.entries.iterator().next()
            drafts.remove(eldest.key)
        }
        var totalAttach = drafts.values.sumOf { attachmentBytes(it.attachments) }
        if (totalAttach <= maxAttachmentBytes) return
        val iter = drafts.entries.iterator()
        while (iter.hasNext() && totalAttach > maxAttachmentBytes) {
            val entry = iter.next()
            val bytes = attachmentBytes(entry.value.attachments)
            if (bytes == 0L) continue
            totalAttach -= bytes
            if (entry.value.text.isEmpty()) {
                iter.remove()
            } else {
                entry.setValue(entry.value.copy(attachments = emptyList(), retry = null))
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 64
        const val DEFAULT_MAX_SAVED_CHARS = 64_000
        const val DEFAULT_MAX_ATTACHMENT_BYTES = 16L * 1024 * 1024
        internal const val REGISTRY_KEY = "chat-session-drafts"
        private const val KEY_ACCOUNT_ID = "account_id"
        private const val KEY_ORDER = "order"
        private const val PREFIX_RETRY_ID = "retry_id:"
        private const val PREFIX_RETRY_FP = "retry_fp:"

        internal fun attachmentBytes(attachments: List<Attachment>): Long = attachments.sumOf { item ->
            when (item) {
                is Attachment.Image -> item.jpeg.size.toLong() + item.thumbnail.size.toLong()
                is Attachment.Document -> item.data.size.toLong()
            }
        }

        internal fun encodeKey(key: SessionKey): String =
            "${key.machineId.value.length}:${key.machineId.value}:${key.sessionId}"

        internal fun decodeKey(raw: String): SessionKey? {
            val colon = raw.indexOf(':')
            if (colon <= 0) return null
            val lenText = raw.substring(0, colon)
            val len = lenText.toIntOrNull() ?: return null
            if (len <= 0 || len.toString() != lenText) return null
            val start = colon + 1
            if (len > raw.length - start - 1) return null
            if (raw[start + len] != ':') return null
            val machine = raw.substring(start, start + len)
            val session = raw.substring(start + len + 1)
            if (session.isEmpty()) return null
            return SessionKey(MachineId(machine), session)
        }
    }
}

/**
 * Restores account-scoped drafts synchronously on first composition so child chat screens read them
 * on frame 0, and registers the bounded SavedStateProvider for process death.
 */
@Composable
internal fun BindSessionDrafts(
    store: SessionDraftStore,
    registry: SavedStateRegistry,
) {
    remember(registry, store) {
        registry.consumeRestoredStateForKey(SessionDraftStore.REGISTRY_KEY)?.let(store::restoreState)
        true
    }
    DisposableEffect(registry, store) {
        val provider = SavedStateRegistry.SavedStateProvider { store.saveState() }
        registry.unregisterSavedStateProvider(SessionDraftStore.REGISTRY_KEY)
        registry.registerSavedStateProvider(SessionDraftStore.REGISTRY_KEY, provider)
        onDispose {
            if (registry.getSavedStateProvider(SessionDraftStore.REGISTRY_KEY) === provider) {
                registry.unregisterSavedStateProvider(SessionDraftStore.REGISTRY_KEY)
            }
        }
    }
}
