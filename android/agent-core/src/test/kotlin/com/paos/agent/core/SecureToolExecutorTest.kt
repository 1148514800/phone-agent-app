package com.paos.agent.core

import com.paos.protocol.CanonicalJson
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SecureToolExecutorTest {

    private val localTrust = AgentAppTrustRef(
        deviceId = "local-android",
        transportKind = "android-binder",
        principalId = "pkg=com.paos.todo:sig=aaa",
        appId = "paos.todo",
        appName = "PAOS Todo",
        deviceName = "Android"
    )

    private val writeSchema = buildJsonObject {
        put("type", "object")
        put("required", JsonArray(listOf(JsonPrimitive("title"))))
        put("additionalProperties", false)
        put("properties", buildJsonObject {
            put("title", buildJsonObject { put("type", "string"); put("minLength", 1) })
        })
    }

    private fun todoCreateTool(idempotencyRequired: Boolean = true): AgentCallableTool = AgentCallableTool(
        trustRef = localTrust,
        aapToolName = "todo.create",
        description = "Create a todo item",
        inputSchema = writeSchema,
        outputSchema = buildJsonObject { put("type", "object") },
        requiredPermissions = listOf("todo.write"),
        sideEffect = SideEffect.WRITE,
        idempotencyRequired = idempotencyRequired,
        outputDataClassification = DataClassification.METADATA
    )

    private val autoApproveGate = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.approve()
    }

    @Test
    fun `phone unresolved write blocks paired Mac write and manual debug cannot bypass`() = runBlocking {
        val dispatchCount = AtomicInteger(0)
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(todoCreateTool())
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "inst-todo-test-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                dispatchCount.incrementAndGet()
                return AgentToolCallResult(
                    status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN,
                    errorType = "EXECUTION_TIMEOUT",
                    safeErrorMessage = "Timed out"
                )
            }
        }
        val journal = InMemoryPendingWriteJournal()
        val secure = SecureToolExecutor(executor, autoApproveGate, journal)

        // 1. Phone Agent executes a write that ends in OUTCOME_UNKNOWN
        val phoneOutcome = secure.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.localAgent(),
                runId = "run-phone-1",
                trustRef = localTrust,
                aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "From Phone") }
            )
        )
        assertTrue(phoneOutcome.outcomeUncertain)
        assertNotNull(secure.unresolvedWrite.value)
        assertNotNull(journal.load())
        assertEquals(1, dispatchCount.get())

        // 2. Paired Mac attempts a new write -> MUST be blocked by shared SecureToolExecutor
        val macOutcome = secure.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.remoteDevice("mac-01", "MacBook Pro", "aabbcc112233"),
                runId = "mac-req-1",
                trustRef = localTrust,
                aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "From Mac") },
                clientOperationId = "mac-op-1"
            )
        )
        assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", macOutcome.blockedStatus)
        assertEquals(1, dispatchCount.get()) // NEVER dispatched!

        // 3. Manual Debug Console attempts a write directly (bypassing UI button) -> MUST also be blocked!
        val debugOutcome = secure.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.manualDebug(),
                runId = "debug-1",
                trustRef = localTrust,
                aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "From Debug") },
                clientOperationId = "dbg-op-1"
            )
        )
        assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", debugOutcome.blockedStatus)
        assertEquals(1, dispatchCount.get()) // NEVER dispatched!
    }

    @Test
    fun `Mac unresolved write blocks Phone Agent write until resolved`() = runBlocking {
        val dispatchCount = AtomicInteger(0)
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(todoCreateTool())
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "inst-todo-test-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                dispatchCount.incrementAndGet()
                return AgentToolCallResult(
                    status = ToolExecutionStatus.OUTCOME_UNKNOWN,
                    errorType = "REMOTE_ERROR",
                    safeErrorMessage = "Outcome unknown"
                )
            }
        }
        val secure = SecureToolExecutor(executor, autoApproveGate, InMemoryPendingWriteJournal())

        val macOutcome = secure.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.remoteDevice("mac-01", "MacBook", "deadbeef0011"),
                runId = "mac-1",
                trustRef = localTrust,
                aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "Mac Task") },
                clientOperationId = "op-mac-100"
            )
        )
        assertTrue(macOutcome.outcomeUncertain)
        assertEquals(1, dispatchCount.get())

        val phoneOutcome = secure.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.localAgent(),
                runId = "phone-2",
                trustRef = localTrust,
                aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "Phone Task") }
            )
        )
        assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", phoneOutcome.blockedStatus)
        assertEquals(1, dispatchCount.get())
    }

    @Test
    fun `concurrent phone and Mac writes serialize strictly and second is blocked if first is uncertain`() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val dispatchCount = AtomicInteger(0)

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(todoCreateTool())
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "inst-todo-test-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                dispatchCount.incrementAndGet()
                firstEntered.complete(Unit)
                releaseFirst.await()
                return AgentToolCallResult(status = ToolExecutionStatus.OUTCOME_UNKNOWN, errorType = "IO")
            }
        }
        val secure = SecureToolExecutor(executor, autoApproveGate, InMemoryPendingWriteJournal())

        val phoneJob = async {
            secure.execute(
                SecureToolExecutionRequest(
                    caller = TrustedCallerPrincipal.localAgent(),
                    runId = "r1",
                    trustRef = localTrust,
                    aapToolName = "todo.create",
                    arguments = buildJsonObject { put("title", "First") }
                )
            )
        }
        firstEntered.await()

        // While phone write is in-flight, Mac write tries concurrently AND dismiss tries concurrently
        assertFalse(secure.dismissUnresolvedWrite()) // Mutually exclusive with active write!
        val macJob = async {
            secure.execute(
                SecureToolExecutionRequest(
                    caller = TrustedCallerPrincipal.remoteDevice("mac-01", "Mac", "112233445566"),
                    runId = "r2",
                    trustRef = localTrust,
                    aapToolName = "todo.create",
                    arguments = buildJsonObject { put("title", "Second") },
                    clientOperationId = "mac-concurrent-1"
                )
            )
        }

        releaseFirst.complete(Unit)
        val firstRes = phoneJob.await()
        val secondRes = macJob.await()

        assertTrue(firstRes.outcomeUncertain)
        assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", secondRes.blockedStatus)
        assertEquals(1, dispatchCount.get())
    }

    @Test
    fun `safe retry rejects dismissed expired or mismatched operationId`() = runBlocking {
        val dispatchCount = AtomicInteger(0)
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(todoCreateTool())
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "inst-todo-test-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                dispatchCount.incrementAndGet()
                return AgentToolCallResult(status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN, errorType = "TIMEOUT")
            }
        }
        val secure = SecureToolExecutor(executor, autoApproveGate, InMemoryPendingWriteJournal())

        val out = secure.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.localAgent(),
                runId = "r1",
                trustRef = localTrust,
                aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "Pending Task") }
            )
        )
        val staleRetry = out.pendingWriteRetry!!

        // Mismatched operationId is rejected even while unresolved write is active
        val wrongOpRes = secure.retryUnresolvedWrite(staleRetry.copy(operationId = "wop-forged"))
        assertEquals("UNRESOLVED_WRITE_MISMATCH", wrongOpRes.errorType)
        assertEquals(1, dispatchCount.get())

        // After user explicitly dismisses unresolved write, stale retry MUST be rejected!
        assertTrue(secure.dismissUnresolvedWrite())
        val dismissedRes = secure.retryUnresolvedWrite(staleRetry)
        assertEquals("UNRESOLVED_WRITE_EXPIRED", dismissedRes.errorType)
        assertEquals(1, dispatchCount.get())
    }

    @Test
    fun `approval timeout prevents late dispatch and leaves journal clean`() = runBlocking {
        val dispatchCount = AtomicInteger(0)
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(todoCreateTool())
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "inst-todo-test-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                dispatchCount.incrementAndGet()
                return AgentToolCallResult(status = ToolExecutionStatus.SUCCESS, output = buildJsonObject { put("todoId", "t1") })
            }
        }
        val slowGate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                delay(500L)
                return request.approve()
            }
        }
        val journal = InMemoryPendingWriteJournal()
        val secure = SecureToolExecutor(executor, slowGate, journal)

        val out = secure.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.remoteDevice("mac-01", "Mac", "abcdef012345"),
                runId = "mac-timeout",
                trustRef = localTrust,
                aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "Late Approval") },
                clientOperationId = "op-expire",
                approvalTimeoutMs = 50L
            )
        )
        assertEquals("APPROVAL_EXPIRED", out.blockedStatus)
        assertEquals(0, dispatchCount.get())
        assertNull(journal.load())
    }

    @Test
    fun binderWriteRechecksRevocationAfterApproval() = runBlocking {
        var granted = true
        var reads = 0
        var writes = 0
        val executor = object : AgentToolExecutor, LocalBinderToolSource {
            override suspend fun listAuthorizedTools() = error("Unexpected full discovery")
            override suspend fun listAuthorizedLocalBinderTools(): List<AgentCallableTool> {
                reads++
                return if (granted) listOf(todoCreateTool()) else emptyList()
            }
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                writes++
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS)
            }
        }
        val gate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                granted = false
                return request.approve()
            }
        }
        val result = SecureToolExecutor(executor, gate).execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.localAgent(), runId = "binder-revoked",
                trustRef = localTrust, aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "Revoked") }
            )
        )
        assertEquals("DENIED_PERMISSION", result.blockedStatus)
        assertEquals(2, reads)
        assertEquals(0, writes)
    }

    @Test
    fun `live tool definition drift after approval blocks execution`() = runBlocking {
        val dispatchCount = AtomicInteger(0)
        var currentClassification = DataClassification.METADATA
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> =
                listOf(todoCreateTool().copy(outputDataClassification = currentClassification))

            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                dispatchCount.incrementAndGet()
                return AgentToolCallResult(status = ToolExecutionStatus.SUCCESS, output = buildJsonObject {})
            }
        }
        val mutatingGate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                // Tool changes definition while user is reading approval modal!
                currentClassification = DataClassification.SENSITIVE
                return request.approve()
            }
        }
        val secure = SecureToolExecutor(executor, mutatingGate, InMemoryPendingWriteJournal())

        val out = secure.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.localAgent(),
                runId = "drift-run",
                trustRef = localTrust,
                aapToolName = "todo.create",
                arguments = buildJsonObject { put("title", "Drifted") }
            )
        )
        assertEquals("TOOL_DEFINITION_CHANGED", out.blockedStatus)
        assertEquals(0, dispatchCount.get())
    }

    @Test
    fun `remote device idempotency namespace isolates devices and rejects conflicting args on same opId`() = runBlocking {
        val seenKeys = mutableListOf<String>()
        val committedByKey = mutableMapOf<String, Pair<String, JsonObject>>()
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(todoCreateTool())
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "inst-todo-test-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val key = request.idempotencyKey!!
                seenKeys.add(key)
                val hash = CanonicalJson.sha256Hex(request.arguments)
                val existing = committedByKey[key]
                return if (existing != null) {
                    if (existing.first == hash) {
                        AgentToolCallResult(status = ToolExecutionStatus.REPLAYED, output = existing.second)
                    } else {
                        AgentToolCallResult(status = ToolExecutionStatus.IDEMPOTENCY_CONFLICT, errorType = "IDEMPOTENCY_CONFLICT")
                    }
                } else {
                    val out = buildJsonObject { put("todoId", "t-${committedByKey.size + 1}") }
                    committedByKey[key] = hash to out
                    AgentToolCallResult(status = ToolExecutionStatus.SUCCESS, output = out)
                }
            }
        }
        val approvalCalls = AtomicInteger(0)
        val countingGate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                approvalCalls.incrementAndGet()
                return request.approve()
            }
        }
        val secure = SecureToolExecutor(executor, countingGate, InMemoryPendingWriteJournal())

        val macA = TrustedCallerPrincipal.remoteDevice("mac-A", "Mac A", "111122223333")
        val macB = TrustedCallerPrincipal.remoteDevice("mac-B", "Mac B", "444455556666")

        val args1 = buildJsonObject { put("title", "Task One") }
        val args2 = buildJsonObject { put("title", "Task Two") }

        // Mac A writes with opId="shared-op-1"
        val resA1 = secure.execute(
            SecureToolExecutionRequest(macA, "rA1", localTrust, "todo.create", arguments = args1, clientOperationId = "shared-op-1")
        )
        assertTrue(resA1.isSuccess)
        assertEquals(ToolExecutionStatus.SUCCESS, resA1.toolResult.status)

        // Mac A retries SAME opId="shared-op-1" with SAME args (simulating lost network response) -> REPLAYED!
        val resARetry = secure.execute(
            SecureToolExecutionRequest(macA, "rA2", localTrust, "todo.create", arguments = args1, clientOperationId = "shared-op-1")
        )
        assertTrue(resARetry.isSuccess)
        assertEquals(ToolExecutionStatus.REPLAYED, resARetry.toolResult.status)
        assertEquals(resA1.idempotencyKey, resARetry.idempotencyKey)

        // Mac A tries SAME opId="shared-op-1" with DIFFERENT args -> IDEMPOTENCY_CONFLICT!
        val resAConflict = secure.execute(
            SecureToolExecutionRequest(macA, "rA3", localTrust, "todo.create", arguments = args2, clientOperationId = "shared-op-1")
        )
        assertEquals("IDEMPOTENCY_CONFLICT", resAConflict.blockedStatus)

        // Mac B uses the EXACT SAME client opId="shared-op-1" -> gets a DISJOINT server idempotency key and does NOT inherit Mac A!
        val resB1 = secure.execute(
            SecureToolExecutionRequest(macB, "rB1", localTrust, "todo.create", arguments = args1, clientOperationId = "shared-op-1")
        )
        assertTrue(resB1.isSuccess)
        assertEquals(ToolExecutionStatus.SUCCESS, resB1.toolResult.status)
        assertNotEquals(resA1.idempotencyKey, resB1.idempotencyKey)
    }

    @Test
    fun `safe error sanitizer redacts bearer tokens secrets and PEM blocks`() {
        val dirty = "Auth failed: Bearer eyJhbGciOiJIUzI1NiJ9.secret with sk-1234567890abcdef and -----BEGIN PRIVATE KEY-----\nABC\n-----END PRIVATE KEY-----"
        val clean = SafeErrorSanitizer.sanitize(dirty)
        assertFalse(clean.contains("eyJhbGci"))
        assertFalse(clean.contains("sk-1234567890abcdef"))
        assertFalse(clean.contains("BEGIN PRIVATE KEY"))
        assertTrue(clean.contains("[REDACTED]"))
    }

    @Test
    fun `same appId and toolName on Android and Mac produce disjoint aliases and isolated cloud egress grants`() = runBlocking {
        val androidNotes = AgentAppTrustRef(
            deviceId = "android-phone-1",
            transportKind = "android-binder",
            principalId = "pkg=com.paos.notes:sig=aaa",
            appId = "paos.notes",
            appName = "PAOS Notes",
            deviceName = "Android"
        )
        val macNotes = AgentAppTrustRef(
            deviceId = "mac-desktop-1",
            transportKind = "https-mtls",
            principalId = "cert:deadbeef12345678",
            appId = "paos.notes",
            appName = "PAOS Notes",
            deviceName = "Mac"
        )
        val emptySchema = buildJsonObject { put("type", "object"); put("additionalProperties", false) }
        val tAndroid = AgentCallableTool(
            trustRef = androidNotes,
            aapToolName = "notes.list",
            description = "Android notes",
            inputSchema = emptySchema,
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("notes.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )
        val tMac = tAndroid.copy(trustRef = macNotes, description = "Mac notes")

        val registry = ToolRegistry.fromAuthorizedTools(listOf(tAndroid, tMac))
        assertEquals(2, registry.registeredTools.size)
        val aliases = registry.registeredTools.map { it.modelAlias }.toSet()
        assertEquals(2, aliases.size)
        assertNotEquals(androidNotes.grantScopeKey, macNotes.grantScopeKey)

        // Cloud egress granted for Android APP_SUMMARY must NEVER auto-upgrade to PRIVATE_CONTENT OR inherit onto Mac!
        val egressStore = InMemoryCloudEgressStore()
        egressStore.grant(androidNotes.grantScopeKey, "fp-provider-1", CloudEgressDataScope.APP_SUMMARY)
        assertFalse(egressStore.isAllowed(androidNotes.grantScopeKey, "fp-provider-1", CloudEgressDataScope.PRIVATE_CONTENT))
        assertFalse(egressStore.isAllowed(macNotes.grantScopeKey, "fp-provider-1", CloudEgressDataScope.APP_SUMMARY))
        assertFalse(egressStore.isAllowed(macNotes.grantScopeKey, "fp-provider-1", CloudEgressDataScope.PRIVATE_CONTENT))
    }
}
