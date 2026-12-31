package com.paos.phoneagent

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalDecision
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CredentialStoreState
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.TrustedAppIdentity
import com.paos.memory.InMemoryMemoryRepository
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryLifecycleManager
import com.paos.model.openai.EndpointUrlNormalizer
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.localmodel.LocalInferenceBackend
import com.paos.phoneagent.localmodel.LocalModelConfig
import com.paos.phoneagent.localmodel.LocalModelSettingsStore
import com.paos.phoneagent.security.AutonomousGrantLedger
import com.paos.phoneagent.security.GrantOrigin
import com.paos.phoneagent.security.KeystoreSecretStore
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.phoneagent.ui.ThemeSettingsStore
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 3.8.2 — Execution Authority & Privacy Migration Closure Test Suite.
 *
 * Verifies:
 * 1. Permission provenance tracking, write-ahead durability, user grant preservation & autonomous reclamation.
 * 2. Active user revocation precedence across local APP perms, cloud egress, revoke-all, and memory cloud grants.
 * 3. Strict first-party APP whitelist isolating third-party and remote APPs from Full Autonomous auto-grants.
 * 4. Fail-closed persistence safety, process-restart reconfirmation, mid-cleanup crash recovery, and legacy upgrade migration.
 * 5. Full Autonomous cloud privacy (run-scoped ALLOW_ONCE for normal data, mandatory explicit confirmation for SENSITIVE,
 *    and run-scoped memory usage without persistent grants).
 * 6. Fail-closed JSON migration of legacy model routing modes (`CLOUD`, `LOCAL`, `LOCAL_FIRST`, `AUTO`, unknown, corrupted, commit failure).
 * 7. Regression coverage for Standard, Auto-Write, Full Autonomous, Remote, and Manual Debug approval gates.
 */
class Phase382AuthorityAndMigrationSecurityTest {

    // =========================================================================
    // Test Doubles
    // =========================================================================

    internal class FakeSecretStore(private var key: String = "sk-test-382") : KeystoreSecretStore(context = null) {
        private var rev = 1L
        private var boundUrl: String? = null
        override fun credentialRevision(): Long = rev
        override fun credentialState(): CredentialStoreState =
            if (key.isNotBlank() && boundUrl != null) CredentialStoreState.READY else CredentialStoreState.UNAVAILABLE
        override fun saveApiKey(apiKey: String, boundBaseUrl: String): Boolean {
            key = apiKey.trim()
            boundUrl = EndpointUrlNormalizer.normalize(boundBaseUrl)
            rev++
            return true
        }
        override fun readCredentialSnapshot(baseUrl: String): BoundCredentialSnapshot? {
            if (key.isBlank()) return null
            val norm = EndpointUrlNormalizer.normalize(baseUrl)
            if (boundUrl != norm) return null
            return BoundCredentialSnapshot(apiKey = key, credentialRevision = rev, boundBaseUrl = norm)
        }
        override fun readCredentialSnapshotForRevision(baseUrl: String, expectedRevision: Long): BoundCredentialSnapshot? {
            val snap = readCredentialSnapshot(baseUrl) ?: return null
            return if (snap.credentialRevision == expectedRevision) snap else null
        }
        override fun hasApiKeyBoundTo(baseUrl: String): Boolean = readCredentialSnapshot(baseUrl) != null
        override fun boundBaseUrl(): String? = boundUrl
        override fun clearApiKey(): Boolean {
            key = ""
            boundUrl = null
            rev++
            return true
        }
    }

    internal fun makeDiscoveredApp(
        appId: String,
        pkg: String,
        perms: List<String>,
        deviceId: String = TrustedAppIdentity.LOCAL_DEVICE_ID
    ): DiscoveredApp {
        val identity = TrustedAppIdentity(
            deviceId = deviceId,
            transportKind = if (deviceId == TrustedAppIdentity.LOCAL_DEVICE_ID) {
                TrustedAppIdentity.TRANSPORT_ANDROID_BINDER
            } else {
                "https-mtls"
            },
            principalId = "pkg=$pkg;cert=testcert",
            appId = appId
        )
        val tools = perms.mapIndexed { i, p ->
            ToolDescriptor(
                name = "$appId.op$i",
                description = "Op $i",
                inputSchema = buildJsonObject { put("type", "object") },
                outputSchema = buildJsonObject { put("type", "object") },
                requiredPermissions = listOf(p),
                sideEffect = if (p.endsWith(".read")) SideEffect.READ_ONLY else SideEffect.WRITE,
                idempotency = IdempotencySpec(required = !p.endsWith(".read"))
            )
        }
        return DiscoveredApp(
            appId = appId,
            appName = appId,
            appVersion = "0.1.4",
            packageName = pkg,
            serviceName = "$pkg.AgentService",
            supportedProtocolVersions = listOf("0.1"),
            status = AppConnectionStatus.CONNECTED,
            statusDetail = "Connected",
            tools = tools,
            identity = identity
        )
    }

