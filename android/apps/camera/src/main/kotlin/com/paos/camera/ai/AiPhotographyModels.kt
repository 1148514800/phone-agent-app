package com.paos.camera.ai

import com.paos.camera.control.AiPhotographyPolicy
import com.paos.camera.control.AiPolicyApplicationResult
import com.paos.camera.control.NormalizedRect
import com.paos.camera.control.WhiteBalancePreset
import com.paos.camera.model.CaptureResultSnapshot
import kotlinx.serialization.Serializable
import kotlin.math.ceil

/**
 * Non-secret cloud multimodal model configuration persisted in SharedPreferences.
 * API Key is NEVER stored inside this object or logged anywhere.
 */
@Serializable
data class CloudModelConfig(
    val baseUrl: String = DEFAULT_BASE_URL,
    val modelName: String = "",
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val hasApiKey: Boolean = false
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && modelName.isNotBlank() && hasApiKey

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_TIMEOUT_SECONDS = 25
        const val MIN_TIMEOUT_SECONDS = 5
        const val MAX_TIMEOUT_SECONDS = 90
    }
}

/**
 * Lightweight 16x12 luminance fingerprint computed with pure arithmetic from the Y plane
 * (zero local AI models). Used to verify whether the scene significantly changed while
 * an async cloud analysis request was in flight.
 */
@Serializable
data class SceneFingerprint(
    val gridWidth: Int = GRID_WIDTH,
    val gridHeight: Int = GRID_HEIGHT,
    /** Normalized [0f..1f] luminance values of size gridWidth * gridHeight. */
    val cells: List<Float>,
    val meanLuma: Float,
    val stdLuma: Float
) {
    companion object {
        const val GRID_WIDTH = 16
        const val GRID_HEIGHT = 12
    }
}

/**
 * Single full-frame preview-resolution snapshot captured strictly on explicit user click
 * of the "AI Analyze" button. Kept strictly in memory (never written to MediaStore / gallery).
 */
data class CapturedAnalysisFrame(
    val jpegBytes: ByteArray,
    val imageWidth: Int,
    val imageHeight: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val jpegQuality: Int,
    val sessionGeneration: Long,
    val cameraId: String,
    val activePhysicalCameraId: String?,
    val zoomRatio: Float,
    val sensorOrientation: Int,
    val displayRotationDegrees: Int,
    val isFrontFacing: Boolean,
    val sensorTimestampNs: Long?,
    val capturedAtMs: Long,
    val telemetrySnapshot: CaptureResultSnapshot?,
    val sceneFingerprint: SceneFingerprint?,
    val frameCaptureMs: Long,
    val imageProcessingMs: Long,
    val analysisId: Long = 0
) {
    val byteCount: Int get() = jpegBytes.size
}

/**
 * Per-parameter user mutation epochs captured when an AI analysis starts.
 * If the user manually adjusts a specific parameter while cloud inference is in flight,
 * that parameter's epoch advances and the older AI response will NOT overwrite it.
 */
@Serializable
data class UserParameterEpochs(
    val globalEpoch: Long = 0L,
    val shutterEpoch: Long = 0L,
    val isoEpoch: Long = 0L,
    val evEpoch: Long = 0L,
    val focusEpoch: Long = 0L,
    val whiteBalanceEpoch: Long = 0L
)

@Serializable
enum class AiShutterPreference {
    AUTO,
    FAST_FREEZE,
    BALANCED,
    SLOW_BRIGHT,
    LONG_EXPOSURE,
    TARGET_NS
}

@Serializable
enum class AiIsoPreference {
    AUTO,
    LOW_NOISE,
    BALANCED,
    HIGH_SENSITIVITY,
    TARGET_ISO
}

@Serializable
enum class AiExposureStrategyType {
    AUTO_BALANCED,
    PROTECT_HIGHLIGHTS,
    LIFT_SHADOWS,
    FREEZE_MOTION,
    LOW_NOISE_PRIORITY,
    LONG_EXPOSURE
}

@Serializable
enum class AiFocusStrategyType {
    CONTINUOUS_AUTO,
    SUBJECT_BOX,
    INFINITY_LANDSCAPE,
    MACRO_CLOSEUP
}

@Serializable
enum class AiWbStrategyType {
    AUTO,
    NATURAL_NEUTRAL,
    WARM_TONE,
    COOL_TONE,
    PRESET,
    APPROXIMATE_KELVIN
}

/**
 * Validated structured output returned by the cloud multimodal photography model.
 * Guaranteed free of disallowed directives (lens switching, zoom changes, auto-shutter, lock overrides).
 */
@Serializable
data class AiSceneStrategyResponse(
    val sceneSummary: String,
    val primarySubject: String,
    val exposureStrategy: AiExposureStrategyType,
    val shutterPreference: AiShutterPreference,
    val isoPreference: AiIsoPreference,
    val evBiasSteps: Int? = null,
    val focusStrategy: AiFocusStrategyType,
    val subjectBox: NormalizedRect? = null,
    val whiteBalanceStrategy: AiWbStrategyType,
    val whiteBalancePreset: WhiteBalancePreset? = null,
    val approximateKelvin: Int? = null,
    val rationale: String,
    val validationWarnings: List<String> = emptyList(),
    val policy: AiPhotographyPolicy
)

