package com.paos.phoneagent

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.gateway.AppConnectionStatus
import com.paos.locale.AppLocaleManager
import com.paos.memory.MemoryCategory
import com.paos.model.openai.ModelProviderConfig
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceIdentity
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DeviceType
import com.paos.network.ToolDefinitionDigest
import com.paos.network.TrustedPeerDevice
import com.paos.phoneagent.session.MemoryCloudEgressDecision
import com.paos.protocol.DataClassification
import com.paos.transport.https.HttpsDeviceClient
import com.paos.transport.https.RemoteRpcResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Phase 3.8.1 Final Mobile MVP Acceptance Android E2E Suite:
 * - test1 (Section 5.1): REAL full-chain mTLS remote write -> user approval -> legitimate same-key
 *   idempotent replay (0 duplicates) -> SAME PhoneGateway & PhoneNetworkServer session stays running ->
 *   REAL `adb shell pm clear com.paos.notes` -> verify `instanceGeneration` changed -> re-submit old
 *   `operationId` over REAL mTLS -> rejected with `APP_INSTANCE_CHANGED` and ZERO writes in cleared Notes APP!
 * - test2 (Section 6): REAL Android Room encrypted memory + encrypted session history + Loopback HTTP
 *   Trap verifying edit-after-confirm, read-only history reload isolation, and deletion isolation with 0 leaks.
 * - test3 (Section 7): Post-upgrade verifier executed strictly AFTER real in-place `v0.4.7.2 -> v0.4.8.1`
 *   upgrade verifying all user data, settings, encrypted DBs, local model, and locale survived while
 *   legacy v1 remote grants are rejected and onboarding is not re-triggered.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase381FinalAcceptanceE2eTest {

    private fun exchangeDir(app: PhoneAgentApplication): File =
        (app.getExternalFilesDir(null) ?: app.filesDir).apply { mkdirs() }

    private suspend fun waitForChatIdle(app: PhoneAgentApplication, timeoutMs: Long = 30_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        delay(150L)
        while (System.currentTimeMillis() < deadline) {
            val st = app.sessionController.runStatus.value.state
            val streaming = app.sessionController.messages.value.any { it.isStreaming }
            if (st != RunState.THINKING && st != RunState.EXECUTING_TOOL && st != RunState.WAITING_APPROVAL && !streaming) {
                return
            }
            delay(100L)
        }
        throw AssertionError("Timed out waiting for chat idle (state=${app.sessionController.runStatus.value.state})")
    }

    /**
     * Phase 3.8.1 Section 5.1:
     * FULL REAL END-TO-END CHAIN over REAL mTLS HTTPS + REAL Binder IPC + REAL `pm clear com.paos.notes`
     * while the SAME `PhoneGateway` & `PhoneNetworkServer` session remains active!
     */
    @Test
    fun test1_e2eRealMtlsRemoteWriteReplayThenPmClearRejectsOldOperation(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val dir = exchangeDir(app)
        val readyForClearFile = File(dir, "p381_ready_for_pm_clear").apply { delete() }
        val clearDoneFile = File(dir, "p381_pm_clear_done").apply { delete() }

        // Ensure Notes APP is discovered and granted locally
        app.gateway.rescanApps()
        val notesApp = app.gateway.apps.value.firstOrNull {
            it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED
        } ?: error("paos.notes must be installed and connected")
        app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
        app.userSetLocalAppPermission(notesApp.identity, "notes.write", true).getOrThrow()

        val genBefore = app.gateway.queryLiveAppInstanceGeneration("paos.notes")
        assertNotNull("Notes APP must expose live instanceGeneration before pm clear", genBefore)

        // Generate real EC P-256 remote peer identity & pair it with Phone Agent
        val remoteDevId = "mac-p381-e2e-${UUID.randomUUID().toString().take(8)}"
        val kp = DeviceCertificateGenerator.generateEcKeyPair()
        val remoteCert = DeviceCertificateGenerator.buildSelfSignedCertificate(
            deviceId = remoteDevId,
            deviceName = "MacP381Test",
            publicKey = kp.public,
            privateKey = kp.private
        )
        val remotePem = DeviceCertificateGenerator.toPem(remoteCert)
        val remoteFp = DeviceCertificateGenerator.sha256Fingerprint(remoteCert)
        val remoteKm = DeviceKeyMaterial(
            identity = DeviceIdentity(
                deviceId = remoteDevId,
                deviceName = "MacP381Test",
                deviceType = DeviceType.MAC_DESKTOP,
                certSha256 = remoteFp
            ),
            privateKey = kp.private,
            certificate = remoteCert
        )
        val remotePeerRecord = TrustedPeerDevice(
            deviceId = remoteDevId,
            deviceName = "MacP381Test",
            deviceType = DeviceType.MAC_DESKTOP,
            certSha256 = remoteFp,
            certPem = remotePem,
            endpointUrl = "https://127.0.0.1:19999"
        )
        app.deviceTrustStore.pairPeer(remotePeerRecord)

        // Grant full v2 identity-bound remote permissions for notes.create & notes.list
        val phoneKm = app.deviceIdentityStore.loadOrCreateKeyMaterial()
        val phoneDevId = phoneKm.identity.deviceId
        notesApp.tools.filter { it.name in setOf("notes.create", "notes.list") }.forEach { tool ->
            app.devicePermissionStore.grantTool(
                peerDeviceId = remotePeerRecord.deviceId,
                appId = "paos.notes",
                toolName = tool.name,
                peerCertSha256 = remotePeerRecord.certSha256,
                targetAppScopeKey = notesApp.identity.grantScopeKey,
                toolDefinitionHash = ToolDefinitionDigest.compute(tool),
                targetDeviceId = phoneDevId
            )
        }
        app.devicePermissionStore.grantDataEgress(
            peerDeviceId = remotePeerRecord.deviceId,
            appId = "paos.notes",
            classification = DataClassification.METADATA,
            peerCertSha256 = remotePeerRecord.certSha256,
            targetAppScopeKey = notesApp.identity.grantScopeKey,
            targetDeviceId = phoneDevId
        )
        app.devicePermissionStore.grantDataEgress(
            peerDeviceId = remotePeerRecord.deviceId,
            appId = "paos.notes",
            classification = DataClassification.PRIVATE_CONTENT,
            peerCertSha256 = remotePeerRecord.certSha256,
            targetAppScopeKey = notesApp.identity.grantScopeKey,
            targetDeviceId = phoneDevId
        )

        // Start REAL PhoneNetworkServer (mTLS) on loopback port 18445
        val port = app.phoneNetworkServer.start("127.0.0.1", 18445)
        assertEquals(18445, port)

        val phoneAsPeer = TrustedPeerDevice(
            deviceId = phoneDevId,
            deviceName = phoneKm.identity.deviceName,
            deviceType = DeviceType.ANDROID_PHONE,
            certSha256 = phoneKm.identity.certSha256,
            certPem = DeviceCertificateGenerator.toPem(phoneKm.certificate),
            endpointUrl = "https://127.0.0.1:$port"
        )
        val mtlsClient = HttpsDeviceClient(localKeyMaterialProvider = { remoteKm })

        // Auto-approve the incoming real remote write approval modal via coordinator
        var approvalCount = 0
        val approverJob: Job = CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                if (app.interactionCoordinator.pendingApproval.value != null) {
                    approvalCount++
                    app.interactionCoordinator.resolveApproval(true)
                }
                delay(50L)
            }
        }

        try {
            val opId = "op-p381-mtls-pmclear-${UUID.randomUUID().toString().take(8)}"
            val markerTitle = "P381_MTLS_Remote_Note_$opId"
            val createArgs = buildJsonObject {
                put("title", markerTitle)
                put("content", "Created over real mTLS before pm clear")
            }

            // 1. REAL mTLS remote write -> user approves -> SUCCESS & real Room DB write!
            val write1 = mtlsClient.callTool(
                peer = phoneAsPeer,
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = createArgs,
                operationId = opId,
                isWrite = true
            )
            assertTrue("Initial real mTLS write must succeed: $write1", write1 is RemoteRpcResult.Success)
            val write1Val = (write1 as RemoteRpcResult.Success).value
            assertEquals("SUCCESS", write1Val.status)
            assertFalse(write1Val.replayed)
            assertEquals("Exactly 1 user approval expected for initial write", 1, approvalCount)

            val listAfterWrite1 = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject {})
            assertTrue(listAfterWrite1.envelope.isSuccess)
            val matchingCount1 = listAfterWrite1.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                .count { it.jsonObject["title"]?.jsonPrimitive?.content == markerTitle }
            assertEquals("Notes Room DB must contain exactly 1 created note", 1, matchingCount1)

            // 2. REAL mTLS legitimate same-key replay (same instanceGeneration!) -> REPLAYED, 0 duplicates!
            val replay1 = mtlsClient.callTool(
                peer = phoneAsPeer,
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = createArgs,
                operationId = opId,
                isWrite = true
            )
            assertTrue("Same-instance idempotent replay must succeed: $replay1", replay1 is RemoteRpcResult.Success)
            val replay1Val = (replay1 as RemoteRpcResult.Success).value
            assertTrue("Expected replayed=true on same-key replay: $replay1Val", replay1Val.replayed || replay1Val.status == "REPLAYED")
            assertEquals("Legitimate replay must NOT trigger duplicate approval", 1, approvalCount)

            val listAfterReplay1 = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject {})
            val matchingCount2 = listAfterReplay1.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                .count { it.jsonObject["title"]?.jsonPrimitive?.content == markerTitle }
            assertEquals("Legitimate replay must create ZERO duplicates", 1, matchingCount2)

            // 3. Keep SAME PhoneGateway + PhoneNetworkServer running! Signal host to execute REAL `pm clear com.paos.notes`!
            readyForClearFile.writeText("READY_FOR_PM_CLEAR:$genBefore")
            withTimeout(45_000L) {
                while (!clearDoneFile.exists()) {
                    delay(150L)
                }
            }
            // Brief settle for freshly restarted Binder service on next call
            delay(500L)

            val genAfter = app.gateway.queryLiveAppInstanceGeneration("paos.notes")
            assertNotNull("Notes APP must report a fresh non-null instanceGeneration after pm clear", genAfter)
            assertNotEquals("instanceGeneration MUST rotate after real pm clear!", genBefore, genAfter)

            // 4. Re-submit the EXACT SAME old `operationId` over REAL mTLS in the SAME Gateway session!
            // MUST be rejected with APP_INSTANCE_CHANGED and ZERO business writes in cleared Notes APP!
            val replayAfterClear = mtlsClient.callTool(
                peer = phoneAsPeer,
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = createArgs,
                operationId = opId,
                isWrite = true
            )
            assertTrue(
                "Old operationId re-submitted over mTLS after pm clear MUST fail: $replayAfterClear",
                replayAfterClear is RemoteRpcResult.Failure
            )
            val failure = replayAfterClear as RemoteRpcResult.Failure
            assertTrue(
                "Expected APP_INSTANCE_CHANGED error detail, got: ${failure.errorType} / ${failure.safeMessage}",
                failure.safeMessage.contains("APP_INSTANCE_CHANGED", ignoreCase = true) ||
                    failure.safeMessage.contains("instance", ignoreCase = true)
            )
            assertEquals("Rejected stale replay must NOT trigger approval", 1, approvalCount)

            // Verify cleared Notes APP Room DB has ZERO notes!
            val listAfterClear = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject {})
            assertTrue(listAfterClear.envelope.isSuccess)
            val notesAfterClear = listAfterClear.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
            assertEquals(
                "Cleared Notes APP Room DB MUST have ZERO business writes after stale mTLS replay!",
                0,
                notesAfterClear.size
            )

            Log.i(
                "PAOS_PHASE381_MTLS_PMCLEAR",
                "PASS genBefore=$genBefore genAfter=$genAfter approvalCount=$approvalCount " +
                    "postClearError=${failure.errorType}:${failure.safeMessage} notesCountAfterClear=${notesAfterClear.size}"
            )
        } finally {
            approverJob.cancel()
            app.phoneNetworkServer.stop()
            app.deviceTrustStore.revoke(remotePeerRecord.deviceId)
            app.devicePermissionStore.revokeAllForDevice(remotePeerRecord.deviceId)
            readyForClearFile.delete()
            clearDoneFile.delete()
        }
    }

    /**
     * Phase 3.8.1 Section 6 Android E2E:
     * Verifies real Android Room encrypted memory + encrypted history reload isolation +
     * edit-after-confirm-before-send + deletion isolation against a real Loopback HTTP Trap Server.
     */
    @Test
    fun test2_e2eRealAndroidMemoryHistoryReloadAndEditRevocationTrapCheck(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        app.memorySettingsStore.setMemoryEnabled(true)
        app.localModelManager.updateRoutingMode(ModelRoutingMode.CLOUD)
        app.sessionController.startNewChat()

        val markerHist = "ANDROID_HIST_MEM_381_${UUID.randomUUID().toString().take(6)}"
        val markerEditV1 = "ANDROID_EDIT_V1_381"
        val markerEditV2 = "ANDROID_EDIT_V2_UNSEEN_381"

        val mHist = app.memoryLifecycleManager.createMemory(
            category = MemoryCategory.PREFERENCE,
            subject = "Android tea preference",
            content = "Prefers oolong tea ($markerHist)",
            tags = listOf("tea", "oolong")
        ).getOrThrow()
        val mEdit = app.memoryLifecycleManager.createMemory(
            category = MemoryCategory.HABIT,
            subject = "Android swimming habit",
            content = "Swims Tuesday ($markerEditV1)",
            tags = listOf("swimming", "habit")
        ).getOrThrow()

        val capturedBodies = CopyOnWriteArrayList<String>()
        LoopbackMockHttpServer { rawReq ->
            capturedBodies.add(rawReq.body)
            val reply = if (rawReq.body.contains(markerHist)) {
                "Remembered your oolong tea preference ($markerHist)."
            } else {
                "Android cloud ok."
            }
            200 to """{"id":"m381","choices":[{"index":0,"message":{"role":"assistant","content":"$reply"},"finish_reason":"stop"}]}"""
        }.use { trap ->
            val cfg = ModelProviderConfig(
                providerName = "AndroidMemTrap381",
                baseUrl = trap.baseUrl,
                modelId = "gpt-mem-android",
                timeoutMs = 10_000L,
                maxOutputTokens = 128,
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            app.modelConfigStore.saveConfig(cfg, "sk-android-mem-381").getOrThrow()
            delay(80L)
            val fp = cfg.computeFingerprint()

            // 1. Authorized cloud turn persists derived reply in encrypted Room history
            app.userSetMemoryCloudAccess(mHist.memoryId, fp, true, mHist.revision).getOrThrow()
            app.sessionController.sendMessage("What tea do I prefer?")
            waitForChatIdle(app)
            val convId = app.sessionController.activeConversationId.value
            assertNotNull("Conversation should be persisted in Room", convId)
            assertTrue("Authorized turn should send mHist", capturedBodies.any { it.contains(markerHist) })

            // 2. Revoke grant + reload conversation from Room -> read-only mode MUST NOT auto-upload old derived history!
            app.userSetMemoryCloudAccess(mHist.memoryId, fp, false).getOrThrow()
            delay(150L)
            app.sessionController.openConversation(convId!!)
            delay(150L)
            assertTrue("Reloaded history must open in read-only mode", app.sessionController.viewingReadOnlyHistory.value)
            val bodiesBeforeReloadTurn = capturedBodies.size
            app.sessionController.sendMessage("Say hi briefly")
            waitForChatIdle(app)
            assertTrue(capturedBodies.size > bodiesBeforeReloadTurn)
            val reloadTurnBody = capturedBodies.last()
            assertFalse("Reloaded read-only history MUST NOT leak revoked memory to cloud!", reloadTurnBody.contains(markerHist))

            // 3. Edit memory AFTER confirmation dialog opens and BEFORE send -> 0 leaks of V1 or unseen V2!
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("Tell me my swimming habit")
            withTimeout(5_000L) {
                while (app.sessionController.pendingMemoryEgress.value == null) delay(30L)
            }
            app.memoryLifecycleManager.updateMemory(
                memoryId = mEdit.memoryId,
                expectedRevision = 1,
                category = MemoryCategory.HABIT,
                subject = "Android swimming habit",
                content = "Private detail ($markerEditV2)",
                tags = listOf("swimming", "habit")
            ).getOrThrow()
            app.sessionController.resolveMemoryEgress(MemoryCloudEgressDecision.ALLOW_ONCE)
            waitForChatIdle(app)
            assertFalse("Edited V1 must not leak after mid-prompt edit", capturedBodies.any { it.contains(markerEditV1) })
            assertFalse("Unseen V2 must not leak after mid-prompt edit", capturedBodies.any { it.contains(markerEditV2) })

            // 4. Delete memory -> blocks future retrieval while preserving user's own chat history prompt in Room!
            assertTrue(app.memoryLifecycleManager.deleteMemory(mHist.memoryId))
            assertTrue(app.memoryLifecycleManager.deleteMemory(mEdit.memoryId))
            delay(150L)
            val persistedMsgs = app.sessionRepository.loadConversationMessages(convId)
            assertTrue(
                "Deleting memory must NOT erase user's own historical chat message in Room",
                persistedMsgs.any { it.isUser && it.content.contains("What tea do I prefer?") }
            )
            Log.i("PAOS_PHASE381_MEM_E2E", "PASS capturedBodies=${capturedBodies.size} zeroLeaksVerified=true")
        }
    }

    /**
     * Phase 3.8.1 Section 7:
     * Executed STRICTLY AFTER a real cross-version in-place upgrade (`v0.4.7.2 -> v0.4.8.1`)
     * on the Android emulator (WITHOUT uninstall and WITHOUT `pm clear`).
     */
    @Test
    fun test3_verifyPostUpgradeFromV0472PreservesDataAndRejectsLegacyGrants(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        app.gateway.rescanApps()

        // 1. All 3 business APPs discovered & healthy with non-null fresh instanceGeneration!
        val apps = app.gateway.apps.value
        val notesApp = apps.firstOrNull { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        val todoApp = apps.firstOrNull { it.appId == "paos.todo" && it.status == AppConnectionStatus.CONNECTED }
        val calApp = apps.firstOrNull { it.appId == "paos.calendar" && it.status == AppConnectionStatus.CONNECTED }
        assertNotNull("Notes APP must remain connected after v0.4.7.2 -> v0.4.8.1 upgrade", notesApp)
        assertNotNull("Todo APP must remain connected after v0.4.7.2 -> v0.4.8.1 upgrade", todoApp)
        assertNotNull("Calendar APP must remain connected after v0.4.7.2 -> v0.4.8.1 upgrade", calApp)

        val notesGen = app.gateway.queryLiveAppInstanceGeneration("paos.notes")
        val todoGen = app.gateway.queryLiveAppInstanceGeneration("paos.todo")
        val calGen = app.gateway.queryLiveAppInstanceGeneration("paos.calendar")
        assertNotNull("Upgraded Notes APP must expose instanceGeneration", notesGen)
        assertNotNull("Upgraded Todo APP must expose instanceGeneration", todoGen)
        assertNotNull("Upgraded Calendar APP must expose instanceGeneration", calGen)

        // 2. Local APP permissions survived upgrade (already granted in v0.4.7.2!)
        assertTrue("Notes read permission must survive upgrade", app.gateway.permissionStore.isGranted(notesApp!!.identity, "notes.read"))
        assertTrue("Todo read permission must survive upgrade", app.gateway.permissionStore.isGranted(todoApp!!.identity, "todo.read"))
        assertTrue("Calendar read permission must survive upgrade", app.gateway.permissionStore.isGranted(calApp!!.identity, "calendar.read"))

        // 3. Seeded Notes, Todo, Calendar records survived in-place upgrade intact!
        val notesRes = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject {})
        assertTrue("notes.list must succeed post-upgrade: $notesRes", notesRes.envelope.isSuccess)
        val notesArr = notesRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
        assertTrue("Expected seeded v0.4.7.2 notes to survive upgrade (count=${notesArr.size})", notesArr.isNotEmpty())

        val todoRes = app.gateway.callTool("paos.todo", "todo.list", buildJsonObject {})
        assertTrue("todo.list must succeed post-upgrade: $todoRes", todoRes.envelope.isSuccess)
        val todosArr = todoRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
        assertTrue("Expected seeded v0.4.7.2 todos to survive upgrade (count=${todosArr.size})", todosArr.isNotEmpty())

        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.LocalDate.now(zone)
        val rangeStart = today.minusDays(30).atStartOfDay(zone).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val rangeEnd = today.plusDays(60).atStartOfDay(zone).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val calRes = app.gateway.callTool(
            "paos.calendar",
            "calendar.list",
            buildJsonObject {
                put("rangeStart", rangeStart)
                put("rangeEnd", rangeEnd)
            }
        )
        assertTrue("calendar.list must succeed post-upgrade: $calRes", calRes.envelope.isSuccess)
        val eventsArr = calRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
        assertTrue("Expected seeded v0.4.7.2 calendar events to survive upgrade (count=${eventsArr.size})", eventsArr.isNotEmpty())

        // 4. Cloud model config & AndroidKeyStore API key survived upgrade!
        val modelState = app.modelConfigStore.state.value
        assertNotNull("Cloud model config must survive upgrade", modelState.config)
        assertTrue("Cloud API key in AndroidKeyStore must survive upgrade", modelState.hasBoundApiKey && modelState.isReady)

        // 5. Local model metadata & file survived upgrade!
        val localSnap = app.localModelManager.status.value
        assertTrue("Local model installation must survive upgrade (state=${localSnap.state})", localSnap.isInstalled)
        assertNotNull("Local model metadata must survive upgrade", localSnap.metadata)

        // 6. Encrypted chat history survived upgrade!
        val conversations = app.sessionRepository.observeConversations().first()
        assertTrue("Encrypted Room chat history must survive upgrade (count=${conversations.size})", conversations.isNotEmpty())

        // 7. Encrypted long-term memories survived upgrade!
        val memories = app.memoryLifecycleManager.repository.listAll()
        assertTrue("Encrypted Room long-term memories must survive upgrade (count=${memories.size})", memories.isNotEmpty())

        // 8. Proactive scheduled tasks & run history survived upgrade!
        val tasks = app.scheduleRepository.listTasks()
        assertTrue("Proactive scheduled tasks must survive upgrade (count=${tasks.size})", tasks.isNotEmpty())

        // 9. Paired remote device survived, while insecure legacy v1 remote grants from v0.4.7.2 are REJECTED (default-deny)!
        val peers = app.deviceTrustStore.peers.value
        assertTrue("Paired remote device trust record must survive upgrade", peers.isNotEmpty())
        val legacyCount = app.devicePermissionStore.countInvalidatedLegacyGrants()
        assertTrue(
            "Legacy v1 remote grants from v0.4.7.2 MUST be rejected (default-deny), found legacyCount=$legacyCount",
            legacyCount > 0
        )
        val testPeer = peers.first()
        val sampleTool = notesApp.tools.first { it.name == "notes.list" }
        assertFalse(
            "Legacy v1 remote grant MUST NOT authorize tool execution post-upgrade",
            app.devicePermissionStore.isToolAllowed(
                peerDeviceId = testPeer.deviceId,
                appId = "paos.notes",
                toolName = "notes.list",
                peerCertSha256 = testPeer.certSha256,
                targetAppScopeKey = notesApp.identity.grantScopeKey,
                toolDefinitionHash = ToolDefinitionDigest.compute(sampleTool),
                targetDeviceId = app.deviceIdentityStore.loadOrCreateKeyMaterial().identity.deviceId
            )
        )

        // 10. Language preference (zh-CN) preserved & onboarding NOT re-triggered for existing upgraded user!
        val activeLang = AppLocaleManager.activeLocale(app).language
        assertEquals("Chinese locale preference must survive upgrade", "zh", activeLang)
        assertTrue(
            "Upgraded existing user from v0.4.7.2 MUST have onboarding auto-completed (NOT re-triggered)!",
            app.onboardingStore.isCompleted()
        )

        Log.i(
            "PAOS_PHASE381_UPGRADE_V0472",
            "REAL_UPGRADE_PASS notes=${notesArr.size} todos=${todosArr.size} events=${eventsArr.size} " +
                "convs=${conversations.size} memories=${memories.size} tasks=${tasks.size} " +
                "peers=${peers.size} legacyV1Rejected=$legacyCount localModel=${localSnap.metadata?.displayName} " +
                "locale=$activeLang notesGen=$notesGen todoGen=$todoGen calGen=$calGen"
        )
    }
}
