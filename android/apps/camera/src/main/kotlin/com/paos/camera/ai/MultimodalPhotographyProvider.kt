package com.paos.camera.ai

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe cooperative + socket-abort cancellation signal for in-flight cloud requests.
 * Calling [cancel] immediately invokes all registered abort hooks (e.g. `HttpURLConnection.disconnect()`).
 */
class CancelSignal {
    private val cancelled = AtomicBoolean(false)
    private val hooks = CopyOnWriteArrayList<() -> Unit>()

    val isCancelled: Boolean
        get() = cancelled.get()

    fun registerHook(hook: () -> Unit): () -> Unit {
        hooks.add(hook)
        if (cancelled.get()) {
            runCatching { hook() }
        }
        return { hooks.remove(hook) }
    }

    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            for (h in hooks) {
                runCatching { h() }
            }
            hooks.clear()
        }
    }
}

/**
 * Ephemeral in-memory credentials assembled strictly for one user-initiated request.
 * Never serialized, never logged, and never exposed in UI StateFlows.
 */
data class CloudModelCredentials(
    val baseUrl: String,
    val modelName: String,
    val apiKey: String,
    val timeoutSeconds: Int
) {
    override fun toString(): String =
        "CloudModelCredentials(baseUrl=$baseUrl, modelName=$modelName, apiKey=***REDACTED***, timeoutSeconds=$timeoutSeconds)"
}

data class CloudAnalysisRequest(
    val credentials: CloudModelCredentials,
    val systemPrompt: String,
    val userContextText: String,
    val jpegBytes: ByteArray
)

data class CloudAnalysisRawResult(
    val rawModelText: String,
    val httpStatusCode: Int,
    val uploadAndNetworkMs: Long,
    val cloudResponseMs: Long,
    val modelReturned: String? = null
)

/**
 * Extensible provider contract for cloud multimodal photography models.
 * Phase 0.3 ships [OpenAiMultimodalPhotographyProvider] supporting any OpenAI-compatible vision API.
 */
interface MultimodalPhotographyProvider {
    val providerId: String

    fun analyzeScene(
        request: CloudAnalysisRequest,
        cancelSignal: CancelSignal
    ): Result<CloudAnalysisRawResult>

    fun testConnection(
        credentials: CloudModelCredentials,
        cancelSignal: CancelSignal
    ): ConnectionTestResult
}
