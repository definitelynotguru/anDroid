package dev.parthd.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class CommitMode {
    SUCCEED,
    FAIL_BEFORE_WRITE,
    FAIL_AFTER_WRITE,
}

/**
 * Models Android's SharedPreferencesImpl failure and async-apply semantics:
 * - commit() mutates the in-memory map synchronously, then succeeds, fails before writing to
 *   [disks], or writes to [disks] and still returns false.
 * - apply() mutates the in-memory map synchronously and queues the disk write until [flushApplies]
 *   runs (or a later commit() writes the full in-memory map).
 * Construct a second [RealisticPrefsContext] via [restart] to simulate process death without
 * flushing queued apply() writes, reloading strictly from [disks].
 */
internal class RealisticPrefsContext(
    base: Context,
    private val mode: () -> CommitMode,
    val disks: MutableMap<String, MutableMap<String, Any?>> = linkedMapOf(),
) : ContextWrapper(base) {
    constructor(
        base: Context,
        allowCommit: AtomicBoolean,
        disks: MutableMap<String, MutableMap<String, Any?>> = linkedMapOf(),
    ) : this(base, { if (allowCommit.get()) CommitMode.SUCCEED else CommitMode.FAIL_BEFORE_WRITE }, disks)

    constructor(
        base: Context,
        commitMode: AtomicReference<CommitMode>,
        disks: MutableMap<String, MutableMap<String, Any?>> = linkedMapOf(),
    ) : this(base, { commitMode.get() }, disks)

    private val open = linkedMapOf<String, RealisticSharedPreferences>()

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        val key = name ?: ""
        return synchronized(open) {
            open.getOrPut(key) {
                RealisticSharedPreferences(disks.getOrPut(key) { linkedMapOf() }, this.mode)
            }
        }
    }

    /** Drains queued async apply() writes across all open preference files. */
    fun flushApplies() {
        val snapshot = synchronized(open) { open.values.toList() }
        snapshot.forEach { it.flushApplies() }
    }

    fun restart(allowCommit: AtomicBoolean): RealisticPrefsContext =
        RealisticPrefsContext(baseContext, allowCommit, disks)

    fun restart(commitMode: AtomicReference<CommitMode>): RealisticPrefsContext =
        RealisticPrefsContext(baseContext, commitMode, disks)

    fun restart(): RealisticPrefsContext =
        RealisticPrefsContext(baseContext, mode, disks)
}

private class RealisticSharedPreferences(
    private val disk: MutableMap<String, Any?>,
    private val mode: () -> CommitMode,
) : SharedPreferences {
    private val lock = Any()
    private val memory: MutableMap<String, Any?> = copyMap(disk)
    private val pendingApplies = ArrayDeque<MutableMap<String, Any?>>()

    fun flushApplies() {
        synchronized(lock) {
            while (pendingApplies.isNotEmpty()) {
                val next = pendingApplies.removeFirst()
                if (mode() != CommitMode.FAIL_BEFORE_WRITE) {
                    writeDiskLocked(next)
                }
            }
        }
    }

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

    private fun writeDiskLocked(source: Map<String, Any?>) {
        disk.clear()
        disk.putAll(copyMap(source))
    }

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
            val changed = applyToMemoryLocked()
            // SharedPreferencesImpl skips writeToFile() and returns true when memory did not change and no apply() is pending.
            if (!changed && pendingApplies.isEmpty()) return true
            when (mode()) {
                CommitMode.SUCCEED -> {
                    pendingApplies.clear()
                    writeDiskLocked(memory)
                    true
                }
                CommitMode.FAIL_BEFORE_WRITE -> false
                CommitMode.FAIL_AFTER_WRITE -> {
                    pendingApplies.clear()
                    writeDiskLocked(memory)
                    false
                }
            }
        }

        override fun apply() {
            synchronized(lock) {
                if (applyToMemoryLocked()) {
                    pendingApplies.addLast(copyMap(memory))
                }
            }
        }

        private fun applyToMemoryLocked(): Boolean {
            var changed = false
            if (clearAll && memory.isNotEmpty()) {
                memory.clear()
                changed = true
            }
            for ((k, v) in staged) {
                if (v == null) {
                    if (k in memory) {
                        memory.remove(k)
                        changed = true
                    }
                } else {
                    val next = if (v is Set<*>) v.toCollection(linkedSetOf()) else v
                    if (k !in memory || memory[k] != next) {
                        memory[k] = next
                        changed = true
                    }
                }
            }
            return changed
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
