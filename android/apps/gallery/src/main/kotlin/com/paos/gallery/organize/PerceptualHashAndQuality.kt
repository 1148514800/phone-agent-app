package com.paos.gallery.organize

import android.graphics.Bitmap
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoVisualFeatureRecord
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Lightweight local image feature & quality evaluator (strictly on-device, zero network/AI model).
 *
 * Computes:
 * 1. 64-bit Difference Hash (`dHash`) + 64-bit Average Hash (`aHash`) for fast near-duplicate detection.
 * 2. Multi-factor local technical quality metrics:
 *    - Sharpness / focus clarity (center-weighted Laplacian variance, 40%)
 *    - Exposure balance + highlight/shadow clipping penalties (35%)
 *    - Bounded logarithmic resolution score capped at 12 MP (15% — avoids equating megapixels to quality!)
 *    - Luminance contrast / dynamic range (10%)
 *
 * Honesty note: evaluates objective technical signals only — NEVER claims subjective aesthetic judgment.
 */
object PerceptualHashAndQuality {

    const val REASON_BALANCED = "BALANCED_CLEAR_AND_EXPOSED"
    const val REASON_SHARPER = "SHARPER_FOCUS"
    const val REASON_BETTER_EXPOSURE = "BETTER_EXPOSURE"
    const val REASON_HIGHER_RESOLUTION = "HIGHER_RESOLUTION"
    const val REASON_BLURRY = "BLURRY_OR_SOFT"
    const val REASON_OVEREXPOSED = "OVEREXPOSED_HIGHLIGHTS"
    const val REASON_UNDEREXPOSED = "UNDEREXPOSED_DARK"
    const val REASON_LOW_RESOLUTION = "LOW_RESOLUTION"

    fun analyzeBitmap(
        bitmap: Bitmap,
        photo: PhotoItem,
        nowMs: Long = System.currentTimeMillis()
    ): PhotoVisualFeatureRecord {
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return analyzeArgbPixels(
            pixels = pixels,
            width = w,
            height = h,
            photo = photo,
            nowMs = nowMs
        )
    }

