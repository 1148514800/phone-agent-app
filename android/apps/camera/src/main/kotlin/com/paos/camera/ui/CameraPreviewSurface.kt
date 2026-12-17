package com.paos.camera.ui

import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.paos.camera.model.SizeInfo
import kotlin.math.max

/**
 * Aspect-ratio-preserving Camera2 preview TextureView hosted inside Jetpack Compose AndroidView.
 * Correctly transforms buffer dimensions across display rotations (0 / 90 / 180 / 270)
 * without stretching or distorting the viewfinder.
 */
@Composable
fun CameraPreviewTextureView(
    previewSize: SizeInfo?,
    displayRotation: Int,
    onSurfaceAvailable: (SurfaceTexture) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentSize by rememberUpdatedState(previewSize)
    val currentRotation by rememberUpdatedState(displayRotation)
    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                        configurePreviewTransform(this@apply, width, height, currentSize, currentRotation)
                        onSurfaceAvailable(surface)
                    }

                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                        configurePreviewTransform(this@apply, width, height, currentSize, currentRotation)
                    }

                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        onSurfaceDestroyed()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                }
            }
        },
        update = { view ->
            if (view.width > 0 && view.height > 0) {
                configurePreviewTransform(view, view.width, view.height, previewSize, displayRotation)
            }
        }
    )
}

internal fun configurePreviewTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    previewSize: SizeInfo?,
    displayRotation: Int
) {
    if (viewWidth <= 0 || viewHeight <= 0 || previewSize == null) return
    val matrix = Matrix()
    val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
    val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
    val centerX = viewRect.centerX()
    val centerY = viewRect.centerY()

    if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
        bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = max(
            viewHeight.toFloat() / previewSize.height.toFloat(),
            viewWidth.toFloat() / previewSize.width.toFloat()
        )
        matrix.postScale(scale, scale, centerX, centerY)
        matrix.postRotate((90 * (displayRotation - 2)).toFloat(), centerX, centerY)
    } else {
        // Fit/center-crop cleanly for portrait (0 / 180) keeping exact camera aspect ratio
        val previewAspect = previewSize.height.toFloat() / previewSize.width.toFloat()
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (viewAspect > previewAspect) {
            scaleX = 1f
            scaleY = viewAspect / previewAspect
        } else {
            scaleX = previewAspect / viewAspect
            scaleY = 1f
        }
        matrix.setScale(scaleX, scaleY, centerX, centerY)
        if (displayRotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, centerX, centerY)
        }
    }
    textureView.setTransform(matrix)
}
