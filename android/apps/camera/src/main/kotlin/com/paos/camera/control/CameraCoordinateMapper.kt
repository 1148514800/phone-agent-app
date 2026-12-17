package com.paos.camera.control

import com.paos.camera.model.RectInfo
import com.paos.camera.model.SizeInfo
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Unified pure-JVM coordinate transformation pipeline between:
 *   1. Viewfinder touch pixels (center-cropped TextureView across portrait/landscape rotations)
 *   2. Display-oriented visible image normalized space [0, 1] x [0, 1] (also usable directly by future Cloud Multimodal AI subject boxes)
 *   3. Camera2 sensor active-array / scaler-crop metering rectangles (AF / AE regions).
 *
 * Critical Camera2 Contract (API 30+ CONTROL_ZOOM_RATIO vs. legacy SCALER_CROP_REGION):
 * - When `usesControlZoomRatio == true` (API 30+ `CONTROL_ZOOM_RATIO`), Camera2 defines `activeArraySize`
 *   to ALREADY represent the post-zoom Field of View — metering regions MUST map across full `activeArraySize`
 *   without dividing by `zoomRatio` a second time (no double zoom-crop!).
 * - When `usesControlZoomRatio == false` (API 26–29 `SCALER_CROP_REGION` fallback), metering regions MUST
 *   map inside the active `scalerCropRegion` sub-rect of `activeArraySize`.
 */
object CameraCoordinateMapper {

    /**
     * Computes the legacy `SCALER_CROP_REGION` centered inside [activeArray] for `zoomRatio >= 1.0`.
     */
    fun computeScalerCropRegion(activeArray: RectInfo, zoomRatio: Float): RectInfo {
        val effZoom = zoomRatio.coerceAtLeast(1.0f)
        val cropW = (activeArray.width / effZoom).roundToInt().coerceAtLeast(2).coerceAtMost(activeArray.width)
        val cropH = (activeArray.height / effZoom).roundToInt().coerceAtLeast(2).coerceAtMost(activeArray.height)
        val left = activeArray.left + (activeArray.width - cropW) / 2
        val top = activeArray.top + (activeArray.height - cropH) / 2
        return RectInfo(
            left = left,
            top = top,
            right = left + cropW,
            bottom = top + cropH
        )
    }

    /**
     * Converts a raw viewfinder touch coordinate `(viewX, viewY)` in `[0..viewWidth, 0..viewHeight]`
     * into display-oriented visible preview buffer normalized coordinates `[0..1, 0..1]`, accounting
     * for exact center-crop aspect ratio scaling applied by `CameraPreviewTextureView`.
     */
    fun viewfinderTouchToBufferNormalized(
        viewX: Float,
        viewY: Float,
        viewWidth: Int,
        viewHeight: Int,
        previewSize: SizeInfo?,
        sensorOrientation: Int,
        displayRotationDegrees: Int
    ): NormalizedPoint {
        if (viewWidth <= 0 || viewHeight <= 0) return NormalizedPoint(0.5f, 0.5f)
        val nx = (viewX / viewWidth.toFloat()).coerceIn(0f, 1f)
        val ny = (viewY / viewHeight.toFloat()).coerceIn(0f, 1f)
        if (previewSize == null || previewSize.width <= 0 || previewSize.height <= 0) {
            return NormalizedPoint(nx, ny)
        }

        val relRot = (((sensorOrientation - displayRotationDegrees) % 360) + 360) % 360
        // Upright aspect ratio (width / height) of the camera preview buffer as oriented on screen
        val bufferDisplayAspect = if (relRot == 90 || relRot == 270) {
            previewSize.height.toFloat() / previewSize.width.toFloat()
        } else {
            previewSize.width.toFloat() / previewSize.height.toFloat()
        }
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()

        // TextureView center-crops the buffer to fill the viewfinder without stretching:
        val bx: Float
        val by: Float
        if (viewAspect < bufferDisplayAspect) {
            // Viewfinder is narrower/taller than buffer -> left & right edges of buffer are cropped
            val visibleFracX = (viewAspect / bufferDisplayAspect).coerceIn(0.05f, 1f)
            bx = 0.5f + (nx - 0.5f) * visibleFracX
            by = ny
        } else if (viewAspect > bufferDisplayAspect) {
            // Viewfinder is wider than buffer -> top & bottom edges of buffer are cropped
            val visibleFracY = (bufferDisplayAspect / viewAspect).coerceIn(0.05f, 1f)
            bx = nx
            by = 0.5f + (ny - 0.5f) * visibleFracY
        } else {
            bx = nx
            by = ny
        }
        return NormalizedPoint(bx.coerceIn(0f, 1f), by.coerceIn(0f, 1f))
    }

