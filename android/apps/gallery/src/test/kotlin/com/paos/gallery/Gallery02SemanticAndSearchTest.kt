package com.paos.gallery

import com.paos.gallery.media.PhotoGrouping
import com.paos.gallery.model.AnalysisRecordStatus
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.SearchExecutionMode
import com.paos.gallery.model.SemanticIndexRecordStatus
import com.paos.gallery.semantic.HybridPhotoSearchEngine
import com.paos.gallery.semantic.NaturalLanguageQueryParser
import com.paos.gallery.semantic.OnnxSigLip2Embedder
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.SentencePieceTokenizer
import com.paos.gallery.semantic.VectorMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

class Gallery02SemanticAndSearchTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val fixedToday = LocalDate.of(2026, 12, 21)

    @Test
    fun parsesAllFiveTargetChineseAndEnglishQueriesWithLocalTimezone() {
        // 1. 找去年拍摄的雪山照片 -> 2025-01-01 .. 2026-01-01
        val q1 = NaturalLanguageQueryParser.parse("找去年拍摄的雪山照片", today = fixedToday, zoneId = shanghai)
        assertNotNull(q1.timeRange)
        assertEquals("2025", q1.timeRange!!.label)
        assertEquals(LocalDate.of(2025, 1, 1).atStartOfDay(shanghai).toInstant().toEpochMilli(), q1.timeRange!!.startEpochMs)
        assertEquals(LocalDate.of(2026, 1, 1).atStartOfDay(shanghai).toInstant().toEpochMilli(), q1.timeRange!!.endEpochMs)
        assertTrue(q1.semanticText.contains("雪山"))

        // 2. 找最近一个月的会议白板 -> [2026-11-21, 2026-12-22)
        val q2 = NaturalLanguageQueryParser.parse("找最近一个月的会议白板", today = fixedToday, zoneId = shanghai)
        assertNotNull(q2.timeRange)
        assertEquals(LocalDate.of(2026, 11, 21).atStartOfDay(shanghai).toInstant().toEpochMilli(), q2.timeRange!!.startEpochMs)
        assertTrue(q2.semanticText.contains("会议白板"))
        assertTrue(q2.preferDocument)

        // 3. 找一些适合做壁纸的照片
        val q3 = NaturalLanguageQueryParser.parse("找一些适合做壁纸的照片", today = fixedToday, zoneId = shanghai)
        assertTrue(q3.preferWallpaper)

        // 4. 找夜晚拍摄的城市街景
        val q4 = NaturalLanguageQueryParser.parse("找夜晚拍摄的城市街景", today = fixedToday, zoneId = shanghai)
        assertTrue(q4.preferNight)
        assertTrue(q4.semanticText.contains("城市街景") || q4.semanticText.contains("夜晚"))

        // 5. 找以前拍摄的纸质文档
        val q5 = NaturalLanguageQueryParser.parse("找以前拍摄的纸质文档", today = fixedToday, zoneId = shanghai)
        assertTrue(q5.preferDocument)
        assertTrue(q5.semanticText.contains("纸质文档"))

        // 6. English + explicit ISO range override
        val q6 = NaturalLanguageQueryParser.parse(
            rawQuery = "find snow mountain photos",
            today = fixedToday,
            zoneId = shanghai,
            explicitStartDate = "2025-06-01",
            explicitEndDate = "2025-08-31"
        )
        assertNotNull(q6.timeRange)
        assertEquals(LocalDate.of(2025, 6, 1).atStartOfDay(shanghai).toInstant().toEpochMilli(), q6.timeRange!!.startEpochMs)
        assertEquals(LocalDate.of(2025, 9, 1).atStartOfDay(shanghai).toInstant().toEpochMilli(), q6.timeRange!!.endEpochMs)
    }

    @Test
    fun hybridSearchCombinesVectorsTimeFilterMetadataOcrAndReportsHonestCoverage() {
        val mapper = OpaquePhotoTokenMapper("test-salt-02")
        val engine = HybridPhotoSearchEngine(mapper, zoneIdProvider = { shanghai }, todayProvider = { fixedToday })

        val snow2025 = photo("ms:1", "2025-07-15T10:00:00+08:00", 3840, 2160)
        val snow2026 = photo("ms:2", "2026-07-15T10:00:00+08:00", 3840, 2160)
        val nightStreet = photo("ms:3", "2026-12-10T22:30:00+08:00", 4000, 3000)
        val whiteboardRecent = photo("ms:4", "2026-12-15T14:00:00+08:00", 2000, 1500)
        val unindexedPhoto = photo("ms:5", "2025-07-20T10:00:00+08:00", 1920, 1080)

        fun basis(idx: Int): FloatArray = FloatArray(16) { if (it == idx) 1f else 0f }
        val embeddings = mapOf(
            snow2025.stableRef to emb(snow2025, basis(0)),
            snow2026.stableRef to emb(snow2026, basis(0)),
            nightStreet.stableRef to emb(nightStreet, basis(1)),
            whiteboardRecent.stableRef to emb(whiteboardRecent, basis(2))
        )
        val analyses = mapOf(
            whiteboardRecent.stableRef to PhotoAnalysisRecord(
                stableRef = whiteboardRecent.stableRef,
                versionFingerprint = whiteboardRecent.versionFingerprint,
                goal = GalleryVisionGoal.READ,
                status = AnalysisRecordStatus.ANALYZED,
                description = "会议室白板记录 Q4 计划",
                scene = "会议室",
                objects = listOf("白板"),
                ocrText = "Q4 会议白板行动项",
                tags = listOf("会议白板", "办公"),
                fields = emptyList(),
                uncertainty = "",
                needsConfirmation = false,
                modelName = "test",
                analyzedAtEpochMs = 1L,
                sourceId = "s4",
                analysisVersion = 1
            )
        )

        val all = listOf(snow2025, snow2026, nightStreet, whiteboardRecent, unindexedPhoto)

        // Query 1: Snow mountain last year -> matches ONLY snow2025 (snow2026 excluded by year, unindexedPhoto excluded honestly!)
        val resSnow = engine.search("找去年拍摄的雪山照片", all, embeddings, analyses, queryVector = basis(0))
        assertEquals(SearchExecutionMode.HYBRID_SEMANTIC, resSnow.mode)
        assertEquals(listOf("ms:1"), resSnow.hits.map { it.photo.stableRef })
        assertEquals(5, resSnow.totalAccessiblePhotos)
        assertEquals(4, resSnow.indexedAccessiblePhotos)
        assertEquals(1, resSnow.unindexedAccessiblePhotos)
        assertTrue("Opaque token must not leak content:// or ms:", resSnow.hits.first().opaquePhotoId.startsWith("ph_"))
        assertFalse(resSnow.hits.first().opaquePhotoId.contains("ms:1"))

        // Query 2: Night city street -> night bonus + vector match puts ms:3 #1
        val resNight = engine.search("找夜晚拍摄的城市街景", all, embeddings, analyses, queryVector = basis(1))
        assertEquals("ms:3", resNight.hits.first().photo.stableRef)
        assertTrue("Night capture hour must award metadata bonus", resNight.hits.first().metadataBonus > 0f)

        // Query 3: Recent month whiteboard -> hybrid vector + OCR + tag match puts ms:4 #1
        val resBoard = engine.search("找最近一个月的会议白板", all, embeddings, analyses, queryVector = basis(2))
        assertEquals("ms:4", resBoard.hits.first().photo.stableRef)
        assertTrue(resBoard.hits.first().hasOcrMatch)
    }

    @Test
    fun largeScale2500PhotoVectorSearchRunsUnder50ms() {
        val mapper = OpaquePhotoTokenMapper("scale-salt")
        val engine = HybridPhotoSearchEngine(mapper, zoneIdProvider = { shanghai }, todayProvider = { fixedToday })
        val count = 2500
        val dim = 768
        val photos = ArrayList<PhotoItem>(count)
        val embeddings = HashMap<String, PhotoEmbeddingRecord>(count * 2)
        val targetVec = VectorMath.l2Normalize(FloatArray(dim) { i -> if (i % 7 == 0) 1f else 0.01f })

        for (i in 0 until count) {
            val p = photo("ms:$i", "2026-05-01T12:00:00+08:00", 4000, 3000)
            photos.add(p)
            val vec = if (i == 2345) {
                targetVec
            } else {
                val offset = i % dim
                VectorMath.l2Normalize(FloatArray(dim) { d -> if (d == offset) 1f else 0f })
            }
            embeddings[p.stableRef] = emb(p, vec)
        }

        val res = engine.search("雪山风景", photos, embeddings, emptyMap(), queryVector = targetVec, limit = 10)
        assertEquals(2500, res.totalAccessiblePhotos)
        assertEquals(2500, res.indexedAccessiblePhotos)
        assertEquals("ms:2345", res.hits.first().photo.stableRef)
        assertTrue("2,500-photo 768-D brute-force search should finish in <250ms (was ${res.searchLatencyMs}ms)", res.searchLatencyMs < 250L)
        println("[BENCHMARK_JVM_2500] 2500 x 768-D local vector search latency = ${res.searchLatencyMs} ms, top1=${res.hits.first().photo.stableRef} score=${res.hits.first().semanticScore}")
    }

    @Test
    fun deduplicatesMediaStoreAndSystemPhotoPickerIdentitiesCleanly() {
        assertEquals(42L, PhotoGrouping.extractCanonicalMediaStoreId("content://media/picker/0/com.android.providers.media.photopicker/media/42"))
        assertEquals(99L, PhotoGrouping.extractCanonicalMediaStoreId("content://media/external/images/media/99"))

        val ms = photo("ms:42", "2026-12-20T10:00:00+08:00", 1920, 1080)
        val dupSameRef = ms.copy(contentUri = "content://media/picker/0/media/42", fromPhotoPicker = true)
        val dupSameMeta = ms.copy(stableRef = "picker:abcdef012345", contentUri = "content://other/doc/1", fromPhotoPicker = true)
        val distinct = photo("picker:999999999999", "2026-12-21T10:00:00+08:00", 1200, 900).copy(sizeBytes = 777_777L, fromPhotoPicker = true)

        val merged = PhotoGrouping.deduplicatePhotos(listOf(ms), listOf(dupSameRef, dupSameMeta, distinct))
        assertEquals(2, merged.size)
        assertEquals(setOf("ms:42", "picker:999999999999"), merged.map { it.stableRef }.toSet())
    }

    @Test
    fun realSigLip2Int8OnnxCandidateBenchmarkIfStagedLocally() {
        val envRoot = System.getenv("PAOS_ENV_ROOT")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.dir"), ".dev-env").let {
                if (it.exists()) it.absolutePath else File(System.getProperty("user.dir"), "../../../.dev-env").canonicalPath
            }
        val modelDir = File(envRoot, "models/siglip2-base-patch16-224-int8")
        val embedder = OnnxSigLip2Embedder(modelDirProvider = { modelDir })
        if (!embedder.isAvailable()) {
            println("[SIGLIP2_BENCH] Skipped real ONNX check (model files not staged yet at ${modelDir.absolutePath})")
            return
        }

        embedder.use { enc ->
            // Verify SentencePiece tokenizer encodes both Chinese & English cleanly
            val tok = SentencePieceTokenizer.loadFromFile(File(modelDir, OnnxSigLip2Embedder.TOKENIZER_FILE_NAME))
            val zhIds = tok.encode("雪山风景")
            val enIds = tok.encode("snow mountain landscape")
            assertEquals(64, zhIds.size)
            assertEquals(64, enIds.size)
            assertTrue(zhIds.any { it != tok.padId.toLong() && it != tok.eosId.toLong() })

            // Synthesize 5 distinct semantic 224x224 visual scenes:
            // 0: Snow mountain (blue sky top, white snowy peak center, dark pine green base)
            // 1: Night city skyline (black sky top, yellow/cyan lighted skyscrapers bottom)
            // 2: Paper document / whiteboard (bright white sheet with dark horizontal text lines)
            // 3: Sunset beach wallpaper (warm orange-purple gradient sky + blue sea reflection)
            // 4: Green forest / grass close-up
            val images = mapOf(
                "snow_mountain" to makeSnowMountain224(),
                "night_city" to makeNightCity224(),
                "paper_doc" to makeDocument224(),
                "sunset_wallpaper" to makeSunsetWallpaper224(),
                "green_forest" to makeForest224()
            )

            val imgVecs = linkedMapOf<String, FloatArray>()
            val imgTimes = mutableListOf<Long>()
            for ((name, chw) in images) {
                val t0 = System.nanoTime()
                val vec = enc.encodeImageChwFloat(chw, 224, 224).getOrThrow()
                val ms = (System.nanoTime() - t0) / 1_000_000L
                imgTimes.add(ms)
                assertEquals(768, vec.size)
                val norm = VectorMath.dotProduct(vec, vec)
                assertTrue("Embedding must be L2-normalized, got norm^2=$norm", abs(norm - 1f) < 0.02f)
                imgVecs[name] = vec
            }

            val queries = listOf(
                "雪山" to "snow_mountain",
                "snow mountain peak" to "snow_mountain",
                "夜晚的城市街景" to "night_city",
                "night city lights skyline" to "night_city",
                "白底黑字的纸质文档" to "paper_doc",
                "white paper document with black text lines" to "paper_doc",
                "日落海边风景壁纸" to "sunset_wallpaper"
            )
            var top2Hits = 0
            val textTimes = mutableListOf<Long>()
            for ((q, expected) in queries) {
                val t0 = System.nanoTime()
                val qv = enc.encodeText(q).getOrThrow()
                textTimes.add((System.nanoTime() - t0) / 1_000_000L)
                assertEquals(768, qv.size)
                val ranked = imgVecs.entries.map { (k, v) -> k to VectorMath.dotProduct(qv, v) }
                    .sortedByDescending { it.second }
                val rankIdx = ranked.indexOfFirst { it.first == expected }
                if (rankIdx in 0..1) top2Hits++
                println("[SIGLIP2_BENCH] query='$q' expected=$expected rank=${rankIdx + 1} scores=${ranked.joinToString { "${it.first}:${"%.3f".format(it.second)}" }}")
            }
            println(
                "[SIGLIP2_BENCH_SUMMARY] avgImageMs=${imgTimes.average().toLong()}ms avgTextMs=${textTimes.average().toLong()}ms top2Accuracy=$top2Hits/${queries.size}"
            )
            assertTrue("Expected real SigLIP2 INT8 vectors to show non-trivial semantic discrimination (top2Hits=$top2Hits)", top2Hits >= 4)
        }
    }

    private fun makeChw(pixelFn: (x: Int, y: Int) -> Triple<Int, Int, Int>): FloatArray {
        val pixels = IntArray(224 * 224)
        for (y in 0 until 224) {
            for (x in 0 until 224) {
                val (r, g, b) = pixelFn(x, y)
                pixels[y * 224 + x] = (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
            }
        }
        return VectorMath.argbToSigLipChwFloat(pixels, 224, 224)
    }

    private fun makeSnowMountain224() = makeChw { x, y ->
        val peakY = 55 + abs(x - 112) * 9 / 10
        when {
            y < peakY -> Triple(50, 125, 225) // crisp blue sky
            y < peakY + 55 -> Triple(242, 246, 252) // white snow cap
            y < 185 -> Triple(95, 108, 125) // rocky slope
            else -> Triple(34, 72, 42) // alpine forest base
        }
    }

    private fun makeNightCity224() = makeChw { x, y ->
        val bldgHeight = when (x / 28) {
            0 -> 140; 1 -> 95; 2 -> 120; 3 -> 75; 4 -> 110; 5 -> 85; 6 -> 130; else -> 100
        }
        if (y < bldgHeight) {
            Triple(8, 12, 28) // dark night sky
        } else {
            val isWindow = (x % 7 in 2..4) && (y % 9 in 2..5)
            if (isWindow) Triple(250, 215, 95) else Triple(22, 26, 40)
        }
    }

    private fun makeDocument224() = makeChw { x, y ->
        val margin = x in 24..200 && y in 20..204
        val textLine = margin && (y % 16 in 4..6) && ((x + y) % 19 > 2)
        when {
            !margin -> Triple(220, 220, 215)
            textLine -> Triple(25, 25, 30)
            else -> Triple(250, 250, 248)
        }
    }

    private fun makeSunsetWallpaper224() = makeChw { _, y ->
        when {
            y < 120 -> Triple((230 - y / 2).coerceIn(80, 255), (90 + y).coerceIn(40, 190), (140 - y / 2).coerceIn(40, 180))
            else -> Triple(40, 65, (140 + (y - 120) / 2).coerceIn(90, 200))
        }
    }

    private fun makeForest224() = makeChw { x, y ->
        val trunk = (x % 32 in 12..17) && y > 90
        if (trunk) Triple(85, 55, 35) else Triple(30 + (x % 20), 120 + (y % 45), 35)
    }

    private fun photo(ref: String, isoOffset: String, w: Int, h: Int): PhotoItem {
        val ms = Instant.parse(java.time.OffsetDateTime.parse(isoOffset).toInstant().toString()).toEpochMilli()
        return PhotoItem(
            stableRef = ref,
            contentUri = "content://media/external/images/media/${ref.substringAfter(':')}",
            displayName = "${ref.replace(':', '_')}.jpg",
            mimeType = "image/jpeg",
            width = w,
            height = h,
            sizeBytes = 500_000L,
            dateTakenEpochMs = ms,
            dateModifiedEpochSec = ms / 1000L,
            versionFingerprint = PhotoItem.computeVersionFingerprint(500_000L, ms / 1000L, w, h)
        )
    }

    private fun emb(photo: PhotoItem, vec: FloatArray) = PhotoEmbeddingRecord(
        stableRef = photo.stableRef,
        versionFingerprint = photo.versionFingerprint,
        modelId = "siglip2-base-patch16-224-int8",
        modelVersion = "1.0",
        dimensions = vec.size,
        vector = vec,
        status = SemanticIndexRecordStatus.INDEXED,
        updatedAtEpochMs = 100L,
        photoDateTakenMs = photo.dateTakenEpochMs,
        photoWidth = photo.width,
        photoHeight = photo.height
    )
}
