package com.paos.camera.capture

import com.paos.camera.model.CaptureMetadataStatus
import com.paos.camera.model.CaptureResultSnapshot

data class StillCaptureOutput(
    val captureId: Long,
    val sessionGeneration: Long,
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val jpegOrientation: Int,
    val sensorTimestampNs: Long?,
    val captureMetadata: CaptureResultSnapshot?,
    val captureMetadataStatus: CaptureMetadataStatus
)

/**
 * Pure-Kotlin thread-safe correlator matching Camera2 JPEG ImageReader frames with their exact
 * CaptureResult using `(sessionGeneration, captureId, sensorTimestampNs)`.
 *
 * Prevents ALL Phase 0.1 capture races:
 * 1. A late/timed-out JPEG from an earlier capture or old session generation is strictly discarded
 *    and can NEVER be attached to a newer capture task.
 * 2. Out-of-order arrival (ImageReader before onCaptureCompleted or vice versa) resolves cleanly
 *    once the matching sensorTimestampNs arrives.
 * 3. Missing CaptureResult on timeout explicitly reports [CaptureMetadataStatus.UNAVAILABLE_TIMEOUT]
 *    and NEVER substitutes preview telemetry.
 */
class StillCaptureCorrelator {

    private data class PendingEntry(
        val captureId: Long,
        val sessionGeneration: Long,
        val width: Int,
        val height: Int,
        val jpegOrientation: Int,
        var sensorTimestampNs: Long? = null,
        var jpegBytes: ByteArray? = null,
        var metadata: CaptureResultSnapshot? = null,
        var completed: Boolean = false
    )

    private data class BufferedImage(
        val sessionGeneration: Long,
        val timestampNs: Long,
        val jpegBytes: ByteArray
    )

    private val lock = Any()
    private val pendingById = linkedMapOf<Long, PendingEntry>()
    private val bufferedImages = mutableListOf<BufferedImage>()

    fun registerCapture(
        captureId: Long,
        sessionGeneration: Long,
        width: Int,
        height: Int,
        jpegOrientation: Int
    ) {
        synchronized(lock) {
            pendingById[captureId] = PendingEntry(
                captureId = captureId,
                sessionGeneration = sessionGeneration,
                width = width,
                height = height,
                jpegOrientation = jpegOrientation
            )
            // Drop stale buffered images from older session generations
            bufferedImages.removeAll { it.sessionGeneration != sessionGeneration }
        }
    }

    /**
     * Called from CameraCaptureSession.CaptureCallback.onCaptureStarted.
     * Binds exact sensor timestamp to (sessionGeneration, captureId) and matches any already-arrived JPEG.
     */
    fun onCaptureStarted(
        sessionGeneration: Long,
        captureId: Long,
        sensorTimestampNs: Long
    ): StillCaptureOutput? = synchronized(lock) {
        val entry = pendingById[captureId] ?: return null
        if (entry.completed || entry.sessionGeneration != sessionGeneration) return null
        entry.sensorTimestampNs = sensorTimestampNs
        val idx = bufferedImages.indexOfFirst {
            it.sessionGeneration == sessionGeneration && it.timestampNs == sensorTimestampNs
        }
        if (idx >= 0) {
            entry.jpegBytes = bufferedImages.removeAt(idx).jpegBytes
        }
        tryResolveLocked(entry, allowMissingMeta = false)
    }

    /**
     * Called from ImageReader.OnImageAvailableListener AFTER acquiring & copying bytes and closing Image.
     * Matches strictly by `(sessionGeneration, imageTimestampNs)`. Unmatched stale images are discarded
     * if no active capture in this generation exists; otherwise buffered briefly awaiting onCaptureStarted.
     */
    fun onImageAvailable(
        sessionGeneration: Long,
        imageTimestampNs: Long,
        jpegBytes: ByteArray
    ): StillCaptureOutput? = synchronized(lock) {
        val activeForGen = pendingById.values.filter { !it.completed && it.sessionGeneration == sessionGeneration }
        if (activeForGen.isEmpty()) {
            // No active capture in this session generation — discard late/orphan JPEG!
            return null
        }
        val matched = activeForGen.firstOrNull { it.sensorTimestampNs == imageTimestampNs }
        if (matched != null) {
            matched.jpegBytes = jpegBytes
            return tryResolveLocked(matched, allowMissingMeta = false)
        }
        // onCaptureStarted hasn't bound timestamp yet; buffer strictly scoped to this sessionGeneration (bounded to 4)
        bufferedImages.removeAll { it.sessionGeneration != sessionGeneration }
        bufferedImages.add(BufferedImage(sessionGeneration, imageTimestampNs, jpegBytes))
        while (bufferedImages.size > 4) {
            bufferedImages.removeAt(0)
        }
        return null
    }

