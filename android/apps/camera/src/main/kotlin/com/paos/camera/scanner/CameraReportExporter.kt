package com.paos.camera.scanner

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.paos.camera.model.CameraDeviceReport
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Exports CameraDeviceReport as pure JSON strictly via local clipboard or Android Share Intent.
 * Never uploads reports and never includes any captured image bytes.
 */
object CameraReportExporter {

    private val fileStampFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

    fun copyReportToClipboard(context: Context, report: CameraDeviceReport): String {
        val json = CameraCapabilityEvaluator.toPrettyJson(report)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("PAOS Camera Capability Report", json))
        return json
    }

    fun writeReportFile(context: Context, report: CameraDeviceReport): File {
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        // Clean up older temporary reports so cache never grows unbounded
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { runCatching { it.delete() } }
        val safeModel = report.device.model.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "device" }
        val stamp = fileStampFormatter.format(Instant.now())
        val file = File(dir, "paos-camera-capabilities-${safeModel}-${stamp}.json")
        file.writeText(CameraCapabilityEvaluator.toPrettyJson(report), Charsets.UTF_8)
        return file
    }

    fun createShareIntent(context: Context, report: CameraDeviceReport, chooserTitle: String): Intent {
        val file = writeReportFile(context, report)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "PAOS AI Camera Capabilities (${report.device.model})")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, chooserTitle)
    }
}
