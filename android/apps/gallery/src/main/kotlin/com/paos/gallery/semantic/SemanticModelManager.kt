package com.paos.gallery.semantic

import android.content.Context
import com.paos.gallery.ai.CancelSignal
import com.paos.gallery.model.SemanticModelInfo
import com.paos.gallery.model.SemanticModelStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Manages the on-device semantic model files (`SigLIP 2 Base Patch16-224 INT8`, Apache-2.0)
 * strictly inside `context.filesDir/semantic_models/siglip2-base-patch16-224-int8/` (never bundled in APK).
 *
 * Supports:
 * - Explicit user-triggered HTTPS download with atomic `.tmp` rename & cancel support.
 * - Local staging / directory import (for offline Xiaomi 15 Pro & automated emulator tests).
 * - Explicit local consent toggle (`localSemanticIndexEnabled`) separated from photo & cloud permissions.
 */
class SemanticModelManager(
    context: Context
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val baseRoot = File(appContext.filesDir, "semantic_models")

    private val _modelInfo = MutableStateFlow(computeModelInfo())
    val modelInfo: StateFlow<SemanticModelInfo> = _modelInfo.asStateFlow()

    fun modelDirectory(): File = File(baseRoot, SemanticModelInfo.DEFAULT_MODEL_ID)

    fun isLocalSemanticIndexEnabled(): Boolean =
        prefs.getBoolean(KEY_LOCAL_INDEX_ENABLED, false)

    fun setLocalSemanticIndexEnabled(enabled: Boolean): Boolean {
        return prefs.edit().putBoolean(KEY_LOCAL_INDEX_ENABLED, enabled).commit()
    }

    fun inspectModelFiles(): SemanticModelInfo = computeModelInfo().also { _modelInfo.value = it }

    private fun computeModelInfo(): SemanticModelInfo {
        val dir = modelDirectory()
        val vision = File(dir, OnnxSigLip2Embedder.VISION_FILE_NAME)
        val text = File(dir, OnnxSigLip2Embedder.TEXT_FILE_NAME)
        val tok = File(dir, OnnxSigLip2Embedder.TOKENIZER_FILE_NAME)

        val totalBytes = listOf(vision, text, tok).filter { it.isFile }.sumOf { it.length() }
        val allExist = vision.isFile && text.isFile && tok.isFile
        val validSizes = vision.length() >= OnnxSigLip2Embedder.VISION_MIN_BYTES &&
            text.length() >= OnnxSigLip2Embedder.TEXT_MIN_BYTES &&
            tok.length() >= OnnxSigLip2Embedder.TOKENIZER_MIN_BYTES

        val status = when {
            allExist && validSizes -> SemanticModelStatus.READY
            totalBytes > 0L -> SemanticModelStatus.CORRUPT
            else -> SemanticModelStatus.NOT_INSTALLED
        }
        return SemanticModelInfo(
            status = status,
            storageBytes = totalBytes,
            downloadProgress = if (status == SemanticModelStatus.READY) 1f else 0f,
            statusDetail = when (status) {
                SemanticModelStatus.READY -> "CPU (ONNX Runtime)"
                SemanticModelStatus.CORRUPT -> "Incomplete model files detected."
                else -> ""
            }
        )
    }

    /**
     * Imports all 3 model files atomically from a local staging directory (e.g., `/data/local/tmp/` or SAF export).
     */
    suspend fun importFromDirectory(sourceDir: File): Result<SemanticModelInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val required = listOf(
                OnnxSigLip2Embedder.TOKENIZER_FILE_NAME,
                OnnxSigLip2Embedder.VISION_FILE_NAME,
                OnnxSigLip2Embedder.TEXT_FILE_NAME
            )
            for (name in required) {
                val src = File(sourceDir, name)
                require(src.isFile && src.length() > 0L) { "Missing required model file: $name" }
            }
            val destDir = modelDirectory().apply { mkdirs() }
            for (name in required) {
                val src = File(sourceDir, name)
                val tmp = File(destDir, "$name.tmp")
                val finalFile = File(destDir, name)
                src.inputStream().use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                }
                if (finalFile.exists()) finalFile.delete()
                if (!tmp.renameTo(finalFile)) {
                    tmp.delete()
                    throw IllegalStateException("Failed to atomically move $name")
                }
            }
            inspectModelFiles()
        }.onFailure { err ->
            _modelInfo.value = inspectModelFiles().copy(
                status = SemanticModelStatus.ERROR,
                statusDetail = err.message ?: "Import failed."
            )
        }
    }

    /**
     * User-initiated HTTPS download of official Apache-2.0 SigLIP 2 INT8 weights from Hugging Face.
     * Uses atomic `.tmp` staging and supports immediate cancellation via [cancelSignal].
     */
    suspend fun downloadOfficialModel(cancelSignal: CancelSignal): Result<SemanticModelInfo> =
        withContext(Dispatchers.IO) {
            val files = listOf(
                OnnxSigLip2Embedder.TOKENIZER_FILE_NAME to "$HF_BASE_URL/tokenizer.model",
                OnnxSigLip2Embedder.VISION_FILE_NAME to "$HF_BASE_URL/onnx/vision_model_int8.onnx",
                OnnxSigLip2Embedder.TEXT_FILE_NAME to "$HF_BASE_URL/onnx/text_model_int8.onnx"
            )
            val destDir = modelDirectory().apply { mkdirs() }
            val result = runCatching {
                _modelInfo.value = _modelInfo.value.copy(
                    status = SemanticModelStatus.DOWNLOADING,
                    downloadProgress = 0.01f,
                    statusDetail = "Downloading SigLIP 2 INT8..."
                )
                files.forEachIndexed { idx, (name, urlStr) ->
                    if (cancelSignal.isCancelled) throw CancellationException("Download cancelled.")
                    val target = File(destDir, name)
                    if (target.isFile && target.length() > 100_000L) return@forEachIndexed
                    downloadSingleFile(urlStr, File(destDir, "$name.tmp"), target, cancelSignal) { fileProgress ->
                        val overall = (idx.toFloat() + fileProgress) / files.size.toFloat()
                        _modelInfo.value = _modelInfo.value.copy(
                            status = SemanticModelStatus.DOWNLOADING,
                            downloadProgress = overall.coerceIn(0.01f, 0.99f),
                            statusDetail = "Downloading $name (${(fileProgress * 100).toInt()}%)..."
                        )
                    }
                }
                inspectModelFiles()
            }
            result.onFailure { err ->
                // Clean up partial .tmp files
                destDir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
                val base = inspectModelFiles()
                _modelInfo.value = if (err is CancellationException || cancelSignal.isCancelled) {
                    base.copy(statusDetail = "Download cancelled.")
                } else {
                    base.copy(
                        status = SemanticModelStatus.ERROR,
                        statusDetail = err.message ?: "Model download failed."
                    )
                }
            }
            result
        }

    private fun downloadSingleFile(
        urlStr: String,
        tmpFile: File,
        finalFile: File,
        cancelSignal: CancelSignal,
        onProgress: (Float) -> Unit
    ) {
        var currentUrl = urlStr
        var redirects = 0
        var conn: HttpURLConnection? = null
        var unregister: (() -> Unit)? = null
        try {
            while (true) {
                if (cancelSignal.isCancelled) throw CancellationException("Cancelled.")
                val url = URL(currentUrl)
                require(url.protocol.equals("https", ignoreCase = true)) { "HTTPS required for model download." }
                val c = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = false
                }
                conn = c
                unregister = cancelSignal.registerHook { runCatching { c.disconnect() } }
                val code = c.responseCode
                if (code in 300..399 && redirects < 5) {
                    val loc = c.getHeaderField("Location") ?: throw IllegalStateException("Redirect without Location.")
                    c.disconnect()
                    unregister?.invoke()
                    currentUrl = URL(url, loc).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) throw IllegalStateException("HTTP $code downloading ${finalFile.name}")
                val totalLen = c.contentLengthLong.coerceAtLeast(1L)
                var downloaded = 0L
                c.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelSignal.isCancelled) throw CancellationException("Cancelled.")
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            onProgress((downloaded.toFloat() / totalLen.toFloat()).coerceIn(0f, 1f))
                        }
                        output.flush()
                    }
                }
                if (finalFile.exists()) finalFile.delete()
                if (!tmpFile.renameTo(finalFile)) throw IllegalStateException("Atomic rename failed for ${finalFile.name}")
                break
            }
        } finally {
            unregister?.invoke()
            runCatching { conn?.disconnect() }
        }
    }

    suspend fun deleteModelFiles(): SemanticModelInfo = withContext(Dispatchers.IO) {
        modelDirectory().deleteRecursively()
        inspectModelFiles()
    }

    companion object {
        private const val PREFS_NAME = "paos_gallery_semantic_prefs_v1"
        private const val KEY_LOCAL_INDEX_ENABLED = "local_semantic_index_enabled"
        private const val HF_BASE_URL =
            "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/main"

        fun sha256File(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