    /**
     * Rotates and optionally mirrors a display-oriented normalized point `(ix, iy)` in the visible
     * camera image into sensor-natural normalized coordinates `(sx, sy)`.
     */
    fun displayImagePointToSensorNormalized(
        point: NormalizedPoint,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean
    ): NormalizedPoint {
        val ix = point.x.coerceIn(0f, 1f)
        val iy = point.y.coerceIn(0f, 1f)
        // Front camera preview is horizontally mirrored relative to sensor image
        val ux = if (isFrontFacing) (1f - ix) else ix
        val uy = iy

        val angle = (((sensorOrientation - displayRotationDegrees) % 360) + 360) % 360
        val (sx, sy) = when (angle) {
            90 -> uy to (1f - ux)
            180 -> (1f - ux) to (1f - uy)
            270 -> (1f - uy) to ux
            else -> ux to uy
        }
        return NormalizedPoint(sx.coerceIn(0f, 1f), sy.coerceIn(0f, 1f))
    }

    /**
     * Maps a display-oriented normalized point (from viewfinder tap OR future Cloud AI subject center)
     * into a Camera2 AF/AE [SensorMeteringRect] without double-applying zoom crop.
     */
    fun imageNormalizedPointToMeteringRect(
        imagePoint: NormalizedPoint,
        activeArray: RectInfo,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        usesControlZoomRatio: Boolean,
        zoomRatio: Float = 1.0f,
        scalerCropRegion: RectInfo? = null,
        regionFraction: Float = 0.14f,
        weight: Int = 1000
    ): SensorMeteringRect {
        val sensorPt = displayImagePointToSensorNormalized(
            point = imagePoint,
            sensorOrientation = sensorOrientation,
            displayRotationDegrees = displayRotationDegrees,
            isFrontFacing = isFrontFacing
        )
        val coordFrame = resolveMeteringCoordinateFrame(
            activeArray = activeArray,
            usesControlZoomRatio = usesControlZoomRatio,
            zoomRatio = zoomRatio,
            scalerCropRegion = scalerCropRegion
        )

        val centerX = (coordFrame.left + sensorPt.x * coordFrame.width).roundToInt()
        val centerY = (coordFrame.top + sensorPt.y * coordFrame.height).roundToInt()
        val halfW = ((coordFrame.width * regionFraction) / 2f).roundToInt().coerceAtLeast(32)
        val halfH = ((coordFrame.height * regionFraction) / 2f).roundToInt().coerceAtLeast(32)

        return clampMeteringRect(
            left = centerX - halfW,
            top = centerY - halfH,
            right = centerX + halfW,
            bottom = centerY + halfH,
            bounds = coordFrame,
            weight = weight
        )
    }

