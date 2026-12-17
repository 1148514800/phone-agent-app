package com.paos.camera.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import com.paos.camera.model.SizeInfo
import com.paos.camera.scanner.RawCameraCharacteristics
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class ProcessedAnalysisJpeg(
    val jpegBytes: ByteArray,
    val imageWidth: Int,
    val imageHeight: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val jpegQuality: Int,
    val sceneFingerprint: SceneFingerprint?
)

/**
 * Full-frame, uncropped, strictly in-memory YUV_420_888 -> upright 768px JPEG Q82 processor
 * and fast zero-allocation luma/scene-fingerprint sampler (Phase 0.3 Section 4).
 *
 * Guarantees:
 * - Never writes analysis images to MediaStore / user gallery.
 * - Never crops the full camera frame (preserves original composition).
 * - Upright rotation & front-camera horizontal mirror match [CameraCoordinateMapper] exactly.
 * - Releases all intermediate Bitmaps immediately in finally blocks.
 */
object AnalysisFrameProcessor {

    const val DEFAULT_MAX_LONG_EDGE_PX = 768
    const val DEFAULT_JPEG_QUALITY = 82

    /**
     * Selects a full-aspect-ratio preview-resolution YUV_420_888 size for single-shot AI analysis
     * (and strided luma feedback). Deliberately avoids tiny 176x144 metering thumbnails!
     */
    fun selectAnalysisYuvSize(
        raw: RawCameraCharacteristics,
        previewSize: SizeInfo
    ): SizeInfo? {
        if (raw.yuv420888Sizes.isEmpty()) return null
        val targetAspect = previewSize.width.toDouble() / previewSize.height.coerceAtLeast(1).toDouble()
        val sameAspect = raw.yuv420888Sizes.filter { sz ->
            val a = sz.width.toDouble() / sz.height.coerceAtLeast(1).toDouble()
            abs(a - targetAspect) <= 0.08
        }
        val pool = sameAspect.ifEmpty { raw.yuv420888Sizes }

        // Prefer full-frame preview-scale YUV with longest edge in [960, 1440] (downsample for 768px AI upload
        // without slow multi-megapixel YUV decode overhead)
        val ideal = pool.filter { max(it.width, it.height) in 960..1440 }
        if (ideal.isNotEmpty()) {
            return ideal.minByOrNull { abs(max(it.width, it.height) - DEFAULT_MAX_LONG_EDGE_PX) }
        }
        val medium = pool.filter { max(it.width, it.height) in 640..1920 }
        if (medium.isNotEmpty()) {
            return medium.minByOrNull { abs(max(it.width, it.height) - DEFAULT_MAX_LONG_EDGE_PX) }
        }
        // Fallback: largest <= 1920 or smallest > 1920, avoiding tiny thumbnails whenever possible
        return pool.filter { max(it.width, it.height) <= 1920 }.maxByOrNull { it.area }
            ?: pool.minByOrNull { it.area }
    }

    /**
     * Exact upright rotation angle (CW degrees) aligning sensor pixels with display orientation,
     * inverse of [com.paos.camera.control.CameraCoordinateMapper.displayImagePointToSensorNormalized].
     */
    fun computeUprightRotationDegrees(
        sensorOrientation: Int,
        displayRotationDegrees: Int
    ): Int = (((sensorOrientation - displayRotationDegrees) % 360) + 360) % 360

