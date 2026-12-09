package com.paos.phoneagent.localmodel

import com.paos.agent.core.ModelAvailabilityState
import com.paos.agent.core.ModelRoutingMode
import kotlinx.serialization.Serializable

enum class LocalModelState {
    NOT_INSTALLED,
    IMPORTING,
    INSTALLED,
    LOADING,
    READY,
    GENERATING,
    INCOMPATIBLE,
    FAILED
}

enum class LocalInferenceBackend {
    CPU,
    GPU
}

/**
 * Explicitly distinguishes file fingerprint/header integrity checks from trusted-digest verification
 * (Phase 3.7.1 Section 9: never conflate local SHA-256 computation with cryptographic authenticity!).
 */
@Serializable
enum class LocalModelVerificationLevel {
    /** File extension, size, binary magic header, and local SHA-256 fingerprint computed; no external trusted digest provided. */
    FINGERPRINT_AND_HEADER_ONLY,
    /** File matched an explicitly provided expected SHA-256 digest from a trusted source in addition to header/size checks. */
    EXPECTED_SHA256_MATCHED
}

@Serializable
data class LocalModelConfig(
    val routingMode: ModelRoutingMode = ModelRoutingMode.CLOUD,
    val allowCloudFallbackInLocalFirst: Boolean = false,
    val backend: LocalInferenceBackend = LocalInferenceBackend.CPU,
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    val maxContextTokens: Int = DEFAULT_MAX_CONTEXT_TOKENS
) {
    companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS = 512
        const val DEFAULT_MAX_CONTEXT_TOKENS = 2048
        const val MIN_OUTPUT_TOKENS = 64
        const val MAX_OUTPUT_TOKENS = 2048
        const val MIN_CONTEXT_TOKENS = 512
        const val MAX_CONTEXT_TOKENS = 4096
    }
}

@Serializable
data class LocalModelMetadata(
    val modelId: String,
    val displayName: String,
    val fileName: String,
    val format: String, // "litertlm" or "task"
    val sizeBytes: Long,
    val sha256Prefix: String,
    val importedAtEpochMs: Long,
    val sha256Hex: String = sha256Prefix,
    val verificationLevel: LocalModelVerificationLevel = LocalModelVerificationLevel.FINGERPRINT_AND_HEADER_ONLY
)

/**
 * Honest on-device inference performance metrics (Phase 3.7.1 Section 10).
 *
 * Explicitly separates:
 * - [lastStreamedChunks] & [lastDecodeChunksPerSec]: exact streaming callback count & chunks/s.
 * - [lastEstimatedPromptTokens] & [lastEstimatedOutputTokens]: conservative heuristic estimates.
 * - [lastActualPromptTokens], [lastActualOutputTokens], [lastActualDecodeTokensPerSec]: ONLY populated
 *   when the underlying inference runtime exposes real tokenizer counts (`null` for LiteRT-LM 0.8.0 Session).
 */
data class LocalModelPerformanceMetrics(
    val lastLoadDurationMs: Long? = null,
    val lastTtftMs: Long? = null,
    val lastStreamedChunks: Int? = null,
    val lastDecodeChunksPerSec: Double? = null,
    val lastEstimatedPromptTokens: Int? = null,
    val lastEstimatedOutputTokens: Int? = null,
    val lastActualPromptTokens: Int? = null,
    val lastActualOutputTokens: Int? = null,
    val lastActualDecodeTokensPerSec: Double? = null,
    val lastTotalLatencyMs: Long? = null,
    val lastMemoryPssMb: Int? = null
)

data class LocalModelStatusSnapshot(
    val state: LocalModelState = LocalModelState.NOT_INSTALLED,
    val metadata: LocalModelMetadata? = null,
    val config: LocalModelConfig = LocalModelConfig(),
    val backendName: String = "LiteRT-LM",
    val importProgressPercent: Int? = null,
    val errorMessage: String? = null,
    val metrics: LocalModelPerformanceMetrics = LocalModelPerformanceMetrics(),
    val loadedBackend: LocalInferenceBackend? = null,
    val loadedMaxContextTokens: Int? = null
) {
    val isInstalled: Boolean get() = metadata != null && state != LocalModelState.NOT_INSTALLED
    val isReadyForInference: Boolean get() = metadata != null && (state == LocalModelState.READY || state == LocalModelState.GENERATING)

    /**
     * True when the model is currently loaded in memory with a DIFFERENT backend or context length
     * than the user's saved [config], so reload is needed for the change to take effect.
     */
    val requiresReload: Boolean
        get() = (state == LocalModelState.READY || state == LocalModelState.GENERATING) &&
            (loadedBackend != config.backend || loadedMaxContextTokens != config.maxContextTokens)

    fun toModelAvailabilityState(): ModelAvailabilityState = when (state) {
        LocalModelState.READY, LocalModelState.GENERATING -> ModelAvailabilityState.READY
        LocalModelState.LOADING, LocalModelState.IMPORTING -> ModelAvailabilityState.LOADING
        LocalModelState.INCOMPATIBLE -> ModelAvailabilityState.INCOMPATIBLE
        LocalModelState.FAILED -> ModelAvailabilityState.FAILED
        LocalModelState.INSTALLED, LocalModelState.NOT_INSTALLED -> ModelAvailabilityState.NOT_INSTALLED
    }
}
