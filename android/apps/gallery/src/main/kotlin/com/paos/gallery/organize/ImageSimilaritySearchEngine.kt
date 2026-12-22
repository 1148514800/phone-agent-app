package com.paos.gallery.organize

import com.paos.gallery.model.ParsedTimeRange
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoVisualFeatureRecord
import com.paos.gallery.model.SearchNoMatchReason
import com.paos.gallery.model.SimilarPhotoHit
import com.paos.gallery.model.SimilarPhotoSearchResponse
import com.paos.gallery.model.SmartPhotoCategory
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.VectorMath

/**
 * Local image-to-image visual similarity search engine (strictly on-device, zero cloud upload).
 *
 * Guarantees:
 * - Reuses stored SigLIP 2 vector when reference photo is already indexed.
 * - Excludes the reference photo itself from search results.
 * - Supports optional local-timezone date range and smart category filters.
 * - Reports honest coverage (`indexed / total / unindexed`) and explicit `noMatchReason`.
 */
class ImageSimilaritySearchEngine(
    private val tokenMapper: OpaquePhotoTokenMapper
) {
    fun searchByVector(
        referencePhoto: PhotoItem,
        referenceVector: FloatArray,
        referenceWasEncodedOnDemand: Boolean,
        accessiblePhotos: List<PhotoItem>,
        embeddingsByRef: Map<String, PhotoEmbeddingRecord>,
        visualFeaturesByRef: Map<String, PhotoVisualFeatureRecord> = emptyMap(),
        categoriesByRef: Map<String, Set<SmartPhotoCategory>> = emptyMap(),
        timeRange: ParsedTimeRange? = null,
        categoryFilter: SmartPhotoCategory? = null,
        limit: Int = 30,
        minSimilarity: Float = DEFAULT_MIN_IMAGE_SIMILARITY
    ): SimilarPhotoSearchResponse {
        val t0 = System.nanoTime()
        val refFeatures = visualFeaturesByRef[referencePhoto.stableRef]
            ?.takeIf { it.versionFingerprint == referencePhoto.versionFingerprint }

        val validIndexed = linkedMapOf<String, PhotoEmbeddingRecord>()
        for (p in accessiblePhotos) {
            val emb = embeddingsByRef[p.stableRef]
            if (emb != null && emb.versionFingerprint == p.versionFingerprint && emb.vector.size == referenceVector.size) {
                validIndexed[p.stableRef] = emb
            }
        }

        val hits = ArrayList<SimilarPhotoHit>()
        for (photo in accessiblePhotos) {
            if (photo.stableRef == referencePhoto.stableRef) continue
            val emb = validIndexed[photo.stableRef] ?: continue

            if (timeRange != null) {
                if (photo.dateTakenEpochMs < timeRange.startEpochMs || photo.dateTakenEpochMs >= timeRange.endEpochMs) {
                    continue
                }
            }
            val photoCats = categoriesByRef[photo.stableRef].orEmpty()
            if (categoryFilter != null && categoryFilter !in photoCats) continue

            val sim = VectorMath.dotProduct(referenceVector, emb.vector)
            if (sim < minSimilarity) continue

            val candFeat = visualFeaturesByRef[photo.stableRef]
                ?.takeIf { it.versionFingerprint == photo.versionFingerprint }
            val hamming = if (refFeatures != null && candFeat != null) {
                PerceptualHashAndQuality.hammingDistance(refFeatures.dhash64, candFeat.dhash64)
            } else {
                null
            }

            hits.add(
                SimilarPhotoHit(
                    photo = photo,
                    opaquePhotoId = tokenMapper.toOpaqueId(photo.stableRef),
                    similarityScore = sim,
                    dhashHamming = hamming,
                    matchedCategories = photoCats.map { it.id }
                )
            )
        }

        hits.sortWith(
            compareByDescending<SimilarPhotoHit> { it.similarityScore }
                .thenBy { it.dhashHamming ?: Int.MAX_VALUE }
                .thenByDescending { it.photo.dateTakenEpochMs }
                .thenBy { it.photo.stableRef }
        )

        val bounded = hits.take(limit.coerceIn(1, 200))
        val indexedOtherCount = validIndexed.keys.count { it != referencePhoto.stableRef }
        val noMatch = when {
            bounded.isNotEmpty() -> SearchNoMatchReason.NONE
            accessiblePhotos.size <= 1 -> SearchNoMatchReason.EMPTY_GALLERY
            indexedOtherCount == 0 -> SearchNoMatchReason.NOT_INDEXED
            else -> SearchNoMatchReason.NO_MATCHING_PHOTOS
        }

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return SimilarPhotoSearchResponse(
            referencePhoto = referencePhoto,
            referenceOpaqueId = tokenMapper.toOpaqueId(referencePhoto.stableRef),
            referenceWasEncodedOnDemand = referenceWasEncodedOnDemand,
            hits = bounded,
            totalAccessiblePhotos = accessiblePhotos.size,
            indexedAccessiblePhotos = validIndexed.size,
            unindexedAccessiblePhotos = (accessiblePhotos.size - validIndexed.size).coerceAtLeast(0),
            searchLatencyMs = elapsedMs,
            noMatchReason = noMatch
        )
    }

    companion object {
        const val DEFAULT_MIN_IMAGE_SIMILARITY = 0.65f
    }
}
