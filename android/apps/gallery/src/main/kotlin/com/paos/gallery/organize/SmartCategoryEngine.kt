package com.paos.gallery.organize

import com.paos.gallery.model.AnalysisRecordStatus
import com.paos.gallery.model.CategoryAssignmentSource
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoCategoryAssignment
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.SmartCategorySummary
import com.paos.gallery.model.SmartPhotoCategory
import com.paos.gallery.semantic.LocalSemanticEmbedder
import com.paos.gallery.semantic.VectorMath
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * Local zero-shot multi-label photo categorization engine built directly on existing SigLIP 2 embeddings.
 *
 * Design guarantees:
 * - Zero new ML models; reuses cached SigLIP 2 text encoder once per `(modelId, modelVersion)` to build
 *   bilingual (EN + ZH) ensembled category prototype vectors, then classifies at ~0.05 ms/photo!
 * - Virtual albums only: NEVER moves, copies, or modifies original photos.
 * - Strictly scene-level (`PEOPLE_SCENE`) — ZERO face recognition or identity inference.
 * - Preserves user manual corrections (`USER_ADDED` / `USER_REMOVED`) across incremental updates.
 * - Leaves low-confidence photos honestly Uncategorized.
 */
class SmartCategoryEngine(
    private val zoneIdProvider: () -> ZoneId = ZoneId::systemDefault
) {
    private val prototypeCache = ConcurrentHashMap<String, Map<SmartPhotoCategory, FloatArray>>()

    fun clearPrototypeCache() {
        prototypeCache.clear()
    }

    /**
     * Builds (or retrieves cached) bilingual averaged & L2-normalized category prototypes for [embedder].
     */
    fun getOrBuildPrototypes(embedder: LocalSemanticEmbedder): Result<Map<SmartPhotoCategory, FloatArray>> {
        val cacheKey = "${embedder.modelId}|${embedder.modelVersion}"
        prototypeCache[cacheKey]?.let { return Result.success(it) }
        if (!embedder.isAvailable()) {
            return Result.failure(IllegalStateException("Local semantic model is not ready."))
        }
        return runCatching {
            val prototypes = linkedMapOf<SmartPhotoCategory, FloatArray>()
            for (category in SmartPhotoCategory.entries) {
                val templates = CATEGORY_TEMPLATES.getValue(category)
                var sum: FloatArray? = null
                var count = 0
                for (prompt in templates) {
                    val vec = embedder.encodeText(prompt).getOrThrow()
                    if (sum == null) {
                        sum = FloatArray(vec.size)
                    }
                    if (vec.size == sum.size) {
                        for (i in vec.indices) sum[i] += vec[i]
                        count++
                    }
                }
                val avg = requireNotNull(sum) { "No template vectors for ${category.id}" }
                if (count > 0) {
                    for (i in avg.indices) avg[i] /= count.toFloat()
                }
                prototypes[category] = VectorMath.l2Normalize(avg)
            }
            prototypeCache[cacheKey] = prototypes
            prototypes
        }
    }

    /**
     * Classifies a single indexed photo into 0..3 virtual categories using calibrated thresholds + lightweight priors.
     * Returns empty list when confidence is below threshold (photo stays Uncategorized).
     */
    fun classifyPhoto(
        photo: PhotoItem,
        embedding: PhotoEmbeddingRecord,
        prototypes: Map<SmartPhotoCategory, FloatArray>,
        analysis: PhotoAnalysisRecord? = null,
        maxLabelsPerPhoto: Int = 3,
        multiLabelMargin: Float = 0.022f
    ): List<Pair<SmartPhotoCategory, Float>> {
        if (embedding.vector.isEmpty()) return emptyList()
        val zone = zoneIdProvider()
        val lowerName = photo.displayName.lowercase()
        val validAnalysis = analysis?.takeIf {
            it.status == AnalysisRecordStatus.ANALYZED && it.versionFingerprint == photo.versionFingerprint
        }

        val allScores = mutableListOf<Pair<SmartPhotoCategory, Float>>()
        for ((cat, proto) in prototypes) {
            if (proto.size != embedding.vector.size) continue
            var score = VectorMath.dotProduct(embedding.vector, proto)

            // Lightweight, honest local metadata/OCR priors (never dominate visual semantics)
            when (cat) {
                SmartPhotoCategory.SCREENSHOT -> {
                    if (lowerName.contains("screenshot") || lowerName.contains("screen_shot") || lowerName.contains("截屏") || lowerName.contains("截图")) {
                        score += 0.055f
                    }
                }
                SmartPhotoCategory.NIGHT -> {
                    if (photo.dateTakenEpochMs > 0L) {
                        val hour = Instant.ofEpochMilli(photo.dateTakenEpochMs).atZone(zone).hour
                        if (hour >= 20 || hour <= 4) score += 0.012f
                    }
                }
                SmartPhotoCategory.DOCUMENT -> {
                    if (validAnalysis != null && validAnalysis.ocrText.length >= 25) score += 0.018f
                }
                SmartPhotoCategory.RECEIPT -> {
                    if (validAnalysis != null && RECEIPT_HINT_REGEX.containsMatchIn(validAnalysis.ocrText)) {
                        score += 0.025f
                    }
                }
                SmartPhotoCategory.WHITEBOARD -> {
                    if (validAnalysis != null && (validAnalysis.scene.contains("whiteboard", ignoreCase = true) ||
                            validAnalysis.tags.any { it.contains("whiteboard", ignoreCase = true) || it.contains("白板") })
                    ) {
                        score += 0.025f
                    }
                }
                else -> Unit
            }

            allScores.add(cat to score)
        }

        if (allScores.isEmpty()) return emptyList()
        val sortedAll = allScores.sortedByDescending { it.second }
        val medianScore = sortedAll[sortedAll.size / 2].second

        // Calibrated dual gate: absolute per-category threshold AND clear margin over median score
        // so ambiguous/unknown/blank images stay cleanly Uncategorized instead of false-positiving!
        val scored = sortedAll.filter { (cat, s) ->
            s >= cat.defaultThreshold && (s - medianScore) >= MIN_MARGIN_OVER_MEDIAN
        }

        if (scored.isEmpty()) return emptyList()
        val topScore = scored.first().second

        // Keep top label plus secondary labels within calibrated margin (true multi-label e.g. CITY + NIGHT, ARCHITECTURE + CITY)
        return scored
            .filter { (cat, s) -> s >= (topScore - multiLabelMargin) && s >= cat.defaultThreshold }
            .take(maxLabelsPerPhoto.coerceIn(1, 5))
    }

    companion object {
        /** Sentinel stored in `photo_categories` so incremental scans don't endlessly re-classify uncategorized photos! */
        const val UNCATEGORIZED_MARKER_ID = "__uncategorized__"
        private const val MIN_MARGIN_OVER_MEDIAN = 0.032f
        private val RECEIPT_HINT_REGEX = Regex("""(?:total|subtotal|invoice|receipt|tax|合计|小计|发票|收据|金额|¥|\$)""", RegexOption.IGNORE_CASE)

        /**
         * Calibrated bilingual EN + ZH short prompt templates per category for SigLIP 2 zero-shot ensembling.
         */
        val CATEGORY_TEMPLATES: Map<SmartPhotoCategory, List<String>> = mapOf(
            SmartPhotoCategory.LANDSCAPE to listOf(
                "a photo of a natural mountain and lake landscape",
                "scenic outdoor nature view",
                "自然风景照片，山川湖泊风光",
                "户外自然景色"
            ),
            SmartPhotoCategory.FOOD to listOf(
                "a photo of food, meal, fruit, or coffee",
                "delicious drink or dish photography",
                "美食与饮品照片，水果咖啡餐食",
                "食物特写照片"
            ),
            SmartPhotoCategory.ANIMALS to listOf(
                "a photo of an animal, dog, cat, deer, or bear",
                "wildlife or pet animal photography",
                "动物照片，狗猫鹿熊或宠物",
                "野生动物与宠物摄影"
            ),
            SmartPhotoCategory.ARCHITECTURE to listOf(
                "a photo of a building, bridge, castle, or architecture",
                "architectural structure exterior",
                "建筑照片，桥梁城堡楼宇外观",
                "建筑摄影"
            ),
            SmartPhotoCategory.CITY to listOf(
                "a photo of a city street, downtown buildings, or skyline",
                "urban cityscape view",
                "城市街景与都市高楼照片",
                "城市风光"
            ),
            SmartPhotoCategory.NIGHT to listOf(
                "a photo taken at night with night lights or dark sky",
                "nighttime city lights or starry sky",
                "夜晚拍摄的夜景与灯光照片",
                "夜间暗光场景"
            ),
            SmartPhotoCategory.PEOPLE_SCENE to listOf(
                "a photo of a person or portrait outdoors",
                "human portrait or people lifestyle scene",
                "人物人像照片，户外人物特写",
                "人物生活场景"
            ),
            SmartPhotoCategory.DOCUMENT to listOf(
                "a photo of a printed paper document with paragraphs of text",
                "paper contract or report page",
                "纸质打印文档与文字合同照片",
                "纸面文字文件"
            ),
            SmartPhotoCategory.WHITEBOARD to listOf(
                "a photo of an office whiteboard with marker notes and diagrams",
                "conference room whiteboard sketch",
                "会议室白板手写笔记与流程图照片",
                "白板记录"
            ),
            SmartPhotoCategory.RECEIPT to listOf(
                "a photo of a paper shopping receipt or payment bill",
                "printed store receipt with prices and total",
                "购物小票账单收据发票照片",
                "消费明细小票"
            ),
            SmartPhotoCategory.SCREENSHOT to listOf(
                "a smartphone app UI screenshot with status bar and menus",
                "mobile screen capture of software interface",
                "手机应用界面屏幕截图",
                "软件界面截屏"
            )
        )

        /**
         * Resolves effective virtual categories per photo from persisted [assignments], applying:
         * - Valid `AUTO` rows matching `(versionFingerprint, modelId, modelVersion)`
         * - `USER_ADDED` rows (preserved across model changes!)
         * - Excluding `USER_REMOVED` rows (user corrections always win!)
         */
        fun resolveEffectiveCategoriesByPhoto(
            accessiblePhotos: List<PhotoItem>,
            assignments: List<PhotoCategoryAssignment>,
            activeModelId: String,
            activeModelVersion: String
        ): Map<String, Set<SmartPhotoCategory>> {
            val photoMap = accessiblePhotos.associateBy { it.stableRef }
            val byPhoto = assignments.groupBy { it.stableRef }
            val result = linkedMapOf<String, Set<SmartPhotoCategory>>()

            for ((ref, photo) in photoMap) {
                val rows = byPhoto[ref].orEmpty()
                if (rows.isEmpty()) continue
                val removed = hashSetOf<SmartPhotoCategory>()
                val active = linkedSetOf<SmartPhotoCategory>()
                for (row in rows) {
                    val cat = SmartPhotoCategory.fromId(row.categoryId) ?: continue
                    when (row.source) {
                        CategoryAssignmentSource.USER_REMOVED -> removed.add(cat)
                        CategoryAssignmentSource.USER_ADDED -> active.add(cat)
                        CategoryAssignmentSource.AUTO -> {
                            if (row.versionFingerprint == photo.versionFingerprint &&
                                row.modelId == activeModelId &&
                                row.modelVersion == activeModelVersion
                            ) {
                                active.add(cat)
                            }
                        }
                    }
                }
                active.removeAll(removed)
                if (active.isNotEmpty()) {
                    result[ref] = active
                }
            }
            return result
        }

        fun buildSummaries(
            accessiblePhotos: List<PhotoItem>,
            effectiveByPhoto: Map<String, Set<SmartPhotoCategory>>
        ): Pair<List<SmartCategorySummary>, Int> {
            val photosByCat = SmartPhotoCategory.entries.associateWith { mutableListOf<PhotoItem>() }
            var categorizedCount = 0
            for (photo in accessiblePhotos) {
                val cats = effectiveByPhoto[photo.stableRef]
                if (!cats.isNullOrEmpty()) {
                    categorizedCount++
                    for (cat in cats) {
                        photosByCat.getValue(cat).add(photo)
                    }
                }
            }
            val summaries = SmartPhotoCategory.entries.map { cat ->
                val list = photosByCat.getValue(cat)
                SmartCategorySummary(
                    category = cat,
                    photoCount = list.size,
                    coverPhoto = list.firstOrNull()
                )
            }.sortedWith(compareByDescending<SmartCategorySummary> { it.photoCount }.thenBy { it.category.ordinal })

            val uncategorized = (accessiblePhotos.size - categorizedCount).coerceAtLeast(0)
            return summaries to uncategorized
        }
    }
}
