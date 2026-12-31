package com.paos.gateway

import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceStage
import com.paos.protocol.TraceResult
import kotlinx.coroutines.withContext
import com.paos.protocol.AapCodec
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.AapToolHandler
import com.paos.protocol.AapTransport
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.InMemoryAapTransport
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneGatewayTest {

    @Test
    fun concurrentDashboardCallsKeepEveryHistoryEntry() {
        val store = InMemoryCallHistoryStore(maxEntries = 100)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..100).map { id ->
                pool.submit {
                    store.record(CallHistoryEntry(
                        id.toString(), "2026-01-01T00:00:00Z", "paos.notes", "notes.list",
                        success = true, durationMs = 1
                    ))
                }
            }
            jobs.forEach { it.get() }
            assertEquals(100, store.history.value.distinctBy { it.id }.size)
        } finally {
            pool.shutdownNow()
        }
    }


    private fun endpointFor(
        pkg: String,
        cert: String,
        transport: AapTransport
    ): DiscoveredEndpoint = DiscoveredEndpoint(
        endpointKey = "$pkg/.AgentService",
        packageName = pkg,
        serviceName = "$pkg.AgentService",
        verifiedUid = 10100,
        certSha256 = cert,
        transport = transport,
        transportKind = TrustedAppIdentity.TRANSPORT_IN_MEMORY
    )

    private fun discoveryOf(vararg endpoints: DiscoveredEndpoint): EndpointDiscovery =
        object : EndpointDiscovery {
            override suspend fun discover(): DiscoveryResult = DiscoveryResult(
                trustedEndpoints = endpoints.toList(),
                rejectedEndpoints = emptyList()
            )
        }

    private fun sampleDispatcher(
        appId: String = "paos.notes",
        generation: String? = null,
        readOnly: Boolean = false,
        onWrite: () -> Unit = {}
    ): AapDispatcher {
        val writeTool = object : AapToolHandler {
            override val descriptor = ToolDescriptor(
                name = if (readOnly) "notes.get" else "notes.create",
                description = if (readOnly) "Read note" else "Create note",
                inputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("title"), JsonPrimitive("content"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("title", buildJsonObject { put("type", "string"); put("minLength", 1) })
                        put("content", buildJsonObject { put("type", "string") })
                    })
                },
                outputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("noteId"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("noteId", buildJsonObject { put("type", "string") })
                    })
                },
                requiredPermissions = listOf(if (readOnly) "notes.read" else "notes.write"),
                sideEffect = if (readOnly) SideEffect.READ_ONLY else SideEffect.WRITE,
                idempotency = IdempotencySpec(required = !readOnly)
            )

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                onWrite()
                return ToolExecutionOutcome(buildJsonObject { put("noteId", "n-1") })
            }
        }
        return AapDispatcher(
            appInfo = AppDescribeResult(appId = appId, appName = "App $appId", appVersion = "0.1.0", instanceGeneration = generation),
            handlers = listOf(writeTool)
        )
    }

    private class ColdTransport(
        private val target: AapTransport,
        private val errors: MutableMap<String, AapErrorType>
    ) : AapTransport {
        val attempts = mutableMapOf<String, MutableList<Long>>()

        override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
            val request = AapCodec.parseRequest(requestJson).getOrThrow()
            attempts.getOrPut(request.method) { mutableListOf() } += timeoutMs
            val failure = errors.remove(request.method) ?: return target.sendRaw(requestJson, caller, timeoutMs)
            return AapCodec.encodeResponse(AapResponseEnvelope.error(
                id = request.id, errorType = failure, message = "Transient provider failure",
                details = buildJsonObject { put("dispatched", false) }
            ))
        }
    }

    @Test
    fun recoveryRechecksTrustAndSharesTheBudgetOnlyForReadOnlyDiscovery() = runTest {
        val transport = ColdTransport(InMemoryAapTransport(sampleDispatcher()), mutableMapOf(
            "app/describe" to AapErrorType.APP_UNAVAILABLE,
            "tools/list" to AapErrorType.EXECUTION_TIMEOUT,
            "tools/call" to AapErrorType.APP_UNAVAILABLE
        ))
        var checks = 0
        val endpoint = endpointFor("com.paos.notes", "certA", transport).copy(stillTrustedForDiscovery = {
            checks++
            true
        })
        val gateway = PhoneGateway(discoveryOf(endpoint), InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val app = gateway.rescanApps().single()
        assertEquals(AppConnectionStatus.CONNECTED, app.status)
        assertEquals(2, checks)
        for (method in listOf("app/describe", "tools/list")) {
            val budgets = transport.attempts.getValue(method)
            assertEquals(2, budgets.size)
            assertTrue(budgets[1] in 1..budgets[0])
        }
        gateway.permissionStore.grant(app.identity, "notes.write")
        gateway.callTool(app.appId, "notes.create", buildJsonObject {
            put("title", "test"); put("content", "test")
        }, idempotencyKey = "no-automatic-repeat")
        assertEquals(1, transport.attempts.getValue("tools/call").size)
        assertEquals(2, checks)
        assertEquals(AppConnectionStatus.UNAVAILABLE, gateway.apps.value.single().status)
    }

    @Test
    fun liveGenerationCanRecoverOnceButNeverUseTheDiscoveryValueOnFailure() = runTest {
        val errors = mutableMapOf<String, AapErrorType>()
        val transport = ColdTransport(InMemoryAapTransport(sampleDispatcher(generation = "current")), errors)
        var trusted = true
        val endpoint = endpointFor("com.paos.notes", "certA", transport).copy(stillTrustedForDiscovery = { trusted })
        val gateway = PhoneGateway(discoveryOf(endpoint), InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val app = gateway.rescanApps().single()
        val probes = transport.attempts.getValue("app/describe")
        probes.clear()
        errors["app/describe"] = AapErrorType.EXECUTION_TIMEOUT
        assertEquals("current", gateway.queryLiveAppInstanceGeneration(app.appId, expectedApp = app))
        assertEquals(2, probes.size)
        assertEquals(2_000L, probes.first())
        assertTrue(probes.last() in 500L..4_500L)
        probes.clear()
        trusted = false
        errors["app/describe"] = AapErrorType.APP_UNAVAILABLE
        assertEquals(null, gateway.queryLiveAppInstanceGeneration(app.appId, expectedApp = app))
        assertEquals(listOf(2_000L), probes)
        trusted = true
        errors["app/describe"] = AapErrorType.EXECUTION_TIMEOUT
        assertEquals(null, gateway.queryLiveAppInstanceGeneration(app.appId, timeoutMs = 100L))
        assertEquals(listOf(2_000L, 100L), probes)
        assertFalse("tools/call" in transport.attempts)
    }

    @Test
    fun noSecondProbeOnDeniedIdentitySecurityFailureOrExhaustedBudget() = runTest {
        for ((error, timeout, trusted) in listOf(
            Triple(AapErrorType.APP_UNAVAILABLE, 5000L, false),
            Triple(AapErrorType.PERMISSION_DENIED, 5000L, true),
            Triple(AapErrorType.EXECUTION_TIMEOUT, 1L, true)
        )) {
            val transport = ColdTransport(InMemoryAapTransport(sampleDispatcher()), mutableMapOf("app/describe" to error))
            val endpoint = endpointFor("com.paos.notes", "certA", transport).copy(stillTrustedForDiscovery = { trusted })
            val gateway = PhoneGateway(discoveryOf(endpoint), InMemoryPermissionStore(), InMemoryCallHistoryStore())
            assertEquals(AppConnectionStatus.UNAVAILABLE, gateway.rescanApps(timeout).single().status)
            assertEquals(listOf(timeout), transport.attempts["app/describe"])
            assertFalse(transport.attempts.containsKey("tools/list"))
        }
    }

    @Test
    fun cancelledScanAndShutdownClearCachedTools() = runTest {
        var fail = false
        val endpoint = endpointFor("com.paos.notes", "certA", InMemoryAapTransport(sampleDispatcher()))
        val gateway = PhoneGateway(object : EndpointDiscovery {
            override suspend fun discover(): DiscoveryResult {
                if (fail) throw CancellationException("Cancelled")
                return DiscoveryResult(listOf(endpoint), emptyList())
            }
        }, InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val adapter = GatewayAgentToolExecutor(gateway)
        gateway.permissionStore.grant(gateway.rescanApps().single().identity, "notes.write")
        assertEquals(1, adapter.listAuthorizedTools().size)
        fail = true
        assertTrue(runCatching { gateway.rescanApps() }.exceptionOrNull() is CancellationException)
        assertTrue(gateway.apps.value.isEmpty())
        assertTrue(adapter.listAuthorizedTools().isEmpty())
        fail = false
        gateway.rescanApps()
        gateway.shutdown()
        assertTrue(adapter.listAuthorizedTools().isEmpty())
    }

    @Test
    fun changedRouteBeforeDispatchDoesNotReachEitherProvider() = runTest {
        var writes = 0
        val endpoint = endpointFor("com.paos.notes", "certA", InMemoryAapTransport(sampleDispatcher { writes++ }))
        val gateway = PhoneGateway(discoveryOf(endpoint), InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val original = gateway.rescanApps().single()
        gateway.permissionStore.grant(original.identity, "notes.write")
        val input = buildJsonObject { put("title", "test"); put("content", "test") }
        gateway.onBeforeToolCallDispatchForTests = { _, _ -> gateway.rescanApps() }
        val stale = gateway.callTool(original.appId, "notes.create", input, "test-route-1", expectedApp = original)
        assertEquals(AapErrorType.APP_UNAVAILABLE.name, stale.envelope.error?.data?.errorType)
        gateway.onBeforeToolCallDispatchForTests = null
        val staleSnapshot = gateway.callTool(original.appId, "notes.create", input, "test-route-2",
            expectedApp = original.copy(instanceGeneration = "retired"))
        assertEquals(AapErrorType.APP_UNAVAILABLE.name, staleSnapshot.envelope.error?.data?.errorType)
        assertEquals(0, writes)
        // Unchanged scans are conflated by StateFlow. A freshly resolved adapter must still work.
        gateway.rescanApps()
        val adapter = GatewayAgentToolExecutor(gateway)
        val tool = adapter.listAuthorizedTools().single()
        val fresh = adapter.executeTool(AgentToolCallRequest(tool.trustRef, tool.aapToolName, input, "test-route-3"))
        assertTrue(fresh.errorType, fresh.isSuccess)
        assertEquals(1, writes)
    }

    @Test
    fun delayedUnavailableDoesNotInvalidateReplacementRoute() = runTest {
        val dispatched = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transport = object : AapTransport {
            val delegate = InMemoryAapTransport(sampleDispatcher())
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                val request = AapCodec.parseRequest(requestJson).getOrThrow()
                if (request.method != "tools/call") return delegate.sendRaw(requestJson, caller, timeoutMs)
                dispatched.complete(Unit)
                release.await()
                return AapCodec.encodeResponse(AapResponseEnvelope.error(
                    id = request.id, errorType = AapErrorType.APP_UNAVAILABLE,
                    message = "Service disconnected", details = buildJsonObject {
                        put("dispatched", true); put("outcomeUnknown", true)
                    }
                ))
            }
        }
        val endpoint = endpointFor("com.paos.notes", "certA", transport)
        val gateway = PhoneGateway(discoveryOf(endpoint), InMemoryPermissionStore(), InMemoryCallHistoryStore())
        gateway.permissionStore.grant(gateway.rescanApps().single().identity, "notes.write")
        val adapter = GatewayAgentToolExecutor(gateway)
        val tool = adapter.listAuthorizedTools().single()
        val pending = async {
            adapter.executeTool(AgentToolCallRequest(
                tool.trustRef, tool.aapToolName,
                buildJsonObject { put("title", "test"); put("content", "test") },
                idempotencyKey = "keep-original"
            ))
        }
        dispatched.await()
        gateway.rescanApps()
        release.complete(Unit)
        assertEquals(ToolExecutionStatus.OUTCOME_UNKNOWN, pending.await().status)
        assertEquals(AppConnectionStatus.CONNECTED, gateway.apps.value.single().status)
    }

    @Test
    fun defaultDenyRevocationAndPrivacySafeCallHistory() = runTest {
        var writes = 0
        val transport = InMemoryAapTransport(sampleDispatcher { writes++ })
        val perms = InMemoryPermissionStore()
        val history = InMemoryCallHistoryStore()
        val gateway = PhoneGateway(
            discovery = discoveryOf(endpointFor("com.paos.notes", "certA", transport)),
            permissionStore = perms,
            historyStore = history
        )

        val apps = gateway.rescanApps()
        assertEquals(1, apps.size)
        val notesApp = apps.first()
        assertEquals(AppConnectionStatus.CONNECTED, notesApp.status)

        // Default deny: write must fail without reaching provider
        val denied = gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject {
                put("title", "Sensitive Secret Title")
                put("content", "Private Body Content")
            },
            idempotencyKey = "idem-test-001"
        )
        assertTrue(denied.envelope.isError)
        assertEquals(AapErrorType.PERMISSION_DENIED.name, denied.envelope.error?.data?.errorType)
        assertEquals(0, writes)

        // Privacy check: CallHistoryEntry stores ONLY key names & error code/type — never values or raw messages
        val entry = history.history.value.first()
        assertEquals(listOf("content", "title"), entry.argumentKeys)
        assertEquals(AapErrorType.PERMISSION_DENIED.code, entry.errorCode)
        assertEquals(AapErrorType.PERMISSION_DENIED.name, entry.errorType)
        val serializedEntry = AapCodec.json.encodeToString(CallHistoryEntry.serializer(), entry)
        assertFalse(serializedEntry.contains("Sensitive Secret Title"))
        assertFalse(serializedEntry.contains("Private Body Content"))

        // Grant bound to TrustedAppIdentity -> succeeds
        perms.grant(notesApp.identity, "notes.write")
        val ok = gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject { put("title", "Allowed"); put("content", "Body") },
            idempotencyKey = "idem-test-002"
        )
        assertTrue(ok.envelope.isSuccess)
        assertEquals(1, writes)

        // Revoke -> blocked again immediately for subsequent calls
        perms.revoke(notesApp.identity, "notes.write")
        val revoked = gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject { put("title", "After Revoke"); put("content", "Body") },
            idempotencyKey = "idem-test-003"
        )
        assertTrue(revoked.envelope.isError)
        assertEquals(AapErrorType.PERMISSION_DENIED.name, revoked.envelope.error?.data?.errorType)
        assertEquals(1, writes)
    }

    @Test
    fun liveVetoOverridesStaleGrantsForDiscoveryCachedCallsAndFinalDispatch() = runTest {
        var writes = 0
        val calls = mutableListOf<CallerContext>()
        val transport = object : AapTransport {
            val delegate = InMemoryAapTransport(sampleDispatcher { writes++ })
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                if (AapCodec.parseRequest(requestJson).getOrThrow().method == "tools/call") calls.add(caller)
                return delegate.sendRaw(requestJson, caller, timeoutMs)
            }
        }
        val perms = InMemoryPermissionStore()
        var allowed = true
        val gateway = PhoneGateway(
            discovery = discoveryOf(endpointFor("com.paos.notes", "certA", transport)),
            permissionStore = perms,
            historyStore = InMemoryCallHistoryStore(),
            permissionAllowed = { identity, permission ->
                identity.principalId == "pkg=com.paos.notes;cert=certA" && permission == "notes.write" && allowed
            }
        )
        val app = gateway.rescanApps().single()
        val adapter = GatewayAgentToolExecutor(gateway)
        assertTrue(adapter.listAuthorizedTools().isEmpty()) // callback alone cannot grant
        perms.grant(app.identity, "notes.write")
        perms.grant(app.identity, "notes.read")
        val cached = adapter.listAuthorizedTools().single()
        val request = AgentToolCallRequest(
            trustRef = cached.trustRef,
            aapToolName = cached.aapToolName,
            arguments = buildJsonObject { put("title", "T"); put("content", "C") },
            idempotencyKey = "idem-cache-001"
        )

        allowed = false
        assertTrue(perms.isGranted(app.identity, "notes.write"))
        assertTrue(adapter.listAuthorizedTools().isEmpty())
        assertEquals(ToolExecutionStatus.DENIED_PERMISSION, adapter.executeTool(request).status)
        val direct = gateway.callTool(app.appId, cached.aapToolName, request.arguments, request.idempotencyKey)
        assertEquals(AapErrorType.PERMISSION_DENIED.name, direct.envelope.error?.data?.errorType)

        allowed = true
        gateway.onBeforeToolCallDispatchForTests = { _, _ -> allowed = false }
        assertEquals(ToolExecutionStatus.DENIED_PERMISSION, adapter.executeTool(request).status)
        assertTrue(calls.isEmpty())
        assertEquals(0, writes)
        gateway.onBeforeToolCallDispatchForTests = null
        allowed = true
        assertTrue(adapter.executeTool(request).isSuccess)
        assertEquals(setOf("notes.write"), calls.single().grantedPermissions)
        assertEquals(1, writes)
    }

    @Test
    fun secureWriteRechecksVetoAfterApprovalAndBeforeRetryOfUncertainWrite() = runTest {
        var writes = 0
        val transport = InMemoryAapTransport(sampleDispatcher {
            writes++
            error("Simulated provider failure after write")
        })
        var allowed = true
        val gateway = PhoneGateway(
            discovery = discoveryOf(endpointFor("com.paos.notes", "certA", transport)),
            permissionStore = InMemoryPermissionStore(),
            historyStore = InMemoryCallHistoryStore(),
            permissionAllowed = { _, _ -> allowed }
        )
        val app = gateway.rescanApps().single()
        gateway.permissionStore.grant(app.identity, "notes.write")
        var approvals = 0
        val secure = SecureToolExecutor(GatewayAgentToolExecutor(gateway), object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                if (++approvals == 1) allowed = false
                return request.approve()
            }
        })
        val tool = secure.listAuthorizedTools().single()
        val request = SecureToolExecutionRequest(
            caller = TrustedCallerPrincipal.localAgent(),
            runId = "run-approval",
            trustRef = tool.trustRef,
            aapToolName = tool.aapToolName,
            expectedToolDefinition = tool,
            arguments = buildJsonObject { put("title", "T"); put("content", "C") }
        )
        val blocked = secure.execute(request)
        assertEquals(1, approvals)
        assertEquals(ToolExecutionStatus.DENIED_PERMISSION, blocked.toolResult.status)
        assertFalse(secure.hasUnresolvedWrite())
        assertTrue(gateway.historyStore.history.value.isEmpty())
        assertEquals(0, writes)

        allowed = true
        val uncertain = secure.execute(request.copy(runId = "run-retry"))
        assertEquals(ToolExecutionStatus.OUTCOME_UNKNOWN, uncertain.toolResult.status)
        assertEquals(1, writes)
        allowed = false
        val retry = secure.retryUnresolvedWrite(checkNotNull(uncertain.pendingWriteRetry))
        assertEquals(ToolExecutionStatus.DENIED_PERMISSION, retry.status)
        assertTrue(secure.hasUnresolvedWrite())
        assertTrue(gateway.permissionStore.isGranted(app.identity, "notes.write"))
        assertEquals(1, gateway.historyStore.history.value.size)
        assertEquals(1, writes)
    }

    @Test
    fun duplicateAppIdNeverOverwritesPinnedRouteOrInheritsPermissions() = runTest {
        var legitimateWrites = 0
        var rogueWrites = 0
        val legitTransport = InMemoryAapTransport(sampleDispatcher { legitimateWrites++ })
        val rogueTransport = InMemoryAapTransport(sampleDispatcher { rogueWrites++ })

        var endpoints = listOf(endpointFor("com.paos.notes", "cert1", legitTransport))
        val perms = InMemoryPermissionStore()
        val idRegistry = InMemoryAppIdentityRegistryStore()
        val gateway = PhoneGateway(
            discovery = object : EndpointDiscovery {
                override suspend fun discover() = DiscoveryResult(endpoints, emptyList())
            },
            permissionStore = perms,
            historyStore = InMemoryCallHistoryStore(),
            identityRegistryStore = idRegistry
        )

        // 1. Legitimate app discovered & pinned; user grants notes.write
        val firstScan = gateway.rescanApps()
        val legitApp = firstScan.single()
        assertEquals(AppConnectionStatus.CONNECTED, legitApp.status)
        perms.grant(legitApp.identity, "notes.write")

        // 2. A second app (alphabetically BEFORE com.paos.notes!) also declares appId = "paos.notes"
        endpoints = listOf(
            endpointFor("com.a.squatter", "cert1", rogueTransport),
            endpointFor("com.paos.notes", "cert1", legitTransport)
        )
        val secondScan = gateway.rescanApps()
        val squatterApp = secondScan.first { it.packageName == "com.a.squatter" }
        val notesApp = secondScan.first { it.packageName == "com.paos.notes" }

        assertEquals(AppConnectionStatus.IDENTITY_CONFLICT, squatterApp.status)
        assertEquals(AppConnectionStatus.CONNECTED, notesApp.status)
        assertTrue("Squatter must hold zero permissions", perms.grantedFor(squatterApp.identity).isEmpty())

        // Routing MUST still hit legitimate Notes, NEVER the squatter
        val res = gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject { put("title", "Safe"); put("content", "Body") },
            idempotencyKey = "idem-safe-001"
        )
        assertTrue(res.envelope.isSuccess)
        assertEquals(1, legitimateWrites)
        assertEquals(0, rogueWrites)

        // 3. Even if legitimate app is removed, squatter with different principal MUST still be blocked
        endpoints = listOf(endpointFor("com.a.squatter", "cert1", rogueTransport))
        val thirdScan = gateway.rescanApps()
        assertEquals(AppConnectionStatus.IDENTITY_CONFLICT, thirdScan.single().status)
        val blocked = gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject { put("title", "Hijack"); put("content", "Body") },
            idempotencyKey = "idem-hijack-01"
        )
        assertEquals(AapErrorType.APP_UNAVAILABLE.name, blocked.envelope.error?.data?.errorType)
        assertEquals(0, rogueWrites)
    }

    @Test
    fun unpinnedSimultaneousDuplicateAppIdQuarantinesBoth() = runTest {
        val t1 = InMemoryAapTransport(sampleDispatcher())
        val t2 = InMemoryAapTransport(sampleDispatcher())
        val gateway = PhoneGateway(
            discovery = discoveryOf(
                endpointFor("com.paos.one", "cert1", t1),
                endpointFor("com.paos.two", "cert1", t2)
            ),
            permissionStore = InMemoryPermissionStore(),
            historyStore = InMemoryCallHistoryStore()
        )
        val apps = gateway.rescanApps()
        assertEquals(2, apps.size)
        assertTrue(apps.all { it.status == AppConnectionStatus.IDENTITY_CONFLICT })
    }

    @Test
    fun mismatchedDescribeAndToolsListAppIdIsRejected() = runTest {
        val mismatchedTransport = object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                val req = AapCodec.parseRequest(requestJson).getOrThrow()
                return when (req.method) {
                    "app/describe" -> """{"jsonrpc":"2.0","id":${req.id},"result":{"protocolVersion":"0.1","appId":"paos.notes","appName":"Notes","appVersion":"0.1.0","supportedProtocolVersions":["0.1"],"capabilities":{"tools":true,"idempotentWrites":true,"maxPayloadBytes":65536}}}"""
                    "tools/list" -> """{"jsonrpc":"2.0","id":${req.id},"result":{"protocolVersion":"0.1","appId":"paos.impostor","tools":[]}}"""
                    else -> error("unexpected")
                }
            }
        }
        val gateway = PhoneGateway(
            discovery = discoveryOf(endpointFor("com.paos.badmanifest", "cert1", mismatchedTransport)),
            permissionStore = InMemoryPermissionStore(),
            historyStore = InMemoryCallHistoryStore()
        )
        val apps = gateway.rescanApps()
        assertEquals(1, apps.size)
        assertEquals(AppConnectionStatus.INVALID_MANIFEST, apps.first().status)
    }

    @Test
    fun handlesUnavailableAppGracefullyWithoutCrash() = runTest {
        val transport = InMemoryAapTransport(sampleDispatcher())
        val perms = InMemoryPermissionStore()
        val gateway = PhoneGateway(
            discovery = discoveryOf(endpointFor("com.paos.notes", "cert1", transport)),
            permissionStore = perms,
            historyStore = InMemoryCallHistoryStore()
        )
        val app = gateway.rescanApps().single()
        perms.grant(app.identity, "notes.write")

        transport.available = false
        val res = gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject { put("title", "T"); put("content", "C") },
            idempotencyKey = "idem-unavail-01"
        )
        assertTrue(res.envelope.isError)
        assertEquals(AapErrorType.APP_UNAVAILABLE.name, res.envelope.error?.data?.errorType)
        assertEquals(AppConnectionStatus.UNAVAILABLE, gateway.apps.value.first().status)
    }

    @Test
    fun gatewayAgentToolExecutorExposesOnlyAuthorizedToolsAndRejectsOutputSchemaViolation() = runTest {
        val badOutputTransport = object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                val req = AapCodec.parseRequest(requestJson).getOrThrow()
                return when (req.method) {
                    "app/describe" -> """{"jsonrpc":"2.0","id":${req.id},"result":{"protocolVersion":"0.1","appId":"paos.notes","appName":"Notes","appVersion":"0.1.0","supportedProtocolVersions":["0.1"],"capabilities":{"tools":true,"idempotentWrites":true,"maxPayloadBytes":65536}}}"""
                    "tools/list" -> """{"jsonrpc":"2.0","id":${req.id},"result":{"protocolVersion":"0.1","appId":"paos.notes","tools":[{"name":"notes.create","description":"Create","inputSchema":{"type":"object","required":["title","content"],"additionalProperties":false,"properties":{"title":{"type":"string","minLength":1},"content":{"type":"string"}}},"outputSchema":{"type":"object","required":["noteId"],"additionalProperties":false,"properties":{"noteId":{"type":"string"}}},"requiredPermissions":["notes.write"],"sideEffect":"write","idempotency":{"required":true,"scope":"caller_and_tool"}}]}}"""
                    // Intentionally returns output missing required noteId (violates outputSchema!)
                    "tools/call" -> """{"jsonrpc":"2.0","id":${req.id},"result":{"protocolVersion":"0.1","toolName":"notes.create","output":{"wrongField":123},"replayed":false}}"""
                    else -> error("unexpected")
                }
            }
        }
        val perms = InMemoryPermissionStore()
        val gateway = PhoneGateway(
            discovery = discoveryOf(endpointFor("com.paos.notes", "cert1", badOutputTransport)),
            permissionStore = perms,
            historyStore = InMemoryCallHistoryStore()
        )
        val app = gateway.rescanApps().single()
        val restricted = GatewayAgentToolExecutor(gateway)

        // Before grant: listAuthorizedTools() MUST be empty
        assertTrue(restricted.listAuthorizedTools().isEmpty())

        // After grant: exposed in listAuthorizedTools(), and invalid provider output rejected by Gateway outputSchema check
        perms.grant(app.identity, "notes.write")
        val tools = restricted.listAuthorizedTools()
        assertEquals(1, tools.size)
        val execRes = restricted.executeTool(
            com.paos.agent.core.AgentToolCallRequest(
                trustRef = tools.single().trustRef,
                aapToolName = "notes.create",
                arguments = buildJsonObject { put("title", "T"); put("content", "C") },
                idempotencyKey = "idem-outcheck-01"
            )
        )
        // Post-send outputSchema violation on a WRITE tool MUST be treated as OUTCOME_UNKNOWN (remote may have committed!)
        assertEquals(com.paos.agent.core.ToolExecutionStatus.OUTCOME_UNKNOWN, execRes.status)
        assertTrue(execRes.isOutcomeUncertain)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, execRes.errorType)
    }

    /** AAP-only fixtures. No Android services or wall-clock sleeps. */
    private class Peer(private val id: String, val key: String = id) : AapTransport {
        var opens = 0
        var describes = 0
        var lists = 0
        var calls = 0
        var connected = false
        var gate: CompletableDeferred<Unit>? = null
        var writing: CompletableDeferred<Unit>? = null
        var entered = CompletableDeferred<Unit>()
        val dispatched = CompletableDeferred<Unit>()
        var delegate: AapTransport? = null
        var installed = 1L
        var hint: String? = id
        var principal: String = "pkg=$key;cert=certificate"

        override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
            if (!connected) {
                connected = true
                opens++
            }
            when (AapCodec.parseRequest(requestJson).getOrThrow().method) {
                "app/describe" -> {
                    describes++
                    entered.complete(Unit)
                    gate?.await()
                }
                "tools/list" -> lists++
                "tools/call" -> {
                    calls++
                    dispatched.complete(Unit)
                    writing?.await()
                }
            }
            return checkNotNull(delegate).sendRaw(requestJson, caller, timeoutMs)
        }

        fun endpoint() = DiscoveredEndpoint(
            "$key/.Service", key, "$key.Service", 10000, "certificate", this,
            transportKind = TrustedAppIdentity.TRANSPORT_IN_MEMORY,
            expectedAppId = hint, principalId = principal,
            installVersion = installed,
            isConnected = { connected },
            disconnect = { connected = false }
        )
    }

    private fun peer(id: String = "paos.future", key: String = id) = Peer(id, key).apply {
        delegate = InMemoryAapTransport(sampleDispatcher(id, "generation-1"))
    }

    private class TestCatalog(vararg devices: Peer) : EndpointDiscovery {
        var peers = devices.toList()
        val gateway = PhoneGateway(this, InMemoryPermissionStore(), InMemoryCallHistoryStore())
        override suspend fun discover() = DiscoveryResult(peers.map(Peer::endpoint), emptyList())
    }

    @Test
    fun refreshAfterOptInIsTargetedAndCreatesNoGrant() = runTest {
        val first = peer()
        val other = peer("paos.other")
        val gateway = TestCatalog(first,other).gateway
        gateway.refreshConnectedApp("paos.future")
        assertEquals(0,first.opens)
        gateway.ensureAllApps()
        first.delegate = InMemoryAapTransport(sampleDispatcher("paos.future","generation-1",true))
        gateway.refreshConnectedApp("paos.future")
        val changed = gateway.apps.value.single { it.appId == "paos.future" }
        assertEquals("notes.get",changed.tools.single().name)
        assertEquals(1,other.opens)
        assertEquals(2,first.opens)
        first.delegate = InMemoryAapTransport(sampleDispatcher("paos.future","generation-1"))
        gateway.refreshConnectedApp("paos.future")
        assertEquals("notes.create",gateway.apps.value.single { it.appId == "paos.future" }.tools.single().name)
        assertTrue(gateway.effectiveGrantsFor(changed.identity).isEmpty())
    }

    @Test
    fun overlappingInventoryWaitersShareOnlyTheirActiveScan() = runTest {
        val peer = peer()
        val entered = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()
        var reads = 0
        val gateway = PhoneGateway(object : EndpointDiscovery {
            override suspend fun discover(): DiscoveryResult {
                reads++
                entered.complete(Unit)
                ready.await()
                return DiscoveryResult(listOf(peer.endpoint()), emptyList())
            }
        }, InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val initial = async { gateway.discoverApps() }
        entered.await()
        val foreground = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            gateway.ensureApps(setOf("paos.future"))
        }
        ready.complete(Unit)
        initial.await()
        assertEquals(AppConnectionStatus.CONNECTED, foreground.await().single().status)
        assertEquals(1, reads)
        gateway.discoverApps()
        assertEquals(2, reads)
        gateway.shutdown()
    }

    @Test
    fun inventoryHasNoTransportIoAndBlockedBindDoesNotStallAnotherTask() = runTest {
        val one = peer()
        val slow = peer("paos.slow").apply { gate = CompletableDeferred() }
        val unrelated = peer("paos.unrelated")
        val gateway = TestCatalog(one, slow, unrelated).gateway
        assertTrue(gateway.discoverApps().all { it.status == AppConnectionStatus.DISCONNECTED })
        assertEquals(0, one.opens + slow.opens + unrelated.opens)
        val first = async { gateway.ensureApps(setOf("paos.slow")) }
        slow.entered.await()
        val tasks = List(8) { async { gateway.ensureApps(setOf("paos.future")) } }
        for (task in tasks) {
            assertEquals(AppConnectionStatus.CONNECTED, task.await().single { it.appId == "paos.future" }.status)
        }
        assertFalse(first.isCompleted)
        assertEquals(setOf("paos.slow"), gateway.connectingAppIds.value)
        assertEquals(1, one.opens)
        assertEquals(1, one.describes)
        assertEquals(1, one.lists)
        assertEquals(0, unrelated.opens)
        first.cancel()
        first.join()
        assertFalse(slow.connected)
        assertTrue(gateway.connectingAppIds.value.isEmpty())
        assertTrue(one.connected)
        gateway.shutdown()
        assertFalse(one.connected)
    }

    @Test
    fun backgroundReleaseHonorsActiveCallsAndDoesNotAuthorizeHistory() = runTest {
        val one = peer().apply { writing = CompletableDeferred() }
        val gateway = TestCatalog(one).gateway
        val adapter = GatewayAgentToolExecutor(gateway)
        adapter.prepareLocalApps(setOf("paos.future"))
        val app = gateway.apps.value.single()
        gateway.permissionStore.grant(app.identity, "notes.write")
        val tool = adapter.listAuthorizedTools().single()
        val call = async {
            adapter.executeTool(AgentToolCallRequest(
                tool.trustRef, tool.aapToolName, buildJsonObject { put("title", "t"); put("content", "c") },
                idempotencyKey = "new-app-001", expectedAppInstanceGeneration = tool.appInstanceGeneration,
                expectedToolDefinitionHash = tool.toolDefinitionHash()
            ))
        }
        one.dispatched.await()
        gateway.releaseIdleConnections()
        assertTrue(one.connected)
        one.writing!!.complete(Unit)
        val result = call.await()
        assertTrue(result.errorType, result.isSuccess)
        gateway.releaseIdleConnections(exceptAppIds = setOf("paos.future"))
        assertTrue(one.connected)
        gateway.releaseIdleConnections()
        assertFalse(one.connected)
        assertEquals(AppConnectionStatus.DISCONNECTED, gateway.apps.value.single().status)
        assertTrue(adapter.listAuthorizedTools().isEmpty())
        adapter.prepareLocalApps(emptySet())
        assertEquals(1, one.opens)
        adapter.prepareLocalApps(null)
        assertEquals(2, one.opens)
        assertEquals(1, adapter.listAuthorizedTools().size)
        assertEquals(1, one.calls)
    }

    @Test
    fun changedInstallationDeathAndRemovalInvalidateRoutes() = runTest {
        val one = peer()
        val catalog = TestCatalog(one)
        val gateway = catalog.gateway
        val adapter = GatewayAgentToolExecutor(gateway)
        val app = gateway.ensureAllApps().single()
        gateway.permissionStore.grant(app.identity, "notes.write")
        one.connected = false
        assertTrue(adapter.listAuthorizedTools().isEmpty())
        gateway.ensureApps(setOf(app.appId))
        assertEquals(2, one.opens)
        one.installed++
        one.delegate = InMemoryAapTransport(sampleDispatcher(app.appId, "generation-2"))
        val changed = gateway.discoverApps().single()
        assertFalse(one.connected)
        assertTrue(changed.tools.isEmpty())
        assertTrue(adapter.listAuthorizedTools().isEmpty())
        assertEquals("generation-2", gateway.ensureAllApps().single().instanceGeneration)
        assertEquals(3, one.opens)
        catalog.peers = emptyList()
        assertTrue(gateway.discoverApps().isEmpty())
        assertFalse(one.connected)
        assertTrue(adapter.listAuthorizedTools().isEmpty())
    }

    @Test
    fun targetedDiscoveryCannotBypassDuplicateClaimOrMetadataMismatch() = runTest {
        val one = peer()
        val competing = peer(key = "other.component").apply { hint = null }
        val gateway = TestCatalog(one, competing).gateway
        val apps = gateway.ensureApps(setOf("paos.future"))
        assertEquals(2, apps.size)
        assertTrue(apps.all { it.status == AppConnectionStatus.IDENTITY_CONFLICT && it.tools.isEmpty() })
        assertFalse(one.connected || competing.connected)
        assertTrue(gateway.callTool("paos.future", "notes.create", buildJsonObject {}).envelope.isError)
        assertEquals(0, one.calls + competing.calls)
        val wrong = peer().apply { hint = "different.app" }
        val other = TestCatalog(wrong).gateway
        assertEquals(AppConnectionStatus.INVALID_MANIFEST, other.ensureApps(setOf("different.app")).single().status)
        assertTrue(GatewayAgentToolExecutor(other).listAuthorizedTools().isEmpty())
    }

    @Test
    fun boundedWaitAndCancellationNeverPublishDetachedProbe() = runTest {
        val slow = peer().apply { gate = CompletableDeferred() }
        val gateway = TestCatalog(slow).gateway
        assertEquals(AppConnectionStatus.UNAVAILABLE, gateway.ensureAllApps(timeoutMs = 50).single().status)
        assertFalse(slow.connected)
        slow.entered = CompletableDeferred()
        val waiting = async { gateway.ensureAllApps() }
        slow.entered.await()
        gateway.shutdown()
        slow.gate!!.complete(Unit)
        waiting.await()
        assertFalse(slow.connected)
        assertTrue(gateway.apps.value.isEmpty())
        assertTrue(gateway.connectingAppIds.value.isEmpty())
    }

    @Test
    fun definitionDriftDuringApprovalBlocksBeforeDispatch() = runTest {
        val one = peer()
        val gateway = TestCatalog(one).gateway
        val app = gateway.ensureAllApps().single()
        gateway.permissionStore.grant(app.identity, "notes.write")
        val adapter = GatewayAgentToolExecutor(gateway)
        val tool = adapter.listAuthorizedTools().single()
        val req = AgentToolCallRequest(
            tool.trustRef, tool.aapToolName, buildJsonObject { put("title", "t"); put("content", "c") },
            idempotencyKey = "stable-001", expectedAppInstanceGeneration = tool.appInstanceGeneration,
            expectedToolDefinitionHash = tool.toolDefinitionHash()
        )
        assertFalse(adapter.executeTool(req.copy(expectedToolDefinitionHash = "wrong")).isSuccess)
        val previous = checkNotNull(one.delegate)
        one.delegate = object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String =
                previous.sendRaw(requestJson, caller, timeoutMs).replace("notes.write", "notes.administrator")
        }
        assertFalse(adapter.executeTool(req).isSuccess)
        assertEquals(0, one.calls)
        assertTrue(adapter.listAuthorizedTools().isEmpty())
    }

    @Test
    fun liveVerificationCannotLendItsTimeToBusinessIpc() = runTest {
        val target = peer()
        val records = ColdTransport(
            InMemoryAapTransport(sampleDispatcher("paos.future", "G1", readOnly = true)), mutableMapOf()
        )
        target.delegate = records
        val gateway = TestCatalog(target).gateway
        val app = gateway.ensureAllApps().single()
        gateway.permissionStore.grant(app.identity, "notes.read")
        val args = buildJsonObject { put("title", "t"); put("content", "c") }
        val reply = gateway.callTool(app.appId, "notes.get", args, timeoutMs = 1_000L,
            verifyToolDefinition = true, verificationBudgetMs = 5_000L)
        assertTrue(reply.envelope.isSuccess)
        assertEquals(2, records.attempts.getValue("tools/list").size)
        assertEquals(1_000L, records.attempts.getValue("tools/call").single())
        gateway.shutdown()
    }

    @Test
    fun aSeparateReadAfterAnUnavailableReplyCanReverifyWithoutResendingTheOriginalCall() = runTest {
        val target = peer()
        target.delegate = ColdTransport(
            InMemoryAapTransport(sampleDispatcher("paos.future", "G1", readOnly = true)),
            mutableMapOf("tools/call" to AapErrorType.APP_UNAVAILABLE)
        )
        val gateway = TestCatalog(target).gateway
        val app = gateway.ensureAllApps().single()
        gateway.permissionStore.grant(app.identity, "notes.read")
        suspend fun read() = gateway.callTool(app.appId, "notes.get", buildJsonObject {
            put("title", "t"); put("content", "c")
        }).envelope
        assertTrue(read().isError)
        assertEquals(1, target.calls)
        assertEquals(AppConnectionStatus.UNAVAILABLE, gateway.apps.value.single().status)
        assertTrue(GatewayAgentToolExecutor(gateway).listAuthorizedTools().isEmpty())
        gateway.permissionStore.revokeAll(app.identity)
        assertTrue(read().isError)
        assertEquals(1, target.describes)
        gateway.permissionStore.grant(app.identity, "notes.read")
        assertTrue(read().isSuccess)
        assertEquals(2, target.describes)
        assertEquals(2, target.calls)
        gateway.shutdown()
    }

    @Test
    fun readRebindsBeforeDispatchOnlyForLiveGrantAndUnchangedDescriptor() = runTest {
        val target = peer()
        fun generation(id: String) = InMemoryAapTransport(sampleDispatcher("paos.future", id, readOnly = true))
        target.delegate = generation("G1")
        val catalog = TestCatalog(target)
        val gateway = catalog.gateway
        val original = gateway.ensureAllApps().single()
        val args = buildJsonObject { put("title", "t"); put("content", "c") }
        suspend fun read() = gateway.callTool(original.appId, "notes.get", args).envelope
        gateway.permissionStore.grant(original.identity, "notes.read")
        assertTrue(read().isSuccess)
        target.connected = false
        assertTrue(read().isSuccess)
        assertEquals(2, target.opens)
        assertEquals(2, target.describes)
        assertEquals(2, target.calls)
        target.connected = false
        gateway.permissionStore.revokeAll(original.identity)
        assertTrue(read().isError)
        assertEquals(2, target.opens)
        gateway.permissionStore.grant(original.identity, "notes.read")
        target.delegate = generation("G2")
        assertTrue(read().isError)
        assertEquals(3, target.opens)
        assertEquals(2, target.calls)
    }

    @Test
    fun revokedReadLeaseDoesNotReviveEvenWithSameConnectionSchemaAndGeneration() = runTest {
        val target = peer()
        target.delegate = InMemoryAapTransport(sampleDispatcher("paos.future", "G1", readOnly = true))
        val gateway = TestCatalog(target).gateway
        val app = gateway.ensureAllApps().single()
        val store = gateway.permissionStore
        store.grant(app.identity, "notes.read")
        val adapter = GatewayAgentToolExecutor(gateway)
        val tool = adapter.listAuthorizedTools().single()
        val args = buildJsonObject { put("title", "t"); put("content", "c") }
        suspend fun read() = checkNotNull(adapter.executeTool(
            AgentToolCallRequest(tool.trustRef, tool.aapToolName, args)
        ).also { assertTrue(it.isSuccess) }.readRouteCurrent)
        val old = read()
        store.grant(app.identity, "notes.write")
        store.revoke(app.identity, "notes.write")
        assertTrue(old())
        store.revoke(app.identity, "notes.read")
        store.grant(app.identity, "notes.read")
        assertEquals(tool, adapter.listAuthorizedTools().single())
        assertFalse(old())
        val fresh = read()
        assertTrue(fresh())
        store.revokeAll(app.identity)
        store.grant(app.identity, "notes.read")
        assertFalse(fresh())
        assertFalse(old())
        assertEquals(1, target.opens)
        assertEquals(2, target.calls)
        gateway.shutdown()
    }

    @Test
    fun revocationInsideProviderCannotBeHiddenByRegrantBeforeReceipt() = runTest {
        val target = peer()
        lateinit var rotate: () -> Unit
        target.delegate = InMemoryAapTransport(sampleDispatcher("paos.future", "G1", readOnly = true) { rotate() })
        val gateway = TestCatalog(target).gateway
        val app = gateway.ensureAllApps().single()
        val store = gateway.permissionStore
        store.grant(app.identity, "notes.read")
        rotate = {
            store.revoke(app.identity, "notes.read")
            store.grant(app.identity, "notes.read")
        }
        val adapter = GatewayAgentToolExecutor(gateway)
        val tool = adapter.listAuthorizedTools().single()
        val read = adapter.executeTool(AgentToolCallRequest(tool.trustRef, tool.aapToolName,
            buildJsonObject { put("title", "t"); put("content", "c") }))
        // PhoneGateway re-authorizes just after tools/call. No payload may reach the adapter.
        assertEquals(ToolExecutionStatus.DENIED_PERMISSION, read.status)
        assertNull(read.output)
        assertEquals(1, target.calls)
        gateway.shutdown()
    }

    @Test
    fun alreadyReturnedReadLosesItsLeaseAfterSameGenerationReconnect() = runTest {
        val target = peer()
        target.delegate = InMemoryAapTransport(sampleDispatcher("paos.future", "G1", readOnly = true))
        val gateway = TestCatalog(target).gateway
        val app = gateway.ensureAllApps().single()
        gateway.permissionStore.grant(app.identity, "notes.read")
        val adapter = GatewayAgentToolExecutor(gateway)
        val tool = adapter.listAuthorizedTools().single()
        val args = buildJsonObject { put("title", "t"); put("content", "c") }
        val read = adapter.executeTool(AgentToolCallRequest(tool.trustRef, tool.aapToolName, args))
        assertTrue(read.isSuccess)
        val lease = checkNotNull(read.readRouteCurrent)
        assertTrue(lease())
        gateway.releaseIdleConnections()
        gateway.ensureApps(setOf(app.appId))
        assertEquals(tool, adapter.listAuthorizedTools().single())
        assertFalse(lease())
        assertEquals(1, target.calls)
        gateway.shutdown()
    }

    @Test
    fun staleReadCannotAuthorizeEvidenceAndCompetingServiceBlocksPinnedPrincipal() = runTest {
        val target = peer()
        target.delegate = InMemoryAapTransport(sampleDispatcher("paos.future", "G1", readOnly = true))
        val catalog = TestCatalog(target)
        val gateway = catalog.gateway
        val app = gateway.ensureAllApps().single()
        gateway.permissionStore.grant(app.identity, "notes.read")
        val args = buildJsonObject { put("title", "t"); put("content", "c") }
        target.writing = CompletableDeferred()
        val pending = async { gateway.callTool(app.appId, "notes.get", args) }
        target.dispatched.await()
        gateway.rescanApps()
        target.writing!!.complete(Unit)
        assertTrue(pending.await().envelope.isError)
        assertEquals(AppConnectionStatus.CONNECTED, gateway.apps.value.single().status)
        val sameOwner = peer(key = "other.service").apply { hint = null; principal = app.identity.principalId }
        catalog.peers = listOf(target, sameOwner)
        val result = gateway.ensureApps(setOf(app.appId))
        assertTrue(result.all { it.status == AppConnectionStatus.IDENTITY_CONFLICT })
        assertFalse(target.connected || sameOwner.connected)
        assertEquals(1, target.calls)
        assertEquals(0, sameOwner.calls)
    }

    @Test
    fun duplicateComponentKeysAndDeadPreDispatchRouteAreRefused() = runTest {
        val target = peer()
        val catalog = TestCatalog(target, peer())
        val gateway = catalog.gateway
        assertTrue(gateway.ensureAllApps().isEmpty())
        assertEquals(2, gateway.rejectedEndpoints.value.size)
        assertEquals(0, target.opens)
        catalog.peers = listOf(target)
        val app = gateway.ensureAllApps().single()
        gateway.permissionStore.grant(app.identity, "notes.write")
        val adapter = GatewayAgentToolExecutor(gateway)
        val tool = adapter.listAuthorizedTools().single()
        gateway.onBeforeToolCallDispatchForTests = { _, _ -> target.connected = false }
        val result = adapter.executeTool(AgentToolCallRequest(
            tool.trustRef, tool.aapToolName, buildJsonObject { put("title", "t"); put("content", "c") },
            idempotencyKey = "no-replay"
        ))
        assertEquals(ToolExecutionStatus.DENIED_UNAVAILABLE, result.status)
        assertFalse(result.isOutcomeUncertain)
        assertEquals(1, target.opens)
        assertEquals(0, target.calls)
    }

    @Test fun exactTemplateStillRequiresFreshListAndRejectsDriftOrMismatchedEnvelope() = runTest {
        for (change in listOf("same", "whitespace", "staleId", "permission", "schema", "oversize", "instance")) {
            var mutations = 0
            val one = peer()
            fun api(generation: String) = InMemoryAapTransport(sampleDispatcher("paos.future", generation) { mutations++ })
            one.delegate = api("v1")
            val gateway = TestCatalog(one).gateway
            val app = gateway.ensureAllApps().single()
            gateway.permissionStore.grant(app.identity, "notes.write")
            val adapter = GatewayAgentToolExecutor(gateway)
            val tool = adapter.listAuthorizedTools().single()
            val transport = api(if (change == "instance") "v2" else "v1")
            one.delegate = object : AapTransport {
                override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                    val raw = transport.sendRaw(requestJson, caller, timeoutMs)
                    if (!requestJson.contains("tools/list")) return raw
                    return when (change) {
                        "whitespace" -> " $raw"
                        "staleId" -> raw.replaceFirst("list-", "lost-")
                        "permission" -> raw.replace("notes.write", "notes.other")
                        "schema" -> raw.replace("\"minLength\":1", "\"minLength\":2")
                        "oversize" -> raw + " ".repeat(com.paos.protocol.AapConstants.MAX_PAYLOAD_BYTES)
                        else -> raw
                    }
                }
            }
            val trace = TaskTrace()
            val receipt = withContext(trace) {
                adapter.executeTool(AgentToolCallRequest(
                    tool.trustRef, tool.aapToolName, buildJsonObject { put("title", "aa"); put("content", "private") },
                    idempotencyKey = "stable-001", expectedAppInstanceGeneration = tool.appInstanceGeneration,
                    expectedToolDefinitionHash = tool.toolDefinitionHash()
                ))
            }
            val ok = change == "same" || change == "whitespace"
            assertEquals(change, ok, receipt.isSuccess)
            assertEquals(change, if (ok) 1 else 0, mutations)
            assertEquals(change, change == "same" || change == "instance",
                trace.snapshot().any { it.stage == TraceStage.MANIFEST_HIT })
            assertEquals(change, 1, trace.snapshot().count { it.stage == TraceStage.RPC_LIST })
            assertTrue(trace.snapshot().none { "private" in it.toString() })
            if (change == "instance") assertEquals("APP_INSTANCE_CHANGED", receipt.errorType)
            gateway.shutdown()
        }
    }

    @Test fun failedDiagnosticHistoryCannotTurnCommitIntoUnknownOrEraseDenial() = runTest {
        val p = peer()
        val history = object : CallHistoryStore by InMemoryCallHistoryStore() {
            override fun record(entry: CallHistoryEntry) = error("disk unavailable")
        }
        val gateway = PhoneGateway(TestCatalog(p), InMemoryPermissionStore(), history)
        val app = gateway.ensureAllApps().single()
        val args = buildJsonObject { put("title", "abc"); put("content", "def") }
        suspend fun write() = gateway.callTool(app.appId, "notes.create", args, idempotencyKey = "stable-001",
            verifyToolDefinition = true).envelope
        val trace = TaskTrace()
        withContext(trace) {
            assertEquals("PERMISSION_DENIED", write().error?.data?.errorType)
            gateway.permissionStore.grant(app.identity, "notes.write")
            assertTrue(write().isSuccess)
        }
        assertEquals(1, p.calls)
        assertEquals(2, trace.snapshot().count { it.stage == TraceStage.HISTORY && it.result == TraceResult.ERROR })
        gateway.shutdown()
    }

    @Test fun expiredVerificationReserveNeverDispatchesOrBorrowsTheBusinessWindow() = runTest {
        val target = peer()
        val gateway = TestCatalog(target).gateway
        val app = gateway.ensureAllApps().single()
        gateway.permissionStore.grant(app.identity, "notes.write")
        val delegate = checkNotNull(target.delegate)
        target.delegate = object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                if (requestJson.contains("tools/list")) kotlinx.coroutines.delay(800)
                return delegate.sendRaw(requestJson, caller, timeoutMs)
            }
        }
        val response = gateway.callTool(
            app.appId, "notes.create", buildJsonObject { put("title", "t"); put("content", "c") },
            idempotencyKey = "stable-001", timeoutMs = 5_000, verifyToolDefinition = true, verificationBudgetMs = 500
        ).envelope
        assertEquals("EXECUTION_TIMEOUT", response.error?.data?.errorType)
        assertEquals(JsonPrimitive(false), response.error?.data?.details?.get("dispatched"))
        assertEquals(0, target.calls)
        gateway.shutdown()
    }
}
