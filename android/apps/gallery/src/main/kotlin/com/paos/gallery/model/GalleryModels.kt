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
        override val accessLevel: PhotoAccessLevel,
        val nextCursor: PhotoPageCursor? = null
    ) : PhotoLoadResult

    data class QueryFailed(
        val reason: String,
        override val accessLevel: PhotoAccessLevel
    ) : PhotoLoadResult
}

/**
 * Keyset pagination cursor for MediaStore queries so concurrent inserts/deletes
 * never skip or duplicate photos between pages (0.2 Audit Fix).
 */
data class PhotoPageCursor(
    val lastDateTakenMs: Long,
    val lastDateModifiedSec: Long,
    val lastMediaId: Long
)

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
    val due: String? = null,
    val sourcePhotoIndex: Int? = null,
    val sourceOpaqueId: String? = null,
    val conflict: Boolean = false,
    val itemId: String? = null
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
        const val PREPROCESS_VERSION = 1
        const val DEFAULT_MODEL_VERSION = "1.0-pp1"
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
    val preferDocument: Boolean = false,
    val isPureDateQuery: Boolean = false,
    val invalidDateRange: Boolean = false
)

enum class SearchNoMatchReason {
    NONE,
    EMPTY_GALLERY,
    NOT_INDEXED,
    INVALID_DATE_RANGE,
    NO_MATCHING_PHOTOS
}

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
    val searchLatencyMs: Long,
    val noMatchReason: SearchNoMatchReason = if (hits.isEmpty()) SearchNoMatchReason.NO_MATCHING_PHOTOS else SearchNoMatchReason.NONE
) {
    val coverageRatio: Float
        get() = if (totalAccessiblePhotos <= 0) 0f else indexedAccessiblePhotos.toFloat() / totalAccessiblePhotos.toFloat()
}

// =====================================================================
// PAOS AI Gallery 0.3 — Smart Categories, Similar Search, Clustering,
// 3-Tier Duplicate Detection & Local Photo Quality Recommendation
// =====================================================================

/**
 * Built-in virtual photo categories (never moves/modifies original files; zero face recognition).
 */
enum class SmartPhotoCategory(
    val id: String,
    val defaultThreshold: Float,
    val enLabel: String,
    val zhLabel: String
) {
    LANDSCAPE("landscape", 0.058f, "Landscape", "风景"),
    FOOD("food", 0.060f, "Food", "美食"),
    ANIMALS("animals", 0.060f, "Animals", "动物"),
    ARCHITECTURE("architecture", 0.065f, "Architecture", "建筑"),
    CITY("city", 0.065f, "City", "城市"),
    NIGHT("night", 0.062f, "Night", "夜景"),
    PEOPLE_SCENE("people_scene", 0.060f, "People & Scenes", "人物场景"),
    DOCUMENT("document", 0.095f, "Documents", "文档"),
    WHITEBOARD("whiteboard", 0.098f, "Whiteboards", "白板"),
    RECEIPT("receipt", 0.098f, "Receipts", "票据"),
    SCREENSHOT("screenshot", 0.105f, "Screenshots", "截图");

    companion object {
        fun fromId(id: String): SmartPhotoCategory? =
            entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }
    }
}

enum class CategoryAssignmentSource {
    AUTO,
    USER_ADDED,
    USER_REMOVED
}

data class PhotoCategoryAssignment(
    val stableRef: String,
    val categoryId: String,
    val versionFingerprint: String,
    val modelId: String,
    val modelVersion: String,
    val confidence: Float,
    val source: CategoryAssignmentSource,
    val updatedAtEpochMs: Long
)

data class SmartCategorySummary(
    val category: SmartPhotoCategory,
    val photoCount: Int,
    val coverPhoto: PhotoItem? = null
)

data class PhotoVisualFeatureRecord(
    val stableRef: String,
    val versionFingerprint: String,
    val dhash64: Long,
    val ahash64: Long,
    val contentSha256: String?,
    val sharpnessScore: Float,
    val exposureScore: Float,
    val overexposedRatio: Float,
    val underexposedRatio: Float,
    val resolutionScore: Float,
    val qualityScore: Float,
    val qualityReasonCode: String,
    val updatedAtEpochMs: Long
)

