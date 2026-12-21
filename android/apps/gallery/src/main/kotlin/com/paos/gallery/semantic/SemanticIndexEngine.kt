package com.paos.gallery.semantic

import com.paos.gallery.data.GalleryAnalysisRepository
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.SemanticIndexJobState
import com.paos.gallery.model.SemanticIndexProgress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground-visible, user-initiated incremental local semantic indexing engine.
 *
 * Guarantees:
 * - Strictly local on-device execution — ZERO network/cloud uploads.
 * - Requires explicit local semantic index consent (`isConsentGranted()`).
 * - Skips photos already indexed for the exact `(stableRef, versionFingerprint, modelId, modelVersion)`.
 * - Supports Pause, Resume, Cancel, Failure Recovery, and Selected-Subset or Full-Gallery indexing.
 * - Yields between photos so UI scrolling, zooming, and preview remain smooth and responsive.
 */
class SemanticIndexEngine(
    private val photoRepository: PhotoSourceRepository,
    private val analysisRepository: GalleryAnalysisRepository,
    private val embedderProvider: () -> LocalSemanticEmbedder,
    private val isConsentGranted: () -> Boolean,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val _progress = MutableStateFlow(SemanticIndexProgress())
    val progress: StateFlow<SemanticIndexProgress> = _progress.asStateFlow()

    private val paused = AtomicBoolean(false)
    private var activeJob: Job? = null

    fun startIndexing(
        targetPhotos: List<PhotoItem>,
        forceRebuild: Boolean = false,
        onBatchUpdated: () -> Unit = {}
    ) {
        if (!isConsentGranted()) {
            _progress.value = SemanticIndexProgress(
                jobState = SemanticIndexJobState.ERROR,
                lastError = "Local semantic indexing permission is disabled."
            )
            return
        }
        val embedder = embedderProvider()
        if (!embedder.isAvailable()) {
            _progress.value = SemanticIndexProgress(
                jobState = SemanticIndexJobState.ERROR,
                lastError = "Local semantic model is not installed."
            )
            return
        }

        cancel()
        paused.set(false)
        _progress.value = SemanticIndexProgress(
            jobState = SemanticIndexJobState.INDEXING,
            totalInJob = targetPhotos.size
        )

        activeJob = scope.launch {
            try {
                // Purge embeddings from older/different models automatically on version change
                analysisRepository.invalidateEmbeddingsForModelChange(embedder.modelId, embedder.modelVersion)
                if (forceRebuild) {
                    analysisRepository.clearAllEmbeddings()
                }

                val existingMap = analysisRepository
                    .listValidEmbeddings(embedder.modelId, embedder.modelVersion)
                    .associateBy { it.stableRef }

                var processed = 0
                var newlyIndexed = 0
                var skipped = 0
                var failed = 0
                var totalEncodeMs = 0L

                for (photo in targetPhotos) {
                    if (!isActive || !isConsentGranted()) {
                        _progress.update { it.copy(jobState = SemanticIndexJobState.CANCELLED) }
                        return@launch
                    }
                    while (paused.get() && isActive) {
                        _progress.update { it.copy(jobState = SemanticIndexJobState.PAUSED) }
                        delay(150L)
                    }
                    if (!isActive) return@launch
                    if (_progress.value.jobState == SemanticIndexJobState.PAUSED) {
                        _progress.update { it.copy(jobState = SemanticIndexJobState.INDEXING) }
                    }

                    val existing = existingMap[photo.stableRef]
                    if (!forceRebuild && existing != null && existing.versionFingerprint == photo.versionFingerprint) {
                        skipped++
                        processed++
                        _progress.update {
                            it.copy(
                                processedInJob = processed,
                                skippedAlreadyIndexed = skipped
                            )
                        }
                        yield()
                        continue
                    }

                    val t0 = System.nanoTime()
                    val bmpRes = photoRepository.loadSemanticInputBitmap(photo, targetSize = OnnxSigLip2Embedder.INPUT_SIZE)
                    val vecRes = bmpRes.fold(
                        onSuccess = { bmp ->
                            try {
                                embedder.encodeImageBitmap(bmp)
                            } finally {
                                if (!bmp.isRecycled) bmp.recycle()
                            }
                        },
                        onFailure = { Result.failure(it) }
                    )
                    val encodeMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)

                    vecRes.fold(
                        onSuccess = { vector ->
                            analysisRepository.upsertEmbedding(
                                photo = photo,
                                modelId = embedder.modelId,
                                modelVersion = embedder.modelVersion,
                                vector = vector
                            )
                            newlyIndexed++
                            totalEncodeMs += encodeMs
                        },
                        onFailure = {
                            analysisRepository.markEmbeddingFailed(
                                photo = photo,
                                modelId = embedder.modelId,
                                modelVersion = embedder.modelVersion
                            )
                            failed++
                        }
                    )

                    processed++
                    val avgMs = if (newlyIndexed > 0) totalEncodeMs / newlyIndexed else 0L
                    _progress.update {
                        it.copy(
                            processedInJob = processed,
                            newlyIndexedInJob = newlyIndexed,
                            skippedAlreadyIndexed = skipped,
                            failedInJob = failed,
                            avgEncodeMs = avgMs
                        )
                    }
                    if (processed % 5 == 0 || processed == targetPhotos.size) {
                        onBatchUpdated()
                    }
                    yield()
                }

                _progress.update { it.copy(jobState = SemanticIndexJobState.COMPLETED) }
                onBatchUpdated()
            } catch (_: kotlinx.coroutines.CancellationException) {
                _progress.update { it.copy(jobState = SemanticIndexJobState.CANCELLED) }
            } catch (t: Throwable) {
                _progress.update {
                    it.copy(
                        jobState = SemanticIndexJobState.ERROR,
                        lastError = t.message ?: t::class.java.simpleName
                    )
                }
            } finally {
                // Free the vision ONNX session once indexing finishes or stops to keep RAM low.
                runCatching { embedder.releaseVisionSession() }
            }
        }
    }

    fun pause() {
        if (activeJob?.isActive == true) {
            paused.set(true)
            _progress.update { it.copy(jobState = SemanticIndexJobState.PAUSED) }
        }
    }

    fun resume() {
        if (activeJob?.isActive == true) {
            paused.set(false)
            _progress.update { it.copy(jobState = SemanticIndexJobState.INDEXING) }
        }
    }

    fun cancel() {
        paused.set(false)
        activeJob?.cancel()
        activeJob = null
        if (_progress.value.jobState in setOf(SemanticIndexJobState.INDEXING, SemanticIndexJobState.PAUSED)) {
            _progress.update { it.copy(jobState = SemanticIndexJobState.CANCELLED) }
        }
    }

    fun resetProgress() {
        cancel()
        _progress.value = SemanticIndexProgress()
    }

    fun shutdown() {
        cancel()
        scope.cancel()
    }
}
