package com.paos.test.fixtures

import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.AapJsonNumbers
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionOutcome
import com.paos.sdk.AgentAapService
import com.paos.sdk.AgentAppRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Test fixture simulating real blocking Binder latency during a write operation,
 * while implementing atomic in-process idempotency so E2E tests can prove:
 * 1. Synchronous Binder call times out promptly with EXECUTION_TIMEOUT.
 * 2. Remote write still completes despite client timeout.
 * 3. Retrying with the SAME idempotencyKey replays original output with ZERO duplicates.
 */
class SlowBinderFixtureService : AgentAapService() {

    private data class SavedItem(val itemId: String, val title: String)
    private data class IdemEntry(val hash: String, val output: JsonObject)

    private val lock = Any()
    private val items = mutableListOf<SavedItem>()
    private val idemStore = mutableMapOf<Triple<String, String, String>, IdemEntry>()

    override fun createDispatcher(): AapDispatcher {
        val slowCreate = ToolDescriptor(
            name = "slow.create",
            description = "Slow idempotent write for real Binder timeout testing.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("title"), JsonPrimitive("delayMs"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("title", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 100) })
                    put("delayMs", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 5000) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("itemId"), JsonPrimitive("title"), JsonPrimitive("totalCount"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("itemId", buildJsonObject { put("type", "string") })
                    put("title", buildJsonObject { put("type", "string") })
                    put("totalCount", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                })
            },
            requiredPermissions = listOf("slow.write"),
            sideEffect = SideEffect.WRITE,
            idempotency = IdempotencySpec(required = true)
        )

        val slowCount = ToolDescriptor(
            name = "slow.count",
            description = "Returns number of committed items in SlowBinderFixtureService.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("totalCount"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("totalCount", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                })
            },
            requiredPermissions = listOf("slow.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotency = IdempotencySpec(required = false)
        )

        return AgentAppRegistry.builder("paos.test.slow", "PAOS Slow Binder Fixture", "0.1.1")
            .registerTool(slowCreate) { ctx ->
                val title = ctx.arguments.getValue("title").jsonPrimitive.content
                val delayMs = AapJsonNumbers.requireStrictInt(ctx.arguments["delayMs"], "delayMs").toLong()
                val key = Triple(ctx.caller.callerId, ctx.toolName, ctx.idempotencyKey!!)

                // Simulate slow blocking work on the remote service BEFORE committing
                if (delayMs > 0L) {
                    Thread.sleep(delayMs)
                }

                synchronized(lock) {
                    val existing = idemStore[key]
                    if (existing != null) {
                        if (existing.hash == ctx.canonicalArgsHash) {
                            return@registerTool ToolExecutionOutcome(output = existing.output, replayed = true)
                        } else {
                            throw AapException(AapErrorType.IDEMPOTENCY_CONFLICT, "Conflicting arguments for idempotencyKey")
                        }
                    }

                    val item = SavedItem(UUID.randomUUID().toString(), title)
                    items.add(item)
                    val out = buildJsonObject {
                        put("itemId", item.itemId)
                        put("title", item.title)
                        put("totalCount", items.size)
                    }
                    idemStore[key] = IdemEntry(ctx.canonicalArgsHash, out)
                    ToolExecutionOutcome(output = out, replayed = false)
                }
            }
            .registerTool(slowCount) {
                val count = synchronized(lock) { items.size }
                ToolExecutionOutcome(output = buildJsonObject { put("totalCount", count) })
            }
            .build()
            .toDispatcher()
    }

    override fun pinnedCertSha256(): String? = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
}
