package com.paos.phoneagent.security

import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CloudEgressStore
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PermissionStore
import com.paos.gateway.TrustedAppIdentity
import com.paos.memory.MemoryGrantScope
import com.paos.memory.MemoryLifecycleManager
import com.paos.memory.MemoryRepository
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.phoneagent.ui.ThemeSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Single production writer. A cancelled UI coroutine must not abandon a revoke half way through. */
class PermissionCoordinator(
    private val ledger: AutonomousGrantLedger,
    private val permissions: PermissionStore,
    private val cloud: CloudEgressStore,
    private val memories: MemoryRepository,
    private val settings: ThemeSettingsStore,
    private val stopRun: () -> Unit,
    private val memoryManager: MemoryLifecycleManager = MemoryLifecycleManager(memories)
) {
    private suspend fun <T> serialized(block: suspend () -> T) = withContext(NonCancellable + Dispatchers.IO) {
        ledger.writer.withLock { block() }
    }

    private suspend fun <T> mutation(granted: Boolean, block: suspend () -> T) =
        if (granted) serialized(block) else ledger.withRevocationBarrier { serialized(block) }

    private fun degrade() {
        ledger.uncertain()
        settings.forceConvergeToStandardOnError("PERMISSION_RECHECK_REQUIRED")
        runCatching(stopRun)
    }

    suspend fun startup() = serialized {
        if (ledger.isReady()) return@serialized true
        val report = ledger.reconcileLocked(permissions, cloud, memories).first
        if (!report.commitSucceeded) {
            settings.forceConvergeToStandardOnError("PERMISSION_RECHECK_REQUIRED")
            runCatching(stopRun)
        }
        report.commitSucceeded
    }

    /** A stale dialog must never turn a subsequent deny back into a grant. */
    private suspend fun mutate(
        granted: Boolean,
        expectedEpoch: Long?,
        record: suspend () -> Boolean,
        applyAndVerify: suspend () -> Boolean
    ): Result<Unit> = mutation(granted) {
        if (granted && (!ledger.isReady() || expectedEpoch != null && ledger.epoch != expectedEpoch)) {
            return@mutation Result.failure(IllegalStateException("PERMISSION_RECHECK_REQUIRED"))
        }
        val armed = ledger.beginMutation()
        if (!granted) runCatching(stopRun)
        val recorded = runCatching { record() }.getOrDefault(false)
        if (!armed || !recorded) {
            degrade()
            // Even if *both* durable witnesses failed, try to remove the physical grant.
            if (!granted) runCatching { applyAndVerify() }
            return@mutation Result.failure(IllegalStateException("PERMISSION_LEDGER_WRITE_FAILED"))
        }
        runCatching {
            check(applyAndVerify()) { "PERMISSION_STORE_VERIFICATION_FAILED" }
            check(ledger.finishMutation()) { "PERMISSION_FINAL_COMMIT_FAILED" }
        }.onFailure { degrade() }
    }

    suspend fun setLocal(identity: TrustedAppIdentity, permission: String, granted: Boolean) =
        mutate(granted, null, {
            if (granted) ledger.recordUserAppPermGranted(identity.grantScopeKey, permission)
            else ledger.recordUserAppPermRevoked(identity.grantScopeKey, permission)
        }) {
            if (granted) permissions.grant(identity, permission) else permissions.revoke(identity, permission)
            permissions.isGranted(identity, permission) == granted &&
                (permission in permissions.grants.value[identity.grantScopeKey].orEmpty()) == granted
        }

    suspend fun revokeLocalApp(identity: TrustedAppIdentity) = mutate(false, null, {
        ledger.recordUserAppAllPermsRevoked(identity.grantScopeKey)
    }) {
        permissions.revokeAll(identity)
        permissions.grantedFor(identity).isEmpty() && permissions.grants.value[identity.grantScopeKey].isNullOrEmpty()
    }

    suspend fun setCloud(scopeKey: String, fp: String, scope: CloudEgressDataScope, granted: Boolean, expectedEpoch: Long? = null): Result<Unit> {
        if (granted && (fp.isBlank() || scopeKey.isBlank() || scope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY)) {
            return Result.failure(IllegalArgumentException("INVALID_CLOUD_SCOPE"))
        }
        return mutate(granted, expectedEpoch, {
            if (granted) ledger.recordUserCloudEgressGranted(scopeKey, fp, scope)
            else ledger.recordUserCloudEgressRevoked(scopeKey, fp, scope)
        }) {
            if (granted) cloud.grant(scopeKey, fp, scope) else cloud.revoke(scopeKey, fp, scope)
            cloud.isAllowed(scopeKey, fp, scope) == granted &&
                (CloudEgressGrantKey(scopeKey, fp, scope).storageKey in cloud.grants.value) == granted
        }
    }

    suspend fun revokeCloud(scopeKey: String? = null) = mutate(false, null, {
        if (scopeKey == null) ledger.recordUserCloudEgressRevokedAll() else ledger.recordUserCloudEgressRevokedAllForApp(scopeKey)
    }) {
        if (scopeKey == null) cloud.revokeAll() else cloud.revokeAllForApp(scopeKey)
        cloud.grants.value.none { scopeKey == null || it.startsWith("$scopeKey|") }
    }

    suspend fun setMemory(memoryId: String, fp: String, granted: Boolean, expectedRevision: Int? = null, expectedEpoch: Long? = null): Result<Unit> {
        if (!granted) return revokeMemory(memoryId, fp)
        var revision = 0
        return mutate(true, expectedEpoch, {
            revision = requireNotNull(memories.getById(memoryId)).revision
            require(expectedRevision == null || revision == expectedRevision)
            ledger.recordUserMemoryCloudGranted(memoryId, fp, revision)
        }) {
            val grant = memoryManager.grantForegroundCloudAccess(memoryId, fp, expectedRevision = revision).getOrThrow()
            memories.getById(memoryId)?.revision == revision && grant in memories.listGrantsForMemory(memoryId)
        }
    }

    suspend fun revokeMemory(memoryId: String, fp: String? = null) = mutate(false, null, {
        ledger.recordUserMemoryCloudRevoked(memoryId, fp)
    }) {
        suspend fun matches() = memories.listGrantsForMemory(memoryId).filter {
            it.scope == MemoryGrantScope.FOREGROUND_CLOUD && (fp == null || it.providerFingerprint == fp)
        }
        val rows = matches()
        for (provider in rows.map { it.providerFingerprint }.toSet()) memoryManager.revokeForegroundGrant(memoryId, provider)
        // Old grants need not have used today's deterministic grant id.
        for (remaining in matches()) memories.revokeGrantById(remaining.grantId)
        matches().isEmpty()
    }

    suspend fun dismissMigrationNotice(): Result<Unit> = serialized {
        runCatching { check(ledger.dismissLegacyMigrationNotice()) }.onFailure { degrade() }
    }

    suspend fun dismissReconfirmation(): Result<Unit> = serialized {
        runCatching { check(settings.dismissFullAutonomousReconfirmation()) }.onFailure { degrade() }
    }

    suspend fun changeAuthority(targetLevel: ExecutionAuthorityLevel, apps: List<DiscoveredApp>): Result<ExecutionAuthorityLevel> = serialized {
        val from = settings.authorityLevel.value
        if (ledger.health.value != LedgerHealth.READY) {
            settings.forceConvergeToStandardOnError("PERMISSION_RECHECK_REQUIRED")
            return@serialized Result.failure(IllegalStateException("PERMISSION_RECHECK_REQUIRED"))
        }
        if (!ledger.isReady() && targetLevel != ExecutionAuthorityLevel.STANDARD) {
            return@serialized Result.failure(IllegalStateException("PERMISSION_RECHECK_REQUIRED"))
        }
        val downgrading = from == ExecutionAuthorityLevel.FULL_AUTONOMOUS && targetLevel != from
        if (downgrading) {
            ledger.startDowngrade()
            runCatching(stopRun)
        }
        runCatching {
            val result = settings.setAuthorityLevel(targetLevel)
            if (downgrading) {
                check(ledger.reconcileLocked(permissions, cloud, memories).second.completedCleanly)
            }
            result.getOrThrow()
            if (targetLevel == ExecutionAuthorityLevel.FULL_AUTONOMOUS) {
                check(!ledger.grantEligibleFirstPartyAppPermissions(apps, permissions).persistenceFailed)
            }
            targetLevel
        }.onFailure { degrade() }
    }

    suspend fun autoGrant(apps: List<DiscoveredApp>): AutonomousGrantBatchResult = serialized {
        if (!ledger.isReady() || settings.authorityLevel.value != ExecutionAuthorityLevel.FULL_AUTONOMOUS) {
            return@serialized AutonomousGrantBatchResult(0, 0, 0, 0, !ledger.isReady())
        }
        ledger.grantEligibleFirstPartyAppPermissions(apps, permissions).also { if (it.persistenceFailed) degrade() }
    }
}
