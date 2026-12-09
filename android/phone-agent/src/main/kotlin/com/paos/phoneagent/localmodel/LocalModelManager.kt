package com.paos.phoneagent.localmodel

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Debug
import android.os.StatFs
import android.provider.OpenableColumns
import com.paos.agent.core.ModelRoutingMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

data class LocalModelOperationResult(
    val success: Boolean,
    val message: String,
    val metrics: LocalModelPerformanceMetrics? = null
)

/**
 * Manages the full on-device LLM lifecycle inside app-private storage (`filesDir/local_models`):
 * - File import via Android SAF [Uri] or local [File] with format, size, header, and disk-space checks.
 * - Single-queue serialized loading, inference, cancellation, unloading, and deletion.
 * - Memory pressure awareness ([onTrimMemory]) and graceful OOM / corrupt-file handling.
 * - Never bundles model weights inside APK and never requests broad external storage permissions.
 */
class LocalModelManager(
    private val context: Context,
    private val settingsStore: LocalModelSettingsStore,
    private val engine: LocalInferenceEngine = LiteRtLmInferenceEngine(),
    private val minValidModelBytes: Long = DEFAULT_MIN_MODEL_BYTES
) {
    private val modelsDir: File = File(context.filesDir, "local_models").apply { mkdirs() }
    private val cacheDir: File = File(context.cacheDir, "litert_lm_cache").apply { mkdirs() }
    private val engineMutex = Mutex()

    private val _status = MutableStateFlow(buildInitialSnapshot())
    val status: StateFlow<LocalModelStatusSnapshot> = _status.asStateFlow()

    private fun buildInitialSnapshot(): LocalModelStatusSnapshot {
        val config = settingsStore.loadConfig()
        val metadata = settingsStore.loadMetadata()
        val fileExists = metadata != null && resolveModelFile(metadata).let { it.exists() && it.length() >= minValidModelBytes }
        val initialState = when {
            metadata == null -> LocalModelState.NOT_INSTALLED
            fileExists -> LocalModelState.INSTALLED
            else -> {
                settingsStore.saveMetadata(null)
                LocalModelState.NOT_INSTALLED
            }
        }
        return LocalModelStatusSnapshot(
            state = initialState,
            metadata = if (fileExists) metadata else null,
            config = config,
            backendName = engine.backendDisplayName
        )
    }

    fun currentConfig(): LocalModelConfig = _status.value.config

    fun updateRoutingMode(mode: ModelRoutingMode) {
        val updated = _status.value.config.copy(routingMode = mode)
        settingsStore.saveConfig(updated)
        _status.value = _status.value.copy(config = updated)
    }

    fun updateConfig(transform: (LocalModelConfig) -> LocalModelConfig) {
        val current = _status.value.config
        val next = transform(current).let { cfg ->
            cfg.copy(
                maxOutputTokens = cfg.maxOutputTokens.coerceIn(
                    LocalModelConfig.MIN_OUTPUT_TOKENS,
                    LocalModelConfig.MAX_OUTPUT_TOKENS
                ),
                maxContextTokens = cfg.maxContextTokens.coerceIn(
                    LocalModelConfig.MIN_CONTEXT_TOKENS,
                    LocalModelConfig.MAX_CONTEXT_TOKENS
                )
            )
        }
        settingsStore.saveConfig(next)
        _status.value = _status.value.copy(config = next)
    }

    fun isLowMemoryDeviceOrState(): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.lowMemory
    }

    fun readCurrentProcessPssMb(): Int {
        return runCatching {
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            (memInfo.totalPss / 1024).coerceAtLeast(0)
        }.getOrDefault(0)
    }

    /**
     * Imports a `.litertlm` or `.task` model selected by the user via Android Storage Access Framework.
     */
    suspend fun importFromUri(uri: Uri): LocalModelOperationResult = withContext(Dispatchers.IO) {
        val displayInfo = queryUriDisplayNameAndSize(uri)
        val rawName = displayInfo.first ?: "local_model.litertlm"
        val reportedSize = displayInfo.second
        val ext = extractSupportedExtension(rawName)
            ?: return@withContext markIncompatibleAndReturn(
                "Unsupported model format for '$rawName'. Expected .litertlm or .task."
            )

        if (reportedSize != null && reportedSize in 0 until minValidModelBytes) {
            return@withContext markIncompatibleAndReturn(
                "Model file is too small ($reportedSize bytes) and appears incomplete or corrupted."
            )
        }
        if (reportedSize != null && !hasSufficientDiskSpace(reportedSize)) {
            return@withContext markFailedAndReturn(
                "Insufficient internal storage space to import model (${reportedSize / (1024 * 1024)} MB required)."
            )
        }

        val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: return@withContext markFailedAndReturn("Unable to open selected model file.")
        input.use { stream ->
            importFromStream(
                sourceName = rawName,
                extension = ext,
                expectedSizeBytes = reportedSize,
                inputStream = stream
            )
        }
    }

    /**
     * Imports a local model file (used for local file staging and automated device verification).
     */
    suspend fun importFromLocalFile(file: File): LocalModelOperationResult = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile || !file.canRead()) {
            return@withContext markFailedAndReturn("Model file does not exist or cannot be read: ${file.name}")
        }
        val ext = extractSupportedExtension(file.name)
            ?: return@withContext markIncompatibleAndReturn(
                "Unsupported model format for '${file.name}'. Expected .litertlm or .task."
            )
        val fileSize = file.length()
        if (fileSize < minValidModelBytes) {
            return@withContext markIncompatibleAndReturn(
                "Model file '${file.name}' is too small ($fileSize bytes) or corrupted."
            )
        }
        if (!hasSufficientDiskSpace(fileSize)) {
            return@withContext markFailedAndReturn(
                "Insufficient internal storage space to import '${file.name}'."
            )
        }
        FileInputStream(file).use { stream ->
            importFromStream(
                sourceName = file.name,
                extension = ext,
                expectedSizeBytes = fileSize,
                inputStream = stream
            )
        }
    }

    private suspend fun importFromStream(
        sourceName: String,
        extension: String,
        expectedSizeBytes: Long?,
        inputStream: InputStream
    ): LocalModelOperationResult = engineMutex.withLock {
        // Unload any previously active model before swapping files
        if (engine.isLoaded) {
            engine.unload()
        }
        val previousMetadata = _status.value.metadata
        _status.value = _status.value.copy(
            state = LocalModelState.IMPORTING,
            importProgressPercent = 0,
            errorMessage = null
        )

        val safeFileName = sanitizeFileName(sourceName, extension)
        val stagingFile = File(modelsDir, "$safeFileName.importing")
        val targetFile = File(modelsDir, safeFileName)
        var bytesCopied = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val headerSample = ByteArray(64)
        var headerRead = 0

        try {
            FileOutputStream(stagingFile).use { out ->
                val buffer = ByteArray(256 * 1024)
                var lastProgress = -1
                while (true) {
                    val read = inputStream.read(buffer)
                    if (read <= 0) break
                    if (headerRead < headerSample.size) {
                        val toCopy = minOf(read, headerSample.size - headerRead)
                        System.arraycopy(buffer, 0, headerSample, headerRead, toCopy)
                        headerRead += toCopy
                    }
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                    bytesCopied += read
                    if (expectedSizeBytes != null && expectedSizeBytes > 0L) {
                        val pct = ((bytesCopied * 100L) / expectedSizeBytes).toInt().coerceIn(0, 99)
                        if (pct != lastProgress) {
                            lastProgress = pct
                            _status.value = _status.value.copy(importProgressPercent = pct)
                        }
                    }
                }
                out.flush()
            }

            if (bytesCopied < minValidModelBytes) {
                stagingFile.delete()
                return markIncompatibleAndReturn(
                    "Imported file is too small ($bytesCopied bytes) to be a valid on-device model."
                )
            }
            val headerValidationErr = validateModelHeader(headerSample, headerRead, extension)
            if (headerValidationErr != null) {
                stagingFile.delete()
                return markIncompatibleAndReturn(headerValidationErr)
            }

            // Replace target atomically
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!stagingFile.renameTo(targetFile)) {
                stagingFile.copyTo(targetFile, overwrite = true)
                stagingFile.delete()
            }
            // Remove older model file if filename changed so app storage stays clean
            if (previousMetadata != null && previousMetadata.fileName != safeFileName) {
                resolveModelFile(previousMetadata).delete()
            }

            val shaPrefix = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
            val displayName = deriveDisplayName(sourceName)
            val metadata = LocalModelMetadata(
                modelId = "local:${displayName.lowercase(Locale.US)}:$shaPrefix",
                displayName = displayName,
                fileName = safeFileName,
                format = extension,
                sizeBytes = bytesCopied,
                sha256Prefix = shaPrefix,
                importedAtEpochMs = System.currentTimeMillis()
            )
            settingsStore.saveMetadata(metadata)
            _status.value = _status.value.copy(
                state = LocalModelState.INSTALLED,
                metadata = metadata,
                importProgressPercent = null,
                errorMessage = null
            )
            LocalModelOperationResult(
                success = true,
                message = "Imported local model '${metadata.displayName}' (${bytesCopied / (1024 * 1024)} MB)."
            )
        } catch (ce: CancellationException) {
            stagingFile.delete()
            _status.value = buildInitialSnapshot()
            throw ce
        } catch (t: Throwable) {
            stagingFile.delete()
            markFailedAndReturn("Failed to import local model: ${t.message?.take(180) ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Loads the imported model into the LiteRT-LM native engine off the main thread.
     */
    suspend fun loadModel(): LocalModelOperationResult = engineMutex.withLock {
        val current = _status.value
        val metadata = current.metadata
            ?: return LocalModelOperationResult(false, "No local model installed.")
        val modelFile = resolveModelFile(metadata)
        if (!modelFile.exists() || modelFile.length() < minValidModelBytes) {
            settingsStore.saveMetadata(null)
            _status.value = current.copy(
                state = LocalModelState.NOT_INSTALLED,
                metadata = null,
                errorMessage = "Installed model file is missing."
            )
            return LocalModelOperationResult(false, "Installed model file is missing.")
        }
        if (engine.isLoaded && current.state == LocalModelState.READY) {
            return LocalModelOperationResult(true, "Local model is already loaded.", current.metrics)
        }
        if (isLowMemoryDeviceOrState()) {
            _status.value = current.copy(
                state = LocalModelState.FAILED,
                errorMessage = "Device memory is currently low. Close background apps before loading local model."
            )
            return LocalModelOperationResult(false, "Device memory is currently low.")
        }

        _status.value = current.copy(
            state = LocalModelState.LOADING,
            errorMessage = null
        )

        try {
            val loadMs = engine.load(
                modelFile = modelFile,
                cacheDir = cacheDir,
                backend = current.config.backend,
                maxContextTokens = current.config.maxContextTokens
            )
            val pssMb = readCurrentProcessPssMb()
            val updatedMetrics = _status.value.metrics.copy(
                lastLoadDurationMs = loadMs,
                lastMemoryPssMb = pssMb
            )
            _status.value = _status.value.copy(
                state = LocalModelState.READY,
                errorMessage = null,
                metrics = updatedMetrics
            )
            LocalModelOperationResult(
                success = true,
                message = "Loaded '${metadata.displayName}' in ${loadMs} ms (PSS ${pssMb} MB).",
                metrics = updatedMetrics
            )
        } catch (e: LocalEngineException) {
            val nextState = if (e.code == LocalEngineErrorCode.INCOMPATIBLE) {
                LocalModelState.INCOMPATIBLE
            } else {
                LocalModelState.FAILED
            }
            _status.value = _status.value.copy(
                state = nextState,
                errorMessage = e.message
            )
            LocalModelOperationResult(false, e.message)
        } catch (ce: CancellationException) {
            engine.unload()
            _status.value = _status.value.copy(state = LocalModelState.INSTALLED)
            throw ce
        } catch (t: Throwable) {
            val msg = "Failed to load local model: ${t.message?.take(180) ?: t.javaClass.simpleName}"
            _status.value = _status.value.copy(
                state = LocalModelState.FAILED,
                errorMessage = msg
            )
            LocalModelOperationResult(false, msg)
        }
    }

    /**
     * Executes one serialized inference request on the loaded local engine.
     * Automatically loads an installed model if not yet loaded.
     */
    suspend fun runInference(
        systemPrompt: String?,
        userPrompt: String,
        maxOutputTokens: Int,
        temperature: Double = 0.2,
        onTokenDelta: (String) -> Unit
    ): LocalGenerationResult = engineMutex.withLock {
        val current = _status.value
        val metadata = current.metadata
            ?: throw LocalEngineException(LocalEngineErrorCode.NOT_LOADED, "No local model installed.")
        if (!engine.isLoaded) {
            val modelFile = resolveModelFile(metadata)
            if (!modelFile.exists()) {
                throw LocalEngineException(LocalEngineErrorCode.NOT_LOADED, "Local model file missing.")
            }
            _status.value = current.copy(state = LocalModelState.LOADING, errorMessage = null)
            val loadMs = engine.load(
                modelFile = modelFile,
                cacheDir = cacheDir,
                backend = current.config.backend,
                maxContextTokens = current.config.maxContextTokens
            )
            _status.value = _status.value.copy(
                state = LocalModelState.READY,
                metrics = _status.value.metrics.copy(
                    lastLoadDurationMs = loadMs,
                    lastMemoryPssMb = readCurrentProcessPssMb()
                )
            )
        }

        _status.value = _status.value.copy(state = LocalModelState.GENERATING, errorMessage = null)
        try {
            val effectiveMaxTokens = maxOutputTokens.coerceAtMost(_status.value.config.maxOutputTokens)
                .coerceIn(LocalModelConfig.MIN_OUTPUT_TOKENS, LocalModelConfig.MAX_OUTPUT_TOKENS)
            val result = engine.generate(
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxOutputTokens = effectiveMaxTokens,
                temperature = temperature,
                onTokenDelta = onTokenDelta
            )
            val pssMb = readCurrentProcessPssMb()
            _status.value = _status.value.copy(
                state = if (engine.isLoaded) LocalModelState.READY else LocalModelState.INSTALLED,
                metrics = _status.value.metrics.copy(
                    lastTtftMs = result.ttftMs,
                    lastDecodeTokensPerSec = result.decodeTokensPerSec,
                    lastDecodeTokenCount = result.decodeTokenCount,
                    lastPrefillTokenCount = result.prefillTokenCount,
                    lastTotalLatencyMs = result.totalLatencyMs,
                    lastMemoryPssMb = pssMb
                )
            )
            result
        } catch (ce: CancellationException) {
            _status.value = _status.value.copy(
                state = if (engine.isLoaded) LocalModelState.READY else LocalModelState.INSTALLED
            )
            throw ce
        } catch (e: LocalEngineException) {
            val nextState = when (e.code) {
                LocalEngineErrorCode.INCOMPATIBLE -> LocalModelState.INCOMPATIBLE
                LocalEngineErrorCode.OUT_OF_MEMORY -> {
                    runCatching { engine.unload() }
                    LocalModelState.FAILED
                }
                else -> if (engine.isLoaded) LocalModelState.READY else LocalModelState.FAILED
            }
            _status.value = _status.value.copy(
                state = nextState,
                errorMessage = e.message
            )
            throw e
        } catch (t: Throwable) {
            _status.value = _status.value.copy(
                state = if (engine.isLoaded) LocalModelState.READY else LocalModelState.FAILED,
                errorMessage = t.message?.take(180)
            )
            throw t
        }
    }

    fun cancelActiveGeneration() {
        engine.cancelActiveGeneration()
    }

    suspend fun unloadModel(): LocalModelOperationResult = engineMutex.withLock {
        engine.unload()
        val hasModel = _status.value.metadata != null
        val pssMb = readCurrentProcessPssMb()
        _status.value = _status.value.copy(
            state = if (hasModel) LocalModelState.INSTALLED else LocalModelState.NOT_INSTALLED,
            errorMessage = null,
            metrics = _status.value.metrics.copy(lastMemoryPssMb = pssMb)
        )
        LocalModelOperationResult(
            success = true,
            message = "Local model unloaded (PSS ${pssMb} MB).",
            metrics = _status.value.metrics
        )
    }

    suspend fun deleteModel(): LocalModelOperationResult = engineMutex.withLock {
        engine.unload()
        val existing = _status.value.metadata
        if (existing != null) {
            resolveModelFile(existing).delete()
        }
        modelsDir.listFiles()?.forEach { runCatching { it.delete() } }
        cacheDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        settingsStore.saveMetadata(null)
        _status.value = _status.value.copy(
            state = LocalModelState.NOT_INSTALLED,
            metadata = null,
            importProgressPercent = null,
            errorMessage = null,
            metrics = LocalModelPerformanceMetrics()
        )
        LocalModelOperationResult(true, "Local model deleted.")
    }

    /**
     * Runs a short deterministic on-device self-test (load if needed + short inference).
     */
    suspend fun testModel(): LocalModelOperationResult {
        if (_status.value.metadata == null) {
            return LocalModelOperationResult(false, "No local model installed.")
        }
        return try {
            val res = runInference(
                systemPrompt = "You are a helpful on-device assistant. Reply concisely.",
                userPrompt = "Reply with OK.",
                maxOutputTokens = 64,
                temperature = 0.0,
                onTokenDelta = {}
            )
            val preview = res.text.trim().take(80)
            LocalModelOperationResult(
                success = preview.isNotEmpty(),
                message = if (preview.isNotEmpty()) {
                    "Local model test passed (${res.totalLatencyMs} ms): $preview"
                } else {
                    "Local model returned empty response."
                },
                metrics = _status.value.metrics
            )
        } catch (t: Throwable) {
            LocalModelOperationResult(
                success = false,
                message = "Local model test failed: ${t.message?.take(180) ?: t.javaClass.simpleName}"
            )
        }
    }

    /**
     * Releases native model buffers under Android memory pressure when not actively generating.
     */
    suspend fun onTrimMemory(level: Int) {
        val critical = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        if (critical && _status.value.state == LocalModelState.READY) {
            unloadModel()
        }
    }

    suspend fun releaseResources() {
        unloadModel()
    }

    private fun resolveModelFile(metadata: LocalModelMetadata): File = File(modelsDir, metadata.fileName)

    private fun markIncompatibleAndReturn(reason: String): LocalModelOperationResult {
        val current = _status.value
        _status.value = current.copy(
            state = if (current.metadata != null) LocalModelState.INSTALLED else LocalModelState.INCOMPATIBLE,
            importProgressPercent = null,
            errorMessage = reason
        )
        return LocalModelOperationResult(false, reason)
    }

    private fun markFailedAndReturn(reason: String): LocalModelOperationResult {
        val current = _status.value
        _status.value = current.copy(
            state = if (current.metadata != null) LocalModelState.INSTALLED else LocalModelState.FAILED,
            importProgressPercent = null,
            errorMessage = reason
        )
        return LocalModelOperationResult(false, reason)
    }

    private fun hasSufficientDiskSpace(requiredBytes: Long): Boolean {
        return runCatching {
            val stat = StatFs(modelsDir.absolutePath)
            stat.availableBytes >= requiredBytes + DISK_HEADROOM_BYTES
        }.getOrDefault(true)
    }

    private fun queryUriDisplayNameAndSize(uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            val cursor: Cursor? = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) name = c.getString(nameIdx)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                }
            }
        }
        if (name == null) {
            name = uri.lastPathSegment?.substringAfterLast('/')
        }
        return name to size
    }

    companion object {
        const val DEFAULT_MIN_MODEL_BYTES: Long = 1_048_576L // 1 MB minimum sanity floor
        private const val DISK_HEADROOM_BYTES: Long = 128L * 1024L * 1024L // 128 MB free headroom

        internal fun extractSupportedExtension(fileName: String): String? {
            val lower = fileName.trim().lowercase(Locale.US)
            return when {
                lower.endsWith(".litertlm") -> "litertlm"
                lower.endsWith(".task") -> "task"
                else -> null
            }
        }

        internal fun validateModelHeader(header: ByteArray, length: Int, extension: String): String? {
            if (length < 8) {
                return "Model file header is truncated or empty."
            }
            val asciiPrefix = String(header, 0, minOf(length, 32), Charsets.US_ASCII).trimStart()
            if (asciiPrefix.startsWith("<!DOCTYPE", ignoreCase = true) ||
                asciiPrefix.startsWith("<html", ignoreCase = true) ||
                asciiPrefix.startsWith("{")
            ) {
                return "Selected file appears to be text/HTML rather than a binary .$extension model."
            }
            if (extension == "litertlm") {
                val magic = String(header, 0, 8, Charsets.US_ASCII)
                if (magic != "LITERTLM") {
                    return "Invalid .litertlm header magic (file may be corrupted or wrong format)."
                }
            } else if (extension == "task") {
                // MediaPipe .task bundles are ZIP archives starting with PK\x03\x04
                if (header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) {
                    return "Invalid .task archive header (file may be corrupted or wrong format)."
                }
            }
            return null
        }

        internal fun sanitizeFileName(rawName: String, extension: String): String {
            val base = rawName.substringAfterLast('/')
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .take(80)
                .ifBlank { "model.$extension" }
            return if (base.lowercase(Locale.US).endsWith(".$extension")) base else "$base.$extension"
        }

        internal fun deriveDisplayName(fileName: String): String {
            val base = fileName.substringAfterLast('/')
                .removeSuffix(".litertlm")
                .removeSuffix(".task")
            return when {
                base.startsWith("Qwen2.5-1.5B-Instruct", ignoreCase = true) -> "Qwen2.5-1.5B-Instruct"
                base.startsWith("Qwen2.5-0.5B-Instruct", ignoreCase = true) -> "Qwen2.5-0.5B-Instruct"
                base.startsWith("gemma-3-1b-it", ignoreCase = true) -> "Gemma-3-1B-IT"
                else -> base.take(40).ifBlank { "Local Model" }
            }
        }
    }
}