    fun analyzeArgbPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        photo: PhotoItem,
        contentSha256: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): PhotoVisualFeatureRecord {
        require(width > 0 && height > 0 && pixels.size >= width * height) {
            "Invalid pixel buffer for ${width}x${height}"
        }
        val dhash = computeDHash64(pixels, width, height)
        val ahash = computeAHash64(pixels, width, height)

        // Downsample luma to <= 128x128 for fast, consistent sharpness & exposure evaluation
        val evalW = min(width, 128).coerceAtLeast(8)
        val evalH = min(height, 128).coerceAtLeast(8)
        val luma = FloatArray(evalW * evalH)
        var sumLuma = 0.0
        var sumLumaSq = 0.0
        var overCount = 0
        var underCount = 0

        for (y in 0 until evalH) {
            val sy = (y * height) / evalH
            val rowOff = sy * width
            val dstOff = y * evalW
            for (x in 0 until evalW) {
                val sx = (x * width) / evalW
                val p = pixels[rowOff + sx]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val yVal = 0.299f * r + 0.587f * g + 0.114f * b
                luma[dstOff + x] = yVal
                sumLuma += yVal
                sumLumaSq += yVal * yVal
                if (yVal >= 246f) overCount++
                if (yVal <= 14f) underCount++
            }
        }

        val count = (evalW * evalH).toDouble()
        val meanLuma = sumLuma / count
        val lumaStd = sqrt((sumLumaSq / count - meanLuma * meanLuma).coerceAtLeast(0.0)).toFloat()
        val overRatio = (overCount.toDouble() / count).toFloat()
        val underRatio = (underCount.toDouble() / count).toFloat()

        // Center-weighted Laplacian variance (measures focus crispness / motion blur)
        var lapSum = 0.0
        var lapSqSum = 0.0
        var weightSum = 0.0
        for (y in 1 until evalH - 1) {
            val wy = if (y in (evalH / 4)..(3 * evalH / 4)) 1.5 else 0.75
            val row = y * evalW
            for (x in 1 until evalW - 1) {
                val wx = if (x in (evalW / 4)..(3 * evalW / 4)) 1.5 else 0.75
                val wgt = wy * wx
                val lap = (
                    -4f * luma[row + x] +
                        luma[row + x - 1] +
                        luma[row + x + 1] +
                        luma[row - evalW + x] +
                        luma[row + evalW + x]
                    ).toDouble()
                lapSum += lap * wgt
                lapSqSum += lap * lap * wgt
                weightSum += wgt
            }
        }
        val lapMean = if (weightSum > 0.0) lapSum / weightSum else 0.0
        val lapVar = if (weightSum > 0.0) (lapSqSum / weightSum - lapMean * lapMean).coerceAtLeast(0.0) else 0.0

        // Normalize sharpness into [0, 100] with smooth logarithmic compression (typical sharp natural photos: 150..2500+)
        val sharpnessScore = (ln(1.0 + lapVar) / ln(1.0 + 1800.0) * 100.0).toFloat().coerceIn(0f, 100f)

        // Exposure score [0, 100]: ideal midtone around 95..160; penalize heavy highlight/shadow clipping
        val midDistance = abs(meanLuma - 126.0) / 126.0
        val clipPenalty = (overRatio * 140f) + (underRatio * 110f)
        val exposureScore = (100f - (midDistance.toFloat() * 58f) - clipPenalty).coerceIn(0f, 100f)

        // Contrast score [0, 100]: ideal luma std around 42..72
        val contrastScore = ((lumaStd / 58f) * 100f).coerceIn(0f, 100f)

        // Resolution score [0, 100]: gentle logarithmic curve capped at 12 MP (NOT linearly dominating!)
        val origW = if (photo.width > 0) photo.width else width
        val origH = if (photo.height > 0) photo.height else height
        val megapixels = (origW.toDouble() * origH.toDouble()) / 1_000_000.0
        val resolutionScore = if (megapixels <= 0.05) {
            15f
        } else {
            (ln(1.0 + megapixels * 2.0) / ln(1.0 + 24.0) * 100.0).toFloat().coerceIn(15f, 100f)
        }

        // Combined weighted technical quality score [0, 100]
        var qualityScore = (
            sharpnessScore * 0.42f +
                exposureScore * 0.34f +
                resolutionScore * 0.14f +
                contrastScore * 0.10f
            ).coerceIn(0f, 100f)

        // Extra guardrail: severely blurry or clipped images cannot outscore well-exposed sharp ones via megapixels alone
        if (sharpnessScore < 28f) qualityScore = (qualityScore - 12f).coerceAtLeast(0f)
        if (overRatio > 0.25f || underRatio > 0.35f) qualityScore = (qualityScore - 10f).coerceAtLeast(0f)

        val reasonCode = when {
            sharpnessScore < 30f -> REASON_BLURRY
            overRatio > 0.22f -> REASON_OVEREXPOSED
            underRatio > 0.32f -> REASON_UNDEREXPOSED
            megapixels < 0.5 -> REASON_LOW_RESOLUTION
            sharpnessScore >= 65f && exposureScore >= 70f -> REASON_BALANCED
            sharpnessScore >= exposureScore -> REASON_SHARPER
            else -> REASON_BETTER_EXPOSURE
        }

        return PhotoVisualFeatureRecord(
            stableRef = photo.stableRef,
            versionFingerprint = photo.versionFingerprint,
            dhash64 = dhash,
            ahash64 = ahash,
            contentSha256 = contentSha256,
            sharpnessScore = sharpnessScore,
            exposureScore = exposureScore,
            overexposedRatio = overRatio,
            underexposedRatio = underRatio,
            resolutionScore = resolutionScore,
            qualityScore = qualityScore,
            qualityReasonCode = reasonCode,
            updatedAtEpochMs = nowMs
        )
    }

    /**
     * 64-bit Difference Hash (9×8 grayscale grid -> 8×8 horizontal gradient bits).
     * Highly robust against JPEG re-compression and resizing.
     */
    fun computeDHash64(pixels: IntArray, width: Int, height: Int): Long {
        val grid = DoubleArray(9 * 8)
        for (gy in 0 until 8) {
            val y0 = (gy * height) / 8
            val y1 = (((gy + 1) * height) / 8).coerceAtLeast(y0 + 1).coerceAtMost(height)
            for (gx in 0 until 9) {
                val x0 = (gx * width) / 9
                val x1 = (((gx + 1) * width) / 9).coerceAtLeast(x0 + 1).coerceAtMost(width)
                var sum = 0.0
                var cnt = 0
                for (y in y0 until y1) {
                    val row = y * width
                    for (x in x0 until x1) {
                        val p = pixels[row + x]
                        sum += 0.299 * ((p ushr 16) and 0xFF) +
                            0.587 * ((p ushr 8) and 0xFF) +
                            0.114 * (p and 0xFF)
                        cnt++
                    }
                }
                grid[gy * 9 + gx] = if (cnt > 0) sum / cnt else 0.0
            }
        }
        var hash = 0L
        var bit = 0
        for (gy in 0 until 8) {
            val row = gy * 9
            for (gx in 0 until 8) {
                if (grid[row + gx] > grid[row + gx + 1]) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    /**
     * 64-bit Average Hash (8×8 grayscale grid vs mean luminance).
     */
    fun computeAHash64(pixels: IntArray, width: Int, height: Int): Long {
        val grid = DoubleArray(64)
        var total = 0.0
        for (gy in 0 until 8) {
            val y0 = (gy * height) / 8
            val y1 = (((gy + 1) * height) / 8).coerceAtLeast(y0 + 1).coerceAtMost(height)
            for (gx in 0 until 8) {
                val x0 = (gx * width) / 8
                val x1 = (((gx + 1) * width) / 8).coerceAtLeast(x0 + 1).coerceAtMost(width)
                var sum = 0.0
                var cnt = 0
                for (y in y0 until y1) {
                    val row = y * width
                    for (x in x0 until x1) {
                        val p = pixels[row + x]
                        sum += 0.299 * ((p ushr 16) and 0xFF) +
                            0.587 * ((p ushr 8) and 0xFF) +
                            0.114 * (p and 0xFF)
                        cnt++
                    }
                }
                val avg = if (cnt > 0) sum / cnt else 0.0
                grid[gy * 8 + gx] = avg
                total += avg
            }
        }
        val mean = total / 64.0
        var hash = 0L
        for (i in 0 until 64) {
            if (grid[i] >= mean) {
                hash = hash or (1L shl i)
            }
        }
        return hash
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    /**
     * Explains concisely why [best] was preferred over the next-best photo in a group.
     */
    fun explainBestSelection(
        best: PhotoVisualFeatureRecord,
        runnerUp: PhotoVisualFeatureRecord?
    ): String {
        if (runnerUp == null) return best.qualityReasonCode
        val sharpDiff = best.sharpnessScore - runnerUp.sharpnessScore
        val expDiff = best.exposureScore - runnerUp.exposureScore
        val resDiff = best.resolutionScore - runnerUp.resolutionScore
        return when {
            sharpDiff >= 8f && expDiff >= 6f -> REASON_BALANCED
            sharpDiff >= 8f -> REASON_SHARPER
            expDiff >= 8f -> REASON_BETTER_EXPOSURE
            resDiff >= 12f -> REASON_HIGHER_RESOLUTION
            else -> best.qualityReasonCode
        }
    }
}
