package com.paos.phoneagent.receipt

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.roundToInt
import android.media.ExifInterface
import android.net.Uri
import android.os.Process
import com.paos.agent.core.SingleUseJpeg
import com.paos.phoneagent.BuildConfig
import com.paos.protocol.lowerHex
import com.paos.transport.binder.ReceiptImageContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID

private const val MAX_BYTES = 16 * 1024 * 1024
private const val MAX_EDGE = 1920

/** Short-lived selection. Never request persistable permission or put this URI in history. */
internal class ReceiptSource private constructor(
    private val uri: Uri,
    private val sender: ReceiptImageContract.Selection?
) {
    val packageName = sender?.sender?.identity?.packageName
    val ref = (packageName ?: "picker") + "/" + UUID.randomUUID()

    companion object {
        fun fromLaunch(activity: Activity): ReceiptSource? =
            ReceiptImageContract.readLaunch(activity, BuildConfig.PAOS_CERT_SHA256)?.let {
                ReceiptSource(it.uri, it)
            }

        fun fromPicker(uri: Uri?): ReceiptSource? = uri?.takeIf {
            it.scheme == "content" && !it.authority.isNullOrBlank() && it.toString().length <= 2048
        }?.let { ReceiptSource(it, null) }
    }

    private fun readable(context: Context): Boolean =
        context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED && sender?.current(context, BuildConfig.PAOS_CERT_SHA256) != false

    /** Hash the exact bytes decoded for preview. Subsequent rechecks stream the digest only. */
    internal fun digest(context: Context, copy: ByteArrayOutputStream? = null): String? = runCatching {
        if (!readable(context)) return null
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        context.contentResolver.openInputStream(uri)?.use { input ->
            var count = 0
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                count += size
                if (size == 0 || count > MAX_BYTES) return null
                sha.update(buffer, 0, size)
                copy?.write(buffer, 0, size)
            }
        } ?: return null
        if (readable(context)) sha.digest().lowerHex() else null
    }.getOrNull()

    suspend fun preview(context: Context): ReceiptImage? = withContext(Dispatchers.IO) {
        runCatching {
            val raw = ByteArrayOutputStream()
            val hash = digest(context, raw) ?: return@withContext null
            val bitmap = receiptBitmap(raw.toByteArray()) ?: return@withContext null
            ReceiptImage(this@ReceiptSource, hash, bitmap)
        }.getOrNull()
    }
}

internal class ReceiptImage(val source: ReceiptSource, val digest: String, val preview: Bitmap) {
    suspend fun current(context: Context): Boolean =
        withContext(Dispatchers.IO) { source.digest(context) == digest }

    internal fun jpeg(): SingleUseJpeg? {
        val out = ByteArrayOutputStream()
        if (!preview.compress(Bitmap.CompressFormat.JPEG, 85, out) || out.size() > 2 * 1024 * 1024) return null
        return SingleUseJpeg(out.toByteArray())
    }
}

/** Decode a bounded still. Rotate before stripping EXIF. Flatten transparent areas as seen in the UI. */
internal fun receiptBitmap(raw: ByteArray): Bitmap? {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
    val edge = maxOf(opts.outWidth, opts.outHeight)
    if (minOf(opts.outWidth, opts.outHeight) < 1 || edge > 32768 ||
        opts.outWidth.toLong() * opts.outHeight > 100_000_000L) return null
    opts.inJustDecodeBounds = false
    opts.inSampleSize = 1
    while (edge > MAX_EDGE * opts.inSampleSize) opts.inSampleSize *= 2
    // Long strips just over a sampling boundary lost nearly half their useful resolution.
    // Decode one level finer only within the existing 1920² pixel budget, then filter to fit.
    val finer = opts.inSampleSize / 2
    if (finer > 0 && edge < MAX_EDGE * opts.inSampleSize &&
        edge >= 2 * minOf(opts.outWidth,opts.outHeight)) {
        val w = (opts.outWidth + finer - 1L) / finer
        val h = (opts.outHeight + finer - 1L) / finer
        if (w * h <= MAX_EDGE * MAX_EDGE) opts.inSampleSize = finer
    }
    val image = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
    val orientation = runCatching {
        ExifInterface(raw.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
    }.getOrDefault(1)
    val matrix = Matrix().apply {
        when (orientation) {
            2 -> setScale(-1f, 1f)
            3 -> setRotate(180f)
            4 -> setScale(1f, -1f)
            5 -> { setRotate(90f); postScale(-1f, 1f) }
            6 -> setRotate(90f)
            7 -> { setRotate(270f); postScale(-1f, 1f) }
            8 -> setRotate(270f)
        }
    }
    val rotated = Bitmap.createBitmap(image, 0, 0, image.width, image.height, matrix, false)
    // Rebuild pixels even for opaque HDR input. Do not propagate source metadata or gain maps.
    val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(rotated.width,rotated.height))
    val w = (rotated.width * scale).roundToInt().coerceIn(1,MAX_EDGE)
    val h = (rotated.height * scale).roundToInt().coerceIn(1,MAX_EDGE)
    val opaque = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    Canvas(opaque).apply {
        drawColor(Color.WHITE)
        drawBitmap(rotated,null,Rect(0,0,w,h),Paint(Paint.FILTER_BITMAP_FLAG))
    }
    return opaque.copy(Bitmap.Config.ARGB_8888, false)
}
