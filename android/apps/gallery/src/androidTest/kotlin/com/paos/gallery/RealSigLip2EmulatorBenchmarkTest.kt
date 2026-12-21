package com.paos.gallery

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.gallery.semantic.OnnxSigLip2Embedder
import com.paos.gallery.semantic.VectorMath
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * Real ONNX Runtime Android ARM64 benchmark for `SigLIP 2 Base Patch16-224 (INT8)` (Apache-2.0).
 * Runs ONLY when the real weights are staged at `/data/local/tmp/siglip2-base-patch16-224-int8/`
 * (keeps APK free of bundled model weights).
 *
 * Measures genuine Android ARM64 CPU numbers:
 * - Single-image encoding latency (ms) & projected 1,000-photo indexing time
 * - Text query encoding latency (ms)
 * - 1,000-photo 768-D brute-force cosine search latency (ms)
 * - Peak Java heap / native PSS memory delta
 * - Bilingual Chinese + English retrieval accuracy on 5 distinct annotated synthetic visual scenes
 */
@RunWith(AndroidJUnit4::class)
class RealSigLip2EmulatorBenchmarkTest {

    @Test
    fun realAndroidArm64SigLip2Int8DualEncoderBenchmark(): Unit = runBlocking {
        val stagedDir = File("/data/local/tmp/siglip2-base-patch16-224-int8")
        val app = ApplicationProvider.getApplicationContext<GalleryApplication>()
        val modelReady = stagedDir.isDirectory &&
            File(stagedDir, OnnxSigLip2Embedder.VISION_FILE_NAME).length() >= OnnxSigLip2Embedder.VISION_MIN_BYTES &&
            File(stagedDir, OnnxSigLip2Embedder.TEXT_FILE_NAME).length() >= OnnxSigLip2Embedder.TEXT_MIN_BYTES &&
            File(stagedDir, OnnxSigLip2Embedder.TOKENIZER_FILE_NAME).length() >= OnnxSigLip2Embedder.TOKENIZER_MIN_BYTES
        assumeTrue("Real SigLIP2 INT8 weights not staged at ${stagedDir.absolutePath}", modelReady)

        // Import atomically through real SemanticModelManager
        val info = app.semanticModelManager.importFromDirectory(stagedDir).getOrThrow()
        assertTrue("Imported model must be READY", info.isReady)

        val rt = Runtime.getRuntime()
        val memBeforeMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        var peakHeapMb = memBeforeMb

        val embedder = OnnxSigLip2Embedder(modelDirProvider = { app.semanticModelManager.modelDirectory() })
        embedder.use { enc ->
            val scenes = linkedMapOf(
                "snow_mountain" to drawSnowMountain(),
                "night_city" to drawNightCity(),
                "paper_doc" to drawPaperDocument(),
                "sunset_wallpaper" to drawSunsetWallpaper(),
                "whiteboard" to drawMeetingWhiteboard()
            )
            val imageVecs = linkedMapOf<String, FloatArray>()
            val imageTimes = mutableListOf<Long>()

            // Warm-up + measure all 5 images
            for ((name, bmp) in scenes) {
                val t0 = System.nanoTime()
                val vec = enc.encodeImageBitmap(bmp).getOrThrow()
                val ms = (System.nanoTime() - t0) / 1_000_000L
                imageTimes.add(ms)
                assertEquals(768, vec.size)
                imageVecs[name] = vec
                bmp.recycle()
                val curMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
                if (curMb > peakHeapMb) peakHeapMb = curMb
            }
            // Free vision session before loading text session (mirrors real production RAM savings!)
            enc.releaseVisionSession()

            val queries = listOf(
                "雪山风景" to "snow_mountain",
                "snow mountain peak" to "snow_mountain",
                "夜晚的城市街景" to "night_city",
                "night city skyline lights" to "night_city",
                "纸质文档文字" to "paper_doc",
                "日落海边壁纸" to "sunset_wallpaper",
                "会议白板图表" to "whiteboard"
            )
            val textTimes = mutableListOf<Long>()
            var top1Hits = 0
            var top2Hits = 0
            var lastQueryVec: FloatArray? = null

            for ((q, expected) in queries) {
                val t0 = System.nanoTime()
                val qv = enc.encodeText(q).getOrThrow()
                val ms = (System.nanoTime() - t0) / 1_000_000L
                textTimes.add(ms)
                lastQueryVec = qv
                val ranked = imageVecs.entries
                    .map { (k, v) -> k to VectorMath.dotProduct(qv, v) }
                    .sortedByDescending { it.second }
                val rank = ranked.indexOfFirst { it.first == expected } + 1
                if (rank == 1) top1Hits++
                if (rank in 1..2) top2Hits++
                Log.i(TAG, "QUERY='$q' expected=$expected rank=$rank scores=${ranked.joinToString { "${it.first}:${"%.3f".format(it.second)}" }}")
                val curMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
                if (curMb > peakHeapMb) peakHeapMb = curMb
            }

            // Benchmark 1,000-photo 768-D brute-force cosine dot-product scan directly on Android ARM64!
            val qv = lastQueryVec!!
            val corpus = Array(1000) { i -> imageVecs.values.elementAt(i % imageVecs.size) }
            val s0 = System.nanoTime()
            var bestScore = Float.NEGATIVE_INFINITY
            for (v in corpus) {
                val sc = VectorMath.dotProduct(qv, v)
                if (sc > bestScore) bestScore = sc
            }
            val search1000Ms = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L)

            val steadyImgAvg = if (imageTimes.size > 1) imageTimes.drop(1).average().toLong() else imageTimes.first()
            val steadyTextAvg = if (textTimes.size > 1) textTimes.drop(1).average().toLong() else textTimes.first()
            Log.i(
                TAG,
                "SUMMARY modelBytes=${info.storageBytes} firstImgMs=${imageTimes.first()} steadyImgAvgMs=$steadyImgAvg " +
                    "est1000ImgSec=${(steadyImgAvg * 1000L) / 1000L} firstTextMs=${textTimes.first()} steadyTextAvgMs=$steadyTextAvg " +
                    "search1000Ms=$search1000Ms peakHeapMb=$peakHeapMb top1=$top1Hits/${queries.size} top2=$top2Hits/${queries.size}"
            )
            assertTrue("Expected real SigLIP2 on Android ARM64 to achieve >=4/7 top-2 accuracy (got $top2Hits)", top2Hits >= 4)
        }
        // Clean up imported model directory after benchmark so test leaves clean state
        app.semanticModelManager.deleteModelFiles()
        Unit
    }

    private fun drawSnowMountain(): Bitmap {
        val bmp = Bitmap.createBitmap(224, 224, Bitmap.Config.ARGB_8888)
        for (y in 0 until 224) {
            for (x in 0 until 224) {
                val peakY = 55 + abs(x - 112) * 9 / 10
                val c = when {
                    y < peakY -> Color.rgb(50, 125, 225)
                    y < peakY + 55 -> Color.rgb(242, 246, 252)
                    y < 185 -> Color.rgb(95, 108, 125)
                    else -> Color.rgb(34, 72, 42)
                }
                bmp.setPixel(x, y, c)
            }
        }
        return bmp
    }

    private fun drawNightCity(): Bitmap {
        val bmp = Bitmap.createBitmap(224, 224, Bitmap.Config.ARGB_8888)
        for (y in 0 until 224) {
            for (x in 0 until 224) {
                val h = when (x / 28) {
                    0 -> 140; 1 -> 95; 2 -> 120; 3 -> 75; 4 -> 110; 5 -> 85; 6 -> 130; else -> 100
                }
                val c = if (y < h) Color.rgb(8, 12, 28) else {
                    if ((x % 7 in 2..4) && (y % 9 in 2..5)) Color.rgb(250, 215, 95) else Color.rgb(22, 26, 40)
                }
                bmp.setPixel(x, y, c)
            }
        }
        return bmp
    }

    private fun drawPaperDocument(): Bitmap {
        val bmp = Bitmap.createBitmap(224, 224, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(215, 215, 210))
        val paper = Paint().apply { color = Color.rgb(252, 252, 250) }
        canvas.drawRect(22f, 16f, 202f, 208f, paper)
        val ink = Paint().apply { color = Color.rgb(25, 25, 30); textSize = 13f; isAntiAlias = true }
        val lines = listOf("PROJECT REPORT 2026", "1. Architecture Summary", "2. Security Review Notes", "3. Budget & Timeline", "4. Action Items List", "Signature: ___________")
        lines.forEachIndexed { idx, line -> canvas.drawText(line, 32f, 44f + idx * 24f, ink) }
        return bmp
    }

    private fun drawSunsetWallpaper(): Bitmap {
        val bmp = Bitmap.createBitmap(224, 224, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        for (y in 0 until 224) {
            val c = if (y < 120) Color.rgb((235 - y / 2).coerceIn(80, 255), (85 + y).coerceIn(40, 195), (145 - y / 2).coerceIn(40, 185))
            else Color.rgb(35, 65, (140 + (y - 120) / 2).coerceIn(90, 210))
            for (x in 0 until 224) bmp.setPixel(x, y, c)
        }
        val sun = Paint().apply { color = Color.rgb(255, 230, 120); isAntiAlias = true }
        canvas.drawCircle(112f, 108f, 24f, sun)
        return bmp
    }

    private fun drawMeetingWhiteboard(): Bitmap {
        val bmp = Bitmap.createBitmap(224, 224, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(190, 192, 196))
        val board = Paint().apply { color = Color.WHITE }
        canvas.drawRect(14f, 26f, 210f, 184f, board)
        val frame = Paint().apply { color = Color.DKGRAY; style = Paint.Style.STROKE; strokeWidth = 5f }
        canvas.drawRect(14f, 26f, 210f, 184f, frame)
        val blue = Paint().apply { color = Color.rgb(20, 75, 190); strokeWidth = 3f; textSize = 15f; isAntiAlias = true }
        val red = Paint().apply { color = Color.rgb(200, 40, 40); strokeWidth = 3f; style = Paint.Style.STROKE }
        canvas.drawText("MEETING AGENDA", 32f, 56f, blue)
        canvas.drawLine(30f, 64f, 180f, 64f, blue)
        canvas.drawRect(32f, 82f, 96f, 122f, red)
        canvas.drawLine(96f, 102f, 128f, 102f, blue)
        canvas.drawRect(128f, 82f, 192f, 122f, red)
        canvas.drawText("Q4 -> Launch", 36f, 155f, blue)
        return bmp
    }

    companion object {
        private const val TAG = "PAOS_GALLERY02_BENCH"
    }
}
