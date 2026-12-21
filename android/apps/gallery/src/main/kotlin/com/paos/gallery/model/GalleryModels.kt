package com.paos.gallery.model

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class PhotoAccessLevel {
    FULL_ACCESS,
    PARTIAL_ACCESS,
    DENIED
}

enum class GalleryVisionGoal(val maxEdgePx: Int, val jpegQuality: Int) {
    DESCRIBE(maxEdgePx = 960, jpegQuality = 82),
    TAGS(maxEdgePx = 960, jpegQuality = 82),
    READ(maxEdgePx = 1920, jpegQuality = 85),
    EXTRACT(maxEdgePx = 1920, jpegQuality = 85),
    SUMMARIZE(maxEdgePx = 1920, jpegQuality = 85),
    QUESTION(maxEdgePx = 1920, jpegQuality = 85)
}

enum class AnalysisRecordStatus {
    ANALYZED,
    FAILED,
    INVALIDATED
}

enum class PhotoAccessCheckResult {
    ACCESSIBLE_MATCH,
    DELETED_OR_REVOKED,
    QUERY_FAILED
}

/**
 * Authoritative load outcome distinguishing a complete gallery snapshot, a paginated partial slice,
 * and a MediaStore/provider query failure. Only [Complete] may prune/invalidate stored analyses or vectors!
 */
sealed interface PhotoLoadResult {
    val accessLevel: PhotoAccessLevel

    data class Complete(
        val photos: List<PhotoItem>,
        val totalCount: Int,
        override val accessLevel: PhotoAccessLevel
    ) : PhotoLoadResult

    data class Partial(
        val photos: List<PhotoItem>,
        val totalCount: Int,
        val loadedOffset: Int,
        val hasMore: Boolean,
        override val accessLevel: PhotoAccessLevel
    ) : PhotoLoadResult

    data class QueryFailed(
        val reason: String,
        override val accessLevel: PhotoAccessLevel
    ) : PhotoLoadResult
}

/**
 * Read-only reference to a user-accessible local photo (MediaStore or System Photo Picker).
 * Security invariant: [contentUri] is strictly local-only and NEVER serialized into AAP outputs or logs.
 */
data class PhotoItem(
    val stableRef: String,
    val contentUri: String,
    val displayName: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
    val dateTakenEpochMs: Long,
    val dateModifiedEpochSec: Long,
    val versionFingerprint: String,
    val fromPhotoPicker: Boolean = false
) {
    val dateGroupKey: String
        get() = formatDateGroupKey(dateTakenEpochMs)

    val aspectRatio: Float
        get() = if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 1f

    companion object {
        private val DAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd")

        fun formatDateGroupKey(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
            if (epochMs <= 0L) return "Unknown"
            return Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate().format(DAY_FORMAT)
        }

        fun computeVersionFingerprint(
            sizeBytes: Long,
            dateModifiedEpochSec: Long,
            width: Int,
            height: Int,
            generationModified: Long = 0L
        ): String = "$sizeBytes|$dateModifiedEpochSec|${width}x$height|$generationModified"
    }
}

data class PhotoDateGroup(
    val dateKey: String,
    val photos: List<PhotoItem>
)

data class StructuredFieldEntry(
    val item: String,
    val date: String? = null,
    val time: String? = null,
    val end: String? = null,
    val location: String? = null,
    val zone: String? = null,
    val due: String? = null
)

data class PhotoAnalysisRecord(
    val stableRef: String,
    val versionFingerprint: String,
    val goal: GalleryVisionGoal,
    val status: AnalysisRecordStatus,
    val description: String,
    val scene: String,
    val objects: List<String>,
    val ocrText: String,
    val tags: List<String>,
    val fields: List<StructuredFieldEntry>,
    val uncertainty: String,
    val needsConfirmation: Boolean,
    val modelName: String,
    val analyzedAtEpochMs: Long,
    val sourceId: String,
    val analysisVersion: Int
)

data class GalleryModelConfig(
    val baseUrl: String = "",
    val modelName: String = "",
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val hasApiKey: Boolean = false
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && modelName.isNotBlank() && hasApiKey

    companion object {
        const val MIN_TIMEOUT_SECONDS = 10
        const val MAX_TIMEOUT_SECONDS = 90
        const val DEFAULT_TIMEOUT_SECONDS = 30
    }
}

