package dev.parthd.android.chat

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import java.util.IdentityHashMap

/**
 * Keeps unsent composer text keyed by [SessionKey] across chat navigation within an Activity,
 * and saves a bounded MRU subset into the Activity's SavedStateRegistry across recreation.
 */
internal class SessionDraftStore(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxSavedChars: Int = DEFAULT_MAX_SAVED_CHARS,
) {
    private val lock = Any()
    private val drafts = LinkedHashMap<SessionKey, String>(16, 0.75f, true)

    fun get(key: SessionKey): String = synchronized(lock) { drafts[key].orEmpty() }

    fun put(key: SessionKey, text: String) {
        synchronized(lock) {
            if (text.isEmpty()) {
                drafts.remove(key)
            } else {
                drafts[key] = text
                while (drafts.size > maxEntries) {
                    val eldest = drafts.entries.iterator().next()
                    drafts.remove(eldest.key)
                }
            }
        }
    }

    fun clear(key: SessionKey) {
        synchronized(lock) { drafts.remove(key) }
    }

    internal fun saveState(): Bundle {
        val out = Bundle()
        synchronized(lock) {
            // Save most-recently-used entries first so older drafts drop first if the bundle budget fills.
            var remaining = maxSavedChars
            for ((key, text) in drafts.entries.toList().asReversed()) {
                if (text.isEmpty() || text.length > remaining) continue
                out.putString(encodeKey(key), text)
                remaining -= text.length
            }
        }
        return out
    }

    internal fun restoreState(saved: Bundle) {
        synchronized(lock) {
            for (rawKey in saved.keySet()) {
                val key = decodeKey(rawKey) ?: continue
                val text = saved.getString(rawKey) ?: continue
                if (text.isNotEmpty() && key !in drafts) {
                    drafts[key] = text
                }
            }
            while (drafts.size > maxEntries) {
                val eldest = drafts.entries.iterator().next()
                drafts.remove(eldest.key)
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 64
        const val DEFAULT_MAX_SAVED_CHARS = 64_000
        private const val REGISTRY_KEY = "chat-session-drafts"
        private val stores = IdentityHashMap<ComponentActivity, SessionDraftStore>()

        fun forActivity(activity: ComponentActivity): SessionDraftStore =
            stores.getOrPut(activity) {
                SessionDraftStore().also { store ->
                    val registry = activity.savedStateRegistry
                    registry.consumeRestoredStateForKey(REGISTRY_KEY)?.let(store::restoreState)
                    registry.registerSavedStateProvider(REGISTRY_KEY, store::saveState)
                    activity.lifecycle.addObserver(
                        LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_DESTROY) {
                                stores.remove(activity)
                            }
                        },
                    )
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
