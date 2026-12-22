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
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Size
import androidx.core.content.ContextCompat
import com.paos.gallery.model.PhotoAccessCheckResult
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoDateGroup
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoLoadResult
import com.paos.gallery.model.PhotoPageCursor
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure grouping & deduplication helpers usable in both Android runtime and JVM unit tests.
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

    /**
     * Extracts canonical MediaStore numeric ID when a System Photo Picker or MediaStore URI wraps
     * a MediaStore image ID (e.g., `content://media/picker/.../media/42` or `.../images/media/42?foo=bar`).
     */
    fun extractCanonicalMediaStoreId(uriString: String): Long? {
        val clean = uriString.substringBefore('?').substringBefore('#')
        val m = MEDIA_ID_SUFFIX_REGEX.find(clean)
        return m?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    /**
     * Deduplicates MediaStore and Picker items cleanly:
     * 1. Prefer MediaStore item when both share the same `stableRef` (`ms:<id>`).
     * 2. Also collapse picker duplicates matching `(displayName, sizeBytes, width, height)` with non-zero size.
     */
    fun deduplicatePhotos(mediaStorePhotos: List<PhotoItem>, pickerPhotos: List<PhotoItem>): List<PhotoItem> {
        val byRef = linkedMapOf<String, PhotoItem>()
        val contentKeys = hashSetOf<String>()
        for (ms in mediaStorePhotos) {
            byRef[ms.stableRef] = ms
            if (ms.sizeBytes > 0L) {
                contentKeys.add("${ms.displayName}|${ms.sizeBytes}|${ms.width}x${ms.height}")
            }
        }
        for (pick in pickerPhotos) {
            if (pick.stableRef in byRef) continue
            val contentKey = if (pick.sizeBytes > 0L) {
                "${pick.displayName}|${pick.sizeBytes}|${pick.width}x${pick.height}"
            } else {
                null
            }
            if (contentKey != null && contentKey in contentKeys) continue
            byRef[pick.stableRef] = pick
            if (contentKey != null) contentKeys.add(contentKey)
        }
        return byRef.values.sortedWith(
            compareByDescending<PhotoItem> { it.dateTakenEpochMs }
                .thenByDescending { it.dateModifiedEpochSec }
                .thenBy { it.stableRef }
        )
    }

    private val MEDIA_ID_SUFFIX_REGEX = Regex("""/(?:images/media|media)/(\d+)$""")
}

/**
 * Strict read-only photo source abstraction (Gallery 0.2).
 * Supports unlimited paged loading (>2,000 photos), tri-state query failure distinction,
 * persisted Photo Picker URI verification, and EXIF-correct local 224×224 RGB extraction.
 * Never copies, modifies, moves, or deletes user photos.
 */
interface PhotoSourceRepository {
    fun checkAccessLevel(): PhotoAccessLevel

    /**
     * Loads the complete authoritative snapshot of ALL accessible photos (paged internally with ZERO 2,000 cap).
     * Returns [PhotoLoadResult.QueryFailed] if MediaStore throws or returns null (NEVER falsely empty!).
     */
    suspend fun loadAllAccessiblePhotos(pickerUris: List<String> = emptyList()): PhotoLoadResult

    /**
     * Loads a paginated slice for smooth UI browsing on large galleries (>2,000 photos) with exact total count.
     * Supports keyset [cursor] to prevent skipped/duplicated rows during concurrent MediaStore changes (0.2 Audit Fix).
     */
    suspend fun loadPhotoPage(
        limit: Int,
        offset: Int,
        pickerUris: List<String> = emptyList(),
        cursor: PhotoPageCursor? = null
    ): PhotoLoadResult

    /**
     * Filters [persistedUris] down to URIs still readable by this process (for startup restoration).
     */
    suspend fun filterReadablePickerUris(persistedUris: List<String>): Pair<List<String>, List<String>>

    /**
     * Live tri-state check for a single photo's accessibility and version fingerprint.
     */
    suspend fun checkPhotoVersion(
        stableRef: String,
        expectedVersion: String,
        pickerUris: List<String> = emptyList()
    ): PhotoAccessCheckResult

    /**
     * Computes actual file content SHA-256 lazily (used ONLY to confirm EXACT_DUPLICATE pairs).
     */
    suspend fun computeContentSha256(photo: PhotoItem): Result<String> =
        Result.failure(UnsupportedOperationException("Content SHA-256 not supported by this repository."))

