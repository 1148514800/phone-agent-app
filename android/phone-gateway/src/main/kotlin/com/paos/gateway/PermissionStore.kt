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
 * Keys MUST be [TrustedAppIdentity.grantScopeKey] (never bare self-declared appId).
 */
interface PermissionStore {
    val grants: StateFlow<Map<String, Set<String>>>
    fun grantedFor(identity: TrustedAppIdentity): Set<String>
    fun isGranted(identity: TrustedAppIdentity, permission: String): Boolean
    fun grant(identity: TrustedAppIdentity, permission: String)
    fun revoke(identity: TrustedAppIdentity, permission: String)
    fun revokeAll(identity: TrustedAppIdentity)
}

class InMemoryPermissionStore : PermissionStore {
    private val _grants = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    override val grants: StateFlow<Map<String, Set<String>>> = _grants.asStateFlow()

    override fun grantedFor(identity: TrustedAppIdentity): Set<String> =
        _grants.value[identity.grantScopeKey].orEmpty()

    override fun isGranted(identity: TrustedAppIdentity, permission: String): Boolean =
        permission in grantedFor(identity)

    override fun grant(identity: TrustedAppIdentity, permission: String) {
        val key = identity.grantScopeKey
        val current = _grants.value.toMutableMap()
        current[key] = current[key].orEmpty() + permission
        _grants.value = current
    }

    override fun revoke(identity: TrustedAppIdentity, permission: String) {
        val key = identity.grantScopeKey
        val current = _grants.value.toMutableMap()
        val updated = current[key].orEmpty() - permission
        if (updated.isEmpty()) current.remove(key) else current[key] = updated
        _grants.value = current
    }

    override fun revokeAll(identity: TrustedAppIdentity) {
        val current = _grants.value.toMutableMap()
        current.remove(identity.grantScopeKey)
        _grants.value = current
    }
}

class SharedPrefsPermissionStore(context: Context) : PermissionStore {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _grants: MutableStateFlow<Map<String, Set<String>>>

    init {
        // Phase 1 (4.4): Purge legacy v0.1.0 unbound appId permission file; NEVER migrate it to v2.
        purgeLegacyPrefs(appContext, LEGACY_PREFS_NAME)
        _grants = MutableStateFlow(loadAll())
    }

    override val grants: StateFlow<Map<String, Set<String>>> = _grants.asStateFlow()

    override fun grantedFor(identity: TrustedAppIdentity): Set<String> =
        _grants.value[identity.grantScopeKey].orEmpty()

    override fun isGranted(identity: TrustedAppIdentity, permission: String): Boolean =
        permission in grantedFor(identity)

    override fun grant(identity: TrustedAppIdentity, permission: String) {
        val scopeKey = identity.grantScopeKey
        val updated = _grants.value.toMutableMap()
        val set = updated[scopeKey].orEmpty() + permission
        updated[scopeKey] = set
        prefs.edit().putStringSet(prefKey(scopeKey), set).commit()
        _grants.value = updated
    }

    override fun revoke(identity: TrustedAppIdentity, permission: String) {
        val scopeKey = identity.grantScopeKey
        val updated = _grants.value.toMutableMap()
        val set = updated[scopeKey].orEmpty() - permission
        if (set.isEmpty()) {
            updated.remove(scopeKey)
            prefs.edit().remove(prefKey(scopeKey)).commit()
        } else {
            updated[scopeKey] = set
            prefs.edit().putStringSet(prefKey(scopeKey), set).commit()
        }
        _grants.value = updated
    }

    override fun revokeAll(identity: TrustedAppIdentity) {
        val scopeKey = identity.grantScopeKey
        val updated = _grants.value.toMutableMap()
        updated.remove(scopeKey)
        prefs.edit().remove(prefKey(scopeKey)).commit()
        _grants.value = updated
    }

    private fun loadAll(): Map<String, Set<String>> {
        val result = mutableMapOf<String, Set<String>>()
        for ((key, value) in prefs.all) {
            if (key.startsWith(PREFIX) && value is Set<*>) {
                val scopeKey = key.removePrefix(PREFIX)
                val perms = value.filterIsInstance<String>().toSet()
                if (perms.isNotEmpty()) {
                    result[scopeKey] = perms
                }
            }
        }
        return result
    }

    private fun prefKey(scopeKey: String): String = "$PREFIX$scopeKey"

    companion object {
        private const val LEGACY_PREFS_NAME = "paos_gateway_permissions"
        private const val PREFS_NAME = "paos_gateway_permissions_v2"
        private const val PREFIX = "grant_scope:"

        internal fun purgeLegacyPrefs(context: Context, legacyName: String) {
            runCatching {
                context.getSharedPreferences(legacyName, Context.MODE_PRIVATE).edit().clear().commit()
                context.deleteSharedPreferences(legacyName)
            }
        }
    }
}

/**
 * Pins logical (deviceId, appId) ownership to a verified principal (package + cert)
 * so duplicate or newly installed apps claiming an existing appId cannot hijack routing.
 */
interface AppIdentityRegistryStore {
    fun ownerPrincipalOf(deviceId: String, appId: String): String?
    fun pinOwner(deviceId: String, appId: String, principalId: String)
    fun clearOwner(deviceId: String, appId: String)
}

class InMemoryAppIdentityRegistryStore : AppIdentityRegistryStore {
    private val owners = mutableMapOf<String, String>()

    override fun ownerPrincipalOf(deviceId: String, appId: String): String? =
        owners["$deviceId|$appId"]

    override fun pinOwner(deviceId: String, appId: String, principalId: String) {
        owners["$deviceId|$appId"] = principalId
    }

    override fun clearOwner(deviceId: String, appId: String) {
        owners.remove("$deviceId|$appId")
    }
}

class SharedPrefsAppIdentityRegistryStore(context: Context) : AppIdentityRegistryStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun ownerPrincipalOf(deviceId: String, appId: String): String? =
        prefs.getString(key(deviceId, appId), null)

    override fun pinOwner(deviceId: String, appId: String, principalId: String) {
        prefs.edit().putString(key(deviceId, appId), principalId).commit()
    }

    override fun clearOwner(deviceId: String, appId: String) {
        prefs.edit().remove(key(deviceId, appId)).commit()
    }

    private fun key(deviceId: String, appId: String): String = "owner:$deviceId|$appId"

    companion object {
        private const val PREFS_NAME = "paos_gateway_identity_pins_v1"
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
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val _history: MutableStateFlow<List<CallHistoryEntry>>

    init {
        // Phase 1 (4.4): Purge legacy v0.1.0 history file that could contain argument summaries/raw errors.
        SharedPrefsPermissionStore.purgeLegacyPrefs(appContext, LEGACY_PREFS_NAME)
        _history = MutableStateFlow(load())
    }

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
        private const val LEGACY_PREFS_NAME = "paos_gateway_history"
        private const val PREFS_NAME = "paos_gateway_history_v2"
        private const val KEY_ENTRIES = "entries"
    }
}
