package com.paos.camera.control

import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Lightweight, deterministic pure-JVM closed-loop exposure feedback controller used when
 * a device does NOT expose native Camera2 `CONTROL_AE_PRIORITY_MODE` (API 36+).
 *
 * Driven by low-resolution center-weighted preview Y-plane luma (`measuredLuma01 in [0, 1]`):
 * - Linearizes sRGB luma (`luma^2.2`) against 18% middle-gray shifted by user EV compensation.
 * - Uses deadband (`±0.18 EV`), proportional damping (`k = 0.60`), per-step slew limit (`±1.5 EV`),
 *   pipeline settle interval (`max(280ms, shutterMs + 160ms)`), and minimum-delta gating to prevent
 *   oscillation, visible flicker, or redundant CaptureRequest spam.
 * - NEVER alters the user's locked parameter (Shutter in Shutter-Priority; ISO in ISO-Priority).
 */
class LocalExposureFeedbackSolver(
    private val targetLinearMiddleGray: Double = 0.18,
    private val deadbandStops: Double = 0.18,
    private val dampingGain: Double = 0.60,
    private val maxStepStops: Double = 1.50
) {
    enum class PriorityMode {
        SHUTTER_PRIORITY,
        ISO_PRIORITY
    }

    data class FeedbackDecision(
        val shouldUpdate: Boolean,
        val nextShutterNs: Long,
        val nextIso: Int,
        val hitBound: Boolean,
        val errorStops: Double,
        val reason: String
    )

    private var lastAdjustmentMs: Long = 0L
    private var smoothedLinearLuma: Double? = null

    fun reset() {
        lastAdjustmentMs = 0L
        smoothedLinearLuma = null
    }

    fun evaluate(
        mode: PriorityMode,
        measuredLuma01: Float,
        currentActualShutterNs: Long,
        currentActualIso: Int,
        currentSubmittedShutterNs: Long,
        currentSubmittedIso: Int,
        evBiasStops: Double,
        shutterRange: LongRangeInfo,
        isoRange: IntRangeInfo,
        nowMs: Long
    ): FeedbackDecision {
        // Clamp extreme black/clip readings to avoid log(0) or infinity
        val clampedLuma = measuredLuma01.coerceIn(0.01f, 0.995f).toDouble()
        val instLinear = clampedLuma.pow(2.2)
        // Mild EMA smoothing to suppress single-frame sensor noise without lagging step changes
        val linearLuma = smoothedLinearLuma?.let { prev -> 0.35 * prev + 0.65 * instLinear } ?: instLinear
        smoothedLinearLuma = linearLuma

        val targetLinear = (targetLinearMiddleGray * 2.0.pow(evBiasStops)).coerceIn(0.025, 0.72)
        val errorStops = ln(targetLinear / linearLuma) / LN2

        // 1. Pipeline settle gate: wait until prior exposure change has actually passed through sensor + ISP
        val minIntervalMs = max(280L, (currentActualShutterNs / 1_000_000L) + 160L)
        if (lastAdjustmentMs > 0L && (nowMs - lastAdjustmentMs) < minIntervalMs) {
            return FeedbackDecision(
                shouldUpdate = false,
                nextShutterNs = currentSubmittedShutterNs,
                nextIso = currentSubmittedIso,
                hitBound = false,
                errorStops = errorStops,
                reason = "settle_wait"
            )
        }

        // 2. Deadband: converged within ±0.18 EV -> hold steady, zero flicker / zero redundant requests
        if (abs(errorStops) <= deadbandStops) {
            return FeedbackDecision(
                shouldUpdate = false,
                nextShutterNs = currentSubmittedShutterNs,
                nextIso = currentSubmittedIso,
                hitBound = false,
                errorStops = errorStops,
                reason = "converged_deadband"
            )
        }

        // 3. Damped proportional correction step
        val stepStops = (errorStops * dampingGain).coerceIn(-maxStepStops, maxStepStops)
        val multiplier = 2.0.pow(stepStops)

        return when (mode) {
            PriorityMode.SHUTTER_PRIORITY -> {
                // Locked shutter MUST NEVER change; only ISO adapts to live scene luma
                val lockedShutter = currentSubmittedShutterNs.coerceIn(shutterRange.min, shutterRange.max)
                val baseIso = currentActualIso.coerceIn(isoRange.min, isoRange.max).toDouble()
                val desiredRaw = (baseIso * multiplier).roundToInt()
                val clampedIso = desiredRaw.coerceIn(isoRange.min, isoRange.max)
                val hitBound = clampedIso != desiredRaw
                val minDelta = max(4, (currentSubmittedIso * 0.035).roundToInt())
                if (abs(clampedIso - currentSubmittedIso) < minDelta) {
                    FeedbackDecision(
                        shouldUpdate = false,
                        nextShutterNs = lockedShutter,
                        nextIso = currentSubmittedIso,
                        hitBound = hitBound,
                        errorStops = errorStops,
                        reason = if (hitBound) "iso_rail_reached" else "below_min_delta"
                    )
                } else {
                    lastAdjustmentMs = nowMs
                    smoothedLinearLuma = null // reset EMA for fresh post-adjustment frames
                    FeedbackDecision(
                        shouldUpdate = true,
                        nextShutterNs = lockedShutter,
                        nextIso = clampedIso,
                        hitBound = hitBound,
                        errorStops = errorStops,
                        reason = "iso_adjusted"
                    )
                }
            }

            PriorityMode.ISO_PRIORITY -> {
                // Locked ISO MUST NEVER change; only Shutter adapts to live scene luma
                val lockedIso = currentSubmittedIso.coerceIn(isoRange.min, isoRange.max)
                val baseShutter = currentActualShutterNs.coerceIn(shutterRange.min, shutterRange.max).toDouble()
                val desiredRaw = (baseShutter * multiplier).roundToLong()
                val clampedShutter = desiredRaw.coerceIn(shutterRange.min, shutterRange.max)
                val hitBound = clampedShutter != desiredRaw
                val minDelta = max(100_000L, (currentSubmittedShutterNs * 0.04).roundToLong())
                if (abs(clampedShutter - currentSubmittedShutterNs) < minDelta) {
                    FeedbackDecision(
                        shouldUpdate = false,
                        nextShutterNs = currentSubmittedShutterNs,
                        nextIso = lockedIso,
                        hitBound = hitBound,
                        errorStops = errorStops,
                        reason = if (hitBound) "shutter_rail_reached" else "below_min_delta"
                    )
                } else {
                    lastAdjustmentMs = nowMs
                    smoothedLinearLuma = null
                    FeedbackDecision(
                        shouldUpdate = true,
                        nextShutterNs = clampedShutter,
                        nextIso = lockedIso,
                        hitBound = hitBound,
                        errorStops = errorStops,
                        reason = "shutter_adjusted"
                    )
                }
            }
        }
    }

    companion object {
        private val LN2 = ln(2.0)

        /**
         * Fast center-weighted Y-plane average luma sampler (`[0f, 1f]`) from a YUV_420_888 Y buffer.
         * Uses an 8x8 strided grid (64 byte reads) with 2x center weighting -> <0.05ms CPU, zero allocations.
         */
        fun sampleCenterWeightedLuma01(
            yBytes: ByteArray,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int
        ): Float? {
            if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || yBytes.isEmpty()) return null
            val grid = 8
            var weightedSum = 0.0
            var totalWeight = 0.0
            for (gy in 0 until grid) {
                val y = ((gy + 0.5) * height / grid).toInt().coerceIn(0, height - 1)
                val inCenterY = gy in 2..5
                val rowOff = y * rowStride
                for (gx in 0 until grid) {
                    val x = ((gx + 0.5) * width / grid).toInt().coerceIn(0, width - 1)
                    val idx = rowOff + x * pixelStride
                    if (idx in yBytes.indices) {
                        val luma = (yBytes[idx].toInt() and 0xFF) / 255.0
                        val weight = if (inCenterY && gx in 2..5) 2.5 else 1.0
                        weightedSum += luma * weight
                        totalWeight += weight
                    }
                }
            }
            if (totalWeight <= 0.0) return null
            return (weightedSum / totalWeight).toFloat().coerceIn(0f, 1f)
        }
    }
}
