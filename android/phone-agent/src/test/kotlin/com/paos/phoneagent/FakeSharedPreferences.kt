package com.paos.phoneagent

import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** In-memory view and durable state intentionally diverge on failed Android commits. */
internal class FakeSharedPreferences : SharedPreferences {
    private val memoryMap = ConcurrentHashMap<String, Any>()
    private val diskMap = ConcurrentHashMap<String, Any>()
    @Volatile var mutateMemoryEvenOnCommitFailure = true
    val failNextCommit = AtomicBoolean(false)
    val failAllCommits = AtomicBoolean(false)

    fun simulateProcessRestart(): FakeSharedPreferences {
        val fresh = FakeSharedPreferences()
        fresh.memoryMap.putAll(diskMap)
        fresh.diskMap.putAll(diskMap)
        return fresh
    }

    fun rawDiskMap(): Map<String, Any> = diskMap.toMap()

    override fun getAll(): MutableMap<String, *> = memoryMap.toMutableMap()
    override fun getString(key: String?, defValue: String?): String? = (memoryMap[key] as? String) ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (memoryMap[key] as? Set<String>)?.toMutableSet() ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = (memoryMap[key] as? Int) ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = (memoryMap[key] as? Long) ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = (memoryMap[key] as? Float) ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = (memoryMap[key] as? Boolean) ?: defValue
    override fun contains(key: String?): Boolean = key != null && memoryMap.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private var clearAll = false

        private fun stage(key: String?, value: Any?) = apply { if (key != null) pending[key] = value }
        override fun putString(key: String?, value: String?) = stage(key, value)
        override fun putStringSet(key: String?, values: MutableSet<String>?) = stage(key, values?.toSet())
        override fun putInt(key: String?, value: Int) = stage(key, value)
        override fun putLong(key: String?, value: Long) = stage(key, value)
        override fun putFloat(key: String?, value: Float) = stage(key, value)
        override fun putBoolean(key: String?, value: Boolean) = stage(key, value)
        override fun remove(key: String?) = stage(key, null)
        override fun clear() = apply { clearAll = true }

        private fun applyTo(target: ConcurrentHashMap<String, Any>) {
            if (clearAll) target.clear()
            for ((k, v) in pending) {
                if (v == null) target.remove(k) else target[k] = v
            }
        }

        override fun commit(): Boolean {
            val failed = failAllCommits.get() || failNextCommit.getAndSet(false)
            if (!failed || mutateMemoryEvenOnCommitFailure) applyTo(memoryMap)
            if (failed) return false
            applyTo(diskMap)
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
