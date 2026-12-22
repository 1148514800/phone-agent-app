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
import com.paos.gallery.ai.OpenAiGalleryVisionProvider
import com.paos.gallery.ai.PersistedMultiPhotoItemSnapshot
import com.paos.gallery.model.GalleryModelCredentials
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.MultiPhotoExecutionStrategy
import com.paos.gallery.model.MultiPhotoItemStatus
import com.paos.gallery.model.MultiPhotoSourceRef
import com.paos.gallery.model.PhotoClusterTier
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoVisualFeatureRecord
import com.paos.gallery.model.SemanticIndexRecordStatus
import com.paos.gallery.organize.PhotoClusteringAndDuplicateEngine
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.VectorMath
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.sin

/**
 * PAOS AI Gallery 0.4 — Unit Tests covering all Gallery 0.3 audit fixes & Gallery 0.4
 * Multi-Photo Protocol, Adaptive Strategy, Partial Retry, Single-Photo Re-analysis, Telemetry & HTTP client.
 */
class Gallery04MultiVisionAndAuditTest {

    private val mapper = OpaquePhotoTokenMapper("gallery04-unit-salt")
    private val creds = GalleryModelCredentials("https://mock.example/v1", "vision-v4", "sk-test-1234567890", 30)

    private fun makePhoto(
        id: Int,
        sizeBytes: Long = 200_000L,
        dateTakenMs: Long = 1_765_000_000_000L + id * 1000L,
        width: Int = 1200,
        height: Int = 900
    ) = PhotoItem(
        stableRef = "mediastore:$id",
        contentUri = "content://media/external/images/media/$id",
        displayName = "IMG_$id.jpg",
        mimeType = "image/jpeg",
        width = width,
        height = height,
        sizeBytes = sizeBytes,
        dateTakenEpochMs = dateTakenMs,
        dateModifiedEpochSec = dateTakenMs / 1000L,
        versionFingerprint = "$sizeBytes|${dateTakenMs / 1000L}|${width}x$height|1"
    )

    private fun angleVec(angleRad: Double, dim: Int = 16): FloatArray {
        val v = FloatArray(dim)
        v[0] = cos(angleRad).toFloat()
        v[1] = sin(angleRad).toFloat()
        return VectorMath.l2Normalize(v)
    }

    // -------------------------------------------------------------------------
    // Gallery 0.3 Audit Fixes
    // -------------------------------------------------------------------------

