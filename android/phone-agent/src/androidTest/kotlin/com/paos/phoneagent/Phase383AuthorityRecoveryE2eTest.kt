package com.paos.phoneagent

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.agent.core.CloudEgressDataScope.PRIVATE_CONTENT
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.PhoneGateway
import com.paos.gateway.SharedPrefsPermissionStore
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryGrant
import com.paos.memory.MemoryGrantScope
import com.paos.memory.MemoryPolicy
import com.paos.memory.MemorySourceType
import com.paos.phoneagent.memory.MemoryDatabase
import com.paos.phoneagent.memory.RoomMemoryRepository
import com.paos.phoneagent.security.AutonomousGrantLedger
import com.paos.phoneagent.security.GrantOrigin
import com.paos.phoneagent.security.LedgerHealth
import com.paos.phoneagent.security.PermissionCoordinator
import com.paos.phoneagent.security.SharedPrefsCloudEgressStore
import com.paos.phoneagent.ui.ExecutionAuthorityLevel.FULL_AUTONOMOUS
import com.paos.phoneagent.ui.ExecutionAuthorityLevel.STANDARD
import com.paos.phoneagent.ui.ThemeSettingsStore
import com.paos.protocol.AapErrorType
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android stores, Binder identity, Room and Keystore; never corrupt or reset the app's data. */
@RunWith(AndroidJUnit4::class)
class Phase383AuthorityRecoveryE2eTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val namespace = "p383_${UUID.randomUUID()}_"
    private val prefsNames = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            prefsNames.add(name)
            return app.getSharedPreferences(namespace + name, mode)
        }
        override fun deleteSharedPreferences(name: String) = app.deleteSharedPreferences(namespace + name)
    }
    private val database = MemoryDatabase.createInMemory(app)
    private val memories = RoomMemoryRepository(database, app.memoryCipher)
    private val permissions = SharedPrefsPermissionStore(isolated)
    private val cloud = SharedPrefsCloudEgressStore(isolated)
    private val prefs = isolated.getSharedPreferences("ledger", Context.MODE_PRIVATE)
    private val guard = isolated.getSharedPreferences("guard", Context.MODE_PRIVATE)
    private val settings = ThemeSettingsStore(isolated)
    private val stops = AtomicInteger()
    private lateinit var activeLedger: AutonomousGrantLedger
    private val gateway = PhoneGateway(
        discovery = AndroidPackageEndpointDiscovery(app, pinnedCertSha256 = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }),
        permissionStore = permissions,
        historyStore = InMemoryCallHistoryStore(),
        gatewayCallerId = "android:pkg=${app.packageName}",
        permissionAllowed = { id, perm -> activeLedger.allowsLocal(id, perm, settings.authorityLevel.value == FULL_AUTONOMOUS) }
    )
    private lateinit var notes: DiscoveredApp
    private val provider = "p383-provider"
    private val memoryId = "p383-memory"

    @Before
    fun discover() = runBlocking {
        notes = gateway.rescanApps().single { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
    }

    @After
    fun close() {
        runBlocking { gateway.shutdown() }
        database.close()
        prefsNames.forEach { isolated.deleteSharedPreferences(it) }
    }

    private fun openLedger(storage: SharedPreferences = prefs) =
        AutonomousGrantLedger(null, prefsOverride = storage, guardOverride = guard).also { activeLedger = it }

    private suspend fun listNotes() = gateway.callTool(notes.appId, "notes.list", buildJsonObject {}).envelope

    private fun coordinator(ledger: AutonomousGrantLedger) = PermissionCoordinator(
        ledger, permissions, cloud, memories, settings, stopRun = { stops.incrementAndGet() }
    )

    private suspend fun reconcile(ledger: AutonomousGrantLedger, expectedUnknown: Int? = null) {
        val result = ledger.reconcileLegacyMigrationOnStartup(false, permissions, cloud, memories)
        assertTrue(result.commitSucceeded)
        if (expectedUnknown != null) assertEquals(expectedUnknown, result.migratedLegacyUnverifiedCount)
        assertEquals(LedgerHealth.READY, ledger.health.value)
        assertFalse(ledger.hasPendingCleanup())
    }

    /** Intercept both chained putString calls; forwarding their return value would bypass commit(). */
    private class FailingCommits(private val prefs: SharedPreferences) : SharedPreferences by prefs {
        @Volatile var reject = false
        val failures = AtomicInteger()
        override fun edit(): SharedPreferences.Editor {
            val actual = prefs.edit()
            return object : SharedPreferences.Editor by actual {
                override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                    actual.putString(key, value)
                    return this
                }
                override fun commit(): Boolean {
                    if (!reject) return actual.commit()
                    failures.incrementAndGet()
                    return false
                }
            }
        }
    }

    @Test
    fun revokeCommitFailureStopsRunAndBlocksResurrection(): Unit = runBlocking {
        val faulty = FailingCommits(prefs)
        val ledger = openLedger(faulty)
        reconcile(ledger, 0)
        val writer = coordinator(ledger)
        val apps = listOf(notes)
        val id = notes.identity
        writer.changeAuthority(FULL_AUTONOMOUS, apps).getOrThrow()
        assertTrue(permissions.isGranted(id, "notes.read"))
        assertTrue(ledger.allowsLocal(id, "notes.read", fullAutonomous = true))
        assertTrue(listNotes().isSuccess)
        val previousEpoch = ledger.epoch
        val previousStops = stops.get()
        faulty.reject = true
        assertTrue(writer.setLocal(id, "notes.read", false).isFailure)
        assertTrue(faulty.failures.get() > 0)
        assertEquals(STANDARD, settings.authorityLevel.value)
        assertNotNull(settings.authorityPersistenceError.value)
        assertTrue(stops.get() > previousStops)
        assertEquals(LedgerHealth.PERSISTENCE_UNCERTAIN, ledger.health.value)
        assertNotNull(ledger.runDenialReason(previousEpoch))
        assertFalse(permissions.isGranted(id, "notes.read"))
        assertEquals(AapErrorType.PERMISSION_DENIED.code, listNotes().error?.code)
        assertFalse(ledger.allowsLocal(id, "notes.write", fullAutonomous = true))
        assertFalse(ledger.canAutoCloud(id.grantScopeKey, provider, PRIVATE_CONTENT))
        assertFalse(ledger.canAutoMemory(memoryId, 1, provider))
        assertTrue(writer.autoGrant(apps).persistenceFailed)
        assertTrue(writer.changeAuthority(FULL_AUTONOMOUS, apps).isFailure)

        // The primary file still contains the old grant. The independent guard must invalidate it.
        val reopened = openLedger()
        assertEquals(LedgerHealth.RECOVERY_REQUIRED, reopened.health.value)
        reconcile(reopened)
        assertTrue(SharedPrefsPermissionStore(isolated).grants.value.isEmpty())
        coordinator(reopened).changeAuthority(FULL_AUTONOMOUS, apps).getOrThrow()
        assertFalse(permissions.isGranted(id, "notes.read"))
        assertTrue(reopened.isAppPermRevokedByUser(id.grantScopeKey, "notes.read"))
    }

    /** Seed the historical format directly, including a noncanonical ID and a task with the same provider. */
    private suspend fun seedHistoricalGrants(): MemoryGrant {
        val now = System.currentTimeMillis()
        val entry = MemoryEntry(
            memoryId, MemoryCategory.PREFERENCE, "P383", "P383_PRIVATE_MEMORY_BODY",
            sourceType = MemorySourceType.USER_MANUAL, createdAtEpochMs = now, updatedAtEpochMs = now
        )
        assertTrue(memories.saveNew(entry))
        val foreground = MemoryGrant(
            MemoryPolicy.foregroundGrantId(memoryId, provider), memoryId, entry.revision,
            MemoryGrantScope.FOREGROUND_CLOUD, provider, createdAtEpochMs = now
        )
        val task = foreground.copy(
            grantId = MemoryPolicy.backgroundGrantId("task", 3, memoryId, provider),
            scope = MemoryGrantScope.BACKGROUND_TASK, taskId = "task", taskRevision = 3
        )
        assertTrue(memories.upsertGrant(foreground))
        assertTrue(memories.upsertGrant(foreground.copy(grantId = "legacy-id", providerFingerprint = "old-fp")))
        assertTrue(memories.upsertGrant(task))
        assertEquals(3, memories.listAllGrants().size)
        return task
    }

    @Test
    fun initializedV1LedgerMigratesOnlyForegroundMemoryGrants(): Unit = runBlocking {
        val task = seedHistoricalGrants()
        val v1 = """{"schemaVersion":1,"initialized":true,"pendingCleanup":false}"""
        assertTrue(prefs.edit().putString(AutonomousGrantLedger.KEY_LEDGER_STATE, v1).commit())
        val migrated = openLedger()
        assertEquals(LedgerHealth.MIGRATION_PENDING, migrated.health.value)
        reconcile(migrated, 2)
        assertTrue(migrated.state.value.legacyMigrationNoticePending)
        assertEquals(listOf(task), memories.listAllGrants())
        assertNotNull(memories.getById(memoryId))
        val reopened = openLedger()
        reconcile(reopened, 0)
        for (fp in listOf(provider, "old-fp")) {
            val key = AutonomousGrantLedger.memoryCloudKey(memoryId, fp)
            assertEquals(GrantOrigin.LEGACY_UNVERIFIED, reopened.state.value.memoryCloudOrigins[key])
            assertFalse(reopened.allowsPersistentMemory(memoryId, 1, fp))
            assertFalse(reopened.canAutoMemory(memoryId, 1, fp))
        }
        coordinator(reopened).setMemory(memoryId, provider, true, expectedRevision = 1).getOrThrow()
        assertTrue(reopened.allowsPersistentMemory(memoryId, 1, provider))
        assertFalse(reopened.allowsPersistentMemory(memoryId, 1, "old-fp"))
        assertEquals(listOf(task), memories.listGrantsForTask("task", 3))
    }

    @Test
    fun corruptLedgerQuarantinesAllStoresAndRequiresExplicitRegrant(): Unit = runBlocking {
        val id = notes.identity
        val healthy = openLedger()
        reconcile(healthy, 0)
        val writer = coordinator(healthy)
        writer.setLocal(id, "notes.read", true).getOrThrow()
        writer.setCloud(id.grantScopeKey, provider, PRIVATE_CONTENT, true).getOrThrow()
        val task = seedHistoricalGrants()
        assertTrue(SharedPrefsPermissionStore(isolated).isGranted(id, "notes.read"))
        assertTrue(listNotes().isSuccess)
        assertTrue(SharedPrefsCloudEgressStore(isolated).isAllowed(id.grantScopeKey, provider, PRIVATE_CONTENT))
        assertTrue(prefs.edit().putString(AutonomousGrantLedger.KEY_LEDGER_STATE, "{broken").commit())

        val corrupt = openLedger()
        assertEquals(LedgerHealth.RECOVERY_REQUIRED, corrupt.health.value)
        assertTrue(permissions.isGranted(id, "notes.read"))
        assertEquals(AapErrorType.PERMISSION_DENIED.code, listNotes().error?.code)
        assertFalse(corrupt.allowsLocal(id, "notes.read", fullAutonomous = true))
        assertFalse(corrupt.allowsPersistentCloud(id.grantScopeKey, provider, PRIVATE_CONTENT))
        assertFalse(corrupt.canAutoMemory(memoryId, 1, provider))
        assertTrue(coordinator(corrupt).changeAuthority(FULL_AUTONOMOUS, listOf(notes)).isFailure)
        reconcile(corrupt, 4)
        assertTrue(corrupt.state.value.legacyMigrationNoticePending)
        assertTrue(SharedPrefsPermissionStore(isolated).grants.value.isEmpty())
        assertTrue(SharedPrefsCloudEgressStore(isolated).grants.value.isEmpty())
        assertEquals(listOf(task), memories.listAllGrants())

        val recovered = openLedger()
        reconcile(recovered, 0)
        val next = coordinator(recovered)
        next.changeAuthority(FULL_AUTONOMOUS, listOf(notes)).getOrThrow()
        assertTrue(permissions.grantedFor(id).isEmpty())
        assertFalse(recovered.canAutoCloud(id.grantScopeKey, provider, PRIVATE_CONTENT))
        assertFalse(recovered.canAutoMemory(memoryId, 1, provider))
        next.setLocal(id, "notes.read", true).getOrThrow()
        assertEquals(setOf("notes.read"), permissions.grantedFor(id))
        assertTrue(listNotes().isSuccess)
        assertFalse(recovered.allowsPersistentCloud(id.grantScopeKey, provider, PRIVATE_CONTENT))
        assertFalse(recovered.allowsPersistentMemory(memoryId, 1, provider))
    }
}
