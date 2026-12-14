package com.paos.camera.capture

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class PhotoSaveResult(
    val uriString: String,
    val displayName: String,
    val byteCount: Int
)

/**
 * Replaceable JPEG gallery saver interface so both real Android MediaStore and failure-cleanup
 * unit/instrumented tests can be verified deterministically.
 */
interface PhotoSaver {
    fun saveJpeg(
        jpegBytes: ByteArray,
        displayName: String = MediaStorePhotoSaver.defaultDisplayName()
    ): Result<PhotoSaveResult>
}

/**
 * Minimal MediaStore adapter allowing failure injection (e.g., stream write failure or commit failure)
 * to prove incomplete IS_PENDING records are always deleted.
 */
interface MediaStoreDelegate {
    fun insert(values: ContentValues): Uri?
    fun openOutputStream(uri: Uri): OutputStream?
    fun update(uri: Uri, values: ContentValues): Int
    fun delete(uri: Uri): Int
}

class AndroidMediaStoreDelegate(
    private val contentResolver: ContentResolver
) : MediaStoreDelegate {
    override fun insert(values: ContentValues): Uri? =
        contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)

    override fun openOutputStream(uri: Uri): OutputStream? =
        contentResolver.openOutputStream(uri)

    override fun update(uri: Uri, values: ContentValues): Int =
        contentResolver.update(uri, values, null, null)

    override fun delete(uri: Uri): Int =
        contentResolver.delete(uri, null, null)
}

/**
 * Saves JPEG captures to Pictures/PAOS AI Camera via Android MediaStore.
 * - API 29+: uses RELATIVE_PATH + IS_PENDING = 1 -> write -> IS_PENDING = 0 (zero storage permission needed).
 * - API 26–28: uses compatible MediaStore insert + stream write (caller checks legacy WRITE_EXTERNAL_STORAGE).
 * - On ANY failure during stream open, write, flush, or IS_PENDING clear: deletes the incomplete record.
 */
class MediaStorePhotoSaver(
    private val delegate: MediaStoreDelegate,
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : PhotoSaver {

    constructor(context: Context) : this(AndroidMediaStoreDelegate(context.contentResolver))

    override fun saveJpeg(jpegBytes: ByteArray, displayName: String): Result<PhotoSaveResult> {
        if (jpegBytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("Captured JPEG byte array is empty."))
        }
        val cleanName = if (displayName.endsWith(".jpg", ignoreCase = true)) displayName else "$displayName.jpg"
        val nowMs = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, cleanName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            put(MediaStore.Images.Media.DATE_ADDED, nowMs / 1000L)
            if (sdkInt >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, GALLERY_RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val uri = try {
            delegate.insert(values)
        } catch (t: Throwable) {
            return Result.failure(IOException("MediaStore insert failed: ${t.message}", t))
        } ?: return Result.failure(IOException("MediaStore insert returned null URI."))

        return try {
            val out = delegate.openOutputStream(uri)
                ?: throw IOException("MediaStore openOutputStream returned null for $uri")
            out.use { stream ->
                stream.write(jpegBytes)
                stream.flush()
            }
            if (sdkInt >= Build.VERSION_CODES.Q) {
                val publishValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                val updated = delegate.update(uri, publishValues)
                if (updated <= 0) {
                    throw IOException("Failed to clear IS_PENDING on $uri (updated=$updated)")
                }
            }
            Result.success(
                PhotoSaveResult(
                    uriString = uri.toString(),
                    displayName = cleanName,
                    byteCount = jpegBytes.size
                )
            )
        } catch (t: Throwable) {
            // Strictly clean up incomplete / pending MediaStore row on ANY failure
            runCatching { delegate.delete(uri) }
            Result.failure(t)
        }
    }

    companion object {
        val GALLERY_RELATIVE_PATH: String = "${Environment.DIRECTORY_PICTURES}/PAOS AI Camera"

        private val fileStampFormatter: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneOffset.UTC)

        fun defaultDisplayName(now: Instant = Instant.now()): String =
            "PAOS_${fileStampFormatter.format(now)}.jpg"
    }
}