    private fun makeApprovalRequest(
        callerNamespace: String,
        sideEffect: SideEffect,
        toolName: String = "notes.create"
    ): ApprovalRequest = ApprovalRequest(
        runId = "run-382",
        trustRef = AgentAppTrustRef(
            deviceId = "local",
            transportKind = "android-binder",
            principalId = "pkg=com.paos.notes;cert=testcert",
            appId = "paos.notes",
            appName = "PAOS Notes"
        ),
        aapToolName = toolName,
        modelAlias = toolName.replace('.', '_'),
        sideEffect = sideEffect,
        arguments = buildJsonObject { put("title", "Test") },
        impactSummary = "Test op",
        callerNamespace = callerNamespace
    )

    private fun chatResponseWithToolCall(callId: String, alias: String, argsJson: String): String {
        val escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
            {
              "id": "chatcmpl-1",
              "choices": [{
                "index": 0,
                "message": {
                  "role": "assistant",
                  "content": null,
                  "tool_calls": [{
                    "id": "$callId",
                    "type": "function",
                    "function": { "name": "$alias", "arguments": "$escapedArgs" }
                  }]
                },
                "finish_reason": "tool_calls"
              }]
            }
        """.trimIndent()
    }

    private fun chatResponseText(text: String): String = """
        {
          "id": "chatcmpl-2",
          "choices": [{
            "index": 0,
            "message": { "role": "assistant", "content": "$text" },
            "finish_reason": "stop"
          }]
        }
    """.trimIndent()

    // =========================================================================
    // 1. Permission Lifecycle: User Grants Preserved, Autonomous Grants Reclaimed, Legacy Migration
    // =========================================================================

    @Test
    fun authorityLifecycle_preservesUserGrantsAndReclaimsOnlyAutonomousGrants() = runBlocking {
        val ledgerPrefs = FakeSharedPreferences()
        val ledger = AutonomousGrantLedger(null, prefsOverride = ledgerPrefs)
        val permStore = InMemoryPermissionStore()
        val egressStore = InMemoryCloudEgressStore()

        val notesApp = makeDiscoveredApp("paos.notes", "com.paos.notes", listOf("notes.read", "notes.write", "notes.delete"))
        val todoApp = makeDiscoveredApp("paos.todo", "com.paos.todo", listOf("todo.read", "todo.write", "todo.delete"))

        val memories = InMemoryMemoryRepository()
        assertTrue(ledger.reconcileLegacyMigrationOnStartup(false, permStore, egressStore, memories).commitSucceeded)
        // 1. User manually grants notes.read & notes.write BEFORE enabling Full Autonomous
        ledger.recordUserAppPermGranted(notesApp.identity.grantScopeKey, "notes.read")
        permStore.grant(notesApp.identity, "notes.read")
        ledger.recordUserAppPermGranted(notesApp.identity.grantScopeKey, "notes.write")
        permStore.grant(notesApp.identity, "notes.write")

        // 2. Enable Full Autonomous -> adds notes.delete + todo.{read,write,delete}
        val grantResult = ledger.grantEligibleFirstPartyAppPermissions(listOf(notesApp, todoApp), permStore)
        assertFalse(grantResult.persistenceFailed)
        assertEquals(4, grantResult.newlyGrantedCount)
        assertEquals(2, grantResult.preservedExistingUserCount)

        assertEquals(GrantOrigin.USER_GRANTED, ledger.originOfAppPerm(notesApp.identity.grantScopeKey, "notes.read"))
        assertEquals(GrantOrigin.USER_GRANTED, ledger.originOfAppPerm(notesApp.identity.grantScopeKey, "notes.write"))
        assertEquals(GrantOrigin.AUTONOMOUS_GRANTED, ledger.originOfAppPerm(notesApp.identity.grantScopeKey, "notes.delete"))
        assertEquals(GrantOrigin.AUTONOMOUS_GRANTED, ledger.originOfAppPerm(todoApp.identity.grantScopeKey, "todo.read"))
        assertTrue(permStore.isGranted(todoApp.identity, "todo.write"))

        // 3. Disable Full Autonomous -> ONLY AUTONOMOUS_GRANTED reclaimed; USER_GRANTED preserved!
        val cleanup = ledger.revokeAllAutonomousGrants(permStore, egressStore, memories)
        assertTrue(cleanup.completedCleanly)
        assertEquals(4, cleanup.revokedAppPermCount)
        assertFalse(ledger.hasPendingCleanup())

        assertTrue("User-granted notes.read MUST survive", permStore.isGranted(notesApp.identity, "notes.read"))
        assertTrue("User-granted notes.write MUST survive", permStore.isGranted(notesApp.identity, "notes.write"))
        assertFalse("Autonomous notes.delete MUST be reclaimed", permStore.isGranted(notesApp.identity, "notes.delete"))
        assertFalse("Autonomous todo.read MUST be reclaimed", permStore.isGranted(todoApp.identity, "todo.read"))
        assertFalse("Autonomous todo.write MUST be reclaimed", permStore.isGranted(todoApp.identity, "todo.write"))
        assertFalse("Autonomous todo.delete MUST be reclaimed", permStore.isGranted(todoApp.identity, "todo.delete"))
    }

    @Test
    fun legacyUpgradeMigration_marksAndRevokesUnverifiableGrantsFromOldFullAutonomous() = runBlocking {
        val ledgerPrefs = FakeSharedPreferences()
        val ledger = AutonomousGrantLedger(null, prefsOverride = ledgerPrefs)
        val permStore = InMemoryPermissionStore()
        val egressStore = InMemoryCloudEgressStore()

        val notesApp = makeDiscoveredApp("paos.notes", "com.paos.notes", listOf("notes.read", "notes.write"))
        permStore.grant(notesApp.identity, "notes.read")
        egressStore.grant(notesApp.identity.grantScopeKey, "fp-1", CloudEgressDataScope.PRIVATE_CONTENT)

        val report = ledger.reconcileLegacyMigrationOnStartup(
            hadLegacyPersistedFullAutonomous = true,
            permissionStore = permStore,
            cloudEgressStore = egressStore,
            memoryRepository = InMemoryMemoryRepository()
        )
        assertTrue(report.commitSucceeded)
        assertEquals(2, report.migratedLegacyUnverifiedCount)
        assertEquals(0, report.preservedUserGrantCount)
        assertTrue(ledger.state.value.legacyMigrationNoticePending)
        assertEquals(GrantOrigin.LEGACY_UNVERIFIED, ledger.originOfAppPerm(notesApp.identity.grantScopeKey, "notes.read"))
        assertFalse("Legacy unverifiable local perm must be revoked fail-closed", permStore.isGranted(notesApp.identity, "notes.read"))
        assertTrue("Legacy unverifiable cloud egress must be revoked fail-closed", egressStore.grants.value.isEmpty())

        assertTrue(ledger.dismissLegacyMigrationNotice())
        assertFalse(ledger.state.value.legacyMigrationNoticePending)
    }

    // =========================================================================
    // 2. Active User Revocation Precedence (App Perms, Cloud Egress, Memory Cloud)
    // =========================================================================

    @Test
    fun activeUserRevocation_overridesFullAutonomousForAppPermsAndNeverRegrants() = runBlocking {
        val ledger = AutonomousGrantLedger(null, prefsOverride = FakeSharedPreferences())
        val permStore = InMemoryPermissionStore()
        val notesApp = makeDiscoveredApp("paos.notes", "com.paos.notes", listOf("notes.read", "notes.write"))

        assertTrue(ledger.reconcileLegacyMigrationOnStartup(false, permStore, InMemoryCloudEgressStore(), InMemoryMemoryRepository()).commitSucceeded)
        // Full Autonomous grants notes.read & notes.write
        ledger.grantEligibleFirstPartyAppPermissions(listOf(notesApp), permStore)
        assertTrue(permStore.isGranted(notesApp.identity, "notes.read"))

        // User actively revokes notes.read while Full Autonomous is STILL active
        ledger.recordUserAppPermRevoked(notesApp.identity.grantScopeKey, "notes.read")
        permStore.revoke(notesApp.identity, "notes.read")
        assertFalse(permStore.isGranted(notesApp.identity, "notes.read"))

        // Next chat turn invokes Full Autonomous grant pass -> MUST NOT restore notes.read!
        val secondPass = ledger.grantEligibleFirstPartyAppPermissions(listOf(notesApp), permStore)
        assertEquals(0, secondPass.newlyGrantedCount)
        assertEquals(1, secondPass.skippedUserRevokedCount)
        assertFalse("Revoked notes.read MUST stay revoked under Full Autonomous", permStore.isGranted(notesApp.identity, "notes.read"))
        assertTrue("Unrevoked notes.write remains granted", permStore.isGranted(notesApp.identity, "notes.write"))

        // Only explicit user re-grant clears the override
        ledger.recordUserAppPermGranted(notesApp.identity.grantScopeKey, "notes.read")
        permStore.grant(notesApp.identity, "notes.read")
        assertTrue(permStore.isGranted(notesApp.identity, "notes.read"))
        assertEquals(GrantOrigin.USER_GRANTED, ledger.originOfAppPerm(notesApp.identity.grantScopeKey, "notes.read"))
    }

    // =========================================================================
    // 3. Third-Party & Remote APP Isolation
    // =========================================================================

    @Test
    fun thirdPartyAndRemoteApps_areStrictlyExcludedFromFullAutonomousAutoGrants() = runBlocking {
        val ledger = AutonomousGrantLedger(null, prefsOverride = FakeSharedPreferences())
        val permStore = InMemoryPermissionStore()

        val notesApp = makeDiscoveredApp("paos.notes", "com.paos.notes", listOf("notes.read"))
        val thirdPartyApp = makeDiscoveredApp("thirdparty.bank", "com.evil.bank", listOf("bank.transfer"))
        val remoteNotesApp = makeDiscoveredApp("paos.notes", "com.paos.notes", listOf("notes.read"), deviceId = "mac-peer-1")

        assertTrue(ledger.reconcileLegacyMigrationOnStartup(false, permStore, InMemoryCloudEgressStore(), InMemoryMemoryRepository()).commitSucceeded)
        val res = ledger.grantEligibleFirstPartyAppPermissions(listOf(notesApp, thirdPartyApp, remoteNotesApp), permStore)
        assertFalse(res.persistenceFailed)
        assertEquals(1, res.newlyGrantedCount)
        assertEquals(2, res.skippedNonWhitelistedCount)

        assertTrue(permStore.isGranted(notesApp.identity, "notes.read"))
        assertFalse("Third-party APP must NEVER receive auto-grants", permStore.isGranted(thirdPartyApp.identity, "bank.transfer"))
        assertFalse("Remote device APP must NEVER receive auto-grants", permStore.isGranted(remoteNotesApp.identity, "notes.read"))
    }

    // =========================================================================
    // 4. Persistence Safety: Commit Failure, Process Restart Reconfirm, Cleanup Crash Recovery
    // =========================================================================

    @Test
    fun themeSettingsStore_persistenceFailureAndProcessRestartSafety() {
        val prefs = FakeSharedPreferences()
        val store = ThemeSettingsStore(null, prefsOverride = prefs)
        assertEquals(ExecutionAuthorityLevel.STANDARD, store.authorityLevel.value)

        // 1. commit() failure when enabling FULL_AUTONOMOUS -> fail-closed to STANDARD!
        prefs.failNextCommit.set(true)
        val enableFail = store.setAuthorityLevel(ExecutionAuthorityLevel.FULL_AUTONOMOUS)
        assertTrue(enableFail.isFailure)
        assertEquals(ExecutionAuthorityLevel.STANDARD, store.authorityLevel.value)
        assertNotNull(store.authorityPersistenceError.value)

        // 2. commit() succeeds -> FULL_AUTONOMOUS enabled
        val enableOk = store.setAuthorityLevel(ExecutionAuthorityLevel.FULL_AUTONOMOUS)
        assertTrue(enableOk.isSuccess)
        assertEquals(ExecutionAuthorityLevel.FULL_AUTONOMOUS, store.authorityLevel.value)
        assertNull(store.authorityPersistenceError.value)

        // 3. Process restart with persisted FULL_AUTONOMOUS -> starts in STANDARD + requires reconfirmation!
        val restartedPrefs = prefs.simulateProcessRestart()
        val restartedStore = ThemeSettingsStore(null, prefsOverride = restartedPrefs)
        assertTrue(restartedStore.persistedWasFullAutonomousOnStartup)
        assertEquals("Restart MUST converge to STANDARD", ExecutionAuthorityLevel.STANDARD, restartedStore.authorityLevel.value)
        assertTrue(restartedStore.needsFullAutonomousReconfirmation.value)

        // Explicit reconfirmation restores FULL_AUTONOMOUS and clears reconfirm flag
        assertTrue(restartedStore.setAuthorityLevel(ExecutionAuthorityLevel.FULL_AUTONOMOUS).isSuccess)
        assertEquals(ExecutionAuthorityLevel.FULL_AUTONOMOUS, restartedStore.authorityLevel.value)
        assertFalse(restartedStore.needsFullAutonomousReconfirmation.value)

        // 4. commit() failure when disabling FULL_AUTONOMOUS -> runtime STILL converges to STANDARD!
        restartedPrefs.failNextCommit.set(true)
        val disableFail = restartedStore.setAuthorityLevel(ExecutionAuthorityLevel.STANDARD)
        assertTrue(disableFail.isFailure)
        assertEquals(
            "Downgrade commit failure MUST NOT revert back to FULL_AUTONOMOUS",
            ExecutionAuthorityLevel.STANDARD,
            restartedStore.authorityLevel.value
        )
        assertNotNull(restartedStore.authorityPersistenceError.value)
    }

    @Test
    fun writeAheadLedgerFailureAndMidCleanupCrashRecovery() = runBlocking {
        val prefs = FakeSharedPreferences()
        var ledger = AutonomousGrantLedger(null, prefsOverride = prefs)
        val permStore = InMemoryPermissionStore()
        val egressStore = InMemoryCloudEgressStore()
        val notesApp = makeDiscoveredApp("paos.notes", "com.paos.notes", listOf("notes.read", "notes.write"))

        val memories = InMemoryMemoryRepository()
        assertTrue(ledger.reconcileLegacyMigrationOnStartup(false, permStore, egressStore, memories).commitSucceeded)
        // 1. Write-ahead commit failure -> MUST NOT grant in PermissionStore!
        prefs.failNextCommit.set(true)
        val failedGrant = ledger.grantEligibleFirstPartyAppPermissions(listOf(notesApp), permStore)
        assertTrue(failedGrant.persistenceFailed)
        assertEquals(0, failedGrant.newlyGrantedCount)
        assertFalse("PermissionStore must NOT be mutated when ledger commit fails", permStore.isGranted(notesApp.identity, "notes.read"))

        // 2. Normal grant succeeds only after a restart and successful verification.
        assertTrue(ledger.grantEligibleFirstPartyAppPermissions(listOf(notesApp), permStore).persistenceFailed)
        val recoveredPrefs = prefs.simulateProcessRestart()
        ledger = AutonomousGrantLedger(null, prefsOverride = recoveredPrefs)
        assertTrue(ledger.reconcileLegacyMigrationOnStartup(false, permStore, egressStore, memories).commitSucceeded)
        val okGrant = ledger.grantEligibleFirstPartyAppPermissions(listOf(notesApp), permStore)
        assertFalse(okGrant.persistenceFailed)
        assertEquals(2, okGrant.newlyGrantedCount)

        // 3. Simulate crash/exception mid-cleanup after revoking 1st permission
        var revokesBeforeCrash = 0
        ledger.onBeforeRevokeKeyForTests = {
            revokesBeforeCrash++
            if (revokesBeforeCrash == 2) throw RuntimeException("Simulated crash mid-cleanup")
        }
        val interrupted = ledger.revokeAllAutonomousGrants(permStore, egressStore, memories)
        assertFalse(interrupted.completedCleanly)
        assertEquals(1, interrupted.revokedAppPermCount)
        assertTrue("pendingCleanup must remain true after interrupted cleanup", ledger.hasPendingCleanup())

        // 4. Simulate process restart -> startup recovery resumes cleanup and revokes the remaining permission!
        val restartedLedger = AutonomousGrantLedger(null, prefsOverride = recoveredPrefs.simulateProcessRestart())
        assertTrue("Restarted ledger must still report pendingCleanup", restartedLedger.hasPendingCleanup())
        val resumed = restartedLedger.revokeAllAutonomousGrants(permStore, egressStore, memories)
        assertTrue(resumed.completedCleanly)
        assertEquals(1, resumed.revokedAppPermCount)
        assertFalse(restartedLedger.hasPendingCleanup())
        assertFalse(permStore.isGranted(notesApp.identity, "notes.read"))
        assertFalse(permStore.isGranted(notesApp.identity, "notes.write"))
    }

    // =========================================================================
    // 5. Full Autonomous Cloud Privacy: Run-Scoped Only, SENSITIVE Confirmation, Revocation Precedence
    // =========================================================================

    @Test
    fun fullAutonomousCloudPrivacy_runScopedPrivateContent_explicitSensitive_andUserRevocationsHonored() = runBlocking {
        val ledger = AutonomousGrantLedger(null, prefsOverride = FakeSharedPreferences())
        val egressStore = InMemoryCloudEgressStore()
        val routingPolicy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
        val configPrefs = FakeSharedPreferences()
        val modelConfigStore = ModelConfigStore(null, FakeSecretStore(), routingPolicy, prefsOverride = configPrefs)

        val notesTrust = AgentAppTrustRef(
            deviceId = "local",
            transportKind = "android-binder",
            principalId = "pkg=com.paos.notes;cert=testcert",
            appId = "paos.notes",
            appName = "PAOS Notes"
        )
        val privateTool = AgentCallableTool(
            trustRef = notesTrust,
            aapToolName = "notes.list",
            description = "List notes",
            inputSchema = buildJsonObject { put("type", "object") },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("notes.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )
        val sensitiveTool = AgentCallableTool(
            trustRef = notesTrust,
            aapToolName = "notes.secret",
            description = "Read secret",
            inputSchema = buildJsonObject { put("type", "object") },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("notes.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.SENSITIVE
        )
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(privateTool, sensitiveTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                if (request.aapToolName == "notes.secret") {
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("secret", "TOP_SECRET_999") })
                } else {
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("items", "PRIVATE_NOTE_123") })
                }
        }

        val memRepo = InMemoryMemoryRepository()
        val memMgr = MemoryLifecycleManager(memRepo)
        val memNormal = memMgr.createMemory(
            category = MemoryCategory.PREFERENCE,
            subject = "Tea habit",
            content = "User drinks oolong tea (MEM_NORMAL_382)",
            tags = listOf("tea", "habit")
        ).getOrThrow()
        val memRevoked = memMgr.createMemory(
            category = MemoryCategory.HABIT,
            subject = "Revoked tea detail",
            content = "Revoked memory detail (MEM_REVOKED_382)",
            tags = listOf("tea", "revoked")
        ).getOrThrow()

        LoopbackModelServer(
            listOf(
                // Turn 1: PRIVATE_CONTENT tool + normal memory under Full Autonomous (zero permanent grants!)
                chatResponseWithToolCall("tc-priv-1", "notes__list", "{}"),
                chatResponseText("Listed notes safely."),
                // Turn 2: SENSITIVE tool -> MUST prompt user (deny -> zero secret leak!)
                chatResponseWithToolCall("tc-sens-1", "notes__secret", "{}"),
                chatResponseText("Sensitive upload denied."),
                // Turn 3: After user revokeAll cloud egress -> MUST prompt user (deny -> zero private note leak!)
                chatResponseWithToolCall("tc-rev-1", "notes__list", "{}"),
                chatResponseText("Revoked egress blocked.")
            )
        ).use { server ->
            val cfg = ModelProviderConfig(
                providerName = "TestCloud",
                baseUrl = server.baseUrl,
                modelId = "gpt-test",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            modelConfigStore.saveConfig(cfg, "sk-test-382").getOrThrow()
            val fp = cfg.computeFingerprint()

            assertTrue(ledger.reconcileLegacyMigrationOnStartup(false, InMemoryPermissionStore(), egressStore, memRepo).commitSucceeded)
            // Mark memRevoked as revoked by user BEFORE chat
            ledger.recordUserMemoryCloudRevoked(memRevoked.memoryId, fp)

            val coord = SharedUiInteractionCoordinator { ExecutionAuthorityLevel.FULL_AUTONOMOUS }
            val secureExec = SecureToolExecutor(executor, coord, InMemoryPendingWriteJournal())
            val controller = AgentSessionController(
                secureToolExecutor = secureExec,
                interactionCoordinator = coord,
                modelConfigStore = modelConfigStore,
                cloudEgressStore = egressStore,
                memoryManager = memMgr,
                modelRoutingPolicy = routingPolicy,
                authorityLevelProvider = { ExecutionAuthorityLevel.FULL_AUTONOMOUS },
                autonomousGrantLedger = ledger
            )

            // --- Turn 1: PRIVATE_CONTENT + normal memory ---
            controller.sendMessage("Check my tea notes")
            controller.awaitTurnIdle(expectedMinMessages = 2)
            assertEquals(RunState.COMPLETED, controller.runStatus.value.state)
            assertTrue("PRIVATE_CONTENT should be uploaded for current run", server.capturedBodies.any { it.contains("PRIVATE_NOTE_123") })
            assertTrue("Non-revoked memory should be included for current run", server.capturedBodies.any { it.contains("MEM_NORMAL_382") })
            assertFalse("User-revoked memory MUST NEVER be uploaded under Full Autonomous", server.capturedBodies.any { it.contains("MEM_REVOKED_382") })
            assertTrue("Full Autonomous MUST NOT create permanent CloudEgressStore grant", egressStore.grants.value.isEmpty())
            assertTrue("Full Autonomous MUST NOT create permanent MemoryCloudGrant", memRepo.listAllGrants().isEmpty())

            // --- Turn 2: SENSITIVE tool MUST prompt explicitly ---
            val bodyCountBeforeSensitive = server.capturedBodies.size
            val msgsBefore2 = controller.messages.value.size
            controller.sendMessage("Read secret")
            controller.pendingEgress.awaitPrompt(5_000L)
            assertEquals(CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY, controller.pendingEgress.value!!.request.dataScope)
            controller.resolveCloudEgress(false)
            controller.awaitTurnIdle(expectedMinMessages = msgsBefore2 + 2)
            val sensBodies = server.capturedBodies.drop(bodyCountBeforeSensitive)
            assertFalse("Denied SENSITIVE payload must NEVER reach cloud", sensBodies.any { it.contains("TOP_SECRET_999") })

            // --- Turn 3: User clicks Revoke All Cloud Egress -> Full Autonomous MUST NOT bypass! ---
            ledger.recordUserCloudEgressRevokedAll()
            egressStore.revokeAll()
            val bodyCountBeforeRevoked = server.capturedBodies.size
            val msgsBefore3 = controller.messages.value.size
            controller.sendMessage("List notes again after revoke")
            controller.pendingEgress.awaitPrompt(5_000L)
            assertEquals(CloudEgressDataScope.PRIVATE_CONTENT, controller.pendingEgress.value!!.request.dataScope)
            controller.resolveCloudEgress(false)
            controller.awaitTurnIdle(expectedMinMessages = msgsBefore3 + 2)
            val revBodies = server.capturedBodies.drop(bodyCountBeforeRevoked)
            assertFalse("Revoked cloud egress must NOT be bypassed by Full Autonomous", revBodies.any { it.contains("PRIVATE_NOTE_123") })
        }
    }

    // =========================================================================
    // 6. Legacy Model Config JSON Migration (Section 5)
    // =========================================================================

    @Test
    fun legacyModelConfigMigration_handlesAllModesCorruptedJsonAndCommitFailureSafely() {
        // Case A: CLOUD stays CLOUD (no notice)
        run {
            val prefs = FakeSharedPreferences()
            prefs.edit().putString(
                LocalModelSettingsStore.KEY_CONFIG,
                """{"routingMode":"CLOUD","maxOutputTokens":1024}"""
            ).commit()
            val store = LocalModelSettingsStore(null, prefsOverride = prefs)
            val cfg = store.loadConfig()
            assertEquals(ModelRoutingMode.CLOUD, cfg.routingMode)
            assertEquals(1024, cfg.maxOutputTokens)
            assertFalse(store.pendingAutoModeMigrationNotice.value)
        }

        // Case B: LOCAL stays LOCAL (no notice)
        run {
            val prefs = FakeSharedPreferences()
            prefs.edit().putString(
                LocalModelSettingsStore.KEY_CONFIG,
                """{"routingMode":"LOCAL","backend":"GPU","maxContextTokens":4096}"""
            ).commit()
            val store = LocalModelSettingsStore(null, prefsOverride = prefs)
            val cfg = store.loadConfig()
            assertEquals(ModelRoutingMode.LOCAL, cfg.routingMode)
            assertEquals(LocalInferenceBackend.GPU, cfg.backend)
            assertEquals(4096, cfg.maxContextTokens)
            assertFalse(store.pendingAutoModeMigrationNotice.value)
        }

        // Case C: LOCAL_FIRST (with unusual whitespace, field order & legacy extra fields) -> LOCAL, preserves params
        run {
            val prefs = FakeSharedPreferences()
            prefs.edit().putString(
                LocalModelSettingsStore.KEY_CONFIG,
                """{  "maxOutputTokens" : 768 , "legacyExtra": true , "routingMode" :   "LOCAL_FIRST" , "allowCloudFallbackInLocalFirst": true , "backend" : "GPU" , "maxContextTokens" : 3072 }"""
            ).commit()
            val store = LocalModelSettingsStore(null, prefsOverride = prefs)
            val cfg = store.loadConfig()
            assertEquals(ModelRoutingMode.LOCAL, cfg.routingMode)
            assertFalse(cfg.allowCloudFallbackInLocalFirst)
            assertEquals(768, cfg.maxOutputTokens)
            assertEquals(LocalInferenceBackend.GPU, cfg.backend)
            assertEquals(3072, cfg.maxContextTokens)
            assertFalse(store.pendingAutoModeMigrationNotice.value)
            // Persisted migrated JSON is now strict LOCAL
            val persistedRaw = prefs.rawDiskMap()[LocalModelSettingsStore.KEY_CONFIG] as String
            assertTrue(persistedRaw.contains("\"routingMode\":\"LOCAL\""))
        }

        // Case D: AUTO -> LOCAL + one-time notice; dismissing & restarting never shows notice again
        run {
            val prefs = FakeSharedPreferences()
            prefs.edit().putString(
                LocalModelSettingsStore.KEY_CONFIG,
                """{"routingMode": "AUTO", "maxContextTokens": 3072}"""
            ).commit()
            val store1 = LocalModelSettingsStore(null, prefsOverride = prefs)
            val cfg1 = store1.loadConfig()
            assertEquals(ModelRoutingMode.LOCAL, cfg1.routingMode)
            assertEquals(3072, cfg1.maxContextTokens)
            assertTrue("AUTO migration must trigger one-time notice", store1.pendingAutoModeMigrationNotice.value)

            // Dismiss notice & restart -> notice stays false, config stays LOCAL
            assertTrue(store1.dismissAutoModeMigrationNotice())
            assertFalse(store1.pendingAutoModeMigrationNotice.value)
            val store2 = LocalModelSettingsStore(null, prefsOverride = prefs.simulateProcessRestart())
            val cfg2 = store2.loadConfig()
            assertEquals(ModelRoutingMode.LOCAL, cfg2.routingMode)
            assertFalse("Notice must ONLY show once across restarts", store2.pendingAutoModeMigrationNotice.value)
        }

        // Case E: Unknown mode -> fail-closed LOCAL (NEVER CLOUD!)
        run {
            val prefs = FakeSharedPreferences()
            prefs.edit().putString(
                LocalModelSettingsStore.KEY_CONFIG,
                """{"routingMode":"FUTURE_HYBRID_EXPERIMENTAL","maxOutputTokens":512}"""
            ).commit()
            val store = LocalModelSettingsStore(null, prefsOverride = prefs)
            val cfg = store.loadConfig()
            assertEquals(ModelRoutingMode.LOCAL, cfg.routingMode)
            assertEquals(512, cfg.maxOutputTokens)
        }

        // Case F: Corrupted JSON -> fail-closed LOCAL (NEVER CLOUD!)
        run {
            val prefs = FakeSharedPreferences()
            prefs.edit().putString(LocalModelSettingsStore.KEY_CONFIG, "{not valid json!!!").commit()
            val store = LocalModelSettingsStore(null, prefsOverride = prefs)
            val cfg = store.loadConfig()
            assertEquals(ModelRoutingMode.LOCAL, cfg.routingMode)
            assertFalse(cfg.allowCloudFallbackInLocalFirst)
        }

        // Case G: Migration commit() failure -> STILL returns strict LOCAL (NEVER CLOUD!)
        run {
            val prefs = FakeSharedPreferences()
            prefs.edit().putString(LocalModelSettingsStore.KEY_CONFIG, """{"routingMode":"AUTO"}""").commit()
            prefs.failNextCommit.set(true)
            val store = LocalModelSettingsStore(null, prefsOverride = prefs)
            val cfg = store.loadConfig()
            assertEquals(ModelRoutingMode.LOCAL, cfg.routingMode)
            assertFalse(cfg.allowCloudFallbackInLocalFirst)
        }
    }

    // =========================================================================
    // 7. Existing Approval Regression: Standard, Auto-Write, Full Autonomous, Remote, Manual Debug
    // =========================================================================

    private fun mealEntry() = buildJsonObject {
        put("currency","CNY")
        put("timeZone","UTC")
        put("ledgerVersion",1)
        put("amount","48.00")
        put("date","2024-02-29")
        put("time","12:00")
        put("timeSource","default")
        put("category","food")
        put("originalRequest","2024-02-29 午饭48元帮我记账")
    }

    @Test fun bareAmountAndUnissuedPhotoBindingCannotOpenAnApproval() = runBlocking {
        val ui = SharedUiInteractionCoordinator { ExecutionAuthorityLevel.FULL_AUTONOMOUS }
        val req = makeApprovalRequest(TrustedCallerPrincipal.localAgent().callerNamespace,SideEffect.WRITE,"expense.create")
        val photo = checkNotNull(com.paos.expense.ImageEntry.bind(
            JsonObject(mealEntry() - "originalRequest"),"a".repeat(64),false
        ))
        for (args in listOf(buildJsonObject { put("amount","48.00") },photo)) {
            assertFalse(ui.acceptsEntry(args))
            val request = req.copy(arguments=args,requireExplicitApproval=true,
                canonicalArgsHash=com.paos.protocol.CanonicalJson.sha256Hex(args))
            val receipt = kotlinx.coroutines.withTimeout(2_000L) { ui.requestApproval(request) }
            assertEquals(ApprovalDecision.REJECTED,receipt.decision)
            assertNull(ui.pendingApproval.value)
        }
    }

    @Test fun entryConfirmationCannotBeReusedOnACorrectedAmount() = runBlocking {
        val ui = SharedUiInteractionCoordinator { ExecutionAuthorityLevel.FULL_AUTONOMOUS }
        var previous: String? = null
        var hash: String? = null
        for (amount in listOf("48.00","45.00")) {
            val req = makeApprovalRequest(TrustedCallerPrincipal.localAgent().callerNamespace,SideEffect.WRITE,"expense.create")
            // The approval UI now rejects incomplete entries before displaying a prompt.
            // Exercise the same 48 -> 45 correction on a bound review, retaining all receipt checks.
            val original = mealEntry()
            val input = com.paos.expense.EntryReview.fields(original)
                .filterKeys { it in com.paos.expense.EntryReview.editable } + ("amount" to amount)
            val args = checkNotNull(com.paos.expense.EntryReview.revise(original,input,false))
            assertEquals(amount,com.paos.expense.EntryReview.fields(args)["amount"])
            assertTrue(ui.acceptsEntry(args))
            val approval = req.copy(arguments=args,canonicalArgsHash=com.paos.protocol.CanonicalJson.sha256Hex(args))
            val result = async(Dispatchers.Default) { ui.requestApproval(approval) }
            ui.pendingApproval.awaitPrompt(2_000L)
            previous?.let { ui.resolveApproval(true,it) }
            assertEquals(approval.approvalId,ui.pendingApproval.value?.request?.approvalId)
            ui.resolveApproval(true,approval.approvalId)
            ui.resolveApproval(false,approval.approvalId)
            val receipt = result.await()
            assertEquals(ApprovalDecision.APPROVED,receipt.decision)
            assertEquals(approval.canonicalArgsHash,receipt.approvedCanonicalArgsHash)
            assertTrue(hash != receipt.approvedCanonicalArgsHash)
            previous = approval.approvalId
            hash = receipt.approvedCanonicalArgsHash
        }
    }

    @Test
    fun approvalCoordinator_respectsStandardAutoWriteFullAutonomousAndIsolatesRemoteAndManualDebug() = runBlocking {
        var currentLevel = ExecutionAuthorityLevel.STANDARD
        val coord = SharedUiInteractionCoordinator { currentLevel }
        val localAgentNs = TrustedCallerPrincipal.localAgent().callerNamespace
        val manualDebugNs = TrustedCallerPrincipal.manualDebug().callerNamespace
        val remoteNs = TrustedCallerPrincipal.remoteDevice("mac-1", "Mac", "abc123").callerNamespace

        // 1. STANDARD: WRITE prompts user
        val stdWriteDeferred = async(Dispatchers.Default) {
            coord.requestApproval(makeApprovalRequest(localAgentNs, SideEffect.WRITE))
        }
        coord.pendingApproval.awaitPrompt(2_000L)
        coord.resolveApproval(false)
        assertEquals(ApprovalDecision.REJECTED, stdWriteDeferred.await().decision)

        // 2. AUTO_APPROVE_WRITES: WRITE auto-approved, DESTRUCTIVE still prompts!
        currentLevel = ExecutionAuthorityLevel.AUTO_APPROVE_WRITES
        val autoWriteReceipt = coord.requestApproval(makeApprovalRequest(localAgentNs, SideEffect.WRITE))
        assertEquals(ApprovalDecision.APPROVED, autoWriteReceipt.decision)
        assertNull(coord.pendingApproval.value)

        val autoDestrDeferred = async(Dispatchers.Default) {
            coord.requestApproval(makeApprovalRequest(localAgentNs, SideEffect.DESTRUCTIVE, "notes.delete"))
        }
        coord.pendingApproval.awaitPrompt(2_000L)
        coord.resolveApproval(false)
        assertEquals(ApprovalDecision.REJECTED, autoDestrDeferred.await().decision)

        // 3. FULL_AUTONOMOUS: local:agent:* WRITE & DESTRUCTIVE auto-approved; REMOTE & MANUAL_DEBUG STILL prompt!
        currentLevel = ExecutionAuthorityLevel.FULL_AUTONOMOUS
        assertEquals(
            ApprovalDecision.APPROVED,
            coord.requestApproval(makeApprovalRequest(localAgentNs, SideEffect.WRITE)).decision
        )
        assertEquals(
            ApprovalDecision.APPROVED,
            coord.requestApproval(makeApprovalRequest(localAgentNs, SideEffect.DESTRUCTIVE, "notes.delete")).decision
        )

        val remoteDeferred = async(Dispatchers.Default) {
            coord.requestApproval(makeApprovalRequest(remoteNs, SideEffect.WRITE))
        }
        coord.pendingApproval.awaitPrompt(2_000L)
        coord.resolveApproval(false)
        assertEquals("Remote device call MUST still require explicit approval", ApprovalDecision.REJECTED, remoteDeferred.await().decision)

        val debugDeferred = async(Dispatchers.Default) {
            coord.requestApproval(makeApprovalRequest(manualDebugNs, SideEffect.WRITE))
        }
        coord.pendingApproval.awaitPrompt(2_000L)
        coord.resolveApproval(false)
        assertEquals("Manual debug call MUST still require explicit approval", ApprovalDecision.REJECTED, debugDeferred.await().decision)
    }
}
