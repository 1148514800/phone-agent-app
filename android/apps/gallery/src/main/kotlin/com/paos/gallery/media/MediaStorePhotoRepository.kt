package com.paos.gallery.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Size
import androidx.core.content.ContextCompat
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoDateGroup
import com.paos.gallery.model.PhotoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure grouping helper usable in both Android runtime and JVM unit tests.
 */
object PhotoGrouping {
    fun groupByDate(
        photos: List<PhotoItem>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): List<PhotoDateGroup> {
        if (photos.isEmpty()) return emptyList()
        val sorted = photos.sortedWith(
            compareByDescending<PhotoItem> { it.dateTakenEpochMs }
                .thenByDescending { it.dateModifiedEpochSec }
                .thenBy { it.stableRef }
        )
        val grouped = linkedMapOf<String, MutableList<PhotoItem>>()
        for (photo in sorted) {
            val key = PhotoItem.formatDateGroupKey(photo.dateTakenEpochMs, zoneId)
            grouped.getOrPut(key) { mutableListOf() }.add(photo)
        }
        return grouped.entries.map { (dateKey, list) -> PhotoDateGroup(dateKey, list) }
    }
}

/**
 * Strict read-only photo source abstraction.
 * Never copies, modifies, moves, or deletes user photos.
 */
interface PhotoSourceRepository {
    fun checkAccessLevel(): PhotoAccessLevel
    suspend fun loadAccessiblePhotos(pickerUris: List<String> = emptyList()): List<PhotoItem>
    suspend fun loadThumbnail(photo: PhotoItem, maxEdgePx: Int = 360): Bitmap?
    suspend fun loadPreviewBitmap(photo: PhotoItem, maxEdgePx: Int = 1600): Bitmap?
    suspend fun encodePhotoForUpload(photo: PhotoItem, maxEdgePx: Int, jpegQuality: Int): Result<ByteArray>
}

