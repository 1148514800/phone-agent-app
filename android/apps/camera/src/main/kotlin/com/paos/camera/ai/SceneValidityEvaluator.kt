package com.paos.camera.ai

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure-arithmetic Scene Validity Evaluator (Phase 0.3 Section 8; zero local AI models).
 *
 * Verifies right before auto-applying an async cloud strategy whether the camera session,
 * active lens, zoom, orientation, elapsed time, and visible scene framing are still consistent
 * with the frame that was analyzed.
 */
object SceneValidityEvaluator {

    const val MAX_STRATEGY_AGE_MS = 25_000L
    const val MAX_ZOOM_DRIFT = 0.15f
    /** Mean absolute normalized luminance drift across the 16x12 grid above which scene changed. */
    const val MAX_LUMA_MAD = 0.16f
    /** Minimum normalized cross-correlation (for non-flat scenes) to treat framing as unchanged. */
    const val MIN_LUMA_CORRELATION = 0.72f
    private const val MIN_STD_FOR_CORRELATION = 0.04f

    fun evaluate(
        captured: CapturedAnalysisFrame,
        currentSessionGeneration: Long,
        currentCameraId: String?,
        currentPhysicalCameraId: String?,
        currentZoomRatio: Float,
        currentDisplayRotationDegrees: Int,
        liveFingerprint: SceneFingerprint?,
        nowMs: Long = System.currentTimeMillis()
    ): SceneValidityResult {
        val elapsedMs = (nowMs - captured.capturedAtMs).coerceAtLeast(0L)

        if (currentSessionGeneration != captured.sessionGeneration ||
            currentCameraId != captured.cameraId
        ) {
            return SceneValidityResult(
                status = SceneValidityStatus.STALE_SESSION_OR_LENS_CHANGED,
                elapsedMs = elapsedMs,
                reason = "Camera session or active camera changed during AI analysis."
            )
        }
        if (captured.activePhysicalCameraId != currentPhysicalCameraId
        ) {
            return SceneValidityResult(
                status = SceneValidityStatus.STALE_SESSION_OR_LENS_CHANGED,
                elapsedMs = elapsedMs,
                reason = "Active physical lens changed (${captured.activePhysicalCameraId} -> $currentPhysicalCameraId)."
            )
        }
        if (abs(currentZoomRatio - captured.zoomRatio) > MAX_ZOOM_DRIFT) {
            return SceneValidityResult(
                status = SceneValidityStatus.STALE_ZOOM_CHANGED,
                elapsedMs = elapsedMs,
                reason = "Zoom ratio changed (${"%.2f".format(java.util.Locale.US, captured.zoomRatio)}x -> ${"%.2f".format(java.util.Locale.US, currentZoomRatio)}x)."
            )
        }
        val rotNormCaptured = ((captured.displayRotationDegrees % 360) + 360) % 360
        val rotNormCurrent = ((currentDisplayRotationDegrees % 360) + 360) % 360
        if (rotNormCaptured != rotNormCurrent) {
            return SceneValidityResult(
                status = SceneValidityStatus.STALE_ORIENTATION_CHANGED,
                elapsedMs = elapsedMs,
                reason = "Device orientation changed ($rotNormCaptured° -> $rotNormCurrent°)."
            )
        }
        if (elapsedMs > MAX_STRATEGY_AGE_MS) {
            return SceneValidityResult(
                status = SceneValidityStatus.STALE_EXPIRED,
                elapsedMs = elapsedMs,
                reason = "AI strategy expired (${elapsedMs}ms > ${MAX_STRATEGY_AGE_MS}ms)."
            )
        }

        val capFp = captured.sceneFingerprint
        fun usable(fp: SceneFingerprint) = fp.gridWidth == 16 && fp.gridHeight == 12 &&
            fp.cells.size == 192 && fp.cells.all { it in 0f..1f } && fp.meanLuma in 0f..1f && fp.stdLuma.isFinite()
        if (capFp != null && liveFingerprint != null && usable(capFp) && usable(liveFingerprint)) {
            val mad = computeMeanAbsoluteDiff(capFp.cells, liveFingerprint.cells)
            val corr = computeNormalizedCorrelation(capFp, liveFingerprint)
            val significantLumaShift = mad > MAX_LUMA_MAD
            val significantFramingShift = corr != null && corr < MIN_LUMA_CORRELATION && mad > 0.08f
            if (significantLumaShift || significantFramingShift) {
                return SceneValidityResult(
                    status = SceneValidityStatus.STALE_SCENE_CHANGED,
                    elapsedMs = elapsedMs,
                    lumaMad = mad,
                    lumaCorrelation = corr,
                    reason = "Viewfinder scene changed significantly (lumaMad=${"%.3f".format(java.util.Locale.US, mad)}, corr=${corr?.let { "%.2f".format(java.util.Locale.US, it) } ?: "n/a"})."
                )
            }
            return SceneValidityResult(
                status = SceneValidityStatus.VALID,
                elapsedMs = elapsedMs,
                lumaMad = mad,
                lumaCorrelation = corr,
                reason = "Scene consistent with analyzed frame."
            )
        }

        return SceneValidityResult(
            status = SceneValidityStatus.UNVERIFIABLE,
            elapsedMs = elapsedMs,
            reason = "Scene fingerprint unavailable. Analyze again."
        )
    }

