package com.paos.phoneagent

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.agent.core.CloudEgressDataScope
import com.paos.gateway.AppConnectionStatus
import com.paos.model.openai.ModelProviderConfig
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.PairingBundle
import com.paos.phoneagent.ui.MainActivity
import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * PAOS Phase 3 Real Bidirectional Android Emulator <-> Real macOS Desktop Gateway E2E Tests.
 *
 * Network note (Section 9 & 16):
 * - Runs over real mTLS HTTPS between the dedicated PAOS Android Emulator and the actual macOS
 *   Desktop Gateway / Mac CLI process via Android emulator host-loopback (`10.0.2.2`) and `adb forward`.
 * - Distinct from physical-phone Wi-Fi LAN verification (Criterion O), which is tracked separately.
 */
@RunWith(AndroidJUnit4::class)
class Phase3CrossDeviceE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private fun exchangeDir(app: PhoneAgentApplication): File =
        (app.getExternalFilesDir(null) ?: app.filesDir).apply { mkdirs() }

    /**
     * Step 1: Pairs the running macOS Desktop Gateway via the real Devices Compose UI
     * (verifying out-of-band SHA-256 confirmation) and exports Phone's public PairingBundle JSON
     * (backed by AndroidKeyStore EC P-256 key) so the real Mac CLI can pair with the Phone.
     */
    @Test
    fun step1PairMacViaDevicesUiAndExportPhoneBundle() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val macBundleFile = File(exchangeDir(app), "mac_bundle.json")
        assertTrue("Expected mac_bundle.json staged by e2e-verify.sh at ${macBundleFile.absolutePath}", macBundleFile.exists())
        val rawMacBundle = macBundleFile.readText().trim()
        val parsedMac = AapCodec.json.decodeFromString(PairingBundle.serializer(), rawMacBundle)
        assertTrue(parsedMac.verifyIntegrity().isSuccess)

        // Clean any prior peer with same ID
        app.deviceTrustStore.revoke(parsedMac.deviceId)
        app.devicePermissionStore.revokeAllForDevice(parsedMac.deviceId)

        // Navigate to Settings -> Device Management and verify Phone Network Server is OFF by default!
        assertFalse("Phone Network Server MUST be OFF by default", app.phoneNetworkServer.isRunning.value)
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.onNodeWithTag("header_settings_devices").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("btn_open_devices").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_open_devices").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("screen_devices").fetchSemanticsNodes().isNotEmpty()
        }

        // Open Pair Device dialog -> paste Mac Pairing Bundle JSON -> Verify Bundle -> Confirm & Pair
        composeRule.onNodeWithTag("btn_add_device").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("input_pairing_bundle_json").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("input_pairing_bundle_json").performTextReplacement(rawMacBundle)
        composeRule.onNodeWithTag("btn_verify_and_pair").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("btn_confirm_pair_fingerprint").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_confirm_pair_fingerprint").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            app.deviceTrustStore.findByDeviceId(parsedMac.deviceId) != null
        }

        // Export Phone's public Pairing Bundle JSON (endpoint = https://127.0.0.1:18444 for adb forward)
        val phoneKm = app.deviceIdentityStore.loadOrCreateKeyMaterial()
        val phoneBundle = phoneKm.toPairingBundle("https://127.0.0.1:18444")
        val outFile = File(exchangeDir(app), "phone_bundle.json")
        outFile.writeText(AapCodec.json.encodeToString(PairingBundle.serializer(), phoneBundle))
        assertFalse("Exported phone bundle must NEVER contain private key", outFile.readText().contains("PRIVATE KEY"))
    }

    /**
     * Step 2 (Scenarios B, C, D):
     * - Phone Agent discovers REAL macOS Desktop Gateway (`paos.desktop`) over real mTLS (`https://10.0.2.2:18443`).
     * - Verifies Cloud Egress policy still gates Mac data (DENY blocks Mac content from entering cloud HTTP request).
     * - Executes full Scenario C (Mac `desktop.demo.list` -> `desktop.demo.get` -> 2 approved `todo.create` -> 1 approved `notes.create`)
     *   through the SINGLE unified AgentRuntime + SecureToolExecutor (zero Mac-specific loop!).
     * - Verifies real Todo Room DB and Notes Room DB persisted the cross-device artifacts.
     * - Verifies Scenario D: when Mac becomes unreachable, local Notes & Todo continue working normally!
     */
    @Test
    fun step2PhoneAgentCallsRealMacDesktopAndExecutesCrossDeviceCrossAppScenarioC() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway
        val session = app.sessionController
        app.pendingWriteJournal.clear()

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            val apps = gateway.apps.value
            apps.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED } &&
                apps.any { it.appId == "paos.todo" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }
        val todoApp = gateway.apps.value.first { it.appId == "paos.todo" }
        runBlocking {
            app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(notesApp.identity, "notes.write", true).getOrThrow()
            app.userSetLocalAppPermission(todoApp.identity, "todo.read", true).getOrThrow()
            app.userSetLocalAppPermission(todoApp.identity, "todo.write", true).getOrThrow()
            app.userRevokeAllCloudEgress().getOrThrow()
        }
        session.startNewChat()

        val macPeer = app.deviceTrustStore.peers.value.firstOrNull { it.deviceType.name == "MAC_DESKTOP" }
            ?: error("Paired Mac peer must exist from Step 1")

        // Refresh remote Mac tools over REAL mTLS HTTPS (10.0.2.2:18443)
        val snap = runBlocking { app.compositeToolExecutor.refreshPeer(macPeer) }
        assertTrue("Expected real Mac Desktop Gateway reachable over mTLS: ${snap.statusMessage}", snap.reachable)
        val desktopApp = snap.apps.firstOrNull { it.appId == "paos.desktop" }
        assertNotNull("Expected paos.desktop discovered from real Mac Desktop Gateway", desktopApp)
        val macToolNames = desktopApp!!.tools.map { it.aapToolName }.toSet()
        assertTrue("desktop.status" in macToolNames)
        assertTrue("desktop.demo.list" in macToolNames)
        assertTrue("desktop.demo.get" in macToolNames)
        val macGrantScopeKey = desktopApp.tools.first().trustRef.grantScopeKey

        val scenario = AtomicInteger(0) // 1 = Mac cloud egress DENY check, 2 = Full Scenario C (Mac -> Todo x2 -> Notes x1)
        val turn = AtomicInteger(0)

        LoopbackMockHttpServer { _ ->
            val t = turn.incrementAndGet()
            when (scenario.get()) {
                1 -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-p3-egress","type":"function","function":{"name":"desktop__demo__get","arguments":"{\"docId\":\"project-plan\"}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Mac cloud upload was denied."}}]}"""
                }
                2 -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-p3-list","type":"function","function":{"name":"desktop__demo__list","arguments":"{}"}}]}}]}"""
                    2 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-p3-get","type":"function","function":{"name":"desktop__demo__get","arguments":"{\"docId\":\"project-plan\"}"}}]}}]}"""
                    3 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-p3-todo1","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"Phase3_Mac_Task_1\",\"description\":\"From Mac project-plan\",\"priority\":\"high\"}"}},{"id":"tc-p3-todo2","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"Phase3_Mac_Task_2\",\"description\":\"Prepare release notes\",\"priority\":\"normal\"}"}}]}}]}"""
                    4 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-p3-note","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"Phase3_Mac_Summary_Note\",\"content\":\"Extracted 2 tasks from Mac project-plan into PAOS Todo.\"}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Scenario C complete: read Mac demo docs, created 2 todos, and saved summary note."}}]}"""
                }
                else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"OK"}}]}"""
            }
        }.use { mockLlm ->
            val cfg = ModelProviderConfig(
                providerName = "Phase3MockLLM",
                baseUrl = mockLlm.baseUrl,
                modelId = "mock-phase3-gpt",
                timeoutMs = 15_000L,
                maxOutputTokens = 256,
                allowInsecureHttpForTests = true
            )
            assertTrue(app.modelConfigStore.saveConfig(cfg, "sk-phase3-mock-key").isSuccess)
            val fp = cfg.computeFingerprint()

            // === 1. Verify Cloud Egress CANNOT be bypassed for Mac remote data! ===
            // Grant Notes & Todo cloud egress, keep Mac cloud egress strictly OFF!
            runBlocking {
                app.userSetCloudEgress(notesApp.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
                app.userSetCloudEgress(todoApp.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
                app.userSetCloudEgress(todoApp.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
            }

            scenario.set(1)
            turn.set(0)
            val beforeEgressCount = mockLlm.capturedRequests.size
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Read Mac project plan")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            composeRule.waitUntil(timeoutMillis = 25_000L) {
                composeRule.onAllNodesWithTag("btn_egress_deny").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_egress_deny").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                session.messages.value.any { !it.isUser && it.text.contains("Mac cloud upload was denied") }
            }
            runBlocking { session.awaitActiveRunForTests() }
            val egressReqs = mockLlm.capturedRequests.drop(beforeEgressCount)
            assertEquals(2, egressReqs.size)
            assertFalse(
                "Mac private doc content MUST NOT enter cloud HTTP body when Mac cloud egress was denied!",
                egressReqs[1].body.contains("Verify mTLS device pairing checklist")
            )
            assertTrue(egressReqs[1].body.contains("CLOUD_EGRESS_DENIED"))

            // === 2. Full Scenario C: Mac (mTLS) -> Todo x2 (Binder) -> Notes x1 (Binder) ===
            runBlocking { app.userSetCloudEgress(macGrantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow() }
            scenario.set(2)
            turn.set(0)
            val beforeScenarioC = mockLlm.capturedRequests.size
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Read Mac dev docs, add 2 todos, and save a summary note")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // Approve Todo 1, Todo 2, and Notes 1 in real Compose UI
            val seenApprovalIds = mutableSetOf<String>()
            repeat(3) { idx ->
                try {
                    composeRule.waitUntil(timeoutMillis = 25_000L) {
                        val reqId = session.pendingApproval.value?.request?.approvalId
                        reqId != null && reqId !in seenApprovalIds &&
                            composeRule.onAllNodesWithTag("btn_approve_action").fetchSemanticsNodes().isNotEmpty()
                    }
                } catch (e: Throwable) {
                    throw AssertionError(
                        "Approval #$idx timed out! turns=${turn.get()} seen=$seenApprovalIds " +
                            "pendingApproval=${session.pendingApproval.value?.request?.aapToolName} " +
                            "pendingEgress=${session.pendingEgress.value?.request?.aapToolName} " +
                            "lastError=${session.lastError.value} " +
                            "runState=${session.runStatus.value} " +
                            "msgs=${session.messages.value.map { "${it.isUser}:${it.text.take(80)}:${it.toolRecords.map { r -> "${r.aapToolName}=${r.status}" }}" }}",
                        e
                    )
                }
                session.pendingApproval.value?.request?.approvalId?.let { seenApprovalIds.add(it) }
                composeRule.onNodeWithTag("btn_approve_action").performClick()
                composeRule.waitForIdle()
            }

            composeRule.waitUntil(timeoutMillis = 15_000L) {
                session.messages.value.any { !it.isUser && it.text.contains("Scenario C complete") }
            }

            // Verify real Mac project-plan text was actually retrieved over mTLS & passed to turn 3
            val scenarioCReqs = mockLlm.capturedRequests.drop(beforeScenarioC)
            assertTrue(
                "Expected real Mac Desktop demo content in tool output",
                scenarioCReqs.any { it.body.contains("PAOS Phase 3 Project Plan") }
            )

            // Verify real Todo Room DB & Notes Room DB contain the new records!
            runBlocking {
                val todoList = gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("limit", 50) })
                val todoTitles = todoList.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                    .map { it.jsonObject["title"]!!.jsonPrimitive.content }
                assertTrue("Expected Phase3_Mac_Task_1 in Todo Room DB", "Phase3_Mac_Task_1" in todoTitles)
                assertTrue("Expected Phase3_Mac_Task_2 in Todo Room DB", "Phase3_Mac_Task_2" in todoTitles)

                val notesList = gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 50) })
                val noteTitles = notesList.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                    .map { it.jsonObject["title"]!!.jsonPrimitive.content }
                assertTrue("Expected Phase3_Mac_Summary_Note in Notes Room DB", "Phase3_Mac_Summary_Note" in noteTitles)
            }

            // === 3. Scenario D: Paired Mac offline MUST NOT break local Notes & Todo! ===
            val originalEndpoint = macPeer.endpointUrl
            app.deviceTrustStore.updateEndpoint(macPeer.deviceId, "https://127.0.0.1:19999")
            runBlocking {
                val toolsWhileMacOffline = app.compositeToolExecutor.listAuthorizedTools()
                assertTrue(toolsWhileMacOffline.any { it.trustRef.appId == "paos.notes" })
                assertTrue(toolsWhileMacOffline.any { it.trustRef.appId == "paos.todo" })
                assertTrue(toolsWhileMacOffline.none { it.trustRef.appId == "paos.desktop" })
            }
            // Restore real Mac endpoint
            app.deviceTrustStore.updateEndpoint(macPeer.deviceId, originalEndpoint)

            app.modelConfigStore.clearAll()
        }
    }

    /**
     * Step 3 (Scenario A):
     * - Starts the REAL Phone Gateway mTLS HTTPS server on 127.0.0.1:18444 (reached by host Mac CLI via `adb forward`).
     * - Grants the paired Mac Layer 2 + Layer 3 permissions for Notes & Todo.
     * - Signals readiness via `phone_server_ready` file so `e2e-verify.sh` drives REAL Mac CLI calls.
     * - Automatically taps Approve on the live on-phone `dialog_approval` modal when Mac CLI calls `todo.create`.
     * - After host signals `mac_cli_phase1_done`, revokes/unpairs Mac so host verifies immediate revocation rejection!
     */
    @Test
    fun step3ServePhoneNetworkForRealMacCliWithLiveApprovalAndRevocation() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway
        val dir = exchangeDir(app)
        val readyFile = File(dir, "phone_server_ready").apply { delete() }
        val donePhase1File = File(dir, "mac_cli_phase1_done").apply { delete() }
        val revokedReadyFile = File(dir, "phone_revoked_ready").apply { delete() }
        val doneAllFile = File(dir, "mac_cli_all_done").apply { delete() }

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            val apps = gateway.apps.value
            apps.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED } &&
                apps.any { it.appId == "paos.todo" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }
        val todoApp = gateway.apps.value.first { it.appId == "paos.todo" }
        runBlocking {
            app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(notesApp.identity, "notes.write", true).getOrThrow()
            app.userSetLocalAppPermission(todoApp.identity, "todo.read", true).getOrThrow()
            app.userSetLocalAppPermission(todoApp.identity, "todo.write", true).getOrThrow()
        }

        val macPeer = app.deviceTrustStore.peers.value.firstOrNull { it.deviceType.name == "MAC_DESKTOP" }
        assertNotNull("Paired Mac peer must exist", macPeer)
        val macId = macPeer!!.deviceId

        // Grant Layer 2 & Layer 3 permissions for Mac on Notes & Todo with full v2 identity binding
        val phoneDevId = app.deviceIdentityStore.loadOrCreateKeyMaterial().identity.deviceId
        val macCert = macPeer.certSha256
        notesApp.tools.filter { it.name in setOf("notes.list", "notes.get", "notes.create") }.forEach { tool ->
            app.devicePermissionStore.grantTool(
                peerDeviceId = macId,
                appId = "paos.notes",
                toolName = tool.name,
                peerCertSha256 = macCert,
                targetAppScopeKey = notesApp.identity.grantScopeKey,
                toolDefinitionHash = com.paos.network.ToolDefinitionDigest.compute(tool),
                targetDeviceId = phoneDevId
            )
        }
        todoApp.tools.filter { it.name in setOf("todo.list", "todo.get", "todo.create", "todo.complete") }.forEach { tool ->
            app.devicePermissionStore.grantTool(
                peerDeviceId = macId,
                appId = "paos.todo",
                toolName = tool.name,
                peerCertSha256 = macCert,
                targetAppScopeKey = todoApp.identity.grantScopeKey,
                toolDefinitionHash = com.paos.network.ToolDefinitionDigest.compute(tool),
                targetDeviceId = phoneDevId
            )
        }
        app.devicePermissionStore.grantDataEgress(macId, "paos.notes", DataClassification.METADATA, macCert, notesApp.identity.grantScopeKey, phoneDevId)
        app.devicePermissionStore.grantDataEgress(macId, "paos.notes", DataClassification.PRIVATE_CONTENT, macCert, notesApp.identity.grantScopeKey, phoneDevId)
        app.devicePermissionStore.grantDataEgress(macId, "paos.todo", DataClassification.METADATA, macCert, todoApp.identity.grantScopeKey, phoneDevId)
        app.devicePermissionStore.grantDataEgress(macId, "paos.todo", DataClassification.PRIVATE_CONTENT, macCert, todoApp.identity.grantScopeKey, phoneDevId)

        val boundPort = app.phoneNetworkServer.start("127.0.0.1", 18444)
        assertEquals(18444, boundPort)
        assertTrue(app.phoneNetworkServer.isRunning.value)

        try {
            readyFile.writeText("READY:$boundPort:$macId")

            // Watch for incoming Mac write approval modal in real Compose UI until host writes mac_cli_phase1_done
            val deadline1 = System.currentTimeMillis() + 60_000L
            var approvedRemoteWrites = 0
            while (!donePhase1File.exists() && System.currentTimeMillis() < deadline1) {
                val approveButtons = composeRule.onAllNodesWithTag("btn_approve_action").fetchSemanticsNodes()
                if (approveButtons.isNotEmpty()) {
                    // Verify caller origin is displayed on the remote approval modal
                    assertTrue(
                        "Remote approval modal should show caller device name",
                        composeRule.onAllNodesWithText(macPeer.deviceName, substring = true).fetchSemanticsNodes().isNotEmpty()
                    )
                    composeRule.onNodeWithTag("btn_approve_action").performClick()
                    approvedRemoteWrites++
                    composeRule.waitForIdle()
                }
                Thread.sleep(150L)
            }
            assertTrue("Timed out waiting for host Mac CLI phase 1 completion", donePhase1File.exists())
            assertTrue("Expected at least 1 remote Mac write approved via Phone UI", approvedRemoteWrites >= 1)

            // Revoke Mac pairing on Phone -> signal host to verify immediate rejection!
            assertTrue(app.deviceTrustStore.revoke(macId))
            app.devicePermissionStore.revokeAllForDevice(macId)
            revokedReadyFile.writeText("REVOKED:$macId")

            val deadline2 = System.currentTimeMillis() + 30_000L
            while (!doneAllFile.exists() && System.currentTimeMillis() < deadline2) {
                Thread.sleep(150L)
            }
            assertTrue("Timed out waiting for host Mac CLI revocation verification", doneAllFile.exists())
        } finally {
            app.phoneNetworkServer.stop()
            assertFalse(app.phoneNetworkServer.isRunning.value)
        }
    }
}
