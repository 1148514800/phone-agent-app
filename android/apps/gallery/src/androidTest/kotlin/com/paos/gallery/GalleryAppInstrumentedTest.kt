package com.paos.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.gallery.agent.GalleryTasks
import com.paos.gallery.ai.AndroidKeystoreGallerySecretStore
import com.paos.gallery.ai.GalleryVisionProtocol
import com.paos.gallery.ai.InMemoryGallerySecretStore
import com.paos.gallery.ai.OpenAiGalleryVisionProvider
import com.paos.gallery.data.GalleryAnalysisRepository
import com.paos.gallery.data.GalleryDatabase
import com.paos.gallery.media.MediaStorePhotoRepository
import com.paos.gallery.media.PhotoGrouping
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.MultiPhotoExecutionStrategy
import com.paos.gallery.model.MultiPhotoItemStatus
import com.paos.gallery.model.OrganizeJobState
import com.paos.gallery.model.PhotoAccessCheckResult
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoClusterTier
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoLoadResult
import com.paos.gallery.model.PhotoPageCursor
import com.paos.gallery.model.SemanticIndexJobState
import com.paos.gallery.model.SmartPhotoCategory
import com.paos.gallery.semantic.LocalSemanticEmbedder
import com.paos.gallery.semantic.VectorMath
import com.paos.gallery.ui.MainActivity
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.CallerContext
import com.paos.protocol.ToolExecutionContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * PAOS AI Gallery 0.2 Android Instrumented Verification Suite (on real Android API 35):
 * 1. Independent AndroidKeyStore AES-256-GCM secret storage bound to Base URL AAD.
 * 2. Room v2 version-bound local analysis storage, search, and authoritative invalidation.
 * 3. Transactional AAP write idempotency, conflict, grant revocation, photo revocation & QUERY_FAILED fail-closed.
 * 4. Synthetic bitmap EXIF orientation + bounded JPEG encoding (`960px` vs `1920px`).
 * 5. Compose UI browse, explicit confirm-before-upload (0 auto-uploads), search coverage & invalidation.
 * 6. >2,000 photos paginated loading, accurate counts & QueryFailed NEVER wiping historical records.
 * 7. Persisted System Photo Picker URI restoration across restarts & duplicate identity collapse.
 * 8. Foreground exit / beginVision failure aborting uploads & atomic analysis+task clearing.
 * 9. Local semantic indexing (incremental, pause/resume/cancel, model version change, zero cloud uploads) & hybrid NL search.
 */