    /**
     * Builds a 16x12 [SceneFingerprint] directly from an upright grayscale luminance array
     * (pure arithmetic, < 0.2ms on mobile CPU).
     */
    fun computeFingerprintFromUprightLuma(
        lumaValues01: FloatArray,
        width: Int,
        height: Int
    ): SceneFingerprint? {
        if (width <= 0 || height <= 0 || lumaValues01.size < width * height) return null
        val gw = SceneFingerprint.GRID_WIDTH
        val gh = SceneFingerprint.GRID_HEIGHT
        val cells = ArrayList<Float>(gw * gh)
        var sum = 0.0
        for (gy in 0 until gh) {
            val yStart = gy * height / gh
            val yEnd = ((gy + 1) * height / gh).coerceAtLeast(yStart + 1).coerceAtMost(height)
            for (gx in 0 until gw) {
                val xStart = gx * width / gw
                val xEnd = ((gx + 1) * width / gw).coerceAtLeast(xStart + 1).coerceAtMost(width)
                var blockSum = 0.0
                var count = 0
                val yStep = ((yEnd - yStart) / 4).coerceAtLeast(1)
                val xStep = ((xEnd - xStart) / 4).coerceAtLeast(1)
                var y = yStart
                while (y < yEnd) {
                    val rowOff = y * width
                    var x = xStart
                    while (x < xEnd) {
                        blockSum += lumaValues01[rowOff + x].coerceIn(0f, 1f)
                        count++
                        x += xStep
                    }
                    y += yStep
                }
                val cellVal = if (count > 0) (blockSum / count).toFloat() else 0f
                cells.add(cellVal)
                sum += cellVal
            }
        }
        val mean = (sum / cells.size).toFloat()
        var varSum = 0.0
        for (c in cells) {
            val d = c - mean
            varSum += d * d
        }
        val std = sqrt(varSum / cells.size).toFloat()
        return SceneFingerprint(gw, gh, cells, mean, std)
    }

    private fun computeMeanAbsoluteDiff(a: List<Float>, b: List<Float>): Float {
        var acc = 0.0
        for (i in a.indices) {
            acc += abs(a[i] - b[i])
        }
        return (acc / a.size).toFloat()
    }

    private fun computeNormalizedCorrelation(a: SceneFingerprint, b: SceneFingerprint): Float? {
        if (a.stdLuma < MIN_STD_FOR_CORRELATION || b.stdLuma < MIN_STD_FOR_CORRELATION) {
            return null
        }
        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (i in a.cells.indices) {
            val da = (a.cells[i] - a.meanLuma).toDouble()
            val db = (b.cells[i] - b.meanLuma).toDouble()
            num += da * db
            denA += da * da
            denB += db * db
        }
        val denom = sqrt(denA * denB)
        if (denom < 1e-6) return null
        return (num / denom).toFloat().coerceIn(-1f, 1f)
    }
}
