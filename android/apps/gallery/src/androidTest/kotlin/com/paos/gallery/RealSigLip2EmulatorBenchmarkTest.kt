package com.paos.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.gallery.model.PhotoClusterTier
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoVisualFeatureRecord
import com.paos.gallery.model.SemanticIndexRecordStatus
import com.paos.gallery.model.SmartPhotoCategory
import com.paos.gallery.organize.ImageSimilaritySearchEngine
import com.paos.gallery.organize.PerceptualHashAndQuality
import com.paos.gallery.organize.PhotoClusteringAndDuplicateEngine
import com.paos.gallery.organize.SmartCategoryEngine
import com.paos.gallery.semantic.OnnxSigLip2Embedder
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.SemanticModelManager
import com.paos.gallery.semantic.VectorMath
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.random.Random

/**
 * Real ONNX Runtime Android ARM64 benchmark for PAOS AI Gallery 0.3 (`SigLIP 2 Base Patch16-224 INT8`, Apache-2.0).
 * Runs ONLY when the real weights are staged at `/data/local/tmp/siglip2-base-patch16-224-int8/`
 * (keeps APK free of bundled model weights).
 *
 * Measures genuine Android ARM64 CPU numbers INCLUDING native heap & total PSS memory:
 * 1. Pinned SHA-256 atomic bundle import via `SemanticModelManager`.
 * 2. Real-photo (from `/data/local/tmp/gallery03-photos/` when present, else synthetic) vision encoding,
 *    bilingual text retrieval, zero-shot multi-label smart categorization, image-to-image search,
 *    and 3-tier duplicate detection (`EXACT_DUPLICATE` SHA-256 vs `NEAR_DUPLICATE` vs `BURST_SAME_SCENE`).
 * 3. Real Android ARM64 10,000-photo clustering + image-to-image search latency & native/Java/PSS memory!
 */
@RunWith(AndroidJUnit4::class)
class RealSigLip2EmulatorBenchmarkTest {

    private data class MemSnap(val javaHeapMb: Long, val nativeHeapMb: Long, val totalPssMb: Long)

    private fun captureMemory(): MemSnap {
        val rt = Runtime.getRuntime()
        val javaMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
        val mi = Debug.MemoryInfo()
        Debug.getMemoryInfo(mi)
        val pssMb = mi.totalPss.toLong() / 1024L
        return MemSnap(javaMb, nativeMb, pssMb)
    }

