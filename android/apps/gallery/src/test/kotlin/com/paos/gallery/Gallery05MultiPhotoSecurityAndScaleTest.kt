package com.paos.gallery

import com.paos.gallery.ai.CancelSignal
import com.paos.gallery.ai.CloudApiHttpException
import com.paos.gallery.ai.GalleryConnectionTestResult
import com.paos.gallery.ai.GalleryVisionProtocol
import com.paos.gallery.ai.GalleryVisionProvider
import com.paos.gallery.ai.GalleryVisionRawResponse
import com.paos.gallery.ai.GalleryVisionRequest
import com.paos.gallery.ai.MultiPhotoExecutionResult
import com.paos.gallery.ai.MultiPhotoSynthesisRequest
import com.paos.gallery.ai.MultiPhotoVisionEngine
import com.paos.gallery.ai.MultiPhotoVisionRequest
import com.paos.gallery.ai.PersistedMultiPhotoItemSnapshot
import com.paos.gallery.model.GalleryModelCredentials
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.MultiPhotoExecutionStrategy
import com.paos.gallery.model.MultiPhotoSourceRef
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoVisualFeatureRecord
import com.paos.gallery.model.SemanticIndexRecordStatus
import com.paos.gallery.organize.PhotoClusteringAndDuplicateEngine
import com.paos.gallery.semantic.HybridPhotoSearchEngine
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.VectorMath
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * PAOS AI Gallery 0.5 — Section 2 Multi-Photo Security/Cache Isolation & Section 7 10,000-Photo Scale Tests.
 */
class Gallery05MultiPhotoSecurityAndScaleTest {

    private val mapper = OpaquePhotoTokenMapper("gallery05-unit-salt")
    private val credsA = GalleryModelCredentials("https://mock.example/v1", "vision-v4", "sk-test-1234567890", 30)
    private val credsB = GalleryModelCredentials("https://mock.example/v1", "vision-v5", "sk-test-1234567890", 30)

    private fun makePhoto(id: Int, sizeBytes: Long = 200_000L, ts: Long = 1_765_000_000_000L + id * 1000L) = PhotoItem(
        stableRef = "mediastore:$id",
        contentUri = "content://media/external/images/media/$id",
        displayName = "IMG_$id.jpg",
        mimeType = "image/jpeg",
        width = 1200,
        height = 900,
        sizeBytes = sizeBytes,
        dateTakenEpochMs = ts,
        dateModifiedEpochSec = ts / 1000L,
        versionFingerprint = "$sizeBytes|${ts / 1000L}|1200x900|1"
    )

    @Test
    fun g1_midBatchAuthorizationRevocationImmediatelyStopsUploadsAndSynthesis(): Unit = runBlocking {
        val photos = (1..3).map { makePhoto(it) }
        val authorized = AtomicBoolean(true)
        val uploadCount = AtomicInteger(0)
        val synthCount = AtomicInteger(0)

        val provider = object : GalleryVisionProvider {
            override fun analyzeMultiplePhotos(request: MultiPhotoVisionRequest, cancelSignal: CancelSignal) =
                Result.failure<GalleryVisionRawResponse>(CloudApiHttpException(413, "Use batch"))

            override fun analyzePhoto(request: GalleryVisionRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                val c = uploadCount.incrementAndGet()
                // Revoke authorization IMMEDIATELY after photo #1 finishes!
                if (c == 1) authorized.set(false)
                val raw = """{"description":"Photo $c","scene":"doc","objects":["page"],"ocrText":"Text $c","tags":["doc"],"uncertainty":"","fields":[{"item":"Item $c"}]}"""
                return Result.success(GalleryVisionRawResponse(raw, 200, 5, 10, "mock"))
            }

            override fun synthesizeMultiPhotoAnalyses(request: MultiPhotoSynthesisRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                synthCount.incrementAndGet()
                return Result.failure(IllegalStateException("Synthesis MUST NEVER run after revocation!"))
            }

            override fun testConnection(credentials: GalleryModelCredentials, cancelSignal: CancelSignal) =
                GalleryConnectionTestResult(true, 200, 5, "OK")
        }

        val engine = MultiPhotoVisionEngine(provider)
        val res = engine.execute(
            sessionId = "revoke-mid",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT,
            userQuestion = "Extract",
            credentials = credsA,
            existingItems = emptyMap(),
            encodePhoto = { _, _, _ -> Result.success(ByteArray(512)) },
            stillAuthorized = { authorized.get() },
            cancelSignal = CancelSignal()
        )
        assertTrue("Revocation mid-batch must return Failed(cancelled=true)", res is MultiPhotoExecutionResult.Failed && res.cancelled)
        assertEquals("Only photo #1 should have uploaded before revocation stopped #2 and #3!", 1, uploadCount.get())
        assertEquals("Synthesis must NOT run after revocation!", 0, synthCount.get())
    }

