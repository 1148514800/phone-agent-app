package com.paos.gallery

import com.paos.gallery.ai.CancelSignal
import com.paos.gallery.ai.GalleryConnectionTestResult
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
import com.paos.gallery.model.MultiPhotoItemStatus
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * PAOS AI Gallery 0.5.1 Section 2.2 Negative & Regression Tests:
 * - Legacy/incomplete snapshots (blank goal/modelFingerprint/questionHash or LEGACY_INVALIDATED) NEVER reuse cache.
 * - Changing `userQuestion` invalidates independent per-photo cache reuse (re-uploads cleanly); identical question reuses cache.
 * - Mid-upload / post-upload / post-synthesis revocation immediately aborts BEFORE persisting or returning Success.
 */
class Gallery051CacheIsolationNegativeTest {

    private val mapper = OpaquePhotoTokenMapper("test-salt-051")
    private val creds = GalleryModelCredentials("https://api.example.com/v1", "vision-v5", "sk-never-logged", 30)

    private fun makePhoto(idx: Int) = PhotoItem(
        stableRef = "ms:$idx",
        contentUri = "content://media/external/images/media/$idx",
        displayName = "doc_$idx.jpg",
        mimeType = "image/jpeg",
        width = 1600,
        height = 1200,
        sizeBytes = 400_000L,
        dateTakenEpochMs = 1_766_200_000_000L + idx * 1000L,
        dateModifiedEpochSec = 1_766_200_000L + idx,
        versionFingerprint = "ver-$idx"
    )

