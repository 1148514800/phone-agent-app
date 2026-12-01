package com.paos.test.fixtures

import android.content.Context
import android.os.Process
import com.paos.protocol.AapCodec
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.AapJsonNumbers
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionOutcome
import com.paos.sdk.AgentAapService
import com.paos.sdk.AgentAppRegistry
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Test fixture simulating real blocking Binder latency AND real commit-then-crash process death
 * during a write operation, backed by synchronous SharedPreferences persistence so E2E tests prove:
 * 1. Synchronous Binder call times out promptly with EXECUTION_TIMEOUT.
 * 2. Remote write still completes despite client timeout / cancellation.
 * 3. Remote process committing to disk then crashing (DeadObjectException before reply) maps to
 *    OUTCOME_UNKNOWN and retrying with the SAME idempotencyKey replays original output with ZERO duplicates!
 */
class SlowBinderFixtureService : AgentAapService() {

    @Serializable
    private data class SavedItem(val itemId: String, val title: String)

    @Serializable
    private data class IdemEntry(val hash: String, val outputJson: String)

    @Serializable
    private data class PersistedState(
        val items: List<SavedItem> = emptyList(),
        val idemStore: Map<String, IdemEntry> = emptyMap()
    )

    private val lock = Any()

    private fun loadState(): PersistedState {
        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_STATE, null) ?: return PersistedState()
        return runCatching { AapCodec.json.decodeFromString(PersistedState.serializer(), raw) }
            .getOrDefault(PersistedState())
    }

    private fun saveStateSync(state: PersistedState) {
        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_STATE, AapCodec.json.encodeToString(state)).commit()
    }

    override fun createDispatcher(): AapDispatcher {
        val slowCreate = ToolDescriptor(
            name = "slow.create",
            description = "Slow idempotent write for real Binder timeout and crash-after-commit testing.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("title"), JsonPrimitive("delayMs"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("title", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 100) })
                    put("delayMs", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 5000) })
                    put("crashAfterCommit", buildJsonObject { put("type", "boolean") })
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
            idempotency = IdempotencySpec(required = true),
            outputDataClassification = DataClassification.METADATA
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
            idempotency = IdempotencySpec(required = false),
            outputDataClassification = DataClassification.METADATA
        )

        return AgentAppRegistry.builder("paos.test.slow", "PAOS Slow Binder Fixture", "0.2.0")
            .registerTool(slowCreate) { ctx ->
                val title = ctx.arguments.getValue("title").jsonPrimitive.content
                val delayMs = AapJsonNumbers.requireStrictInt(ctx.arguments["delayMs"], "delayMs").toLong()
                val crashAfterCommit = (ctx.arguments["crashAfterCommit"] as? JsonPrimitive)?.booleanOrNull ?: false
                val compositeKey = "${ctx.caller.callerId}|${ctx.toolName}|${ctx.idempotencyKey!!}"

                // Simulate slow blocking work on the remote service BEFORE committing
                if (delayMs > 0L) {
                    Thread.sleep(delayMs)
                }

                val outcome = synchronized(lock) {
                    val state = loadState()
                    val existing = state.idemStore[compositeKey]
                    if (existing != null) {
                        if (existing.hash == ctx.canonicalArgsHash) {
                            val savedOut = AapCodec.json.parseToJsonElement(existing.outputJson).jsonObject
                            return@synchronized ToolExecutionOutcome(output = savedOut, replayed = true) to false
                        } else {
                            throw AapException(AapErrorType.IDEMPOTENCY_CONFLICT, "Conflicting arguments for idempotencyKey")
                        }
                    }

                    val item = SavedItem(UUID.randomUUID().toString(), title)
                    val updatedItems = state.items + item
                    val out = buildJsonObject {
                        put("itemId", item.itemId)
                        put("title", item.title)
                        put("totalCount", updatedItems.size)
                    }
                    val outJson = AapCodec.json.encodeToString(JsonObject.serializer(), out)
                    val updatedStore = state.idemStore + (compositeKey to IdemEntry(ctx.canonicalArgsHash, outJson))
                    saveStateSync(PersistedState(items = updatedItems, idemStore = updatedStore))
                    ToolExecutionOutcome(output = out, replayed = false) to crashAfterCommit
                }

                // If crashAfterCommit was requested on first commit, terminate process BEFORE returning Binder reply!
                if (outcome.second) {
                    Process.killProcess(Process.myPid())
                }
                outcome.first
            }
            .registerTool(slowCount) {
                val count = synchronized(lock) { loadState().items.size }
                ToolExecutionOutcome(output = buildJsonObject { put("totalCount", count) })
            }
            .build()
            .toDispatcher()
    }

    override fun pinnedCertSha256(): String? = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }

    companion object {
        private const val PREFS_NAME = "paos_slow_fixture_store_v2"
        private const val KEY_STATE = "persisted_state"
    }
}