    /**
     * Zero-allocation center-weighted 8x8 strided luma sampler reading directly from Y-plane ByteBuffer.
     */
    fun sampleCenterWeightedLuma01FromBuffer(
        yBuf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Float? {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return null
        val limit = yBuf.limit()
        if (limit <= 0) return null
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
                if (idx in 0 until limit) {
                    val luma = (yBuf.get(idx).toInt() and 0xFF) / 255.0
                    val weight = if (inCenterY && gx in 2..5) 2.5 else 1.0
                    weightedSum += luma * weight
                    totalWeight += weight
                }
            }
        }
        if (totalWeight <= 0.0) return null
        return (weightedSum / totalWeight).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Ultra-fast (< 0.3ms, zero Bitmap allocation) upright 16x12 [SceneFingerprint] computed directly
     * from a YUV_420_888 Y-plane ByteBuffer using the exact inverse rotation/mirror mapping.
     */
    fun computeSceneFingerprintFromYPlane(
        yBuf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean
    ): SceneFingerprint? {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return null
        val limit = yBuf.limit()
        if (limit <= 0) return null
        val angle = computeUprightRotationDegrees(sensorOrientation, displayRotationDegrees)
        val gw = SceneFingerprint.GRID_WIDTH
        val gh = SceneFingerprint.GRID_HEIGHT
        val cells = ArrayList<Float>(gw * gh)
        var sum = 0.0
        for (gy in 0 until gh) {
            val iy = (gy + 0.5f) / gh.toFloat()
            for (gx in 0 until gw) {
                val ix = (gx + 0.5f) / gw.toFloat()
                val ux = if (isFrontFacing) (1f - ix) else ix
                val uy = iy
                val (sx, sy) = when (angle) {
                    90 -> uy to (1f - ux)
                    180 -> (1f - ux) to (1f - uy)
                    270 -> (1f - uy) to ux
                    else -> ux to uy
                }
                val px = (sx * (width - 1)).roundToInt().coerceIn(0, width - 1)
                val py = (sy * (height - 1)).roundToInt().coerceAtLeast(0).coerceAtMost(height - 1)
                val idx = py * rowStride + px * pixelStride
                if (idx !in 0 until limit) return null
                val luma = (yBuf.get(idx).toInt() and 0xFF) / 255f
                cells.add(luma)
                sum += luma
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

    /**
     * Converts a Camera2 `YUV_420_888` [Image] into a full-frame, uncropped, display-upright
     * JPEG (<= [maxLongEdgePx] longest edge, quality [jpegQuality]) strictly in memory.
     * Caller MUST still close [image] in a finally block!
     */
    fun encodeUprightJpegFromYuvImage(
        image: Image,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        maxLongEdgePx: Int = DEFAULT_MAX_LONG_EDGE_PX,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY
    ): ProcessedAnalysisJpeg {
        val srcW = image.width
        val srcH = image.height
        val yPlane = image.planes[0]
        val fingerprint = computeSceneFingerprintFromYPlane(
            yBuf = yPlane.buffer,
            width = srcW,
            height = srcH,
            rowStride = yPlane.rowStride,
            pixelStride = yPlane.pixelStride,
            sensorOrientation = sensorOrientation,
            displayRotationDegrees = displayRotationDegrees,
            isFrontFacing = isFrontFacing
        )

        return encodeNv21(yuv420888ToNv21(image), srcW, srcH, fingerprint, sensorOrientation,
            displayRotationDegrees, isFrontFacing, maxLongEdgePx, jpegQuality)
    }

    internal fun encodeNv21(nv21: ByteArray, srcW: Int, srcH: Int, fingerprint: SceneFingerprint?,
        sensorOrientation: Int, displayRotationDegrees: Int, isFrontFacing: Boolean,
        maxLongEdgePx: Int, jpegQuality: Int): ProcessedAnalysisJpeg {
        val rawJpegOut = ByteArrayOutputStream(srcW * srcH / 4)
        val yuvImg = YuvImage(nv21, ImageFormat.NV21, srcW, srcH, null)
        yuvImg.compressToJpeg(Rect(0, 0, srcW, srcH), 92, rawJpegOut)
        val rawJpegBytes = rawJpegOut.toByteArray()

        val decodeOpts = BitmapFactory.Options().apply {
            val longest = max(srcW, srcH)
            var sample = 1
            while (longest / (sample * 2) >= maxLongEdgePx) {
                sample *= 2
            }
            inSampleSize = sample
        }

        var decoded: Bitmap? = null
        var upright: Bitmap? = null
        try {
            decoded = BitmapFactory.decodeByteArray(rawJpegBytes, 0, rawJpegBytes.size, decodeOpts)
                ?: throw IllegalStateException("Failed to decode intermediate YUV frame.")

            val rotationDeg = computeUprightRotationDegrees(sensorOrientation, displayRotationDegrees)
            val rotW = if (rotationDeg == 90 || rotationDeg == 270) decoded.height else decoded.width
            val rotH = if (rotationDeg == 90 || rotationDeg == 270) decoded.width else decoded.height
            val longestRot = max(rotW, rotH)
            val scale = if (longestRot > maxLongEdgePx) {
                maxLongEdgePx.toFloat() / longestRot.toFloat()
            } else {
                1.0f
            }

            val matrix = Matrix()
            if (rotationDeg != 0) {
                matrix.postRotate(rotationDeg.toFloat())
            }
            if (isFrontFacing) {
                matrix.postScale(-1f, 1f)
            }
            if (scale < 0.999f) {
                matrix.postScale(scale, scale)
            }

            upright = if (!matrix.isIdentity) {
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            } else {
                decoded
            }

            val clampedQuality = jpegQuality.coerceIn(70, 92)
            val finalOut = ByteArrayOutputStream(96 * 1024)
            val compressed = upright.compress(Bitmap.CompressFormat.JPEG, clampedQuality, finalOut)
            if (!compressed) {
                throw IllegalStateException("Failed to compress upright AI analysis JPEG.")
            }
            val finalBytes = finalOut.toByteArray()
            return ProcessedAnalysisJpeg(
                jpegBytes = finalBytes,
                imageWidth = upright.width,
                imageHeight = upright.height,
                sourceWidth = srcW,
                sourceHeight = srcH,
                jpegQuality = clampedQuality,
                sceneFingerprint = fingerprint
            )
        } finally {
            if (upright != null && upright !== decoded) {
                runCatching { upright.recycle() }
            }
            runCatching { decoded?.recycle() }
        }
    }

    /**
     * Stride-safe YUV_420_888 -> NV21 conversion handling arbitrary rowStride & pixelStride
     * across Qualcomm / MediaTek / Exynos / Android Emulator Camera2 HALs.
     */
    internal fun yuv420888ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var dstPos = 0
        if (yPixelStride == 1 && yRowStride == width) {
            yBuf.position(0)
            yBuf.get(nv21, 0, ySize)
            dstPos = ySize
        } else {
            for (row in 0 until height) {
                val rowOff = row * yRowStride
                if (yPixelStride == 1) {
                    yBuf.position(rowOff)
                    yBuf.get(nv21, dstPos, width)
                    dstPos += width
                } else {
                    for (col in 0 until width) {
                        nv21[dstPos++] = yBuf.get(rowOff + col * yPixelStride)
                    }
                }
            }
        }

        val chromaH = height / 2
        val chromaW = width / 2
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        for (row in 0 until chromaH) {
            val uRowOff = row * uRowStride
            val vRowOff = row * vRowStride
            for (col in 0 until chromaW) {
                val vIdx = vRowOff + col * vPixelStride
                val uIdx = uRowOff + col * uPixelStride
                nv21[dstPos++] = if (vIdx in 0 until vLimit) vBuf.get(vIdx) else 128.toByte()
                nv21[dstPos++] = if (uIdx in 0 until uLimit) uBuf.get(uIdx) else 128.toByte()
            }
        }
        return nv21
    }
}
