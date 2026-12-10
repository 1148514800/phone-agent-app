package com.paos.phoneagent.localmodel

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Debug
import android.os.StatFs
import android.provider.OpenableColumns
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.ModelRoutingMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class ImportTxStage {
    DURING_STAGING_WRITE,
    AFTER_VALIDATION_BEFORE_RENAME,
    AFTER_RENAME_BEFORE_METADATA_COMMIT,
    AFTER_METADATA_COMMIT_BEFORE_CLEANUP
}

internal class SimulatedImportCrashError(val stage: ImportTxStage) : Error("Simulated process crash at $stage")

data class LocalModelOperationResult(
    val success: Boolean,
    val message: String,
    val metrics: LocalModelPerformanceMetrics? = null,
    val keptPreviousModel: Boolean = false
)

private data class StartupRecoveryOutcome(
    val metadata: LocalModelMetadata?,
    val state: LocalModelState,
    val errorMessage: String?
)

/**
 * Manages the full on-device LLM lifecycle inside app-private storage (`filesDir/local_models`):
 * - Transactional file import via Android SAF [Uri] or local [File] with staging temp files,
 *   exact expected-size check, header magic check, full SHA-256 calculation, optional expected-digest
 *   matching, startup crash recovery, and preservation of the previous model on ANY failure or cancellation.
 * - Unified manual & auto loading (`ensureLoadedLocked`) with guaranteed state-engine consistency
 *   (never stuck in LOADING or GENERATING), partial-resource cleanup, retry support, and config-drift reload.
 * - Generation-scoped cancellation so cancelling an older request never aborts a newer queued request.
 * - Syncs routing mode & cloud-fallback authorization directly to [DefaultModelRoutingPolicy].
 */