class MediaStorePhotoRepository(
    context: Context
) : PhotoSourceRepository {

    private val appContext = context.applicationContext
    private val contentResolver = appContext.contentResolver

    private val maxCacheKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 10L)
        .toInt()
        .coerceIn(4 * 1024, 24 * 1024)

    private val bitmapCache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    override fun checkAccessLevel(): PhotoAccessLevel {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                val full = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_MEDIA_IMAGES
                ) == PackageManager.PERMISSION_GRANTED
                if (full) {
                    PhotoAccessLevel.FULL_ACCESS
                } else {
                    val partial = ContextCompat.checkSelfPermission(
                        appContext,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                    ) == PackageManager.PERMISSION_GRANTED
                    if (partial) PhotoAccessLevel.PARTIAL_ACCESS else PhotoAccessLevel.DENIED
                }
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                val full = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_MEDIA_IMAGES
                ) == PackageManager.PERMISSION_GRANTED
                if (full) PhotoAccessLevel.FULL_ACCESS else PhotoAccessLevel.DENIED
            }
            else -> {
                val legacy = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
                if (legacy) PhotoAccessLevel.FULL_ACCESS else PhotoAccessLevel.DENIED
            }
        }
    }

    override suspend fun loadAccessiblePhotos(pickerUris: List<String>): List<PhotoItem> = withContext(Dispatchers.IO) {
        val result = linkedMapOf<String, PhotoItem>()
        val access = checkAccessLevel()
        if (access != PhotoAccessLevel.DENIED) {
            queryMediaStorePhotos().forEach { item ->
                result[item.stableRef] = item
            }
        }
        for (uriStr in pickerUris.distinct()) {
            val item = resolvePickerUri(uriStr) ?: continue
            if (item.stableRef !in result) {
                result[item.stableRef] = item
            }
        }
        result.values.sortedWith(
            compareByDescending<PhotoItem> { it.dateTakenEpochMs }
                .thenByDescending { it.dateModifiedEpochSec }
                .thenBy { it.stableRef }
        )
    }

    private fun queryMediaStorePhotos(): List<PhotoItem> {
        val projection = buildList {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DISPLAY_NAME)
            add(MediaStore.Images.Media.MIME_TYPE)
            add(MediaStore.Images.Media.WIDTH)
            add(MediaStore.Images.Media.HEIGHT)
            add(MediaStore.Images.Media.SIZE)
            add(MediaStore.Images.Media.DATE_TAKEN)
            add(MediaStore.Images.Media.DATE_MODIFIED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.Images.Media.GENERATION_MODIFIED)
            }
        }.toTypedArray()

        val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_MODIFIED} DESC, ${MediaStore.Images.Media._ID} DESC"
        val items = mutableListOf<PhotoItem>()
        runCatching {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
                val widthCol = cursor.getColumnIndex(MediaStore.Images.Media.WIDTH)
                val heightCol = cursor.getColumnIndex(MediaStore.Images.Media.HEIGHT)
                val sizeCol = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
                val takenCol = cursor.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                val modCol = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                val genCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Images.Media.GENERATION_MODIFIED)
                } else {
                    -1
                }

                while (cursor.moveToNext() && items.size < MAX_QUERY_LIMIT) {
                    val id = cursor.getLong(idCol)
                    val displayName = if (nameCol >= 0) cursor.getString(nameCol).orEmpty().ifBlank { "IMG_$id" } else "IMG_$id"
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty().ifBlank { "image/jpeg" } else "image/jpeg"
                    val width = if (widthCol >= 0) cursor.getInt(widthCol).coerceAtLeast(0) else 0
                    val height = if (heightCol >= 0) cursor.getInt(heightCol).coerceAtLeast(0) else 0
                    val size = if (sizeCol >= 0) cursor.getLong(sizeCol).coerceAtLeast(0L) else 0L
                    val dateModifiedSec = if (modCol >= 0) cursor.getLong(modCol).coerceAtLeast(0L) else 0L
                    val rawTaken = if (takenCol >= 0) cursor.getLong(takenCol).coerceAtLeast(0L) else 0L
                    val dateTakenMs = if (rawTaken > 0L) rawTaken else dateModifiedSec * 1000L
                    val generation = if (genCol >= 0) cursor.getLong(genCol).coerceAtLeast(0L) else 0L

                    val contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    items.add(
                        PhotoItem(
                            stableRef = "ms:$id",
                            contentUri = contentUri.toString(),
                            displayName = displayName,
                            mimeType = mime,
                            width = width,
                            height = height,
                            sizeBytes = size,
                            dateTakenEpochMs = dateTakenMs,
                            dateModifiedEpochSec = dateModifiedSec,
                            versionFingerprint = PhotoItem.computeVersionFingerprint(
                                sizeBytes = size,
                                dateModifiedEpochSec = dateModifiedSec,
                                width = width,
                                height = height,
                                generationModified = generation
                            ),
                            fromPhotoPicker = false
                        )
                    )
                }
            }
        }
        return items
    }

    private fun resolvePickerUri(uriString: String): PhotoItem? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        // Verify the URI is still readable (if deleted or access revoked, returns null -> invalidates record!)
        var displayName = uri.lastPathSegment ?: "PickedPhoto"
        var sizeBytes = 0L
        var dateModifiedSec = 0L
        var width = 0
        var height = 0
        val mime = runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty().ifBlank { "image/jpeg" }

        val queryOk = runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use false
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                val modIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val wIdx = c.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                val hIdx = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                if (nameIdx >= 0) c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) sizeBytes = c.getLong(sizeIdx).coerceAtLeast(0L)
                if (modIdx >= 0 && !c.isNull(modIdx)) dateModifiedSec = c.getLong(modIdx).coerceAtLeast(0L)
                if (wIdx >= 0 && !c.isNull(wIdx)) width = c.getInt(wIdx).coerceAtLeast(0)
                if (hIdx >= 0 && !c.isNull(hIdx)) height = c.getInt(hIdx).coerceAtLeast(0)
                true
            } ?: false
        }.getOrDefault(false)

        // Probe stream accessibility & dimensions if not reported by cursor
        val streamReadable = runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                if (width == 0 || height == 0) {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(input, null, opts)
                    if (opts.outWidth > 0 && opts.outHeight > 0) {
                        width = opts.outWidth
                        height = opts.outHeight
                    }
                }
                true
            } ?: false
        }.getOrDefault(false)

        if (!queryOk && !streamReadable) return null
        if (!streamReadable) return null

        val dateTakenMs = if (dateModifiedSec > 0L) dateModifiedSec * 1000L else System.currentTimeMillis()
        val stableRef = "picker:${sha256Prefix(uriString)}"
        return PhotoItem(
            stableRef = stableRef,
            contentUri = uriString,
            displayName = displayName,
            mimeType = mime,
            width = width,
            height = height,
            sizeBytes = sizeBytes,
            dateTakenEpochMs = dateTakenMs,
            dateModifiedEpochSec = dateModifiedSec,
            versionFingerprint = PhotoItem.computeVersionFingerprint(
                sizeBytes = sizeBytes,
                dateModifiedEpochSec = dateModifiedSec,
                width = width,
                height = height
            ),
            fromPhotoPicker = true
        )
    }

    override suspend fun loadThumbnail(photo: PhotoItem, maxEdgePx: Int): Bitmap? = withContext(Dispatchers.IO) {
        val cacheKey = "thumb|${photo.stableRef}|${photo.versionFingerprint}|$maxEdgePx"
        bitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        val uri = runCatching { Uri.parse(photo.contentUri) }.getOrNull() ?: return@withContext null
        val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !photo.fromPhotoPicker) {
            runCatching {
                contentResolver.loadThumbnail(uri, Size(maxEdgePx, maxEdgePx), null)
            }.getOrNull() ?: decodeBoundedOrientedBitmap(uri, maxEdgePx)
        } else {
            decodeBoundedOrientedBitmap(uri, maxEdgePx)
        }
        if (bmp != null) {
            bitmapCache.put(cacheKey, bmp)
        }
        bmp
    }

    override suspend fun loadPreviewBitmap(photo: PhotoItem, maxEdgePx: Int): Bitmap? = withContext(Dispatchers.IO) {
        val cacheKey = "preview|${photo.stableRef}|${photo.versionFingerprint}|$maxEdgePx"
        bitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }
        val uri = runCatching { Uri.parse(photo.contentUri) }.getOrNull() ?: return@withContext null
        val bmp = decodeBoundedOrientedBitmap(uri, maxEdgePx)
        if (bmp != null) {
            bitmapCache.put(cacheKey, bmp)
        }
        bmp
    }

    override suspend fun encodePhotoForUpload(
        photo: PhotoItem,
        maxEdgePx: Int,
        jpegQuality: Int
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val uri = Uri.parse(photo.contentUri)
            val bitmap = decodeBoundedOrientedBitmap(uri, maxEdgePx)
                ?: throw IllegalStateException("Unable to decode selected photo (access may have been revoked).")
            try {
                encodeBitmapToBoundedJpeg(bitmap, maxEdgePx, jpegQuality)
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private fun decodeBoundedOrientedBitmap(uri: Uri, maxEdgePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val hasBounds = runCatching {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            bounds.outWidth > 0 && bounds.outHeight > 0
        }.getOrDefault(false)
        if (!hasBounds) return null

        val orientation = readExifOrientation(uri)
        val longest = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / (sample * 2) >= maxEdgePx) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = runCatching {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        }.getOrNull() ?: return null

        return transformAndScaleBitmap(raw, orientation, maxEdgePx)
    }

    private fun readExifOrientation(uri: Uri): Int = runCatching {
        contentResolver.openInputStream(uri)?.use { input ->
            ExifInterface(input).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    companion object {
        private const val MAX_QUERY_LIMIT = 2000

        /**
         * Scales (without cropping) and applies EXIF orientation to produce an upright bitmap
         * whose longest edge is `<= maxEdgePx`. Exposed for instrumented testing.
         */
        fun transformAndScaleBitmap(source: Bitmap, exifOrientation: Int, maxEdgePx: Int): Bitmap {
            val matrix = Matrix()
            when (exifOrientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                else -> Unit
            }
            val longest = max(source.width, source.height)
            val scale = if (longest > maxEdgePx && maxEdgePx > 0) {
                maxEdgePx.toFloat() / longest.toFloat()
            } else {
                1f
            }
            if (scale < 1f) {
                matrix.postScale(scale, scale)
            }
            if (matrix.isIdentity) return source
            val transformed = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            if (transformed !== source && !source.isRecycled) {
                source.recycle()
            }
            return transformed
        }

        /**
         * Compresses a bitmap into an in-memory JPEG byte array scaled to `<= maxEdgePx` longest edge.
         * Never writes to external storage or MediaStore.
         */
        fun encodeBitmapToBoundedJpeg(bitmap: Bitmap, maxEdgePx: Int, jpegQuality: Int): ByteArray {
            val longest = max(bitmap.width, bitmap.height)
            val working = if (longest > maxEdgePx && maxEdgePx > 0) {
                val ratio = maxEdgePx.toFloat() / longest.toFloat()
                val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
                val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            } else {
                bitmap
            }
            try {
                val out = ByteArrayOutputStream()
                val q = jpegQuality.coerceIn(70, 95)
                if (!working.compress(Bitmap.CompressFormat.JPEG, q, out)) {
                    throw IllegalStateException("JPEG compression failed.")
                }
                return out.toByteArray()
            } finally {
                if (working !== bitmap && !working.isRecycled) {
                    working.recycle()
                }
            }
        }

        private fun sha256Prefix(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