    @Test
    fun s22_differentUserQuestionAndLegacyCacheRowsAreNeverReused(): Unit = runBlocking {
        val photos = (1..2).map { makePhoto(it) }
        val uploads = AtomicInteger(0)
        val provider = object : GalleryVisionProvider {
            override fun analyzeMultiplePhotos(request: MultiPhotoVisionRequest, cancelSignal: CancelSignal) =
                Result.failure<GalleryVisionRawResponse>(UnsupportedOperationException("Use batch"))
            override fun analyzePhoto(request: GalleryVisionRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                uploads.incrementAndGet()
                return Result.success(GalleryVisionRawResponse("""{"description":"D","scene":"doc","objects":[],"ocrText":"OCR","tags":[],"uncertainty":"","fields":[]}""", 200, 5, 10, "vision-v5"))
            }
            override fun synthesizeMultiPhotoAnalyses(request: MultiPhotoSynthesisRequest, cancelSignal: CancelSignal) =
                Result.success(GalleryVisionRawResponse("""{"description":"Merged","scene":"doc","objects":[],"ocrText":"M","tags":[],"uncertainty":"","conflicts":[],"fields":[]}""", 200, 5, 10, "vision-v5"))
            override fun testConnection(credentials: GalleryModelCredentials, cancelSignal: CancelSignal) =
                GalleryConnectionTestResult(true, 200, 5, "OK")
        }

        val engine = MultiPhotoVisionEngine(provider)

        // 1) Legacy v0.4/v0.5 polluted or incomplete snapshots MUST NEVER be reused!
        val legacyPolluted = mapOf(
            photos[0].stableRef to PersistedMultiPhotoItemSnapshot(
                stableRef = photos[0].stableRef, versionFingerprint = photos[0].versionFingerprint,
                status = MultiPhotoItemStatus.COMPLETED, perPhotoSourceId = "old-1", perPhotoVersion = 1,
                resultJson = """{"description":"Polluted merged OCR"}""", errorMessage = null,
                extractionScope = MultiPhotoVisionEngine.SCOPE_LEGACY_INVALIDATED, goal = "", modelFingerprint = "", questionHash = ""
            ),
            photos[1].stableRef to PersistedMultiPhotoItemSnapshot(
                stableRef = photos[1].stableRef, versionFingerprint = photos[1].versionFingerprint,
                status = MultiPhotoItemStatus.COMPLETED, perPhotoSourceId = "old-2", perPhotoVersion = 1,
                resultJson = """{"description":"Missing questionHash"}""", errorMessage = null,
                extractionScope = MultiPhotoVisionEngine.SCOPE_INDEPENDENT_SINGLE, goal = GalleryVisionGoal.EXTRACT.name,
                modelFingerprint = MultiPhotoVisionEngine.buildModelFingerprint(creds), questionHash = ""
            )
        )
        val persisted = linkedMapOf<String, PersistedMultiPhotoItemSnapshot>()
        val r1 = engine.execute(
            sessionId = "s-q", orderedPhotos = photos, opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT, userQuestion = "提取会议时间", credentials = creds,
            existingItems = legacyPolluted, forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(256)) }, stillAuthorized = { true },
            cancelSignal = CancelSignal(),
            onItemChanged = { out ->
                persisted[out.stableRef] = PersistedMultiPhotoItemSnapshot(
                    out.stableRef, out.versionFingerprint, out.status, out.perPhotoSourceId, out.perPhotoVersion,
                    out.resultJson, out.errorMessage, out.extractionScope, out.goal, out.modelFingerprint, out.questionHash
                )
            }
        )
        assertTrue(r1 is MultiPhotoExecutionResult.Success)
        assertEquals("Legacy/incomplete snapshots MUST NOT be reused!", 0, (r1 as MultiPhotoExecutionResult.Success).parsed.telemetry?.reusedCompletedPhotos)
        assertEquals(2, uploads.get())

        // 2) Same question + same goal + same model -> DOES reuse valid independent cache (0 uploads!)
        uploads.set(0)
        val rSameQ = engine.execute(
            sessionId = "s-q", orderedPhotos = photos, opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT, userQuestion = "提取会议时间", credentials = creds,
            existingItems = persisted, forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(256)) }, stillAuthorized = { true },
            cancelSignal = CancelSignal()
        )
        assertTrue(rSameQ is MultiPhotoExecutionResult.Success)
        assertEquals(2, (rSameQ as MultiPhotoExecutionResult.Success).parsed.telemetry?.reusedCompletedPhotos)
        assertEquals(0, uploads.get())

        // 3) DIFFERENT userQuestion on same photos + same EXTRACT goal -> MUST NOT reuse cache!
        uploads.set(0)
        val rDiffQ = engine.execute(
            sessionId = "s-q", orderedPhotos = photos, opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT, userQuestion = "提取费用明细", credentials = creds,
            existingItems = persisted, forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(256)) }, stillAuthorized = { true },
            cancelSignal = CancelSignal()
        )
        assertTrue(rDiffQ is MultiPhotoExecutionResult.Success)
        assertEquals("Different userQuestion MUST invalidate cache reuse!", 0, (rDiffQ as MultiPhotoExecutionResult.Success).parsed.telemetry?.reusedCompletedPhotos)
        assertEquals(2, uploads.get())
    }

    @Test
    fun s22_revocationAfterUploadOrAfterSynthesisBlocksPersistenceAndCommit(): Unit = runBlocking {
        val photos = (1..2).map { makePhoto(it) }
        val authorized = AtomicBoolean(true)
        val completedPersisted = AtomicInteger(0)

        // Case A: Revoked while photo #1 response is returning -> MUST NOT call onItemChanged(COMPLETED) or upload #2!
        val providerA = object : GalleryVisionProvider {
            override fun analyzeMultiplePhotos(request: MultiPhotoVisionRequest, cancelSignal: CancelSignal) =
                Result.failure<GalleryVisionRawResponse>(UnsupportedOperationException("Use batch"))
            override fun analyzePhoto(request: GalleryVisionRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                authorized.set(false) // Revoked during in-flight request!
                return Result.success(GalleryVisionRawResponse("""{"description":"Stale","scene":"doc","objects":[],"ocrText":"X","tags":[],"uncertainty":"","fields":[]}""", 200, 5, 10, "vision-v5"))
            }
            override fun synthesizeMultiPhotoAnalyses(request: MultiPhotoSynthesisRequest, cancelSignal: CancelSignal) =
                Result.failure<GalleryVisionRawResponse>(IllegalStateException("Must not run"))
            override fun testConnection(credentials: GalleryModelCredentials, cancelSignal: CancelSignal) =
                GalleryConnectionTestResult(true, 200, 5, "OK")
        }
        val resA = MultiPhotoVisionEngine(providerA).execute(
            sessionId = "s-rev-a", orderedPhotos = photos, opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT, userQuestion = "Q", credentials = creds,
            existingItems = emptyMap(), forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(256)) }, stillAuthorized = { authorized.get() },
            cancelSignal = CancelSignal(),
            onItemChanged = { out -> if (out.status == MultiPhotoItemStatus.COMPLETED) completedPersisted.incrementAndGet() }
        )
        assertTrue(resA is MultiPhotoExecutionResult.Failed && resA.cancelled)
        assertEquals("Revoked request MUST NOT persist COMPLETED item!", 0, completedPersisted.get())

        // Case B: Revoked while synthesis response is returning -> MUST abort before returning Success!
        authorized.set(true)
        val providerB = object : GalleryVisionProvider {
            override fun analyzeMultiplePhotos(request: MultiPhotoVisionRequest, cancelSignal: CancelSignal) =
                Result.failure<GalleryVisionRawResponse>(UnsupportedOperationException("Use batch"))
            override fun analyzePhoto(request: GalleryVisionRequest, cancelSignal: CancelSignal) =
                Result.success(GalleryVisionRawResponse("""{"description":"OK","scene":"doc","objects":[],"ocrText":"OK","tags":[],"uncertainty":"","fields":[]}""", 200, 5, 10, "vision-v5"))
            override fun synthesizeMultiPhotoAnalyses(request: MultiPhotoSynthesisRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse> {
                authorized.set(false) // Revoked mid-synthesis!
                return Result.success(GalleryVisionRawResponse("""{"description":"Late","scene":"doc","objects":[],"ocrText":"L","tags":[],"uncertainty":"","conflicts":[],"fields":[]}""", 200, 5, 10, "vision-v5"))
            }
            override fun testConnection(credentials: GalleryModelCredentials, cancelSignal: CancelSignal) =
                GalleryConnectionTestResult(true, 200, 5, "OK")
        }
        val resB = MultiPhotoVisionEngine(providerB).execute(
            sessionId = "s-rev-b", orderedPhotos = photos, opaqueIdMapper = mapper::toOpaqueId,
            goal = GalleryVisionGoal.EXTRACT, userQuestion = "Q", credentials = creds,
            existingItems = emptyMap(), forceStrategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
            encodePhoto = { _, _, _ -> Result.success(ByteArray(256)) }, stillAuthorized = { authorized.get() },
            cancelSignal = CancelSignal()
        )
        assertTrue("Revocation during synthesis MUST abort and NEVER return Success!", resB is MultiPhotoExecutionResult.Failed && resB.cancelled)
    }
}