class LocalModelManager(
    private val context: Context?,
    private val settingsStore: LocalModelSettingsStore,
    private val engine: LocalInferenceEngine = LiteRtLmInferenceEngine(),
    private val minValidModelBytes: Long = DEFAULT_MIN_MODEL_BYTES,
    private val routingPolicy: DefaultModelRoutingPolicy? = null,
    modelsDirOverride: File? = null,
    cacheDirOverride: File? = null,
    private val availableDiskBytesProvider: (() -> Long)? = null,
    private val lowMemoryProvider: (() -> Boolean)? = null,
    private val pssMbProvider: (() -> Int)? = null,
    private val legacyBackupRenameHook: ((File, File) -> Boolean)? = null
) {
    private val modelsDir: File = (modelsDirOverride ?: File(requireNotNull(context).filesDir, "local_models")).apply { mkdirs() }
    private val cacheDir: File = (cacheDirOverride ?: File(requireNotNull(context).cacheDir, "litert_lm_cache")).apply { mkdirs() }
    private val engineMutex = Mutex()
    private val generationSeq = AtomicLong(0L)
    private val activeGenerationId = AtomicLong(0L)

    /** Deterministic test hook for simulating abrupt process termination (SIGKILL) at each import stage. */
    @Volatile
    internal var importCrashHookForTests: ((ImportTxStage) -> Unit)? = null

    /** Deterministic test hook for injecting legacy `.backup` rename failure (Phase 3.8 Section 3.3). */
    @Volatile
    internal var legacyBackupRenameHookForTests: ((File, File) -> Boolean)? = null

    private val _status = MutableStateFlow(buildInitialSnapshot())
    val status: StateFlow<LocalModelStatusSnapshot> = _status.asStateFlow()

    init {
        val cfg = _status.value.config
        routingPolicy?.update(
            routingMode = cfg.routingMode,
            allowCloudFallbackInLocalFirst = cfg.allowCloudFallbackInLocalFirst
        )
    }

    /**
     * Authoritative startup crash recovery (Phase 3.7.2 Section 6):
     * - Committed metadata in [settingsStore] is the SOLE source of truth.
     * - Removes any unfinished `*.importing` staging files.
     * - Handles legacy v0.4.7.1 `.backup` recovery using exact size + header + full SHA-256 verification
     *   (never relying on file existence or minimum file size alone).
     * - Cleans up unreferenced orphan immutable model files (both uncommitted new files and superseded old files).
     * - Marks [LocalModelState.FAILED] with an explicit consistency error if the referenced file cannot be
     *   verified against committed metadata — never silently loading the wrong or corrupted model file.
     */
    private fun buildInitialSnapshot(): LocalModelStatusSnapshot {
        val outcome = recoverIncompleteImportsOnStartup()
        val config = settingsStore.loadConfig()
        return LocalModelStatusSnapshot(
            state = outcome.state,
            metadata = outcome.metadata,
            config = config,
            errorMessage = outcome.errorMessage,
            backendName = engine.backendDisplayName,
            loadedBackend = null,
            loadedMaxContextTokens = null
        )
    }

    private fun recoverIncompleteImportsOnStartup(): StartupRecoveryOutcome {
        return runCatching {
            val committedMeta = settingsStore.loadMetadata()
            val initialFiles = modelsDir.listFiles()?.toList().orEmpty()
            var hadInterruptedArtifacts = false

            // 1. Delete all incomplete staging files
            for (f in initialFiles) {
                if (f.name.endsWith(IMPORTING_SUFFIX)) {
                    hadInterruptedArtifacts = true
                    runCatching { f.delete() }
                }
            }

            if (committedMeta == null) {
                // No committed metadata -> delete any orphaned model / backup files
                modelsDir.listFiles()?.forEach { runCatching { it.delete() } }
                return@runCatching StartupRecoveryOutcome(
                    metadata = null,
                    state = LocalModelState.NOT_INSTALLED,
                    errorMessage = null
                )
            }

            val target = File(modelsDir, committedMeta.fileName)
            val legacyBackup = File(modelsDir, "${committedMeta.fileName}$BACKUP_SUFFIX")
            val preservedFiles = mutableSetOf(committedMeta.fileName)
            var consistencyUnprovableReason: String? = null

            // 2. Legacy v0.4.7.1 `.backup` crash recovery using exact size + header + full SHA-256
            if (legacyBackup.exists()) {
                hadInterruptedArtifacts = true
                val targetVerified = verifyFileMatchesMetadata(target, committedMeta, verifyFullHash = true) == null
                if (targetVerified) {
                    runCatching { legacyBackup.delete() }
                } else {
                    val backupVerified = verifyFileMatchesMetadata(legacyBackup, committedMeta, verifyFullHash = true) == null
                    if (backupVerified) {
                        // Phase 3.8 Section 3.3: NEVER delete a verified legacy backup if restoration fails!
                        // Move bad target aside only temporarily or delete uncommitted bad target, then restore.
                        if (target.exists()) runCatching { target.delete() }
                        val restored = (legacyBackupRenameHookForTests ?: legacyBackupRenameHook)?.invoke(legacyBackup, target)
                            ?: legacyBackup.renameTo(target)
                        if (!restored) {
                            preservedFiles.add(legacyBackup.name)
                            consistencyUnprovableReason = "Failed to restore verified legacy backup file; verified backup was preserved for recovery."
                        }
                    } else {
                        runCatching { legacyBackup.delete() }
                        consistencyUnprovableReason = "Neither current file nor legacy backup matches committed SHA-256 metadata."
                    }
                }
            }

            // 3. Delete any remaining unreferenced orphan files (uncommitted new immutable files,
            //    obsolete old immutable files after commit, or stray legacy backups), NEVER deleting [preservedFiles]!
            modelsDir.listFiles()?.forEach { f ->
                if (f.name !in preservedFiles) {
                    hadInterruptedArtifacts = true
                    runCatching { f.delete() }
                }
            }

            if (consistencyUnprovableReason != null) {
                return@runCatching StartupRecoveryOutcome(
                    metadata = committedMeta,
                    state = LocalModelState.FAILED,
                    errorMessage = "Model consistency verification failed: $consistencyUnprovableReason Re-import or delete the model."
                )
            }

            if (!target.exists()) {
                settingsStore.saveMetadata(null)
                return@runCatching StartupRecoveryOutcome(
                    metadata = null,
                    state = LocalModelState.NOT_INSTALLED,
                    errorMessage = null
                )
            }

            // 4. Verify authoritative consistency of committed target file.
            //    Always run full SHA-256 when interrupted transaction artifacts were found or for smaller files;
            //    always run exact size + header check on every startup.
            val shouldHashNow = hadInterruptedArtifacts || committedMeta.sizeBytes <= FULL_HASH_STARTUP_THRESHOLD_BYTES
            val verifyErr = verifyFileMatchesMetadata(target, committedMeta, verifyFullHash = shouldHashNow)
            if (verifyErr != null) {
                return@runCatching StartupRecoveryOutcome(
                    metadata = committedMeta,
                    state = LocalModelState.FAILED,
                    errorMessage = "Model consistency verification failed: $verifyErr Re-import or delete the model."
                )
            }

            StartupRecoveryOutcome(
                metadata = committedMeta,
                state = LocalModelState.INSTALLED,
                errorMessage = null
            )
        }.getOrElse { err ->
            val meta = runCatching { settingsStore.loadMetadata() }.getOrNull()
            StartupRecoveryOutcome(
                metadata = meta,
                state = if (meta != null) LocalModelState.FAILED else LocalModelState.NOT_INSTALLED,
                errorMessage = "Model startup recovery error: ${err.message?.take(140) ?: err.javaClass.simpleName}"
            )
        }
    }

    private fun verifyFileMatchesMetadata(
        file: File,
        metadata: LocalModelMetadata,
        verifyFullHash: Boolean
    ): String? {
        if (!file.exists() || !file.isFile) {
            return "Referenced model file is missing."
        }
        val actualSize = file.length()
        if (actualSize < minValidModelBytes || actualSize != metadata.sizeBytes) {
            return "Model file size mismatch (expected ${metadata.sizeBytes} bytes, found $actualSize bytes)."
        }
        val headerErr = validateModelHeaderFromFile(file, metadata.format)
        if (headerErr != null) {
            return headerErr
        }
        if (verifyFullHash) {
            val actualHash = runCatching { computeFileSha256(file) }.getOrNull()
                ?: return "Unable to compute SHA-256 of model file."
            if (!matchesCommittedMetadataHash(actualHash, metadata)) {
                return "Model SHA-256 digest does not match committed metadata."
            }
        }
        return null
    }

    fun currentConfig(): LocalModelConfig = _status.value.config

    fun allocateGenerationId(): Long = generationSeq.incrementAndGet()

    fun updateRoutingMode(mode: ModelRoutingMode) {
        val updated = _status.value.config.copy(routingMode = mode)
        settingsStore.saveConfig(updated)
        _status.value = _status.value.copy(config = updated)
        routingPolicy?.update(
            routingMode = updated.routingMode,
            allowCloudFallbackInLocalFirst = updated.allowCloudFallbackInLocalFirst
        )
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
        routingPolicy?.update(
            routingMode = next.routingMode,
            allowCloudFallbackInLocalFirst = next.allowCloudFallbackInLocalFirst
        )
    }

    fun isLowMemoryDeviceOrState(): Boolean {
        lowMemoryProvider?.let { return it() }
        val ctx = context ?: return false
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.lowMemory
    }

    fun readCurrentProcessPssMb(): Int {
        pssMbProvider?.let { return it() }
        return runCatching {
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            (memInfo.totalPss / 1024).coerceAtLeast(0)
        }.getOrDefault(0)
    }

    /**
     * Imports a `.litertlm` or `.task` model selected by the user via Android Storage Access Framework.
     */
    suspend fun importFromUri(
        uri: Uri,
        expectedSha256Hex: String? = null
    ): LocalModelOperationResult = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext preserveOldAndReturnFailure("Android context unavailable for URI import.")
        val displayInfo = queryUriDisplayNameAndSize(ctx, uri)
        val rawName = displayInfo.first ?: "local_model.litertlm"
        val reportedSize = displayInfo.second
        val ext = extractSupportedExtension(rawName)
            ?: return@withContext preserveOldAndReturnFailure(
                reason = "Unsupported model format for '$rawName'. Expected .litertlm or .task.",
                incompatibleWhenNoPrevious = true
            )

        if (reportedSize != null && reportedSize in 0 until minValidModelBytes) {
            return@withContext preserveOldAndReturnFailure(
                reason = "Model file is too small ($reportedSize bytes) and appears incomplete or corrupted.",
                incompatibleWhenNoPrevious = true
            )
        }
        if (reportedSize != null && !hasSufficientDiskSpace(reportedSize)) {
            return@withContext preserveOldAndReturnFailure(
                reason = "Insufficient internal storage space to import model (${reportedSize / (1024 * 1024)} MB required)."
            )
        }

        val input = runCatching { ctx.contentResolver.openInputStream(uri) }.getOrNull()
            ?: return@withContext preserveOldAndReturnFailure("Unable to open selected model file.")
        input.use { stream ->
            importFromStream(
                sourceName = rawName,
                extension = ext,
                expectedSizeBytes = reportedSize,
                expectedSha256Hex = expectedSha256Hex,
                inputStream = stream
            )
        }
    }

    /**
     * Imports a local model file (used for local file staging and automated device verification).
     */
    suspend fun importFromLocalFile(
        file: File,
        expectedSizeBytesOverride: Long? = null,
        expectedSha256Hex: String? = null
    ): LocalModelOperationResult = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile || !file.canRead()) {
            return@withContext preserveOldAndReturnFailure("Model file does not exist or cannot be read: ${file.name}")
        }
        val ext = extractSupportedExtension(file.name)
            ?: return@withContext preserveOldAndReturnFailure(
                reason = "Unsupported model format for '${file.name}'. Expected .litertlm or .task.",
                incompatibleWhenNoPrevious = true
            )
        val actualFileSize = file.length()
        val expectedSize = expectedSizeBytesOverride ?: actualFileSize
        if (actualFileSize < minValidModelBytes) {
            return@withContext preserveOldAndReturnFailure(
                reason = "Model file '${file.name}' is too small ($actualFileSize bytes) or corrupted.",
                incompatibleWhenNoPrevious = true
            )
        }
        if (!hasSufficientDiskSpace(maxOf(actualFileSize, expectedSize))) {
            return@withContext preserveOldAndReturnFailure(
                reason = "Insufficient internal storage space to import '${file.name}'."
            )
        }
        FileInputStream(file).use { stream ->
            importFromStream(
                sourceName = file.name,
                extension = ext,
                expectedSizeBytes = expectedSize,
                expectedSha256Hex = expectedSha256Hex,
                inputStream = stream
            )
        }
    }

    /**
     * Crash-safe transactional stream import using immutable versioned filenames + atomic metadata pointer
     * (Phase 3.7.2 Section 6):
     * 1. Streams into a unique temporary `.importing` file without touching or unloading the existing model.
     * 2. Validates minimum size, exact expected size (when known), binary header magic, full SHA-256, and
     *    optional expected SHA-256.
     * 3. Moves the verified staging file to a UNIQUE immutable formal filename (`<base>_<shaPrefix>_<nonce>.<ext>`)
     *    so the existing committed model file is NEVER moved or overwritten in place.
     * 4. Synchronously commits metadata (`SharedPreferences.Editor.commit()`) pointing to the new immutable file.
     * 5. ONLY AFTER metadata commit succeeds does it delete obsolete older model files.
     *
     * On ANY error, metadata-commit failure, or cancellation, the uncommitted staging/immutable file is deleted
     * and the previously committed model + metadata remain 100% intact and usable!
     */
    internal suspend fun importFromStream(
        sourceName: String,
        extension: String,
        expectedSizeBytes: Long?,
        expectedSha256Hex: String? = null,
        inputStream: InputStream
    ): LocalModelOperationResult = engineMutex.withLock {
        val previousSnapshot = _status.value
        val previousMetadata = previousSnapshot.metadata
        val hadUsablePrevious = previousMetadata != null &&
            verifyFileMatchesMetadata(resolveModelFile(previousMetadata), previousMetadata, verifyFullHash = false) == null

        _status.value = previousSnapshot.copy(
            state = LocalModelState.IMPORTING,
            importProgressPercent = 0,
            errorMessage = null
        )

        val txNonce = UUID.randomUUID().toString().replace("-", "").take(10)
        val stagingFile = File(modelsDir, "staging_$txNonce$IMPORTING_SUFFIX")
        var immutableTargetFile: File? = null
        var metadataCommitted = false
        var bytesCopied = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val headerSample = ByteArray(64)
        var headerRead = 0
        var firedStagingCrashHook = false

        try {
            FileOutputStream(stagingFile).use { out ->
                val buffer = ByteArray(256 * 1024)
                var lastProgress = -1
                while (true) {
                    currentCoroutineContext().ensureActive()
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
                    if (!firedStagingCrashHook) {
                        firedStagingCrashHook = true
                        out.flush()
                        importCrashHookForTests?.invoke(ImportTxStage.DURING_STAGING_WRITE)
                    }
                    if (expectedSizeBytes != null && expectedSizeBytes > 0L) {
                        val pct = ((bytesCopied * 100L) / expectedSizeBytes).toInt().coerceIn(0, 99)
                        if (pct != lastProgress) {
                            lastProgress = pct
                            _status.value = _status.value.copy(importProgressPercent = pct)
                        }
                    }
                }
                out.flush()
                runCatching { out.fd.sync() }
            }

            currentCoroutineContext().ensureActive()

            if (bytesCopied < minValidModelBytes) {
                stagingFile.delete()
                return restorePreviousSnapshotOnImportError(
                    previousSnapshot = previousSnapshot,
                    hadUsablePrevious = hadUsablePrevious,
                    reason = "Imported file is too small ($bytesCopied bytes) to be a valid on-device model.",
                    incompatibleWhenNoPrevious = true
                )
            }
            if (expectedSizeBytes != null && expectedSizeBytes > 0L && bytesCopied != expectedSizeBytes) {
                stagingFile.delete()
                return restorePreviousSnapshotOnImportError(
                    previousSnapshot = previousSnapshot,
                    hadUsablePrevious = hadUsablePrevious,
                    reason = "Imported file size mismatch (expected $expectedSizeBytes bytes, got $bytesCopied bytes).",
                    incompatibleWhenNoPrevious = true
                )
            }
            val headerValidationErr = validateModelHeader(headerSample, headerRead, extension)
            if (headerValidationErr != null) {
                stagingFile.delete()
                return restorePreviousSnapshotOnImportError(
                    previousSnapshot = previousSnapshot,
                    hadUsablePrevious = hadUsablePrevious,
                    reason = headerValidationErr,
                    incompatibleWhenNoPrevious = true
                )
            }

            val fullSha256Hex = digest.digest().joinToString("") { "%02x".format(it) }
            val normalizedExpectedSha = expectedSha256Hex?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val verificationLevel = if (normalizedExpectedSha != null) {
                if (fullSha256Hex != normalizedExpectedSha) {
                    stagingFile.delete()
                    return restorePreviousSnapshotOnImportError(
                        previousSnapshot = previousSnapshot,
                        hadUsablePrevious = hadUsablePrevious,
                        reason = "SHA-256 digest mismatch against expected trusted digest.",
                        incompatibleWhenNoPrevious = true
                    )
                }
                LocalModelVerificationLevel.EXPECTED_SHA256_MATCHED
            } else {
                LocalModelVerificationLevel.FINGERPRINT_AND_HEADER_ONLY
            }

            val shaPrefix = fullSha256Hex.take(16)
            val displayName = deriveDisplayName(sourceName)
            var uniqueFileName = buildImmutableFileName(sourceName, extension, shaPrefix, txNonce)
            var candidateFile = File(modelsDir, uniqueFileName)
            if (candidateFile.exists()) {
                val extraNonce = UUID.randomUUID().toString().replace("-", "").take(6)
                uniqueFileName = buildImmutableFileName(sourceName, extension, shaPrefix, "${txNonce}_$extraNonce")
                candidateFile = File(modelsDir, uniqueFileName)
            }

            val newMetadata = LocalModelMetadata(
                modelId = "local:${displayName.lowercase(Locale.US)}:$shaPrefix",
                displayName = displayName,
                fileName = uniqueFileName,
                format = extension,
                sizeBytes = bytesCopied,
                sha256Prefix = shaPrefix,
                importedAtEpochMs = System.currentTimeMillis(),
                sha256Hex = fullSha256Hex,
                verificationLevel = verificationLevel
            )

            // Crash point 2: Staging validated completely, old model untouched
            importCrashHookForTests?.invoke(ImportTxStage.AFTER_VALIDATION_BEFORE_RENAME)

            // Move verified staging file to its unique immutable formal path (old model untouched on disk!)
            if (!stagingFile.renameTo(candidateFile)) {
                throw IllegalStateException("Failed to move verified staging model into immutable storage path.")
            }
            immutableTargetFile = candidateFile

            // Crash point 3: Immutable new file exists on disk, old file untouched, metadata NOT YET committed!
            importCrashHookForTests?.invoke(ImportTxStage.AFTER_RENAME_BEFORE_METADATA_COMMIT)

            // Unload previous engine before committing pointer to the new model
            if (engine.isLoaded) {
                runCatching { engine.unload() }
            }

            // Atomically commit authoritative metadata pointer pointing to the new immutable file
            val committed = settingsStore.saveMetadata(newMetadata)
            if (!committed) {
                throw IllegalStateException("Failed to persist new local model metadata.")
            }
            metadataCommitted = true

            // Crash point 4: New metadata committed durably, old file not yet deleted!
            importCrashHookForTests?.invoke(ImportTxStage.AFTER_METADATA_COMMIT_BEFORE_CLEANUP)

            // ONLY AFTER metadata commit succeeded: delete obsolete older model files
            modelsDir.listFiles()?.forEach { f ->
                if (f.name != uniqueFileName) {
                    runCatching { f.delete() }
                }
            }

            _status.value = _status.value.copy(
                state = LocalModelState.INSTALLED,
                metadata = newMetadata,
                importProgressPercent = null,
                errorMessage = null,
                loadedBackend = null,
                loadedMaxContextTokens = null
            )
            LocalModelOperationResult(
                success = true,
                message = "Imported local model '${newMetadata.displayName}' (${bytesCopied / (1024 * 1024)} MB, SHA-256 ${shaPrefix}…)."
            )
        } catch (simCrash: SimulatedImportCrashError) {
            // Simulate hard process kill (SIGKILL): intentionally skip in-process cleanup so startup recovery is tested!
            throw simCrash
        } catch (ce: CancellationException) {
            if (!metadataCommitted) {
                cleanupUncommittedImportFiles(stagingFile, immutableTargetFile)
            }
            restorePreviousSnapshotAfterCancel(previousSnapshot, hadUsablePrevious)
            throw ce
        } catch (t: Throwable) {
            if (!metadataCommitted) {
                cleanupUncommittedImportFiles(stagingFile, immutableTargetFile)
            }
            // Phase 3.8 Section 3.3: Reconcile in-memory state strictly against actual persisted metadata + disk!
            val persistedMeta = runCatching { settingsStore.loadMetadata() }.getOrNull()
            val persistedUsable = persistedMeta != null &&
                verifyFileMatchesMetadata(resolveModelFile(persistedMeta), persistedMeta, verifyFullHash = false) == null
            val reconciledPrevSnapshot = previousSnapshot.copy(
                metadata = if (persistedUsable) persistedMeta else null
            )
            restorePreviousSnapshotOnImportError(
                previousSnapshot = reconciledPrevSnapshot,
                hadUsablePrevious = persistedUsable,
                reason = "Failed to import local model: ${t.message?.take(180) ?: t.javaClass.simpleName}",
                incompatibleWhenNoPrevious = false
            )
        }
    }

    private fun cleanupUncommittedImportFiles(
        stagingFile: File,
        immutableTargetFile: File?
    ) {
        runCatching { if (stagingFile.exists()) stagingFile.delete() }
        runCatching { if (immutableTargetFile != null && immutableTargetFile.exists()) immutableTargetFile.delete() }
    }

    private fun restorePreviousSnapshotAfterCancel(
        previousSnapshot: LocalModelStatusSnapshot,
        hadUsablePrevious: Boolean
    ) {
        val restoredState = when {
            hadUsablePrevious && engine.isLoaded -> LocalModelState.READY
            hadUsablePrevious -> LocalModelState.INSTALLED
            else -> LocalModelState.NOT_INSTALLED
        }
        _status.value = previousSnapshot.copy(
            state = restoredState,
            importProgressPercent = null,
            errorMessage = null,
            loadedBackend = if (engine.isLoaded) previousSnapshot.loadedBackend else null,
            loadedMaxContextTokens = if (engine.isLoaded) previousSnapshot.loadedMaxContextTokens else null
        )
    }

    private fun restorePreviousSnapshotOnImportError(
        previousSnapshot: LocalModelStatusSnapshot,
        hadUsablePrevious: Boolean,
        reason: String,
        incompatibleWhenNoPrevious: Boolean
    ): LocalModelOperationResult {
        val nextState = when {
            hadUsablePrevious && engine.isLoaded -> LocalModelState.READY
            hadUsablePrevious -> LocalModelState.INSTALLED
            incompatibleWhenNoPrevious -> LocalModelState.INCOMPATIBLE
            else -> LocalModelState.FAILED
        }
        val finalMsg = if (hadUsablePrevious) {
            "$reason Previous local model '${previousSnapshot.metadata?.displayName}' remains usable."
        } else {
            reason
        }
        _status.value = previousSnapshot.copy(
            state = nextState,
            importProgressPercent = null,
            errorMessage = finalMsg,
            loadedBackend = if (engine.isLoaded) previousSnapshot.loadedBackend else null,
            loadedMaxContextTokens = if (engine.isLoaded) previousSnapshot.loadedMaxContextTokens else null
        )
        return LocalModelOperationResult(
            success = false,
            message = finalMsg,
            keptPreviousModel = hadUsablePrevious
        )
    }

    /**
     * Loads the imported model into the LiteRT-LM native engine off the main thread.
     * Shares the exact same unified [ensureLoadedLocked] lifecycle path as auto-loading in [runInference].
     */
    suspend fun loadModel(): LocalModelOperationResult = engineMutex.withLock {
        ensureLoadedLocked(forceReload = false)
    }

    /**
     * Explicitly unloads and reloads the currently installed model using the latest saved
     * [LocalModelConfig.backend] and [LocalModelConfig.maxContextTokens].
     */
    suspend fun reloadModel(): LocalModelOperationResult = engineMutex.withLock {
        ensureLoadedLocked(forceReload = true)
    }

    /**
     * Single unified loading implementation called under [engineMutex] by BOTH manual [loadModel],
     * [reloadModel], and automatic loading inside [runInference] (Phase 3.7.1 Section 5).
     *
     * Guarantees:
     * - Never leaves state permanently in [LocalModelState.LOADING].
     * - Releases any partially initialized native resources on failure or cancellation.
     * - Detects backend/context config drift and reloads cleanly so engine matches displayed config.
     * - Allows clean retry after previous [LocalModelState.FAILED].
     */
    private suspend fun ensureLoadedLocked(forceReload: Boolean): LocalModelOperationResult {
        val current = _status.value
        val metadata = current.metadata
            ?: return LocalModelOperationResult(false, "No local model installed.")
        val modelFile = resolveModelFile(metadata)
        if (!modelFile.exists()) {
            runCatching { engine.unload() }
            settingsStore.saveMetadata(null)
            _status.value = current.copy(
                state = LocalModelState.NOT_INSTALLED,
                metadata = null,
                errorMessage = "Installed model file is missing.",
                loadedBackend = null,
                loadedMaxContextTokens = null
            )
            return LocalModelOperationResult(false, "Installed model file is missing.")
        }
        val needHashRecheck = current.errorMessage?.contains("consistency", ignoreCase = true) == true ||
            metadata.sizeBytes <= FULL_HASH_STARTUP_THRESHOLD_BYTES
        val consistencyErr = verifyFileMatchesMetadata(modelFile, metadata, verifyFullHash = needHashRecheck)
        if (consistencyErr != null) {
            runCatching { engine.unload() }
            val msg = "Model consistency verification failed: $consistencyErr Re-import or delete the model."
            _status.value = current.copy(
                state = LocalModelState.FAILED,
                errorMessage = msg,
                loadedBackend = null,
                loadedMaxContextTokens = null
            )
            return LocalModelOperationResult(false, msg)
        }

        val configMatchesLoaded = current.loadedBackend == current.config.backend &&
            current.loadedMaxContextTokens == current.config.maxContextTokens

        if (!forceReload && engine.isLoaded && current.state == LocalModelState.READY && configMatchesLoaded) {
            return LocalModelOperationResult(true, "Local model is already loaded.", current.metrics)
        }

        if (isLowMemoryDeviceOrState()) {
            if (!engine.isLoaded) {
                _status.value = current.copy(
                    state = LocalModelState.FAILED,
                    errorMessage = "Device memory is currently low. Close background apps before loading local model.",
                    loadedBackend = null,
                    loadedMaxContextTokens = null
                )
            }
            return LocalModelOperationResult(false, "Device memory is currently low.")
        }

        val targetBackend = current.config.backend
        val targetMaxContext = current.config.maxContextTokens

        _status.value = current.copy(
            state = LocalModelState.LOADING,
            errorMessage = null
        )

        return try {
            val loadMs = engine.load(
                modelFile = modelFile,
                cacheDir = cacheDir,
                backend = targetBackend,
                maxContextTokens = targetMaxContext
            )
            val pssMb = readCurrentProcessPssMb()
            val updatedMetrics = _status.value.metrics.copy(
                lastLoadDurationMs = loadMs,
                lastMemoryPssMb = pssMb
            )
            _status.value = _status.value.copy(
                state = LocalModelState.READY,
                errorMessage = null,
                metrics = updatedMetrics,
                loadedBackend = targetBackend,
                loadedMaxContextTokens = targetMaxContext
            )
            LocalModelOperationResult(
                success = true,
                message = "Loaded '${metadata.displayName}' (${targetBackend.name}, ctx=$targetMaxContext) in ${loadMs} ms (PSS ${pssMb} MB).",
                metrics = updatedMetrics
            )
        } catch (ce: CancellationException) {
            runCatching { engine.unload() }
            _status.value = _status.value.copy(
                state = if (_status.value.metadata != null) LocalModelState.INSTALLED else LocalModelState.NOT_INSTALLED,
                loadedBackend = null,
                loadedMaxContextTokens = null
            )
            throw ce
        } catch (e: LocalEngineException) {
            runCatching { engine.unload() }
            val nextState = if (e.code == LocalEngineErrorCode.INCOMPATIBLE) {
                LocalModelState.INCOMPATIBLE
            } else {
                LocalModelState.FAILED
            }
            _status.value = _status.value.copy(
                state = nextState,
                errorMessage = e.message,
                loadedBackend = null,
                loadedMaxContextTokens = null
            )
            LocalModelOperationResult(false, e.message)
        } catch (oom: OutOfMemoryError) {
            runCatching { engine.unload() }
            val msg = "Insufficient memory while loading local model. You can retry after freeing memory."
            _status.value = _status.value.copy(
                state = LocalModelState.FAILED,
                errorMessage = msg,
                loadedBackend = null,
                loadedMaxContextTokens = null
            )
            LocalModelOperationResult(false, msg)
        } catch (t: Throwable) {
            runCatching { engine.unload() }
            val msg = "Failed to load local model: ${t.message?.take(180) ?: t.javaClass.simpleName}"
            _status.value = _status.value.copy(
                state = LocalModelState.FAILED,
                errorMessage = msg,
                loadedBackend = null,
                loadedMaxContextTokens = null
            )
            LocalModelOperationResult(false, msg)
        }
    }

    /**
     * Executes one serialized inference request on the loaded local engine.
     * Automatically loads (or reloads on backend/context drift) via unified [ensureLoadedLocked].
     */
    suspend fun runInference(
        systemPrompt: String?,
        userPrompt: String,
        maxOutputTokens: Int,
        temperature: Double = 0.2,
        generationId: Long = allocateGenerationId(),
        onTokenDelta: (String) -> Unit
    ): LocalGenerationResult = engineMutex.withLock {
        val current = _status.value
        if (current.metadata == null) {
            throw LocalEngineException(LocalEngineErrorCode.NOT_LOADED, "No local model installed.")
        }
        val needsLoadOrReload = !engine.isLoaded ||
            current.state != LocalModelState.READY ||
            current.requiresReload
        if (needsLoadOrReload) {
            val loadRes = ensureLoadedLocked(forceReload = current.requiresReload)
            if (!loadRes.success) {
                val errCode = when (_status.value.state) {
                    LocalModelState.INCOMPATIBLE -> LocalEngineErrorCode.INCOMPATIBLE
                    LocalModelState.NOT_INSTALLED -> LocalEngineErrorCode.NOT_LOADED
                    else -> if (loadRes.message.contains("memory", ignoreCase = true)) {
                        LocalEngineErrorCode.OUT_OF_MEMORY
                    } else {
                        LocalEngineErrorCode.LOAD_FAILED
                    }
                }
                throw LocalEngineException(errCode, loadRes.message)
            }
        }

        activeGenerationId.set(generationId)
        _status.value = _status.value.copy(state = LocalModelState.GENERATING, errorMessage = null)
        try {
            val effectiveMaxTokens = maxOutputTokens.coerceAtMost(_status.value.config.maxOutputTokens)
                .coerceIn(LocalModelConfig.MIN_OUTPUT_TOKENS, LocalModelConfig.MAX_OUTPUT_TOKENS)
            val result = engine.generate(
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxOutputTokens = effectiveMaxTokens,
                temperature = temperature,
                generationId = generationId,
                onTokenDelta = onTokenDelta
            )
            val pssMb = readCurrentProcessPssMb()
            _status.value = _status.value.copy(
                state = if (engine.isLoaded) LocalModelState.READY else LocalModelState.INSTALLED,
                metrics = _status.value.metrics.copy(
                    lastTtftMs = result.ttftMs,
                    lastStreamedChunks = result.streamedChunks,
                    lastDecodeChunksPerSec = result.decodeChunksPerSec,
                    lastEstimatedPromptTokens = result.estimatedPromptTokens,
                    lastEstimatedOutputTokens = result.estimatedOutputTokens,
                    lastActualPromptTokens = result.actualPromptTokens,
                    lastActualOutputTokens = result.actualOutputTokens,
                    lastActualDecodeTokensPerSec = result.actualDecodeTokensPerSec,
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
                LocalEngineErrorCode.INCOMPATIBLE -> {
                    runCatching { engine.unload() }
                    LocalModelState.INCOMPATIBLE
                }
                LocalEngineErrorCode.OUT_OF_MEMORY -> {
                    runCatching { engine.unload() }
                    LocalModelState.FAILED
                }
                else -> if (engine.isLoaded) LocalModelState.READY else LocalModelState.FAILED
            }
            _status.value = _status.value.copy(
                state = nextState,
                errorMessage = e.message,
                loadedBackend = if (engine.isLoaded) _status.value.loadedBackend else null,
                loadedMaxContextTokens = if (engine.isLoaded) _status.value.loadedMaxContextTokens else null
            )
            throw e
        } catch (oom: OutOfMemoryError) {
            runCatching { engine.unload() }
            val err = LocalEngineException(LocalEngineErrorCode.OUT_OF_MEMORY, "Out of memory during local inference.", oom)
            _status.value = _status.value.copy(
                state = LocalModelState.FAILED,
                errorMessage = err.message,
                loadedBackend = null,
                loadedMaxContextTokens = null
            )
            throw err
        } catch (t: Throwable) {
            _status.value = _status.value.copy(
                state = if (engine.isLoaded) LocalModelState.READY else LocalModelState.FAILED,
                errorMessage = t.message?.take(180),
                loadedBackend = if (engine.isLoaded) _status.value.loadedBackend else null,
                loadedMaxContextTokens = if (engine.isLoaded) _status.value.loadedMaxContextTokens else null
            )
            throw t
        } finally {
            activeGenerationId.compareAndSet(generationId, 0L)
            // Final safety guarantee: never leave state stuck in GENERATING or LOADING!
            val st = _status.value.state
            if (st == LocalModelState.GENERATING || st == LocalModelState.LOADING) {
                _status.value = _status.value.copy(
                    state = when {
                        engine.isLoaded -> LocalModelState.READY
                        _status.value.metadata != null -> LocalModelState.INSTALLED
                        else -> LocalModelState.NOT_INSTALLED
                    }
                )
            }
        }
    }

    /**
     * Cancels active generation. Passing [expectedGenerationId] ensures a stale timeout/cancel from an
     * earlier request NEVER cancels a newer queued generation.
     */
    fun cancelActiveGeneration(expectedGenerationId: Long? = null) {
        if (expectedGenerationId != null && activeGenerationId.get() != expectedGenerationId) {
            return
        }
        engine.cancelActiveGeneration(expectedGenerationId)
    }

    suspend fun unloadModel(): LocalModelOperationResult = engineMutex.withLock {
        runCatching { engine.unload() }
        val hasModel = _status.value.metadata != null
        val pssMb = readCurrentProcessPssMb()
        _status.value = _status.value.copy(
            state = if (hasModel) LocalModelState.INSTALLED else LocalModelState.NOT_INSTALLED,
            errorMessage = null,
            metrics = _status.value.metrics.copy(lastMemoryPssMb = pssMb),
            loadedBackend = null,
            loadedMaxContextTokens = null
        )
        LocalModelOperationResult(
            success = true,
            message = "Local model unloaded (PSS ${pssMb} MB).",
            metrics = _status.value.metrics
        )
    }

    suspend fun deleteModel(): LocalModelOperationResult = engineMutex.withLock {
        runCatching { engine.unload() }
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
            metrics = LocalModelPerformanceMetrics(),
            loadedBackend = null,
            loadedMaxContextTokens = null
        )
        LocalModelOperationResult(true, "Local model deleted.")
    }

    /**
     * Runs a short deterministic on-device self-test (load/reload if needed + short inference).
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

    private fun preserveOldAndReturnFailure(
        reason: String,
        incompatibleWhenNoPrevious: Boolean = false
    ): LocalModelOperationResult {
        val current = _status.value
        val hasPrevious = current.metadata != null && resolveModelFile(current.metadata).let {
            it.exists() && it.length() >= minValidModelBytes
        }
        return restorePreviousSnapshotOnImportError(
            previousSnapshot = current,
            hadUsablePrevious = hasPrevious,
            reason = reason,
            incompatibleWhenNoPrevious = incompatibleWhenNoPrevious
        )
    }

    private fun hasSufficientDiskSpace(requiredBytes: Long): Boolean {
        availableDiskBytesProvider?.let { provider ->
            return provider() >= requiredBytes + DISK_HEADROOM_BYTES
        }
        return runCatching {
            val stat = StatFs(modelsDir.absolutePath)
            stat.availableBytes >= requiredBytes + DISK_HEADROOM_BYTES
        }.getOrDefault(true)
    }

    private fun queryUriDisplayNameAndSize(ctx: Context, uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            val cursor: Cursor? = ctx.contentResolver.query(uri, null, null, null, null)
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
        private const val FULL_HASH_STARTUP_THRESHOLD_BYTES: Long = 32L * 1024L * 1024L
        internal const val IMPORTING_SUFFIX = ".importing"
        internal const val BACKUP_SUFFIX = ".backup"

        internal fun buildImmutableFileName(
            rawName: String,
            extension: String,
            shaPrefix: String,
            txNonce: String
        ): String {
            val cleanBase = rawName.substringAfterLast('/')
                .removeSuffix(".$extension")
                .removeSuffix(".${extension.uppercase(Locale.US)}")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .take(48)
                .ifBlank { "model" }
            return "${cleanBase}_${shaPrefix}_${txNonce}.$extension"
        }

        internal fun computeFileSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        internal fun validateModelHeaderFromFile(file: File, extension: String): String? {
            val header = ByteArray(64)
            val read = runCatching {
                FileInputStream(file).use { it.read(header) }
            }.getOrDefault(-1)
            return validateModelHeader(header, read.coerceAtLeast(0), extension)
        }

        internal fun matchesCommittedMetadataHash(actualSha256Hex: String, meta: LocalModelMetadata): Boolean {
            if (meta.sha256Hex.isNotBlank()) {
                return actualSha256Hex.equals(meta.sha256Hex, ignoreCase = true)
            }
            if (meta.sha256Prefix.isNotBlank()) {
                return actualSha256Hex.startsWith(meta.sha256Prefix, ignoreCase = true)
            }
            return false
        }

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