    /**
     * Maps a display-oriented normalized subject bounding box (e.g., returned by future Cloud Multimodal AI)
     * into an exact Camera2 AF/AE [SensorMeteringRect] across rotation, front mirror, and zoom mode.
     */
    fun imageNormalizedBoxToMeteringRect(
        subjectBox: NormalizedRect,
        sourceAspect: Float? = null,
        activeArray: RectInfo,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        usesControlZoomRatio: Boolean,
        zoomRatio: Float = 1.0f,
        scalerCropRegion: RectInfo? = null,
        weight: Int = 1000
    ): SensorMeteringRect {
        val x0 = min(subjectBox.left, subjectBox.right).coerceIn(0f, 1f)
        val x1 = max(subjectBox.left, subjectBox.right).coerceIn(0f, 1f)
        val y0 = min(subjectBox.top, subjectBox.bottom).coerceIn(0f, 1f)
        val y1 = max(subjectBox.top, subjectBox.bottom).coerceIn(0f, 1f)

        val corners = listOf(
            NormalizedPoint(x0, y0),
            NormalizedPoint(x1, y0),
            NormalizedPoint(x0, y1),
            NormalizedPoint(x1, y1)
        ).map {
            displayImagePointToSensorNormalized(it, sensorOrientation, displayRotationDegrees, isFrontFacing)
        }
        val minSx = corners.minOf { it.x }
        val maxSx = corners.maxOf { it.x }
        val minSy = corners.minOf { it.y }
        val maxSy = corners.maxOf { it.y }

        val coordFrame = resolveMeteringCoordinateFrame(
            activeArray = activeArray,
            usesControlZoomRatio = usesControlZoomRatio,
            zoomRatio = zoomRatio,
            scalerCropRegion = scalerCropRegion
        )

        // Camera2 center-crops each stream to its own aspect after the zoom crop.
        val aspect = sourceAspect?.takeIf { it > 0f } ?: (coordFrame.width.toFloat() / coordFrame.height)
        val w = min(coordFrame.width.toFloat(), coordFrame.height * aspect)
        val h = min(coordFrame.height.toFloat(), coordFrame.width / aspect)
        val x = coordFrame.left + (coordFrame.width - w) / 2
        val y = coordFrame.top + (coordFrame.height - h) / 2
        val rawLeft = (x + minSx * w).roundToInt()
        val rawRight = (x + maxSx * w).roundToInt()
        val rawTop = (y + minSy * h).roundToInt()
        val rawBottom = (y + maxSy * h).roundToInt()

        // Ensure non-degenerate minimum metering area even for tiny subject boxes
        val minSpan = 64
        val adjLeft: Int
        val adjRight: Int
        if (rawRight - rawLeft < minSpan) {
            val mid = (rawLeft + rawRight) / 2
            adjLeft = mid - minSpan / 2
            adjRight = mid + minSpan / 2
        } else {
            adjLeft = rawLeft
            adjRight = rawRight
        }
        val adjTop: Int
        val adjBottom: Int
        if (rawBottom - rawTop < minSpan) {
            val mid = (rawTop + rawBottom) / 2
            adjTop = mid - minSpan / 2
            adjBottom = mid + minSpan / 2
        } else {
            adjTop = rawTop
            adjBottom = rawBottom
        }

        return clampMeteringRect(adjLeft, adjTop, adjRight, adjBottom, coordFrame, weight)
    }

    private fun resolveMeteringCoordinateFrame(
        activeArray: RectInfo,
        usesControlZoomRatio: Boolean,
        zoomRatio: Float,
        scalerCropRegion: RectInfo?
    ): RectInfo {
        return if (usesControlZoomRatio) {
            // API 30+ CONTROL_ZOOM_RATIO: activeArray ALREADY spans the post-zoom Field of View!
            activeArray
        } else {
            // Legacy SCALER_CROP_REGION fallback: metering regions live inside the active crop sub-rect.
            scalerCropRegion ?: computeScalerCropRegion(activeArray, zoomRatio)
        }
    }

    private fun clampMeteringRect(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        bounds: RectInfo,
        weight: Int
    ): SensorMeteringRect {
        val clampedLeft = left.coerceIn(bounds.left, (bounds.right - 2).coerceAtLeast(bounds.left))
        val clampedTop = top.coerceIn(bounds.top, (bounds.bottom - 2).coerceAtLeast(bounds.top))
        val clampedRight = right.coerceIn((clampedLeft + 2).coerceAtMost(bounds.right), bounds.right)
        val clampedBottom = bottom.coerceIn((clampedTop + 2).coerceAtMost(bounds.bottom), bounds.bottom)
        return SensorMeteringRect(
            left = clampedLeft,
            top = clampedTop,
            right = clampedRight,
            bottom = clampedBottom,
            weight = weight
        )
    }
}