    @Test
    fun auditFix1_nearDuplicateAntiTransitiveChainingPreventsFalseMerge(): Unit = runBlocking {
        // Construct A, B, C where A~B (dHash=5, cos=0.985) and B~C (dHash=5, cos=0.985),
        // but A and C have dHash=10 (> 8) and lower cosine (0.94 < 0.965)!
        // A naive Union-Find would falsely put A, B, C into one NEAR_DUPLICATE group.
        val engine = PhotoClusteringAndDuplicateEngine(mapper)
        val pA = makePhoto(1, sizeBytes = 300_000L, dateTakenMs = 1_765_000_000_000L)
        val pB = makePhoto(2, sizeBytes = 310_000L, dateTakenMs = 1_765_000_005_000L)
        val pC = makePhoto(3, sizeBytes = 320_000L, dateTakenMs = 1_765_000_010_000L)

        // dHash bit patterns: A = 0, B = 7 bits (0x7F), C = 14 bits (0x3FFF -> 7 bits from B, 14 bits from A!)
        val vf = mapOf(
            pA.stableRef to PhotoVisualFeatureRecord(pA.stableRef, pA.versionFingerprint, 0L, 0L, null, 0.8f, 0.8f, 0f, 0f, 0.8f, 0.85f, "BALANCED", 1L),
            pB.stableRef to PhotoVisualFeatureRecord(pB.stableRef, pB.versionFingerprint, 0x7FL, 0x7FL, null, 0.8f, 0.8f, 0f, 0f, 0.8f, 0.90f, "BALANCED", 1L),
            pC.stableRef to PhotoVisualFeatureRecord(pC.stableRef, pC.versionFingerprint, 0x3FFFL, 0x3FFFL, null, 0.8f, 0.8f, 0f, 0f, 0.8f, 0.82f, "BALANCED", 1L)
        )
        // Angle step 0.25 rad -> cos(0.25) ~= 0.969 (A~B, B~C valid), cos(0.50) ~= 0.878 < 0.88 & dHam=14 > 12 (A!~C)!
        val emb = mapOf(
            pA.stableRef to PhotoEmbeddingRecord(pA.stableRef, pA.versionFingerprint, "m", "v1", 16, angleVec(0.0), SemanticIndexRecordStatus.INDEXED, 1L, pA.dateTakenEpochMs, pA.width, pA.height),
            pB.stableRef to PhotoEmbeddingRecord(pB.stableRef, pB.versionFingerprint, "m", "v1", 16, angleVec(0.25), SemanticIndexRecordStatus.INDEXED, 1L, pB.dateTakenEpochMs, pB.width, pB.height),
            pC.stableRef to PhotoEmbeddingRecord(pC.stableRef, pC.versionFingerprint, "m", "v1", 16, angleVec(0.50), SemanticIndexRecordStatus.INDEXED, 1L, pC.dateTakenEpochMs, pC.width, pC.height)
        )

        val groups = engine.buildClusters(listOf(pA, pB, pC), emb, vf, "m", "v1", contentSha256Provider = { null })
        val nearGroups = groups.filter { it.tier == PhotoClusterTier.NEAR_DUPLICATE }
        for (g in nearGroups) {
            val refs = g.members.map { it.stableRef }.toSet()
            assertFalse("A and C MUST NOT be transitively merged into one NEAR_DUPLICATE group!", pA.stableRef in refs && pC.stableRef in refs)
        }
    }

    @Test
    fun auditFix2_exactDuplicateRepLinksWithCompressedNearDuplicateWithoutDoubleCounting(): Unit = runBlocking {
        val engine = PhotoClusteringAndDuplicateEngine(mapper)
        val exact1 = makePhoto(10, sizeBytes = 500_000L, dateTakenMs = 1_765_000_000_000L)
        val exact2 = makePhoto(11, sizeBytes = 500_000L, dateTakenMs = 1_765_000_001_000L)
        val compressedNear = makePhoto(12, sizeBytes = 180_000L, dateTakenMs = 1_765_000_002_000L)

        val exactSha = "a".repeat(64)
        val compressedSha = "b".repeat(64)
        val vf = mapOf(
            exact1.stableRef to PhotoVisualFeatureRecord(exact1.stableRef, exact1.versionFingerprint, 0x1010L, 0x1010L, exactSha, 0.9f, 0.9f, 0f, 0f, 0.9f, 0.92f, "BALANCED", 1L),
            exact2.stableRef to PhotoVisualFeatureRecord(exact2.stableRef, exact2.versionFingerprint, 0x1010L, 0x1010L, exactSha, 0.9f, 0.9f, 0f, 0f, 0.9f, 0.90f, "BALANCED", 1L),
            compressedNear.stableRef to PhotoVisualFeatureRecord(compressedNear.stableRef, compressedNear.versionFingerprint, 0x1011L, 0x1011L, compressedSha, 0.8f, 0.8f, 0f, 0f, 0.7f, 0.78f, "BALANCED", 1L)
        )
        val sameVec = angleVec(0.5)
        val emb = listOf(exact1, exact2, compressedNear).associate { p ->
            p.stableRef to PhotoEmbeddingRecord(p.stableRef, p.versionFingerprint, "m", "v1", 16, sameVec, SemanticIndexRecordStatus.INDEXED, 1L, p.dateTakenEpochMs, p.width, p.height)
        }

        val groups = engine.buildClusters(listOf(exact1, exact2, compressedNear), emb, vf, "m", "v1", contentSha256Provider = { vf[it.stableRef]?.contentSha256 })
        val exactGroups = groups.filter { it.tier == PhotoClusterTier.EXACT_DUPLICATE }
        val nearGroups = groups.filter { it.tier == PhotoClusterTier.NEAR_DUPLICATE }

        assertEquals("Should detect 1 exact duplicate group", 1, exactGroups.size)
        assertEquals("Exact group should contain exact1 & exact2", 2, exactGroups.first().members.size)
        assertEquals("Should ALSO link exact rep with compressedNear in 1 near-duplicate group", 1, nearGroups.size)
        val nearRefs = nearGroups.first().members.map { it.stableRef }.toSet()
        assertTrue("compressedNear must be in near group", compressedNear.stableRef in nearRefs)
        assertEquals("Non-rep exact copy must NOT be double-counted in near group", 2, nearRefs.size)
    }