    /**
     * Called from CameraCaptureSession.CaptureCallback.onCaptureCompleted.
     */
    fun onCaptureCompleted(
        sessionGeneration: Long,
        captureId: Long,
        sensorTimestampNs: Long?,
        snapshot: CaptureResultSnapshot
    ): StillCaptureOutput? = synchronized(lock) {
        val entry = pendingById[captureId] ?: return null
        if (entry.completed || entry.sessionGeneration != sessionGeneration) return null
        if (entry.sensorTimestampNs == null && sensorTimestampNs != null) {
            entry.sensorTimestampNs = sensorTimestampNs
            val idx = bufferedImages.indexOfFirst {
                it.sessionGeneration == sessionGeneration && it.timestampNs == sensorTimestampNs
            }
            if (idx >= 0) {
                entry.jpegBytes = bufferedImages.removeAt(idx).jpegBytes
            }
        }
        entry.metadata = snapshot
        tryResolveLocked(entry, allowMissingMeta = false)
    }

    /**
     * Called on capture timeout:
     * - If exact timestamp-matched JPEG already arrived, completes with `captureMetadata = null` and
     *   `CaptureMetadataStatus.UNAVAILABLE_TIMEOUT` (never substitutes preview metadata!).
     * - Otherwise removes the timed-out entry so any late JPEG arriving later is strictly ignored!
     */
    fun onTimeout(captureId: Long): Result<StillCaptureOutput>? = synchronized(lock) {
        val entry = pendingById.remove(captureId) ?: return null
        if (entry.completed) return null
        entry.completed = true
        val bytes = entry.jpegBytes
        return if (bytes != null) {
            Result.success(
                StillCaptureOutput(
                    captureId = entry.captureId,
                    sessionGeneration = entry.sessionGeneration,
                    jpegBytes = bytes,
                    width = entry.width,
                    height = entry.height,
                    jpegOrientation = entry.jpegOrientation,
                    sensorTimestampNs = entry.sensorTimestampNs,
                    captureMetadata = entry.metadata,
                    captureMetadataStatus = if (entry.metadata != null) {
                        CaptureMetadataStatus.MATCHED_EXACT
                    } else {
                        CaptureMetadataStatus.UNAVAILABLE_TIMEOUT
                    }
                )
            )
        } else {
            Result.failure(IllegalStateException("Still capture #$captureId timed out waiting for timestamp-matched JPEG."))
        }
    }

    fun failCapture(captureId: Long): Boolean = synchronized(lock) {
        val entry = pendingById.remove(captureId) ?: return false
        if (entry.completed) return false
        entry.completed = true
        true
    }

    fun clearSession(sessionGeneration: Long): List<Long> = synchronized(lock) {
        val cancelledIds = mutableListOf<Long>()
        val it = pendingById.entries.iterator()
        while (it.hasNext()) {
            val e = it.next().value
            if (e.sessionGeneration == sessionGeneration && !e.completed) {
                e.completed = true
                cancelledIds.add(e.captureId)
                it.remove()
            }
        }
        bufferedImages.removeAll { it.sessionGeneration == sessionGeneration }
        cancelledIds
    }

    fun clearAll(): List<Long> = synchronized(lock) {
        val ids = pendingById.values.filter { !it.completed }.map { it.captureId }
        pendingById.clear()
        bufferedImages.clear()
        ids
    }

    private fun tryResolveLocked(entry: PendingEntry, allowMissingMeta: Boolean): StillCaptureOutput? {
        val bytes = entry.jpegBytes ?: return null
        if (!allowMissingMeta && entry.metadata == null) return null
        if (entry.completed) return null
        entry.completed = true
        pendingById.remove(entry.captureId)
        return StillCaptureOutput(
            captureId = entry.captureId,
            sessionGeneration = entry.sessionGeneration,
            jpegBytes = bytes,
            width = entry.width,
            height = entry.height,
            jpegOrientation = entry.jpegOrientation,
            sensorTimestampNs = entry.sensorTimestampNs,
            captureMetadata = entry.metadata,
            captureMetadataStatus = if (entry.metadata != null) {
                CaptureMetadataStatus.MATCHED_EXACT
            } else {
                CaptureMetadataStatus.UNAVAILABLE_UNREPORTED
            }
        )
    }
}
