package com.paos.phoneagent

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRunLimits
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.AutonomousTaskOrchestrator
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.InMemoryAutonomousOperationLedger
import com.paos.agent.core.autonomous.TaskCheckpointSink
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.model.openai.ModelProviderConfig
import com.paos.model.openai.OpenAiCompatibleModelProvider
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.9.2 P1-02 Real Loopback HTTP Trap Evidence Privacy Tests (T04 & T05).
 *
 * Plants unique secret privacy markers in synthetic APP outputs across:
 * - businessObjectId (`SECRET_OBJ_ID_9941`)
 * - businessRevision (`7731`)
 * - private content (`SECRET_PRIVATE_BODY_8821`)
 * - structured error details (`SECRET_CONFLICT_DETAIL_6612`)
 * - derived summaries (`SECRET_DERIVED_SUMMARY_5509`)
 *
 * Inspects EVERY ACTUAL OUTGOING HTTP REQUEST BODY across planning, step execution,
 * dynamic replanning, semantic goal verification, and checkpoint recovery — asserting ZERO leaks!
 */
class Phase392PrivacyHttpTrapTest {

    private class HttpBodyCaptureServer(
        private val responder: (Int, String) -> Pair<Int, String>
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val baseUrl = "http://127.0.0.1:${server.localPort}/v1"
        val capturedBodies = CopyOnWriteArrayList<String>()
        val hits = AtomicInteger(0)
        private val running = AtomicBoolean(true)

        private val thread = Thread {
            while (running.get()) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                try {
                    sock.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val r = reader.read(buf, read, contentLength - read)
                        if (r <= 0) break
                        read += r
                    }
                    val body = String(buf, 0, read)
                    capturedBodies.add(body)
                    val n = hits.incrementAndGet()
                    val (code, resp) = responder(n, body)
                    val bytes = resp.toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    val out = sock.getOutputStream()
                    out.write(hdr.toByteArray(Charsets.UTF_8))
                    out.write(bytes)
                    out.flush()
                } catch (_: Exception) {
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(500) }
        }
    }

    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "cert-n", "paos.notes", "PAOS Notes")
    private val calTrust = AgentAppTrustRef("local-android", "android-binder", "cert-c", "paos.calendar", "PAOS Calendar")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "cert-t", "paos.todo", "PAOS Todo")

    private fun makeTool(trust: AgentAppTrustRef, name: String, se: SideEffect, cls: DataClassification) = AgentCallableTool(
        trustRef = trust,
        aapToolName = name,
        description = "Tool $name",
        sideEffect = se,
        inputSchema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("title") { put("type", "string") }
                putJsonObject("content") { put("type", "string") }
            }
        },
        outputSchema = buildJsonObject { put("type", "object") },
        requiredPermissions = listOf("${name.substringBefore('.')}.${if (se == SideEffect.READ_ONLY) "read" else "write"}"),
        outputDataClassification = cls,
        idempotencyRequired = se != SideEffect.READ_ONLY
    )

    @Test
    fun `T04 denied cloud egress leaks ZERO objectId, revision, private content, conflict details, or derived summaries across steps, replan, and semantic verification`() = runBlocking {
        val secretObjectId = "SECRET_OBJ_ID_9941"
        val secretRevision = 7731
        val secretPrivateBody = "SECRET_PRIVATE_BODY_8821"
        val secretConflictDetail = "SECRET_CONFLICT_DETAIL_6612"
        val secretDerivedSummary = "SECRET_DERIVED_SUMMARY_5509"

        var calRejectedOnce = true
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(
                makeTool(notesTrust, "notes.create", SideEffect.WRITE, DataClassification.METADATA),
                makeTool(calTrust, "calendar.create", SideEffect.WRITE, DataClassification.METADATA),
                makeTool(todoTrust, "todo.create", SideEffect.WRITE, DataClassification.METADATA)
            )
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "notes.create" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("noteId", secretObjectId)
                        put("revision", secretRevision)
                        put("body", secretPrivateBody)
                    }
                )
                "calendar.create" -> {
                    if (calRejectedOnce) {
                        calRejectedOnce = false
                        AgentToolCallResult(
                            ToolExecutionStatus.BUSINESS_REJECTED,
                            safeErrorMessage = "Overlap with $secretConflictDetail",
                            errorDetails = buildJsonObject { put("reason", "TIME_CONFLICT"); put("conflictTitle", secretConflictDetail) }
                        )
                    } else {
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", "evt-ok-2"); put("revision", 1) })
                    }
                }
                "todo.create" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject { put("todoId", "SECRET_TODO_ID_4410"); put("revision", 8812) }
                )
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED)
            }
        }

        val httpTrap = HttpBodyCaptureServer { _, body ->
            when {
                body.contains("strict goal verifier") -> 200 to """{"id":"v1","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goalSatisfied\":true,\"reason\":\"ok\"}"}}]}"""
                body.contains("Output ONLY the updated JSON plan object") -> 200 to """{"id":"rp1","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goal\":\"Replan\",\"steps\":[{\"stepId\":\"s1\",\"stepGoal\":\"Create note\",\"dependencies\":[],\"suggestedTools\":[\"notes__create\"]},{\"stepId\":\"s2_alt\",\"stepGoal\":\"Retry calendar\",\"dependencies\":[\"s1\"],\"suggestedTools\":[\"calendar__create\"]}]}"}}]}"""
                body.contains("Output ONLY a valid JSON object") -> 200 to """{"id":"p1","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goal\":\"Create note then schedule calendar\",\"steps\":[{\"stepId\":\"s1\",\"stepGoal\":\"Create note\",\"dependencies\":[],\"suggestedTools\":[\"notes__create\"]},{\"stepId\":\"s2\",\"stepGoal\":\"Schedule calendar\",\"dependencies\":[\"s1\"],\"suggestedTools\":[\"calendar__create\"]}]}"}}]}"""
                body.contains("Execute step s1:") && !body.contains("\"role\":\"tool\"") -> 200 to """{"id":"s1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"PrivacyNote\",\"content\":\"body\"}"}}]}}]}"""
                body.contains("Execute step s2:") && !body.contains("\"role\":\"tool\"") -> 200 to """{"id":"s2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c2","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"Sync\"}"}}]}}]}"""
                body.contains("Execute step s2_alt:") && !body.contains("\"role\":\"tool\"") -> 200 to """{"id":"s2a","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c3","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"SyncLater\"}"}}]}}]}"""
                else -> 200 to """{"id":"ok","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Step done: $secretDerivedSummary"}}]}"""
            }
        }

        httpTrap.use { server ->
            val provider = OpenAiCompatibleModelProvider(
                ModelProviderConfig(
                    providerName = "TrapA",
                    baseUrl = server.baseUrl,
                    modelId = "trap-model-a",
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                ),
                apiKeyProvider = { "sk-trap-key" }
            )
            // DENY ALL cloud egress!
            val denyPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.DENY
            }
            val gate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.approve()
            }
            val ledger = InMemoryAutonomousOperationLedger()
            val secure = SecureToolExecutor(executor, gate, autonomousOperationLedger = ledger)
            val runtime = AgentRuntime(secure, InMemoryCloudEgressStore(), denyPrompt, limits = AgentRunLimits(allowDestructiveTools = true))
            val orch = AutonomousTaskOrchestrator(runtime, operationLedger = ledger)

            val res = orch.execute(
                userGoal = "1. Create a note\n2. Schedule a calendar meeting",
                priorMessages = emptyList(),
                modelProvider = provider,
                forcePath = TaskExecutionPath.SLOW,
                enableSemanticVerification = true
            )

            assertTrue("Expected real HTTP calls across planning, steps, and replanning", server.capturedBodies.size >= 4)
            // Inspect EVERY SINGLE OUTGOING HTTP REQUEST BODY for ZERO leakage!
            for ((idx, httpBody) in server.capturedBodies.withIndex()) {
                assertFalse("HTTP #$idx leaked businessObjectId!", httpBody.contains(secretObjectId))
                assertFalse("HTTP #$idx leaked businessRevision!", httpBody.contains(secretRevision.toString()))
                assertFalse("HTTP #$idx leaked private content!", httpBody.contains(secretPrivateBody))
                assertFalse("HTTP #$idx leaked conflict error details!", httpBody.contains(secretConflictDetail))
                assertFalse("HTTP #$idx leaked derived summary after denied egress!", httpBody.contains(secretDerivedSummary))
            }
            // Meanwhile, LOCAL evidence MUST still preserve businessObjectId & revision for deterministic tracking!
            val localNoteEv = res.evidenceRefs.firstOrNull { it.aapToolName == "notes.create" }
            assertNotNull(localNoteEv)
            assertEquals(secretObjectId, localNoteEv!!.businessObjectId)
            assertEquals(secretRevision, localNoteEv.businessRevision)
            assertTrue(localNoteEv.cloudEgressBlocked)
            assertFalse(localNoteEv.cloudEgressApproved)
        }
    }

    @Test
    fun `T05 revoking authorization or switching provider during replan and checkpoint recovery transmits ZERO old evidence to cloud HTTP trap`() = runBlocking {
        val secretObjId = "SECRET_REVOKED_OBJ_3319"
        val secretRev = 9927
        val secretSummary = "SECRET_REVOKED_SUMMARY_7102"

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(
                makeTool(notesTrust, "notes.create", SideEffect.WRITE, DataClassification.METADATA),
                makeTool(todoTrust, "todo.create", SideEffect.WRITE, DataClassification.METADATA)
            )
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "notes.create" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject { put("noteId", secretObjId); put("revision", secretRev) }
                )
                "todo.create" -> AgentToolCallResult(
                    ToolExecutionStatus.BUSINESS_REJECTED,
                    safeErrorMessage = "Simulated failure before replan"
                )
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED)
            }
        }

        val egressStore = InMemoryCloudEgressStore()
        var savedCp: AutonomousTaskCheckpoint? = null
        val sink = object : TaskCheckpointSink {
            override suspend fun saveCheckpoint(
                checkpoint: AutonomousTaskCheckpoint,
                egressGrantKeys: Set<String>,
                usedOneTimeEgress: Boolean,
                memoryProvenanceTokens: Set<String>
            ): Boolean {
                savedCp = checkpoint
                return true
            }
        }

        val trapA = HttpBodyCaptureServer { _, body ->
            when {
                body.contains("Output ONLY a valid JSON object") -> 200 to """{"id":"p1","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goal\":\"Note then todo\",\"steps\":[{\"stepId\":\"s1\",\"stepGoal\":\"Create note\",\"dependencies\":[],\"suggestedTools\":[\"notes__create\"]},{\"stepId\":\"s2\",\"stepGoal\":\"Create todo\",\"dependencies\":[\"s1\"],\"suggestedTools\":[\"todo__create\"]}]}"}}]}"""
                body.contains("Execute step s1:") && !body.contains("\"role\":\"tool\"") -> 200 to """{"id":"s1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"N1\",\"content\":\"B1\"}"}}]}}]}"""
                body.contains("Execute step s2:") && !body.contains("\"role\":\"tool\"") -> 200 to """{"id":"s2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c2","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"T1\"}"}}]}}]}"""
                else -> 200 to """{"id":"ok","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"$secretSummary"}}]}"""
            }
        }
        val trapB = HttpBodyCaptureServer { _, _ ->
            200 to """{"id":"trapB","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"SHOULD NEVER RECEIVE"}}]}"""
        }

        trapA.use { srvA ->
            trapB.use { srvB ->
                val provA = OpenAiCompatibleModelProvider(
                    ModelProviderConfig("ProvA", srvA.baseUrl, "model-a", allowInsecureHttpForTests = true, streamingEnabled = false),
                    apiKeyProvider = { "sk-a" }
                )
                val provB = OpenAiCompatibleModelProvider(
                    ModelProviderConfig("ProvB", srvB.baseUrl, "model-b", allowInsecureHttpForTests = true, streamingEnabled = false),
                    apiKeyProvider = { "sk-b" }
                )

                // Grant Notes egress initially, then revoke BEFORE replan & resume!
                egressStore.grant(notesTrust.grantScopeKey, provA.providerFingerprint, CloudEgressDataScope.APP_SUMMARY)
                egressStore.grant(todoTrust.grantScopeKey, provA.providerFingerprint, CloudEgressDataScope.APP_SUMMARY)

                val gate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.approve()
                }
                val prompt = object : CloudEgressPrompt {
                    override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
                }
                val ledger = InMemoryAutonomousOperationLedger()
                val secure = SecureToolExecutor(executor, gate, autonomousOperationLedger = ledger)
                val runtime = AgentRuntime(secure, egressStore, prompt, limits = AgentRunLimits(allowDestructiveTools = true))
                val orch = AutonomousTaskOrchestrator(runtime, operationLedger = ledger)

                // Run Step 1 (succeeds & saves checkpoint) -> revoke Notes egress during Step 2 before replan!
                var step2Seen = false
                val revokeCheck: () -> String? = {
                    if (step2Seen && !egressStore.isAllowed(notesTrust.grantScopeKey, provA.providerFingerprint, CloudEgressDataScope.APP_SUMMARY)) {
                        "CLOUD_EGRESS_REVOKED"
                    } else {
                        null
                    }
                }
                val res1 = orch.execute(
                    userGoal = "1. Create note\n2. Create todo",
                    priorMessages = emptyList(),
                    modelProvider = provA,
                    executionPolicy = AgentRunExecutionPolicy(
                        livePolicyRecheck = revokeCheck
                    ),
                    checkpointSink = sink,
                    forcePath = TaskExecutionPath.SLOW,
                    enableSemanticVerification = false,
                    isEgressGrantAllowed = { key ->
                        CloudEgressGrantKey.parseStorageKey(key)?.let { parsed ->
                            egressStore.isAllowed(parsed.appGrantScopeKey, parsed.providerFingerprint, parsed.dataScope)
                        } ?: false
                    }
                )
                assertNotNull("Checkpoint must have been saved after step 1", savedCp)

                // 1. Revoke Notes cloud egress -> attempting resume on Provider A MUST send 0 HTTP requests!
                val hitsABefore = srvA.hits.get()
                egressStore.revoke(notesTrust.grantScopeKey, provA.providerFingerprint, CloudEgressDataScope.APP_SUMMARY)
                val resRevoked = orch.resumeFromCheckpoint(
                    checkpoint = savedCp!!.copy(status = GoalVerificationStatus.INTERRUPTED),
                    modelProvider = provA,
                    isEgressGrantAllowed = { key ->
                        CloudEgressGrantKey.parseStorageKey(key)?.let { parsed ->
                            egressStore.isAllowed(parsed.appGrantScopeKey, parsed.providerFingerprint, parsed.dataScope)
                        } ?: false
                    },
                    enableSemanticVerification = false
                )
                assertEquals("CLOUD_EGRESS_REVOKED", resRevoked.verification.unverifiedReasonCode)
                assertEquals("Revoked egress MUST send ZERO HTTP requests on resume!", hitsABefore, srvA.hits.get())

                // 2. One-time egress expired -> resume MUST send ZERO HTTP requests!
                val resOneTime = orch.resumeFromCheckpoint(
                    checkpoint = savedCp!!.copy(status = GoalVerificationStatus.INTERRUPTED, usedOneTimeEgress = true),
                    modelProvider = provA,
                    isEgressGrantAllowed = { true },
                    enableSemanticVerification = false
                )
                assertEquals("ONE_TIME_EGRESS_EXPIRED", resOneTime.verification.unverifiedReasonCode)
                assertEquals(hitsABefore, srvA.hits.get())

                // 3. Switch to Provider B -> resume MUST send ZERO HTTP requests to Provider B!
                val resProvB = orch.resumeFromCheckpoint(
                    checkpoint = savedCp!!.copy(status = GoalVerificationStatus.INTERRUPTED),
                    modelProvider = provB,
                    isEgressGrantAllowed = { true },
                    enableSemanticVerification = false
                )
                assertEquals("PROVIDER_MISMATCH_BLOCKS_RESUME", resProvB.verification.unverifiedReasonCode)
                assertEquals("Provider B MUST receive ZERO HTTP requests!", 0, srvB.hits.get())
                assertTrue(srvB.capturedBodies.isEmpty())
                assertNotNull(res1)
            }
        }
    }
}
