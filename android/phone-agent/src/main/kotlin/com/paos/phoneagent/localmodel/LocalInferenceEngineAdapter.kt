package com.paos.phoneagent.localmodel

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.ResponseCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.Session
import com.google.ai.edge.litertlm.SessionConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Result of a single local inference turn.
 */
data class LocalGenerationResult(
    val text: String,
    val ttftMs: Long?,
    val decodeTokensPerSec: Double?,
    val decodeTokenCount: Int?,
    val prefillTokenCount: Int?,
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
        onTokenDelta: (String) -> Unit
    ): LocalGenerationResult

    fun cancelActiveGeneration()

    suspend fun unload()
}

/**
 * Production on-device LLM backend powered by Google LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android:0.8.0`).
 *
 * Uses LiteRT-LM's low-level [Session] streaming API (`generateContentStream`) rather than `Conversation` 0.8.0
 * so Qwen2.5 / Gemma string prompt templates work reliably without JSON content-array Jinja mismatches.
 * - Runs completely on-device with zero network calls.
 * - Executes native C++/JNI initialization and decoding off the Android main thread.
 * - Supports real token streaming via [ResponseCallback] and immediate native cancellation via [Session.cancelProcess].
 */
class LiteRtLmInferenceEngine : LocalInferenceEngine {

    override val backendDisplayName: String = "LiteRT-LM"

    private val engineRef = AtomicReference<Engine?>(null)
    private val activeSessionRef = AtomicReference<Session?>(null)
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
        val engine = try {
            Engine(config).also { it.initialize() }
        } catch (oom: OutOfMemoryError) {
            throw LocalEngineException(
                code = LocalEngineErrorCode.OUT_OF_MEMORY,
                message = "Insufficient device memory to initialize local model.",
                cause = oom
            )
        } catch (linkErr: UnsatisfiedLinkError) {
            throw LocalEngineException(
                code = LocalEngineErrorCode.INCOMPATIBLE,
                message = "Native LiteRT-LM library is incompatible with this device ABI.",
                cause = linkErr
            )
        } catch (t: Throwable) {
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
        onTokenDelta: (String) -> Unit
    ): LocalGenerationResult = withContext(Dispatchers.IO) {
        val engine = engineRef.get()
            ?: throw LocalEngineException(
                code = LocalEngineErrorCode.NOT_LOADED,
                message = "Local model is not loaded."
            )
        cancelRequested.set(false)
        val startedMs = System.currentTimeMillis()
        var firstTokenAtMs: Long? = null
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

        val sessionConfig = SessionConfig(
            samplerConfig = SamplerConfig(
                topK = 40,
                topP = 0.9,
                temperature = temperature.coerceIn(0.0, 1.0)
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

        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val finished = AtomicBoolean(false)

                cont.invokeOnCancellation {
                    cancelRequested.set(true)
                    runCatching {
                        if (session.isAlive) {
                            session.cancelProcess()
                        }
                    }
                }

                session.generateContentStream(
                    listOf(InputData.Text(combinedPrompt)),
                    object : ResponseCallback {
                        override fun onNext(response: String) {
                            if (cancelRequested.get() || !cont.isActive) return
                            if (response.isNotEmpty()) {
                                if (firstTokenAtMs == null) {
                                    firstTokenAtMs = System.currentTimeMillis()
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
                            if (finished.compareAndSet(false, true) && cont.isActive) {
                                if (cancelRequested.get()) {
                                    cont.resumeWithException(CancellationException("Local inference cancelled by user."))
                                } else {
                                    cont.resume(Unit)
                                }
                            }
                        }

                        override fun onError(throwable: Throwable) {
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
                        }
                    }
                )
            }
        } finally {
            activeSessionRef.compareAndSet(session, null)
            runCatching { session.close() }
        }

        val endMs = System.currentTimeMillis()
        val totalMs = (endMs - startedMs).coerceAtLeast(1L)
        val measuredTtft = firstTokenAtMs?.let { (it - startedMs).coerceAtLeast(1L) }
        val decodeDurationMs = firstTokenAtMs?.let { (endMs - it).coerceAtLeast(1L) } ?: totalMs
        val effectiveDecodeTokens = streamedChunks.takeIf { it > 0 }
        val measuredDecodeTps = effectiveDecodeTokens?.let { (it * 1000.0) / decodeDurationMs }
        LocalGenerationResult(
            text = outputBuilder.toString(),
            ttftMs = measuredTtft,
            decodeTokensPerSec = measuredDecodeTps,
            decodeTokenCount = effectiveDecodeTokens,
            prefillTokenCount = (combinedPrompt.length / 3).coerceAtLeast(1),
            totalLatencyMs = totalMs
        )
    }

    override fun cancelActiveGeneration() {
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
            cancelActiveGeneration()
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
