package com.paos.gateway

import com.paos.protocol.AapCodec
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneGatewayTest {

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

    private fun sampleDispatcher(appId: String = "paos.notes", onWrite: () -> Unit = {}): AapDispatcher {
        val writeTool = object : AapToolHandler {
            override val descriptor = ToolDescriptor(
                name = "notes.create",
                description = "Create note",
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
                requiredPermissions = listOf("notes.write"),
                sideEffect = SideEffect.WRITE,
                idempotency = IdempotencySpec(required = true)
            )

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                onWrite()
                return ToolExecutionOutcome(buildJsonObject { put("noteId", "n-1") })
            }
        }
        return AapDispatcher(
            appInfo = AppDescribeResult(appId = appId, appName = "App $appId", appVersion = "0.1.0"),
            handlers = listOf(writeTool)
        )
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
}