    suspend fun loadThumbnail(photo: PhotoItem, maxEdgePx: Int = 360): Bitmap?
    suspend fun loadPreviewBitmap(photo: PhotoItem, maxEdgePx: Int = 1600): Bitmap?

    /** Loads an upright EXIF-oriented `targetSize x targetSize` RGB bitmap strictly in memory for local indexing. */
    suspend fun loadSemanticInputBitmap(photo: PhotoItem, targetSize: Int = 224): Result<Bitmap>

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

    override suspend fun loadAllAccessiblePhotos(pickerUris: List<String>): PhotoLoadResult = withContext(Dispatchers.IO) {
        val access = checkAccessLevel()
        val mediaPhotos = if (access != PhotoAccessLevel.DENIED) {
            queryAllMediaStorePhotosPaged().getOrElse { err ->
                return@withContext PhotoLoadResult.QueryFailed(
                    reason = err.message ?: "MediaStore query failed.",
                    accessLevel = access
                )
            }
        } else {
            emptyList()
        }
        val pickerPhotos = resolvePickerUris(pickerUris)
        val merged = PhotoGrouping.deduplicatePhotos(mediaPhotos, pickerPhotos)
        PhotoLoadResult.Complete(
            photos = merged,
            totalCount = merged.size,
            accessLevel = access
        )
    }

    override suspend fun loadPhotoPage(
        limit: Int,
        offset: Int,
        pickerUris: List<String>,
        cursor: PhotoPageCursor?
    ): PhotoLoadResult = withContext(Dispatchers.IO) {
        val safeLimit = limit.coerceIn(1, 500)
        val safeOffset = offset.coerceAtLeast(0)
        val access = checkAccessLevel()
        if (access == PhotoAccessLevel.DENIED) {
            val pickerPhotos = resolvePickerUris(pickerUris)
            val slice = pickerPhotos.drop(safeOffset).take(safeLimit)
            return@withContext if (safeOffset == 0 && slice.size == pickerPhotos.size) {
                PhotoLoadResult.Complete(slice, pickerPhotos.size, access)
            } else {
                PhotoLoadResult.Partial(
                    photos = slice,
                    totalCount = pickerPhotos.size,
                    loadedOffset = safeOffset,
                    hasMore = safeOffset + slice.size < pickerPhotos.size,
                    accessLevel = access
                )
            }
        }
        val totalMedia = countMediaStorePhotos().getOrElse { err ->
            return@withContext PhotoLoadResult.QueryFailed(err.message ?: "MediaStore count failed.", access)
        }
        // Fetch limit + 1 via keyset cursor so hasMore is authoritative even under concurrent inserts/deletes
        val rawPage = queryMediaStoreKeysetPage(safeLimit + 1, cursor, if (cursor == null) safeOffset else 0).getOrElse { err ->
            return@withContext PhotoLoadResult.QueryFailed(err.message ?: "MediaStore page query failed.", access)
        }
        val hasMoreMedia = rawPage.size > safeLimit
        val pageMedia = if (hasMoreMedia) rawPage.take(safeLimit) else rawPage
        val nextCursor = pageMedia.lastOrNull()?.let { last ->
            last.stableRef.removePrefix("ms:").toLongOrNull()?.let { id ->
                PhotoPageCursor(
                    lastDateTakenMs = last.dateTakenEpochMs,
                    lastDateModifiedSec = last.dateModifiedEpochSec,
                    lastMediaId = id
                )
            }
        }
        val pickerPhotos = if (cursor == null && safeOffset == 0) resolvePickerUris(pickerUris) else emptyList()
        val merged = PhotoGrouping.deduplicatePhotos(pageMedia, pickerPhotos)
        val extraPickerCount = pickerPhotos.count { p -> pageMedia.none { it.stableRef == p.stableRef } }
        val total = totalMedia + extraPickerCount
        if (!hasMoreMedia && cursor == null && safeOffset == 0) {
            PhotoLoadResult.Complete(merged, total, access)
        } else {
            PhotoLoadResult.Partial(
                photos = merged,
                totalCount = total,
                loadedOffset = safeOffset,
                hasMore = hasMoreMedia,
                accessLevel = access,
                nextCursor = nextCursor
            )
        }
    }