    @Test
    fun auditFix7_largeBurstSplitsChronologicallyInsteadOfDroppingPhotos(): Unit = runBlocking {
        val engine = PhotoClusteringAndDuplicateEngine(mapper)
        // 35 consecutive burst shots 2 seconds apart (exceeds MAX_GROUP_SIZE = 30 -> splits into 30 + 5!)
        val photos = (1..35).map { i -> makePhoto(100 + i, sizeBytes = 100_000L + i * 1000L, dateTakenMs = 1_765_000_000_000L + i * 2_000L) }
        val vec = angleVec(0.2)
        val emb = photos.associate { p ->
            p.stableRef to PhotoEmbeddingRecord(p.stableRef, p.versionFingerprint, "m", "v1", 16, vec, SemanticIndexRecordStatus.INDEXED, 1L, p.dateTakenEpochMs, p.width, p.height)
        }
        // dHam <= 16 (qualifies as BURST_SAME_SCENE with cos >= 0.82) while aHam > 10 (disqualifies NEAR_DUPLICATE)
        val vf = photos.mapIndexed { idx, p ->
            val h = (idx % 2).toLong() * 0xFFFFL // dHam = 0 or 16 (<= 22)
            val ah = ((idx + 17).toLong() * -7046029254386353131L) // aHam ~32 (> 10 -> not NEAR_DUPLICATE)
            p.stableRef to PhotoVisualFeatureRecord(p.stableRef, p.versionFingerprint, h, ah, null, 0.8f, 0.8f, 0f, 0f, 0.8f, 0.8f, "BALANCED", 1L)
        }.toMap()

        val groups = engine.buildClusters(photos, emb, vf, "m", "v1", contentSha256Provider = { null })
        val burstGroups = groups.filter { it.tier == PhotoClusterTier.BURST_SAME_SCENE }
        assertTrue("35-shot burst must split into >= 2 chunks (got ${burstGroups.size})", burstGroups.size >= 2)
        val covered = burstGroups.flatMap { it.members }.map { it.stableRef }.toSet()
        assertEquals("All 35 burst photos must be retained across chunks", 35, covered.size)
    }

    // -------------------------------------------------------------------------
    // Gallery 0.4 Multi-Photo Protocol, Adaptive Engine & Safe Retry Tests
    // -------------------------------------------------------------------------

