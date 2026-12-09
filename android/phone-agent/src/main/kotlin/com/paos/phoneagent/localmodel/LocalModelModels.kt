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
    val importedAtEpochMs: Long
)

data class LocalModelPerformanceMetrics(
    val lastLoadDurationMs: Long? = null,
    val lastTtftMs: Long? = null,
    val lastDecodeTokensPerSec: Double? = null,
    val lastDecodeTokenCount: Int? = null,
    val lastPrefillTokenCount: Int? = null,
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
    val metrics: LocalModelPerformanceMetrics = LocalModelPerformanceMetrics()
) {
    val isInstalled: Boolean get() = metadata != null && state != LocalModelState.NOT_INSTALLED
    val isReadyForInference: Boolean get() = metadata != null && (state == LocalModelState.READY || state == LocalModelState.GENERATING)

    fun toModelAvailabilityState(): ModelAvailabilityState = when (state) {
        LocalModelState.READY, LocalModelState.GENERATING -> ModelAvailabilityState.READY
        LocalModelState.LOADING, LocalModelState.IMPORTING -> ModelAvailabilityState.LOADING
        LocalModelState.INCOMPATIBLE -> ModelAvailabilityState.INCOMPATIBLE
        LocalModelState.FAILED -> ModelAvailabilityState.FAILED
        LocalModelState.INSTALLED, LocalModelState.NOT_INSTALLED -> ModelAvailabilityState.NOT_INSTALLED
    }
}