@RunWith(AndroidJUnit4::class)
class GalleryAppInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app: GalleryApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        app.resetTestDependencies()
    }

    private class FakePhotoSourceRepository(
        initialAccess: PhotoAccessLevel,
        initialPhotos: List<PhotoItem>
    ) : PhotoSourceRepository {
        val accessRef = AtomicReference(initialAccess)
        val photosRef = AtomicReference(initialPhotos)
        val simulateQueryFailure = AtomicBoolean(false)
        val readablePickerUris = AtomicReference<Set<String>>(emptySet())
        val checkVersionOverride = AtomicReference<PhotoAccessCheckResult?>(null)

        override fun checkAccessLevel(): PhotoAccessLevel = accessRef.get()

        override suspend fun loadAllAccessiblePhotos(pickerUris: List<String>): PhotoLoadResult {
            if (simulateQueryFailure.get()) {
                return PhotoLoadResult.QueryFailed("Simulated MediaStore failure", accessRef.get())
            }
            val list = photosRef.get()
            return PhotoLoadResult.Complete(list, list.size, accessRef.get())
        }

        val contentShaByRef = java.util.concurrent.ConcurrentHashMap<String, String>()

        override suspend fun loadPhotoPage(
            limit: Int,
            offset: Int,
            pickerUris: List<String>,
            cursor: PhotoPageCursor?
        ): PhotoLoadResult {
            if (simulateQueryFailure.get()) {
                return PhotoLoadResult.QueryFailed("Simulated MediaStore page failure", accessRef.get())
            }
            val list = photosRef.get()
            val startIndex = if (cursor != null) {
                val idx = list.indexOfFirst { it.stableRef == "ms:${cursor.lastMediaId}" }
                if (idx >= 0) idx + 1 else offset
            } else {
                offset
            }
            val slice = list.drop(startIndex).take(limit)
            val hasMore = startIndex + slice.size < list.size
            val nextCursor = slice.lastOrNull()?.let { last ->
                last.stableRef.removePrefix("ms:").toLongOrNull()?.let { id ->
                    PhotoPageCursor(last.dateTakenEpochMs, last.dateModifiedEpochSec, id)
                }
            }
            return if (startIndex == 0 && !hasMore) {
                PhotoLoadResult.Complete(slice, list.size, accessRef.get())
            } else {
                PhotoLoadResult.Partial(slice, list.size, startIndex, hasMore, accessRef.get(), nextCursor)
            }
        }

        override suspend fun computeContentSha256(photo: PhotoItem): Result<String> {
            val sha = contentShaByRef[photo.stableRef]
                ?: java.security.MessageDigest.getInstance("SHA-256")
                    .digest(photo.stableRef.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            return Result.success(sha)
        }

        override suspend fun filterReadablePickerUris(persistedUris: List<String>): Pair<List<String>, List<String>> {
            val allowed = readablePickerUris.get()
            val valid = persistedUris.filter { it in allowed }
            val revoked = persistedUris.filter { it !in allowed }
            return valid to revoked
        }

        override suspend fun checkPhotoVersion(
            stableRef: String,
            expectedVersion: String,
            pickerUris: List<String>
        ): PhotoAccessCheckResult {
            checkVersionOverride.get()?.let { return it }
            if (simulateQueryFailure.get()) return PhotoAccessCheckResult.QUERY_FAILED
            val found = photosRef.get().firstOrNull { it.stableRef == stableRef }
            return if (found != null && found.versionFingerprint == expectedVersion) {
                PhotoAccessCheckResult.ACCESSIBLE_MATCH
            } else {
                PhotoAccessCheckResult.DELETED_OR_REVOKED
            }
        }

        val thumbnailLoads = AtomicInteger(0)
        val previewLoads = AtomicInteger(0)

        override suspend fun loadThumbnail(photo: PhotoItem, maxEdgePx: Int): Bitmap {
            thumbnailLoads.incrementAndGet()
            return Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(60, 120, 180)) }
        }

        override suspend fun loadPreviewBitmap(photo: PhotoItem, maxEdgePx: Int): Bitmap {
            previewLoads.incrementAndGet()
            return Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 100, 160)) }
        }

        override suspend fun loadSemanticInputBitmap(photo: PhotoItem, targetSize: Int): Result<Bitmap> {
            val color = when {
                photo.displayName.contains("snow") -> Color.rgb(240, 245, 255)
                photo.displayName.contains("night") -> Color.rgb(15, 20, 45)
                photo.displayName.contains("board") -> Color.rgb(250, 250, 240)
                else -> Color.rgb(80, 140, 90)
            }
            return Result.success(
                Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            )
        }

        override suspend fun encodePhotoForUpload(photo: PhotoItem, maxEdgePx: Int, jpegQuality: Int): Result<ByteArray> {
            val bmp = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            val bytes = ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                out.toByteArray()
            }
            bmp.recycle()
            return Result.success(bytes)
        }
    }

    private class FakeLocalSemanticEmbedder(
        override val modelId: String = "siglip2-base-patch16-224-int8",
        override var modelVersion: String = "1.0",
        private val encodeDelayMs: Long = 0L
    ) : LocalSemanticEmbedder {
        override val embeddingDimensions: Int = 16
        override val hardwareAcceleration: String = "CPU"
        val imageEncodeCount = AtomicInteger(0)
        val textEncodeCount = AtomicInteger(0)

        override fun isAvailable(): Boolean = true

        override fun encodeImageBitmap(bitmap224: Bitmap): Result<FloatArray> {
            if (encodeDelayMs > 0L) Thread.sleep(encodeDelayMs)
            imageEncodeCount.incrementAndGet()
            val px = bitmap224.getPixel(0, 0)
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            val vec = FloatArray(16)
            when {
                r > 235 && b > 250 -> vec[0] = 1f // snow mountain
                r < 30 && g < 30 -> vec[1] = 1f   // night city
                r > 245 && g > 245 -> vec[2] = 1f // whiteboard/document
                else -> vec[3] = 1f               // generic forest
            }
            return Result.success(VectorMath.l2Normalize(vec))
        }

        override fun encodeImageChwFloat(chwFloat: FloatArray, width: Int, height: Int): Result<FloatArray> =
            Result.success(VectorMath.l2Normalize(FloatArray(16) { if (it == 0) 1f else 0f }))

        override fun encodeText(query: String): Result<FloatArray> {
            textEncodeCount.incrementAndGet()
            val q = query.lowercase()
            val vec = FloatArray(16)
            when {
                "雪山" in q || "snow" in q || "mountain" in q -> vec[0] = 1f
                "夜" in q || "街景" in q || "night" in q -> vec[1] = 1f
                "白板" in q || "文档" in q || "whiteboard" in q -> vec[2] = 1f
                else -> vec[3] = 1f
            }
            return Result.success(VectorMath.l2Normalize(vec))
        }

        override fun releaseVisionSession() = Unit
        override fun releaseTextSession() = Unit
        override fun close() = Unit
    }

    @Test
    fun test1_androidKeystoreIndependentSecretStorageAndUrlAadBinding() {
        val store = AndroidKeystoreGallerySecretStore(app)
        store.clearApiKey()
        val urlA = "https://gallery-a.example.com/v1"
        val urlB = "https://gallery-b.example.com/v1"
        val secret = "sk-paos-gallery-keystore-aesgcm-01"

        assertTrue(store.saveApiKey(urlA, secret).isSuccess)
        assertTrue(store.hasApiKeyFor(urlA))
        assertEquals(secret, store.readApiKey(urlA))
        assertFalse(store.hasApiKeyFor(urlB))
        assertNull(store.readApiKey(urlB))

        assertTrue(store.clearApiKey().isSuccess)
        assertNull(store.readApiKey(urlA))
    }

    @Test
    fun test2_roomAnalysisVersioningSearchAndInvalidationOnModifyDeleteOrRevoke() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, GalleryDatabase::class.java).build()
        try {
            val repo = GalleryAnalysisRepository(db)
            val p1v1 = samplePhoto("ms:101", "whiteboard.jpg", "2026-12-20T09:00:00Z", "1000|1700|1600x1200|1")
            val p2 = samplePhoto("ms:102", "coffee.jpg", "2026-12-21T10:00:00Z", "2000|1701|1600x1200|1")

            val parsed = GalleryVisionProtocol.parse(
                """{"description":"Office whiteboard with roadmap","scene":"office","objects":["whiteboard"],"ocrText":"Sprint 42","tags":["roadmap","meeting"],"uncertainty":"","fields":[]}"""
            )
            val saved = repo.saveAnalysis(p1v1, GalleryVisionGoal.READ, parsed, "vision-test")
            assertEquals(1, saved.analysisVersion)

            val map1 = repo.listValidAnalyses().associateBy { it.stableRef }
            assertEquals(listOf("ms:101"), repo.filterAnalyzedPhotos("roadmap", listOf(p1v1, p2), map1).map { it.stableRef })
            assertTrue(repo.filterAnalyzedPhotos("coffee", listOf(p1v1, p2), map1).isEmpty())

            // Modify photo version -> complete snapshot invalidates old record
            val p1v2 = p1v1.copy(versionFingerprint = "1050|1705|1600x1200|2")
            assertEquals(1, repo.reconcileWithSnapshot(PhotoLoadResult.Complete(listOf(p1v2, p2), 2, PhotoAccessLevel.FULL_ACCESS)))
            assertNull(repo.getValidAnalysisFor(p1v2))

            // Save again, then revoke -> complete empty snapshot clears it
            repo.saveAnalysis(p1v2, GalleryVisionGoal.DESCRIBE, parsed, "vision-test")
            assertNotNull(repo.getValidAnalysisFor(p1v2))
            assertEquals(1, repo.reconcileWithSnapshot(PhotoLoadResult.Complete(emptyList(), 0, PhotoAccessLevel.DENIED)))
            assertTrue(repo.listValidAnalyses().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun test3_galleryTasksIdempotencyConflictGrantRevocationPhotoRevocationAndQueryFailedFailClosed() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, GalleryDatabase::class.java).build()
        val grantAllowed = AtomicBoolean(true)
        val photoCheckState = AtomicReference(PhotoAccessCheckResult.ACCESSIBLE_MATCH)
        val fakeNow = 1_766_000_000_000L
        try {
            val tasks = GalleryTasks(
                context = app,
                db = db,
                clock = { fakeNow },
                grantCheckerOverride = { _, _, _ -> grantAllowed.get() },
                photoAccessValidator = { _, _ -> photoCheckState.get() }
            )
            val caller = CallerContext("phone-agent", setOf("gallery.read", "gallery.write", "gallery.vision"))
            val args = buildJsonObject { put("intent", "Analyze whiteboard"); put("goal", "READ") }
            val ctx1 = ToolExecutionContext(caller, "gallery.prepare_vision", args, "idem-g-1", "hash-a")

            val out1 = tasks.write(ctx1, instance = "inst-1")
            assertFalse(out1.replayed)
            val taskId = out1.output.getValue("taskId").jsonPrimitive.content

            // Same key replays
            assertTrue(tasks.write(ctx1, instance = "inst-1").replayed)

            // Mutated args -> IDEMPOTENCY_CONFLICT
            try {
                tasks.write(ctx1.copy(canonicalArgsHash = "hash-diff"), instance = "inst-1")
                fail("Expected IDEMPOTENCY_CONFLICT")
            } catch (ex: AapException) {
                assertEquals(AapErrorType.IDEMPOTENCY_CONFLICT, ex.errorType)
            }

            // Complete vision task bound to photo
            val photo = samplePhoto("ms:301", "doc.jpg", "2026-12-21T10:00:00Z", "900|1700|1000x800|1")
            assertNotNull(tasks.claim(taskId))
            assertTrue(tasks.beginVision(taskId, "attempt-1"))
            val parsed = GalleryVisionProtocol.parse(
                """{"description":"Invoice total 120","scene":"desk","objects":["paper"],"ocrText":"Total 120","tags":["invoice"],"uncertainty":"","fields":[]}"""
            )
            assertTrue(tasks.finishVision(taskId, "attempt-1", photo, parsed.toAapVisionResultJson(1)) { true })

            // Transient MediaStore QUERY_FAILED must fail closed (APP_UNAVAILABLE) WITHOUT deleting task!
            photoCheckState.set(PhotoAccessCheckResult.QUERY_FAILED)
            try {
                tasks.visionResult(taskId, "phone-agent")
                fail("Expected APP_UNAVAILABLE on QUERY_FAILED")
            } catch (ex: AapException) {
                assertEquals(AapErrorType.APP_UNAVAILABLE, ex.errorType)
            }
            // Recover from QUERY_FAILED -> task result still intact!
            photoCheckState.set(PhotoAccessCheckResult.ACCESSIBLE_MATCH)
            val resOk = tasks.visionResult(taskId, "phone-agent")
            assertEquals("COMPLETED", resOk.getValue("status").jsonPrimitive.content)
            assertEquals(1, resOk.getValue("version").jsonPrimitive.int)

            // Photo deleted/revoked -> visionResult cancels and wipes result!
            photoCheckState.set(PhotoAccessCheckResult.DELETED_OR_REVOKED)
            val resRevoked = tasks.visionResult(taskId, "phone-agent")
            assertEquals("CANCELLED", resRevoked.getValue("status").jsonPrimitive.content)
            assertNull(resRevoked["answer"])

            // Grant revoked -> cancels task
            photoCheckState.set(PhotoAccessCheckResult.ACCESSIBLE_MATCH)
            val out2 = tasks.write(ctx1.copy(idempotencyKey = "idem-g-2"), instance = "inst-1")
            val taskId2 = out2.output.getValue("taskId").jsonPrimitive.content
            grantAllowed.set(false)
            assertEquals("CANCELLED", tasks.visionResult(taskId2, "phone-agent").getValue("status").jsonPrimitive.content)
        } finally {
            db.close()
        }
    }

    @Test
    fun test4_syntheticBitmapExifRotationAndGoalResolutionEncoding() {
        val wide = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val rotated = MediaStorePhotoRepository.transformAndScaleBitmap(wide, ExifInterface.ORIENTATION_ROTATE_90, 960)
        assertEquals(480, rotated.width)
        assertEquals(960, rotated.height)

        val jpeg960 = MediaStorePhotoRepository.encodeBitmapToBoundedJpeg(rotated, GalleryVisionGoal.DESCRIBE.maxEdgePx, GalleryVisionGoal.DESCRIBE.jpegQuality)
        val decoded = BitmapFactory.decodeByteArray(jpeg960, 0, jpeg960.size)
        assertNotNull(decoded)
        assertTrue(maxOf(decoded.width, decoded.height) <= 960)
        decoded.recycle()
        rotated.recycle()
    }

    @Test
    fun test5_composeUiBrowseConfirmSingleUploadSearchCoverageAndInvalidation() {
        val uploadHits = AtomicInteger(0)
        val (server, stopServer) = startLoopbackJsonServer {
            uploadHits.incrementAndGet()
            """{"model":"gallery-mock-v1","choices":[{"finish_reason":"stop","message":{"content":"{\"description\":\"Sunny mountain trail with pine trees\",\"scene\":\"mountain\",\"objects\":[\"pine tree\",\"trail\"],\"ocrText\":\"SUMMIT 2400M\",\"tags\":[\"mountain\",\"hiking\"],\"uncertainty\":\"\",\"fields\":[]}"}}]}"""
        }
        try {
            val photoA = samplePhoto("ms:501", "mountain.jpg", "2026-12-21T08:30:00Z", "500|1700|1920x1080|1")
            val photoB = samplePhoto("ms:502", "unindexed.jpg", "2026-12-20T18:00:00Z", "600|1699|1920x1080|1")
            val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.PARTIAL_ACCESS, listOf(photoA, photoB))
            val controller = app.installTestDependencies(
                photoRepository = fakeRepo,
                secretStorage = InMemoryGallerySecretStore(),
                visionProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true),
                grantCheckerOverride = { _, _, _ -> true }
            )
            runBlocking {
                app.analysisRepository.clearAllAnalyses()
                app.analysisRepository.clearAllEmbeddings()
            }
            controller.saveModelConfig("http://127.0.0.1:${server.localPort}/v1", "gallery-mock-v1", 15, "sk-paos-gallery-ui-test-key")
            controller.refreshPhotos()

            composeRule.activityRule.scenario.recreate()
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("photo_tile_ms:501").fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithTag("banner_partial_access").assertIsDisplayed()
            assertEquals("Browsing gallery must NEVER auto-upload", 0, uploadHits.get())

            composeRule.onNodeWithTag("photo_tile_ms:501").performClick()
            composeRule.onNodeWithTag("btn_ai_analyze").assertIsDisplayed().performClick()
            composeRule.onNodeWithTag("dialog_confirm_upload").assertIsDisplayed()
            assertEquals("Opening confirmation dialog must NOT upload", 0, uploadHits.get())

            composeRule.onNodeWithTag("btn_confirm_upload_go").performClick()
            composeRule.waitUntil(10_000L) { uploadHits.get() == 1 && controller.uiState.value.analyzingPhotoRef == null }
            assertEquals(1, uploadHits.get())
            assertEquals(1, controller.uiState.value.analyzedAccessibleCount)

            composeRule.waitForIdle()
            assertEquals("Analysis state changes must reuse the preview", 1, fakeRepo.previewLoads.get())
            composeRule.onNodeWithTag("btn_viewer_back").performClick()
            composeRule.onNodeWithTag("btn_toggle_search").performClick()
            composeRule.onNodeWithTag("text_search_coverage").assertIsDisplayed()
            composeRule.onNodeWithTag("input_gallery_search").performTextInput("mountain")
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.displayedPhotos.map { it.stableRef } == listOf("ms:501")
            }

            fakeRepo.photosRef.set(listOf(photoB))
            controller.refreshPhotos()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.analyzedAccessibleCount == 0
            }
            assertEquals(0, controller.uiState.value.analyzedAccessibleCount)
        } finally {
            stopServer()
        }
    }

    @Test
    fun test6_moreThan2000PhotosPagingAccurateCountAndQueryFailurePreservesHistory() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, GalleryDatabase::class.java).build()
        try {
            val repo = GalleryAnalysisRepository(db)
            val total = 2350
            val manyPhotos = (1..total).map { i ->
                samplePhoto("ms:$i", "img_$i.jpg", "2026-12-20T10:00:00Z", "$i|1700|1600x1200|1")
            }
            val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, manyPhotos)

            // Seed analysis + embedding on photo #2300 (beyond the old 2000 cap!)
            val photo2300 = manyPhotos[2299]
            val parsed = GalleryVisionProtocol.parse(
                """{"description":"Photo 2300 beyond 2000 cap","scene":"mountain","objects":[],"ocrText":"BEYOND_2000","tags":["cap"],"uncertainty":"","fields":[]}"""
            )
            repo.saveAnalysis(photo2300, GalleryVisionGoal.DESCRIBE, parsed, "m")
            repo.upsertEmbedding(photo2300, "siglip2-base-patch16-224-int8", "1.0", FloatArray(16) { 0.25f })

            // 1. Paginated partial load (180 of 2350) MUST report total=2350, hasMore=true, and NEVER prune photo #2300!
            val page1 = fakeRepo.loadPhotoPage(limit = 180, offset = 0)
            assertTrue(page1 is PhotoLoadResult.Partial)
            val p1 = page1 as PhotoLoadResult.Partial
            assertEquals(180, p1.photos.size)
            assertEquals(2350, p1.totalCount)
            assertTrue(p1.hasMore)
            assertEquals(0, repo.reconcileWithSnapshot(p1))
            assertNotNull("Partial page must NOT wipe photo #2300 analysis", repo.getValidAnalysisFor(photo2300))

            // 2. Simulated MediaStore QueryFailed MUST NEVER wipe stored analyses or embeddings!
            fakeRepo.simulateQueryFailure.set(true)
            val failed = fakeRepo.loadAllAccessiblePhotos()
            assertTrue(failed is PhotoLoadResult.QueryFailed)
            assertEquals(0, repo.reconcileWithSnapshot(failed))
            assertNotNull("QueryFailed must NEVER wipe analysis", repo.getValidAnalysisFor(photo2300))
            assertEquals(1, repo.countValidEmbeddings("siglip2-base-patch16-224-int8", "1.0"))

            // 3. Full authoritative snapshot across all 2,350 photos preserves photo #2300!
            fakeRepo.simulateQueryFailure.set(false)
            val full = fakeRepo.loadAllAccessiblePhotos()
            assertTrue(full is PhotoLoadResult.Complete)
            assertEquals(2350, (full as PhotoLoadResult.Complete).totalCount)
            assertEquals(0, repo.reconcileWithSnapshot(full))
            assertNotNull(repo.getValidAnalysisFor(photo2300))
        } finally {
            db.close()
        }
    }

    @Test
    fun test7_persistedPhotoPickerSurvivesRestartAndDeduplicatesWithMediaStore() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, GalleryDatabase::class.java).build()
        try {
            val repo = GalleryAnalysisRepository(db)
            val uriValid = "content://media/picker/0/media/701"
            val uriRevoked = "content://media/picker/0/media/702"
            repo.savePersistedPickerUris(listOf(uriValid, uriRevoked))
            assertEquals(2, repo.listPersistedPickerUris().size)

            val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.DENIED, emptyList())
            fakeRepo.readablePickerUris.set(setOf(uriValid))

            // Simulate process restart restoring persisted picker URIs
            val restored = repo.listPersistedPickerUris()
            val (valid, revoked) = fakeRepo.filterReadablePickerUris(restored)
            repo.removePersistedPickerUris(revoked)
            assertEquals(listOf(uriValid), valid)
            assertEquals(listOf(uriRevoked), revoked)
            assertEquals(listOf(uriValid), repo.listPersistedPickerUris())

            // Verify duplicate collapse between MediaStore & Picker canonical ID
            val ms = samplePhoto("ms:701", "shared.jpg", "2026-12-21T10:00:00Z", "500|1700|1000x800|1")
            val pickerDup = ms.copy(contentUri = uriValid, fromPhotoPicker = true)
            assertEquals(1, PhotoGrouping.deduplicatePhotos(listOf(ms), listOf(pickerDup)).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun test8_foregroundExitAndBeginVisionFailureAbortUploadAndAtomicClearWipesTask() = runBlocking {
        val hits = AtomicInteger(0)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val (server, stopServer) = startLoopbackJsonServer {
            hits.incrementAndGet()
            arrived.countDown()
            release.await(5, TimeUnit.SECONDS)
            """{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"{\"description\":\"Late result\",\"scene\":\"s\",\"objects\":[],\"ocrText\":\"\",\"tags\":[],\"uncertainty\":\"\",\"fields\":[]}"}}]}"""
        }
        try {
            val photo = samplePhoto("ms:801", "fg_test.jpg", "2026-12-21T10:00:00Z", "500|1700|1000x800|1")
            val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, listOf(photo))
            val grantAllowed = AtomicBoolean(false)
            val controller = app.installTestDependencies(
                photoRepository = fakeRepo,
                secretStorage = InMemoryGallerySecretStore(),
                visionProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true),
                grantCheckerOverride = { _, _, _ -> grantAllowed.get() }
            )
            app.analysisRepository.clearAllAnalysesAndInvalidateTasks()
            controller.saveModelConfig("http://127.0.0.1:${server.localPort}/v1", "m", 10, "sk-fg-test-key-123456")
            controller.onForegroundStarted(null)
            delay(300)

            // Case A: Create AAP task with grant=true, claim it, then revoke grant -> beginVision fails -> ZERO HTTP upload!
            grantAllowed.set(true)
            val caller = CallerContext("phone-agent", setOf("gallery.read", "gallery.write", "gallery.vision"))
            val prep = app.tasks.write(
                ToolExecutionContext(caller, "gallery.prepare_vision", buildJsonObject { put("intent", "q"); put("goal", "READ") }, "fg-idem-${java.util.UUID.randomUUID()}", "h1"),
                instance = "inst-fg"
            )
            val taskId = prep.output.getValue("taskId").jsonPrimitive.content
            controller.onForegroundStarted(taskId)
            var claimWait = 0
            while (controller.uiState.value.activeTask?.id != taskId && claimWait < 5_000) {
                delay(50)
                claimWait += 50
            }
            assertEquals("Active handoff task must be claimed before revocation test", taskId, controller.uiState.value.activeTask?.id)
            grantAllowed.set(false) // revoke right before confirm!
            controller.requestAnalyzeConfirmation(photo)
            controller.confirmUploadAndAnalyze(GalleryVisionGoal.READ, null)
            delay(400)
            assertEquals("Failed beginVision on revoked task MUST NOT upload!", 0, hits.get())

            // Case B: Normal photo upload, exit foreground while in-flight -> aborted, NEVER saves analysis!
            controller.cancelActiveTask()
            controller.requestAnalyzeConfirmation(photo)
            controller.confirmUploadAndAnalyze(GalleryVisionGoal.DESCRIBE, null)
            assertTrue(arrived.await(5, TimeUnit.SECONDS))
            controller.onForegroundStopped()
            release.countDown()
            delay(400)
            assertNull("Late response after exiting foreground MUST NOT persist analysis", app.analysisRepository.getValidAnalysisFor(photo))
        } finally {
            release.countDown()
            stopServer()
        }
    }

    @Test
    fun test9_localSemanticIndexingIncrementalPauseResumeCancelModelVersionChangeAndHybridSearchZeroUpload() = runBlocking {
        val cloudHits = AtomicInteger(0)
        val (server, stopServer) = startLoopbackJsonServer {
            cloudHits.incrementAndGet()
            """{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"{\"description\":\"unused\",\"scene\":\"\",\"objects\":[],\"ocrText\":\"\",\"tags\":[],\"uncertainty\":\"\",\"fields\":[]}"}}]}"""
        }
        try {
            val pSnow = samplePhoto("ms:901", "snow_2025.jpg", "2025-07-10T10:00:00Z", "500|1700|3840x2160|1")
            val pNight = samplePhoto("ms:902", "night_2026.jpg", "2026-12-10T14:30:00Z", "600|1701|4000x3000|1")
            val pBoard = samplePhoto("ms:903", "board_2026.jpg", "2026-12-15T06:00:00Z", "700|1702|2000x1500|1")
            val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, listOf(pSnow, pNight, pBoard))
            val fakeEmbedder = FakeLocalSemanticEmbedder(modelVersion = "1.0", encodeDelayMs = 40L)

            val controller = app.installTestDependencies(
                photoRepository = fakeRepo,
                secretStorage = InMemoryGallerySecretStore(),
                visionProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true),
                grantCheckerOverride = { _, _, _ -> true },
                embedderOverride = fakeEmbedder
            )
            app.analysisRepository.clearAllAnalysesAndInvalidateTasks()
            app.analysisRepository.clearAllEmbeddings()
            controller.saveModelConfig("http://127.0.0.1:${server.localPort}/v1", "m", 10, "sk-never-called-in-search")
            controller.setLocalSemanticIndexEnabled(true)
            controller.onForegroundStarted(null)
            delay(300)

            // 1. Start indexing, test pause -> resume -> complete
            controller.startIndexAllAccessible(forceRebuild = false)
            delay(30)
            controller.pauseIndexing()
            delay(200)
            controller.resumeIndexing()
            var waited = 0
            while (controller.uiState.value.indexProgress.jobState != SemanticIndexJobState.COMPLETED && waited < 5000) {
                delay(100)
                waited += 100
            }
            assertEquals(SemanticIndexJobState.COMPLETED, controller.uiState.value.indexProgress.jobState)
            assertEquals(3, fakeEmbedder.imageEncodeCount.get())
            assertEquals(3, app.analysisRepository.countValidEmbeddings(fakeEmbedder.modelId, "1.0"))

            // 2. Re-running incremental index MUST skip all 3 unchanged photos (encode count stays 3!)
            app.semanticIndexEngine.resetProgress()
            delay(100)
            controller.startIndexAllAccessible(forceRebuild = false)
            waited = 0
            while (controller.uiState.value.indexProgress.jobState != SemanticIndexJobState.COMPLETED && waited < 5000) {
                delay(50)
                waited += 50
            }
            assertEquals("Incremental re-index must NOT re-encode unchanged photos", 3, fakeEmbedder.imageEncodeCount.get())
            assertEquals(3, controller.uiState.value.indexProgress.skippedAlreadyIndexed)

            // 3. Local natural language search for snow mountain last year -> hits ONLY pSnow with ZERO cloud uploads!
            val searchRes = controller.executeLocalSearchForAap("找去年拍摄的雪山照片").getOrThrow()
            assertEquals(listOf("ms:901"), searchRes.hits.map { it.photo.stableRef })
            assertEquals("Local semantic indexing & search MUST perform ZERO cloud uploads", 0, cloudHits.get())

            // 4. Model version change ("1.0" -> "2.0") invalidates old embeddings cleanly!
            fakeEmbedder.modelVersion = "2.0"
            app.semanticIndexEngine.resetProgress()
            delay(100)
            controller.startIndexAllAccessible(forceRebuild = false)
            waited = 0
            while (controller.uiState.value.indexProgress.jobState != SemanticIndexJobState.COMPLETED && waited < 5000) {
                delay(100)
                waited += 100
            }
            assertEquals(0, app.analysisRepository.countValidEmbeddings(fakeEmbedder.modelId, "1.0"))
            assertEquals(3, app.analysisRepository.countValidEmbeddings(fakeEmbedder.modelId, "2.0"))
            assertEquals(0, cloudHits.get())
        } finally {
            stopServer()
        }
    }

    @Test
    fun test10_openPhotoBeyondFirstPageViaSearchAndAapOpaqueId(): Unit = runBlocking {
        // 0.2 Audit Fix #1: Create 250 photos (> DEFAULT_PAGE_SIZE=180); target photo #240 is beyond page 1!
        val baseMs = Instant.parse("2026-06-01T12:00:00Z").toEpochMilli()
        val allPhotos = (1..250).map { i ->
            PhotoItem(
                stableRef = "ms:$i",
                contentUri = "content://media/external/images/media/$i",
                displayName = if (i == 240) "deep_target_snow.jpg" else "IMG_$i.jpg",
                mimeType = "image/jpeg",
                width = 1920,
                height = 1080,
                sizeBytes = 400_000L,
                dateTakenEpochMs = baseMs - i * 60_000L,
                dateModifiedEpochSec = (baseMs - i * 60_000L) / 1000L,
                versionFingerprint = "v1-$i"
            )
        }
        val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, allPhotos)
        val controller = app.installTestDependencies(fakeRepo, InMemoryGallerySecretStore())
        controller.refreshPhotos()
        delay(250)

        // Page 1 loaded only 180 photos — ms:240 is NOT in loadedPhotos!
        assertEquals(180, controller.uiState.value.loadedPhotos.size)
        assertTrue(controller.uiState.value.loadedPhotos.none { it.stableRef == "ms:240" })

        // 1. Opening directly via search hit / PhotoItem MUST succeed!
        val targetPhoto = allPhotos.first { it.stableRef == "ms:240" }
        controller.openPhoto(targetPhoto)
        assertEquals("ms:240", controller.uiState.value.selectedPhoto?.stableRef)
        controller.closePhotoViewer()

        // 2. Opening via AAP opaquePhotoId MUST resolve across full gallery beyond page 1!
        val opaqueId = app.opaquePhotoTokenMapper.toOpaqueId("ms:240")
        val opened = controller.openPhotoByOpaqueIdSuspend(opaqueId)
        assertTrue("AAP opaquePhotoId beyond page 1 must open directly", opened)
        assertEquals("ms:240", controller.uiState.value.selectedPhoto?.stableRef)
    }

    @Test
    fun test11_foregroundExitPausesLocalIndexingAndClearEpochBlocksLateCommit(): Unit = runBlocking {
        val photos = (1..25).map { i ->
            samplePhoto("ms:fg_$i", "photo_$i.jpg", "2026-07-01T10:00:00Z", "v1-$i")
        }
        val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, photos)
        val slowEmbedder = object : LocalSemanticEmbedder {
            override val modelId = "siglip2-base-patch16-224-int8"
            override val modelVersion = "1.0-slow"
            override val embeddingDimensions = 768
            override val hardwareAcceleration = "CPU"
            override fun isAvailable() = true
            override fun encodeImageBitmap(bitmap224: Bitmap): Result<FloatArray> {
                Thread.sleep(30)
                val v = FloatArray(768); v[0] = 1f
                return Result.success(v)
            }
            override fun encodeImageChwFloat(chwFloat: FloatArray, width: Int, height: Int) = Result.success(FloatArray(768))
            override fun encodeText(query: String) = Result.success(FloatArray(768))
            override fun releaseVisionSession() = Unit
            override fun releaseTextSession() = Unit
            override fun close() = Unit
        }
        app.semanticModelManager.setLocalSemanticIndexEnabled(true)
        app.analysisRepository.clearAllEmbeddings()
        val controller = app.installTestDependencies(fakeRepo, InMemoryGallerySecretStore(), embedderOverride = slowEmbedder)
        controller.onForegroundStarted(null)
        delay(200)

        // Start indexing then simulate exiting foreground -> MUST pause cleanly!
        controller.startIndexAllAccessible(forceRebuild = true)
        delay(120)
        controller.onForegroundStopped()
        delay(200)
        assertEquals(SemanticIndexJobState.PAUSED, controller.uiState.value.indexProgress.jobState)

        // Clear all semantic index -> bumps indexClearEpoch and cancels job; no late writes occur!
        controller.clearAllSemanticIndex()
        delay(250)
        assertEquals(0, app.analysisRepository.countValidEmbeddings(slowEmbedder.modelId, slowEmbedder.modelVersion))

        // Verify clear-epoch guard on saveAnalysisAndCommitTask
        val staleEpoch = app.analysisRepository.currentAnalysisEpoch()
        app.analysisRepository.clearAllAnalysesAndInvalidateTasks()
        val parsed = com.paos.gallery.ai.GalleryVisionProtocol.parse(
            """{"description":"Late write","scene":"office","objects":[],"ocrText":"","tags":[],"uncertainty":"","fields":[]}"""
        )
        val (savedLate, _) = app.analysisRepository.saveAnalysisAndCommitTask(
            photo = photos.first(),
            goal = GalleryVisionGoal.DESCRIBE,
            parsed = parsed,
            modelName = "m",
            taskId = null,
            attemptToken = null,
            canCommitTask = { false },
            expectedAnalysisEpoch = staleEpoch
        )
        assertNull("Late analysis write after clearAllAnalyses MUST be rejected atomically", savedLate)
    }

    @Test
    fun test12_smartCategoriesUserOverrideImageSimilarityAnd3TierDuplicates(): Unit = runBlocking {
        val pMtn1 = samplePhoto("ms:301", "mountain_1.jpg", "2026-08-01T10:00:00Z", "v1").copy(sizeBytes = 900_000L)
        val pMtnExactCopy = samplePhoto("ms:302", "mountain_copy.jpg", "2026-08-01T10:01:00Z", "v1").copy(sizeBytes = 900_000L)
        val pMtnNearCopy = samplePhoto("ms:303", "mountain_small.jpg", "2026-08-02T10:00:00Z", "v1").copy(width = 1280, height = 720, sizeBytes = 420_000L)
        val pFood = samplePhoto("ms:304", "coffee_food.jpg", "2026-08-03T12:00:00Z", "v1").copy(sizeBytes = 650_000L)

        val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, listOf(pMtn1, pMtnExactCopy, pMtnNearCopy, pFood))
        val exactSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        fakeRepo.contentShaByRef["ms:301"] = exactSha
        fakeRepo.contentShaByRef["ms:302"] = exactSha
        fakeRepo.contentShaByRef["ms:303"] = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        fakeRepo.contentShaByRef["ms:304"] = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"

        val fakeEmbedder = object : LocalSemanticEmbedder {
            override val modelId = "siglip2-base-patch16-224-int8"
            override val modelVersion = "1.0-cat-test"
            override val embeddingDimensions = 768
            override val hardwareAcceleration = "CPU"
            override fun isAvailable() = true
            override fun encodeImageBitmap(bitmap224: Bitmap): Result<FloatArray> {
                val px = bitmap224.getPixel(bitmap224.width / 2, bitmap224.height / 2)
                val v = FloatArray(768)
                // FakePhotoSourceRepository colors: default green (80,140,90) vs others; distinguish via R/G/B
                v[0] = 0.99f
                return Result.success(v)
            }
            override fun encodeImageChwFloat(chwFloat: FloatArray, width: Int, height: Int) = Result.success(FloatArray(768))
            override fun encodeText(query: String): Result<FloatArray> {
                val v = FloatArray(768)
                when {
                    query.contains("landscape", true) || query.contains("风景") -> v[0] = 1f
                    query.contains("food", true) || query.contains("美食") -> v[1] = 1f
                    else -> v[5] = 1f
                }
                return Result.success(v)
            }
            override fun releaseVisionSession() = Unit
            override fun releaseTextSession() = Unit
            override fun close() = Unit
        }

        app.semanticModelManager.setLocalSemanticIndexEnabled(true)
        app.analysisRepository.clearAllEmbeddings()
        app.analysisRepository.clearAllClusters()
        val controller = app.installTestDependencies(fakeRepo, InMemoryGallerySecretStore(), embedderOverride = fakeEmbedder)
        controller.onForegroundStarted(null)
        delay(200)

        // Seed distinct embeddings directly (mtn -> dim 0, food -> dim 1)
        val mtnVec = FloatArray(768).apply { this[0] = 1f }
        val foodVec = FloatArray(768).apply { this[1] = 1f }
        app.analysisRepository.upsertEmbedding(pMtn1, fakeEmbedder.modelId, fakeEmbedder.modelVersion, mtnVec)
        app.analysisRepository.upsertEmbedding(pMtnExactCopy, fakeEmbedder.modelId, fakeEmbedder.modelVersion, mtnVec)
        app.analysisRepository.upsertEmbedding(pMtnNearCopy, fakeEmbedder.modelId, fakeEmbedder.modelVersion, mtnVec)
        app.analysisRepository.upsertEmbedding(pFood, fakeEmbedder.modelId, fakeEmbedder.modelVersion, foodVec)

        // Run Smart Categorization + Clustering Scan
        controller.startOrganizeScan(runCategorization = true, runClustering = true, forceRebuild = true)
        var waited = 0
        while (controller.uiState.value.organizeProgress.jobState != OrganizeJobState.COMPLETED && waited < 6000) {
            delay(100)
            waited += 100
        }
        assertEquals(OrganizeJobState.COMPLETED, controller.uiState.value.organizeProgress.jobState)

        // Verify smart categories + user override preservation
        val catReport = controller.getCategoriesSummaryForAap().getOrThrow()
        assertEquals(4, catReport.categorizedPhotos)
        assertEquals(3, catReport.summaries.first { it.category == SmartPhotoCategory.LANDSCAPE }.photoCount)
        assertEquals(1, catReport.summaries.first { it.category == SmartPhotoCategory.FOOD }.photoCount)

        // User overrides pFood: remove FOOD, add ARCHITECTURE -> survives rescan!
        controller.setUserCategoryOverride(pFood, SmartPhotoCategory.FOOD, include = false)
        controller.setUserCategoryOverride(pFood, SmartPhotoCategory.ARCHITECTURE, include = true)
        delay(200)
        val afterOverride = controller.getCategoriesSummaryForAap().getOrThrow()
        assertEquals(0, afterOverride.summaries.first { it.category == SmartPhotoCategory.FOOD }.photoCount)
        assertEquals(1, afterOverride.summaries.first { it.category == SmartPhotoCategory.ARCHITECTURE }.photoCount)

        // Verify Image-to-Image Search excludes reference photo and finds mountain siblings!
        val refOpaque = app.opaquePhotoTokenMapper.toOpaqueId("ms:301")
        val simResp = controller.findSimilarForAap(refOpaque, categoryId = SmartPhotoCategory.LANDSCAPE.id).getOrThrow()
        assertTrue(simResp.hits.none { it.photo.stableRef == "ms:301" })
        assertEquals(setOf("ms:302", "ms:303"), simResp.hits.map { it.photo.stableRef }.toSet())

        // Verify EXACT_DUPLICATE group (ms:301 + ms:302) detected with reclaimable bytes = 900_000 and user best-pick override
        val dupReport = controller.getDuplicateGroupsForAap(includeSimilarOnly = true).getOrThrow()
        val exactGroup = dupReport.groups.firstOrNull { it.tier == PhotoClusterTier.EXACT_DUPLICATE }
        assertNotNull("Exact SHA-256 duplicate group must exist", exactGroup)
        assertEquals(setOf("ms:301", "ms:302"), exactGroup!!.members.map { it.stableRef }.toSet())
        assertEquals(900_000L, exactGroup.reclaimableBytes)

        // User changes recommended best photo inside the group -> persisted!
        controller.selectBestPhotoForGroup(exactGroup.groupId, "ms:302")
        delay(200)
        val updatedGroups = controller.getDuplicateGroupsForAap(includeSimilarOnly = true).getOrThrow().groups
        assertEquals("ms:302", updatedGroups.first { it.groupId == exactGroup.groupId }.activeBestRef)
    }

    @Test
    fun test13_roomV2ToV3MigrationPreservesExistingRowsAndCreatesNewTables() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "gallery-mig-v2-v3-${System.nanoTime()}.db"
        try {
            // Create a real v2 SQLite database manually, seed v2 data, then open via Room v3 with MIGRATION_2_3!
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
                raw.version = 2
                raw.execSQL("CREATE TABLE `photo_analyses` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `goal` TEXT NOT NULL, `status` TEXT NOT NULL, `description` TEXT NOT NULL, `scene` TEXT NOT NULL, `objectsJson` TEXT NOT NULL, `ocrText` TEXT NOT NULL, `tagsJson` TEXT NOT NULL, `fieldsJson` TEXT NOT NULL, `uncertainty` TEXT NOT NULL, `needsConfirmation` INTEGER NOT NULL, `modelName` TEXT NOT NULL, `analyzedAtEpochMs` INTEGER NOT NULL, `sourceId` TEXT NOT NULL, `analysisVersion` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `gallery_tasks` (`id` TEXT NOT NULL, `owner` TEXT NOT NULL, `intent` TEXT NOT NULL, `visionGoal` TEXT NOT NULL, `expires` INTEGER NOT NULL, `phase` TEXT NOT NULL, `resultJson` TEXT, `instance` TEXT NOT NULL, `issued` INTEGER NOT NULL, `attempt` TEXT, `visionVersion` INTEGER NOT NULL, `selectedPhotoRef` TEXT, `selectedPhotoVersion` TEXT, `targetOpaquePhotoId` TEXT, PRIMARY KEY(`id`))")
                raw.execSQL("CREATE TABLE `gallery_receipts` (`owner` TEXT NOT NULL, `tool` TEXT NOT NULL, `key` TEXT NOT NULL, `hash` TEXT NOT NULL, `output` TEXT NOT NULL, PRIMARY KEY(`owner`, `tool`, `key`))")
                raw.execSQL("CREATE TABLE `photo_embeddings` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `dimensions` INTEGER NOT NULL, `embeddingBlob` BLOB NOT NULL, `status` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `photoDateTakenMs` INTEGER NOT NULL, `photoWidth` INTEGER NOT NULL, `photoHeight` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `persisted_picker_uris` (`uri` TEXT NOT NULL, `addedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`uri`))")
                raw.execSQL("INSERT INTO `persisted_picker_uris` VALUES ('content://media/picker/0/media/77', 123456)")
            }
            val migrated = com.paos.gallery.data.GalleryDatabase.build(context, dbName)
            try {
                runBlocking {
                    val uris = migrated.galleryDao().listPersistedPickerUris()
                    assertEquals(listOf("content://media/picker/0/media/77"), uris.map { it.uri })
                    // Confirm all 4 new v3 tables work cleanly after migration
                    assertTrue(migrated.galleryDao().listAllVisualFeatures().isEmpty())
                    assertTrue(migrated.galleryDao().listAllCategories().isEmpty())
                    assertTrue(migrated.galleryDao().listClusterGroups().isEmpty())
                    assertTrue(migrated.galleryDao().listClusterMembers().isEmpty())
                }
            } finally {
                migrated.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun test14_roomV3ToV4MigrationPreservesRowsAndCreatesMultiPhotoTable() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "gallery-mig-v3-v4-${System.nanoTime()}.db"
        try {
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
                raw.version = 3
                raw.execSQL("CREATE TABLE `photo_analyses` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `goal` TEXT NOT NULL, `status` TEXT NOT NULL, `description` TEXT NOT NULL, `scene` TEXT NOT NULL, `objectsJson` TEXT NOT NULL, `ocrText` TEXT NOT NULL, `tagsJson` TEXT NOT NULL, `fieldsJson` TEXT NOT NULL, `uncertainty` TEXT NOT NULL, `needsConfirmation` INTEGER NOT NULL, `modelName` TEXT NOT NULL, `analyzedAtEpochMs` INTEGER NOT NULL, `sourceId` TEXT NOT NULL, `analysisVersion` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `gallery_tasks` (`id` TEXT NOT NULL, `owner` TEXT NOT NULL, `intent` TEXT NOT NULL, `visionGoal` TEXT NOT NULL, `expires` INTEGER NOT NULL, `phase` TEXT NOT NULL, `resultJson` TEXT, `instance` TEXT NOT NULL, `issued` INTEGER NOT NULL, `attempt` TEXT, `visionVersion` INTEGER NOT NULL, `selectedPhotoRef` TEXT, `selectedPhotoVersion` TEXT, `targetOpaquePhotoId` TEXT, PRIMARY KEY(`id`))")
                raw.execSQL("CREATE TABLE `gallery_receipts` (`owner` TEXT NOT NULL, `tool` TEXT NOT NULL, `key` TEXT NOT NULL, `hash` TEXT NOT NULL, `output` TEXT NOT NULL, PRIMARY KEY(`owner`, `tool`, `key`))")
                raw.execSQL("CREATE TABLE `photo_embeddings` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `dimensions` INTEGER NOT NULL, `embeddingBlob` BLOB NOT NULL, `status` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `photoDateTakenMs` INTEGER NOT NULL, `photoWidth` INTEGER NOT NULL, `photoHeight` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `persisted_picker_uris` (`uri` TEXT NOT NULL, `addedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`uri`))")
                raw.execSQL("CREATE TABLE `photo_visual_features` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `dhash64` INTEGER NOT NULL, `ahash64` INTEGER NOT NULL, `contentSha256` TEXT, `sharpnessScore` REAL NOT NULL, `exposureScore` REAL NOT NULL, `overexposedRatio` REAL NOT NULL, `underexposedRatio` REAL NOT NULL, `resolutionScore` REAL NOT NULL, `qualityScore` REAL NOT NULL, `qualityReasonCode` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `photo_categories` (`stableRef` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `confidence` REAL NOT NULL, `source` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`stableRef`, `categoryId`))")
                raw.execSQL("CREATE TABLE `photo_cluster_groups` (`groupId` TEXT NOT NULL, `tier` TEXT NOT NULL, `reasonCode` TEXT NOT NULL, `recommendedBestRef` TEXT NOT NULL, `userSelectedBestRef` TEXT, `reclaimableBytes` INTEGER NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`groupId`))")
                raw.execSQL("CREATE TABLE `photo_cluster_members` (`groupId` TEXT NOT NULL, `stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `similarityToBest` REAL NOT NULL, `dhashHammingToBest` INTEGER NOT NULL, `qualityScore` REAL NOT NULL, `qualityReasonCode` TEXT NOT NULL, PRIMARY KEY(`groupId`, `stableRef`))")
                raw.execSQL("INSERT INTO `photo_categories` VALUES ('ms:88', 'landscape', 'v1', 'user', 'manual', 1.0, 'USER_ADDED', 123456)")
            }
            val migrated = com.paos.gallery.data.GalleryDatabase.build(context, dbName)
            try {
                runBlocking {
                    val cats = migrated.galleryDao().listAllCategories()
                    assertEquals(1, cats.size)
                    assertEquals("ms:88", cats.first().stableRef)
                    assertTrue(migrated.galleryDao().listAllMultiPhotoItems().isEmpty())
                }
            } finally {
                migrated.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun test15_multiPhotoPartialRetrySinglePhotoReanalysisAndLiveRevocation() = runBlocking {
        val p1 = samplePhoto("ms:401", "page1.jpg", "2026-12-20T09:00:00Z", "100|1|1000x800|1")
        val p2 = samplePhoto("ms:402", "page2.jpg", "2026-12-20T09:01:00Z", "100|2|1000x800|1")
        val p3 = samplePhoto("ms:403", "page3.jpg", "2026-12-20T09:02:00Z", "100|3|1000x800|1")
        val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, listOf(p1, p2, p3))
        val secretStore = InMemoryGallerySecretStore()

        val singleUploads = AtomicInteger(0)
        val failThirdOnce = AtomicInteger(1)
        val photo3Access = AtomicReference(PhotoAccessCheckResult.ACCESSIBLE_MATCH)

        val mockProvider = object : com.paos.gallery.ai.GalleryVisionProvider {
            override fun analyzeMultiplePhotos(
                request: com.paos.gallery.ai.MultiPhotoVisionRequest,
                cancelSignal: com.paos.gallery.ai.CancelSignal
            ): Result<com.paos.gallery.ai.GalleryVisionRawResponse> =
                Result.failure(com.paos.gallery.ai.CloudApiHttpException(413, "Use batch"))

            override fun analyzePhoto(
                request: com.paos.gallery.ai.GalleryVisionRequest,
                cancelSignal: com.paos.gallery.ai.CancelSignal
            ): Result<com.paos.gallery.ai.GalleryVisionRawResponse> {
                singleUploads.incrementAndGet()
                val q = request.userQuestion.orEmpty()
                if (q.contains("Photo 3") && failThirdOnce.getAndDecrement() > 0) {
                    return Result.failure(java.io.IOException("Simulated failure on page 3"))
                }
                val raw = """{"description":"Content $q","scene":"doc","objects":["page"],"ocrText":"OCR $q","tags":["doc"],"uncertainty":"","fields":[{"item":"Item $q"}]}"""
                return Result.success(com.paos.gallery.ai.GalleryVisionRawResponse(raw, 200, 10, 20, "mock-v4", 50, 20, 70))
            }

            override fun synthesizeMultiPhotoAnalyses(
                request: com.paos.gallery.ai.MultiPhotoSynthesisRequest,
                cancelSignal: com.paos.gallery.ai.CancelSignal
            ): Result<com.paos.gallery.ai.GalleryVisionRawResponse> {
                val raw = """{"description":"Merged 3 pages","scene":"doc","objects":["page"],"ocrText":"P1 P2 P3","tags":["doc"],"uncertainty":"","conflicts":[],"fields":[{"item":"Task 1","sourcePhotoIndex":1},{"item":"Task 2","sourcePhotoIndex":2},{"item":"Task 3","sourcePhotoIndex":3}]}"""
                return Result.success(com.paos.gallery.ai.GalleryVisionRawResponse(raw, 200, 5, 15, "mock-v4", 90, 40, 130))
            }

            override fun testConnection(
                credentials: com.paos.gallery.model.GalleryModelCredentials,
                cancelSignal: com.paos.gallery.ai.CancelSignal
            ) = com.paos.gallery.ai.GalleryConnectionTestResult(true, 200, 5, "OK")
        }

        val controller = app.installTestDependencies(
            photoRepository = fakeRepo,
            secretStorage = secretStore,
            visionProvider = mockProvider,
            grantCheckerOverride = { _, _, _ -> true },
            photoAccessValidatorOverride = { ref, _ ->
                if (ref == p3.stableRef) photo3Access.get() else PhotoAccessCheckResult.ACCESSIBLE_MATCH
            }
        )
        controller.saveModelConfig("https://mock.gallery.local/v1", "mock-v4", 30, "sk-test-multi-04").getOrThrow()

        // Create a real multi-photo AAP task with allowCrossAppWrites=true
        val caller = CallerContext("phone-agent", setOf("gallery.read", "gallery.write", "gallery.vision"))
        val prepOut = app.tasks.write(
            ToolExecutionContext(
                caller = caller,
                toolName = "gallery.prepare_vision",
                arguments = buildJsonObject {
                    put("intent", "Merge 3 document pages")
                    put("goal", "EXTRACT")
                    put("maxPhotos", 3)
                    put("allowCrossAppWrites", true)
                },
                idempotencyKey = "multi-idem-${java.util.UUID.randomUUID()}",
                canonicalArgsHash = "hash-multi-1"
            ),
            instance = "inst-v4"
        )
        val taskId = prepOut.output.getValue("taskId").jsonPrimitive.content
        val claimed = requireNotNull(app.tasks.claim(taskId))

        controller.openMultiPhotoSessionWithPhotos(listOf(p1, p2, p3), boundTask = claimed)
        delay(200)
        // Reorder page 2 above page 1 before confirming upload
        controller.moveMultiPhotoItem(1, 0)
        assertEquals(p2.stableRef, controller.uiState.value.multiPhotoSession!!.items[0].photo.stableRef)
        assertEquals(p1.stableRef, controller.uiState.value.multiPhotoSession!!.items[1].photo.stableRef)

        // Run 1 -> PartialFailure (photos 1 & 2 succeed, photo 3 fails)
        controller.confirmAndRunMultiPhotoAnalysis(retryFailedOnly = false)
        var waited = 0
        while (controller.uiState.value.multiPhotoSession?.isRunning == true && waited < 6000) {
            delay(50); waited += 50
        }
        val afterRun1 = controller.uiState.value.multiPhotoSession!!
        assertEquals(2, afterRun1.completedCount)
        assertEquals(1, afterRun1.failedCount)
        assertTrue(afterRun1.canRetryFailedOnly)
        assertEquals(3, singleUploads.get())

        // Run 2 -> Retry Failed Only: ONLY photo 3 uploads (1 upload, 2 reused!) and commits AAP task!
        singleUploads.set(0)
        controller.confirmAndRunMultiPhotoAnalysis(retryFailedOnly = true)
        waited = 0
        while (controller.uiState.value.multiPhotoSession?.isRunning == true && waited < 6000) {
            delay(50); waited += 50
        }
        val afterRun2 = controller.uiState.value.multiPhotoSession!!
        assertEquals(1, singleUploads.get())
        assertEquals(2, afterRun2.result?.telemetry?.reusedCompletedPhotos)
        assertTrue(afterRun2.handoffCommitted)

        // Verify AAP visionResult carries readOnlyVisionOnly=false, photoCount=3, sources.size=3
        val aapRes1 = app.tasks.visionResult(taskId, "phone-agent")
        assertEquals("COMPLETED", aapRes1["status"]?.jsonPrimitive?.content)
        assertEquals("false", aapRes1["readOnlyVisionOnly"]?.jsonPrimitive?.content)
        assertEquals("3", aapRes1["photoCount"]?.jsonPrimitive?.content)
        assertEquals("1", aapRes1["version"]?.jsonPrimitive?.content)

        // Run 3 -> Single-photo re-analysis of photo #1 ONLY -> 1 upload, version bumps to 2!
        singleUploads.set(0)
        controller.confirmAndRunMultiPhotoAnalysis(retryFailedOnly = false, reanalyzeSingleRef = p1.stableRef)
        waited = 0
        while (controller.uiState.value.multiPhotoSession?.isRunning == true && waited < 6000) {
            delay(50); waited += 50
        }
        assertEquals(1, singleUploads.get())
        val aapRes2 = app.tasks.visionResult(taskId, "phone-agent")
        assertEquals("2", aapRes2["version"]?.jsonPrimitive?.content)

        // Revoking access to photo #3 MUST immediately invalidate & cancel the multi-photo task!
        photo3Access.set(PhotoAccessCheckResult.DELETED_OR_REVOKED)
        val afterRevoke = app.tasks.visionResult(taskId, "phone-agent")
        assertEquals("CANCELLED", afterRevoke["status"]?.jsonPrimitive?.content)
        assertNull(afterRevoke["answer"])
    }

    @Test
    fun test16_auditFixDynamicReclaimableBytesOnBestPhotoChangeAndEpochGuards() = runBlocking {
        // Two near-duplicate photos of DIFFERENT sizes (900KB vs 250KB)
        val bigPhoto = samplePhoto("ms:501", "big.jpg", "2026-12-20T10:00:00Z", "900000|1|1600x1200|1").copy(sizeBytes = 900_000L)
        val smallPhoto = samplePhoto("ms:502", "small.jpg", "2026-12-20T10:00:05Z", "250000|2|1600x1200|1").copy(sizeBytes = 250_000L)
        val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, listOf(bigPhoto, smallPhoto))
        val controller = app.installTestDependencies(
            photoRepository = fakeRepo,
            secretStorage = InMemoryGallerySecretStore(),
            embedderOverride = FakeLocalSemanticEmbedder()
        )
        val db = app.analysisRepository
        val group = com.paos.gallery.model.PhotoClusterGroup(
            groupId = "grp-dyn-1",
            tier = PhotoClusterTier.NEAR_DUPLICATE,
            reasonCode = "NEAR_DUPLICATE_PERCEPTUAL_AND_SEMANTIC",
            recommendedBestRef = bigPhoto.stableRef,
            userSelectedBestRef = null,
            reclaimableBytes = 250_000L,
            modelId = "siglip2-base-patch16-224-int8",
            modelVersion = "1.0",
            updatedAtEpochMs = System.currentTimeMillis(),
            members = listOf(
                com.paos.gallery.model.PhotoClusterMember("grp-dyn-1", bigPhoto.stableRef, bigPhoto, "ph_1", 1f, 0, 0.9f, "BALANCED", true, false),
                com.paos.gallery.model.PhotoClusterMember("grp-dyn-1", smallPhoto.stableRef, smallPhoto, "ph_2", 0.98f, 2, 0.8f, "BALANCED", false, false)
            )
        )
        db.replaceClusters(
            listOf(group),
            mapOf(bigPhoto.stableRef to bigPhoto.versionFingerprint, smallPhoto.stableRef to smallPhoto.versionFingerprint)
        )
        val photoMap = mapOf(bigPhoto.stableRef to bigPhoto, smallPhoto.stableRef to smallPhoto)

        // Initially keeping bigPhoto (900KB) -> reclaimable = 250KB
        val initial = db.listPersistedClusterGroups(photoMap, app.opaquePhotoTokenMapper::toOpaqueId).single()
        assertEquals(250_000L, initial.reclaimableBytes)

        // User chooses smallPhoto (250KB) as best -> reclaimable dynamically recomputes to 900KB!
        db.setUserBestPhotoForGroup("grp-dyn-1", smallPhoto.stableRef)
        val updated = db.listPersistedClusterGroups(photoMap, app.opaquePhotoTokenMapper::toOpaqueId).single()
        assertEquals(smallPhoto.stableRef, updated.activeBestRef)
        assertEquals(900_000L, updated.reclaimableBytes)

        // Audit Fix #5: Disabling local semantic index bumps epochs so stale writes are atomically rejected!
        val staleIndexEpoch = db.currentIndexEpoch()
        val staleClusterEpoch = db.currentClusterEpoch()
        controller.setLocalSemanticIndexEnabled(false)
        assertFalse(
            "Stale embedding write after consent disable must be rejected",
            db.upsertEmbedding(bigPhoto, "siglip2", "1.0", FloatArray(16) { 1f }, expectedIndexEpoch = staleIndexEpoch)
        )
        assertFalse(
            "Stale cluster write after consent disable must be rejected",
            db.replaceClusters(emptyList(), emptyMap(), expectedClusterEpoch = staleClusterEpoch)
        )
    }

    @Test
    fun test17_roomV4ToV5MigrationPreservesRowsAndCreatesVirtualAlbumTables() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "gallery-mig-v4-v5-${System.nanoTime()}.db"
        try {
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
                raw.version = 4
                raw.execSQL("CREATE TABLE `photo_analyses` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `goal` TEXT NOT NULL, `status` TEXT NOT NULL, `description` TEXT NOT NULL, `scene` TEXT NOT NULL, `objectsJson` TEXT NOT NULL, `ocrText` TEXT NOT NULL, `tagsJson` TEXT NOT NULL, `fieldsJson` TEXT NOT NULL, `uncertainty` TEXT NOT NULL, `needsConfirmation` INTEGER NOT NULL, `modelName` TEXT NOT NULL, `analyzedAtEpochMs` INTEGER NOT NULL, `sourceId` TEXT NOT NULL, `analysisVersion` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `gallery_tasks` (`id` TEXT NOT NULL, `owner` TEXT NOT NULL, `intent` TEXT NOT NULL, `visionGoal` TEXT NOT NULL, `expires` INTEGER NOT NULL, `phase` TEXT NOT NULL, `resultJson` TEXT, `instance` TEXT NOT NULL, `issued` INTEGER NOT NULL, `attempt` TEXT, `visionVersion` INTEGER NOT NULL, `selectedPhotoRef` TEXT, `selectedPhotoVersion` TEXT, `targetOpaquePhotoId` TEXT, `maxPhotos` INTEGER NOT NULL DEFAULT 1, `allowCrossAppWrites` INTEGER NOT NULL DEFAULT 0, `candidateOpaquePhotoIdsJson` TEXT, `selectedPhotoRefsJson` TEXT, PRIMARY KEY(`id`))")
                raw.execSQL("CREATE TABLE `gallery_receipts` (`owner` TEXT NOT NULL, `tool` TEXT NOT NULL, `key` TEXT NOT NULL, `hash` TEXT NOT NULL, `output` TEXT NOT NULL, PRIMARY KEY(`owner`, `tool`, `key`))")
                raw.execSQL("CREATE TABLE `photo_embeddings` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `dimensions` INTEGER NOT NULL, `embeddingBlob` BLOB NOT NULL, `status` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `photoDateTakenMs` INTEGER NOT NULL, `photoWidth` INTEGER NOT NULL, `photoHeight` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `persisted_picker_uris` (`uri` TEXT NOT NULL, `addedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`uri`))")
                raw.execSQL("CREATE TABLE `photo_visual_features` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `dhash64` INTEGER NOT NULL, `ahash64` INTEGER NOT NULL, `contentSha256` TEXT, `sharpnessScore` REAL NOT NULL, `exposureScore` REAL NOT NULL, `overexposedRatio` REAL NOT NULL, `underexposedRatio` REAL NOT NULL, `resolutionScore` REAL NOT NULL, `qualityScore` REAL NOT NULL, `qualityReasonCode` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `photo_categories` (`stableRef` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `confidence` REAL NOT NULL, `source` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`stableRef`, `categoryId`))")
                raw.execSQL("CREATE TABLE `photo_cluster_groups` (`groupId` TEXT NOT NULL, `tier` TEXT NOT NULL, `reasonCode` TEXT NOT NULL, `recommendedBestRef` TEXT NOT NULL, `userSelectedBestRef` TEXT, `reclaimableBytes` INTEGER NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`groupId`))")
                raw.execSQL("CREATE TABLE `photo_cluster_members` (`groupId` TEXT NOT NULL, `stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `similarityToBest` REAL NOT NULL, `dhashHammingToBest` INTEGER NOT NULL, `qualityScore` REAL NOT NULL, `qualityReasonCode` TEXT NOT NULL, PRIMARY KEY(`groupId`, `stableRef`))")
                raw.execSQL("CREATE TABLE `multi_photo_task_items` (`sessionId` TEXT NOT NULL, `pageOrder` INTEGER NOT NULL, `stableRef` TEXT NOT NULL, `opaquePhotoId` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `status` TEXT NOT NULL, `perPhotoSourceId` TEXT, `perPhotoVersion` INTEGER NOT NULL, `resultJson` TEXT, `errorMessage` TEXT, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, `stableRef`))")
                raw.execSQL("INSERT INTO `multi_photo_task_items` VALUES ('sess-v4', 1, 'ms:99', 'ph_99', 'v1', 'COMPLETED', 'src-99', 1, '{}', NULL, 123456)")
            }
            val migrated = com.paos.gallery.data.GalleryDatabase.build(context, dbName)
            try {
                runBlocking {
                    val items = migrated.galleryDao().listAllMultiPhotoItems()
                    assertEquals(1, items.size)
                    assertEquals("ms:99", items.first().stableRef)
                    // Gallery 0.5.1 Section 2.2: Legacy v4 multi-photo cache rows MUST be invalidated on upgrade!
                    assertEquals("LEGACY_INVALIDATED", items.first().extractionScope)
                    assertNull("Legacy v4 resultJson MUST be cleared to eliminate 0.4 merged-OCR contamination!", items.first().resultJson)
                    assertTrue(migrated.galleryDao().listVirtualAlbums().isEmpty())
                    assertTrue(migrated.galleryDao().listAllVirtualAlbumPhotos().isEmpty())
                    assertTrue(migrated.galleryDao().listRecentAlbumChangeLogs().isEmpty())
                }
            } finally {
                migrated.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun test18_virtualAlbumsCrudMultiMembershipIdempotencyUndoAndMissingRefResilience() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, GalleryDatabase::class.java).build()
        try {
            val repo = GalleryAnalysisRepository(db)
            val p1 = samplePhoto("ms:601", "trip_1.jpg", "2026-10-01T10:00:00Z", "v1-601")
            val p2 = samplePhoto("ms:602", "trip_2.jpg", "2026-10-02T10:00:00Z", "v1-602")
            val p3 = samplePhoto("ms:603", "work_1.jpg", "2026-10-03T10:00:00Z", "v1-603")
            val photoMap = mapOf(p1.stableRef to p1, p2.stableRef to p2, p3.stableRef to p3)
            val opaque: (String) -> String = { "ph_${it.removePrefix("ms:")}" }

            // 1. Create two virtual albums sharing the SAME photo p1 (many-to-many reference-only!)
            val tripRes = repo.createVirtualAlbum(
                name = "Japan Trip",
                description = "Autumn travel highlights",
                theme = com.paos.gallery.model.VirtualAlbumTheme.TRAVEL,
                initialPhotos = listOf(p1, p2),
                isManualOverride = true,
                photosByRef = photoMap,
                opaqueIdMapper = opaque
            )
            val tripAlbum = requireNotNull(tripRes.album)
            assertEquals(2, tripAlbum.photoCount)
            assertEquals(p1.stableRef, tripAlbum.coverPhoto?.stableRef)

            val favRes = repo.createVirtualAlbum(
                name = "Favorites",
                description = "Top picks",
                theme = com.paos.gallery.model.VirtualAlbumTheme.FAVORITES,
                initialPhotos = listOf(p1),
                isManualOverride = true,
                photosByRef = photoMap,
                opaqueIdMapper = opaque
            )
            assertEquals(1, requireNotNull(favRes.album).photoCount)

            // 2. Rename album -> verify revision increments & undo restores original name!
            val renamed = repo.updateVirtualAlbum(
                albumId = tripAlbum.albumId,
                newName = "Kyoto 2026",
                newDescription = null,
                newTheme = null,
                expectedRevision = tripAlbum.revision,
                photosByRef = photoMap,
                opaqueIdMapper = opaque
            )
            assertEquals("Kyoto 2026", renamed.album?.name)
            assertEquals(tripAlbum.revision + 1, renamed.album?.revision)
            val renameUndo = repo.undoAlbumChange(renamed.changeId, photoMap, opaque)
            assertEquals("Japan Trip", renameUndo.album?.name)

            // 3. Revision mismatch MUST fail cleanly without mutating
            var revFailed = false
            try {
                repo.updateVirtualAlbum(
                    albumId = tripAlbum.albumId,
                    newName = "Stale",
                    newDescription = null,
                    newTheme = null,
                    expectedRevision = 999,
                    photosByRef = photoMap,
                    opaqueIdMapper = opaque
                )
            } catch (_: IllegalStateException) {
                revFailed = true
            }
            assertTrue("Stale expectedRevision must be rejected", revFailed)

            // 4. Duplicate add is idempotent (skipped=1, added=1), remove + undo restores photo!
            val addRes = repo.addPhotosToVirtualAlbum(tripAlbum.albumId, listOf(p1, p3), false, photoMap, opaque)
            assertEquals(1, addRes.addedCount)
            assertEquals(1, addRes.skippedCount)
            assertEquals(3, addRes.album?.photoCount)

            val remRes = repo.removePhotosFromVirtualAlbum(tripAlbum.albumId, listOf(p2.stableRef), photoMap, opaque)
            assertEquals(1, remRes.removedCount)
            assertEquals(2, remRes.album?.photoCount)
            val undoRem = repo.undoAlbumChange(remRes.changeId, photoMap, opaque)
            assertEquals(3, undoRem.album?.photoCount)

            // 5. Missing/revoked photo reference is tracked as missingPhotoCount without breaking album or deleting user refs!
            val partialPhotoMap = mapOf(p1.stableRef to p1, p3.stableRef to p3) // p2 temporarily revoked
            val listed = repo.listVirtualAlbums(partialPhotoMap, opaque)
            val tripListed = listed.first { it.albumId == tripAlbum.albumId }
            assertEquals(2, tripListed.photoCount)
            assertEquals(1, tripListed.missingPhotoCount)

            // 6. Delete virtual album + undo restores album AND all 3 photo references!
            val delRes = repo.deleteVirtualAlbum(tripAlbum.albumId)
            assertTrue(repo.listVirtualAlbums(photoMap, opaque).none { it.albumId == tripAlbum.albumId })
            val undoDel = repo.undoAlbumChange(delRes.changeId, photoMap, opaque)
            assertEquals("Japan Trip", undoDel.album?.name)
            assertEquals(3, undoDel.album?.photoCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun test19_multiPhotoMidBatchLiveGrantRevocationStopsUploadsAndConfirmDialogTracksScope() = runBlocking {
        val p1 = samplePhoto("ms:701", "doc1.jpg", "2026-12-21T09:00:00Z", "100|1|1000x800|1")
        val p2 = samplePhoto("ms:702", "doc2.jpg", "2026-12-21T09:01:00Z", "100|2|1000x800|1")
        val p3 = samplePhoto("ms:703", "doc3.jpg", "2026-12-21T09:02:00Z", "100|3|1000x800|1")
        val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, listOf(p1, p2, p3))
        val grantAllowed = AtomicBoolean(true)
        val uploadCalls = AtomicInteger(0)
        val synthCalls = AtomicInteger(0)

        val mockProvider = object : com.paos.gallery.ai.GalleryVisionProvider {
            override fun analyzeMultiplePhotos(
                request: com.paos.gallery.ai.MultiPhotoVisionRequest,
                cancelSignal: com.paos.gallery.ai.CancelSignal
            ): Result<com.paos.gallery.ai.GalleryVisionRawResponse> =
                Result.failure(com.paos.gallery.ai.CloudApiHttpException(413, "Force sequential batch"))

            override fun analyzePhoto(
                request: com.paos.gallery.ai.GalleryVisionRequest,
                cancelSignal: com.paos.gallery.ai.CancelSignal
            ): Result<com.paos.gallery.ai.GalleryVisionRawResponse> {
                val n = uploadCalls.incrementAndGet()
                // Revoke live gallery.vision grant immediately after photo #1 finishes!
                if (n == 1) grantAllowed.set(false)
                val raw = """{"description":"Doc $n","scene":"doc","objects":[],"ocrText":"OCR $n","tags":[],"uncertainty":"","fields":[]}"""
                return Result.success(com.paos.gallery.ai.GalleryVisionRawResponse(raw, 200, 5, 10, "mock-v5", 40, 10, 50))
            }

            override fun synthesizeMultiPhotoAnalyses(
                request: com.paos.gallery.ai.MultiPhotoSynthesisRequest,
                cancelSignal: com.paos.gallery.ai.CancelSignal
            ): Result<com.paos.gallery.ai.GalleryVisionRawResponse> {
                synthCalls.incrementAndGet()
                val raw = """{"description":"Should never run","scene":"doc","objects":[],"ocrText":"","tags":[],"uncertainty":"","fields":[]}"""
                return Result.success(com.paos.gallery.ai.GalleryVisionRawResponse(raw, 200, 5, 10, "mock-v5", 40, 10, 50))
            }

            override fun testConnection(
                credentials: com.paos.gallery.model.GalleryModelCredentials,
                cancelSignal: com.paos.gallery.ai.CancelSignal
            ) = com.paos.gallery.ai.GalleryConnectionTestResult(true, 200, 5, "OK")
        }

        val controller = app.installTestDependencies(
            photoRepository = fakeRepo,
            secretStorage = InMemoryGallerySecretStore(),
            visionProvider = mockProvider,
            grantCheckerOverride = { _, _, _ -> grantAllowed.get() }
        )
        controller.saveModelConfig("https://mock.gallery.local/v1", "mock-v5", 30, "sk-test-v5-revoke").getOrThrow()

        val caller = CallerContext("phone-agent", setOf("gallery.read", "gallery.write", "gallery.vision"))
        val prepOut = app.tasks.write(
            ToolExecutionContext(
                caller = caller,
                toolName = "gallery.prepare_vision",
                arguments = buildJsonObject {
                    put("intent", "Analyze 3 pages")
                    put("goal", "EXTRACT")
                    put("maxPhotos", 3)
                    put("allowCrossAppWrites", true)
                },
                idempotencyKey = "v5-rev-${java.util.UUID.randomUUID()}",
                canonicalArgsHash = "hash-v5-rev"
            ),
            instance = "inst-v5"
        )
        val taskId = prepOut.output.getValue("taskId").jsonPrimitive.content
        val claimed = requireNotNull(app.tasks.claim(taskId))

        controller.openMultiPhotoSessionWithPhotos(listOf(p1, p2, p3), boundTask = claimed)
        delay(150)

        // Verify explicit confirmation scope tracking for FULL_RUN and REANALYZE_SINGLE
        controller.requestMultiPhotoUploadConfirmation(com.paos.gallery.model.MultiPhotoConfirmMode.REANALYZE_SINGLE, p2.stableRef)
        val confirmSnap = controller.uiState.value.multiPhotoSession!!
        assertTrue(confirmSnap.pendingUploadConfirmation)
        assertEquals(com.paos.gallery.model.MultiPhotoConfirmMode.REANALYZE_SINGLE, confirmSnap.pendingConfirmMode)
        assertEquals(1, confirmSnap.pendingUploadCount)
        assertEquals(p2.stableRef, confirmSnap.pendingReanalyzeRef)
        controller.dismissMultiPhotoUploadConfirmation()

        // Execute multi-photo batch: grant revokes right after photo #1 -> photos #2/#3 & synthesis MUST NOT run!
        controller.confirmAndRunMultiPhotoAnalysis(retryFailedOnly = false)
        var waited = 0
        while (controller.uiState.value.multiPhotoSession?.isRunning == true && waited < 6000) {
            delay(50); waited += 50
        }
        assertEquals("Mid-batch grant revocation MUST immediately block photo #2 & #3 uploads!", 1, uploadCalls.get())
        assertEquals("Mid-batch grant revocation MUST immediately block text synthesis!", 0, synthCalls.get())
        val finalSession = controller.uiState.value.multiPhotoSession!!
        assertFalse("Revoked task MUST NOT commit handoff", finalSession.handoffCommitted)
    }

    @Test
    fun test20_roomV5ToV6MigrationInvalidatesLegacyCacheWhilePreservingVirtualAlbums() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "gallery-mig-v5-v6-${System.nanoTime()}.db"
        try {
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
                raw.version = 5
                raw.execSQL("CREATE TABLE `photo_analyses` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `goal` TEXT NOT NULL, `status` TEXT NOT NULL, `description` TEXT NOT NULL, `scene` TEXT NOT NULL, `objectsJson` TEXT NOT NULL, `ocrText` TEXT NOT NULL, `tagsJson` TEXT NOT NULL, `fieldsJson` TEXT NOT NULL, `uncertainty` TEXT NOT NULL, `needsConfirmation` INTEGER NOT NULL, `modelName` TEXT NOT NULL, `analyzedAtEpochMs` INTEGER NOT NULL, `sourceId` TEXT NOT NULL, `analysisVersion` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `gallery_tasks` (`id` TEXT NOT NULL, `owner` TEXT NOT NULL, `intent` TEXT NOT NULL, `visionGoal` TEXT NOT NULL, `expires` INTEGER NOT NULL, `phase` TEXT NOT NULL, `resultJson` TEXT, `instance` TEXT NOT NULL, `issued` INTEGER NOT NULL, `attempt` TEXT, `visionVersion` INTEGER NOT NULL, `selectedPhotoRef` TEXT, `selectedPhotoVersion` TEXT, `targetOpaquePhotoId` TEXT, `maxPhotos` INTEGER NOT NULL DEFAULT 1, `allowCrossAppWrites` INTEGER NOT NULL DEFAULT 0, `candidateOpaquePhotoIdsJson` TEXT, `selectedPhotoRefsJson` TEXT, PRIMARY KEY(`id`))")
                raw.execSQL("CREATE TABLE `gallery_receipts` (`owner` TEXT NOT NULL, `tool` TEXT NOT NULL, `key` TEXT NOT NULL, `hash` TEXT NOT NULL, `output` TEXT NOT NULL, PRIMARY KEY(`owner`, `tool`, `key`))")
                raw.execSQL("CREATE TABLE `photo_embeddings` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `dimensions` INTEGER NOT NULL, `embeddingBlob` BLOB NOT NULL, `status` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `photoDateTakenMs` INTEGER NOT NULL, `photoWidth` INTEGER NOT NULL, `photoHeight` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `persisted_picker_uris` (`uri` TEXT NOT NULL, `addedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`uri`))")
                raw.execSQL("CREATE TABLE `photo_visual_features` (`stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `dhash64` INTEGER NOT NULL, `ahash64` INTEGER NOT NULL, `contentSha256` TEXT, `sharpnessScore` REAL NOT NULL, `exposureScore` REAL NOT NULL, `overexposedRatio` REAL NOT NULL, `underexposedRatio` REAL NOT NULL, `resolutionScore` REAL NOT NULL, `qualityScore` REAL NOT NULL, `qualityReasonCode` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`stableRef`))")
                raw.execSQL("CREATE TABLE `photo_categories` (`stableRef` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `confidence` REAL NOT NULL, `source` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`stableRef`, `categoryId`))")
                raw.execSQL("CREATE TABLE `photo_cluster_groups` (`groupId` TEXT NOT NULL, `tier` TEXT NOT NULL, `reasonCode` TEXT NOT NULL, `recommendedBestRef` TEXT NOT NULL, `userSelectedBestRef` TEXT, `reclaimableBytes` INTEGER NOT NULL, `modelId` TEXT NOT NULL, `modelVersion` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`groupId`))")
                raw.execSQL("CREATE TABLE `photo_cluster_members` (`groupId` TEXT NOT NULL, `stableRef` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `similarityToBest` REAL NOT NULL, `dhashHammingToBest` INTEGER NOT NULL, `qualityScore` REAL NOT NULL, `qualityReasonCode` TEXT NOT NULL, PRIMARY KEY(`groupId`, `stableRef`))")
                raw.execSQL("CREATE TABLE `multi_photo_task_items` (`sessionId` TEXT NOT NULL, `pageOrder` INTEGER NOT NULL, `stableRef` TEXT NOT NULL, `opaquePhotoId` TEXT NOT NULL, `versionFingerprint` TEXT NOT NULL, `status` TEXT NOT NULL, `perPhotoSourceId` TEXT, `perPhotoVersion` INTEGER NOT NULL, `resultJson` TEXT, `errorMessage` TEXT, `updatedAtEpochMs` INTEGER NOT NULL, `extractionScope` TEXT NOT NULL, `goal` TEXT NOT NULL, `modelFingerprint` TEXT NOT NULL, PRIMARY KEY(`sessionId`, `stableRef`))")
                raw.execSQL("CREATE TABLE `virtual_albums` (`albumId` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, `themeTag` TEXT NOT NULL, `coverPhotoRef` TEXT, `createdAtEpochMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `revision` INTEGER NOT NULL, PRIMARY KEY(`albumId`))")
                raw.execSQL("CREATE TABLE `virtual_album_photos` (`albumId` TEXT NOT NULL, `stableRef` TEXT NOT NULL, `addedAtEpochMs` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `versionAtAdd` TEXT NOT NULL, `isManualOverride` INTEGER NOT NULL, PRIMARY KEY(`albumId`, `stableRef`))")
                raw.execSQL("CREATE TABLE `album_change_logs` (`changeId` TEXT NOT NULL, `albumId` TEXT NOT NULL, `albumNameSnapshot` TEXT NOT NULL, `actionType` TEXT NOT NULL, `summary` TEXT NOT NULL, `undoPayloadJson` TEXT, `undone` INTEGER NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`changeId`))")
                // Seed v5 polluted multi-photo row AND user's manual virtual album!
                raw.execSQL("INSERT INTO `multi_photo_task_items` VALUES ('sess-v5', 1, 'ms:55', 'ph_55', 'v1', 'COMPLETED', 'src-55', 1, '{\"ocrText\":\"POLLUTED\"}', NULL, 123456, 'INDEPENDENT_SINGLE', 'EXTRACT', 'https://m|v')")
                raw.execSQL("INSERT INTO `virtual_albums` VALUES ('alb-keep', 'Manual Travel', 'User album', 'travel', 'ms:55', 1000, 2000, 2)")
                raw.execSQL("INSERT INTO `virtual_album_photos` VALUES ('alb-keep', 'ms:55', 1000, 0, 'v1', 1)")
            }
            val migrated = com.paos.gallery.data.GalleryDatabase.build(context, dbName)
            try {
                runBlocking {
                    val items = migrated.galleryDao().listAllMultiPhotoItems()
                    assertEquals(1, items.size)
                    assertEquals("LEGACY_INVALIDATED", items.first().extractionScope)
                    assertNull("v5 row lacking questionHash MUST be invalidated on v5->v6 upgrade!", items.first().resultJson)
                    // User's manually organized virtual album MUST be 100% preserved!
                    val albums = migrated.galleryDao().listVirtualAlbums()
                    assertEquals(1, albums.size)
                    assertEquals("Manual Travel", albums.first().name)
                    assertEquals(1, migrated.galleryDao().listVirtualAlbumPhotos("alb-keep").size)
                }
            } finally {
                migrated.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun test21_virtualAlbumUndoConflictProtectionBlocksStaleRollbacks() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, GalleryDatabase::class.java).build()
        try {
            val repo = GalleryAnalysisRepository(db)
            val p1 = samplePhoto("ms:811", "a.jpg", "2026-10-01T10:00:00Z", "v1-811")
            val p2 = samplePhoto("ms:812", "b.jpg", "2026-10-02T10:00:00Z", "v1-812")
            val photoMap = mapOf(p1.stableRef to p1, p2.stableRef to p2)
            val opaque: (String) -> String = { "ph_${it.removePrefix("ms:")}" }

            // 1. Create (rev=1, cCreate) -> Add p2 (rev=2, cAdd) -> Undoing old cCreate MUST be rejected!
            val created = repo.createVirtualAlbum("Trip A", "", com.paos.gallery.model.VirtualAlbumTheme.TRAVEL, listOf(p1), true, photoMap, opaque)
            val aid = created.album!!.albumId
            val added = repo.addPhotosToVirtualAlbum(aid, listOf(p2), true, photoMap, opaque)
            assertEquals(2, added.album!!.revision)

            var createUndoBlocked = false
            try {
                repo.undoAlbumChange(created.changeId, photoMap, opaque)
            } catch (_: GalleryAnalysisRepository.AlbumUndoConflictException) {
                createUndoBlocked = true
            }
            assertTrue("Undoing CREATE after later photo additions MUST be rejected!", createUndoBlocked)
            assertEquals("Both photos must remain intact!", 2, repo.getVirtualAlbum(aid, photoMap, opaque)!!.photoCount)

            // 2. Rename Trip A -> Trip B (rev=3, cRename1) -> Rename Trip B -> Trip C (rev=4, cRename2)
            val rename1 = repo.updateVirtualAlbum(aid, newName = "Trip B", photosByRef = photoMap, opaqueIdMapper = opaque)
            val rename2 = repo.updateVirtualAlbum(aid, newName = "Trip C", photosByRef = photoMap, opaqueIdMapper = opaque)
            assertEquals(4, rename2.album!!.revision)

            // Undoing older rename1 (A->B) MUST be rejected so Trip C is NOT silently overwritten!
            var staleRenameBlocked = false
            try {
                repo.undoAlbumChange(rename1.changeId, photoMap, opaque)
            } catch (_: GalleryAnalysisRepository.AlbumUndoConflictException) {
                staleRenameBlocked = true
            }
            assertTrue("Undoing stale rename MUST be rejected!", staleRenameBlocked)
            assertEquals("Trip C", repo.getVirtualAlbum(aid, photoMap, opaque)!!.name)

            // Undoing older addPhotos (cAdd) after later renames MUST also be rejected!
            var staleAddBlocked = false
            try {
                repo.undoAlbumChange(added.changeId, photoMap, opaque)
            } catch (_: GalleryAnalysisRepository.AlbumUndoConflictException) {
                staleAddBlocked = true
            }
            assertTrue("Undoing stale addPhotos after later edits MUST be rejected!", staleAddBlocked)

            // 3. Undoing the LATEST change (rename2: B->C) SUCCEEDS cleanly and restores Trip B!
            val latestUndo = repo.undoAlbumChange(rename2.changeId, photoMap, opaque)
            assertEquals("Trip B", latestUndo.album?.name)
        } finally {
            db.close()
        }
    }

    @Test
    fun test22_reorderingMultiPhotoRowsKeepsTheirThumbnails() {
        val first = samplePhoto("ms:801", "page1.jpg", "2026-12-20T09:00:00Z", "100|1|1000x800|1")
        val second = samplePhoto("ms:802", "page2.jpg", "2026-12-20T09:01:00Z", "100|2|1000x800|1")
        val photos = listOf(first, second)
        val repo = FakePhotoSourceRepository(PhotoAccessLevel.FULL_ACCESS, photos)
        val controller = app.installTestDependencies(
            photoRepository = repo,
            secretStorage = InMemoryGallerySecretStore(),
            visionProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true),
            grantCheckerOverride = { _, _, _ -> true }
        )
        composeRule.activityRule.scenario.recreate()
        composeRule.waitUntil(10_000L) {
            composeRule.onAllNodesWithTag("photo_tile_ms:801").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        val before = repo.thumbnailLoads.get()
        controller.openMultiPhotoSessionWithPhotos(photos)
        composeRule.waitUntil(10_000L) {
            composeRule.onAllNodesWithTag("btn_multi_back").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("#1 · page1.jpg").assertExists()
        composeRule.waitForIdle()
        assertEquals(before + photos.size, repo.thumbnailLoads.get())

        composeRule.runOnIdle { controller.moveMultiPhotoItem(0, 1) }
        composeRule.onNodeWithText("#1 · page2.jpg").assertExists()
        composeRule.onNodeWithText("#2 · page1.jpg").assertExists()
        composeRule.waitForIdle()
        assertEquals("Reordering must not reload either photo", before + photos.size, repo.thumbnailLoads.get())
    }

    private fun startLoopbackJsonServer(bodyProvider: () -> String): Pair<ServerSocket, () -> Unit> {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val pool = Executors.newCachedThreadPool()
        pool.execute {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                pool.execute {
                    sock.use { s ->
                        runCatching {
                            val input = BufferedInputStream(s.getInputStream())
                            val headerBuf = StringBuilder()
                            while (true) {
                                val b = input.read()
                                if (b == -1) break
                                headerBuf.append(b.toChar())
                                if (headerBuf.endsWith("\r\n\r\n")) break
                            }
                            val len = Regex("(?i)Content-Length:\\s*(\\d+)").find(headerBuf)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            var rem = len
                            val buf = ByteArray(4096)
                            while (rem > 0) {
                                val r = input.read(buf, 0, minOf(buf.size, rem))
                                if (r <= 0) break
                                rem -= r
                            }
                            val bytes = bodyProvider().toByteArray(StandardCharsets.UTF_8)
                            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(head.toByteArray(StandardCharsets.UTF_8))
                            s.getOutputStream().write(bytes)
                            s.getOutputStream().flush()
                        }
                    }
                }
            }
        }
        return server to {
            running.set(false)
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    private fun samplePhoto(ref: String, name: String, iso: String, fp: String): PhotoItem {
        val ms = Instant.parse(iso).toEpochMilli()
        return PhotoItem(
            stableRef = ref,
            contentUri = "content://media/external/images/media/${ref.substringAfter(':')}",
            displayName = name,
            mimeType = "image/jpeg",
            width = 1920,
            height = 1080,
            sizeBytes = 500_000L,
            dateTakenEpochMs = ms,
            dateModifiedEpochSec = ms / 1000L,
            versionFingerprint = fp
        )
    }
}
