package com.paos.phoneagent.localmodel

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.ResponseCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.Session
import com.google.ai.edge.litertlm.SessionConfig
import com.paos.agent.core.ConservativeTokenEstimator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Honest result of a single local inference turn (Phase 3.7.1 Section 10).
 *
 * Explicitly separates:
 * - [streamedChunks] & [decodeChunksPerSec]: exact streaming callback metrics (`chunks/s`).
 * - [estimatedPromptTokens] & [estimatedOutputTokens]: conservative heuristic estimates.
 * - [actualPromptTokens], [actualOutputTokens], [actualDecodeTokensPerSec]: real tokenizer counts
 *   ONLY when exposed by the underlying engine (`null` for LiteRT-LM 0.8.0 `Session`).
 */
data class LocalGenerationResult(
    val text: String,
    val ttftMs: Long?,
    val streamedChunks: Int,
    val decodeChunksPerSec: Double?,
    val estimatedPromptTokens: Int,
    val estimatedOutputTokens: Int,
    val actualPromptTokens: Int? = null,
    val actualOutputTokens: Int? = null,
    val actualDecodeTokensPerSec: Double? = null,
    val totalLatencyMs: Long
)

/**
 * Pluggable interface for on-device LLM inference engines (Phase 3.7 implements Google LiteRT-LM 0.8.0;
 * future backends such as llama.cpp or MLC-LLM can implement this interface cleanly).
 */
interface LocalInferenceEngine {
    val backendDisplayName: String
    val isLoaded: Boolean

    suspend fun load(
        modelFile: File,
        cacheDir: File,
        backend: LocalInferenceBackend,
        maxContextTokens: Int
    ): Long // load duration in ms

    suspend fun generate(
        systemPrompt: String?,
        userPrompt: String,
        maxOutputTokens: Int,
        temperature: Double = 0.2,
        generationId: Long = 0L,
        onTokenDelta: (String) -> Unit
    ): LocalGenerationResult

    /**
     * Cancels the currently active generation.
     * When [expectedGenerationId] is non-null, ONLY cancels if it matches the currently executing
     * generation, preventing late cancellation of an older request from aborting a newer request.
     */
    fun cancelActiveGeneration(expectedGenerationId: Long? = null)

    suspend fun unload()
}

/**
 * Production on-device LLM backend powered by Google LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android:0.8.0`).
 *
 * Uses LiteRT-LM's low-level [Session] streaming API (`generateContentStream`) rather than `Conversation` 0.8.0
 * so Qwen2.5 / Gemma string prompt templates work reliably without JSON content-array Jinja mismatches.
 * Note: LiteRT-LM 0.8.0's [Session] API does not expose native tokenizer token counts (`BenchmarkInfo` exists
 * only on `Conversation`), so `actualPromptTokens` / `actualOutputTokens` are explicitly reported as `null`
 * while exact `streamedChunks` (`chunks/s`) and conservative estimates are reported separately.
 */
class LiteRtLmInferenceEngine : LocalInferenceEngine {

    override val backendDisplayName: String = "LiteRT-LM"

    private val engineRef = AtomicReference<Engine?>(null)
    private val activeSessionRef = AtomicReference<Session?>(null)
    private val activeGenId = AtomicLong(0L)
    private val cancelRequested = AtomicBoolean(false)

    override val isLoaded: Boolean
        get() = engineRef.get()?.let { runCatching { it.isInitialized() }.getOrDefault(false) } == true