    @Test
    fun g2_nativeMultiImageNeverContaminatesPerPhotoCacheAndCacheRespectsGoalAndModel(): Unit = runBlocking {
        val photos = (1..2).map { makePhoto(it) }
        val uploads = AtomicInteger(0)
        val persisted = linkedMapOf<String, PersistedMultiPhotoItemSnapshot>()

        val nativeProvider = object : GalleryVisionProvider {
            override fun analyzeMultiplePhotos(request: MultiPhotoVisionRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                uploads.incrementAndGet()
                val raw = """{"description":"Merged OCR secret from photo 1 and photo 2","scene":"doc","objects":["page"],"ocrText":"MERGED_ONLY_SECRET_TEXT","tags":["doc"],"uncertainty":"","conflicts":[],"fields":[{"item":"P1 item","sourcePhotoIndex":1},{"item":"P2 item","sourcePhotoIndex":2}]}"""
                return Result.success(GalleryVisionRawResponse(raw, 200, 5, 10, "vision-v4"))
            }

            override fun analyzePhoto(request: GalleryVisionRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                uploads.incrementAndGet()
                val raw = """{"description":"Independent single","scene":"doc","objects":["page"],"ocrText":"SINGLE_OCR","tags":["doc"],"uncertainty":"","fields":[{"item":"Single item"}]}"""
                return Result.success(GalleryVisionRawResponse(raw, 200, 5, 10, "vision-v4"))
            }

            override fun synthesizeMultiPhotoAnalyses(request: MultiPhotoSynthesisRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                val raw = """{"description":"Synthesized","scene":"doc","objects":["page"],"ocrText":"S1 S2","tags":["doc"],"uncertainty":"","conflicts":[],"fields":[{"item":"Item 1","sourcePhotoIndex":1},{"item":"Item 2","sourcePhotoIndex":2}]}"""
                return Result.success(GalleryVisionRawResponse(raw, 200, 5, 10, "vision-v4"))
            }

            override fun testConnection(credentials: GalleryModelCredentials, cancelSignal: CancelSignal) =
                GalleryConnectionTestResult(true, 200, 5, "OK")
        }

        val engine = MultiPhotoVisionEngine(nativeProvider)

        // 1) NATIVE_MULTI_IMAGE must NOT copy merged OCR/description into individual photo cache!
        val rNative = engine.execute(
            sessionId = "s-native",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT,
            userQuestion = null,
            credentials = credsA,
            existingItems = persisted,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(512)) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal(),
            onItemChanged = { out ->
                persisted[out.stableRef] = PersistedMultiPhotoItemSnapshot(
                    out.stableRef, out.versionFingerprint, out.status, out.perPhotoSourceId, out.perPhotoVersion,
                    out.resultJson, out.errorMessage, out.extractionScope, out.goal, out.modelFingerprint, out.questionHash
                )
            }
        )
        assertTrue(rNative is MultiPhotoExecutionResult.Success)
        for (p in photos) {
            val snap = persisted[p.stableRef]!!
            assertEquals(MultiPhotoVisionEngine.SCOPE_MERGED_ONLY, snap.extractionScope)
            assertNull("Native multi-image MUST NOT write merged OCR/description into per-photo resultJson!", snap.resultJson)
        }

