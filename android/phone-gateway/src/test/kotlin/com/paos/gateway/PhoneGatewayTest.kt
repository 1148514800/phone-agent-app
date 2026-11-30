package com.paos.gateway

import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapToolHandler
import com.paos.protocol.AppDescribeResult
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

    private fun fakeDiscovery(transport: InMemoryAapTransport, appId: String = "paos.notes"): EndpointDiscovery {
        return object : EndpointDiscovery {
            override suspend fun discover(): DiscoveryResult = DiscoveryResult(
                trustedEndpoints = listOf(
                    DiscoveredEndpoint(
                        endpointKey = "com.paos.notes/.agent.NotesAgentService",
                        packageName = "com.paos.notes",
                        serviceName = "com.paos.notes.agent.NotesAgentService",
                        verifiedUid = 10100,
                        certSha256 = "abcd1234",
                        transport = transport
                    )
                ),
                rejectedEndpoints = emptyList()
            )
        }
    }

    private fun sampleDispatcher(onWrite: () -> Unit = {}): AapDispatcher {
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
            appInfo = AppDescribeResult(appId = "paos.notes", appName = "PAOS Notes", appVersion = "0.1.0"),
            handlers = listOf(writeTool)
        )
    }

    @Test
    fun defaultDenyPermissionAndRevocationBlocksWrites() = runTest {
        var writes = 0
        val transport = InMemoryAapTransport(sampleDispatcher { writes++ })
        val perms = InMemoryPermissionStore()
        val history = InMemoryCallHistoryStore()
        val gateway = PhoneGateway(fakeDiscovery(transport), perms, history)

        val apps = gateway.rescanApps()
        assertEquals(1, apps.size)
        assertEquals(AppConnectionStatus.CONNECTED, apps.first().status)

        // Default deny: write must fail without reaching provider
        val denied = gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject { put("title", "Secret"); put("content", "Private Body") },
            idempotencyKey = "idem-test-001"
        )
        assertTrue(denied.envelope.isError)
        assertEquals(AapErrorType.PERMISSION_DENIED.name, denied.envelope.error?.data?.errorType)
        assertEquals(0, writes)

        // Ensure private note content is redacted in history
        val summary = history.history.value.first().argumentsSummary
        assertFalse("Private note content must not appear in history", summary.contains("Private Body"))
        assertTrue(summary.contains("redacted"))

        // Grant permission -> succeeds
        perms.grant("paos.notes", "notes.write")
        val ok = gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject { put("title", "Allowed"); put("content", "Body") },
            idempotencyKey = "idem-test-002"
        )
        assertTrue(ok.envelope.isSuccess)
        assertEquals(1, writes)

        // Revoke permission -> blocked again
        perms.revoke("paos.notes", "notes.write")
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
    fun handlesUnavailableAppGracefullyWithoutCrash() = runTest {
        val transport = InMemoryAapTransport(sampleDispatcher())
        val perms = InMemoryPermissionStore().apply { grant("paos.notes", "notes.write") }
        val gateway = PhoneGateway(fakeDiscovery(transport), perms, InMemoryCallHistoryStore())
        gateway.rescanApps()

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
}