    override suspend fun load(
        modelFile: File,
        cacheDir: File,
        backend: LocalInferenceBackend,
        maxContextTokens: Int
    ): Long = withContext(Dispatchers.IO) {
        unload()
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        val startedMs = System.currentTimeMillis()
        val litertBackend = when (backend) {
            LocalInferenceBackend.CPU -> Backend.CPU
            LocalInferenceBackend.GPU -> Backend.GPU
        }
        val config = EngineConfig(
            modelPath = modelFile.absolutePath,
            backend = litertBackend,
            maxNumTokens = maxContextTokens.coerceIn(
                LocalModelConfig.MIN_CONTEXT_TOKENS,
                LocalModelConfig.MAX_CONTEXT_TOKENS
            ),
            cacheDir = cacheDir.absolutePath
        )
        var createdEngine: Engine? = null
        val engine = try {
            createdEngine = Engine(config)
            createdEngine.initialize()
            createdEngine
        } catch (oom: OutOfMemoryError) {
            runCatching { createdEngine?.close() }
            throw LocalEngineException(
                code = LocalEngineErrorCode.OUT_OF_MEMORY,
                message = "Insufficient device memory to initialize local model.",
                cause = oom
            )
        } catch (linkErr: UnsatisfiedLinkError) {
            runCatching { createdEngine?.close() }
            throw LocalEngineException(
                code = LocalEngineErrorCode.INCOMPATIBLE,
                message = "Native LiteRT-LM library is incompatible with this device ABI.",
                cause = linkErr
            )
        } catch (t: Throwable) {
            runCatching { createdEngine?.close() }
            throw LocalEngineException(
                code = LocalEngineErrorCode.LOAD_FAILED,
                message = "Failed to initialize LiteRT-LM engine: ${t.message?.take(200) ?: t.javaClass.simpleName}",
                cause = t
            )
        }
        engineRef.set(engine)
        (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
    }

    override suspend fun generate(
        systemPrompt: String?,
        userPrompt: String,
        maxOutputTokens: Int,
        temperature: Double,
        generationId: Long,
        onTokenDelta: (String) -> Unit
    ): LocalGenerationResult = withContext(Dispatchers.IO) {
        val engine = engineRef.get()
            ?: throw LocalEngineException(
                code = LocalEngineErrorCode.NOT_LOADED,
                message = "Local model is not loaded."
            )
        activeGenId.set(generationId)
        cancelRequested.set(false)
        val startedMs = System.currentTimeMillis()
        var firstChunkAtMs: Long? = null
        val outputBuilder = StringBuilder()
        var streamedChunks = 0
        val effectiveMaxOut = maxOutputTokens.coerceIn(
            LocalModelConfig.MIN_OUTPUT_TOKENS,
            LocalModelConfig.MAX_OUTPUT_TOKENS
        )
        val maxChunksGuard = (effectiveMaxOut * 2).coerceAtMost(4096)

        val combinedPrompt = buildString {
            if (!systemPrompt.isNullOrBlank()) {
                append(systemPrompt.trim())
                append("\n\n")
            }
            append(userPrompt.trim())
        }

        val clampedTemp = temperature.coerceIn(0.0, 1.0)
        val sessionConfig = SessionConfig(
            samplerConfig = SamplerConfig(
                topK = if (clampedTemp <= 0.05) 1 else 40,
                topP = if (clampedTemp <= 0.05) 1.0 else 0.9,
                temperature = clampedTemp
            )
        )

        val session = try {
            engine.createSession(sessionConfig)
        } catch (oom: OutOfMemoryError) {
            throw LocalEngineException(
                code = LocalEngineErrorCode.OUT_OF_MEMORY,
                message = "Out of memory while creating local inference session.",
                cause = oom
            )
        } catch (t: Throwable) {
            throw LocalEngineException(
                code = LocalEngineErrorCode.INFERENCE_FAILED,
                message = "Failed to start local inference session: ${t.message?.take(200) ?: t.javaClass.simpleName}",
                cause = t
            )
        }

        activeSessionRef.set(session)
        val callbackExitedLatch = CountDownLatch(1)

        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val finished = AtomicBoolean(false)

                cont.invokeOnCancellation {
                    if (activeGenId.get() == generationId) {
                        cancelRequested.set(true)
                        runCatching {
                            if (session.isAlive) {
                                session.cancelProcess()
                            }
                        }
                    }
                }

                session.generateContentStream(
                    listOf(InputData.Text(combinedPrompt)),
                    object : ResponseCallback {
                        override fun onNext(response: String) {
                            if (cancelRequested.get() || !cont.isActive) return
                            if (response.isNotEmpty()) {
                                if (firstChunkAtMs == null) {
                                    firstChunkAtMs = System.currentTimeMillis()
                                }
                                outputBuilder.append(response)
                                streamedChunks++
                                runCatching { onTokenDelta(response) }
                                if (streamedChunks >= maxChunksGuard || outputBuilder.length >= effectiveMaxOut * 6) {
                                    runCatching {
                                        if (session.isAlive) {
                                            session.cancelProcess()
                                        }
                                    }
                                }
                            }
                        }

                        override fun onDone() {
                            try {
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    if (cancelRequested.get()) {
                                        cont.resumeWithException(CancellationException("Local inference cancelled by user."))
                                    } else {
                                        cont.resume(Unit)
                                    }
                                }
                            } finally {
                                callbackExitedLatch.countDown()
                            }
                        }

                        override fun onError(throwable: Throwable) {
                            try {
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    if (cancelRequested.get()) {
                                        cont.resumeWithException(CancellationException("Local inference cancelled by user."))
                                    } else if (throwable is OutOfMemoryError) {
                                        cont.resumeWithException(
                                            LocalEngineException(
                                                code = LocalEngineErrorCode.OUT_OF_MEMORY,
                                                message = "Out of memory during local inference.",
                                                cause = throwable
                                            )
                                        )
                                    } else {
                                        cont.resumeWithException(
                                            LocalEngineException(
                                                code = LocalEngineErrorCode.INFERENCE_FAILED,
                                                message = "Local inference error: ${throwable.message?.take(200) ?: throwable.javaClass.simpleName}",
                                                cause = throwable
                                            )
                                        )
                                    }
                                }
                            } finally {
                                callbackExitedLatch.countDown()
                            }
                        }
                    }
                )
            }
        } finally {
            activeSessionRef.compareAndSet(session, null)
            activeGenId.compareAndSet(generationId, 0L)
            // Phase 3.8.1 native teardown guard: wait for LiteRT-LM's C++ callback thread to exit
            // onDone()/onError() and unwind GenerateContentStream before destroying the native Session.
            runCatching { callbackExitedLatch.await(1_000L, TimeUnit.MILLISECONDS) }
            runCatching { Thread.sleep(80L) }
            runCatching { session.close() }
        }

        val endMs = System.currentTimeMillis()
        val totalMs = (endMs - startedMs).coerceAtLeast(1L)
        val measuredTtft = firstChunkAtMs?.let { (it - startedMs).coerceAtLeast(1L) }
        val decodeDurationMs = firstChunkAtMs?.let { (endMs - it).coerceAtLeast(1L) } ?: totalMs
        val outputText = outputBuilder.toString()
        val measuredChunksPerSec = streamedChunks.takeIf { it > 0 }?.let { (it * 1000.0) / decodeDurationMs }
        LocalGenerationResult(
            text = outputText,
            ttftMs = measuredTtft,
            streamedChunks = streamedChunks,
            decodeChunksPerSec = measuredChunksPerSec,
            estimatedPromptTokens = ConservativeTokenEstimator.estimateTokens(combinedPrompt),
            estimatedOutputTokens = ConservativeTokenEstimator.estimateTokens(outputText),
            actualPromptTokens = null, // LiteRT-LM 0.8.0 Session API does not expose native tokenizer counts
            actualOutputTokens = null,
            actualDecodeTokensPerSec = null,
            totalLatencyMs = totalMs
        )
    }

    override fun cancelActiveGeneration(expectedGenerationId: Long?) {
        if (expectedGenerationId != null && activeGenId.get() != expectedGenerationId) {
            return
        }
        cancelRequested.set(true)
        val active = activeSessionRef.get()
        if (active != null) {
            runCatching {
                if (active.isAlive) {
                    active.cancelProcess()
                }
            }
        }
    }

    override suspend fun unload() {
        withContext(Dispatchers.IO) {
            cancelActiveGeneration(null)
            val old = engineRef.getAndSet(null)
            if (old != null) {
                runCatching { old.close() }
            }
        }
    }
}

enum class LocalEngineErrorCode {
    NOT_LOADED,
    INCOMPATIBLE,
    OUT_OF_MEMORY,
    LOAD_FAILED,
    INFERENCE_FAILED
}

class LocalEngineException(
    val code: LocalEngineErrorCode,
    override val message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