/**
 * End-to-end 7-stage latency breakdown recorded for every AI analysis invocation.
 */
@Serializable
data class AiAnalysisTimings(
    val frameCaptureMs: Long = 0L,
    val imageProcessingMs: Long = 0L,
    val uploadAndNetworkMs: Long = 0L,
    val cloudResponseMs: Long = 0L,
    val strategyParseMs: Long = 0L,
    val parameterApplyVerifyMs: Long? = null,
    val totalEndToEndMs: Long = 0L
) {
    fun compactSummary(): String {
        val applyStr = parameterApplyVerifyMs?.let { "${it}ms" } ?: "--"
        return "cap=${frameCaptureMs}ms proc=${imageProcessingMs}ms net=${uploadAndNetworkMs}ms " +
            "cloud=${cloudResponseMs}ms parse=${strategyParseMs}ms apply=$applyStr total=${totalEndToEndMs}ms"
    }
}

@Serializable
data class LatencyPercentiles(
    val count: Int,
    val p50Ms: Long,
    val p90Ms: Long,
    val minMs: Long,
    val maxMs: Long,
    val meanMs: Long
) {
    companion object {
        fun compute(samplesMs: List<Long>): LatencyPercentiles {
            if (samplesMs.isEmpty()) {
                return LatencyPercentiles(0, 0L, 0L, 0L, 0L, 0L)
            }
            val sorted = samplesMs.sorted()
            val n = sorted.size
            fun percentile(p: Double): Long {
                val idx = (ceil(p * n).toInt() - 1).coerceIn(0, n - 1)
                return sorted[idx]
            }
            return LatencyPercentiles(
                count = n,
                p50Ms = percentile(0.50),
                p90Ms = percentile(0.90),
                minMs = sorted.first(),
                maxMs = sorted.last(),
                meanMs = sorted.sum() / n
            )
        }
    }
}

@Serializable
enum class SceneValidityStatus {
    VALID,
    STALE_SESSION_OR_LENS_CHANGED,
    STALE_ZOOM_CHANGED,
    STALE_ORIENTATION_CHANGED,
    UNVERIFIABLE,
    STALE_EXPIRED,
    STALE_SCENE_CHANGED
}

@Serializable
data class SceneValidityResult(
    val status: SceneValidityStatus,
    val elapsedMs: Long,
    val lumaMad: Float? = null,
    val lumaCorrelation: Float? = null,
    val reason: String
) {
    val isValid: Boolean get() = status == SceneValidityStatus.VALID
}

@Serializable
enum class AiAnalysisStatus {
    IDLE,
    CAPTURING_FRAME,
    UPLOADING_AND_ANALYZING,
    APPLYING,
    SUBMITTED,
    PARTIAL,
    APPLIED,
    STALE_AWAITING_CONFIRM,
    CANCELLED,
    FAILED
}

data class PendingStaleAiStrategy(
    val analysisId: Long,
    val sessionGeneration: Long,
    val cameraId: String,
    val capturedAtMs: Long,
    val physicalId: String?,
    val zoom: Float,
    val rotation: Int,
    val startedAtUserEpochs: UserParameterEpochs,
    val strategy: AiSceneStrategyResponse,
    val timings: AiAnalysisTimings,
    val validity: SceneValidityResult
)

/**
 * UI-observable state for the Phase 0.3 Cloud Multimodal AI Photography workflow.
 */
data class AiAnalysisState(
    val status: AiAnalysisStatus = AiAnalysisStatus.IDLE,
    val analysisId: Long = 0L,
    val userIntent: String = "",
    val latestStrategy: AiSceneStrategyResponse? = null,
    val lastApplicationResult: AiPolicyApplicationResult? = null,
    val userEditedAfterStartSkipped: List<String> = emptyList(),
    val timings: AiAnalysisTimings? = null,
    val sceneValidity: SceneValidityResult? = null,
    val pendingStaleStrategy: PendingStaleAiStrategy? = null,
    val uploadedByteCount: Int? = null,
    val uploadedDimensions: String? = null,
    val canUndoAi: Boolean = false,
    val manuallyEdited: Boolean = false,
    val errorMessage: String? = null
) {
    val waitingForFraming: Boolean
        get() = status == AiAnalysisStatus.STALE_AWAITING_CONFIRM && pendingStaleStrategy != null

    val isInFlight: Boolean
        get() = waitingForFraming || status == AiAnalysisStatus.CAPTURING_FRAME ||
            status == AiAnalysisStatus.UPLOADING_AND_ANALYZING ||
            status == AiAnalysisStatus.APPLYING || status == AiAnalysisStatus.SUBMITTED
}

data class ConnectionTestResult(
    val success: Boolean,
    val httpStatusCode: Int? = null,
    val latencyMs: Long = 0L,
    val message: String,
    val modelEcho: String? = null
)