/**
 * Strict 3-tier duplicate vs similarity hierarchy:
 * - [EXACT_DUPLICATE]: Verified identical actual file content SHA-256 hash.
 * - [NEAR_DUPLICATE]: Compressed/resized/re-encoded near-identical photo (perceptual + semantic + aspect match).
 * - [BURST_SAME_SCENE]: Consecutive shots or same scene captured closely in time.
 * - [SEMANTIC_SIMILAR]: Semantically similar photos across different times/framing (NOT duplicates).
 */
enum class PhotoClusterTier {
    EXACT_DUPLICATE,
    NEAR_DUPLICATE,
    BURST_SAME_SCENE,
    SEMANTIC_SIMILAR
}

data class PhotoClusterMember(
    val groupId: String,
    val stableRef: String,
    val photo: PhotoItem?,
    val opaquePhotoId: String,
    val similarityToBest: Float,
    val dhashHammingToBest: Int,
    val qualityScore: Float,
    val qualityReasonCode: String,
    val isRecommendedBest: Boolean,
    val isUserSelectedBest: Boolean
)

data class PhotoClusterGroup(
    val groupId: String,
    val tier: PhotoClusterTier,
    val reasonCode: String,
    val recommendedBestRef: String,
    val userSelectedBestRef: String?,
    val reclaimableBytes: Long,
    val modelId: String,
    val modelVersion: String,
    val updatedAtEpochMs: Long,
    val members: List<PhotoClusterMember>
) {
    val activeBestRef: String get() = userSelectedBestRef ?: recommendedBestRef
    val isDuplicateTier: Boolean get() = tier == PhotoClusterTier.EXACT_DUPLICATE || tier == PhotoClusterTier.NEAR_DUPLICATE
}

data class SimilarPhotoHit(
    val photo: PhotoItem,
    val opaquePhotoId: String,
    val similarityScore: Float,
    val dhashHamming: Int?,
    val matchedCategories: List<String>
)

data class SimilarPhotoSearchResponse(
    val referencePhoto: PhotoItem,
    val referenceOpaqueId: String,
    val referenceWasEncodedOnDemand: Boolean,
    val hits: List<SimilarPhotoHit>,
    val totalAccessiblePhotos: Int,
    val indexedAccessiblePhotos: Int,
    val unindexedAccessiblePhotos: Int,
    val searchLatencyMs: Long,
    val noMatchReason: SearchNoMatchReason = if (hits.isEmpty()) SearchNoMatchReason.NO_MATCHING_PHOTOS else SearchNoMatchReason.NONE
)

enum class OrganizeJobState {
    IDLE,
    RUNNING,
    PAUSED,
    COMPLETED,
    CANCELLED,
    ERROR
}

data class OrganizeJobProgress(
    val jobState: OrganizeJobState = OrganizeJobState.IDLE,
    val stage: String = "",
    val processed: Int = 0,
    val total: Int = 0,
    val lastError: String? = null
)

// =====================================================================
// PAOS AI Gallery 0.4 — Multi-Photo Comprehensive Understanding & Cross-APP
// =====================================================================

enum class MultiPhotoExecutionStrategy {
    SINGLE_PHOTO,
    NATIVE_MULTI_IMAGE,
    BATCH_AND_SYNTHESIZE
}

enum class MultiPhotoItemStatus {
    PENDING,
    UPLOADING,
    COMPLETED,
    FAILED,
    STALE
}

data class MultiPhotoSourceRef(
    val pageOrder: Int,
    val stableRef: String,
    val opaquePhotoId: String,
    val sourceId: String,
    val version: Int,
    val versionFingerprint: String
)

data class MultiPhotoItemState(
    val pageOrder: Int,
    val photo: PhotoItem,
    val opaquePhotoId: String,
    val status: MultiPhotoItemStatus = MultiPhotoItemStatus.PENDING,
    val perPhotoSourceId: String? = null,
    val perPhotoVersion: Int = 0,
    val errorMessage: String? = null,
    val summarySnippet: String? = null
)

