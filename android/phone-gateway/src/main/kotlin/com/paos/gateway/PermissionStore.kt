package com.paos.gateway

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Authoritative permission store owned by Phone Gateway.
 * Default-DENY for all apps and permissions until explicitly granted by the user.
 * Keys MUST be [TrustedAppIdentity.grantScopeKey] (never bare self-declared appId).
 */
interface PermissionStore {
    /** An unreadable snapshot must not be mistaken for an empty install during migration. */
    val loadFailed: Boolean get() = false
    val grants: StateFlow<Map<String, Set<String>>>
    /** Monotonic counter incremented on revocation for [identity] (or specific [permission]) to block queued pre-revocation calls. */
    fun revocationEpoch(identity: TrustedAppIdentity, permissions: Collection<String> = emptyList()): Long = 0L
    fun grantedFor(identity: TrustedAppIdentity): Set<String>
    fun isGranted(identity: TrustedAppIdentity, permission: String): Boolean
    fun grant(identity: TrustedAppIdentity, permission: String)
    fun revoke(identity: TrustedAppIdentity, permission: String)
    fun revokeAll(identity: TrustedAppIdentity)
}

class InMemoryPermissionStore : PermissionStore {
    private val _grants = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    private val revocationEpochs = ConcurrentHashMap<String, AtomicLong>()
    override val grants: StateFlow<Map<String, Set<String>>> = _grants.asStateFlow()

    override fun revocationEpoch(identity: TrustedAppIdentity, permissions: Collection<String>): Long {
        val scope = identity.grantScopeKey
        var sum = revocationEpochs[scope]?.get() ?: 0L
        for (p in permissions) sum += revocationEpochs["$scope#$p"]?.get() ?: 0L
        return sum
    }

    override fun grantedFor(identity: TrustedAppIdentity): Set<String> =
        _grants.value[identity.grantScopeKey].orEmpty()

    override fun isGranted(identity: TrustedAppIdentity, permission: String): Boolean =
        permission in grantedFor(identity)

    @Synchronized
    override fun grant(identity: TrustedAppIdentity, permission: String) {
        val key = identity.grantScopeKey
        val current = _grants.value.toMutableMap()
        current[key] = current[key].orEmpty() + permission
        _grants.value = current
    }

    @Synchronized
    override fun revoke(identity: TrustedAppIdentity, permission: String) {
        val key = identity.grantScopeKey
        revocationEpochs.computeIfAbsent("$key#$permission") { AtomicLong(0L) }.incrementAndGet()
        val current = _grants.value.toMutableMap()
        val updated = current[key].orEmpty() - permission
        if (updated.isEmpty()) current.remove(key) else current[key] = updated
        _grants.value = current
    }

    @Synchronized
    override fun revokeAll(identity: TrustedAppIdentity) {
        val key = identity.grantScopeKey
        revocationEpochs.computeIfAbsent(key) { AtomicLong(0L) }.incrementAndGet()
        val current = _grants.value.toMutableMap()
        current.remove(key)
        _grants.value = current
    }
}

class SharedPrefsPermissionStore internal constructor(openPrefs: () -> SharedPreferences) : PermissionStore {
    constructor(context: Context) : this({
        val appContext = context.applicationContext
        // Purge unbound v0.1.0 grants; never migrate them to identity-scoped permissions.
        purgeLegacyPrefs(appContext, LEGACY_PREFS_NAME)
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    })

    private val prefs: SharedPreferences?
    override val loadFailed: Boolean get() = prefs == null
    private val _grants: MutableStateFlow<Map<String, Set<String>>>
    private val revocationEpochs = ConcurrentHashMap<String, AtomicLong>()

    init {
        val loaded = try {
            val opened = openPrefs()
            opened to loadAll(opened)
        } catch (_: Exception) {
            null
        }
        prefs = loaded?.first
        _grants = MutableStateFlow(loaded?.second.orEmpty())
    }

