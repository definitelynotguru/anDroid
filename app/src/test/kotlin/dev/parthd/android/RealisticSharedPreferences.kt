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

private class DiskFile(
    var exists: Boolean = false,
    val entries: MutableMap<String, Any?> = linkedMapOf(),
)

/**
 * Models AOSP SharedPreferencesImpl generation, failure, and async-apply semantics:
 * - commitToMemory() mutates memory synchronously and increments memoryStateGeneration only when
 *   values changed.
 * - writeToFile() writes whenever the file does not yet exist or diskStateGeneration <
 *   memoryStateGeneration (so an unchanged retry after a failed disk write still writes).
 * - apply() mutates memory synchronously and queues the write until [flushApplies] runs (or a
 *   later commit() drains the queue).
 * Construct a second [RealisticPrefsContext] via [restart] to simulate process death without
 * flushing queued apply() writes, reloading strictly from persisted disk files.
 */
internal class RealisticPrefsContext private constructor(
    base: Context,
    private val mode: () -> CommitMode,
    private val disks: MutableMap<String, DiskFile>,
) : ContextWrapper(base) {
    constructor(
        base: Context,
        allowCommit: AtomicBoolean,
    ) : this(base, { if (allowCommit.get()) CommitMode.SUCCEED else CommitMode.FAIL_BEFORE_WRITE }, linkedMapOf())

    constructor(
        base: Context,
        commitMode: AtomicReference<CommitMode>,
    ) : this(base, { commitMode.get() }, linkedMapOf())

    private val open = linkedMapOf<String, RealisticSharedPreferences>()

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        val key = name ?: ""
        return synchronized(open) {
            open.getOrPut(key) {
                RealisticSharedPreferences(disks.getOrPut(key) { DiskFile() }, this.mode)
            }
        }
    }

    /** Drains queued async apply() writes across all open preference files. */
    fun flushApplies() {
        val snapshot = synchronized(open) { open.values.toList() }
        snapshot.forEach { it.flushApplies() }
    }

    fun restart(allowCommit: AtomicBoolean): RealisticPrefsContext =
        RealisticPrefsContext(baseContext, { if (allowCommit.get()) CommitMode.SUCCEED else CommitMode.FAIL_BEFORE_WRITE }, disks)

    fun restart(commitMode: AtomicReference<CommitMode>): RealisticPrefsContext =
        RealisticPrefsContext(baseContext, { commitMode.get() }, disks)

    fun restart(): RealisticPrefsContext =
        RealisticPrefsContext(baseContext, mode, disks)
}

private class RealisticSharedPreferences(
    private val disk: DiskFile,
    private val mode: () -> CommitMode,
) : SharedPreferences {
    private data class QueuedWrite(
        val generation: Long,
        val snapshot: MutableMap<String, Any?>,
    )

    private val lock = Any()
    private val memory: MutableMap<String, Any?> = copyMap(disk.entries)
    private var memoryStateGeneration = 0L
    private var diskStateGeneration = 0L
    private val pendingApplies = ArrayDeque<QueuedWrite>()

    fun flushApplies() {
        synchronized(lock) {
            while (pendingApplies.isNotEmpty()) {
                writeToDiskLocked(pendingApplies.removeFirst(), isFromSyncCommit = false)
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

    private fun writeToDiskLocked(write: QueuedWrite, isFromSyncCommit: Boolean): Boolean {
        if (disk.exists) {
            val needsWrite = if (diskStateGeneration < write.generation) {
                isFromSyncCommit || memoryStateGeneration == write.generation
            } else {
                false
            }
            if (!needsWrite) return true
        }
        val commitMode = mode()
        if (commitMode == CommitMode.FAIL_BEFORE_WRITE) return false
        disk.entries.clear()
        disk.entries.putAll(copyMap(write.snapshot))
        disk.exists = true
        diskStateGeneration = write.generation
        return commitMode == CommitMode.SUCCEED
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
            val write = commitToMemoryLocked()
            pendingApplies.clear()
            writeToDiskLocked(write, isFromSyncCommit = true)
        }

        override fun apply() {
            synchronized(lock) {
                pendingApplies.addLast(commitToMemoryLocked())
            }
        }

        private fun commitToMemoryLocked(): QueuedWrite {
            var changed = false
            if (clearAll && memory.isNotEmpty()) {
                memory.clear()
                changed = true
            }
            clearAll = false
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
            staged.clear()
            if (changed) memoryStateGeneration++
            return QueuedWrite(memoryStateGeneration, copyMap(memory))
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