data class GalleryModelCredentials(
    val baseUrl: String,
    val modelName: String,
    val apiKey: String,
    val timeoutSeconds: Int = GalleryModelConfig.DEFAULT_TIMEOUT_SECONDS
) {
    override fun toString(): String =
        "GalleryModelCredentials(baseUrl=$baseUrl, modelName=$modelName, apiKey=***REDACTED***, timeoutSeconds=$timeoutSeconds)"
}

// =====================================================================
// PAOS AI Gallery 0.2 — Local Semantic Model, Vector Index & NL Search
// =====================================================================

enum class SemanticModelStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    READY,
    CORRUPT,
    ERROR
}

enum class SemanticIndexRecordStatus {
    INDEXED,
    FAILED,
    STALE
}

enum class SemanticIndexJobState {
    IDLE,
    INDEXING,
    PAUSED,
    COMPLETED,
    CANCELLED,
    ERROR
}

enum class SearchExecutionMode {
    HYBRID_SEMANTIC,
    ANALYSIS_TEXT_ONLY
}

data class SemanticModelInfo(
    val modelId: String = DEFAULT_MODEL_ID,
    val modelVersion: String = DEFAULT_MODEL_VERSION,
    val displayName: String = "SigLIP 2 Base Patch16-224 (INT8)",
    val license: String = "Apache-2.0",
    val embeddingDimensions: Int = 768,
    val hardwareAcceleration: String = "CPU",
    val status: SemanticModelStatus = SemanticModelStatus.NOT_INSTALLED,
    val storageBytes: Long = 0L,
    val downloadProgress: Float = 0f,
    val statusDetail: String = ""
) {
    val isReady: Boolean get() = status == SemanticModelStatus.READY

    companion object {
        const val DEFAULT_MODEL_ID = "siglip2-base-patch16-224-int8"
        const val DEFAULT_MODEL_VERSION = "1.0"
    }
}

data class PhotoEmbeddingRecord(
    val stableRef: String,
    val versionFingerprint: String,
    val modelId: String,
    val modelVersion: String,
    val dimensions: Int,
    val vector: FloatArray,
    val status: SemanticIndexRecordStatus,
    val updatedAtEpochMs: Long,
    val photoDateTakenMs: Long,
    val photoWidth: Int,
    val photoHeight: Int
)

data class SemanticIndexProgress(
    val jobState: SemanticIndexJobState = SemanticIndexJobState.IDLE,
    val processedInJob: Int = 0,
    val totalInJob: Int = 0,
    val newlyIndexedInJob: Int = 0,
    val skippedAlreadyIndexed: Int = 0,
    val failedInJob: Int = 0,
    val lastError: String? = null,
    val avgEncodeMs: Long = 0L
)

data class ParsedTimeRange(
    val startEpochMs: Long,
    val endEpochMs: Long,
    val label: String
)

data class ParsedNaturalQuery(
    val rawQuery: String,
    val semanticText: String,
    val keywords: List<String>,
    val timeRange: ParsedTimeRange? = null,
    val preferNight: Boolean = false,
    val preferWallpaper: Boolean = false,
    val preferDocument: Boolean = false
)

data class PhotoSearchHit(
    val photo: PhotoItem,
    val opaquePhotoId: String,
    val relevanceScore: Float,
    val semanticScore: Float,
    val textMatchScore: Float,
    val metadataBonus: Float,
    val matchedTags: List<String>,
    val hasOcrMatch: Boolean,
    val isSemanticallyIndexed: Boolean,
    val isCloudAnalyzed: Boolean
)

data class PhotoSearchResponse(
    val parsedQuery: ParsedNaturalQuery,
    val hits: List<PhotoSearchHit>,
    val mode: SearchExecutionMode,
    val totalAccessiblePhotos: Int,
    val indexedAccessiblePhotos: Int,
    val analyzedAccessiblePhotos: Int,
    val unindexedAccessiblePhotos: Int,
    val searchLatencyMs: Long
) {
    val coverageRatio: Float
        get() = if (totalAccessiblePhotos <= 0) 0f else indexedAccessiblePhotos.toFloat() / totalAccessiblePhotos.toFloat()
}
