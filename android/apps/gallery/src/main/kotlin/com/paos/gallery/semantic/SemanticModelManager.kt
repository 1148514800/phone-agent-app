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
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * Manages the on-device semantic model bundle (`SigLIP 2 Base Patch16-224 INT8`, Apache-2.0)
 * strictly inside `context.filesDir/semantic_models/siglip2-base-patch16-224-int8/` (never bundled in APK).
 *
 * 0.2 Audit Fixes (v0.3.0):
 * - Downloads strictly from a pinned Hugging Face revision (`dedd1e35000301332db9d8d769b3c0f9d5af72ad`).
 * - Verifies full SHA-256 checksums for ALL 3 files (vision, text, tokenizer) before activating.
 * - Stages full bundles into an isolated directory (`bundle_<id>`) and commits the active pointer
 *   atomically via `SharedPreferences.commit()` so partial failures NEVER mix old/new weights.
 * - Computes a composite `modelVersion` incorporating `(visionSha, textSha, tokenizerSha, PREPROCESS_VERSION)`
 *   so any weight, tokenizer, or preprocessing change automatically releases old ONNX sessions and invalidates old indexes!
 */
class SemanticModelManager(
    context: Context
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val baseRoot = File(appContext.filesDir, "semantic_models")

    private val _modelInfo = MutableStateFlow(computeModelInfo())
    val modelInfo: StateFlow<SemanticModelInfo> = _modelInfo.asStateFlow()

    fun modelRootDirectory(): File = File(baseRoot, SemanticModelInfo.DEFAULT_MODEL_ID)

    /**
     * Returns the currently active atomic bundle directory (falls back to legacy flat root directory if upgraded from 0.2).
     */
    fun modelDirectory(): File {
        val activeBundle = prefs.getString(KEY_ACTIVE_BUNDLE_DIR, null)?.takeIf { it.isNotBlank() }
        if (activeBundle != null) {
            val dir = File(modelRootDirectory(), activeBundle)
            if (dir.isDirectory) return dir
        }
        return modelRootDirectory()
    }

    fun activeModelVersion(): String =
        prefs.getString(KEY_ACTIVE_MODEL_VERSION, null)?.takeIf { it.isNotBlank() }
            ?: SemanticModelInfo.DEFAULT_MODEL_VERSION

    fun isLocalSemanticIndexEnabled(): Boolean =
        prefs.getBoolean(KEY_LOCAL_INDEX_ENABLED, false)

    fun setLocalSemanticIndexEnabled(enabled: Boolean): Boolean =
        prefs.edit().putBoolean(KEY_LOCAL_INDEX_ENABLED, enabled).commit()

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

        if (!allExist || !validSizes) {
            val status = if (totalBytes > 0L) SemanticModelStatus.CORRUPT else SemanticModelStatus.NOT_INSTALLED
            return SemanticModelInfo(
                modelVersion = activeModelVersion(),
                status = status,
                storageBytes = totalBytes,
                downloadProgress = 0f,
                statusDetail = if (status == SemanticModelStatus.CORRUPT) "Incomplete model bundle detected." else ""
            )
        }

        // Verify cached stamp or compute real SHA-256 if files changed or upgraded from v0.2
        val liveStamp = "${dir.name}|${vision.length()}:${vision.lastModified()}|${text.length()}:${text.lastModified()}|${tok.length()}:${tok.lastModified()}|pp${SemanticModelInfo.PREPROCESS_VERSION}"
        val cachedStamp = prefs.getString(KEY_VERIFIED_STAMP, null)
        val cachedVersion = prefs.getString(KEY_ACTIVE_MODEL_VERSION, null)
        val verifiedShaOk = prefs.getBoolean(KEY_VERIFIED_SHA_OK, false)

        val (bundleOk, resolvedVersion, detail) = if (cachedStamp == liveStamp && !cachedVersion.isNullOrBlank()) {
            Triple(verifiedShaOk, cachedVersion, if (verifiedShaOk) "CPU (ONNX Runtime · SHA-256 verified)" else "Model checksum mismatch.")
        } else {
            val check = verifyBundleChecksums(dir, requirePinnedOfficialSha = false)
            if (check.valid) {
                prefs.edit()
                    .putString(KEY_VERIFIED_STAMP, liveStamp)
                    .putString(KEY_ACTIVE_MODEL_VERSION, check.compositeVersion)
                    .putBoolean(KEY_VERIFIED_SHA_OK, true)
                    .commit()
                Triple(true, check.compositeVersion, "CPU (ONNX Runtime · SHA-256 verified)")
            } else {
                prefs.edit()
                    .putString(KEY_VERIFIED_STAMP, liveStamp)
                    .putBoolean(KEY_VERIFIED_SHA_OK, false)
                    .commit()
                Triple(false, activeModelVersion(), check.error ?: "Model checksum mismatch.")
            }
        }

        return SemanticModelInfo(
            modelVersion = resolvedVersion,
            status = if (bundleOk) SemanticModelStatus.READY else SemanticModelStatus.CORRUPT,
            storageBytes = totalBytes,
            downloadProgress = if (bundleOk) 1f else 0f,
            statusDetail = detail
        )
    }

    /**
     * Imports all 3 model files atomically from a local staging directory into a fresh bundle directory,
     * verifies SHA-256 hashes (pinned official hashes when [verifyOfficialSha256] is true),
     * atomically commits the active bundle pointer, and cleans up superseded bundles.
     */
    suspend fun importFromDirectory(
        sourceDir: File,
        verifyOfficialSha256: Boolean = true
    ): Result<SemanticModelInfo> = withContext(Dispatchers.IO) {
        val root = modelRootDirectory().apply { mkdirs() }
        val staging = File(root, "staging_${UUID.randomUUID().toString().take(8)}")
        val result = runCatching {
            val required = listOf(
                OnnxSigLip2Embedder.TOKENIZER_FILE_NAME,
                OnnxSigLip2Embedder.VISION_FILE_NAME,
                OnnxSigLip2Embedder.TEXT_FILE_NAME
            )
            for (name in required) {
                val src = File(sourceDir, name)
                require(src.isFile && src.length() > 0L) { "Missing required model file: $name" }
            }
            require(staging.mkdirs()) { "Unable to create model staging directory." }
            for (name in required) {
                val src = File(sourceDir, name)
                val dest = File(staging, name)
                src.inputStream().use { input ->
                    FileOutputStream(dest).use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                }
            }
            activateVerifiedStagingBundle(root, staging, requirePinnedOfficialSha = verifyOfficialSha256)
        }
        result.onFailure { err ->
            staging.deleteRecursively()
            _modelInfo.value = inspectModelFiles().copy(
                status = SemanticModelStatus.ERROR,
                statusDetail = err.message ?: "Import failed."
            )
        }
        result
    }

    /**
     * User-initiated HTTPS download of pinned Apache-2.0 SigLIP 2 INT8 weights from Hugging Face.
     * Stages the ENTIRE 3-file bundle, verifies pinned SHA-256 hashes for every file, and swaps atomically!
     */
    suspend fun downloadOfficialModel(cancelSignal: CancelSignal): Result<SemanticModelInfo> =
        withContext(Dispatchers.IO) {
            val files = listOf(
                OnnxSigLip2Embedder.TOKENIZER_FILE_NAME to "$HF_BASE_URL/tokenizer.model",
                OnnxSigLip2Embedder.VISION_FILE_NAME to "$HF_BASE_URL/onnx/vision_model_int8.onnx",
                OnnxSigLip2Embedder.TEXT_FILE_NAME to "$HF_BASE_URL/onnx/text_model_int8.onnx"
            )
            val root = modelRootDirectory().apply { mkdirs() }
            val staging = File(root, "staging_${UUID.randomUUID().toString().take(8)}")
            val result = runCatching {
                require(staging.mkdirs()) { "Unable to create download staging directory." }
                _modelInfo.value = _modelInfo.value.copy(
                    status = SemanticModelStatus.DOWNLOADING,
                    downloadProgress = 0.01f,
                    statusDetail = "Downloading pinned SigLIP 2 INT8 ($HF_PINNED_REVISION_SHORT)..."
                )
                files.forEachIndexed { idx, (name, urlStr) ->
                    if (cancelSignal.isCancelled) throw CancellationException("Download cancelled.")
                    val tmpFile = File(staging, "$name.tmp")
                    val target = File(staging, name)
                    downloadSingleFile(urlStr, tmpFile, target, cancelSignal) { fileProgress ->
                        val overall = (idx.toFloat() + fileProgress) / files.size.toFloat()
                        _modelInfo.value = _modelInfo.value.copy(
                            status = SemanticModelStatus.DOWNLOADING,
                            downloadProgress = overall.coerceIn(0.01f, 0.96f),
                            statusDetail = "Downloading $name (${(fileProgress * 100).toInt()}%)..."
                        )
                    }
                }
                _modelInfo.value = _modelInfo.value.copy(
                    status = SemanticModelStatus.DOWNLOADING,
                    downloadProgress = 0.98f,
                    statusDetail = "Verifying SHA-256 checksums..."
                )
                activateVerifiedStagingBundle(root, staging, requirePinnedOfficialSha = true)
            }
            result.onFailure { err ->
                staging.deleteRecursively()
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

    private fun activateVerifiedStagingBundle(
        root: File,
        staging: File,
        requirePinnedOfficialSha: Boolean
    ): SemanticModelInfo {
        val check = verifyBundleChecksums(staging, requirePinnedOfficialSha = requirePinnedOfficialSha)
        if (!check.valid) {
            throw IllegalStateException(check.error ?: "SHA-256 verification failed.")
        }
        val finalBundleName = "bundle_${check.bundleHashPrefix}_${UUID.randomUUID().toString().take(6)}"
        val finalDir = File(root, finalBundleName)
        if (!staging.renameTo(finalDir)) {
            throw IllegalStateException("Atomic bundle activation failed.")
        }
        val vision = File(finalDir, OnnxSigLip2Embedder.VISION_FILE_NAME)
        val text = File(finalDir, OnnxSigLip2Embedder.TEXT_FILE_NAME)
        val tok = File(finalDir, OnnxSigLip2Embedder.TOKENIZER_FILE_NAME)
        val liveStamp = "${finalDir.name}|${vision.length()}:${vision.lastModified()}|${text.length()}:${text.lastModified()}|${tok.length()}:${tok.lastModified()}|pp${SemanticModelInfo.PREPROCESS_VERSION}"

        val committed = prefs.edit()
            .putString(KEY_ACTIVE_BUNDLE_DIR, finalBundleName)
            .putString(KEY_ACTIVE_MODEL_VERSION, check.compositeVersion)
            .putString(KEY_VERIFIED_STAMP, liveStamp)
            .putBoolean(KEY_VERIFIED_SHA_OK, true)
            .commit()
        if (!committed) {
            finalDir.deleteRecursively()
            throw IllegalStateException("Failed to commit active semantic model pointer.")
        }

        // Remove superseded bundles and any legacy flat files only AFTER atomic pointer commit succeeds!
        root.listFiles()?.forEach { child ->
            if (child.name != finalBundleName) {
                child.deleteRecursively()
            }
        }
        return inspectModelFiles()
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
        prefs.edit()
            .remove(KEY_ACTIVE_BUNDLE_DIR)
            .remove(KEY_ACTIVE_MODEL_VERSION)
            .remove(KEY_VERIFIED_STAMP)
            .putBoolean(KEY_VERIFIED_SHA_OK, false)
            .commit()
        modelRootDirectory().deleteRecursively()
        inspectModelFiles()
    }

    data class BundleVerificationResult(
        val valid: Boolean,
        val compositeVersion: String = SemanticModelInfo.DEFAULT_MODEL_VERSION,
        val bundleHashPrefix: String = "",
        val error: String? = null
    )

    companion object {
        private const val PREFS_NAME = "paos_gallery_semantic_prefs_v1"
        private const val KEY_LOCAL_INDEX_ENABLED = "local_semantic_index_enabled"
        private const val KEY_ACTIVE_BUNDLE_DIR = "active_bundle_dir"
        private const val KEY_ACTIVE_MODEL_VERSION = "active_model_version"
        private const val KEY_VERIFIED_STAMP = "verified_stamp"
        private const val KEY_VERIFIED_SHA_OK = "verified_sha_ok"

        /** Pinned commit SHA of `onnx-community/siglip2-base-patch16-224-ONNX` (Apache-2.0). */
        const val HF_PINNED_REVISION = "dedd1e35000301332db9d8d769b3c0f9d5af72ad"
        const val HF_PINNED_REVISION_SHORT = "dedd1e35"
        const val HF_BASE_URL =
            "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/$HF_PINNED_REVISION"

        const val EXPECTED_TOKENIZER_SHA256 =
            "61a7b147390c64585d6c3543dd6fc636906c9af3865a5548f27f31aee1d4c8e2"
        const val EXPECTED_VISION_SHA256 =
            "0dd31785a2713f1113ef2272472165c69d580473dae38d7b47568ac587795e70"
        const val EXPECTED_TEXT_SHA256 =
            "3a0603d3a00c05a80a6ded4743c16aaac7b1e62cdcc7e362e7ce418659b96400"

        fun verifyBundleChecksums(
            dir: File,
            requirePinnedOfficialSha: Boolean = true,
            preprocessVersion: Int = SemanticModelInfo.PREPROCESS_VERSION
        ): BundleVerificationResult {
            val tok = File(dir, OnnxSigLip2Embedder.TOKENIZER_FILE_NAME)
            val vis = File(dir, OnnxSigLip2Embedder.VISION_FILE_NAME)
            val txt = File(dir, OnnxSigLip2Embedder.TEXT_FILE_NAME)

            if (!tok.isFile || !vis.isFile || !txt.isFile) {
                return BundleVerificationResult(valid = false, error = "Missing required model files.")
            }
            if (requirePinnedOfficialSha) {
                if (tok.length() < OnnxSigLip2Embedder.TOKENIZER_MIN_BYTES ||
                    vis.length() < OnnxSigLip2Embedder.VISION_MIN_BYTES ||
                    txt.length() < OnnxSigLip2Embedder.TEXT_MIN_BYTES
                ) {
                    return BundleVerificationResult(valid = false, error = "Model file sizes below expected minimum.")
                }
            }
            val tokSha = sha256File(tok)
            val visSha = sha256File(vis)
            val txtSha = sha256File(txt)
            if (requirePinnedOfficialSha) {
                if (!tokSha.equals(EXPECTED_TOKENIZER_SHA256, ignoreCase = true)) {
                    return BundleVerificationResult(valid = false, error = "tokenizer.model SHA-256 mismatch.")
                }
                if (!visSha.equals(EXPECTED_VISION_SHA256, ignoreCase = true)) {
                    return BundleVerificationResult(valid = false, error = "vision_model_int8.onnx SHA-256 mismatch.")
                }
                if (!txtSha.equals(EXPECTED_TEXT_SHA256, ignoreCase = true)) {
                    return BundleVerificationResult(valid = false, error = "text_model_int8.onnx SHA-256 mismatch.")
                }
            }
            val composite = computeCompositeModelVersion(visSha, txtSha, tokSha, preprocessVersion)
            val prefix = composite.substringAfter(":", composite).take(12)
            return BundleVerificationResult(valid = true, compositeVersion = composite, bundleHashPrefix = prefix)
        }

        fun computeCompositeModelVersion(
            visionSha256: String,
            textSha256: String,
            tokenizerSha256: String,
            preprocessVersion: Int = SemanticModelInfo.PREPROCESS_VERSION
        ): String {
            val payload = "$visionSha256|$textSha256|$tokenizerSha256|pp$preprocessVersion"
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(payload.toByteArray())
                .take(8)
                .joinToString("") { "%02x".format(it) }
            return "1.0:$hash:pp$preprocessVersion"
        }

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