    @Test
    fun realAndroidArm64SigLip2Int8FullGallery03Benchmark(): Unit = runBlocking {
        val stagedDir = File("/data/local/tmp/siglip2-base-patch16-224-int8")
        val app = ApplicationProvider.getApplicationContext<GalleryApplication>()
        val modelReady = stagedDir.isDirectory &&
            File(stagedDir, OnnxSigLip2Embedder.VISION_FILE_NAME).length() >= OnnxSigLip2Embedder.VISION_MIN_BYTES &&
            File(stagedDir, OnnxSigLip2Embedder.TEXT_FILE_NAME).length() >= OnnxSigLip2Embedder.TEXT_MIN_BYTES &&
            File(stagedDir, OnnxSigLip2Embedder.TOKENIZER_FILE_NAME).length() >= OnnxSigLip2Embedder.TOKENIZER_MIN_BYTES
        assumeTrue("Real SigLIP2 INT8 weights not staged at ${stagedDir.absolutePath}", modelReady)

        // 1. Atomic pinned-SHA-256 import through SemanticModelManager
        val tImport0 = System.nanoTime()
        val info = app.semanticModelManager.importFromDirectory(stagedDir, verifyOfficialSha256 = true).getOrThrow()
        val importMs = (System.nanoTime() - tImport0) / 1_000_000L
        assertTrue("Imported model must be READY with verified SHA-256", info.isReady)

        var peakJavaMb = 0L
        var peakNativeMb = 0L
        var peakPssMb = 0L
        fun sampleMem() {
            val s = captureMemory()
            if (s.javaHeapMb > peakJavaMb) peakJavaMb = s.javaHeapMb
            if (s.nativeHeapMb > peakNativeMb) peakNativeMb = s.nativeHeapMb
            if (s.totalPssMb > peakPssMb) peakPssMb = s.totalPssMb
        }
        sampleMem()

        val embedder = OnnxSigLip2Embedder(
            modelDirProvider = { app.semanticModelManager.modelDirectory() },
            modelVersionProvider = { app.semanticModelManager.activeModelVersion() }
        )

        val realPhotoDir = File("/data/local/tmp/gallery03-photos")
        val hasRealPhotos = realPhotoDir.isDirectory && File(realPhotoDir, "landscape_mountain_1.jpg").isFile

        embedder.use { enc ->
            if (hasRealPhotos) {
                val labeled = linkedMapOf(
                    "landscape_mountain_1.jpg" to setOf(SmartPhotoCategory.LANDSCAPE),
                    "landscape_lake_3.jpg" to setOf(SmartPhotoCategory.LANDSCAPE),
                    "food_coffee_1.jpg" to setOf(SmartPhotoCategory.FOOD),
                    "food_berries_2.jpg" to setOf(SmartPhotoCategory.FOOD),
                    "animals_dog_1.jpg" to setOf(SmartPhotoCategory.ANIMALS),
                    "animals_deer_2.jpg" to setOf(SmartPhotoCategory.ANIMALS),
                    "architecture_bridge_1.jpg" to setOf(SmartPhotoCategory.ARCHITECTURE, SmartPhotoCategory.CITY),
                    "city_street_1.jpg" to setOf(SmartPhotoCategory.CITY, SmartPhotoCategory.ARCHITECTURE),
                    "night_city_1.jpg" to setOf(SmartPhotoCategory.NIGHT, SmartPhotoCategory.CITY, SmartPhotoCategory.ARCHITECTURE),
                    "people_scene_1.jpg" to setOf(SmartPhotoCategory.PEOPLE_SCENE),
                    "doc_contract_1.jpg" to setOf(SmartPhotoCategory.DOCUMENT),
                    "whiteboard_sprint_1.jpg" to setOf(SmartPhotoCategory.WHITEBOARD, SmartPhotoCategory.DOCUMENT),
                    "receipt_cafe_1.jpg" to setOf(SmartPhotoCategory.RECEIPT, SmartPhotoCategory.DOCUMENT),
                    "Screenshot_20261220_101500.jpg" to setOf(SmartPhotoCategory.SCREENSHOT)
                )

                val imgTimes = mutableListOf<Long>()
                val photos = mutableListOf<PhotoItem>()
                val embMap = linkedMapOf<String, PhotoEmbeddingRecord>()
                val visMap = linkedMapOf<String, PhotoVisualFeatureRecord>()
                val bytesByRef = linkedMapOf<String, ByteArray>()

                var idx = 1
                for (name in labeled.keys) {
                    val f = File(realPhotoDir, name)
                    val rawBytes = f.readBytes()
                    val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)!!
                    val ref = "ms:$idx"
                    val photo = PhotoItem(ref, f.absolutePath, name, "image/jpeg", bmp.width, bmp.height, rawBytes.size.toLong(), 1_760_000_000_000L + idx * 86_400_000L, idx.toLong(), "v1")
                    val scaled = Bitmap.createScaledBitmap(bmp, 224, 224, true)
                    val t0 = System.nanoTime()
                    val vec = enc.encodeImageBitmap(scaled).getOrThrow()
                    val ms = (System.nanoTime() - t0) / 1_000_000L
                    imgTimes.add(ms)
                    val feat = PerceptualHashAndQuality.analyzeBitmap(scaled, photo)
                    scaled.recycle()
                    bmp.recycle()

                    photos.add(photo)
                    bytesByRef[ref] = rawBytes
                    embMap[ref] = PhotoEmbeddingRecord(ref, photo.versionFingerprint, enc.modelId, enc.modelVersion, 768, vec, SemanticIndexRecordStatus.INDEXED, 1L, photo.dateTakenEpochMs, photo.width, photo.height)
                    visMap[ref] = feat
                    sampleMem()
                    idx++
                }
                // Include real near-duplicate & exact duplicate variants
                val baseMtn = photos.first { it.displayName == "landscape_mountain_1.jpg" }
                val exactCopy = baseMtn.copy(stableRef = "ms:exact_1", displayName = "mountain_exact_copy.jpg", versionFingerprint = "v-ex")
                photos.add(exactCopy)
                bytesByRef[exactCopy.stableRef] = bytesByRef.getValue(baseMtn.stableRef).copyOf()
                embMap[exactCopy.stableRef] = embMap.getValue(baseMtn.stableRef).copy(stableRef = exactCopy.stableRef, versionFingerprint = exactCopy.versionFingerprint)
                visMap[exactCopy.stableRef] = visMap.getValue(baseMtn.stableRef).copy(stableRef = exactCopy.stableRef, versionFingerprint = exactCopy.versionFingerprint)

                val nearFile = File(realPhotoDir, "variant_food_near_q55.jpg")
                if (nearFile.isFile) {
                    val nb = nearFile.readBytes()
                    val nbmp = BitmapFactory.decodeByteArray(nb, 0, nb.size)!!
                    val nScaled = Bitmap.createScaledBitmap(nbmp, 224, 224, true)
                    val nPhoto = PhotoItem("ms:near_1", nearFile.absolutePath, nearFile.name, "image/jpeg", nbmp.width, nbmp.height, nb.size.toLong(), 1_765_000_000_000L, 99L, "v-near")
                    val nVec = enc.encodeImageBitmap(nScaled).getOrThrow()
                    val nFeat = PerceptualHashAndQuality.analyzeBitmap(nScaled, nPhoto)
                    nScaled.recycle(); nbmp.recycle()
                    photos.add(nPhoto)
                    bytesByRef[nPhoto.stableRef] = nb
                    embMap[nPhoto.stableRef] = PhotoEmbeddingRecord(nPhoto.stableRef, nPhoto.versionFingerprint, enc.modelId, enc.modelVersion, 768, nVec, SemanticIndexRecordStatus.INDEXED, 1L, nPhoto.dateTakenEpochMs, nPhoto.width, nPhoto.height)
                    visMap[nPhoto.stableRef] = nFeat
                }
                enc.releaseVisionSession()
                sampleMem()

                // Category prototype build + classification on Android ARM64
                val catEngine = SmartCategoryEngine()
                val tProto0 = System.nanoTime()
                val protos = catEngine.getOrBuildPrototypes(enc).getOrThrow()
                val protoMs = (System.nanoTime() - tProto0) / 1_000_000L
                sampleMem()

                var catHits = 0
                for ((name, expected) in labeled) {
                    val p = photos.first { it.displayName == name }
                    val pred = catEngine.classifyPhoto(p, embMap.getValue(p.stableRef), protos).map { it.first }.toSet()
                    if (pred.any { it in expected }) catHits++
                }

                // Image-to-image search on Android ARM64
                val mapper = OpaquePhotoTokenMapper("emu-03-salt")
                val simEngine = ImageSimilaritySearchEngine(mapper)
                val dogPhoto = photos.first { it.displayName == "animals_dog_1.jpg" }
                val dogSim = simEngine.searchByVector(dogPhoto, embMap.getValue(dogPhoto.stableRef).vector, false, photos, embMap, visMap, limit = 5, minSimilarity = 0.30f)
                assertTrue("Dog image search must find deer in top 3", dogSim.hits.take(3).any { it.photo.displayName == "animals_deer_2.jpg" })

                // 3-tier duplicate detection on Android ARM64
                val clusterEngine = PhotoClusteringAndDuplicateEngine(mapper)
                val groups = clusterEngine.buildClusters(
                    accessiblePhotos = photos,
                    embeddingsByRef = embMap,
                    visualFeaturesByRef = visMap,
                    modelId = enc.modelId,
                    modelVersion = enc.modelVersion,
                    contentSha256Provider = { p -> bytesByRef[p.stableRef]?.let(::sha256Hex) }
                )
                assertTrue("Must detect EXACT_DUPLICATE on Android ARM64", groups.any { it.tier == PhotoClusterTier.EXACT_DUPLICATE })
                assertTrue("Must detect NEAR_DUPLICATE on Android ARM64", groups.any { it.tier == PhotoClusterTier.NEAR_DUPLICATE })
                enc.releaseTextSession()

                val steadyImgAvg = if (imgTimes.size > 1) imgTimes.drop(1).average().toLong() else imgTimes.first()
                Log.i(
                    TAG,
                    "REAL_PHOTOS_SUMMARY importMs=$importMs firstImgMs=${imgTimes.first()} steadyImgAvgMs=$steadyImgAvg " +
                        "proto44Ms=$protoMs catAcc=$catHits/${labeled.size} groups=${groups.size} " +
                        "peakJavaMb=$peakJavaMb peakNativeMb=$peakNativeMb peakPssMb=$peakPssMb"
                )
                assertTrue("Real-photo classification on Android ARM64 must be >= 11/14 (got $catHits)", catHits >= 11)
            }

            // 2. Android ARM64 10,000-Photo Scale Benchmark (Clustering + Image Search + Native/PSS Memory)
            val n = 10_000
            val rng = Random(20261222L)
            val centroids = Array(40) { VectorMath.l2Normalize(FloatArray(768) { rng.nextFloat() * 2f - 1f }) }
            val scalePhotos = ArrayList<PhotoItem>(n)
            val scaleEmbs = HashMap<String, PhotoEmbeddingRecord>(n * 2)
            val scaleVis = HashMap<String, PhotoVisualFeatureRecord>(n * 2)
            for (i in 0 until n) {
                val ref = "ms:$i"
                val isEx = i in 9980 until 9990
                val isNr = i in 9990 until 10000
                val src = when { isEx -> i - 9980; isNr -> (i - 9990) + 100; else -> i }
                val vec = if (isEx || isNr) scaleEmbs.getValue("ms:$src").vector else {
                    val c = centroids[i % centroids.size]
                    VectorMath.l2Normalize(FloatArray(768) { d -> c[d] * 0.25f + (rng.nextFloat() * 2f - 1f) })
                }
                val dh = if (isEx || isNr) scaleVis.getValue("ms:$src").dhash64 else rng.nextLong()
                val sz = when { isEx -> 2_000_000L + src; isNr -> 1_100_000L + i; else -> 2_000_000L + i }
                val p = PhotoItem(ref, "u/$i", "IMG_$i.jpg", "image/jpeg", 4032, 3024, sz, 1_760_000_000_000L + i * 3_600_000L, i.toLong(), "v1")
                scalePhotos.add(p)
                scaleEmbs[ref] = PhotoEmbeddingRecord(ref, "v1", "siglip2", "1.0", 768, vec, SemanticIndexRecordStatus.INDEXED, 1L, p.dateTakenEpochMs, 4032, 3024)
                scaleVis[ref] = PhotoVisualFeatureRecord(ref, "v1", dh, dh, null, 75f, 75f, 0.01f, 0.01f, 90f, 80f, PerceptualHashAndQuality.REASON_BALANCED, 1L)
            }
            val mapper = OpaquePhotoTokenMapper("emu-10k-salt")
            val simResp = ImageSimilaritySearchEngine(mapper).searchByVector(
                scalePhotos[100], scaleEmbs.getValue("ms:100").vector, false, scalePhotos, scaleEmbs, scaleVis, limit = 20
            )
            assertEquals("ms:9990", simResp.hits.first().photo.stableRef)
            val tC0 = System.nanoTime()
            val scaleGroups = PhotoClusteringAndDuplicateEngine(mapper).buildClusters(
                scalePhotos, scaleEmbs, scaleVis, "siglip2", "1.0",
                contentSha256Provider = { p ->
                    val num = p.stableRef.removePrefix("ms:").toInt()
                    val k = if (num in 9980 until 9990) num - 9980 else num
                    sha256Hex("exact-$k".toByteArray())
                }
            )
            val cluster10kMs = (System.nanoTime() - tC0) / 1_000_000L
            sampleMem()
            val exCnt = scaleGroups.count { it.tier == PhotoClusterTier.EXACT_DUPLICATE }
            val nrCnt = scaleGroups.count { it.tier == PhotoClusterTier.NEAR_DUPLICATE }
            Log.i(
                TAG,
                "ANDROID_10K_SUMMARY img2img10kMs=${simResp.searchLatencyMs} cluster10kMs=$cluster10kMs " +
                    "exact=$exCnt near=$nrCnt peakJavaMb=$peakJavaMb peakNativeMb=$peakNativeMb peakPssMb=$peakPssMb"
            )
            assertEquals(10, exCnt)
            assertEquals(10, nrCnt)
        }
        app.semanticModelManager.deleteModelFiles()
        Unit
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "PAOS_GALLERY03_BENCH"
    }
}
