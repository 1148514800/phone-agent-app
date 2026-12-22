package com.paos.gallery

import com.paos.gallery.media.PhotoGrouping
import com.paos.gallery.model.CategoryAssignmentSource
import com.paos.gallery.model.PhotoCategoryAssignment
import com.paos.gallery.model.PhotoClusterTier
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoVisualFeatureRecord
import com.paos.gallery.model.SearchNoMatchReason
import com.paos.gallery.model.SemanticIndexRecordStatus
import com.paos.gallery.model.SmartPhotoCategory
import com.paos.gallery.organize.ImageSimilaritySearchEngine
import com.paos.gallery.organize.PerceptualHashAndQuality
import com.paos.gallery.organize.PhotoClusteringAndDuplicateEngine
import com.paos.gallery.organize.SmartCategoryEngine
import com.paos.gallery.semantic.HybridPhotoSearchEngine
import com.paos.gallery.semantic.NaturalLanguageQueryParser
import com.paos.gallery.semantic.OnnxSigLip2Embedder
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.SemanticModelManager
import com.paos.gallery.semantic.VectorMath
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random

/**
 * Pure-JVM verification suite for PAOS AI Gallery 0.3 (`v0.3.0`) — zero `java.awt` dependency!
 * Reads real CC0 photographs & variants staged in `.dev-env/test-images/gallery03/` via pure-Kotlin P6 PPM parser.
 */
class Gallery03OrganizeAndAuditTest {

