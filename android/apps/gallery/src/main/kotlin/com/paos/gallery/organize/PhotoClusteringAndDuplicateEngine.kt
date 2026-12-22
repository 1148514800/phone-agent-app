package com.paos.gallery.organize

import com.paos.gallery.model.PhotoClusterGroup
import com.paos.gallery.model.PhotoClusterMember
import com.paos.gallery.model.PhotoClusterTier
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoVisualFeatureRecord
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.VectorMath
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Scalable local photo clustering, strict 3-tier duplicate detector & best-photo recommender.
 *
 * Scalability guarantee (10,000+ photos without O(N^2) all-pairs):
 * 1. Exact Size Buckets -> lazy actual file SHA-256 verification for [PhotoClusterTier.EXACT_DUPLICATE] ONLY!
 * 2. 4×16-bit dHash LSH Band Buckets -> fast candidate pairs for [PhotoClusterTier.NEAR_DUPLICATE]
 *    (catches compressed, scaled, re-encoded copies even taken at different times!).
 * 3. Temporal Sliding Window (sorted by `dateTakenEpochMs`, ±10 min / ±24 neighbors) -> fast
 *    candidate pairs for [PhotoClusterTier.BURST_SAME_SCENE] & near-duplicates.
 * 4. Multi-table 14-bit Random Hyperplane SimHash Buckets on 768-D SigLIP 2 vectors -> fast
 *    sub-linear candidate discovery for [PhotoClusterTier.SEMANTIC_SIMILAR] across the whole gallery!
 *
 * Strict Safety & Honesty Invariants:
 * - NEVER declares [PhotoClusterTier.EXACT_DUPLICATE] from SigLIP 2 vector similarity alone;
 *   requires verified identical actual file content SHA-256 hash!
 * - NEVER auto-deletes or modifies original photos — returns read-only organization suggestions.
 */
