package com.paos.phoneagent.receipt

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import com.paos.protocol.lowerHex
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Local native codecs only. No URI reads, provider, OCR, network, or elapsed-time pass threshold. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptPerformanceHostTest {
    private val width = 640
    private val textPx = 16

    // Isolated 48.00 in the first 80 input rows. A zero count on output is a valid observation.
    // This contrast probe measures surviving ink, not character recognition.
    private fun inkRows(bitmap: Bitmap, inputHeight: Int): Int {
        val rows = 80 * bitmap.height / inputHeight
        val pixels = IntArray(bitmap.width * rows)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, rows)
        return (0 until rows).count { y ->
            (0 until bitmap.width).any { x -> Color.red(pixels[y * bitmap.width + x]) < 192 }
        }
    }

    private fun synthetic(height: Int): Pair<ByteArray, Int> {
        val paper = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(paper)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = Typeface.MONOSPACE
                textSize = textPx.toFloat()
            }
            canvas.drawColor(Color.WHITE)
            canvas.drawText("48.00", 32f, 56f, paint)
            canvas.drawText("ITEM                PRICE         QTY            SUM", 32f, 112f, paint)
            canvas.drawLine(32f, 128f, width - 32f, 128f, paint)
            for (y in 152 until height - 88 step 28) {
                val item = ((y - 152) / 28 + 1).toString().padStart(3, '0')
                canvas.drawText("Tea $item              3.20          2             6.40", 32f, y.toFloat(), paint)
            }
            canvas.drawLine(32f, height - 72f, width - 32f, height - 72f, paint)
            canvas.drawText("PAID                                          48.00", 32f, height - 40f, paint)
            val sourceRows = inkRows(paper, height)
            check(sourceRows > 0)
            val out = ByteArrayOutputStream()
            check(paper.compress(Bitmap.CompressFormat.PNG, 100, out))
            return out.toByteArray() to sourceRows
        } finally {
            paper.recycle()
        }
    }

    @Test fun measurePreviewAndJpeg() {
        // Straddle the current decoder's power-of-two sampling boundaries.
        for (height in listOf(1920, 1928, 3840, 3848, 7680)) measure(height)
    }

    private fun measure(height: Int) {
        val (raw, sourceRows) = synthetic(height)
        val source = checkNotNull(ReceiptSource.fromPicker(Uri.parse("content://synthetic/timing")))
        val digest = MessageDigest.getInstance("SHA-256").digest(raw).lowerHex()
        val decode = LongArray(21)
        val encode = LongArray(21)
        val total = LongArray(21)
        var outWidth = 0
        var outHeight = 0
        var outputRows = 0
        var byteCount = 0
        for (i in total.indices) {
            val start = System.nanoTime()
            val bitmap = checkNotNull(receiptBitmap(raw))
            try {
                val split = System.nanoTime()
                val encoded = checkNotNull(ReceiptImage(source, digest, bitmap).jpeg())
                val end = System.nanoTime()
                decode[i] = split - start
                encode[i] = end - split
                total[i] = end - start
                if (i == 0) {
                    // Inspect the actual single-use payload outside the timed interval.
                    val bytes = Base64.getDecoder().decode(encoded.takeBase64())
                    byteCount = bytes.size
                    val photo = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                    try {
                        outWidth = photo.width
                        outHeight = photo.height
                        outputRows = inkRows(photo, height)
                    } finally {
                        photo.recycle()
                    }
                }
                check(outWidth == bitmap.width && outHeight == bitmap.height && maxOf(outWidth, outHeight) <= 1920)
            } finally {
                bitmap.recycle()
            }
        }
        val row = buildJsonObject {
            put("inputWidth", width)
            put("inputHeight", height)
            put("outputWidth", outWidth)
            put("outputHeight", outHeight)
            put("pngBytes", raw.size)
            put("jpegBytes", byteCount)
            put("textPx", textPx)
            put("scaledTextPx", textPx.toDouble() * outHeight / height)
            put("sourceInkRows", sourceRows)
            put("jpegInkRows", outputRows)
            put("warmSamples", total.size - 1)
            for ((stage, ns) in listOf("decode" to decode, "jpeg" to encode, "total" to total)) {
                val warm = ns.drop(1).sorted()
                put("${stage}FirstUs", ns.first() / 1000)
                put("${stage}P50Us", warm[9] / 1000) // nearest ranks for 20 observations
                put("${stage}P95Us", warm[18] / 1000)
            }
        }
        println("RECEIPT_PERF $row")
    }
}