    override val grants: StateFlow<Map<String, Set<String>>> = _grants.asStateFlow()

    override fun revocationEpoch(identity: TrustedAppIdentity, permissions: Collection<String>): Long {
        val scope = identity.grantScopeKey
        var sum = revocationEpochs[scope]?.get() ?: 0L
        for (p in permissions) sum += revocationEpochs["$scope#$p"]?.get() ?: 0L
        return sum
    }

    override fun grantedFor(identity: TrustedAppIdentity): Set<String> =
        _grants.value[identity.grantScopeKey].orEmpty()

    override fun isGranted(identity: TrustedAppIdentity, permission: String): Boolean =
        permission in grantedFor(identity)

    override fun grant(identity: TrustedAppIdentity, permission: String) =
        update(identity, revokedPermission = null, revokedAll = false) { it + permission }

    override fun revoke(identity: TrustedAppIdentity, permission: String) =
        update(identity, revokedPermission = permission, revokedAll = false) { it - permission }

    override fun revokeAll(identity: TrustedAppIdentity) =
        update(identity, revokedPermission = null, revokedAll = true) { emptySet() }

    @Synchronized
    private fun update(
        identity: TrustedAppIdentity,
        revokedPermission: String?,
        revokedAll: Boolean,
        transform: (Set<String>) -> Set<String>
    ) {
        val storage = checkNotNull(prefs) { "Cannot mutate unreadable permission store" }
        val scopeKey = identity.grantScopeKey
        val current = _grants.value
        val previous = current[scopeKey].orEmpty()
        val next = transform(previous)
        validateGrant(scopeKey, next)
        fun persist(permissions: Set<String>) {
            val editor = storage.edit()
            if (permissions.isEmpty()) editor.remove(prefKey(scopeKey))
            else editor.putStringSet(prefKey(scopeKey), permissions)
            check(editor.commit()) { "Failed to persist permission change" }
        }

        try {
            persist(next)
        } catch (failure: Exception) {
            // Android can mutate its in-process map before commit() fails. Restore the key so a
            // later unrelated successful commit cannot flush the failed grant to disk.
            runCatching { persist(previous) }.exceptionOrNull()?.let { failure.addSuppressed(it) }
            throw failure
        }
        if (revokedAll) {
            revocationEpochs.computeIfAbsent(scopeKey) { AtomicLong(0L) }.incrementAndGet()
        } else if (revokedPermission != null) {
            revocationEpochs.computeIfAbsent("$scopeKey#$revokedPermission") { AtomicLong(0L) }.incrementAndGet()
        }
        _grants.value = if (next.isEmpty()) current - scopeKey else current + (scopeKey to next)
    }

    private fun loadAll(prefs: SharedPreferences): Map<String, Set<String>> {
        val result = mutableMapOf<String, Set<String>>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith(PREFIX)) continue
            val scopeKey = key.removePrefix(PREFIX)
            check(value is Set<*>)
            val perms = value.mapTo(mutableSetOf()) { it as String }
            validateGrant(scopeKey, perms)
            if (perms.isNotEmpty()) result[scopeKey] = perms
        }
        return result
    }

    private fun validateGrant(scopeKey: String, permissions: Set<String>) {
        val parts = scopeKey.split('|')
        require(parts.size == 4 && parts.none { it.isBlank() })
        require(permissions.all { it.isNotBlank() && '|' !in it })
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

    @Synchronized
    override fun record(entry: CallHistoryEntry) {
        _history.value = (listOf(entry) + _history.value).take(maxEntries)
    }

    @Synchronized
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

    @Synchronized
    override fun record(entry: CallHistoryEntry) {
        val updated = (listOf(entry) + _history.value).take(maxEntries)
        _history.value = updated
        prefs.edit().putString(KEY_ENTRIES, json.encodeToString(updated)).apply()
    }

    @Synchronized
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
