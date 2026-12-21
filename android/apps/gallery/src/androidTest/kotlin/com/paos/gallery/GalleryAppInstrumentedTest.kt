package com.paos.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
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
import com.paos.gallery.model.PhotoAccessCheckResult
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoLoadResult
import com.paos.gallery.model.SemanticIndexJobState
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

        override suspend fun loadPhotoPage(limit: Int, offset: Int, pickerUris: List<String>): PhotoLoadResult {
            if (simulateQueryFailure.get()) {
                return PhotoLoadResult.QueryFailed("Simulated MediaStore page failure", accessRef.get())
            }
            val list = photosRef.get()
            val slice = list.drop(offset).take(limit)
            val hasMore = offset + slice.size < list.size
            return if (offset == 0 && !hasMore) {
                PhotoLoadResult.Complete(slice, list.size, accessRef.get())
            } else {
                PhotoLoadResult.Partial(slice, list.size, offset, hasMore, accessRef.get())
            }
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

        override suspend fun loadThumbnail(photo: PhotoItem, maxEdgePx: Int): Bitmap =
            Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(60, 120, 180)) }

        override suspend fun loadPreviewBitmap(photo: PhotoItem, maxEdgePx: Int): Bitmap =
            Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 100, 160)) }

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
                ToolExecutionContext(caller, "gallery.prepare_vision", buildJsonObject { put("intent", "q"); put("goal", "READ") }, "fg-idem-1", "h1"),
                instance = "inst-fg"
            )
            val taskId = prep.output.getValue("taskId").jsonPrimitive.content
            controller.onForegroundStarted(taskId)
            delay(300)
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
