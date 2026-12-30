package com.paos.phoneagent.security

import android.content.Context
import android.content.SharedPreferences
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CloudEgressStore
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PermissionStore
import com.paos.gateway.TrustedAppIdentity
import com.paos.memory.MemoryGrantScope
import com.paos.memory.MemoryPolicy
import com.paos.memory.MemoryRepository
import com.paos.protocol.sha256Utf8
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

@Serializable
enum class GrantOrigin { USER_GRANTED, AUTONOMOUS_GRANTED, LEGACY_UNVERIFIED }

enum class LedgerHealth { READY, MUTATING, CLEANUP_PENDING, MIGRATION_PENDING, PERSISTENCE_UNCERTAIN, RECOVERY_REQUIRED }

@Serializable
enum class MigrationPhase { NOT_STARTED, REVOKING, VERIFYING, COMPLETED, RECOVERY_REQUIRED }

@Serializable
data class AutonomousLedgerState(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val initialized: Boolean = false, // v1 compatibility only; never a readiness check
    val migration: MigrationPhase = MigrationPhase.NOT_STARTED,
    val pendingCleanup: Boolean = false,
    val legacyMigrationNoticePending: Boolean = false,
    val legacyUnverifiedCount: Int = 0,
    val appPermOrigins: Map<String, GrantOrigin> = emptyMap(),
    val cloudEgressOrigins: Map<String, GrantOrigin> = emptyMap(),
    val memoryCloudOrigins: Map<String, GrantOrigin> = emptyMap(),
    val memoryRevisions: Map<String, Int> = emptyMap(),
    val revokedAppPerms: Set<String> = emptySet(),
    val revokedLocalApps: Set<String> = emptySet(),
    val revokedCloudEgressKeys: Set<String> = emptySet(),
    val revokedCloudEgressApps: Set<String> = emptySet(),
    val revokedCloudEgressAll: Boolean = false,
    val revokedMemoryCloudKeys: Set<String> = emptySet(),
    val revokedMemoryIds: Set<String> = emptySet(),
    // Corruption can destroy even tombstones for keys no longer in the underlying stores.
    val explicitOnly: Boolean = false,
    val pendingMemoryGrantIds: Set<String> = emptySet(),
    val mutationPending: Boolean = false
) {
    val autonomousGrantCount: Int get() = listOf(appPermOrigins, cloudEgressOrigins, memoryCloudOrigins)
        .sumOf { map -> map.values.count { it == GrantOrigin.AUTONOMOUS_GRANTED } }

    companion object { const val CURRENT_SCHEMA_VERSION = 2 }
}

data class LegacyMigrationReport(val migratedLegacyUnverifiedCount: Int, val preservedUserGrantCount: Int, val commitSucceeded: Boolean)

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
 * One writer across Room suspensions, grant batches and authority transitions. Readers never wait
 * for disk: non-READY states are a global deny overlay. A failed commit may already have changed
 * SharedPreferences' memory map, so only publish a verified commit, never re-read it as proof.
 */
