package com.paos.phoneagent.security

import android.content.Context
import android.content.SharedPreferences
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CloudEgressStore
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PermissionStore
import com.paos.gateway.TrustedAppIdentity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Authoritative provenance of a persisted permission or cloud-egress grant.
 */
@Serializable
enum class GrantOrigin {
    /** Explicitly granted by the user. Preserved when Full Autonomous Mode is disabled. */
    USER_GRANTED,

    /** Newly granted by Full Autonomous Mode. Reclaimed when Full Autonomous Mode is disabled. */
    AUTONOMOUS_GRANTED,

    /** Pre-3.8.2 grant whose provenance cannot be verified after upgrading from legacy Full Autonomous. */
    LEGACY_UNVERIFIED
}

@Serializable
data class AutonomousLedgerState(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val initialized: Boolean = false,
    val pendingCleanup: Boolean = false,
    val legacyMigrationNoticePending: Boolean = false,
    val legacyUnverifiedCount: Int = 0,
    /** Key: "$grantScopeKey|$permission" */
    val appPermOrigins: Map<String, GrantOrigin> = emptyMap(),
    /** Key: CloudEgressGrantKey.storageKey ("$appGrantScopeKey|$providerFingerprint|${scope.id}") */
    val cloudEgressOrigins: Map<String, GrantOrigin> = emptyMap(),
    /** Key: "$memoryId|$providerFingerprint" */
    val memoryCloudOrigins: Map<String, GrantOrigin> = emptyMap(),
    /** User-initiated revocation overrides that ALWAYS take precedence over Full Autonomous auto-grants. */
    val revokedAppPerms: Set<String> = emptySet(),
    val revokedCloudEgressKeys: Set<String> = emptySet(),
    val revokedCloudEgressApps: Set<String> = emptySet(),
    val revokedCloudEgressAll: Boolean = false,
    val revokedMemoryCloudKeys: Set<String> = emptySet(),
    val revokedMemoryIds: Set<String> = emptySet()
) {
    val autonomousGrantCount: Int
        get() = appPermOrigins.values.count { it == GrantOrigin.AUTONOMOUS_GRANTED } +
            cloudEgressOrigins.values.count { it == GrantOrigin.AUTONOMOUS_GRANTED } +
            memoryCloudOrigins.values.count { it == GrantOrigin.AUTONOMOUS_GRANTED }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

data class LegacyMigrationReport(
    val migratedLegacyUnverifiedCount: Int,
    val preservedUserGrantCount: Int,
    val commitSucceeded: Boolean
)

data class AutonomousGrantBatchResult(
    val newlyGrantedCount: Int,
    val skippedUserRevokedCount: Int,
    val skippedNonWhitelistedCount: Int,
    val preservedExistingUserCount: Int,
    val persistenceFailed: Boolean,
    val errorMessage: String? = null
)

data class AutonomousCleanupResult(
    val revokedAppPermCount: Int,
    val revokedCloudEgressCount: Int,
    val revokedMemoryGrantCount: Int,
    val completedCleanly: Boolean,
    val errorMessage: String? = null
)

/**
 * Durable, write-ahead provenance ledger for Execution Authority & Full Autonomous Mode (Phase 3.8.2).
 *
 * Security invariants:
 * 1. Only first-party whitelisted local APPs (`paos.notes`, `paos.todo`, `paos.calendar`) may receive
 *    automatic local tool permissions under Full Autonomous Mode; third-party and remote APPs are excluded.
 * 2. Write-ahead persistence: `AUTONOMOUS_GRANTED` provenance MUST be durably committed via synchronous
 *    `SharedPreferences.commit()` BEFORE mutating [PermissionStore]; if commit fails, fail-closed.
 * 3. Pre-existing user grants are preserved as [GrantOrigin.USER_GRANTED] and NEVER misclassified or revoked
 *    when Full Autonomous Mode is disabled.
 * 4. User-initiated revocations (local app permissions, cloud egress, memory cloud grants, or revoke-all)
 *    are recorded as durable revocation overrides that ALWAYS override Full Autonomous auto-grants until
 *    the user explicitly re-grants them.
 * 5. Disabling Full Autonomous Mode sets `pendingCleanup = true` before revoking all `AUTONOMOUS_GRANTED`
 *    entries; if interrupted or if persistence fails, `pendingCleanup` remains true and startup recovery
 *    resumes reclamation automatically.
 * 6. Pre-3.8.2 upgrades where legacy Full Autonomous was persisted mark ambiguous existing grants as
 *    [GrantOrigin.LEGACY_UNVERIFIED] and revoke them fail-closed, surfacing a clear one-time notice.
 */
class AutonomousGrantLedger(
    context: Context?,
    prefsOverride: SharedPreferences? = null
) {
    private val prefs: SharedPreferences? =
        prefsOverride ?: context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<AutonomousLedgerState> = _state.asStateFlow()

    /** Optional deterministic test hook invoked right before each entry is revoked during cleanup. */
    @Volatile
    internal var onBeforeRevokeKeyForTests: ((String) -> Unit)? = null

    private fun loadState(): AutonomousLedgerState {
        val raw = prefs?.getString(KEY_LEDGER_STATE, null) ?: return AutonomousLedgerState()
        return runCatching {
            json.decodeFromString(AutonomousLedgerState.serializer(), raw)
        }.getOrElse {
            // Corrupted ledger -> fail-closed by keeping pendingCleanup=true so startup reconciles safely
            AutonomousLedgerState(initialized = true, pendingCleanup = true)
        }
    }

    private fun persistStateLocked(next: AutonomousLedgerState): Boolean {
        val p = prefs ?: run {
            _state.value = next
            return true
        }
        val encoded = json.encodeToString(AutonomousLedgerState.serializer(), next)
        val ok = runCatching {
            p.edit().putString(KEY_LEDGER_STATE, encoded).commit()
        }.getOrDefault(false)
        if (ok) {
            _state.value = next
        }
        return ok
    }

    /**
     * One-time startup initialization & privacy migration for upgrades from pre-3.8.2 installs.
     * - If upgrading from an install that had legacy Full Autonomous persisted WITHOUT a ledger,
     *   all existing local & cloud egress grants have unverifiable provenance -> record as
     *   [GrantOrigin.LEGACY_UNVERIFIED], revoke them fail-closed, and flag a one-time UI notice.
     * - Otherwise, record any existing grants as [GrantOrigin.USER_GRANTED] with zero disruption.
     */
    fun reconcileLegacyMigrationOnStartup(
        hadLegacyPersistedFullAutonomous: Boolean,
        permissionStore: PermissionStore,
        cloudEgressStore: CloudEgressStore
    ): LegacyMigrationReport = synchronized(lock) {
        val current = _state.value
        if (current.initialized) {
            return LegacyMigrationReport(0, 0, true)
        }

        val existingLocal = permissionStore.grants.value
        val existingEgress = cloudEgressStore.grants.value
        val localKeys = mutableListOf<Pair<String, String>>()
        for ((scopeKey, perms) in existingLocal) {
            for (perm in perms) {
                localKeys.add(scopeKey to perm)
            }
        }
        val totalExisting = localKeys.size + existingEgress.size

        if (hadLegacyPersistedFullAutonomous && totalExisting > 0) {
            val appOrigins = localKeys.associate { (scopeKey, perm) ->
                appPermKey(scopeKey, perm) to GrantOrigin.LEGACY_UNVERIFIED
            }
            val egressOrigins = existingEgress.associateWith { GrantOrigin.LEGACY_UNVERIFIED }
            val next = current.copy(
                initialized = true,
                legacyMigrationNoticePending = true,
                legacyUnverifiedCount = totalExisting,
                appPermOrigins = appOrigins,
                cloudEgressOrigins = egressOrigins
            )
            val committed = persistStateLocked(next)
            // Fail-closed: revoke unverifiable pre-3.8.2 grants even if ledger commit failed
            for ((scopeKey, perm) in localKeys) {
                parseIdentity(scopeKey)?.let { id ->
                    runCatching { permissionStore.revoke(id, perm) }
                }
            }
            if (existingEgress.isNotEmpty()) {
                runCatching { cloudEgressStore.revokeAll() }
            }
            return LegacyMigrationReport(
                migratedLegacyUnverifiedCount = totalExisting,
                preservedUserGrantCount = 0,
                commitSucceeded = committed
            )
        }

        // Normal install or upgrade from Standard/Auto-Write: preserve existing grants as USER_GRANTED
        val appOrigins = localKeys.associate { (scopeKey, perm) ->
            appPermKey(scopeKey, perm) to GrantOrigin.USER_GRANTED
        }
        val egressOrigins = existingEgress.associateWith { GrantOrigin.USER_GRANTED }
        val next = current.copy(
            initialized = true,
            appPermOrigins = appOrigins,
            cloudEgressOrigins = egressOrigins
        )
        val committed = persistStateLocked(next)
        LegacyMigrationReport(
            migratedLegacyUnverifiedCount = 0,
            preservedUserGrantCount = totalExisting,
            commitSucceeded = committed
        )
    }

    fun dismissLegacyMigrationNotice(): Boolean = synchronized(lock) {
        val cur = _state.value
        if (!cur.legacyMigrationNoticePending) return true
        persistStateLocked(cur.copy(legacyMigrationNoticePending = false))
    }

    // =========================================================================
    // User-Initiated Grant & Revocation Override Tracking
    // =========================================================================

    fun recordUserAppPermGranted(scopeKey: String, permission: String): Boolean = synchronized(lock) {
        val key = appPermKey(scopeKey, permission)
        val cur = _state.value
        val next = cur.copy(
            initialized = true,
            appPermOrigins = cur.appPermOrigins + (key to GrantOrigin.USER_GRANTED),
            revokedAppPerms = cur.revokedAppPerms - key
        )
        persistStateLocked(next)
    }

    fun recordUserAppPermRevoked(scopeKey: String, permission: String): Boolean = synchronized(lock) {
        val key = appPermKey(scopeKey, permission)
        val cur = _state.value
        val next = cur.copy(
            initialized = true,
            appPermOrigins = cur.appPermOrigins - key,
            revokedAppPerms = cur.revokedAppPerms + key
        )
        persistStateLocked(next)
    }

    fun recordUserAppAllPermsRevoked(scopeKey: String, permissions: Set<String>): Boolean = synchronized(lock) {
        val cur = _state.value
        val prefix = "$scopeKey|"
        val existingForScope = cur.appPermOrigins.keys.filter { it.startsWith(prefix) }
        val keysToRevoke = permissions.map { appPermKey(scopeKey, it) }.toSet() + existingForScope
        val next = cur.copy(
            initialized = true,
            appPermOrigins = cur.appPermOrigins - keysToRevoke,
            revokedAppPerms = cur.revokedAppPerms + keysToRevoke
        )
        persistStateLocked(next)
    }

    fun recordUserCloudEgressGranted(
        appGrantScopeKey: String,
        providerFingerprint: String,
        scope: CloudEgressDataScope
    ): Boolean = synchronized(lock) {
        if (scope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY) return false
        val storageKey = CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
        val cur = _state.value
        val next = cur.copy(
            initialized = true,
            cloudEgressOrigins = cur.cloudEgressOrigins + (storageKey to GrantOrigin.USER_GRANTED),
            revokedCloudEgressKeys = cur.revokedCloudEgressKeys - storageKey,
            revokedCloudEgressApps = cur.revokedCloudEgressApps - appGrantScopeKey
        )
        persistStateLocked(next)
    }

    fun recordUserCloudEgressRevoked(
        appGrantScopeKey: String,
        providerFingerprint: String,
        scope: CloudEgressDataScope
    ): Boolean = synchronized(lock) {
        val storageKey = CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
        val cur = _state.value
        val next = cur.copy(
            initialized = true,
            cloudEgressOrigins = cur.cloudEgressOrigins - storageKey,
            revokedCloudEgressKeys = cur.revokedCloudEgressKeys + storageKey
        )
        persistStateLocked(next)
    }

    fun recordUserCloudEgressRevokedAllForApp(appGrantScopeKey: String): Boolean = synchronized(lock) {
        val cur = _state.value
        val prefix = "$appGrantScopeKey|"
        val next = cur.copy(
            initialized = true,
            cloudEgressOrigins = cur.cloudEgressOrigins.filterKeys { !it.startsWith(prefix) },
            revokedCloudEgressApps = cur.revokedCloudEgressApps + appGrantScopeKey
        )
        persistStateLocked(next)
    }

    fun recordUserCloudEgressRevokedAll(): Boolean = synchronized(lock) {
        val cur = _state.value
        val next = cur.copy(
            initialized = true,
            cloudEgressOrigins = emptyMap(),
            revokedCloudEgressAll = true
        )
        persistStateLocked(next)
    }

    fun recordUserMemoryCloudGranted(memoryId: String, providerFingerprint: String): Boolean = synchronized(lock) {
        val key = memoryCloudKey(memoryId, providerFingerprint)
        val cur = _state.value
        val next = cur.copy(
            initialized = true,
            memoryCloudOrigins = cur.memoryCloudOrigins + (key to GrantOrigin.USER_GRANTED),
            revokedMemoryCloudKeys = cur.revokedMemoryCloudKeys - key,
            revokedMemoryIds = cur.revokedMemoryIds - memoryId
        )
        persistStateLocked(next)
    }

    fun recordUserMemoryCloudRevoked(memoryId: String, providerFingerprint: String? = null): Boolean = synchronized(lock) {
        val cur = _state.value
        val next = if (providerFingerprint != null) {
            val key = memoryCloudKey(memoryId, providerFingerprint)
            cur.copy(
                initialized = true,
                memoryCloudOrigins = cur.memoryCloudOrigins - key,
                revokedMemoryCloudKeys = cur.revokedMemoryCloudKeys + key
            )
        } else {
            val prefix = "$memoryId|"
            cur.copy(
                initialized = true,
                memoryCloudOrigins = cur.memoryCloudOrigins.filterKeys { !it.startsWith(prefix) },
                revokedMemoryIds = cur.revokedMemoryIds + memoryId
            )
        }
        persistStateLocked(next)
    }

    // =========================================================================
    // Precedence Checks (User Revocation ALWAYS Overrides Full Autonomous)
    // =========================================================================

    fun isAppPermRevokedByUser(scopeKey: String, permission: String): Boolean = synchronized(lock) {
        appPermKey(scopeKey, permission) in _state.value.revokedAppPerms
    }

    fun isCloudEgressRevokedByUser(
        appGrantScopeKey: String,
        providerFingerprint: String,
        scope: CloudEgressDataScope
    ): Boolean = synchronized(lock) {
        val cur = _state.value
        val storageKey = CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
        if (storageKey in cur.revokedCloudEgressKeys) return true
        if (appGrantScopeKey in cur.revokedCloudEgressApps) return true
        if (cur.revokedCloudEgressAll && cur.cloudEgressOrigins[storageKey] != GrantOrigin.USER_GRANTED) return true
        false
    }

    fun isMemoryCloudRevokedByUser(memoryId: String, providerFingerprint: String): Boolean = synchronized(lock) {
        val cur = _state.value
        if (memoryId in cur.revokedMemoryIds) return true
        memoryCloudKey(memoryId, providerFingerprint) in cur.revokedMemoryCloudKeys
    }

    fun originOfAppPerm(scopeKey: String, permission: String): GrantOrigin? = synchronized(lock) {
        _state.value.appPermOrigins[appPermKey(scopeKey, permission)]
    }

    fun originOfCloudEgress(storageKey: String): GrantOrigin? = synchronized(lock) {
        _state.value.cloudEgressOrigins[storageKey]
    }

    fun hasPendingCleanup(): Boolean = synchronized(lock) {
        val cur = _state.value
        cur.pendingCleanup || cur.autonomousGrantCount > 0
    }

    // =========================================================================
    // Write-Ahead First-Party Autonomous Granting (Section 2.2)
    // =========================================================================

    /**
     * Grants ONLY eligible local tool permissions for first-party whitelisted APPs
     * (`paos.notes`, `paos.todo`, `paos.calendar`).
     *
     * - NEVER grants third-party or remote APPs.
     * - NEVER creates permanent [CloudEgressStore] or memory cloud grants.
     * - NEVER re-grants permissions actively revoked by the user.
     * - NEVER overwrites existing [GrantOrigin.USER_GRANTED] permissions.
     * - Persists [GrantOrigin.AUTONOMOUS_GRANTED] via synchronous `commit()` BEFORE granting in
     *   [permissionStore] (write-ahead durability; fails closed on commit failure).
     */
    fun grantEligibleFirstPartyAppPermissions(
        apps: List<DiscoveredApp>,
        permissionStore: PermissionStore
    ): AutonomousGrantBatchResult = synchronized(lock) {
        var newlyGranted = 0
        var skippedRevoked = 0
        var skippedNonWhitelisted = 0
        var preservedUser = 0

        for (app in apps) {
            if (!isFirstPartyWhitelisted(app.appId, app.identity.deviceId)) {
                skippedNonWhitelisted++
                continue
            }
            val scopeKey = app.identity.grantScopeKey
            for (perm in app.allRequiredPermissions) {
                val key = appPermKey(scopeKey, perm)
                val cur = _state.value
                if (key in cur.revokedAppPerms) {
                    skippedRevoked++
                    continue
                }
                if (permissionStore.isGranted(app.identity, perm)) {
                    // Existing grant -> ensure it is preserved as USER_GRANTED if untracked
                    if (key !in cur.appPermOrigins) {
                        persistStateLocked(
                            cur.copy(
                                initialized = true,
                                appPermOrigins = cur.appPermOrigins + (key to GrantOrigin.USER_GRANTED)
                            )
                        )
                    }
                    if (_state.value.appPermOrigins[key] == GrantOrigin.USER_GRANTED) {
                        preservedUser++
                    }
                    continue
                }

                // Write-ahead durability: commit AUTONOMOUS_GRANTED BEFORE mutating PermissionStore!
                val next = cur.copy(
                    initialized = true,
                    appPermOrigins = cur.appPermOrigins + (key to GrantOrigin.AUTONOMOUS_GRANTED)
                )
                if (!persistStateLocked(next)) {
                    return AutonomousGrantBatchResult(
                        newlyGrantedCount = newlyGranted,
                        skippedUserRevokedCount = skippedRevoked,
                        skippedNonWhitelistedCount = skippedNonWhitelisted,
                        preservedExistingUserCount = preservedUser,
                        persistenceFailed = true,
                        errorMessage = "Failed to persist autonomous grant ledger before granting $perm for ${app.appId}."
                    )
                }
                permissionStore.grant(app.identity, perm)
                newlyGranted++
            }
        }

        AutonomousGrantBatchResult(
            newlyGrantedCount = newlyGranted,
            skippedUserRevokedCount = skippedRevoked,
            skippedNonWhitelistedCount = skippedNonWhitelisted,
            preservedExistingUserCount = preservedUser,
            persistenceFailed = false
        )
    }

    /**
     * Marks cleanup as pending durably BEFORE reclaiming grants (for crash-recovery safety).
     */
    fun markCleanupPending(): Boolean = synchronized(lock) {
        val cur = _state.value
        if (cur.pendingCleanup) return true
        persistStateLocked(cur.copy(initialized = true, pendingCleanup = true))
    }

    /**
     * Reclaims ALL [GrantOrigin.AUTONOMOUS_GRANTED] permissions across [permissionStore],
     * [cloudEgressStore], and optional [memoryRevoker], while strictly preserving every
     * [GrantOrigin.USER_GRANTED] permission.
     *
     * Crash/exception safe:
     * - Persists `pendingCleanup = true` BEFORE revoking.
     * - If any exception occurs or final commit fails, leaves `pendingCleanup = true` and retains
     *   all un-reclaimed `AUTONOMOUS_GRANTED` entries so next startup automatically retries cleanup.
     */
    suspend fun revokeAllAutonomousGrants(
        permissionStore: PermissionStore,
        cloudEgressStore: CloudEgressStore,
        memoryRevoker: (suspend (memoryId: String, providerFingerprint: String) -> Unit)? = null
    ): AutonomousCleanupResult {
        val snapshot = synchronized(lock) {
            val cur = _state.value
            val hasAuto = cur.autonomousGrantCount > 0
            if (!hasAuto && !cur.pendingCleanup) {
                return AutonomousCleanupResult(0, 0, 0, completedCleanly = true)
            }
            // Mark cleanup pending first (best-effort if already failing storage; still proceed to revoke!)
            val marked = cur.copy(initialized = true, pendingCleanup = true)
            if (!persistStateLocked(marked)) {
                // Keep in-memory state aware that cleanup is pending even if disk commit failed
                _state.value = marked
            }
            marked
        }

        val autoAppKeys = snapshot.appPermOrigins.filterValues { it == GrantOrigin.AUTONOMOUS_GRANTED }.keys.toList()
        val autoEgressKeys = snapshot.cloudEgressOrigins.filterValues { it == GrantOrigin.AUTONOMOUS_GRANTED }.keys.toList()
        val autoMemoryKeys = snapshot.memoryCloudOrigins.filterValues { it == GrantOrigin.AUTONOMOUS_GRANTED }.keys.toList()

        val revokedAppKeys = mutableSetOf<String>()
        val revokedEgressKeys = mutableSetOf<String>()
        val revokedMemoryKeys = mutableSetOf<String>()
        var failureMessage: String? = null

        try {
            for (key in autoAppKeys) {
                onBeforeRevokeKeyForTests?.invoke(key)
                val (scopeKey, perm) = splitAppPermKey(key) ?: continue
                val identity = parseIdentity(scopeKey)
                    ?: throw IllegalStateException("Unparseable grantScopeKey in autonomous ledger: $scopeKey")
                permissionStore.revoke(identity, perm)
                revokedAppKeys.add(key)
            }

            for (storageKey in autoEgressKeys) {
                onBeforeRevokeKeyForTests?.invoke(storageKey)
                val parsed = parseCloudEgressKey(storageKey)
                if (parsed != null) {
                    cloudEgressStore.revoke(parsed.appGrantScopeKey, parsed.providerFingerprint, parsed.dataScope)
                }
                revokedEgressKeys.add(storageKey)
            }

            for (memKey in autoMemoryKeys) {
                onBeforeRevokeKeyForTests?.invoke(memKey)
                val idx = memKey.lastIndexOf('|')
                if (idx > 0 && memoryRevoker != null) {
                    val memoryId = memKey.substring(0, idx)
                    val fp = memKey.substring(idx + 1)
                    memoryRevoker(memoryId, fp)
                }
                revokedMemoryKeys.add(memKey)
            }
        } catch (t: Throwable) {
            failureMessage = t.message ?: t::class.java.simpleName
        }

        val allRevoked = failureMessage == null &&
            revokedAppKeys.size == autoAppKeys.size &&
            revokedEgressKeys.size == autoEgressKeys.size &&
            revokedMemoryKeys.size == autoMemoryKeys.size

        val finalCommitOk = synchronized(lock) {
            val latest = _state.value
            val updated = latest.copy(
                initialized = true,
                appPermOrigins = latest.appPermOrigins - revokedAppKeys,
                cloudEgressOrigins = latest.cloudEgressOrigins - revokedEgressKeys,
                memoryCloudOrigins = latest.memoryCloudOrigins - revokedMemoryKeys,
                pendingCleanup = !allRevoked
            )
            val ok = persistStateLocked(updated)
            if (!ok) {
                // Keep pendingCleanup=true in memory so callers know disk commit did not complete
                _state.value = updated.copy(pendingCleanup = true)
            }
            ok
        }

        val completedCleanly = allRevoked && finalCommitOk
        val err = failureMessage ?: if (!finalCommitOk) {
            "Autonomous grants were revoked in memory, but committing ledger cleanup failed; cleanup will retry on next startup."
        } else {
            null
        }
        return AutonomousCleanupResult(
            revokedAppPermCount = revokedAppKeys.size,
            revokedCloudEgressCount = revokedEgressKeys.size,
            revokedMemoryGrantCount = revokedMemoryKeys.size,
            completedCleanly = completedCleanly,
            errorMessage = err
        )
    }

    companion object {
        const val PREFS_NAME = "paos_autonomous_grant_ledger_v1"
        const val KEY_LEDGER_STATE = "ledger_state_json_v1"

        /** Strict first-party PAOS APP whitelist eligible for Full Autonomous auto-grants. */
        val FIRST_PARTY_WHITELIST_APP_IDS: Set<String> = setOf(
            "paos.notes",
            "paos.todo",
            "paos.calendar"
        )

        fun isFirstPartyWhitelisted(appId: String, deviceId: String): Boolean =
            deviceId == TrustedAppIdentity.LOCAL_DEVICE_ID && appId in FIRST_PARTY_WHITELIST_APP_IDS

        fun appPermKey(scopeKey: String, permission: String): String = "$scopeKey|$permission"

        fun memoryCloudKey(memoryId: String, providerFingerprint: String): String = "$memoryId|$providerFingerprint"

        fun splitAppPermKey(key: String): Pair<String, String>? {
            val idx = key.lastIndexOf('|')
            if (idx <= 0 || idx >= key.length - 1) return null
            return key.substring(0, idx) to key.substring(idx + 1)
        }

        fun parseIdentity(grantScopeKey: String): TrustedAppIdentity? {
            val parts = grantScopeKey.split("|")
            if (parts.size != 4) return null
            return TrustedAppIdentity(
                deviceId = parts[0],
                transportKind = parts[1],
                principalId = parts[2],
                appId = parts[3]
            )
        }

        fun parseCloudEgressKey(storageKey: String): CloudEgressGrantKey? {
            val lastSep = storageKey.lastIndexOf('|')
            if (lastSep <= 0 || lastSep >= storageKey.length - 1) return null
            val scopeId = storageKey.substring(lastSep + 1)
            val dataScope = CloudEgressDataScope.entries.firstOrNull { it.id == scopeId } ?: return null
            val withoutScope = storageKey.substring(0, lastSep)
            val fpSep = withoutScope.lastIndexOf('|')
            if (fpSep <= 0 || fpSep >= withoutScope.length - 1) return null
            val appScope = withoutScope.substring(0, fpSep)
            val fp = withoutScope.substring(fpSep + 1)
            return CloudEgressGrantKey(appScope, fp, dataScope)
        }
    }
}