    override suspend fun filterReadablePickerUris(persistedUris: List<String>): Pair<List<String>, List<String>> =
        withContext(Dispatchers.IO) {
            val valid = mutableListOf<String>()
            val revoked = mutableListOf<String>()
            for (raw in persistedUris.distinct()) {
                val uri = runCatching { Uri.parse(raw) }.getOrNull()
                if (uri == null) {
                    revoked.add(raw)
                    continue
                }
                try {
                    val readable = contentResolver.openInputStream(uri)?.use { true } ?: false
                    if (readable) {
                        valid.add(raw)
                    } else {
                        revoked.add(raw)
                    }
                } catch (_: SecurityException) {
                    revoked.add(raw)
                } catch (_: FileNotFoundException) {
                    revoked.add(raw)
                } catch (_: Throwable) {
                    // Transient provider error: keep URI persisted rather than falsely pruning!
                    valid.add(raw)
                }
            }
            valid to revoked
        }

    override suspend fun checkPhotoVersion(
        stableRef: String,
        expectedVersion: String,
        pickerUris: List<String>
    ): PhotoAccessCheckResult = withContext(Dispatchers.IO) {
        val access = checkAccessLevel()
        if (stableRef.startsWith("ms:")) {
            val id = stableRef.removePrefix("ms:").toLongOrNull()
                ?: return@withContext PhotoAccessCheckResult.DELETED_OR_REVOKED
            if (access != PhotoAccessLevel.DENIED) {
                val itemResult = querySingleMediaStorePhoto(id)
                val msOutcome = itemResult.fold(
                    onSuccess = { item ->
                        if (item != null && item.versionFingerprint == expectedVersion) {
                            PhotoAccessCheckResult.ACCESSIBLE_MATCH
                        } else if (item != null) {
                            // Photo exists in MediaStore but version changed
                            PhotoAccessCheckResult.DELETED_OR_REVOKED
                        } else {
                            null // Not visible in MediaStore (e.g. PARTIAL_ACCESS) -> check independent Picker grants
                        }
                    },
                    onFailure = { PhotoAccessCheckResult.QUERY_FAILED }
                )
                if (msOutcome != null) return@withContext msOutcome
            }
            // 0.2 Audit Fix #2: Check independent Photo Picker grant even when MediaStore access is DENIED or PARTIAL!
            val pickerMatched = resolvePickerUris(pickerUris).firstOrNull { it.stableRef == stableRef }
            return@withContext if (pickerMatched != null && pickerMatched.versionFingerprint == expectedVersion) {
                PhotoAccessCheckResult.ACCESSIBLE_MATCH
            } else {
                PhotoAccessCheckResult.DELETED_OR_REVOKED
            }
        }
        val pickerPhotos = resolvePickerUris(pickerUris)
        val matched = pickerPhotos.firstOrNull { it.stableRef == stableRef }
        if (matched != null && matched.versionFingerprint == expectedVersion) {
            PhotoAccessCheckResult.ACCESSIBLE_MATCH
        } else {
            PhotoAccessCheckResult.DELETED_OR_REVOKED
        }
    }

