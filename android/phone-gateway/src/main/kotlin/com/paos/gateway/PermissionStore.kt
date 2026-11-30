package com.paos.gateway

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Authoritative permission store owned by Phone Gateway.
 * Default-DENY for all apps and permissions until explicitly granted by the user.
 */
interface PermissionStore {
    val grants: StateFlow<Map<String, Set<String>>>
    fun grantedFor(appId: String): Set<String>
    fun isGranted(appId: String, permission: String): Boolean
    fun grant(appId: String, permission: String)
    fun revoke(appId: String, permission: String)
    fun revokeAll(appId: String)
}

class InMemoryPermissionStore : PermissionStore {
    private val _grants = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    override val grants: StateFlow<Map<String, Set<String>>> = _grants.asStateFlow()

    override fun grantedFor(appId: String): Set<String> = _grants.value[appId].orEmpty()

    override fun isGranted(appId: String, permission: String): Boolean =
        permission in grantedFor(appId)

    override fun grant(appId: String, permission: String) {
        val current = _grants.value.toMutableMap()
        current[appId] = (current[appId].orEmpty() + permission)
        _grants.value = current
    }

    override fun revoke(appId: String, permission: String) {
        val current = _grants.value.toMutableMap()
        val updated = current[appId].orEmpty() - permission
        if (updated.isEmpty()) current.remove(appId) else current[appId] = updated
        _grants.value = current
    }

    override fun revokeAll(appId: String) {
        val current = _grants.value.toMutableMap()
        current.remove(appId)
        _grants.value = current
    }
}

class SharedPrefsPermissionStore(context: Context) : PermissionStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _grants = MutableStateFlow(loadAll())
    override val grants: StateFlow<Map<String, Set<String>>> = _grants.asStateFlow()

    override fun grantedFor(appId: String): Set<String> = _grants.value[appId].orEmpty()

    override fun isGranted(appId: String, permission: String): Boolean =
        permission in grantedFor(appId)

    override fun grant(appId: String, permission: String) {
        val updated = _grants.value.toMutableMap()
        val set = updated[appId].orEmpty() + permission
        updated[appId] = set
        prefs.edit().putStringSet(keyFor(appId), set).apply()
        _grants.value = updated
    }

    override fun revoke(appId: String, permission: String) {
        val updated = _grants.value.toMutableMap()
        val set = updated[appId].orEmpty() - permission
        if (set.isEmpty()) {
            updated.remove(appId)
            prefs.edit().remove(keyFor(appId)).apply()
        } else {
            updated[appId] = set
            prefs.edit().putStringSet(keyFor(appId), set).apply()
        }
        _grants.value = updated
    }

    override fun revokeAll(appId: String) {
        val updated = _grants.value.toMutableMap()
        updated.remove(appId)
        prefs.edit().remove(keyFor(appId)).apply()
        _grants.value = updated
    }

    private fun loadAll(): Map<String, Set<String>> {
        val result = mutableMapOf<String, Set<String>>()
        for ((key, value) in prefs.all) {
            if (key.startsWith(PREFIX) && value is Set<*>) {
                val appId = key.removePrefix(PREFIX)
                val perms = value.filterIsInstance<String>().toSet()
                if (perms.isNotEmpty()) {
                    result[appId] = perms
                }
            }
        }
        return result
    }

    private fun keyFor(appId: String): String = "$PREFIX$appId"

    companion object {
        private const val PREFS_NAME = "paos_gateway_permissions"
        private const val PREFIX = "grants:"
    }
}

interface CallHistoryStore {
    val history: StateFlow<List<CallHistoryEntry>>
    fun record(entry: CallHistoryEntry)
    fun clear()
}

class InMemoryCallHistoryStore(private val maxEntries: Int = 100) : CallHistoryStore {
    private val _history = MutableStateFlow<List<CallHistoryEntry>>(emptyList())
    override val history: StateFlow<List<CallHistoryEntry>> = _history.asStateFlow()

    override fun record(entry: CallHistoryEntry) {
        _history.value = (listOf(entry) + _history.value).take(maxEntries)
    }

    override fun clear() {
        _history.value = emptyList()
    }
}

class SharedPrefsCallHistoryStore(
    context: Context,
    private val maxEntries: Int = 100
) : CallHistoryStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val _history = MutableStateFlow(load())
    override val history: StateFlow<List<CallHistoryEntry>> = _history.asStateFlow()

    override fun record(entry: CallHistoryEntry) {
        val updated = (listOf(entry) + _history.value).take(maxEntries)
        _history.value = updated
        prefs.edit().putString(KEY_ENTRIES, json.encodeToString(updated)).apply()
    }

    override fun clear() {
        _history.value = emptyList()
        prefs.edit().remove(KEY_ENTRIES).apply()
    }

    private fun load(): List<CallHistoryEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<CallHistoryEntry>>(raw) }.getOrDefault(emptyList())
    }

    companion object {
        private const val PREFS_NAME = "paos_gateway_history"
        private const val KEY_ENTRIES = "entries"
    }
}