class AutonomousGrantLedger(
    context: Context?,
    prefsOverride: SharedPreferences? = null,
    guardOverride: SharedPreferences? = null
) {
    private val prefs = prefsOverride ?: runCatching {
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()
    private val guard = guardOverride ?: runCatching {
        context?.applicationContext?.getSharedPreferences(GUARD_NAME, Context.MODE_PRIVATE)
    }.getOrNull()
    private val singleStoreFixture = context == null && prefsOverride != null && guardOverride == null
    private val json = Json { encodeDefaults = true }
    internal val writer = Mutex()
    private val generation = AtomicLong()
    private val queuedRevocations = AtomicInteger()
    val epoch: Long get() = generation.get()
    private val _state = MutableStateFlow(load())
    val state = _state.asStateFlow()
    private val _health = MutableStateFlow(when {
        prefs == null || (guard == null && !singleStoreFixture) -> LedgerHealth.PERSISTENCE_UNCERTAIN
        state.value.migration == MigrationPhase.RECOVERY_REQUIRED -> LedgerHealth.RECOVERY_REQUIRED
        state.value.pendingCleanup -> LedgerHealth.CLEANUP_PENDING
        else -> LedgerHealth.MIGRATION_PENDING
    })
    val health = _health.asStateFlow()
    internal var onBeforeRevokeKeyForTests: ((String) -> Unit)? = null
    internal var migrationCheckpointForTests: ((String) -> Unit)? = null

    private fun digest(value: String) = sha256Utf8(value)

    private fun load(): AutonomousLedgerState = runCatching {
        val raw = prefs?.getString(KEY_LEDGER_STATE, null)
        val seal = guard?.getString(KEY_SEAL, null)
        if (raw == null && seal == null) return AutonomousLedgerState()
        requireNotNull(raw)
        require("schemaVersion" in json.parseToJsonElement(raw).jsonObject)
        val decoded = json.decodeFromString<AutonomousLedgerState>(raw)
        when (decoded.schemaVersion) {
            1 -> require(seal == null) // v1 USER_GRANTED included inferred origins, so reverify all
            AutonomousLedgerState.CURRENT_SCHEMA_VERSION -> {
                require(singleStoreFixture || seal == digest(raw))
                require(!decoded.mutationPending)
            }
            else -> error("Unsupported ledger")
        }
        decoded
    }.getOrElse {
        AutonomousLedgerState(migration = MigrationPhase.RECOVERY_REQUIRED, explicitOnly = true, pendingCleanup = true)
    }

    // Separate preferences file: a torn/missing pair or an interrupted user mutation invalidates
    // the entire provenance snapshot. Nonces prevent Android eliding a retry after a failed commit.
    private fun seal(value: String): Boolean = runCatching {
        guard?.edit()?.putString(KEY_SEAL, value)?.putString(NONCE, UUID.randomUUID().toString())?.commit() ?: singleStoreFixture
    }.getOrDefault(false)

    internal fun persist(next: AutonomousLedgerState): Boolean {
        val ok = runCatching {
            val raw = json.encodeToString(next)
            prefs?.edit()?.putString(KEY_LEDGER_STATE, raw)?.putString(NONCE, UUID.randomUUID().toString())?.commit() == true &&
                (next.mutationPending || seal(digest(raw)))
        }.getOrDefault(false)
        if (ok) _state.value = next else uncertain()
        return ok
    }

    internal fun uncertain() {
        _health.value = LedgerHealth.PERSISTENCE_UNCERTAIN
        generation.incrementAndGet()
        seal("uncertain")
    }

    /** Veto readers immediately, even while waiting behind a slow automatic grant or Room write. */
    internal suspend fun <T> withRevocationBarrier(block: suspend () -> T): T {
        queuedRevocations.incrementAndGet()
        generation.incrementAndGet()
        return try {
            block()
        } finally {
            queuedRevocations.decrementAndGet()
        }
    }

    internal fun beginMutation(): Boolean {
        if (health.value != LedgerHealth.READY) return false
        _health.value = LedgerHealth.MUTATING
        // Still attempt the primary tombstone and physical revoke if the guard is unwritable.
        return seal("mutating")
    }

    internal fun finishMutation(): Boolean {
        if (health.value != LedgerHealth.MUTATING || !persist(state.value.copy(mutationPending = false))) return false
        _health.value = LedgerHealth.READY
        return true
    }

    internal fun startDowngrade() {
        _health.value = LedgerHealth.CLEANUP_PENDING
        generation.incrementAndGet()
    }

    fun isReady() = health.value == LedgerHealth.READY && queuedRevocations.get() == 0
    fun runDenialReason(capturedEpoch: Long): String? =
        if (isReady() && epoch == capturedEpoch) null else "PERMISSION_RECHECK_REQUIRED"

    fun hasPendingCleanup(): Boolean {
        val s = state.value
        // Verified legacy entries remain as deny tombstones, not outstanding physical grants.
        return !isReady() || s.pendingCleanup || s.autonomousGrantCount > 0 ||
            s.migration != MigrationPhase.COMPLETED || s.pendingMemoryGrantIds.isNotEmpty()
    }

    fun originOfAppPerm(scopeKey: String, permission: String) = state.value.appPermOrigins[appPermKey(scopeKey, permission)]
    fun originOfCloudEgress(storageKey: String) = state.value.cloudEgressOrigins[storageKey]

    private fun localDenied(s: AutonomousLedgerState, scope: String, key: String) =
        key in s.revokedAppPerms || s.appPermOrigins[key] == GrantOrigin.LEGACY_UNVERIFIED ||
            ((s.explicitOnly || scope in s.revokedLocalApps) && s.appPermOrigins[key] != GrantOrigin.USER_GRANTED)

    fun isAppPermRevokedByUser(scopeKey: String, permission: String) =
        !isReady() || localDenied(state.value, scopeKey, appPermKey(scopeKey, permission))

    fun allowsLocal(identity: TrustedAppIdentity, permission: String, fullAutonomous: Boolean): Boolean {
        val before = epoch
        val s = state.value
        val key = appPermKey(identity.grantScopeKey, permission)
        if (localDenied(s, identity.grantScopeKey, key)) return false
        return runDenialReason(before) == null && when (s.appPermOrigins[key]) {
            GrantOrigin.USER_GRANTED -> true
            GrantOrigin.AUTONOMOUS_GRANTED -> permission != "expense.write" && fullAutonomous && isFirstPartyIdentity(identity)
            else -> false
        }
    }

    private fun cloudDenied(s: AutonomousLedgerState, scopeKey: String, key: String) =
        key in s.revokedCloudEgressKeys || s.cloudEgressOrigins[key] == GrantOrigin.LEGACY_UNVERIFIED ||
            ((s.explicitOnly || s.revokedCloudEgressAll || scopeKey in s.revokedCloudEgressApps) &&
                s.cloudEgressOrigins[key] != GrantOrigin.USER_GRANTED)

    fun isCloudEgressRevokedByUser(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope) =
        !isReady() || cloudDenied(state.value, appGrantScopeKey, CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey)

    fun allowsPersistentCloud(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope): Boolean {
        val s = state.value
        val key = CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
        return isReady() && providerFingerprint.isNotBlank() && scope != CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY &&
            s.cloudEgressOrigins[key] == GrantOrigin.USER_GRANTED && !cloudDenied(s, appGrantScopeKey, key)
    }

    fun canAutoCloud(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope): Boolean {
        val id = parseIdentity(appGrantScopeKey) ?: return false
        return isFirstPartyIdentity(id) && providerFingerprint.isNotBlank() &&
            scope != CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY &&
            !isCloudEgressRevokedByUser(appGrantScopeKey, providerFingerprint, scope) &&
            originOfCloudEgress(CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey) == null
    }

    private fun memoryDenied(s: AutonomousLedgerState, id: String, key: String) =
        key in s.revokedMemoryCloudKeys || s.memoryCloudOrigins[key] == GrantOrigin.LEGACY_UNVERIFIED ||
            ((s.explicitOnly || id in s.revokedMemoryIds) && s.memoryCloudOrigins[key] != GrantOrigin.USER_GRANTED)

    fun isMemoryCloudRevokedByUser(memoryId: String, providerFingerprint: String) =
        !isReady() || memoryDenied(state.value, memoryId, memoryCloudKey(memoryId, providerFingerprint))

    fun allowsPersistentMemory(memoryId: String, revision: Int, providerFingerprint: String): Boolean {
        val key = memoryCloudKey(memoryId, providerFingerprint)
        val s = state.value
        return isReady() && providerFingerprint.isNotBlank() && s.memoryRevisions[key] == revision &&
            s.memoryCloudOrigins[key] == GrantOrigin.USER_GRANTED && !memoryDenied(s, memoryId, key)
    }

    fun canAutoMemory(memoryId: String, revision: Int, providerFingerprint: String) =
        revision > 0 && providerFingerprint.isNotBlank() && !isMemoryCloudRevokedByUser(memoryId, providerFingerprint) &&
            state.value.memoryCloudOrigins.keys.none { it.startsWith("$memoryId|") }

    internal fun dismissLegacyMigrationNotice(): Boolean = isReady() && persist(state.value.copy(legacyMigrationNoticePending = false))

    // Production calls these only inside PermissionCoordinator's writer transaction. Direct calls
    // in JVM fixtures also publish an epoch change for a simulated out-of-band tombstone.
    private fun record(revoke: Boolean, change: (AutonomousLedgerState) -> AutonomousLedgerState): Boolean {
        val pending = health.value == LedgerHealth.MUTATING
        if (!pending && !isReady()) return false
        if (!pending && revoke) generation.incrementAndGet()
        return persist(change(state.value).copy(mutationPending = pending))
    }

    internal fun recordUserAppPermGranted(scopeKey: String, permission: String) = record(false) { s ->
        val key = appPermKey(scopeKey, permission)
        s.copy(appPermOrigins = s.appPermOrigins + (key to GrantOrigin.USER_GRANTED), revokedAppPerms = s.revokedAppPerms - key)
    }

    internal fun recordUserAppPermRevoked(scopeKey: String, permission: String) = record(true) { s ->
        val key = appPermKey(scopeKey, permission)
        s.copy(appPermOrigins = s.appPermOrigins - key, revokedAppPerms = s.revokedAppPerms + key)
    }

    internal fun recordUserAppAllPermsRevoked(scopeKey: String) = record(true) { s ->
        s.copy(appPermOrigins = s.appPermOrigins.filterKeys { !it.startsWith("$scopeKey|") },
            revokedLocalApps = s.revokedLocalApps + scopeKey)
    }

    internal fun recordUserCloudEgressGranted(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope) =
        scope != CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY && record(false) { s ->
            val key = CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
            s.copy(cloudEgressOrigins = s.cloudEgressOrigins + (key to GrantOrigin.USER_GRANTED),
                revokedCloudEgressKeys = s.revokedCloudEgressKeys - key)
        }

    internal fun recordUserCloudEgressRevoked(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope) = record(true) { s ->
        val key = CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
        s.copy(cloudEgressOrigins = s.cloudEgressOrigins - key, revokedCloudEgressKeys = s.revokedCloudEgressKeys + key)
    }

    internal fun recordUserCloudEgressRevokedAllForApp(appGrantScopeKey: String) = record(true) { s ->
        s.copy(cloudEgressOrigins = s.cloudEgressOrigins.filterKeys { !it.startsWith("$appGrantScopeKey|") },
            revokedCloudEgressApps = s.revokedCloudEgressApps + appGrantScopeKey)
    }

    internal fun recordUserCloudEgressRevokedAll() = record(true) { it.copy(cloudEgressOrigins = emptyMap(), revokedCloudEgressAll = true) }

    internal fun recordUserMemoryCloudGranted(memoryId: String, providerFingerprint: String, revision: Int) = record(false) { s ->
        val key = memoryCloudKey(memoryId, providerFingerprint)
        s.copy(memoryCloudOrigins = s.memoryCloudOrigins + (key to GrantOrigin.USER_GRANTED),
            memoryRevisions = s.memoryRevisions + (key to revision), revokedMemoryCloudKeys = s.revokedMemoryCloudKeys - key)
    }

    internal fun recordUserMemoryCloudRevoked(memoryId: String, providerFingerprint: String? = null) = record(true) { s ->
        if (providerFingerprint != null) {
            val key = memoryCloudKey(memoryId, providerFingerprint)
            s.copy(memoryCloudOrigins = s.memoryCloudOrigins - key, memoryRevisions = s.memoryRevisions - key,
                revokedMemoryCloudKeys = s.revokedMemoryCloudKeys + key)
        } else s.copy(memoryCloudOrigins = s.memoryCloudOrigins.filterKeys { !it.startsWith("$memoryId|") },
            memoryRevisions = s.memoryRevisions.filterKeys { !it.startsWith("$memoryId|") }, revokedMemoryIds = s.revokedMemoryIds + memoryId)
    }

    internal fun grantEligibleFirstPartyAppPermissions(apps: List<DiscoveredApp>, permissionStore: PermissionStore): AutonomousGrantBatchResult {
        var added = 0
        var revoked = 0
        var excluded = 0
        var preserved = 0
        val result = runCatching {
            check(isReady())
            for (app in apps) {
                if (app.status != AppConnectionStatus.CONNECTED || app.identity.appId != app.appId ||
                    app.packageName != "com.${app.appId}" || !isFirstPartyIdentity(app.identity)) {
                    excluded++
                    continue
                }
                val scope = app.identity.grantScopeKey
                for (permission in app.allRequiredPermissions) {
                    if (permission == "expense.write") { excluded++; continue }
                    if (isAppPermRevokedByUser(scope, permission)) { revoked++; continue }
                    val key = appPermKey(scope, permission)
                    val s = state.value
                    if (permissionStore.isGranted(app.identity, permission)) {
                        check(s.appPermOrigins[key] != null) // never infer a USER origin from a raw grant
                        if (s.appPermOrigins[key] == GrantOrigin.USER_GRANTED) preserved++
                        continue
                    }
                    check(s.appPermOrigins[key] == null)
                    check(persist(s.copy(appPermOrigins = s.appPermOrigins + (key to GrantOrigin.AUTONOMOUS_GRANTED))))
                    permissionStore.grant(app.identity, permission)
                    check(permissionStore.isGranted(app.identity, permission))
                    added++
                }
            }
        }
        if (result.isFailure && isReady()) uncertain()
        return AutonomousGrantBatchResult(added, revoked, excluded, preserved, result.isFailure, result.exceptionOrNull()?.message)
    }

    // Migration and mode cleanup share the same physical enumeration and verification path.
    @Suppress("UNUSED_PARAMETER")
    suspend fun reconcileLegacyMigrationOnStartup(
        hadLegacyPersistedFullAutonomous: Boolean,
        permissionStore: PermissionStore,
        cloudEgressStore: CloudEgressStore,
        memoryRepository: MemoryRepository
    ): LegacyMigrationReport = writer.withLock {
        reconcileLocked(permissionStore, cloudEgressStore, memoryRepository).first
    }

    internal suspend fun revokeAllAutonomousGrants(permissionStore: PermissionStore, cloudEgressStore: CloudEgressStore,
        memoryRepository: MemoryRepository): AutonomousCleanupResult = writer.withLock {
        reconcileLocked(permissionStore, cloudEgressStore, memoryRepository).second
    }

    internal suspend fun reconcileLocked(permissions: PermissionStore, cloud: CloudEgressStore, memories: MemoryRepository): Pair<LegacyMigrationReport, AutonomousCleanupResult> {
        val original = state.value
        val recovery = original.migration == MigrationPhase.RECOVERY_REQUIRED || health.value == LedgerHealth.PERSISTENCE_UNCERTAIN
        _health.value = if (recovery) LedgerHealth.RECOVERY_REQUIRED else LedgerHealth.MIGRATION_PENDING
        generation.incrementAndGet()
        var localCount = 0
        var cloudCount = 0
        var memoryCount = 0
        var legacy = 0
        var preserved = 0
        val outcome = runCatching {
            check(!permissions.loadFailed && (cloud as? SharedPrefsCloudEgressStore)?.loadFailed != true)
            val base = if (recovery) AutonomousLedgerState(explicitOnly = true) else original
            val v1 = base.schemaVersion == 1
            // Include tombstones left by interrupted migrations even when their rows are already gone.
            fun reclassify(origins: Map<String, GrantOrigin>) = origins.mapValues { (_, origin) ->
                if (v1 && origin == GrantOrigin.USER_GRANTED) GrantOrigin.LEGACY_UNVERIFIED else origin
            }.toMutableMap()
            val apps = reclassify(base.appPermOrigins)
            val egress = reclassify(base.cloudEgressOrigins)
            val memory = reclassify(base.memoryCloudOrigins)
            fun localKeys() = permissions.grants.value.flatMap { (scope, perms) -> perms.map { appPermKey(scope, it) } }.toSet()
            val rawApps = localKeys()
            val rawCloud = cloud.grants.value
            val rawMemory = memories.listAllGrants().filter { it.scope == MemoryGrantScope.FOREGROUND_CLOUD }
            for (key in rawApps) {
                val scope = requireNotNull(splitAppPermKey(key)).first
                if (apps[key] == null || localDenied(base, scope, key)) apps[key] = GrantOrigin.LEGACY_UNVERIFIED
            }
            for (key in rawCloud) {
                val parsed = requireNotNull(parseCloudEgressKey(key))
                if (egress[key] == null || cloudDenied(base, parsed.appGrantScopeKey, key) ||
                    parsed.dataScope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY) egress[key] = GrantOrigin.LEGACY_UNVERIFIED
            }
            for (g in rawMemory) {
                val key = memoryCloudKey(g.memoryId, g.providerFingerprint)
                if (memory[key] != GrantOrigin.USER_GRANTED || memoryDenied(base, g.memoryId, key) || !g.enabled || g.oneTimeOnly ||
                    g.taskId != null || g.taskRevision != null || g.providerFingerprint.isBlank() ||
                    g.grantId != MemoryPolicy.foregroundGrantId(g.memoryId, g.providerFingerprint) ||
                    base.memoryRevisions[key] != g.memoryRevision || memories.getById(g.memoryId)?.revision != g.memoryRevision) {
                    memory[key] = GrantOrigin.LEGACY_UNVERIFIED
                }
            }
            // A disappeared user grant is not permission to auto-grant it again (including after edits).
            val rawMemKeys = rawMemory.map { memoryCloudKey(it.memoryId, it.providerFingerprint) }.toSet()
            fun quarantineMissing(origins: MutableMap<String, GrantOrigin>, keys: Set<String>) {
                for ((key, origin) in origins) if (origin == GrantOrigin.USER_GRANTED && key !in keys) origins[key] = GrantOrigin.LEGACY_UNVERIFIED
            }
            quarantineMissing(apps, rawApps); quarantineMissing(egress, rawCloud); quarantineMissing(memory, rawMemKeys)
            val badApps = rawApps.filter { apps[it] != GrantOrigin.USER_GRANTED }
            val badCloud = rawCloud.filter { egress[it] != GrantOrigin.USER_GRANTED }
            val badMemory = rawMemory.filter { memory[memoryCloudKey(it.memoryId, it.providerFingerprint)] != GrantOrigin.USER_GRANTED }
            legacy = badApps.count { apps[it] == GrantOrigin.LEGACY_UNVERIFIED } + badCloud.count { egress[it] == GrantOrigin.LEGACY_UNVERIFIED } + badMemory.size
            preserved = rawApps.size + rawCloud.size + rawMemory.size - badApps.size - badCloud.size - badMemory.size
            // Package replacement can start and immediately kill a short-lived worker. Never
            // rewrite an already verified snapshot through REVOKING on an ordinary clean boot:
            // a kill between the ledger and seal commits would invalidate unrelated user grants.
            if (!recovery && !v1 && base.migration == MigrationPhase.COMPLETED && !base.pendingCleanup &&
                base.autonomousGrantCount == 0 && base.pendingMemoryGrantIds.isEmpty() &&
                badApps.isEmpty() && badCloud.isEmpty() && badMemory.isEmpty() &&
                apps == base.appPermOrigins && egress == base.cloudEgressOrigins && memory == base.memoryCloudOrigins) {
                // Probe durability with a new nonce only. Neither the JSON nor its digest changes.
                val raw = requireNotNull(prefs?.getString(KEY_LEDGER_STATE, null))
                check(json.decodeFromString<AutonomousLedgerState>(raw) == base)
                check(singleStoreFixture || guard?.getString(KEY_SEAL, null) == digest(raw))
                check(prefs?.edit()?.putString(NONCE, UUID.randomUUID().toString())?.commit() == true)
                check(singleStoreFixture || guard?.edit()?.putString(NONCE, UUID.randomUUID().toString())?.commit() == true)
                _health.value = LedgerHealth.READY
                return@runCatching
            }
            val plan = base.copy(schemaVersion = AutonomousLedgerState.CURRENT_SCHEMA_VERSION, initialized = false,
                migration = MigrationPhase.REVOKING, pendingCleanup = true, appPermOrigins = apps, cloudEgressOrigins = egress,
                memoryCloudOrigins = memory, pendingMemoryGrantIds = badMemory.map { it.grantId }.toSet(),
                legacyMigrationNoticePending = base.legacyMigrationNoticePending || legacy > 0 || recovery,
                legacyUnverifiedCount = maxOf(base.legacyUnverifiedCount, legacy))
            migrationCheckpointForTests?.invoke("before_plan")
            check(persist(plan))
            migrationCheckpointForTests?.invoke("after_plan")
            for (key in badApps) {
                onBeforeRevokeKeyForTests?.invoke(key)
                val (scope, permission) = requireNotNull(splitAppPermKey(key))
                val identity = requireNotNull(parseIdentity(scope))
                permissions.revoke(identity, permission)
                check(!permissions.isGranted(identity, permission))
                localCount++
            }
            for (key in badCloud) {
                onBeforeRevokeKeyForTests?.invoke(key)
                val parsed = requireNotNull(parseCloudEgressKey(key))
                cloud.revoke(parsed.appGrantScopeKey, parsed.providerFingerprint, parsed.dataScope)
                check(!cloud.isAllowed(parsed.appGrantScopeKey, parsed.providerFingerprint, parsed.dataScope))
                cloudCount++
            }
            for (id in plan.pendingMemoryGrantIds) {
                onBeforeRevokeKeyForTests?.invoke(id)
                memories.revokeGrantById(id)
                memoryCount++
            }
            migrationCheckpointForTests?.invoke("after_revoke")
            check(persist(plan.copy(migration = MigrationPhase.VERIFYING)))
            check(localKeys() == rawApps - badApps.toSet())
            check(cloud.grants.value == rawCloud - badCloud.toSet())
            check(memories.listAllGrants().filter { it.scope == MemoryGrantScope.FOREGROUND_CLOUD }.toSet() == rawMemory.toSet() - badMemory.toSet())
            migrationCheckpointForTests?.invoke("before_complete")
            check(persist(plan.copy(initialized = true, migration = MigrationPhase.COMPLETED, pendingCleanup = false,
                pendingMemoryGrantIds = emptySet(), appPermOrigins = apps.filterValues { it != GrantOrigin.AUTONOMOUS_GRANTED },
                cloudEgressOrigins = egress.filterValues { it != GrantOrigin.AUTONOMOUS_GRANTED },
                memoryCloudOrigins = memory.filterValues { it != GrantOrigin.AUTONOMOUS_GRANTED })))
            _health.value = LedgerHealth.READY
        }
        if (outcome.isFailure && health.value != LedgerHealth.PERSISTENCE_UNCERTAIN) _health.value = LedgerHealth.RECOVERY_REQUIRED
        return LegacyMigrationReport(legacy, preserved, outcome.isSuccess) to
            AutonomousCleanupResult(localCount, cloudCount, memoryCount, outcome.isSuccess, outcome.exceptionOrNull()?.message)
    }

    companion object {
        const val PREFS_NAME = "paos_autonomous_grant_ledger_v1"
        const val KEY_LEDGER_STATE = "ledger_state_json_v1"
        private const val GUARD_NAME = "paos_permission_recovery_guard"
        private const val KEY_SEAL = "seal"
        private const val NONCE = "commit_id"
        val FIRST_PARTY_WHITELIST_APP_IDS = setOf("paos.notes", "paos.todo", "paos.calendar")
        fun isFirstPartyWhitelisted(appId: String, deviceId: String) =
            deviceId == TrustedAppIdentity.LOCAL_DEVICE_ID && appId in FIRST_PARTY_WHITELIST_APP_IDS
        // PackageIdentityVerifier has already checked the signing certificate before Binder discovery.
        // Never extend authority to a different verified package claiming the same AAP appId.
        fun isFirstPartyIdentity(id: TrustedAppIdentity): Boolean =
            isFirstPartyWhitelisted(id.appId, id.deviceId) && id.transportKind == TrustedAppIdentity.TRANSPORT_ANDROID_BINDER &&
                id.principalId.startsWith("pkg=com.${id.appId};cert=") && id.principalId.substringAfter(";cert=").isNotBlank()
        fun appPermKey(scopeKey: String, permission: String) = "$scopeKey|$permission"
        fun memoryCloudKey(memoryId: String, providerFingerprint: String) = "$memoryId|$providerFingerprint"
        fun splitAppPermKey(key: String): Pair<String, String>? {
            val idx = key.lastIndexOf('|')
            return if (idx <= 0 || idx >= key.lastIndex) null else key.substring(0, idx) to key.substring(idx + 1)
        }
        fun parseIdentity(grantScopeKey: String): TrustedAppIdentity? {
            val parts = grantScopeKey.split('|')
            if (parts.size != 4 || parts.any { it.isBlank() }) return null
            return TrustedAppIdentity(deviceId = parts[0], transportKind = parts[1], principalId = parts[2], appId = parts[3])
        }
        fun parseCloudEgressKey(storageKey: String): CloudEgressGrantKey? {
            val (prefix, scopeId) = splitAppPermKey(storageKey) ?: return null
            val (scope, fp) = splitAppPermKey(prefix) ?: return null
            return CloudEgressGrantKey(scope, fp, CloudEgressDataScope.entries.firstOrNull { it.id == scopeId } ?: return null)
        }
    }
}