    private val mapper = OpaquePhotoTokenMapper("gallery03-unit-salt")
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 12, 22)

    private data class RawRgbImage(val width: Int, val height: Int, val argb: IntArray)

    private fun epochMs(year: Int, month: Int, day: Int, hour: Int = 12, min: Int = 0, sec: Int = 0): Long =
        LocalDate.of(year, month, day).atTime(hour, min, sec).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun auditFix_month10_11_12_exactDate_range_and_pureDateSearch() {
        val decCn = NaturalLanguageQueryParser.parse("2025年12月的雪山", today = today, zoneId = zone)
        assertEquals("2025-12", decCn.timeRange?.label)
        assertEquals(epochMs(2025, 12, 1, 0), decCn.timeRange?.startEpochMs)
        assertEquals(epochMs(2026, 1, 1, 0), decCn.timeRange?.endEpochMs)
        assertFalse(decCn.isPureDateQuery)

        val novIso = NaturalLanguageQueryParser.parse("2025-11 city", today = today, zoneId = zone)
        assertEquals("2025-11", novIso.timeRange?.label)

        val octRel = NaturalLanguageQueryParser.parse("去年10月", today = today, zoneId = zone)
        assertEquals("2025-10", octRel.timeRange?.label)
        assertTrue("Pure date query must be detected cleanly", octRel.isPureDateQuery)
        assertEquals("", octRel.semanticText)

        val enDec = NaturalLanguageQueryParser.parse("December 2025 landscape", today = today, zoneId = zone)
        assertEquals("2025-12", enDec.timeRange?.label)

        val exactDay = NaturalLanguageQueryParser.parse("2025年12月15日", today = today, zoneId = zone)
        assertEquals("2025-12-15", exactDay.timeRange?.label)
        assertTrue(exactDay.isPureDateQuery)

        val cnRange = NaturalLanguageQueryParser.parse("2025年10月到12月", today = today, zoneId = zone)
        assertEquals("2025-10 ~ 2025-12", cnRange.timeRange?.label)
        assertTrue(cnRange.isPureDateQuery)

        val badRange = NaturalLanguageQueryParser.parse(
            "landscape",
            today = today,
            zoneId = zone,
            explicitStartDate = "2026-12-20",
            explicitEndDate = "2026-01-01"
        )
        assertTrue(badRange.invalidDateRange)

        val photos = listOf(
            PhotoItem("ms:1", "content://media/1", "dec15.jpg", "image/jpeg", 4000, 3000, 1000, epochMs(2025, 12, 15, 10), 1, "v1"),
            PhotoItem("ms:2", "content://media/2", "jan15.jpg", "image/jpeg", 4000, 3000, 1000, epochMs(2025, 1, 15, 10), 1, "v1")
        )
        val engine = HybridPhotoSearchEngine(mapper, zoneIdProvider = { zone }, todayProvider = { today })
        val decOnly = engine.search("2025年12月", photos, emptyMap(), emptyMap(), queryVector = null)
        assertEquals(1, decOnly.hits.size)
        assertEquals("ms:1", decOnly.hits.first().photo.stableRef)
        assertEquals(SearchNoMatchReason.NONE, decOnly.noMatchReason)

        val badResp = engine.search("landscape", photos, emptyMap(), emptyMap(), explicitStartDate = "2026-12-20", explicitEndDate = "2026-01-01")
        assertTrue(badResp.hits.isEmpty())
        assertEquals(SearchNoMatchReason.INVALID_DATE_RANGE, badResp.noMatchReason)

        val unindexedResp = engine.search("mountain", photos, emptyMap(), emptyMap())
        assertTrue(unindexedResp.hits.isEmpty())
        assertEquals(SearchNoMatchReason.NOT_INDEXED, unindexedResp.noMatchReason)
    }

    @Test
    fun auditFix_modelChecksumIntegrityAndCompositeVersionIsolation() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "paos_model_check_${System.nanoTime()}").apply { mkdirs() }
        try {
            File(tempDir, OnnxSigLip2Embedder.TOKENIZER_FILE_NAME).writeText("fake-tok")
            File(tempDir, OnnxSigLip2Embedder.VISION_FILE_NAME).writeText("fake-vis")
            File(tempDir, OnnxSigLip2Embedder.TEXT_FILE_NAME).writeText("fake-txt")

            val strictFail = SemanticModelManager.verifyBundleChecksums(tempDir, requirePinnedOfficialSha = true)
            assertFalse("Tampered files must fail strict SHA-256 verification", strictFail.valid)

            val v1 = SemanticModelManager.computeCompositeModelVersion("aaa", "bbb", "ccc", preprocessVersion = 1)
            val v2Tok = SemanticModelManager.computeCompositeModelVersion("aaa", "bbb", "ddd", preprocessVersion = 1)
            val v3Pp = SemanticModelManager.computeCompositeModelVersion("aaa", "bbb", "ccc", preprocessVersion = 2)
            assertNotEquals(v1, v2Tok)
            assertNotEquals(v1, v3Pp)
        } finally {
            tempDir.deleteRecursively()
        }

        assertEquals(42L, PhotoGrouping.extractCanonicalMediaStoreId("content://media/picker/0/com.android.providers.media.photopicker/media/42?foo=1"))
        assertEquals(99L, PhotoGrouping.extractCanonicalMediaStoreId("content://media/external/images/media/99#frag"))
    }

    @Test
    fun userCategoryOverridesSurviveModelVersionUpdates() {
        val p1 = PhotoItem("ms:1", "content://1", "a.jpg", "image/jpeg", 1200, 900, 100, 1000L, 1, "v1")
        val assignments = listOf(
            PhotoCategoryAssignment("ms:1", SmartPhotoCategory.LANDSCAPE.id, "v1", "siglip2", "old-v1", 0.12f, CategoryAssignmentSource.AUTO, 10L),
            PhotoCategoryAssignment("ms:1", SmartPhotoCategory.CITY.id, "v1", "siglip2", "new-v2", 0.11f, CategoryAssignmentSource.AUTO, 20L),
            PhotoCategoryAssignment("ms:1", SmartPhotoCategory.CITY.id, "v1", "user", "manual", 0f, CategoryAssignmentSource.USER_REMOVED, 30L),
            PhotoCategoryAssignment("ms:1", SmartPhotoCategory.ARCHITECTURE.id, "v1", "user", "manual", 1f, CategoryAssignmentSource.USER_ADDED, 30L)
        )
        val eff = SmartCategoryEngine.resolveEffectiveCategoriesByPhoto(
            accessiblePhotos = listOf(p1),
            assignments = assignments,
            activeModelId = "siglip2",
            activeModelVersion = "new-v2"
        )
        assertEquals(setOf(SmartPhotoCategory.ARCHITECTURE), eff["ms:1"])
    }

    @Test
    fun realLocalQualityMetricsPreferSharpBalancedOverHighResBlurryOrOverexposed() {
        val sharpImg = loadRealPhotoPpm("landscape_mountain_1")
        val blurryImg = boxBlur(sharpImg, radius = 4)
        val overexposedImg = adjustBrightness(sharpImg, delta = 130)

        val pSharp = PhotoItem("ms:sharp", "u1", "sharp.jpg", "image/jpeg", 4000, 3000, 2_000_000L, 1000L, 1, "v1")
        val pBlurryHighRes = PhotoItem("ms:blur", "u2", "blur.jpg", "image/jpeg", 8000, 6000, 5_000_000L, 1001L, 1, "v1")
        val pOver = PhotoItem("ms:over", "u3", "over.jpg", "image/jpeg", 4000, 3000, 2_000_000L, 1002L, 1, "v1")

        val fSharp = PerceptualHashAndQuality.analyzeArgbPixels(sharpImg.argb, sharpImg.width, sharpImg.height, pSharp)
        val fBlurry = PerceptualHashAndQuality.analyzeArgbPixels(blurryImg.argb, blurryImg.width, blurryImg.height, pBlurryHighRes)
        val fOver = PerceptualHashAndQuality.analyzeArgbPixels(overexposedImg.argb, overexposedImg.width, overexposedImg.height, pOver)

        println("QUALITY_METRICS sharp=${fSharp.qualityScore} (sharpness=${fSharp.sharpnessScore}, exp=${fSharp.exposureScore}) " +
            "blurry48MP=${fBlurry.qualityScore} (sharpness=${fBlurry.sharpnessScore}) " +
            "overexposed=${fOver.qualityScore} (overRatio=${fOver.overexposedRatio})")

        assertTrue("Sharp 12MP must beat blurry 48MP (${fSharp.qualityScore} vs ${fBlurry.qualityScore})", fSharp.qualityScore > fBlurry.qualityScore + 5f)
        assertTrue("Well-exposed must beat overexposed (${fSharp.qualityScore} vs ${fOver.qualityScore})", fSharp.qualityScore > fOver.qualityScore + 5f)
        assertTrue("Overexposed ratio should be elevated", fOver.overexposedRatio > 0.20f)
    }

    @Test
    fun realSigLip2EndToEndBenchmark_onRealCc0Photographs() = runBlocking {
        val modelDir = resolveLocalSigLip2Dir()
        val imgDir = resolveRealImageDir()
        if (modelDir == null || imgDir == null) {
            println("SKIPPED real SigLIP 2 0.3 benchmark: modelDir=$modelDir imgDir=$imgDir")
            return@runBlocking
        }
        val bundleCheck = SemanticModelManager.verifyBundleChecksums(modelDir, requirePinnedOfficialSha = true)
        assertTrue("Official SigLIP 2 weights must pass pinned SHA-256: ${bundleCheck.error}", bundleCheck.valid)

        val embedder = OnnxSigLip2Embedder(
            modelDirProvider = { modelDir },
            modelVersionProvider = { bundleCheck.compositeVersion }
        )
        assertTrue(embedder.isAvailable())

        try {
            val labeledRealSet = linkedMapOf(
                "landscape_mountain_1" to setOf(SmartPhotoCategory.LANDSCAPE),
                "landscape_mountain_2" to setOf(SmartPhotoCategory.LANDSCAPE),
                "landscape_lake_3" to setOf(SmartPhotoCategory.LANDSCAPE),
                "food_coffee_1" to setOf(SmartPhotoCategory.FOOD),
                "food_berries_2" to setOf(SmartPhotoCategory.FOOD),
                "animals_dog_1" to setOf(SmartPhotoCategory.ANIMALS),
                "animals_deer_2" to setOf(SmartPhotoCategory.ANIMALS),
                "animals_bear_3" to setOf(SmartPhotoCategory.ANIMALS),
                "architecture_bridge_1" to setOf(SmartPhotoCategory.ARCHITECTURE, SmartPhotoCategory.CITY),
                "architecture_building_2" to setOf(SmartPhotoCategory.ARCHITECTURE, SmartPhotoCategory.LANDSCAPE),
                "city_street_1" to setOf(SmartPhotoCategory.CITY, SmartPhotoCategory.ARCHITECTURE),
                "night_city_1" to setOf(SmartPhotoCategory.NIGHT, SmartPhotoCategory.CITY, SmartPhotoCategory.ARCHITECTURE),
                "people_scene_1" to setOf(SmartPhotoCategory.PEOPLE_SCENE),
                "people_scene_2" to setOf(SmartPhotoCategory.PEOPLE_SCENE),
                "doc_contract_1" to setOf(SmartPhotoCategory.DOCUMENT),
                "whiteboard_sprint_1" to setOf(SmartPhotoCategory.WHITEBOARD, SmartPhotoCategory.DOCUMENT),
                "receipt_cafe_1" to setOf(SmartPhotoCategory.RECEIPT, SmartPhotoCategory.DOCUMENT),
                "Screenshot_20261220_101500" to setOf(SmartPhotoCategory.SCREENSHOT)
            )

            val catEngine = SmartCategoryEngine(zoneIdProvider = { zone })
            val tProto0 = System.nanoTime()
            val prototypes = catEngine.getOrBuildPrototypes(embedder).getOrThrow()
            val protoMs = (System.nanoTime() - tProto0) / 1_000_000L

            val photos = mutableListOf<PhotoItem>()
            val embMap = linkedMapOf<String, PhotoEmbeddingRecord>()
            val visMap = linkedMapOf<String, PhotoVisualFeatureRecord>()
            val catsMap = linkedMapOf<String, Set<SmartPhotoCategory>>()
            val byteStore = linkedMapOf<String, ByteArray>()

            var correctTop1 = 0
            var correctMulti = 0
            var idx = 1
            for ((baseName, expectedSet) in labeledRealSet) {
                val img = loadRealPhotoPpm(baseName)
                val jpgFile = File(imgDir, "$baseName.jpg")
                val jpegBytes = jpgFile.readBytes()
                val ref = "ms:$idx"
                byteStore[ref] = jpegBytes
                val hour = if (baseName.startsWith("night")) 22 else 14
                val photo = PhotoItem(
                    stableRef = ref,
                    contentUri = "content://media/$idx",
                    displayName = "$baseName.jpg",
                    mimeType = "image/jpeg",
                    width = 800,
                    height = 600,
                    sizeBytes = jpegBytes.size.toLong(),
                    dateTakenEpochMs = epochMs(2026, (idx % 11) + 1, 10, hour),
                    dateModifiedEpochSec = 1000L + idx,
                    versionFingerprint = "v1-$idx"
                )
                photos.add(photo)
                val chw = VectorMath.argbToSigLipChwFloat(img.argb, 224, 224)
                val vec = embedder.encodeImageChwFloat(chw, 224, 224).getOrThrow()
                val embRec = PhotoEmbeddingRecord(ref, photo.versionFingerprint, embedder.modelId, embedder.modelVersion, 768, vec, SemanticIndexRecordStatus.INDEXED, 1L, photo.dateTakenEpochMs, photo.width, photo.height)
                embMap[ref] = embRec
                visMap[ref] = PerceptualHashAndQuality.analyzeArgbPixels(img.argb, img.width, img.height, photo)

                val predicted = catEngine.classifyPhoto(photo, embRec, prototypes)
                val predSet = predicted.map { it.first }.toSet()
                catsMap[ref] = predSet
                if (predicted.firstOrNull()?.first in expectedSet) correctTop1++
                if (predSet.any { it in expectedSet }) correctMulti++
                println("CAT $baseName expected=${expectedSet.map { it.id }} predicted=${predicted.map { "${it.first.id}:${"%.3f".format(it.second)}" }}")
                idx++
            }

            // Unknown uniform gray image -> MUST stay Uncategorized!
            val grayPx = IntArray(224 * 224) { (128 shl 16) or (128 shl 8) or 128 }
            val unknownPhoto = PhotoItem("ms:unk", "u", "blank.jpg", "image/jpeg", 400, 300, 1000L, epochMs(2026, 6, 1), 1L, "v1")
            val unknownVec = embedder.encodeImageChwFloat(VectorMath.argbToSigLipChwFloat(grayPx, 224, 224), 224, 224).getOrThrow()
            val unknownEmb = PhotoEmbeddingRecord("ms:unk", "v1", embedder.modelId, embedder.modelVersion, 768, unknownVec, SemanticIndexRecordStatus.INDEXED, 1L, unknownPhoto.dateTakenEpochMs, 400, 300)
            val unknownPred = catEngine.classifyPhoto(unknownPhoto, unknownEmb, prototypes)
            println("CAT unknown_gray predicted=${unknownPred.map { "${it.first.id}:${"%.3f".format(it.second)}" }}")
            assertTrue("Blank uniform image must remain Uncategorized", unknownPred.isEmpty())

            val top1Acc = correctTop1.toDouble() / labeledRealSet.size
            val multiAcc = correctMulti.toDouble() / labeledRealSet.size
            println("BENCH_CATEGORY protoMs=$protoMs top1=$correctTop1/${labeledRealSet.size} (${"%.1f".format(top1Acc * 100)}%) multi=$correctMulti/${labeledRealSet.size} (${"%.1f".format(multiAcc * 100)}%)")
            assertTrue("Multi-label real-photo classification accuracy must be >= 75%, got $multiAcc", multiAcc >= 0.75)

            // 2. Image-to-Image Retrieval Accuracy on Real CC0 Photos
            val simEngine = ImageSimilaritySearchEngine(mapper)
            val simQueries = listOf(
                "landscape_mountain_1.jpg" to setOf("landscape_mountain_2.jpg", "landscape_lake_3.jpg"),
                "animals_dog_1.jpg" to setOf("animals_deer_2.jpg", "animals_bear_3.jpg"),
                "animals_deer_2.jpg" to setOf("animals_dog_1.jpg", "animals_bear_3.jpg"),
                "food_coffee_1.jpg" to setOf("food_berries_2.jpg"),
                "people_scene_1.jpg" to setOf("people_scene_2.jpg"),
                "architecture_bridge_1.jpg" to setOf("city_street_1.jpg", "architecture_building_2.jpg", "night_city_1.jpg")
            )
            var simTop1 = 0
            var simTop3 = 0
            for ((queryName, expectedTargets) in simQueries) {
                val refPhoto = photos.first { it.displayName == queryName }
                val refVec = embMap.getValue(refPhoto.stableRef).vector
                val resp = simEngine.searchByVector(
                    referencePhoto = refPhoto,
                    referenceVector = refVec,
                    referenceWasEncodedOnDemand = false,
                    accessiblePhotos = photos,
                    embeddingsByRef = embMap,
                    visualFeaturesByRef = visMap,
                    categoriesByRef = catsMap,
                    limit = 5,
                    minSimilarity = 0.30f
                )
                assertTrue("Reference photo must NEVER appear in its own similar results", resp.hits.none { it.photo.stableRef == refPhoto.stableRef })
                val topNames = resp.hits.map { it.photo.displayName }
                if (topNames.firstOrNull() in expectedTargets) simTop1++
                if (topNames.take(3).any { it in expectedTargets }) simTop3++
                println("IMG2IMG $queryName -> top3=${topNames.take(3)} scores=${resp.hits.take(3).map { "%.3f".format(it.similarityScore) }}")
            }
            println("BENCH_IMG2IMG top1=$simTop1/${simQueries.size} top3=$simTop3/${simQueries.size}")
            assertTrue("Image-to-image Top-3 hit rate must be >= 80%", simTop3 >= 5)

            // 3. Strict 3-Tier Duplicate Detection Precision / Recall on Real CC0 Photo Variants
            val clusterPhotos = photos.toMutableList()
            val clusterEmbs = embMap.toMutableMap()
            val clusterVis = visMap.toMutableMap()
            val clusterBytes = byteStore.toMutableMap()

            // (a) Exact duplicate of landscape_mountain_1.jpg (identical bytes!)
            val baseMtn = photos.first { it.displayName == "landscape_mountain_1.jpg" }
            val exactBytes = byteStore.getValue(baseMtn.stableRef)
            val pExact = baseMtn.copy(stableRef = "ms:dup_exact_1", displayName = "mountain_copy.jpg", dateTakenEpochMs = baseMtn.dateTakenEpochMs + 60_000L, versionFingerprint = "v-exact")
            clusterPhotos.add(pExact)
            clusterBytes[pExact.stableRef] = exactBytes.copyOf()
            clusterEmbs[pExact.stableRef] = embMap.getValue(baseMtn.stableRef).copy(stableRef = pExact.stableRef, versionFingerprint = pExact.versionFingerprint)
            clusterVis[pExact.stableRef] = visMap.getValue(baseMtn.stableRef).copy(stableRef = pExact.stableRef, versionFingerprint = pExact.versionFingerprint)

            // (b) Near-duplicate of food_coffee_1.jpg (real 70% scale + Q55 recompressed JPEG!)
            val baseFood = photos.first { it.displayName == "food_coffee_1.jpg" }
            val nearImg = loadRealPhotoPpm("variant_food_near_q55")
            val nearBytes = File(imgDir, "variant_food_near_q55.jpg").readBytes()
            assertNotEquals("Near duplicate must have different bytes", byteStore.getValue(baseFood.stableRef).size, nearBytes.size)
            val pNear = PhotoItem("ms:dup_near_1", "u-near", "coffee_wechat.jpg", "image/jpeg", 560, 420, nearBytes.size.toLong(), baseFood.dateTakenEpochMs + 86_400_000L, 2000L, "v-near")
            clusterPhotos.add(pNear)
            clusterBytes[pNear.stableRef] = nearBytes
            val nearVec = embedder.encodeImageChwFloat(VectorMath.argbToSigLipChwFloat(nearImg.argb, 224, 224), 224, 224).getOrThrow()
            clusterEmbs[pNear.stableRef] = PhotoEmbeddingRecord(pNear.stableRef, pNear.versionFingerprint, embedder.modelId, embedder.modelVersion, 768, nearVec, SemanticIndexRecordStatus.INDEXED, 1L, pNear.dateTakenEpochMs, pNear.width, pNear.height)
            clusterVis[pNear.stableRef] = PerceptualHashAndQuality.analyzeArgbPixels(nearImg.argb, nearImg.width, nearImg.height, pNear)

            // (c) Burst / same-scene shot of animals_dog_1.jpg (86% crop + exposure shift, 3s later)
            val baseDog = photos.first { it.displayName == "animals_dog_1.jpg" }
            val burstImg = loadRealPhotoPpm("variant_dog_burst")
            val burstBytes = File(imgDir, "variant_dog_burst.jpg").readBytes()
            val pBurst = PhotoItem("ms:burst_1", "u-burst", "dog_burst_2.jpg", "image/jpeg", 688, 516, burstBytes.size.toLong(), baseDog.dateTakenEpochMs + 3_000L, 2001L, "v-burst")
            clusterPhotos.add(pBurst)
            clusterBytes[pBurst.stableRef] = burstBytes
            val burstVec = embedder.encodeImageChwFloat(VectorMath.argbToSigLipChwFloat(burstImg.argb, 224, 224), 224, 224).getOrThrow()
            clusterEmbs[pBurst.stableRef] = PhotoEmbeddingRecord(pBurst.stableRef, pBurst.versionFingerprint, embedder.modelId, embedder.modelVersion, 768, burstVec, SemanticIndexRecordStatus.INDEXED, 1L, pBurst.dateTakenEpochMs, pBurst.width, pBurst.height)
            clusterVis[pBurst.stableRef] = PerceptualHashAndQuality.analyzeArgbPixels(burstImg.argb, burstImg.width, burstImg.height, pBurst)

            val clusterEngine = PhotoClusteringAndDuplicateEngine(mapper)
            val groups = clusterEngine.buildClusters(
                accessiblePhotos = clusterPhotos,
                embeddingsByRef = clusterEmbs,
                visualFeaturesByRef = clusterVis,
                modelId = embedder.modelId,
                modelVersion = embedder.modelVersion,
                contentSha256Provider = { p -> clusterBytes[p.stableRef]?.let(::sha256Hex) }
            )
            groups.forEach { g ->
                println("CLUSTER tier=${g.tier} reason=${g.reasonCode} reclaim=${g.reclaimableBytes} best=${g.recommendedBestRef} members=${g.members.map { it.stableRef }}")
            }

            val exactGroups = groups.filter { it.tier == PhotoClusterTier.EXACT_DUPLICATE }
            assertEquals("Must detect exactly 1 EXACT_DUPLICATE group", 1, exactGroups.size)
            assertEquals(setOf(baseMtn.stableRef, pExact.stableRef), exactGroups.first().members.map { it.stableRef }.toSet())
            assertEquals(exactBytes.size.toLong(), exactGroups.first().reclaimableBytes)

            val nearGroups = groups.filter { it.tier == PhotoClusterTier.NEAR_DUPLICATE }
            assertTrue(
                "Resized/recompressed coffee photo must be detected as NEAR_DUPLICATE (not EXACT_DUPLICATE!)",
                nearGroups.any { setOf(baseFood.stableRef, pNear.stableRef).all { r -> r in it.members.map { m -> m.stableRef } } }
            )

            val burstOrNearDog = groups.firstOrNull {
                setOf(baseDog.stableRef, pBurst.stableRef).all { r -> r in it.members.map { m -> m.stableRef } }
            }
            assertNotNull("Dog burst shot must be grouped with original dog shot", burstOrNearDog)
            assertNotEquals("Cropped burst shot must NEVER be labeled EXACT_DUPLICATE", PhotoClusterTier.EXACT_DUPLICATE, burstOrNearDog!!.tier)

            val dupGroups = groups.filter { it.isDuplicateTier }
            val trueDupPairs = setOf(
                setOf(baseMtn.stableRef, pExact.stableRef),
                setOf(baseFood.stableRef, pNear.stableRef)
            )
            val predictedDupPairs = dupGroups.map { it.members.map { m -> m.stableRef }.toSet() }.toSet()
            val tp = trueDupPairs.count { it in predictedDupPairs }
            val precision = if (predictedDupPairs.isEmpty()) 0.0 else tp.toDouble() / predictedDupPairs.size
            val recall = tp.toDouble() / trueDupPairs.size
            println("BENCH_DUPLICATES tp=$tp pred=${predictedDupPairs.size} truth=${trueDupPairs.size} precision=$precision recall=$recall")
            assertEquals(1.0, precision, 0.001)
            assertEquals(1.0, recall, 0.001)
        } finally {
            embedder.close()
        }
    }

    @Test
    fun scaleBenchmark_10000Photos_clusteringSearchAndCategorization() = runBlocking {
        val n = 10_000
        val rng = Random(20261222L)
        val dim = 768

        val centroids = Array(40) {
            VectorMath.l2Normalize(FloatArray(dim) { rng.nextFloat() * 2f - 1f })
        }
        val photos = ArrayList<PhotoItem>(n)
        val embMap = HashMap<String, PhotoEmbeddingRecord>(n * 2)
        val visMap = HashMap<String, PhotoVisualFeatureRecord>(n * 2)
        val baseTime = epochMs(2026, 1, 1, 10)

        for (i in 0 until n) {
            val ref = "ms:$i"
            val isExactCopy = i in 9980 until 9990
            val isNearCopy = i in 9990 until 10000
            val srcIdx = when {
                isExactCopy -> i - 9980
                isNearCopy -> (i - 9990) + 100
                else -> i
            }
            val vec = if (isExactCopy || isNearCopy) {
                embMap.getValue("ms:$srcIdx").vector
            } else {
                val c = centroids[i % centroids.size]
                VectorMath.l2Normalize(FloatArray(dim) { d -> c[d] * 0.25f + (rng.nextFloat() * 2f - 1f) })
            }
            val dhash = if (isExactCopy || isNearCopy) {
                visMap.getValue("ms:$srcIdx").dhash64
            } else {
                rng.nextLong()
            }
            val sizeBytes = when {
                isExactCopy -> 2_000_000L + srcIdx
                isNearCopy -> 1_100_000L + i
                else -> 2_000_000L + i
            }
            val photo = PhotoItem(
                stableRef = ref,
                contentUri = "content://media/$i",
                displayName = "IMG_$i.jpg",
                mimeType = "image/jpeg",
                width = 4032,
                height = 3024,
                sizeBytes = sizeBytes,
                dateTakenEpochMs = baseTime + i.toLong() * 3_600_000L,
                dateModifiedEpochSec = 1000L + i,
                versionFingerprint = "v1-$i"
            )
            photos.add(photo)
            embMap[ref] = PhotoEmbeddingRecord(ref, photo.versionFingerprint, "siglip2", "1.0", dim, vec, SemanticIndexRecordStatus.INDEXED, 1L, photo.dateTakenEpochMs, 4032, 3024)
            visMap[ref] = PhotoVisualFeatureRecord(
                stableRef = ref,
                versionFingerprint = photo.versionFingerprint,
                dhash64 = dhash,
                ahash64 = dhash,
                contentSha256 = null,
                sharpnessScore = 70f + (i % 20),
                exposureScore = 75f,
                overexposedRatio = 0.01f,
                underexposedRatio = 0.02f,
                resolutionScore = 90f,
                qualityScore = 78f + (i % 15),
                qualityReasonCode = PerceptualHashAndQuality.REASON_BALANCED,
                updatedAtEpochMs = 1L
            )
        }

        // 1. 10,000-photo Image-to-Image Search Latency
        val simEngine = ImageSimilaritySearchEngine(mapper)
        val simResp = simEngine.searchByVector(
            referencePhoto = photos[100],
            referenceVector = embMap.getValue("ms:100").vector,
            referenceWasEncodedOnDemand = false,
            accessiblePhotos = photos,
            embeddingsByRef = embMap,
            visualFeaturesByRef = visMap,
            limit = 20
        )
        assertEquals("ms:9990", simResp.hits.first().photo.stableRef)

        // 2. 10,000-photo Smart Categorization Throughput
        val catEngine = SmartCategoryEngine(zoneIdProvider = { zone })
        val mockProtos = SmartPhotoCategory.entries.associateWith { cat ->
            VectorMath.l2Normalize(FloatArray(dim) { d -> if (d == cat.ordinal) 1f else 0f })
        }
        val tCat0 = System.nanoTime()
        var catHits = 0
        for (p in photos) {
            if (catEngine.classifyPhoto(p, embMap.getValue(p.stableRef), mockProtos).isNotEmpty()) catHits++
        }
        val cat10kMs = (System.nanoTime() - tCat0) / 1_000_000L

        // 3. 10,000-photo Multi-Index Clustering & Duplicate Detection Latency (NO O(N^2)!)
        val tCluster0 = System.nanoTime()
        val clusterEngine = PhotoClusteringAndDuplicateEngine(mapper)
        val groups = clusterEngine.buildClusters(
            accessiblePhotos = photos,
            embeddingsByRef = embMap,
            visualFeaturesByRef = visMap,
            modelId = "siglip2",
            modelVersion = "1.0",
            contentSha256Provider = { p ->
                val num = p.stableRef.removePrefix("ms:").toInt()
                val key = if (num in 9980 until 9990) num - 9980 else num
                sha256Hex("exact-file-$key".toByteArray())
            }
        )
        val clusterMs = (System.nanoTime() - tCluster0) / 1_000_000L

        val exactCount = groups.count { it.tier == PhotoClusterTier.EXACT_DUPLICATE }
        val nearCount = groups.count { it.tier == PhotoClusterTier.NEAR_DUPLICATE }
        val rt = Runtime.getRuntime()
        val usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)

        println("SCALE_10000_BENCH img2imgMs=${simResp.searchLatencyMs} cat10kMs=$cat10kMs clusterMs=$clusterMs exactGroups=$exactCount nearGroups=$nearCount totalGroups=${groups.size} usedHeapMb=$usedHeapMb catHits=$catHits")
        assertEquals("All 10 planted exact duplicate groups must be found at 10,000 scale", 10, exactCount)
        assertEquals("All 10 planted near duplicate groups must be found at 10,000 scale", 10, nearCount)
        assertTrue("10,000-photo clustering must finish well under 5 seconds (was ${clusterMs}ms)", clusterMs < 5_000L)
        assertTrue("10,000-photo image-to-image search must finish under 1 second (was ${simResp.searchLatencyMs}ms)", simResp.searchLatencyMs < 1_000L)
    }

    // =========================================================================
    // Pure-Kotlin P6 PPM Reader & Pixel Transforms (Zero java.awt dependency!)
    // =========================================================================

    private fun resolveLocalSigLip2Dir(): File? = listOf(
        File(".dev-env/models/siglip2-base-patch16-224-int8"),
        File("../../../.dev-env/models/siglip2-base-patch16-224-int8"),
        File("/Users/godblack/Desktop/phone-agent-app/.dev-env/models/siglip2-base-patch16-224-int8")
    ).firstOrNull { dir ->
        File(dir, OnnxSigLip2Embedder.VISION_FILE_NAME).isFile &&
            File(dir, OnnxSigLip2Embedder.TEXT_FILE_NAME).isFile &&
            File(dir, OnnxSigLip2Embedder.TOKENIZER_FILE_NAME).isFile
    }

    private fun resolveRealImageDir(): File? = listOf(
        File(".dev-env/test-images/gallery03"),
        File("../../../.dev-env/test-images/gallery03"),
        File("/Users/godblack/Desktop/phone-agent-app/.dev-env/test-images/gallery03")
    ).firstOrNull { it.isDirectory && File(it, "landscape_mountain_1.ppm").isFile }

    private fun loadRealPhotoPpm(baseName: String): RawRgbImage {
        val dir = resolveRealImageDir()
        val file = dir?.let { File(it, "$baseName.ppm") }?.takeIf { it.isFile }
        if (file != null) {
            return readP6Ppm(file)
        }
        // Fallback deterministic textured image
        val w = 224; val h = 224
        val px = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val v = if (((x / 8) + (y / 8)) % 2 == 0) 210 else 65
            (v shl 16) or (v shl 8) or v
        }
        return RawRgbImage(w, h, px)
    }

    private fun readP6Ppm(file: File): RawRgbImage {
        BufferedInputStream(FileInputStream(file)).use { input ->
            fun readToken(): String {
                val sb = StringBuilder()
                var b = input.read()
                while (b != -1 && (b <= 32)) b = input.read()
                while (b > 32) {
                    sb.append(b.toChar())
                    b = input.read()
                }
                return sb.toString()
            }
            val magic = readToken()
            require(magic == "P6") { "Expected P6 PPM, got $magic" }
            val w = readToken().toInt()
            val h = readToken().toInt()
            val maxVal = readToken().toInt()
            require(maxVal == 255) { "Unsupported maxVal $maxVal" }
            val rgb = ByteArray(w * h * 3)
            var off = 0
            while (off < rgb.size) {
                val n = input.read(rgb, off, rgb.size - off)
                if (n <= 0) break
                off += n
            }
            val argb = IntArray(w * h)
            for (i in 0 until w * h) {
                val r = rgb[i * 3].toInt() and 0xFF
                val g = rgb[i * 3 + 1].toInt() and 0xFF
                val b = rgb[i * 3 + 2].toInt() and 0xFF
                argb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            return RawRgbImage(w, h, argb)
        }
    }

    private fun adjustBrightness(src: RawRgbImage, delta: Int): RawRgbImage {
        val out = IntArray(src.argb.size) { i ->
            val p = src.argb[i]
            val r = (((p ushr 16) and 0xFF) + delta).coerceIn(0, 255)
            val g = (((p ushr 8) and 0xFF) + delta).coerceIn(0, 255)
            val b = ((p and 0xFF) + delta).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return RawRgbImage(src.width, src.height, out)
    }

    private fun boxBlur(src: RawRgbImage, radius: Int): RawRgbImage {
        val w = src.width; val h = src.height
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0; var cnt = 0
                val y0 = (y - radius).coerceAtLeast(0)
                val y1 = (y + radius).coerceAtMost(h - 1)
                val x0 = (x - radius).coerceAtLeast(0)
                val x1 = (x + radius).coerceAtMost(w - 1)
                for (yy in y0..y1) {
                    val row = yy * w
                    for (xx in x0..x1) {
                        val p = src.argb[row + xx]
                        sr += (p ushr 16) and 0xFF
                        sg += (p ushr 8) and 0xFF
                        sb += p and 0xFF
                        cnt++
                    }
                }
                out[y * w + x] = (0xFF shl 24) or ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt)
            }
        }
        return RawRgbImage(w, h, out)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
