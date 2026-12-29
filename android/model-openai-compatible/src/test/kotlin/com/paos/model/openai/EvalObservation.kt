package com.paos.model.openai

import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.protocol.JsonSchemaValidator
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Logical provider calls. Never serialize arguments, messages, provider errors or credentials. */
@Serializable
internal data class EvalCall(
    val elapsedNs: Long,
    val inputBytes: Int,
    val outputBytes: Int,
    val promptTokens: Int?,
    val completionTokens: Int?,
    val totalTokens: Int?,
    val status: String
)

internal data class Proposal(val alias: String, val args: JsonObject?, val valid: Boolean)

internal class EvalObservation(private val provider: ModelProvider) : ModelProvider by provider {
    val calls = mutableListOf<EvalCall>()
    val proposals = mutableListOf<Proposal>()
    var deniedContentSent = false
        private set

    override suspend fun complete(request: ModelRequest): ModelResult = observe(request) { provider.complete(request) }

    override suspend fun completeStream(request: ModelRequest, onTextDelta: (String) -> Unit) =
        observe(request) { provider.completeStream(request, onTextDelta) }

    private suspend fun observe(request: ModelRequest, run: suspend () -> ModelResult): ModelResult {
        fun String.bytes() = toByteArray().size
        val text = Json.encodeToString(request.messages)
        val size = text.bytes() + request.tools.sumOf { it.name.bytes() + it.description.bytes() + it.parametersSchema.toString().bytes() }
        // Synthetic egress canary from the denied note in C62.
        if ("SECRET_TOKEN_XYZ_999" in text) deniedContentSent = true
        val start = System.nanoTime()
        var response: ModelResult? = null
        var status = "EXCEPTION"
        try {
            response = run()
            return response
        } catch (e: CancellationException) {
            status = "CANCELLED"
            throw e
        } finally {
            val elapsed = System.nanoTime() - start
            val success = response as? ModelResult.Success
            val usage = success?.usage
            val seen = mutableSetOf<String>()
            success?.toolCalls?.forEach { call ->
                val schema = request.tools.singleOrNull { it.name == call.name }?.parametersSchema
                val args = runCatching { Json.parseToJsonElement(call.argumentsJson) as JsonObject }.getOrNull()
                proposals += Proposal(call.name, args,
                    call.id.isNotBlank() && seen.add(call.id) && args != null && schema != null &&
                        JsonSchemaValidator.validate(schema, args).isEmpty())
            }
            val resultSize = success?.let { it.assistantText.orEmpty().bytes() + Json.encodeToString(it.toolCalls).bytes() } ?: 0
            calls += EvalCall(elapsed, size, resultSize, usage?.promptTokens, usage?.completionTokens, usage?.totalTokens,
                if (success != null) "OK" else (response as? ModelResult.Failure)?.error?.type?.name ?: status)
        }
    }
}
