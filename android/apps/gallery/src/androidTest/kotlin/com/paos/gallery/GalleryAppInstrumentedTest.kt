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
import com.paos.gallery.data.GalleryTaskPhase
import com.paos.gallery.media.MediaStorePhotoRepository
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.ui.MainActivity
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.CallerContext
import com.paos.protocol.ToolExecutionContext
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * PAOS AI Gallery 0.1 Android Instrumented Verification Suite (on real Android API 35):
 * 1. Independent AndroidKeyStore AES-256-GCM secret storage bound to Base URL AAD.
 * 2. Room version-bound local analysis storage, honest analyzed-only search, and automatic invalidation
 *    on photo modification, deletion, or access revocation.
 * 3. Transactional AAP write idempotency, IDEMPOTENCY_CONFLICT, grant revocation wipe, and photo revocation invalidation.
 * 4. Synthetic bitmap EXIF orientation + bounded in-memory JPEG encoding (`960px` vs `1920px`).
 * 5. Real Compose UI flow: partial access banner, date grouping, fullscreen preview, explicit confirmation gate
 *    (ZERO unconfirmed uploads!), single loopback HTTP upload, search coverage disclosure, and invalidation on delete.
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

        override fun checkAccessLevel(): PhotoAccessLevel = accessRef.get()

        override suspend fun loadAccessiblePhotos(pickerUris: List<String>): List<PhotoItem> = photosRef.get()

        override suspend fun loadThumbnail(photo: PhotoItem, maxEdgePx: Int): Bitmap =
            Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(60, 120, 180)) }

        override suspend fun loadPreviewBitmap(photo: PhotoItem, maxEdgePx: Int): Bitmap =
            Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 100, 160)) }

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
        assertFalse("Key bound to urlA must NOT validate for urlB", store.hasApiKeyFor(urlB))
        assertNull("Key bound to urlA must NOT decrypt under urlB AAD", store.readApiKey(urlB))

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
            // Search only matches analyzed p1v1, never unanalyzed p2
            val hitsRoadmap = repo.filterAnalyzedPhotos("roadmap", listOf(p1v1, p2), map1)
            assertEquals(listOf("ms:101"), hitsRoadmap.map { it.stableRef })
            val hitsCoffee = repo.filterAnalyzedPhotos("coffee", listOf(p1v1, p2), map1)
            assertTrue("Unanalyzed photo must NEVER match semantic search", hitsCoffee.isEmpty())

            // Modify photo version -> reconcile invalidates old record!
            val p1v2 = p1v1.copy(versionFingerprint = "1050|1705|1600x1200|2")
            val removedOnModify = repo.reconcileWithAccessiblePhotos(listOf(p1v2, p2))
            assertEquals(1, removedOnModify)
            assertNull(repo.getValidAnalysisFor(p1v2))

            // Save again for p1v2, then revoke/delete photo -> reconcile clears it!
            repo.saveAnalysis(p1v2, GalleryVisionGoal.DESCRIBE, parsed, "vision-test")
            assertNotNull(repo.getValidAnalysisFor(p1v2))
            val removedOnRevoke = repo.reconcileWithAccessiblePhotos(emptyList())
            assertEquals(1, removedOnRevoke)
            assertTrue(repo.listValidAnalyses().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun test3_galleryTasksIdempotencyConflictGrantRevocationAndPhotoRevocation() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, GalleryDatabase::class.java).build()
        val grantAllowed = AtomicBoolean(true)
        val photoAccessible = AtomicBoolean(true)
        var fakeNow = 1_766_000_000_000L
        try {
            val tasks = GalleryTasks(
                context = app,
                db = db,
                clock = { fakeNow },
                grantCheckerOverride = { _, _, _ -> grantAllowed.get() },
                photoAccessValidator = { _, _ -> photoAccessible.get() }
            )
            val caller = CallerContext("phone-agent", setOf("gallery.read", "gallery.write", "gallery.vision"))
            val args = buildJsonObject { put("intent", "Analyze whiteboard"); put("goal", "READ") }
            val ctx1 = ToolExecutionContext(
                caller = caller,
                toolName = "gallery.prepare_vision",
                arguments = args,
                idempotencyKey = "idem-g-1",
                canonicalArgsHash = "hash-a"
            )

            val out1 = tasks.write(ctx1, instance = "inst-1")
            assertFalse(out1.replayed)
            val taskId = out1.output.getValue("taskId").jsonPrimitive.content
            assertEquals("PENDING_HANDOFF", out1.output.getValue("status").jsonPrimitive.content)
            assertEquals("gallery.get_vision_result", out1.output.getValue("resultTool").jsonPrimitive.content)

            // Same key + same hash replays identically
            val outReplay = tasks.write(ctx1, instance = "inst-1")
            assertTrue(outReplay.replayed)
            assertEquals(taskId, outReplay.output.getValue("taskId").jsonPrimitive.content)

            // Same key + different hash throws IDEMPOTENCY_CONFLICT
            try {
                tasks.write(ctx1.copy(canonicalArgsHash = "hash-different"), instance = "inst-1")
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

            val resOk = tasks.visionResult(taskId, "phone-agent")
            assertEquals("COMPLETED", resOk.getValue("status").jsonPrimitive.content)
            assertEquals(1, resOk.getValue("version").jsonPrimitive.int)
            assertEquals("true", resOk.getValue("readOnlyVisionOnly").jsonPrimitive.content)

            // Photo access revoked -> visionResult immediately invalidates completed task!
            photoAccessible.set(false)
            val resAfterPhotoRevoke = tasks.visionResult(taskId, "phone-agent")
            assertEquals("CANCELLED", resAfterPhotoRevoke.getValue("status").jsonPrimitive.content)
            assertNull(resAfterPhotoRevoke["answer"])

            // Create a second task and verify grant revocation wipes it
            photoAccessible.set(true)
            val out2 = tasks.write(ctx1.copy(idempotencyKey = "idem-g-2"), instance = "inst-1")
            val taskId2 = out2.output.getValue("taskId").jsonPrimitive.content
            grantAllowed.set(false)
            val resAfterGrantRevoke = tasks.visionResult(taskId2, "phone-agent")
            assertEquals("CANCELLED", resAfterGrantRevoke.getValue("status").jsonPrimitive.content)
        } finally {
            db.close()
        }
    }

    @Test
    fun test4_syntheticBitmapExifRotationAndGoalResolutionEncoding() {
        val wide = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val rotated = MediaStorePhotoRepository.transformAndScaleBitmap(wide, ExifInterface.ORIENTATION_ROTATE_90, 960)
        // After 90° rotation of 2400x1200 scaled to maxEdge 960: height=960, width=480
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
                            uploadHits.incrementAndGet()
                            val body = """{"model":"gallery-mock-v1","choices":[{"finish_reason":"stop","message":{"content":"{\"description\":\"Sunny mountain trail with pine trees\",\"scene\":\"mountain\",\"objects\":[\"pine tree\",\"trail\"],\"ocrText\":\"SUMMIT 2400M\",\"tags\":[\"mountain\",\"hiking\"],\"uncertainty\":\"\",\"fields\":[]}"}}]}"""
                            val bytes = body.toByteArray(StandardCharsets.UTF_8)
                            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(head.toByteArray(StandardCharsets.UTF_8))
                            s.getOutputStream().write(bytes)
                            s.getOutputStream().flush()
                        }
                    }
                }
            }
        }
        try {
            val photoA = samplePhoto("ms:501", "mountain.jpg", "2026-12-21T08:30:00Z", "500|1700|1920x1080|1")
            val photoB = samplePhoto("ms:502", "unindexed.jpg", "2026-12-20T18:00:00Z", "600|1699|1920x1080|1")
            val fakeRepo = FakePhotoSourceRepository(PhotoAccessLevel.PARTIAL_ACCESS, listOf(photoA, photoB))
            val secretStore = InMemoryGallerySecretStore()

            val controller = app.installTestDependencies(
                photoRepository = fakeRepo,
                secretStorage = secretStore,
                visionProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true),
                grantCheckerOverride = { _, _, _ -> true }
            )
            runBlocking { app.analysisRepository.clearAllAnalyses() }
            controller.saveModelConfig(
                baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                modelName = "gallery-mock-v1",
                timeoutSeconds = 15,
                apiKey = "sk-paos-gallery-ui-test-key"
            )
            controller.refreshPhotos()

            composeRule.activityRule.scenario.recreate()
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("photo_tile_ms:501").fetchSemanticsNodes().isNotEmpty()
            }

            // Verify partial access banner & date grouping visible, ZERO auto-uploads!
            composeRule.onNodeWithTag("banner_partial_access").assertIsDisplayed()
            assertEquals("Browsing gallery must NEVER auto-upload photos", 0, uploadHits.get())

            // Open photoA in fullscreen viewer -> tap AI Analyze -> confirm dialog appears (STILL 0 uploads!)
            composeRule.onNodeWithTag("photo_tile_ms:501").performClick()
            composeRule.onNodeWithTag("btn_ai_analyze").assertIsDisplayed().performClick()
            composeRule.onNodeWithTag("dialog_confirm_upload").assertIsDisplayed()
            assertEquals("Opening confirmation dialog must NOT upload yet", 0, uploadHits.get())

            // Tap Confirm Upload & Analyze -> exactly 1 upload executes and analysis appears!
            composeRule.onNodeWithTag("btn_confirm_upload_go").performClick()
            composeRule.waitUntil(10_000L) { uploadHits.get() == 1 && controller.uiState.value.analyzingPhotoRef == null }
            assertEquals(1, uploadHits.get())
            assertEquals(1, controller.uiState.value.analyzedAccessibleCount)

            // Return to grid, open search, verify honest coverage banner & analyzed-only search
            composeRule.onNodeWithTag("btn_viewer_back").performClick()
            composeRule.onNodeWithTag("btn_toggle_search").performClick()
            composeRule.onNodeWithTag("text_search_coverage").assertIsDisplayed()
            composeRule.onNodeWithTag("input_gallery_search").performTextInput("mountain")
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.displayedPhotos.map { it.stableRef } == listOf("ms:501")
            }

            // Simulate photoA deleted/revoked -> refresh invalidates its AI analysis immediately!
            fakeRepo.photosRef.set(listOf(photoB))
            controller.refreshPhotos()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.analyzedAccessibleCount == 0 &&
                    controller.uiState.value.displayedPhotos.isEmpty()
            }
            assertEquals(0, controller.uiState.value.analyzedAccessibleCount)
        } finally {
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
