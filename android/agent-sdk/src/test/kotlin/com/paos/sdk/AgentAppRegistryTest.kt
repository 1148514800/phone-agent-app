package com.paos.sdk

import com.paos.protocol.AapCodec
import com.paos.protocol.CallerContext
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionOutcome
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAppRegistryTest {

    @Test
    fun registryBuildsValidDispatcherAndEnforcesSchemas() = runTest {
        val registry = AgentAppRegistry.builder("paos.sample", "Sample", "0.1.0")
            .registerTool(
                descriptor = ToolDescriptor(
                    name = "sample.ping",
                    description = "Ping test tool",
                    inputSchema = buildJsonObject {
                        put("type", "object")
                        put("additionalProperties", false)
                    },
                    outputSchema = buildJsonObject {
                        put("type", "object")
                        put("required", JsonArray(listOf(JsonPrimitive("pong"))))
                        put("additionalProperties", false)
                        put("properties", buildJsonObject {
                            put("pong", buildJsonObject { put("type", "boolean") })
                        })
                    },
                    requiredPermissions = listOf("sample.read"),
                    sideEffect = SideEffect.READ_ONLY,
                    idempotency = IdempotencySpec(required = false)
                )
            ) {
                ToolExecutionOutcome(buildJsonObject { put("pong", true) })
            }
            .build()

        val dispatcher = registry.toDispatcher()
        val rawReq = AapCodec.buildRequestJson(
            id = "sdk-1",
            method = "tools/call",
            params = buildJsonObject {
                put("protocolVersion", "0.1")
                put("name", "sample.ping")
                put("arguments", buildJsonObject {})
            }
        )

        val denied = AapCodec.parseResponse(dispatcher.handleRaw(rawReq, CallerContext("c1", emptySet())))
        assertTrue(denied.isError)
        assertEquals("PERMISSION_DENIED", denied.error?.data?.errorType)

        val allowed = AapCodec.parseResponse(dispatcher.handleRaw(rawReq, CallerContext("c1", setOf("sample.read"))))
        assertTrue(allowed.isSuccess)
    }
}
