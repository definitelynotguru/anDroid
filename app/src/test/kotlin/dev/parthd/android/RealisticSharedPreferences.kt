package dev.parthd.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Models Android's SharedPreferencesImpl failure semantics: commit() mutates the in-memory map
 * before reporting disk failure, and a later apply() or commit() flushes the full in-memory map
 * to [disks]. Construct a second [RealisticPrefsContext] with the same [disks] to simulate restart.
 */
internal class RealisticPrefsContext(
    base: Context,
    private val allowCommit: AtomicBoolean,
    val disks: MutableMap<String, MutableMap<String, Any?>> = linkedMapOf(),
) : ContextWrapper(base) {
    private val open = linkedMapOf<String, RealisticSharedPreferences>()

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        val key = name ?: ""
        return synchronized(open) {
            open.getOrPut(key) {
                RealisticSharedPreferences(disks.getOrPut(key) { linkedMapOf() }, allowCommit)
            }
        }
    }

    fun restart(allowCommit: AtomicBoolean = this.allowCommit): RealisticPrefsContext =
        RealisticPrefsContext(baseContext, allowCommit, disks)
}

private class RealisticSharedPreferences(
    private val disk: MutableMap<String, Any?>,
    private val allowCommit: AtomicBoolean,
) : SharedPreferences {
    private val lock = Any()
    private val memory: MutableMap<String, Any?> = copyMap(disk)

    override fun getAll(): MutableMap<String, *> = synchronized(lock) { copyMap(memory) }

    override fun getString(key: String?, defValue: String?): String? =
        synchronized(lock) { memory[key] as? String ?: defValue }

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        synchronized(lock) { (memory[key] as? Set<*>)?.mapTo(linkedSetOf()) { it as String } ?: defValues }

    override fun getInt(key: String?, defValue: Int): Int =
        synchronized(lock) { memory[key] as? Int ?: defValue }

    override fun getLong(key: String?, defValue: Long): Long =
        synchronized(lock) { memory[key] as? Long ?: defValue }

    override fun getFloat(key: String?, defValue: Float): Float =
        synchronized(lock) { memory[key] as? Float ?: defValue }

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        synchronized(lock) { memory[key] as? Boolean ?: defValue }

    override fun contains(key: String?): Boolean = synchronized(lock) { key in memory }

    override fun edit(): SharedPreferences.Editor = EditorImpl()

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    private inner class EditorImpl : SharedPreferences.Editor {
        private var clearAll = false
        private val staged = linkedMapOf<String, Any?>()

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = values?.toCollection(linkedSetOf())
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = null
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearAll = true
        }

        override fun commit(): Boolean = synchronized(lock) {
            applyToMemoryLocked()
            if (!allowCommit.get()) return false
            disk.clear()
            disk.putAll(copyMap(memory))
            true
        }

        override fun apply() {
            synchronized(lock) {
                applyToMemoryLocked()
                if (allowCommit.get()) {
                    disk.clear()
                    disk.putAll(copyMap(memory))
                }
            }
        }

        private fun applyToMemoryLocked() {
            if (clearAll) memory.clear()
            for ((k, v) in staged) {
                if (v == null) memory.remove(k)
                else if (v is Set<*>) memory[k] = v.toCollection(linkedSetOf())
                else memory[k] = v
            }
        }
    }

    private fun copyMap(source: Map<String, Any?>): MutableMap<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        for ((k, v) in source) {
            out[k] = if (v is Set<*>) v.toCollection(linkedSetOf()) else v
        }
        return out
    }
}