    override suspend fun computeContentSha256(photo: PhotoItem): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val uri = Uri.parse(photo.contentUri)
            val md = MessageDigest.getInstance("SHA-256")
            contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            } ?: throw IllegalStateException("Cannot open photo stream for SHA-256.")
            md.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private fun mediaStoreProjection(): Array<String> = buildList {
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

    private fun countMediaStorePhotos(): Result<Int> = runCatching {
        val cursor = contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID),
            null,
            null,
            null
        ) ?: throw IllegalStateException("MediaStore returned null cursor.")
        cursor.use { it.count.coerceAtLeast(0) }
    }

    private fun queryAllMediaStorePhotosPaged(): Result<List<PhotoItem>> = runCatching {
        val seenIds = hashSetOf<String>()
        val all = mutableListOf<PhotoItem>()
        var cursor: PhotoPageCursor? = null
        while (true) {
            val batch = queryMediaStoreKeysetPage(INTERNAL_BATCH_SIZE, cursor, 0).getOrThrow()
            if (batch.isEmpty()) break
            for (item in batch) {
                if (seenIds.add(item.stableRef)) {
                    all.add(item)
                }
            }
            if (batch.size < INTERNAL_BATCH_SIZE) break
            val last = batch.last()
            val lastId = last.stableRef.removePrefix("ms:").toLongOrNull() ?: break
            val next = PhotoPageCursor(last.dateTakenEpochMs, last.dateModifiedEpochSec, lastId)
            if (next == cursor) break
            cursor = next
        }
        all
    }

    private fun queryMediaStoreKeysetPage(
        limit: Int,
        cursor: PhotoPageCursor?,
        legacyOffset: Int
    ): Result<List<PhotoItem>> = runCatching {
        val projection = mediaStoreProjection()
        val (selection, selectionArgs) = if (cursor != null) {
            val dateExpr = "COALESCE(${MediaStore.Images.Media.DATE_TAKEN}, ${MediaStore.Images.Media.DATE_MODIFIED} * 1000)"
            val sel = "($dateExpr < ?) OR ($dateExpr = ? AND (${MediaStore.Images.Media.DATE_MODIFIED} < ? OR (${MediaStore.Images.Media.DATE_MODIFIED} = ? AND ${MediaStore.Images.Media._ID} < ?)))"
            val args = arrayOf(
                cursor.lastDateTakenMs.toString(),
                cursor.lastDateTakenMs.toString(),
                cursor.lastDateModifiedSec.toString(),
                cursor.lastDateModifiedSec.toString(),
                cursor.lastMediaId.toString()
            )
            sel to args
        } else {
            null to null
        }

        val mediaCursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val queryArgs = Bundle().apply {
                putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, limit)
                if (cursor == null && legacyOffset > 0) {
                    putInt(android.content.ContentResolver.QUERY_ARG_OFFSET, legacyOffset)
                }
                if (selection != null && selectionArgs != null) {
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                }
                putStringArray(
                    android.content.ContentResolver.QUERY_ARG_SORT_COLUMNS,
                    arrayOf(
                        MediaStore.Images.Media.DATE_TAKEN,
                        MediaStore.Images.Media.DATE_MODIFIED,
                        MediaStore.Images.Media._ID
                    )
                )
                putInt(
                    android.content.ContentResolver.QUERY_ARG_SORT_DIRECTION,
                    android.content.ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
                )
            }
            contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, queryArgs, null)
        } else {
            val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_MODIFIED} DESC, ${MediaStore.Images.Media._ID} DESC"
            contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, sortOrder)
        } ?: throw IllegalStateException("MediaStore returned null cursor.")

        mediaCursor.use { c ->
            val list = mutableListOf<PhotoItem>()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O && cursor == null && legacyOffset > 0 && !c.moveToPosition(legacyOffset - 1)) {
                return@use list
            }
            val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeCol = c.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
            val widthCol = c.getColumnIndex(MediaStore.Images.Media.WIDTH)
            val heightCol = c.getColumnIndex(MediaStore.Images.Media.HEIGHT)
            val sizeCol = c.getColumnIndex(MediaStore.Images.Media.SIZE)
            val takenCol = c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
            val modCol = c.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
            val genCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                c.getColumnIndex(MediaStore.Images.Media.GENERATION_MODIFIED)
            } else {
                -1
            }

            while (c.moveToNext() && list.size < limit) {
                val id = c.getLong(idCol)
                val displayName = if (nameCol >= 0) c.getString(nameCol).orEmpty().ifBlank { "IMG_$id" } else "IMG_$id"
                val mime = if (mimeCol >= 0) c.getString(mimeCol).orEmpty().ifBlank { "image/jpeg" } else "image/jpeg"
                val width = if (widthCol >= 0) c.getInt(widthCol).coerceAtLeast(0) else 0
                val height = if (heightCol >= 0) c.getInt(heightCol).coerceAtLeast(0) else 0
                val size = if (sizeCol >= 0) c.getLong(sizeCol).coerceAtLeast(0L) else 0L
                val dateModifiedSec = if (modCol >= 0) c.getLong(modCol).coerceAtLeast(0L) else 0L
                val rawTaken = if (takenCol >= 0) c.getLong(takenCol).coerceAtLeast(0L) else 0L
                val dateTakenMs = if (rawTaken > 0L) rawTaken else dateModifiedSec * 1000L
                val generation = if (genCol >= 0) c.getLong(genCol).coerceAtLeast(0L) else 0L
                val contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

                list.add(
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
            list
        }
    }

    private fun querySingleMediaStorePhoto(id: Long): Result<PhotoItem?> = runCatching {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        val cursor = contentResolver.query(uri, mediaStoreProjection(), null, null, null)
            ?: throw IllegalStateException("MediaStore single-photo query returned null cursor.")
        cursor.use { c ->
            if (!c.moveToFirst()) return@use null
            val nameCol = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeCol = c.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
            val widthCol = c.getColumnIndex(MediaStore.Images.Media.WIDTH)
            val heightCol = c.getColumnIndex(MediaStore.Images.Media.HEIGHT)
            val sizeCol = c.getColumnIndex(MediaStore.Images.Media.SIZE)
            val takenCol = c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
            val modCol = c.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
            val genCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                c.getColumnIndex(MediaStore.Images.Media.GENERATION_MODIFIED)
            } else {
                -1
            }
            val displayName = if (nameCol >= 0) c.getString(nameCol).orEmpty().ifBlank { "IMG_$id" } else "IMG_$id"
            val mime = if (mimeCol >= 0) c.getString(mimeCol).orEmpty().ifBlank { "image/jpeg" } else "image/jpeg"
            val width = if (widthCol >= 0) c.getInt(widthCol).coerceAtLeast(0) else 0
            val height = if (heightCol >= 0) c.getInt(heightCol).coerceAtLeast(0) else 0
            val size = if (sizeCol >= 0) c.getLong(sizeCol).coerceAtLeast(0L) else 0L
            val dateModifiedSec = if (modCol >= 0) c.getLong(modCol).coerceAtLeast(0L) else 0L
            val rawTaken = if (takenCol >= 0) c.getLong(takenCol).coerceAtLeast(0L) else 0L
            val dateTakenMs = if (rawTaken > 0L) rawTaken else dateModifiedSec * 1000L
            val generation = if (genCol >= 0) c.getLong(genCol).coerceAtLeast(0L) else 0L

            PhotoItem(
                stableRef = "ms:$id",
                contentUri = uri.toString(),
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
        }
    }

    private fun resolvePickerUris(pickerUris: List<String>): List<PhotoItem> {
        val list = mutableListOf<PhotoItem>()
        for (uriStr in pickerUris.distinct()) {
            resolvePickerUri(uriStr)?.let(list::add)
        }
        return list
    }

    private fun resolvePickerUri(uriString: String): PhotoItem? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        var displayName = uri.lastPathSegment ?: "PickedPhoto"
        var sizeBytes = 0L
        var dateTakenMs = 0L
        var dateModifiedSec = 0L
        var width = 0
        var height = 0
        val mime = runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty().ifBlank { "image/jpeg" }

        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    val takenIdx = c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                    val modIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    val wIdx = c.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                    val hIdx = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                    if (nameIdx >= 0) c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) sizeBytes = c.getLong(sizeIdx).coerceAtLeast(0L)
                    if (takenIdx >= 0 && !c.isNull(takenIdx)) dateTakenMs = c.getLong(takenIdx).coerceAtLeast(0L)
                    if (modIdx >= 0 && !c.isNull(modIdx)) dateModifiedSec = c.getLong(modIdx).coerceAtLeast(0L)
                    if (wIdx >= 0 && !c.isNull(wIdx)) width = c.getInt(wIdx).coerceAtLeast(0)
                    if (hIdx >= 0 && !c.isNull(hIdx)) height = c.getInt(hIdx).coerceAtLeast(0)
                }
            }
        }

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

        if (!streamReadable) return null

        // 0.2 Audit Fix: Deterministic timestamp — NEVER fall back to System.currentTimeMillis()!
        val resolvedDateTakenMs = when {
            dateTakenMs > 0L -> dateTakenMs
            dateModifiedSec > 0L -> dateModifiedSec * 1000L
            else -> 0L
        }
        // Canonicalize to ms:<id> if the Picker URI wraps a MediaStore photo ID to prevent duplicate identities!
        val canonicalMsId = PhotoGrouping.extractCanonicalMediaStoreId(uriString)
        val stableRef = if (canonicalMsId != null) {
            "ms:$canonicalMsId"
        } else {
            "picker:${sha256Prefix(uriString)}"
        }
        return PhotoItem(
            stableRef = stableRef,
            contentUri = uriString,
            displayName = displayName,
            mimeType = mime,
            width = width,
            height = height,
            sizeBytes = sizeBytes,
            dateTakenEpochMs = resolvedDateTakenMs,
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

    override suspend fun loadSemanticInputBitmap(photo: PhotoItem, targetSize: Int): Result<Bitmap> =
        withContext(Dispatchers.IO) {
            runCatching {
                val uri = Uri.parse(photo.contentUri)
                val oriented = decodeBoundedOrientedBitmap(uri, targetSize * 2)
                    ?: throw IllegalStateException("Unable to decode photo for local semantic indexing.")
                try {
                    Bitmap.createScaledBitmap(oriented, targetSize, targetSize, true)
                } finally {
                    if (!oriented.isRecycled) oriented.recycle()
                }
            }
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
        private const val INTERNAL_BATCH_SIZE = 500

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
