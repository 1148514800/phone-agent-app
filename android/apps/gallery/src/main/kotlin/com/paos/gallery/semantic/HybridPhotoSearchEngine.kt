package com.paos.gallery.semantic

import com.paos.gallery.model.AnalysisRecordStatus
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoSearchHit
import com.paos.gallery.model.PhotoSearchResponse
import com.paos.gallery.model.SearchExecutionMode
import com.paos.gallery.model.SearchNoMatchReason
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max

/**
 * Generates per-install opaque photo tokens (`ph_<20hex>`) so AAP search results NEVER expose
 * raw `content://` URIs, filenames, or MediaStore numeric IDs to Phone Agent or cloud models.
 */
class OpaquePhotoTokenMapper(
    private val installSalt: String
) {
    fun toOpaqueId(stableRef: String): String =
        encode(stableRef, MessageDigest.getInstance("SHA-256"))

    private fun encode(stableRef: String, sha256: MessageDigest): String {
        val digest = sha256.digest("$installSalt|$stableRef".toByteArray())
        // Keep the v1 token format without allocating a Formatter per byte.
        return buildString(23) {
            append("ph_")
            for (i in 0 until 10) {
                val byte = digest[i].toInt() and 0xff
                append(HEX[byte ushr 4])
                append(HEX[byte and 0xf])
            }
        }
    }

    fun resolveStableRef(opaqueId: String, accessiblePhotos: List<PhotoItem>): PhotoItem? {
        if (accessiblePhotos.isEmpty()) return null
        val sha256 = MessageDigest.getInstance("SHA-256")
        return accessiblePhotos.firstOrNull { encode(it.stableRef, sha256) == opaqueId }
    }

    /**
     * Scan only the current access snapshot, once. Index the requested IDs (up to 200 for an
     * album), never the whole library. Preserve first match, input order and repeated IDs.
     */
    fun resolveStableRefs(opaqueIds: List<String>, accessiblePhotos: List<PhotoItem>): List<PhotoItem> {
        if (opaqueIds.isEmpty() || accessiblePhotos.isEmpty()) return emptyList()
        if (opaqueIds.size == 1) return listOfNotNull(resolveStableRef(opaqueIds.first(), accessiblePhotos))

        val matches = HashMap<String, PhotoItem?>()
        for (id in opaqueIds) matches[id] = null
        var remaining = matches.size
        // digest() resets the instance. Keep it local so concurrent requests share no state.
        val sha256 = MessageDigest.getInstance("SHA-256")
        for (photo in accessiblePhotos) {
            val id = encode(photo.stableRef, sha256)
            if (matches.containsKey(id) && matches[id] == null) {
                matches[id] = photo
                if (--remaining == 0) break
            }
        }
        return opaqueIds.mapNotNull { matches[it] }
    }

    private companion object {
        const val HEX = "0123456789abcdef"
    }
}

/**
 * Pure-JVM & Android local hybrid search engine combining:
 * 1. Local vision-text cosine similarity (strictly on-device, ZERO cloud upload).
 * 2. Local AI analysis text/OCR/tag/object/scene exact & token matches.
 * 3. Local-timezone relative & explicit date range filtering.
 * 4. Local photo metadata hints (nighttime capture hour, wallpaper resolution/aspect, OCR presence).
 *
 * Honesty invariant:
 * - Strictly searches ONLY indexed and/or analyzed accessible photos.
 * - Always reports exact `totalAccessiblePhotos`, `indexedAccessiblePhotos`, and `unindexedAccessiblePhotos`.
 */
