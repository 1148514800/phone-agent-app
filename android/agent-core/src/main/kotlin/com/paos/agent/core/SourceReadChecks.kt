package com.paos.agent.core

import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import com.paos.protocol.CanonicalJson
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import java.time.ZoneId

/**
 * Run-local optimistic read set. Keep digests, never a second copy of raw content.
 * Bind the exact local principal, generation, schema, arguments and response together.
 * A changed page or unreadable source invalidates the write, including a same-key retry.
 */
internal class SourceReadChecks {
    private data class Key(val name: String, val arguments: JsonObject)
    private data class Receipt(val tool: AgentCallableTool, val digest: String)
    private val reads = linkedMapOf<Key, Receipt>()
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.now(zone)

    // Only the ordered parent publishes reads. Send/dispatch checks may run on other
    // threads. Never replace an old lease with a new grant for the same permissions.
    @Volatile private var grants = emptyMap<Pair<String, List<String>>, () -> Boolean>()

    fun retainGrant(tool: AgentCallableTool, current: (() -> Boolean)?) {
        if (current == null || tool.sideEffect != SideEffect.READ_ONLY) return
        val key = tool.trustRef.grantScopeKey to tool.requiredPermissions
        if (key !in grants) grants = grants + (key to current)
    }

    fun grantsCurrent() = grants.values.all { it() }

    /** Keep only the original grant probes, never payloads or the active task, for same-key retry. */
    fun retryGuard(): (() -> String?)? {
        val snapshot = grants.values
        if (snapshot.isEmpty()) return null
        return { if (snapshot.all { it() }) null else "SOURCE_INVALIDATED" }
    }

    fun observe(tool: AgentCallableTool, args: JsonObject, output: JsonObject?) {
        if (tool.sideEffect != SideEffect.READ_ONLY || !tool.trustRef.isLocalBinderTransport) return
        val key = Key(tool.aapToolName, args)
        reads.remove(key)
        if (output == null || tool.appInstanceGeneration.isNullOrBlank()) return
        if (reads.size >= MAX_READS) reads.remove(reads.keys.first())
        reads[key] = Receipt(tool, CanonicalJson.sha256Hex(output))
    }

    fun pin(
        requested: List<Pair<String, JsonObject>>,
        secure: SecureToolExecutor,
        runId: String,
        timeoutMs: Long,
        recheckPolicy: (() -> String?)? = null
    ): (suspend () -> Boolean)? {
        val grantDenial = retryGuard()
        if (requested.isEmpty() && recheckPolicy == null && grantDenial == null) return null
        if (requested.size > MAX_READS) return { false }
        val snapshot = requested.distinct().map { (name, args) ->
            val key = Key(name, args)
            key to (reads[key] ?: return { false })
        }
        val sourceDay = day
        val sourceZone = zone
        return { traceStage(TraceStage.SOURCE) {
            try {
                withTimeoutOrNull(minOf(ActiveDeadline.remaining(), timeoutMs)) {
                    if (grantDenial?.invoke() != null || recheckPolicy?.invoke() != null) return@withTimeoutOrNull false
                    val routes = mutableListOf<Pair<AgentCallableTool, suspend () -> Boolean>>()
                    for ((key, receipt) in snapshot) {
                        val tool = receipt.tool
                        val read = secure.execute(SecureToolExecutionRequest(
                            caller = TrustedCallerPrincipal.localAgent(), runId = runId,
                            trustRef = tool.trustRef, aapToolName = key.name,
                            arguments = key.arguments, expectedToolDefinition = tool, timeoutMs = timeoutMs,
                            preDispatchAuthorize = grantDenial
                        ))
                        read.toolResult.readRouteCurrent?.let { routes += tool to it }
                        val output = read.toolResult.output
                        if (!read.isSuccess || output == null || CanonicalJson.sha256Hex(output) != receipt.digest)
                            return@withTimeoutOrNull false
                    }
                    // A grant can change while a different page is being read.
                    if (snapshot.isNotEmpty()) {
                        val live = secure.authorizedLocalTools()
                        if (snapshot.any { (_, r) -> live.none { it == r.tool } }) return@withTimeoutOrNull false
                        if (routes.any { (tool, route) -> !secure.readCurrent(tool, route) }) return@withTimeoutOrNull false
                    }
                    grantDenial?.invoke() == null && recheckPolicy?.invoke() == null && ZoneId.systemDefault() == sourceZone &&
                        LocalDate.now(sourceZone) == sourceDay
                } == true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                false
            }
        } }
    }

    private companion object { const val MAX_READS = 32 }
}
