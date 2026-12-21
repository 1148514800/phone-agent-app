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