class HybridPhotoSearchEngine(
    private val tokenMapper: OpaquePhotoTokenMapper,
    private val zoneIdProvider: () -> ZoneId = ZoneId::systemDefault,
    private val todayProvider: () -> LocalDate = LocalDate::now
) {
    fun search(
        rawQuery: String,
        accessiblePhotos: List<PhotoItem>,
        embeddingsByRef: Map<String, PhotoEmbeddingRecord>,
        analysesByRef: Map<String, PhotoAnalysisRecord>,
        queryVector: FloatArray? = null,
        explicitStartDate: String? = null,
        explicitEndDate: String? = null,
        categoryFilterRefs: Set<String>? = null,
        limit: Int = 50,
        minSemanticThreshold: Float = DEFAULT_MIN_SEMANTIC_SCORE
    ): PhotoSearchResponse {
        val startNs = System.nanoTime()
        val zone = zoneIdProvider()
        val parsed = NaturalLanguageQueryParser.parse(
            rawQuery = rawQuery,
            today = todayProvider(),
            zoneId = zone,
            explicitStartDate = explicitStartDate,
            explicitEndDate = explicitEndDate
        )

        val validIndexedRefs = hashSetOf<String>()
        val validAnalyzedRefs = hashSetOf<String>()
        for (photo in accessiblePhotos) {
            val emb = embeddingsByRef[photo.stableRef]
            if (emb != null && emb.versionFingerprint == photo.versionFingerprint && emb.vector.isNotEmpty()) {
                validIndexedRefs.add(photo.stableRef)
            }
            val ana = analysesByRef[photo.stableRef]
            if (ana != null && ana.status == AnalysisRecordStatus.ANALYZED && ana.versionFingerprint == photo.versionFingerprint) {
                validAnalyzedRefs.add(photo.stableRef)
            }
        }

        val useSemantic = !parsed.isPureDateQuery && queryVector != null && queryVector.isNotEmpty() && validIndexedRefs.isNotEmpty()
        val mode = if (useSemantic) SearchExecutionMode.HYBRID_SEMANTIC else SearchExecutionMode.ANALYSIS_TEXT_ONLY

        if (parsed.invalidDateRange) {
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            return PhotoSearchResponse(
                parsedQuery = parsed,
                hits = emptyList(),
                mode = mode,
                totalAccessiblePhotos = accessiblePhotos.size,
                indexedAccessiblePhotos = validIndexedRefs.size,
                analyzedAccessiblePhotos = validAnalyzedRefs.size,
                unindexedAccessiblePhotos = (accessiblePhotos.size - validIndexedRefs.size).coerceAtLeast(0),
                searchLatencyMs = elapsedMs,
                noMatchReason = SearchNoMatchReason.INVALID_DATE_RANGE
            )
        }

        val hits = ArrayList<PhotoSearchHit>()
        for (photo in accessiblePhotos) {
            if (categoryFilterRefs != null && photo.stableRef !in categoryFilterRefs) continue

            val isIndexed = photo.stableRef in validIndexedRefs
            val isAnalyzed = photo.stableRef in validAnalyzedRefs

            // Strict local-timezone time filter
            val range = parsed.timeRange
            if (range != null) {
                if (photo.dateTakenEpochMs < range.startEpochMs || photo.dateTakenEpochMs >= range.endEpochMs) {
                    continue
                }
            }

            // 0.2 Audit Fix #8: Pure-date queries (e.g. "去年", "2025年12月", "2025-12-15") match directly by timestamp!
            if (parsed.isPureDateQuery) {
                hits.add(
                    PhotoSearchHit(
                        photo = photo,
                        opaquePhotoId = tokenMapper.toOpaqueId(photo.stableRef),
                        relevanceScore = 1f,
                        semanticScore = 0f,
                        textMatchScore = 0f,
                        metadataBonus = 0f,
                        matchedTags = emptyList(),
                        hasOcrMatch = false,
                        isSemanticallyIndexed = isIndexed,
                        isCloudAnalyzed = isAnalyzed
                    )
                )
                continue
            }

            // Never claim unindexed AND unanalyzed photos match semantic/text search!
            if (!isIndexed && !isAnalyzed) continue

            // 1. Vector cosine similarity (if locally indexed & query encoded)
            var semanticScore = 0f
            if (useSemantic && isIndexed) {
                val emb = embeddingsByRef.getValue(photo.stableRef)
                if (emb.vector.size == queryVector!!.size) {
                    semanticScore = VectorMath.dotProduct(queryVector, emb.vector)
                }
            }

            // 2. Local OCR / Tags / Scene / Objects / Description match
            var textMatchScore = 0f
            val matchedTags = mutableListOf<String>()
            var hasOcrMatch = false
            if (isAnalyzed) {
                val rec = analysesByRef.getValue(photo.stableRef)
                val semanticTokens = buildSearchTokens(parsed.semanticText, parsed.keywords)
                val ocrLower = rec.ocrText.lowercase()
                val descLower = rec.description.lowercase()
                val sceneLower = rec.scene.lowercase()
                val objLower = rec.objects.map { it.lowercase() }

                var tokenHits = 0
                for (tok in semanticTokens) {
                    var matchedHere = false
                    for (tag in rec.tags) {
                        if (tag.lowercase().contains(tok) || tok.contains(tag.lowercase())) {
                            if (tag !in matchedTags) matchedTags.add(tag)
                            matchedHere = true
                        }
                    }
                    if (ocrLower.contains(tok)) {
                        hasOcrMatch = true
                        matchedHere = true
                    }
                    if (sceneLower.contains(tok) || descLower.contains(tok) || objLower.any { it.contains(tok) }) {
                        matchedHere = true
                    }
                    if (matchedHere) tokenHits++
                }
                if (semanticTokens.isNotEmpty() && tokenHits > 0) {
                    val ratio = tokenHits.toFloat() / semanticTokens.size.toFloat()
                    textMatchScore = (0.35f * ratio) +
                        (if (matchedTags.isNotEmpty()) 0.12f else 0f) +
                        (if (hasOcrMatch) 0.15f else 0f)
                }
            }

            // 3. Metadata hints (night capture hour, wallpaper resolution/aspect, document OCR presence)
            var metadataBonus = 0f
            if (parsed.preferNight && photo.dateTakenEpochMs > 0L) {
                val hour = Instant.ofEpochMilli(photo.dateTakenEpochMs).atZone(zone).hour
                if (hour >= 19 || hour <= 5) {
                    metadataBonus += 0.08f
                }
            }
            if (parsed.preferWallpaper) {
                val longest = max(photo.width, photo.height)
                val ratio = photo.aspectRatio
                if (longest >= 1080 && (ratio >= 1.3f || ratio <= 0.75f)) {
                    metadataBonus += 0.08f
                }
            }
            if (parsed.preferDocument && isAnalyzed) {
                val rec = analysesByRef.getValue(photo.stableRef)
                if (rec.ocrText.length >= 12) {
                    metadataBonus += 0.10f
                }
            }

            // Decide match eligibility
            val passesThreshold = when {
                useSemantic -> (isIndexed && semanticScore >= minSemanticThreshold) || textMatchScore > 0f
                else -> textMatchScore > 0f
            }
            if (!passesThreshold) continue

            val combined = if (useSemantic) {
                semanticScore + textMatchScore * 0.55f + metadataBonus
            } else {
                textMatchScore + metadataBonus
            }

            hits.add(
                PhotoSearchHit(
                    photo = photo,
                    opaquePhotoId = tokenMapper.toOpaqueId(photo.stableRef),
                    relevanceScore = combined,
                    semanticScore = semanticScore,
                    textMatchScore = textMatchScore,
                    metadataBonus = metadataBonus,
                    matchedTags = matchedTags.take(5),
                    hasOcrMatch = hasOcrMatch,
                    isSemanticallyIndexed = isIndexed,
                    isCloudAnalyzed = isAnalyzed
                )
            )
        }

        hits.sortWith(
            compareByDescending<PhotoSearchHit> { it.relevanceScore }
                .thenByDescending { it.photo.dateTakenEpochMs }
                .thenBy { it.photo.stableRef }
        )

        val boundedHits = hits.take(limit.coerceIn(1, 200))
        val noMatchReason = when {
            boundedHits.isNotEmpty() -> SearchNoMatchReason.NONE
            accessiblePhotos.isEmpty() -> SearchNoMatchReason.EMPTY_GALLERY
            !parsed.isPureDateQuery && validIndexedRefs.isEmpty() && validAnalyzedRefs.isEmpty() -> SearchNoMatchReason.NOT_INDEXED
            else -> SearchNoMatchReason.NO_MATCHING_PHOTOS
        }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        return PhotoSearchResponse(
            parsedQuery = parsed,
            hits = boundedHits,
            mode = mode,
            totalAccessiblePhotos = accessiblePhotos.size,
            indexedAccessiblePhotos = validIndexedRefs.size,
            analyzedAccessiblePhotos = validAnalyzedRefs.size,
            unindexedAccessiblePhotos = (accessiblePhotos.size - validIndexedRefs.size).coerceAtLeast(0),
            searchLatencyMs = elapsedMs,
            noMatchReason = noMatchReason
        )
    }

    private fun buildSearchTokens(semanticText: String, keywords: List<String>): List<String> {
        val out = linkedSetOf<String>()
        keywords.forEach { if (it.isNotBlank()) out.add(it.lowercase()) }
        val clean = semanticText.trim().lowercase()
        if (clean.length >= 2) out.add(clean)
        // Extract 2-char CJK bigrams for natural Chinese phrases like "会议白板" or "城市街景"
        val cjkRuns = Regex("[\\u4e00-\\u9fff]{2,}").findAll(clean).map { it.value }.toList()
        for (run in cjkRuns) {
            out.add(run)
            if (run.length >= 4) {
                // Add 2-char segments for compound nouns (e.g., "雪山", "白板", "文档", "街景")
                var i = 0
                while (i + 2 <= run.length) {
                    out.add(run.substring(i, i + 2))
                    i += 2
                }
            }
        }
        return out.toList()
    }

    companion object {
        // SigLIP 2 cosine similarities for positive image-text matches typically sit around 0.06–0.28,
        // while negative pairs sit near -0.05..+0.04; keep threshold gentle so real SigLIP2 hits surface cleanly!
        const val DEFAULT_MIN_SEMANTIC_SCORE = 0.05f
    }
}