class PhotoClusteringAndDuplicateEngine(
    private val tokenMapper: OpaquePhotoTokenMapper
) {
    private val hyperplanes: Array<Array<FloatArray>> by lazy {
        // Deterministic seed for reproducible SimHash projection tables (4 tables × 14 hyperplanes × 768 dims)
        val rng = Random(20260301L)
        Array(SIMHASH_TABLES) {
            Array(SIMHASH_BITS) {
                FloatArray(DEFAULT_DIM) { if (rng.nextBoolean()) 1f else -1f }
            }
        }
    }

    /**
     * Runs scalable multi-tier clustering over [accessiblePhotos] using cached [embeddingsByRef]
     * and [visualFeaturesByRef]. Calls [contentSha256Provider] LAZILY ONLY for same-size candidates!
     */
    suspend fun buildClusters(
        accessiblePhotos: List<PhotoItem>,
        embeddingsByRef: Map<String, PhotoEmbeddingRecord>,
        visualFeaturesByRef: Map<String, PhotoVisualFeatureRecord>,
        modelId: String,
        modelVersion: String,
        contentSha256Provider: suspend (PhotoItem) -> String?,
        shouldAbort: () -> Boolean = { false },
        nowMs: Long = System.currentTimeMillis()
    ): List<PhotoClusterGroup> {
        if (accessiblePhotos.size < 2) return emptyList()
        val n = accessiblePhotos.size
        val indexByRef = HashMap<String, Int>(n * 2)
        for (i in 0 until n) indexByRef[accessiblePhotos[i].stableRef] = i

        val embArr = arrayOfNulls<PhotoEmbeddingRecord>(n)
        val featArr = arrayOfNulls<PhotoVisualFeatureRecord>(n)
        for (i in 0 until n) {
            val p = accessiblePhotos[i]
            val emb = embeddingsByRef[p.stableRef]
            if (emb != null && emb.versionFingerprint == p.versionFingerprint && emb.vector.isNotEmpty()) {
                embArr[i] = emb
            }
            val feat = visualFeaturesByRef[p.stableRef]
            if (feat != null && feat.versionFingerprint == p.versionFingerprint) {
                featArr[i] = feat
            }
        }

        val groups = mutableListOf<PhotoClusterGroup>()
        val assigned = BooleanArray(n)

        // =====================================================================
        // TIER 1: EXACT_DUPLICATE — strictly verified by actual file SHA-256!
        // 0.3 Audit Fix #2: Keep the SINGLE best representative of each EXACT_DUPLICATE group
        // eligible for Tier 2 NEAR_DUPLICATE linking so compressed/resized copies of exact-dup sets
        // are NEVER missed, while non-representative copies are excluded to prevent double counting!
        // =====================================================================
        val sizeBuckets = HashMap<Long, MutableList<Int>>()
        for (i in 0 until n) {
            val sz = accessiblePhotos[i].sizeBytes
            if (sz > 0L) {
                sizeBuckets.getOrPut(sz) { mutableListOf() }.add(i)
            }
        }
        val shaByIndex = HashMap<Int, String>()
        val exactDuplicateRepIndices = hashSetOf<Int>()
        for ((_, bucket) in sizeBuckets) {
            if (bucket.size < 2) continue
            if (shouldAbort()) return emptyList()
            val byHash = linkedMapOf<String, MutableList<Int>>()
            for (idx in bucket) {
                val cachedSha = featArr[idx]?.contentSha256?.takeIf { it.length == 64 }
                val sha = cachedSha ?: contentSha256Provider(accessiblePhotos[idx])?.takeIf { it.length == 64 }
                if (sha != null) {
                    shaByIndex[idx] = sha
                    byHash.getOrPut(sha) { mutableListOf() }.add(idx)
                }
            }
            for ((sha, idxs) in byHash) {
                if (idxs.size < 2) continue
                val group = assembleGroup(
                    tier = PhotoClusterTier.EXACT_DUPLICATE,
                    reasonCode = REASON_EXACT_SHA256_MATCH,
                    memberIndices = idxs,
                    photos = accessiblePhotos,
                    embArr = embArr,
                    featArr = featArr,
                    modelId = modelId,
                    modelVersion = modelVersion,
                    nowMs = nowMs,
                    groupSalt = "exact:$sha"
                )
                groups.add(group)
                val repIdx = indexByRef[group.recommendedBestRef] ?: idxs.first()
                for (memberIdx in idxs) {
                    if (memberIdx != repIdx) {
                        assigned[memberIdx] = true
                    }
                }
                exactDuplicateRepIndices.add(repIdx)
            }
        }

        if (shouldAbort()) return emptyList()

        // =====================================================================
        // Candidate Pair Generation (O(N log N) — NO full O(N^2)!)
        // 0.3 Audit Fix #7: For high-density buckets exceeding MAX_BUCKET_FANOUT, compare new
        // arrivals against deterministic bucket representatives so dense buckets don't silently drop matches!
        // =====================================================================
        val candidatePairs = HashSet<Long>(min(n * 16, 250_000))
        fun addPair(i: Int, j: Int) {
            if (i == j || assigned[i] || assigned[j]) return
            val lo = min(i, j)
            val hi = max(i, j)
            candidatePairs.add((lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL))
        }

        // (A) 4×16-bit dHash LSH bands (exact match in any 16-bit band catches Hamming <= ~12 reliably)
        val dhashBandMaps = Array(4) { HashMap<Int, MutableList<Int>>() }
        for (i in 0 until n) {
            if (assigned[i]) continue
            val h = featArr[i]?.dhash64 ?: continue
            for (b in 0 until 4) {
                val bandKey = ((h ushr (b * 16)) and 0xFFFFL).toInt()
                val list = dhashBandMaps[b].getOrPut(bandKey) { mutableListOf() }
                if (list.size < MAX_BUCKET_FANOUT) {
                    for (other in list) addPair(i, other)
                    list.add(i)
                } else {
                    // Dense bucket: compare against first & stride representatives instead of silently dropping!
                    val step = (list.size / DENSE_BUCKET_SAMPLE_CAP).coerceAtLeast(1)
                    var k = 0
                    while (k < list.size) {
                        addPair(i, list[k])
                        k += step
                    }
                }
            }
        }

        // (B) Temporal sliding window (sorted by dateTakenEpochMs, ±10 minutes & ±24 neighbors)
        val timeSorted = (0 until n)
            .filter { !assigned[it] && accessiblePhotos[it].dateTakenEpochMs > 0L }
            .sortedBy { accessiblePhotos[it].dateTakenEpochMs }
        for (pos in timeSorted.indices) {
            val i = timeSorted[pos]
            val tI = accessiblePhotos[i].dateTakenEpochMs
            var k = pos + 1
            while (k < timeSorted.size && k <= pos + TEMPORAL_NEIGHBOR_CAP) {
                val j = timeSorted[k]
                if (accessiblePhotos[j].dateTakenEpochMs - tI > BURST_WINDOW_MS) break
                addPair(i, j)
                k++
            }
        }

        // (C) Multi-table SimHash LSH on 768-D SigLIP 2 embeddings
        val simHashMaps = Array(SIMHASH_TABLES) { HashMap<Int, MutableList<Int>>() }
        for (i in 0 until n) {
            if (assigned[i]) continue
            val vec = embArr[i]?.vector ?: continue
            if (vec.size != DEFAULT_DIM) continue
            for (t in 0 until SIMHASH_TABLES) {
                val code = computeSimHash(vec, hyperplanes[t])
                val list = simHashMaps[t].getOrPut(code) { mutableListOf() }
                if (list.size < MAX_BUCKET_FANOUT) {
                    for (other in list) addPair(i, other)
                    list.add(i)
                } else {
                    val step = (list.size / DENSE_BUCKET_SAMPLE_CAP).coerceAtLeast(1)
                    var k = 0
                    while (k < list.size) {
                        addPair(i, list[k])
                        k += step
                    }
                }
            }
        }

        if (shouldAbort()) return emptyList()

        // =====================================================================
        // Evaluate candidate pairs into Tier 2 (NEAR_DUPLICATE), Tier 3 (BURST_SAME_SCENE),
        // and Tier 4 (SEMANTIC_SIMILAR) using Union-Find per priority tier!
        // =====================================================================
        val nearDupUf = IntUnionFind(n)
        val burstUf = IntUnionFind(n)
        val semanticUf = IntUnionFind(n)

        var hasNearDupEdge = false
        var hasBurstEdge = false
        var hasSemanticEdge = false

        for (pairKey in candidatePairs) {
            if (shouldAbort()) return emptyList()
            val i = (pairKey ushr 32).toInt()
            val j = (pairKey and 0xFFFFFFFFL).toInt()
            val pI = accessiblePhotos[i]
            val pJ = accessiblePhotos[j]

            val embI = embArr[i]?.vector
            val embJ = embArr[j]?.vector
            val cos = if (embI != null && embJ != null && embI.size == embJ.size) {
                VectorMath.dotProduct(embI, embJ)
            } else {
                -1f
            }

            val fI = featArr[i]
            val fJ = featArr[j]
            val dHam = if (fI != null && fJ != null) {
                PerceptualHashAndQuality.hammingDistance(fI.dhash64, fJ.dhash64)
            } else {
                64
            }
            val aHam = if (fI != null && fJ != null) {
                PerceptualHashAndQuality.hammingDistance(fI.ahash64, fJ.ahash64)
            } else {
                64
            }

            val aspectDiff = abs(pI.aspectRatio - pJ.aspectRatio)
            val timeDiffMs = if (pI.dateTakenEpochMs > 0L && pJ.dateTakenEpochMs > 0L) {
                abs(pI.dateTakenEpochMs - pJ.dateTakenEpochMs)
            } else {
                Long.MAX_VALUE
            }

            // Tier 2: NEAR_DUPLICATE (compressed/scaled/re-encoded near-identical visual content)
            val isNearDup = isNearDuplicatePair(pI, pJ, embI, embJ, fI, fJ)
            if (isNearDup) {
                nearDupUf.union(i, j)
                hasNearDupEdge = true
                continue
            }

            // Tier 3: BURST_SAME_SCENE (consecutive shots / same scene taken close in time)
            val isBurst = (
                (timeDiffMs <= BURST_WINDOW_MS && ((cos >= 0.82f && dHam <= 22) || dHam <= 14)) ||
                    (cos >= 0.88f && dHam <= 16)
                )
            if (isBurst) {
                burstUf.union(i, j)
                hasBurstEdge = true
                continue
            }

            // Tier 4: SEMANTIC_SIMILAR (same theme/subject across different framing/times — NOT duplicates!)
            if (cos >= 0.86f) {
                semanticUf.union(i, j)
                hasSemanticEdge = true
            }
        }

        // Materialize Tier 2 -> Tier 3 -> Tier 4 in strict priority order so a photo belongs to its strongest tier
        if (hasNearDupEdge) {
            extractTierGroups(
                uf = nearDupUf,
                tier = PhotoClusterTier.NEAR_DUPLICATE,
                reasonCode = REASON_NEAR_DUPLICATE_VISUAL,
                assigned = assigned,
                photos = accessiblePhotos,
                embArr = embArr,
                featArr = featArr,
                modelId = modelId,
                modelVersion = modelVersion,
                nowMs = nowMs,
                outGroups = groups,
                enforceIntraGroupRepresentativeCheck = true,
                exactRepIndices = exactDuplicateRepIndices
            )
        }
        // Mark exact-duplicate reps assigned AFTER Tier 2 so they don't also form bogus burst/semantic duplicates
        exactDuplicateRepIndices.forEach { assigned[it] = true }
        if (hasBurstEdge) {
            extractTierGroups(
                uf = burstUf,
                tier = PhotoClusterTier.BURST_SAME_SCENE,
                reasonCode = REASON_BURST_OR_SAME_SCENE,
                assigned = assigned,
                photos = accessiblePhotos,
                embArr = embArr,
                featArr = featArr,
                modelId = modelId,
                modelVersion = modelVersion,
                nowMs = nowMs,
                outGroups = groups
            )
        }
        if (hasSemanticEdge) {
            extractTierGroups(
                uf = semanticUf,
                tier = PhotoClusterTier.SEMANTIC_SIMILAR,
                reasonCode = REASON_SEMANTIC_SIMILARITY_ONLY,
                assigned = assigned,
                photos = accessiblePhotos,
                embArr = embArr,
                featArr = featArr,
                modelId = modelId,
                modelVersion = modelVersion,
                nowMs = nowMs,
                outGroups = groups
            )
        }

        groups.sortWith(
            compareBy<PhotoClusterGroup> { it.tier.ordinal }
                .thenByDescending { it.reclaimableBytes }
                .thenByDescending { it.members.size }
                .thenBy { it.groupId }
        )
        return groups
    }

    private fun isNearDuplicatePair(
        pI: PhotoItem,
        pJ: PhotoItem,
        embI: FloatArray?,
        embJ: FloatArray?,
        fI: PhotoVisualFeatureRecord?,
        fJ: PhotoVisualFeatureRecord?
    ): Boolean {
        val aspectDiff = abs(pI.aspectRatio - pJ.aspectRatio)
        if (aspectDiff > 0.14f) return false
        val dHam = if (fI != null && fJ != null) PerceptualHashAndQuality.hammingDistance(fI.dhash64, fJ.dhash64) else 64
        val aHam = if (fI != null && fJ != null) PerceptualHashAndQuality.hammingDistance(fI.ahash64, fJ.ahash64) else 64
        val cos = if (embI != null && embJ != null && embI.size == embJ.size) VectorMath.dotProduct(embI, embJ) else -1f
        return (dHam <= 8 && aHam <= 10 && (cos < 0f || cos >= 0.88f)) ||
            (dHam <= 12 && aHam <= 10 && cos >= 0.92f)
    }

    private fun extractTierGroups(
        uf: IntUnionFind,
        tier: PhotoClusterTier,
        reasonCode: String,
        assigned: BooleanArray,
        photos: List<PhotoItem>,
        embArr: Array<PhotoEmbeddingRecord?>,
        featArr: Array<PhotoVisualFeatureRecord?>,
        modelId: String,
        modelVersion: String,
        nowMs: Long,
        outGroups: MutableList<PhotoClusterGroup>,
        enforceIntraGroupRepresentativeCheck: Boolean = false,
        exactRepIndices: Set<Int> = emptySet()
    ) {
        val comps = HashMap<Int, MutableList<Int>>()
        for (i in photos.indices) {
            if (assigned[i]) continue
            val root = uf.find(i)
            comps.getOrPut(root) { mutableListOf() }.add(i)
        }
        for ((_, rawIdxs) in comps) {
            if (rawIdxs.size < 2) continue

            // 0.3 Audit Fix #1: For NEAR_DUPLICATE, verify intra-group consistency directly against a representative
            // medoid so transitive A~B, B~C chains NEVER merge unrelated A and C into one near-duplicate group!
            val clustersToEmit: List<List<Int>> = if (enforceIntraGroupRepresentativeCheck) {
                partitionByRepresentativeConsistency(rawIdxs, photos, embArr, featArr)
            } else if (rawIdxs.size > MAX_GROUP_SIZE) {
                // 0.3 Audit Fix #7: Split large bursts chronologically into manageable chunks instead of dropping tail photos!
                rawIdxs.sortedBy { photos[it].dateTakenEpochMs }
                    .chunked(MAX_GROUP_SIZE)
                    .filter { it.size >= 2 }
            } else {
                listOf(rawIdxs)
            }

            for (cluster in clustersToEmit) {
                if (cluster.size < 2) continue
                cluster.forEach { idx ->
                    if (idx !in exactRepIndices) assigned[idx] = true
                }
                val memberRefsKey = cluster.map { photos[it].stableRef }.sorted().joinToString("|")
                val group = assembleGroup(
                    tier = tier,
                    reasonCode = reasonCode,
                    memberIndices = cluster,
                    photos = photos,
                    embArr = embArr,
                    featArr = featArr,
                    modelId = modelId,
                    modelVersion = modelVersion,
                    nowMs = nowMs,
                    groupSalt = "${tier.name}:$memberRefsKey"
                )
                outGroups.add(group)
            }
        }
    }

    /**
     * Greedily partitions a Union-Find component into tight representative-consistent near-duplicate groups:
     * every member MUST directly satisfy [isNearDuplicatePair] with the group's representative!
     */
    private fun partitionByRepresentativeConsistency(
        indices: List<Int>,
        photos: List<PhotoItem>,
        embArr: Array<PhotoEmbeddingRecord?>,
        featArr: Array<PhotoVisualFeatureRecord?>
    ): List<List<Int>> {
        val remaining = indices.sortedWith(
            compareByDescending<Int> { featArr[it]?.qualityScore ?: fallbackResolutionScore(photos[it]) }
                .thenBy { photos[it].stableRef }
        ).toMutableList()
        val result = mutableListOf<List<Int>>()
        while (remaining.size >= 2) {
            val rep = remaining.removeAt(0)
            val members = mutableListOf(rep)
            val leftovers = mutableListOf<Int>()
            for (cand in remaining) {
                // Enforce full intra-group pairwise consistency (clique check, bounded by MAX_GROUP_SIZE)
                // so transitive chains A~B, B~C with A!~C NEVER merge A and C regardless of quality order!
                val ok = members.size < MAX_GROUP_SIZE && members.all { existing ->
                    isNearDuplicatePair(
                        photos[existing],
                        photos[cand],
                        embArr[existing]?.vector,
                        embArr[cand]?.vector,
                        featArr[existing],
                        featArr[cand]
                    )
                }
                if (ok) {
                    members.add(cand)
                } else {
                    leftovers.add(cand)
                }
            }
            if (members.size >= 2) {
                result.add(members)
            }
            remaining.clear()
            remaining.addAll(leftovers)
        }
        return result
    }

    private fun assembleGroup(
        tier: PhotoClusterTier,
        reasonCode: String,
        memberIndices: List<Int>,
        photos: List<PhotoItem>,
        embArr: Array<PhotoEmbeddingRecord?>,
        featArr: Array<PhotoVisualFeatureRecord?>,
        modelId: String,
        modelVersion: String,
        nowMs: Long,
        groupSalt: String
    ): PhotoClusterGroup {
        // Rank members by objective multi-factor local quality (fallback: resolution & earliest capture)
        val ranked = memberIndices.sortedWith(
            compareByDescending<Int> { featArr[it]?.qualityScore ?: fallbackResolutionScore(photos[it]) }
                .thenByDescending { photos[it].width.toLong() * photos[it].height.toLong() }
                .thenBy { photos[it].dateTakenEpochMs }
                .thenBy { photos[it].stableRef }
        )
        val bestIdx = ranked.first()
        val runnerUpIdx = ranked.getOrNull(1)
        val bestPhoto = photos[bestIdx]
        val bestEmb = embArr[bestIdx]?.vector
        val bestFeat = featArr[bestIdx]
        val runnerUpFeat = runnerUpIdx?.let { featArr[it] }

        val bestReason = if (bestFeat != null) {
            PerceptualHashAndQuality.explainBestSelection(bestFeat, runnerUpFeat)
        } else {
            PerceptualHashAndQuality.REASON_HIGHER_RESOLUTION
        }

        val groupId = "grp_${sha256Prefix(groupSalt)}"
        val members = ranked.map { idx ->
            val p = photos[idx]
            val e = embArr[idx]?.vector
            val f = featArr[idx]
            val sim = when {
                idx == bestIdx -> 1f
                bestEmb != null && e != null && bestEmb.size == e.size -> VectorMath.dotProduct(bestEmb, e)
                tier == PhotoClusterTier.EXACT_DUPLICATE -> 1f
                else -> 0f
            }
            val ham = when {
                idx == bestIdx -> 0
                bestFeat != null && f != null -> PerceptualHashAndQuality.hammingDistance(bestFeat.dhash64, f.dhash64)
                tier == PhotoClusterTier.EXACT_DUPLICATE -> 0
                else -> 64
            }
            val qScore = f?.qualityScore ?: fallbackResolutionScore(p)
            val qReason = if (idx == bestIdx) bestReason else (f?.qualityReasonCode ?: PerceptualHashAndQuality.REASON_BALANCED)
            PhotoClusterMember(
                groupId = groupId,
                stableRef = p.stableRef,
                photo = p,
                opaquePhotoId = tokenMapper.toOpaqueId(p.stableRef),
                similarityToBest = sim,
                dhashHammingToBest = ham,
                qualityScore = qScore,
                qualityReasonCode = qReason,
                isRecommendedBest = idx == bestIdx,
                isUserSelectedBest = false
            )
        }

        // Only EXACT_DUPLICATE and NEAR_DUPLICATE count toward potential reclaimable duplicate storage!
        val reclaimableBytes = if (tier == PhotoClusterTier.EXACT_DUPLICATE || tier == PhotoClusterTier.NEAR_DUPLICATE) {
            val totalSize = ranked.sumOf { photos[it].sizeBytes.coerceAtLeast(0L) }
            (totalSize - bestPhoto.sizeBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
        } else {
            0L
        }

        return PhotoClusterGroup(
            groupId = groupId,
            tier = tier,
            reasonCode = reasonCode,
            recommendedBestRef = bestPhoto.stableRef,
            userSelectedBestRef = null,
            reclaimableBytes = reclaimableBytes,
            modelId = modelId,
            modelVersion = modelVersion,
            updatedAtEpochMs = nowMs,
            members = members
        )
    }

    private fun computeSimHash(vec: FloatArray, planes: Array<FloatArray>): Int {
        var bits = 0
        for (b in planes.indices) {
            val plane = planes[b]
            var dot = 0f
            for (k in vec.indices) dot += vec[k] * plane[k]
            if (dot >= 0f) bits = bits or (1 shl b)
        }
        return bits
    }

    private fun fallbackResolutionScore(photo: PhotoItem): Float {
        val mp = (photo.width.toDouble() * photo.height.toDouble()) / 1_000_000.0
        return (mp * 5.0).toFloat().coerceIn(10f, 60f)
    }

    private class IntUnionFind(size: Int) {
        private val parent = IntArray(size) { it }
        private val rank = ByteArray(size)

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra == rb) return
            when {
                rank[ra] < rank[rb] -> parent[ra] = rb
                rank[ra] > rank[rb] -> parent[rb] = ra
                else -> {
                    parent[rb] = ra
                    rank[ra] = (rank[ra] + 1).toByte()
                }
            }
        }
    }

    companion object {
        const val DEFAULT_DIM = 768
        const val SIMHASH_TABLES = 4
        const val SIMHASH_BITS = 14
        const val MAX_BUCKET_FANOUT = 96
        const val DENSE_BUCKET_SAMPLE_CAP = 24
        const val TEMPORAL_NEIGHBOR_CAP = 24
        const val BURST_WINDOW_MS = 10L * 60_000L
        const val MAX_GROUP_SIZE = 30

        const val REASON_EXACT_SHA256_MATCH = "EXACT_FILE_SHA256_MATCH"
        const val REASON_NEAR_DUPLICATE_VISUAL = "NEAR_DUPLICATE_PERCEPTUAL_AND_SEMANTIC"
        const val REASON_BURST_OR_SAME_SCENE = "BURST_OR_SAME_SCENE_CAPTURE"
        const val REASON_SEMANTIC_SIMILARITY_ONLY = "SEMANTIC_CONTENT_SIMILAR_NOT_DUPLICATE"

        private fun sha256Prefix(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
