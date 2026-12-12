package com.paos.phoneagent

import com.paos.agent.core.CloudEgressDataScope.APP_SUMMARY
import com.paos.agent.core.CloudEgressDataScope.PRIVATE_CONTENT
import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.ApprovalDecision
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PermissionStore
import com.paos.gateway.TrustedAppIdentity
import com.paos.memory.InMemoryMemoryRepository
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryGrant
import com.paos.memory.MemoryGrantScope
import com.paos.memory.MemoryLifecycleManager
import com.paos.memory.MemoryRepository
import com.paos.phoneagent.Phase382AuthorityAndMigrationSecurityTest.FakeSharedPreferences
import com.paos.phoneagent.security.AutonomousGrantLedger
import com.paos.phoneagent.security.GrantOrigin
import com.paos.phoneagent.security.LedgerHealth
import com.paos.phoneagent.security.MigrationPhase
import com.paos.phoneagent.security.PermissionCoordinator
import com.paos.phoneagent.security.SharedPrefsCloudEgressStore
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.phoneagent.ui.ExecutionAuthorityLevel.FULL_AUTONOMOUS
import com.paos.phoneagent.ui.ExecutionAuthorityLevel.STANDARD
import com.paos.phoneagent.ui.ThemeSettingsStore
import com.paos.protocol.SideEffect
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class Phase383PermissionRecoveryTest {
    private val app = Phase382AuthorityAndMigrationSecurityTest().makeDiscoveredApp(
        "paos.notes", "com.paos.notes", listOf("notes.read", "notes.write"))
    private val id = app.identity
    private val key = id.grantScopeKey
    private val read = "notes.read"
    private val fp = "provider-a"

    private inner class Fixture {
        val disk = FakeSharedPreferences()
        val guard = FakeSharedPreferences()
        val modeDisk = FakeSharedPreferences()
        val settings = ThemeSettingsStore(null, modeDisk)
        val local = InMemoryPermissionStore()
        val cloud = InMemoryCloudEgressStore()
        val repo = InMemoryMemoryRepository()
        val manager = MemoryLifecycleManager(repo)
        val ledger by lazy { AutonomousGrantLedger(null, disk, guard) }
        val stops = AtomicInteger()
        val writer by lazy { coordinator() }
        fun coordinator(permissions: PermissionStore = local) = PermissionCoordinator(ledger, permissions, cloud, repo, settings,
            stopRun = { stops.incrementAndGet() }, memoryManager = manager)
        fun restart() = AutonomousGrantLedger(null, disk.simulateProcessRestart(), guard.simulateProcessRestart())
        suspend fun seed(): String {
            local.grant(id, read)
            local.grant(id, "notes.write")
            cloud.grant(key, fp, PRIVATE_CONTENT)
            val mem = manager.createMemory(MemoryCategory.HABIT, "Hiking", "Sunday hikes").getOrThrow()
            manager.grantForegroundCloudAccess(mem.memoryId, fp).getOrThrow()
            manager.setBackgroundTaskMemoryGrants("weekly", 7, listOf(mem.memoryId), fp).getOrThrow()
            return mem.memoryId
        }
        suspend fun assertReconciled(l: AutonomousGrantLedger) {
            assertTrue(l.reconcileLegacyMigrationOnStartup(false, local, cloud, repo).commitSucceeded)
            assertEquals(MigrationPhase.COMPLETED, l.state.value.migration)
            assertFalse(l.hasPendingCleanup())
            assertTrue(local.grants.value.isEmpty())
            assertTrue(cloud.grants.value.isEmpty())
            assertEquals(MemoryGrantScope.BACKGROUND_TASK, repo.listAllGrants().single().scope)
            assertEquals(1, repo.listAll().size)
            assertFalse(l.allowsLocal(id, read, true))
            assertFalse(l.canAutoCloud(key, fp, PRIVATE_CONTENT))
            assertFalse(l.canAutoMemory(repo.listAll().single().memoryId, 1, fp))
            assertEquals(0, l.grantEligibleFirstPartyAppPermissions(listOf(app), local).newlyGrantedCount)
        }
    }

    @Test fun verifiedRestartsDoNotOpenFreshMigrationTransactions() = runBlocking {
        val f = Fixture()
        assertTrue(f.writer.startup())
        f.writer.setLocal(id, read, true).getOrThrow()
        f.writer.setCloud(key, fp, PRIVATE_CONTENT, true).getOrThrow()
        val state = f.ledger.state.value
        repeat(3) {
            val next = AutonomousGrantLedger(null, f.disk, f.guard)
            next.migrationCheckpointForTests = { error("Clean restart unexpectedly entered $it") }
            assertTrue(next.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo).commitSucceeded)
            assertEquals(state, next.state.value)
            assertTrue(next.allowsLocal(id, read, false))
            assertTrue(next.allowsPersistentCloud(key, fp, PRIVATE_CONTENT))
        }
        // Even a clean snapshot is insufficient if the store is no longer writable.
        f.disk.failAllCommits.set(true)
        val locked = AutonomousGrantLedger(null, f.disk, f.guard)
        assertFalse(locked.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo).commitSucceeded)
        assertFalse(locked.allowsLocal(id, read, false))
    }

    @Test fun failedFinalCommitQuarantinesPhysicalGrantAndStaleDialogCannotRestoreIt() = runBlocking {
        val f = Fixture()
        val broken = object : PermissionStore by f.local {
            override fun grant(identity: TrustedAppIdentity, permission: String) {
                f.local.grant(identity, permission)
                f.disk.failNextCommit.set(true)
            }
        }
        assertTrue(f.writer.startup())
        val before = f.ledger.epoch
        f.writer.revokeCloud().getOrThrow()
        assertTrue(f.writer.setCloud(key, fp, PRIVATE_CONTENT, true, expectedEpoch = before).isFailure)
        assertTrue(f.cloud.grants.value.isEmpty())
        assertTrue(f.coordinator(broken).setLocal(id, read, true).isFailure)
        assertTrue(f.local.isGranted(id, read))
        assertFalse(f.ledger.allowsLocal(id, read, true))
        val next = f.restart()
        assertEquals(LedgerHealth.RECOVERY_REQUIRED, next.health.value)
        assertTrue(next.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo).commitSucceeded)
        assertFalse(f.local.isGranted(id, read))
        assertFalse(next.canAutoCloud(key, fp, PRIVATE_CONTENT))
    }

    @Test fun oldModesCannotProveOriginIncludingPreviouslyExitedFull() = runBlocking {
        for (level in ExecutionAuthorityLevel.entries) {
            for (exited in listOf(false, true)) {
                val f = Fixture()
                if (exited) f.settings.setAuthorityLevel(FULL_AUTONOMOUS).getOrThrow()
                f.seed()
                f.settings.setAuthorityLevel(level).getOrThrow()
                val restored = ThemeSettingsStore(null, f.modeDisk.simulateProcessRestart())
                val report = f.ledger.reconcileLegacyMigrationOnStartup(restored.persistedWasFullAutonomousOnStartup, f.local, f.cloud, f.repo)
                assertTrue(report.commitSucceeded)
                assertEquals(0, report.preservedUserGrantCount)
                assertEquals(4, report.migratedLegacyUnverifiedCount)
                assertEquals(GrantOrigin.LEGACY_UNVERIFIED, f.ledger.originOfAppPerm(key, read))
                f.assertReconciled(f.restart())
            }
        }
    }

    @Test fun initializedV1InferredUserAndPartialLegacyPlanAreNotProof() = runBlocking {
        val f = Fixture()
        f.seed()
        val v1 = """{"schemaVersion":1,"initialized":true,"appPermOrigins":{"$key|$read":"USER_GRANTED","$key|notes.write":"LEGACY_UNVERIFIED"}}"""
        assertTrue(f.disk.edit().putString(AutonomousGrantLedger.KEY_LEDGER_STATE, v1).commit())
        assertTrue(f.ledger.hasPendingCleanup())
        f.assertReconciled(f.ledger)
        assertTrue(f.ledger.state.value.legacyMigrationNoticePending)
    }

    @Test fun migrationResumesAtAllFiveCrashBoundariesFromDiskOnly() = runBlocking {
        for (stage in listOf("before_plan", "after_plan", "after_first", "after_revoke", "before_complete")) {
            val f = Fixture()
            f.seed()
            var seen = 0
            f.ledger.migrationCheckpointForTests = { if (it == stage) error("kill at $it") }
            f.ledger.onBeforeRevokeKeyForTests = { if (++seen == 2 && stage == "after_first") error("kill") }
            val result = f.ledger.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo)
            assertFalse(stage, result.commitSucceeded)
            assertTrue(f.ledger.hasPendingCleanup())
            assertFalse(f.ledger.isReady())
            if (stage == "after_first") assertEquals(1, f.local.grantedFor(id).size)
            val restored = f.restart()
            assertTrue(restored.hasPendingCleanup())
            if (stage != "before_plan") {
                assertEquals(1, restored.state.value.pendingMemoryGrantIds.size)
                assertEquals(2, restored.state.value.appPermOrigins.size)
                assertEquals(1, restored.state.value.cloudEgressOrigins.size)
            }
            f.assertReconciled(restored)
            f.assertReconciled(restored)
            assertTrue(restored.state.value.legacyMigrationNoticePending)
        }
    }

    @Test fun corruptMissingOrUnsealedLedgerQuarantinesEvenAbsentKeys() = runBlocking {
        for (value in listOf(null, "{bad", "{}", "{\"schemaVersion\":99}", "{\"schemaVersion\":2,\"initialized\":true}")) {
            val f = Fixture()
            assertTrue(f.writer.startup())
            f.writer.setLocal(id, read, false).getOrThrow()
            f.seed()
            assertTrue(f.disk.edit().putString(AutonomousGrantLedger.KEY_LEDGER_STATE, value).commit())
            val l = f.restart()
            assertEquals(LedgerHealth.RECOVERY_REQUIRED, l.health.value)
            f.assertReconciled(l)
            assertTrue(l.state.value.explicitOnly)
            assertFalse(l.canAutoMemory("unlisted", 1, fp))
        }
    }

    @Test fun unenumerableOrUnremovableStoreNeverCompletesRecovery() = runBlocking {
        for (failure in listOf("load", "read", "revoke")) {
            val f = Fixture()
            f.seed()
            val permissions = object : PermissionStore by f.local { override val loadFailed = failure == "load" }
            val repo = object : MemoryRepository by f.repo {
                override suspend fun listAllGrants(): List<MemoryGrant> {
                    if (failure == "read") error("locked")
                    return f.repo.listAllGrants()
                }
                override suspend fun revokeGrantById(grantId: String) = Unit // silent failure
            }
            assertFalse(f.ledger.reconcileLegacyMigrationOnStartup(false, permissions, f.cloud, repo).commitSucceeded)
            assertFalse(f.ledger.isReady())
            assertTrue(f.ledger.hasPendingCleanup())
            assertTrue(f.ledger.grantEligibleFirstPartyAppPermissions(listOf(app), permissions).persistenceFailed)
            f.assertReconciled(f.restart())
        }
    }

    @Test fun absentBackendAndFailedPlanOrCompletionCommitNeverReportSuccess() = runBlocking {
        val missing = AutonomousGrantLedger(null)
        assertFalse(missing.recordUserAppPermGranted(key, read))
        assertFalse(missing.isReady())
        for (stage in listOf("before_plan", "before_complete")) {
            val f = Fixture()
            f.seed()
            f.ledger.migrationCheckpointForTests = { if (it == stage) f.disk.failNextCommit.set(true) }
            assertFalse(f.ledger.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo).commitSucceeded)
            assertEquals(LedgerHealth.PERSISTENCE_UNCERTAIN, f.ledger.health.value)
            if (stage == "before_plan") assertTrue(f.local.isGranted(id, read))
            f.assertReconciled(f.restart())
        }
    }

    @Test fun independentGuardSurvivesLedgerAndStoreFailureEvenForAbsentGrants() = runBlocking {
        for (rawGrant in listOf(false, true)) {
            val f = Fixture()
            val stuck = object : PermissionStore by f.local { override fun revoke(identity: TrustedAppIdentity, permission: String) = Unit }
            val writer = f.coordinator(stuck)
            assertTrue(writer.startup())
            if (rawGrant) writer.setLocal(id, read, true).getOrThrow()
            writer.changeAuthority(FULL_AUTONOMOUS, emptyList()).getOrThrow()
            f.disk.failAllCommits.set(true)
            val before = f.ledger.epoch
            assertTrue(writer.setLocal(id, read, false).isFailure)
            assertEquals(STANDARD, f.settings.authorityLevel.value)
            assertNotNull(f.ledger.runDenialReason(before))
            assertTrue(f.stops.get() > 0)
            assertFalse(f.ledger.allowsLocal(id, read, true))
            assertEquals(rawGrant, f.local.isGranted(id, read))
            val restart = f.restart()
            assertTrue(restart.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo).commitSucceeded)
            assertEquals(0, restart.grantEligibleFirstPartyAppPermissions(listOf(app), f.local).newlyGrantedCount)
            assertFalse(f.local.isGranted(id, read))
        }
    }

    @Test fun independentWitnessFailureAndTotalWriteFailureAreVisible() = runBlocking {
        for (both in listOf(false, true)) {
            val f = Fixture()
            assertTrue(f.writer.startup())
            f.writer.setLocal(id, read, true).getOrThrow()
            f.guard.failAllCommits.set(true)
            f.disk.failAllCommits.set(both)
            assertTrue(f.writer.setLocal(id, read, false).isFailure)
            assertFalse(f.local.isGranted(id, read))
            assertTrue(f.ledger.hasPendingCleanup())
            assertEquals(LedgerHealth.PERSISTENCE_UNCERTAIN, f.ledger.health.value)
            val restarted = f.restart()
            assertTrue(restarted.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo).commitSucceeded)
            assertTrue(restarted.isAppPermRevokedByUser(key, read))
        }
    }

    @Test fun failedCloudCommitDoesNotPublishAndroidMemoryMapAndRequiresRecovery() = runBlocking {
        val f = Fixture()
        val disk = FakeSharedPreferences()
        val cloud = SharedPrefsCloudEgressStore(disk)
        val writer = PermissionCoordinator(f.ledger, f.local, cloud, f.repo, f.settings, stopRun = {})
        assertTrue(writer.startup())
        writer.setCloud(key, fp, PRIVATE_CONTENT, true).getOrThrow()
        disk.failAllCommits.set(true)
        assertTrue(writer.setCloud(key, fp, PRIVATE_CONTENT, false).isFailure)
        assertTrue(cloud.isAllowed(key, fp, PRIVATE_CONTENT))
        assertFalse(f.ledger.allowsPersistentCloud(key, fp, PRIVATE_CONTENT))
        val restoredCloud = SharedPrefsCloudEgressStore(disk.simulateProcessRestart())
        assertTrue(restoredCloud.isAllowed(key, fp, PRIVATE_CONTENT))
        assertTrue(f.restart().reconcileLegacyMigrationOnStartup(false, f.local, restoredCloud, f.repo).commitSucceeded)
        assertTrue(restoredCloud.grants.value.isEmpty())
    }

    @Test fun regrantAfterBulkRevokeIsExactAndBoundToRevision() = runBlocking {
        val f = Fixture()
        assertTrue(f.writer.startup())
        val memory = f.manager.createMemory(MemoryCategory.HABIT, "Hiking", "Sunday hikes").getOrThrow()
        f.writer.revokeLocalApp(id).getOrThrow()
        f.writer.revokeCloud(key).getOrThrow()
        f.writer.revokeMemory(memory.memoryId).getOrThrow()
        f.writer.setLocal(id, read, true).getOrThrow()
        f.writer.setCloud(key, fp, PRIVATE_CONTENT, true).getOrThrow()
        f.writer.setMemory(memory.memoryId, fp, true, memory.revision).getOrThrow()
        val l = f.restart()
        assertFalse(l.isReady())
        assertEquals(3, l.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo).preservedUserGrantCount)
        assertTrue(l.allowsPersistentMemory(memory.memoryId, 1, fp))
        assertFalse(l.allowsPersistentMemory(memory.memoryId, 2, fp))
        assertFalse(l.canAutoMemory(memory.memoryId, 1, "other"))
        assertTrue(l.allowsPersistentCloud(key, fp, PRIVATE_CONTENT))
        assertFalse(l.canAutoCloud(key, fp, APP_SUMMARY))
        assertFalse(l.canAutoCloud(key, "other", PRIVATE_CONTENT))
        assertTrue(l.allowsLocal(id, read, false))
        assertEquals(0, l.grantEligibleFirstPartyAppPermissions(listOf(app), f.local).newlyGrantedCount)
        assertEquals(setOf(read), f.local.grantedFor(id))
    }

    @Test fun autoGrantAndConcurrentRevokeSerializeAndDenyOnLaterPasses() = runBlocking {
        val f = Fixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val startedRevoke = CountDownLatch(1)
        val store = object : PermissionStore by f.local {
            override fun grant(identity: TrustedAppIdentity, permission: String) {
                if (permission == read) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                f.local.grant(identity, permission)
            }
        }
        val writer = f.coordinator(store)
        assertTrue(writer.startup())
        val enable = async(Dispatchers.IO) { writer.changeAuthority(FULL_AUTONOMOUS, listOf(app)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val epoch = f.ledger.epoch
        val revoke = async(Dispatchers.IO) { startedRevoke.countDown(); writer.setLocal(id, read, false) }
        assertTrue(startedRevoke.await(5, TimeUnit.SECONDS))
        withTimeout(2_000) { while (f.ledger.epoch == epoch) yield() }
        assertNotNull(f.ledger.runDenialReason(epoch))
        assertFalse(f.ledger.allowsLocal(id, read, true))
        release.countDown()
        enable.await().getOrThrow()
        revoke.await().getOrThrow()
        assertEquals(1, writer.autoGrant(listOf(app)).skippedUserRevokedCount)
        assertEquals(setOf("notes.write"), store.grantedFor(id))
        assertFalse(f.ledger.allowsLocal(id, read, true))
        assertTrue(f.ledger.allowsLocal(id, "notes.write", true))
    }

    @Test fun fullAuthorityDoesNotApproveRemoteTargetsOrSameIdFromAnotherPackage() = runBlocking {
        val f = Fixture()
        assertTrue(f.writer.startup())
        val spoof = app.copy(packageName = "com.paos.fixture", identity = id.copy(principalId = "pkg=com.paos.fixture;cert=testcert"))
        f.writer.changeAuthority(FULL_AUTONOMOUS, listOf(spoof)).getOrThrow()
        assertTrue(f.local.grants.value.isEmpty())
        assertFalse(f.ledger.canAutoCloud(spoof.identity.grantScopeKey, fp, PRIVATE_CONTENT))
        val ui = SharedUiInteractionCoordinator { FULL_AUTONOMOUS }
        for (target in listOf(spoof.identity, id.copy(deviceId = "paired-mac", transportKind = "https-mtls"))) {
            val request = ApprovalRequest(runId = "383", trustRef = AgentAppTrustRef(target.deviceId, target.transportKind,
                target.principalId, target.appId, "Notes"), aapToolName = "notes.delete", modelAlias = "notes__delete",
                sideEffect = SideEffect.DESTRUCTIVE, arguments = buildJsonObject {}, impactSummary = "delete")
            val result = async { ui.requestApproval(request) }
            withTimeout(2_000) { ui.pendingApproval.filterNotNull().first() }
            ui.resolveApproval(false)
            assertEquals(ApprovalDecision.REJECTED, result.await().decision)
        }
    }

    @Test fun interruptedDowngradeAndCleanupDoNotRestoreAutomaticAuthority() = runBlocking {
        for (stage in listOf("mode", "cleanup")) {
            val f = Fixture()
            assertTrue(f.writer.startup())
            f.writer.changeAuthority(FULL_AUTONOMOUS, listOf(app)).getOrThrow()
            if (stage == "mode") f.modeDisk.failAllCommits.set(true)
            else f.ledger.onBeforeRevokeKeyForTests = { error("interrupted cleanup") }
            assertTrue(f.writer.changeAuthority(STANDARD, emptyList()).isFailure)
            assertFalse(f.ledger.allowsLocal(id, read, true))
            assertEquals(STANDARD, ThemeSettingsStore(null, f.modeDisk.simulateProcessRestart()).authorityLevel.value)
            val restart = f.restart()
            assertTrue(restart.reconcileLegacyMigrationOnStartup(false, f.local, f.cloud, f.repo).commitSucceeded)
            assertTrue(f.local.grants.value.isEmpty())
        }
    }
}