        // 2) Independent BATCH_AND_SYNTHESIZE stores true independent per-photo cache bound to (goal, modelFingerprint)
        persisted.clear()
        uploads.set(0)
        val rBatch1 = engine.execute(
            sessionId = "s-batch",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT,
            userQuestion = null,
            credentials = credsA,
            existingItems = persisted,
            forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(512)) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal(),
            onItemChanged = { out ->
                persisted[out.stableRef] = PersistedMultiPhotoItemSnapshot(
                    out.stableRef, out.versionFingerprint, out.status, out.perPhotoSourceId, out.perPhotoVersion,
                    out.resultJson, out.errorMessage, out.extractionScope, out.goal, out.modelFingerprint, out.questionHash
                )
            }
        )
        assertTrue(rBatch1 is MultiPhotoExecutionResult.Success)
        assertEquals(2, uploads.get())

        // 3) Switching Goal (EXTRACT -> READ) MUST invalidate cache reuse!
        uploads.set(0)
        val rDiffGoal = engine.execute(
            sessionId = "s-batch",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.READ,
            userQuestion = null,
            credentials = credsA,
            existingItems = persisted,
            forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(512)) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal()
        )
        assertTrue(rDiffGoal is MultiPhotoExecutionResult.Success)
        assertEquals("Different goal must NOT reuse cached extractions!", 0, (rDiffGoal as MultiPhotoExecutionResult.Success).parsed.telemetry?.reusedCompletedPhotos)
        assertEquals(2, uploads.get())

        // 4) Switching Model (vision-v4 -> vision-v5) MUST invalidate cache reuse!
        uploads.set(0)
        val rDiffModel = engine.execute(
            sessionId = "s-batch",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT,
            userQuestion = null,
            credentials = credsB,
            existingItems = persisted,
            forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(512)) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal()
        )
        assertTrue(rDiffModel is MultiPhotoExecutionResult.Success)
        assertEquals("Different model config must NOT reuse cached extractions!", 0, (rDiffModel as MultiPhotoExecutionResult.Success).parsed.telemetry?.reusedCompletedPhotos)
        assertEquals(2, uploads.get())

        // 5) Same (version, goal, model) DOES reuse cleanly with 0 image uploads!
        uploads.set(0)
        val rSame = engine.execute(
            sessionId = "s-batch",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT,
            userQuestion = null,
            credentials = credsA,
            existingItems = persisted,
            forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(512)) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal()
        )
        assertTrue(rSame is MultiPhotoExecutionResult.Success)
        assertEquals(2, (rSame as MultiPhotoExecutionResult.Success).parsed.telemetry?.reusedCompletedPhotos)
        assertEquals(0, uploads.get())
    }

    @Test
    fun g3_protocolParseMultiEmitsExplicitStableItemIdPerField() {
        val sources = listOf(
            MultiPhotoSourceRef(1, "mediastore:1", mapper.toOpaqueId("mediastore:1"), "s1", 1, "v1")
        )
        val raw = """{"description":"Meeting","scene":"office","objects":[],"ocrText":"Meeting","tags":[],"uncertainty":"","conflicts":[],"fields":[{"item":"Kickoff","date":"2026-12-28","time":"10:00","zone":"Asia/Shanghai","sourcePhotoIndex":1}]}"""
        val parsed = GalleryVisionProtocol.parseMulti(raw, sources)
        val itemId = parsed.fields.single().itemId
        assertNotNull("Every parsed visual item must carry an explicit itemId", itemId)
        assertTrue(itemId!!.startsWith("vis_"))
        val aapJson = parsed.toAapVisionResultJson(1, allowCrossAppWrites = true)
        val jsonItemId = aapJson["fields"]!!.jsonArray.single().jsonObject["itemId"]?.jsonPrimitive?.content
        assertEquals(itemId, jsonItemId)
    }

    @Test
    fun g4_tenThousandPhotoSearchAndClusteringScaleBenchmark(): Unit = runBlocking {
        val count = 10_000
        val rng = Random(202605L)
        val baseTs = 1_760_000_000_000L
        val photos = ArrayList<PhotoItem>(count)
        val embeddings = HashMap<String, PhotoEmbeddingRecord>(count * 2)
        val visuals = HashMap<String, PhotoVisualFeatureRecord>(count * 2)

        val targetVec = FloatArray(768) { if (it < 32) 1f else 0f }.let(VectorMath::l2Normalize)

        for (i in 0 until count) {
            val p = makePhoto(i, sizeBytes = 150_000L + (i % 900) * 100L, ts = baseTs + i * 60_000L)
            photos.add(p)
            val vec = if (i < 5) {
                targetVec
            } else {
                val v = FloatArray(768)
                v[32 + (i % 700)] = 1f
                v[32 + ((i * 7) % 700)] = 0.5f
                VectorMath.l2Normalize(v)
            }
            embeddings[p.stableRef] = PhotoEmbeddingRecord(
                p.stableRef, p.versionFingerprint, "siglip2", "1.0", 768, vec,
                SemanticIndexRecordStatus.INDEXED, baseTs, p.dateTakenEpochMs, p.width, p.height
            )
            val h = rng.nextLong()
            visuals[p.stableRef] = PhotoVisualFeatureRecord(
                p.stableRef, p.versionFingerprint, h, rng.nextLong(), null,
                0.8f, 0.8f, 0f, 0f, 0.8f, 0.8f, "BALANCED", baseTs
            )
        }

        // 1) 10,000-photo Hybrid Semantic Search
        val searchEngine = HybridPhotoSearchEngine(mapper)
        val tSearchStart = System.currentTimeMillis()
        val searchRes = searchEngine.search(
            rawQuery = "snow mountain",
            accessiblePhotos = photos,
            embeddingsByRef = embeddings,
            analysesByRef = emptyMap(),
            queryVector = targetVec,
            limit = 10
        )
        val searchMs = System.currentTimeMillis() - tSearchStart
        assertEquals(5, searchRes.hits.count { it.photo.stableRef in setOf("mediastore:0", "mediastore:1", "mediastore:2", "mediastore:3", "mediastore:4") })
        assertTrue("10k semantic search should finish well under 2000ms (actual=${searchMs}ms)", searchMs < 2000L)

        // 2) 10,000-photo Scalable Clustering
        val clusterEngine = PhotoClusteringAndDuplicateEngine(mapper)
        val tClusterStart = System.currentTimeMillis()
        val groups = clusterEngine.buildClusters(photos, embeddings, visuals, "siglip2", "1.0", contentSha256Provider = { null })
        val clusterMs = System.currentTimeMillis() - tClusterStart
        assertFalse("Should find cluster for the 5 identical-scene photos", groups.isEmpty())
        assertTrue("10k clustering should finish well under 5000ms (actual=${clusterMs}ms)", clusterMs < 5000L)
    }
}