data class MultiPhotoTelemetry(
    val totalLatencyMs: Long,
    val uploadedBytes: Long,
    val modelCallCount: Int,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val reusedCompletedPhotos: Int = 0,
    val strategy: MultiPhotoExecutionStrategy = MultiPhotoExecutionStrategy.NATIVE_MULTI_IMAGE
)

data class MultiPhotoDuplicateWarning(
    val duplicatePageGroups: List<List<Int>>
) {
    val hasDuplicates: Boolean get() = duplicatePageGroups.isNotEmpty()
}

data class MultiPhotoMergedResult(
    val sessionId: String,
    val sourceId: String,
    val version: Int,
    val strategy: MultiPhotoExecutionStrategy,
    val description: String,
    val scene: String,
    val objects: List<String>,
    val ocrText: String,
    val tags: List<String>,
    val fields: List<StructuredFieldEntry>,
    val uncertainty: String,
    val conflicts: List<String>,
    val needsConfirmation: Boolean,
    val sources: List<MultiPhotoSourceRef>,
    val telemetry: MultiPhotoTelemetry,
    val modelName: String,
    val completedAtEpochMs: Long
)

enum class MultiPhotoConfirmMode {
    FULL_RUN,
    RETRY_FAILED_ONLY,
    REANALYZE_SINGLE
}

data class MultiPhotoSessionState(
    val sessionId: String,
    val boundTaskId: String? = null,
    val allowCrossAppWritesRequested: Boolean = false,
    val items: List<MultiPhotoItemState> = emptyList(),
    val goal: GalleryVisionGoal = GalleryVisionGoal.EXTRACT,
    val userQuestion: String = "",
    val duplicateWarning: MultiPhotoDuplicateWarning? = null,
    val isRunning: Boolean = false,
    val stageLabel: String = "",
    val pendingUploadConfirmation: Boolean = false,
    val pendingConfirmMode: MultiPhotoConfirmMode = MultiPhotoConfirmMode.FULL_RUN,
    val pendingReanalyzeRef: String? = null,
    val pendingUploadCount: Int = 0,
    val estimatedUploadBytes: Long = 0L,
    val result: MultiPhotoMergedResult? = null,
    val errorMessage: String? = null,
    val handoffCommitted: Boolean = false
) {
    val completedCount: Int get() = items.count { it.status == MultiPhotoItemStatus.COMPLETED }
    val failedCount: Int get() = items.count { it.status == MultiPhotoItemStatus.FAILED }
    val canRetryFailedOnly: Boolean get() = !isRunning && failedCount > 0 && completedCount > 0
}

// =====================================================================
// PAOS AI Gallery 0.5 — Custom Persistent Virtual Albums & Change Audit
// =====================================================================

enum class VirtualAlbumTheme(
    val id: String,
    val enLabel: String,
    val zhLabel: String
) {
    CUSTOM("custom", "Custom", "自定义"),
    TRAVEL("travel", "Travel", "旅行"),
    WORK("work", "Work", "工作"),
    WALLPAPER("wallpaper", "Wallpaper", "壁纸"),
    FAVORITES("favorites", "Favorites", "精选"),
    DOCUMENTS("documents", "Documents", "文档");

    companion object {
        fun fromId(raw: String?): VirtualAlbumTheme =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: CUSTOM
    }
}

data class VirtualAlbum(
    val albumId: String,
    val name: String,
    val description: String,
    val theme: VirtualAlbumTheme,
    val coverPhoto: PhotoItem? = null,
    val coverOpaquePhotoId: String? = null,
    val photoCount: Int = 0,
    val missingPhotoCount: Int = 0,
    val revision: Int = 1,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val photos: List<PhotoItem> = emptyList()
)

data class AlbumChangeLogRecord(
    val changeId: String,
    val albumId: String,
    val albumNameSnapshot: String,
    val actionType: String,
    val summary: String,
    val undoAvailable: Boolean,
    val undone: Boolean,
    val createdAtEpochMs: Long
)