    @Test
    fun protocolParseMultiBindsSourcesFlagsConflictsAndGuardsWriteAuth() {
        val sources = listOf(
            MultiPhotoSourceRef(1, "mediastore:1", mapper.toOpaqueId("mediastore:1"), "s1", 1, "v1"),
            MultiPhotoSourceRef(2, "mediastore:2", mapper.toOpaqueId("mediastore:2"), "s2", 1, "v2")
        )
        val json = """
        {
          "description": "Two meeting posters analyzed.",
          "scene": "documents",
          "objects": ["poster"],
          "ocrText": "Page 1: 10:00. Page 2: 14:00.",
          "tags": ["meeting"],
          "uncertainty": "",
          "conflicts": ["Photo 1 says 10:00 while Photo 2 says 14:00"],
          "fields": [
            {"item":"Kickoff","date":"2026-12-28","time":"10:00","end":"11:00","zone":"Asia/Shanghai","sourcePhotoIndex":1,"conflict":true},
            {"item":"Action Item","due":"2026-12-30","sourcePhotoIndex":2}
          ]
        }
        """.trimIndent()

        val parsed = GalleryVisionProtocol.parseMulti(json, sources, strategy = MultiPhotoExecutionStrategy.NATIVE_MULTI_IMAGE)
        assertTrue("Conflicts must force needsConfirmation=true", parsed.needsConfirmation)
        assertEquals(1, parsed.conflicts.size)
        assertEquals(sources[0].opaquePhotoId, parsed.fields[0].sourceOpaqueId)
        assertTrue(parsed.fields[0].conflict)
        assertEquals(sources[1].opaquePhotoId, parsed.fields[1].sourceOpaqueId)

        // Default AAP export stays readOnlyVisionOnly=true; explicit opt-in sets false!
        val readOnlyJson = parsed.toAapVisionResultJson(version = 1, allowCrossAppWrites = false)
        assertEquals(true, readOnlyJson["readOnlyVisionOnly"]?.jsonPrimitive?.booleanOrNull)
        val writeAuthJson = parsed.toAapVisionResultJson(version = 2, allowCrossAppWrites = true)
        assertEquals(false, writeAuthJson["readOnlyVisionOnly"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(2, writeAuthJson["photoCount"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, writeAuthJson["sources"]?.jsonArray?.size)
        assertFalse("AAP JSON must NEVER leak content:// URIs", writeAuthJson.toString().contains("content://"))
    }

    @Test
    fun multiPhotoEngineNativeFallbackPartialRetryAndSinglePhotoReanalysis(): Unit = runBlocking {
        val photos = (1..3).map { makePhoto(it) }
        val uploadedPages = CopyOnWriteArrayList<String>()
        val nativeAttempts = AtomicInteger(0)
        val failPhoto3Once = AtomicInteger(1)

        val mockProvider = object : GalleryVisionProvider {
            override fun analyzeMultiplePhotos(request: MultiPhotoVisionRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                nativeAttempts.incrementAndGet()
                // Simulate provider rejecting multi-image with HTTP 413 -> engine must cleanly fall back!
                return Result.failure(CloudApiHttpException(413, "Payload too large"))
            }

            override fun analyzePhoto(request: GalleryVisionRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                val q = request.userQuestion.orEmpty()
                uploadedPages.add(q)
                if (q.contains("Photo 3") && failPhoto3Once.getAndDecrement() > 0) {
                    return Result.failure(java.io.IOException("Simulated transient timeout on photo 3"))
                }
                val resp = """{"description":"Extracted $q","scene":"doc","objects":["page"],"ocrText":"Text $q","tags":["doc"],"uncertainty":"","fields":[{"item":"Item from $q"}]}"""
                return Result.success(GalleryVisionRawResponse(resp, 200, 10, 40, "mock-v4", promptTokens = 100, completionTokens = 50, totalTokens = 150))
            }

            override fun synthesizeMultiPhotoAnalyses(request: MultiPhotoSynthesisRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                val resp = """{"description":"Merged 3 pages cleanly","scene":"doc","objects":["page"],"ocrText":"P1+P2+P3","tags":["doc"],"uncertainty":"","conflicts":[],"fields":[{"item":"Page 1 task","sourcePhotoIndex":1},{"item":"Page 2 task","sourcePhotoIndex":2},{"item":"Page 3 task","sourcePhotoIndex":3}]}"""
                return Result.success(GalleryVisionRawResponse(resp, 200, 5, 30, "mock-v4", promptTokens = 200, completionTokens = 80, totalTokens = 280))
            }

            override fun testConnection(credentials: GalleryModelCredentials, cancelSignal: CancelSignal) =
                GalleryConnectionTestResult(true, 200, 10, "OK")
        }

        val engine = MultiPhotoVisionEngine(mockProvider)
        val persisted = linkedMapOf<String, PersistedMultiPhotoItemSnapshot>()

        // Run 1: Native gets HTTP 413 -> falls back to BATCH_AND_SYNTHESIZE -> #1 & #2 succeed, #3 fails!
        val run1 = engine.execute(
            sessionId = "sess-1",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT,
            userQuestion = "Merge pages",
            credentials = creds,
            existingItems = persisted,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(1024) { 1 }) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal(),
            onItemChanged = { out ->
                persisted[out.stableRef] = PersistedMultiPhotoItemSnapshot(
                    out.stableRef, out.versionFingerprint, out.status, out.perPhotoSourceId, out.perPhotoVersion,
                    out.resultJson, out.errorMessage, out.extractionScope, out.goal, out.modelFingerprint, out.questionHash
                )
            }
        )
        assertTrue("Run 1 must return PartialFailure", run1 is MultiPhotoExecutionResult.PartialFailure)
        assertEquals(1, nativeAttempts.get())
        assertEquals(MultiPhotoItemStatus.COMPLETED, persisted[photos[0].stableRef]?.status)
        assertEquals(MultiPhotoItemStatus.COMPLETED, persisted[photos[1].stableRef]?.status)
        assertEquals(MultiPhotoItemStatus.FAILED, persisted[photos[2].stableRef]?.status)

        // Run 2 (Retry Failed Only): #1 and #2 MUST NOT be re-uploaded! Only #3 uploads + synthesis!
        uploadedPages.clear()
        val run2 = engine.execute(
            sessionId = "sess-1",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT,
            userQuestion = "Merge pages",
            credentials = creds,
            existingItems = persisted,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(1024) { 1 }) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal(),
            onItemChanged = { out ->
                persisted[out.stableRef] = PersistedMultiPhotoItemSnapshot(
                    out.stableRef, out.versionFingerprint, out.status, out.perPhotoSourceId, out.perPhotoVersion,
                    out.resultJson, out.errorMessage, out.extractionScope, out.goal, out.modelFingerprint, out.questionHash
                )
            }
        )
        assertTrue("Run 2 must succeed", run2 is MultiPhotoExecutionResult.Success)
        val ok2 = run2 as MultiPhotoExecutionResult.Success
        assertEquals("Only photo 3 should upload on retry!", 1, uploadedPages.size)
        assertTrue(uploadedPages.first().contains("Photo 3"))
        assertEquals("Photos 1 & 2 must be reused", 2, ok2.parsed.telemetry?.reusedCompletedPhotos)
        assertEquals(MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE, ok2.parsed.strategy)
        assertEquals(430, ok2.parsed.telemetry?.totalTokens)

        // Run 3 (Single-photo re-analysis of Photo #2 ONLY): #1 and #3 reused, #2 version bumps 1 -> 2!
        uploadedPages.clear()
        val run3 = engine.execute(
            sessionId = "sess-1",
            orderedPhotos = photos,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT,
            userQuestion = "Merge pages",
            credentials = creds,
            existingItems = persisted,
            forceReanalyzeRefs = setOf(photos[1].stableRef),
            encodePhoto = { _, _, _ -> Result.success(ByteArray(1024) { 1 }) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal(),
            onItemChanged = { out ->
                persisted[out.stableRef] = PersistedMultiPhotoItemSnapshot(
                    out.stableRef, out.versionFingerprint, out.status, out.perPhotoSourceId, out.perPhotoVersion,
                    out.resultJson, out.errorMessage, out.extractionScope, out.goal, out.modelFingerprint, out.questionHash
                )
            }
        )
        assertTrue("Run 3 must succeed", run3 is MultiPhotoExecutionResult.Success)
        val ok3 = run3 as MultiPhotoExecutionResult.Success
        assertEquals("Only photo 2 should upload on single-photo re-analysis", 1, uploadedPages.size)
        assertTrue(uploadedPages.first().contains("Photo 2"))
        assertEquals(2, ok3.parsed.telemetry?.reusedCompletedPhotos)
        assertEquals("Photo 2 version must increment to 2", 2, ok3.parsed.sources[1].version)
        assertEquals("Photo 1 version must stay 1", 1, ok3.parsed.sources[0].version)
    }

    @Test
    fun multiPhotoCapsDuplicatePreScreenAndRealLoopbackHttpProvider(): Unit = runBlocking {
        // 1) Duplicate pre-screen warns without dropping
        val photos = listOf(makePhoto(1, 200_000L), makePhoto(2, 300_000L), makePhoto(3, 200_000L))
        val hashes = mapOf("mediastore:1" to "same-sha", "mediastore:2" to "other-sha", "mediastore:3" to "same-sha")
        val dummyProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true)
        val engine = MultiPhotoVisionEngine(dummyProvider)
        val dupWarn = engine.detectExactDuplicates(photos) { hashes[it.stableRef] }
        assertTrue(dupWarn.hasDuplicates)
        assertEquals(listOf(listOf(1, 3)), dupWarn.duplicatePageGroups)

        // 2) Cap > 8 photos rejected cleanly
        val nine = (1..9).map { makePhoto(it) }
        val capRes = engine.execute(
            sessionId = "cap",
            orderedPhotos = nine,
            opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.DESCRIBE,
            userQuestion = null,
            credentials = creds,
            existingItems = emptyMap(),
            encodePhoto = { _, _, _ -> Result.success(ByteArray(100)) },
            stillAuthorized = { true },
            cancelSignal = CancelSignal()
        )
        assertTrue(capRes is MultiPhotoExecutionResult.Failed)

        // 3) Real loopback HTTP server verifying analyzeMultiplePhotos + usage token parsing!
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val seenBodies = CopyOnWriteArrayList<String>()
        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.accept().use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val headerBuf = StringBuilder()
                    var contentLength = 0
                    while (true) {
                        val b = input.read()
                        if (b == -1) break
                        headerBuf.append(b.toChar())
                        if (headerBuf.endsWith("\r\n\r\n")) break
                    }
                    val lenMatch = Regex("""(?i)Content-Length:\s*(\d+)""").find(headerBuf.toString())
                    contentLength = lenMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val bodyBytes = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(bodyBytes, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    seenBodies.add(String(bodyBytes, 0, read, StandardCharsets.UTF_8))

                    val content = """{"description":"Two photos merged","scene":"office","objects":["board"],"ocrText":"Page1 Page2","tags":["work"],"uncertainty":"","conflicts":[],"fields":[{"item":"Task A","sourcePhotoIndex":1},{"item":"Task B","sourcePhotoIndex":2}]}"""
                    val escaped = content.replace("\\", "\\\\").replace("\"", "\\\"")
                    val resp = """{"model":"mock-multi","usage":{"prompt_tokens":320,"completion_tokens":95,"total_tokens":415},"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"$escaped"}}]}"""
                    val respBytes = resp.toByteArray(StandardCharsets.UTF_8)
                    val httpResp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().use { out ->
                        out.write(httpResp.toByteArray(StandardCharsets.UTF_8))
                        out.write(respBytes)
                        out.flush()
                    }
                }
            }
        }
        try {
            val port = server.localPort
            val httpCreds = GalleryModelCredentials("http://127.0.0.1:$port/v1", "mock-multi", "sk-loopback-999999", 15)
            val res = engine.execute(
                sessionId = "http-native",
                orderedPhotos = listOf(makePhoto(1), makePhoto(2)),
                opaqueIdMapper = mapper::toOpaqueId,
                goal = GalleryVisionGoal.EXTRACT,
                userQuestion = "Extract tasks",
                credentials = httpCreds,
                existingItems = emptyMap(),
                encodePhoto = { _, _, _ -> Result.success(ByteArray(512) { 7 }) },
                stillAuthorized = { true },
                cancelSignal = CancelSignal()
            )
            assertTrue("Loopback native multi-image must succeed", res is MultiPhotoExecutionResult.Success)
            val ok = res as MultiPhotoExecutionResult.Success
            assertEquals(MultiPhotoExecutionStrategy.NATIVE_MULTI_IMAGE, ok.parsed.strategy)
            assertEquals(1, seenBodies.size)
            assertTrue(seenBodies.first().contains("[Photo 1 of 2"))
            assertTrue(seenBodies.first().contains("[Photo 2 of 2"))
            assertEquals(415, ok.parsed.telemetry?.totalTokens)
            assertNotNull(ok.parsed.telemetry)
        } finally {
            runCatching { server.close() }
            serverThread.join(2000)
        }
    }
}
