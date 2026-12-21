package com.paos.gallery.ui

import com.paos.gallery.agent.GalleryTasks
import com.paos.gallery.ai.CancelSignal
import com.paos.gallery.ai.GalleryConnectionTestResult
import com.paos.gallery.ai.GalleryModelConfigStore
import com.paos.gallery.ai.GalleryVisionProtocol
import com.paos.gallery.ai.GalleryVisionProvider
import com.paos.gallery.ai.GalleryVisionRequest
import com.paos.gallery.data.GalleryAnalysisRepository
import com.paos.gallery.data.GalleryTaskPhase
import com.paos.gallery.data.GalleryVisionTaskEntity
import com.paos.gallery.media.PhotoGrouping
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.GalleryModelConfig
import com.paos.gallery.model.GalleryModelCredentials
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoDateGroup
import com.paos.gallery.model.PhotoItem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList

data class GalleryUiState(
    val accessLevel: PhotoAccessLevel = PhotoAccessLevel.DENIED,
    val allPhotos: List<PhotoItem> = emptyList(),
    val displayedPhotos: List<PhotoItem> = emptyList(),
    val dateGroups: List<PhotoDateGroup> = emptyList(),
    val analysesByRef: Map<String, PhotoAnalysisRecord> = emptyMap(),
    val searchQuery: String = "",
    val isLoadingPhotos: Boolean = false,
    val selectedPhotoRef: String? = null,
    val pendingConfirmPhoto: PhotoItem? = null,
    val analyzingPhotoRef: String? = null,
    val analysisError: String? = null,
    val statusMessage: String? = null,
    val modelConfig: GalleryModelConfig = GalleryModelConfig(),
    val isTestingConnection: Boolean = false,
    val connectionTestResult: GalleryConnectionTestResult? = null,
    val activeTask: GalleryVisionTaskEntity? = null,
    val unclaimedTask: GalleryVisionTaskEntity? = null
) {
    val selectedPhoto: PhotoItem?
        get() = selectedPhotoRef?.let { ref -> allPhotos.firstOrNull { it.stableRef == ref } }

    val selectedAnalysis: PhotoAnalysisRecord?
        get() {
            val photo = selectedPhoto ?: return null
            val rec = analysesByRef[photo.stableRef] ?: return null
            return rec.takeIf { it.versionFingerprint == photo.versionFingerprint }
        }

    val totalAccessibleCount: Int get() = allPhotos.size

    val analyzedAccessibleCount: Int
        get() = allPhotos.count { photo ->
            val rec = analysesByRef[photo.stableRef]
            rec != null && rec.versionFingerprint == photo.versionFingerprint
        }

    val unanalyzedAccessibleCount: Int
        get() = (totalAccessibleCount - analyzedAccessibleCount).coerceAtLeast(0)
}

/**
 * Coordinates local read-only photo browsing, version-bound analysis invalidation,
 * honest analyzed-only search, explicit single-photo upload confirmation, and AAP vision handoff.
 */
class GalleryController(
    private val photoRepository: PhotoSourceRepository,
    private val analysisRepository: GalleryAnalysisRepository,
    private val modelConfigStore: GalleryModelConfigStore,
    private val visionProvider: GalleryVisionProvider,
    private val tasks: GalleryTasks?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val pickerUris = CopyOnWriteArrayList<String>()

    private val _uiState = MutableStateFlow(
        GalleryUiState(
            accessLevel = photoRepository.checkAccessLevel(),
            modelConfig = modelConfigStore.load()
        )
    )
    val uiState: StateFlow<GalleryUiState> = _uiState.asStateFlow()

    @Volatile
    private var activeCancelSignal: CancelSignal? = null
    private var activeAnalysisJob: Job? = null
    private var activeTestCancel: CancelSignal? = null

    init {
        tasks?.onTaskChanged = {
            scope.launch { refreshHandoffTaskState() }
        }
        scope.launch {
            analysisRepository.observeValidAnalyses().collect { validMap ->
                _uiState.update { state ->
                    recomputeDerived(state.copy(analysesByRef = validMap))
                }
            }
        }
    }

    fun currentPickerUris(): List<String> = pickerUris.toList()

    fun addPickedPhotoUris(uris: List<String>) {
        var added = false
        for (u in uris) {
            if (u.isNotBlank() && u !in pickerUris) {
                pickerUris.add(u)
                added = true
            }
        }
        if (added) {
            refreshPhotos()
        }
    }

    fun onForegroundStarted(trustedRequestedTaskId: String?) {
        refreshPhotos()
        scope.launch {
            refreshModelConfig()
            val store = tasks ?: return@launch
            if (!trustedRequestedTaskId.isNullOrBlank()) {
                val claimed = store.claim(trustedRequestedTaskId)
                _uiState.update { it.copy(activeTask = claimed, unclaimedTask = null) }
            } else {
                refreshHandoffTaskState()
            }
        }
    }

    fun validateActiveHandoffTask() {
        scope.launch {
            val store = tasks ?: return@launch
            val current = _uiState.value.activeTask
            if (current != null && !store.validVision(current.id)) {
                cancelActiveAnalysis()
                _uiState.update { it.copy(activeTask = null) }
            }
            refreshHandoffTaskState()
        }
    }

    fun claimPendingTask() {
        scope.launch {
            val store = tasks ?: return@launch
            val claimed = store.claim(null)
            _uiState.update { it.copy(activeTask = claimed, unclaimedTask = null) }
        }
    }

    fun cancelActiveTask() {
        val id = _uiState.value.activeTask?.id ?: _uiState.value.unclaimedTask?.id ?: return
        cancelActiveAnalysis()
        scope.launch {
            tasks?.cancelFromUi(id)
            _uiState.update { it.copy(activeTask = null, unclaimedTask = null) }
        }
    }

    fun refreshPhotos() {
        scope.launch {
            _uiState.update { it.copy(isLoadingPhotos = true) }
            val access = photoRepository.checkAccessLevel()
            val photos = runCatching {
                photoRepository.loadAccessiblePhotos(pickerUris.toList())
            }.getOrDefault(emptyList())

            // Reconcile stored AI analyses & completed AAP tasks against live accessible photos + version fingerprints!
            runCatching { analysisRepository.reconcileWithAccessiblePhotos(photos) }
            val liveAnalyses = runCatching {
                analysisRepository.listValidAnalyses().associateBy { it.stableRef }
            }.getOrDefault(emptyMap())

            _uiState.update { state ->
                val keptSelection = state.selectedPhotoRef?.takeIf { ref -> photos.any { it.stableRef == ref } }
                val keptPending = state.pendingConfirmPhoto?.takeIf { p ->
                    photos.any { it.stableRef == p.stableRef && it.versionFingerprint == p.versionFingerprint }
                }
                recomputeDerived(
                    state.copy(
                        accessLevel = access,
                        allPhotos = photos,
                        analysesByRef = liveAnalyses,
                        isLoadingPhotos = false,
                        selectedPhotoRef = keptSelection,
                        pendingConfirmPhoto = keptPending
                    )
                )
            }
            refreshHandoffTaskState()
        }
    }

    fun refreshModelConfig() {
        val cfg = modelConfigStore.load()
        _uiState.update { it.copy(modelConfig = cfg) }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { state ->
            recomputeDerived(state.copy(searchQuery = query))
        }
    }

    fun openPhoto(photo: PhotoItem) {
        _uiState.update { it.copy(selectedPhotoRef = photo.stableRef, analysisError = null) }
    }

    fun closePhotoViewer() {
        _uiState.update { it.copy(selectedPhotoRef = null, pendingConfirmPhoto = null, analysisError = null) }
    }

    /**
     * Step 1 of explicit two-step single-photo upload confirmation.
     * NEVER performs any network call!
     */
    fun requestAnalyzeConfirmation(photo: PhotoItem) {
        _uiState.update {
            it.copy(
                pendingConfirmPhoto = photo,
                analysisError = null,
                modelConfig = modelConfigStore.load()
            )
        }
    }

    fun dismissAnalyzeConfirmation() {
        _uiState.update { it.copy(pendingConfirmPhoto = null) }
    }

    /**
     * Step 2: ONLY invoked after the user explicitly taps Confirm Upload & Analyze.
     * Encodes one resized JPEG in-memory and calls the cloud multimodal provider once (no auto-retry).
     */
    fun confirmUploadAndAnalyze(goal: GalleryVisionGoal, userQuestion: String? = null) {
        val photo = _uiState.value.pendingConfirmPhoto ?: return
        val cfg = modelConfigStore.load()
        val apiKey = modelConfigStore.readApiKeyForCurrentConfig()
        if (!cfg.isConfigured || apiKey.isNullOrBlank()) {
            _uiState.update {
                it.copy(
                    pendingConfirmPhoto = null,
                    analysisError = "Cloud multimodal model is not configured."
                )
            }
            return
        }

        cancelActiveAnalysis()
        val signal = CancelSignal()
        activeCancelSignal = signal
        val handoffTask = _uiState.value.activeTask?.takeIf {
            it.phase in setOf(GalleryTaskPhase.WAITING_SELECTION, GalleryTaskPhase.COMPLETED)
        }
        val effectiveGoal = handoffTask?.let {
            runCatching { GalleryVisionGoal.valueOf(it.visionGoal) }.getOrNull()
        } ?: goal
        val effectiveQuestion = userQuestion?.trim()?.takeIf { it.isNotEmpty() }
            ?: handoffTask?.intent?.takeIf { it.isNotBlank() }

        _uiState.update {
            it.copy(
                pendingConfirmPhoto = null,
                analyzingPhotoRef = photo.stableRef,
                analysisError = null,
                statusMessage = null
            )
        }

        activeAnalysisJob = scope.launch {
            val attemptToken = UUID.randomUUID().toString()
            val boundTaskId = if (handoffTask != null && tasks != null) {
                if (tasks.beginVision(handoffTask.id, attemptToken)) handoffTask.id else null
            } else {
                null
            }

            try {
                // Re-verify live photo access & version before reading/uploading
                val livePhotos = photoRepository.loadAccessiblePhotos(pickerUris.toList())
                val currentPhoto = livePhotos.firstOrNull {
                    it.stableRef == photo.stableRef && it.versionFingerprint == photo.versionFingerprint
                }
                if (currentPhoto == null) {
                    if (boundTaskId != null) tasks?.finishVision(boundTaskId, attemptToken, photo, null) { false }
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            analysisError = "Photo is no longer accessible or was modified."
                        )
                    }
                    refreshPhotos()
                    return@launch
                }

                val jpegBytes = photoRepository.encodePhotoForUpload(
                    photo = currentPhoto,
                    maxEdgePx = effectiveGoal.maxEdgePx,
                    jpegQuality = effectiveGoal.jpegQuality
                ).getOrElse { err ->
                    if (boundTaskId != null) tasks?.finishVision(boundTaskId, attemptToken, currentPhoto, null) { false }
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            analysisError = err.message ?: "Failed to prepare photo for upload."
                        )
                    }
                    return@launch
                }

                if (signal.isCancelled) throw CancellationException("Cancelled before upload.")

                val credentials = GalleryModelCredentials(
                    baseUrl = cfg.baseUrl,
                    modelName = cfg.modelName,
                    apiKey = apiKey,
                    timeoutSeconds = cfg.timeoutSeconds
                )
                val rawResponse = visionProvider.analyzePhoto(
                    request = GalleryVisionRequest(
                        credentials = credentials,
                        jpegBytes = jpegBytes,
                        goal = effectiveGoal,
                        userQuestion = effectiveQuestion
                    ),
                    cancelSignal = signal
                ).getOrElse { err ->
                    if (boundTaskId != null) tasks?.finishVision(boundTaskId, attemptToken, currentPhoto, null) { false }
                    val isCancelled = err is CancellationException || signal.isCancelled
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            analysisError = if (isCancelled) null else (err.message ?: "Cloud analysis failed.")
                        )
                    }
                    return@launch
                }

                if (signal.isCancelled) throw CancellationException("Cancelled after upload.")

                val parsed = runCatching { GalleryVisionProtocol.parse(rawResponse.rawModelText) }.getOrElse { err ->
                    if (boundTaskId != null) tasks?.finishVision(boundTaskId, attemptToken, currentPhoto, null) { false }
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            analysisError = "Malformed JSON from cloud model: ${err.message}"
                        )
                    }
                    return@launch
                }

                // Persist version-bound local analysis record
                val savedRecord = analysisRepository.saveAnalysis(
                    photo = currentPhoto,
                    goal = effectiveGoal,
                    parsed = parsed,
                    modelName = rawResponse.modelReturned ?: cfg.modelName
                )

                // If linked to an active AAP handoff task, publish strictly privacy-safe AAP JSON (no URI/Base64/key)
                if (boundTaskId != null && tasks != null) {
                    val aapJson = parsed.toAapVisionResultJson(version = savedRecord.analysisVersion)
                    tasks.finishVision(boundTaskId, attemptToken, currentPhoto, aapJson) { !signal.isCancelled }
                }

                val updatedTask = boundTaskId?.let { tasks?.getTask(it) } ?: _uiState.value.activeTask
                _uiState.update { state ->
                    val nextMap = state.analysesByRef + (savedRecord.stableRef to savedRecord)
                    recomputeDerived(
                        state.copy(
                            analysesByRef = nextMap,
                            analyzingPhotoRef = null,
                            analysisError = null,
                            activeTask = updatedTask
                        )
                    )
                }
            } catch (_: CancellationException) {
                if (boundTaskId != null) {
                    runCatching { tasks?.finishVision(boundTaskId, attemptToken, photo, null) { false } }
                }
                _uiState.update { it.copy(analyzingPhotoRef = null) }
            }
        }
    }

    fun cancelActiveAnalysis() {
        activeCancelSignal?.cancel()
        activeCancelSignal = null
        activeAnalysisJob?.cancel()
        activeAnalysisJob = null
        _uiState.update { it.copy(analyzingPhotoRef = null) }
    }

    fun clearAnalysisForPhoto(stableRef: String) {
        scope.launch {
            analysisRepository.deleteAnalysis(stableRef)
            _uiState.update { state ->
                recomputeDerived(state.copy(analysesByRef = state.analysesByRef - stableRef))
            }
        }
    }

    fun clearAllAnalyses(onCleared: (Int) -> Unit = {}) {
        scope.launch {
            val count = analysisRepository.clearAllAnalyses()
            _uiState.update { state ->
                recomputeDerived(state.copy(analysesByRef = emptyMap()))
            }
            withContext(Dispatchers.Main.immediate) {
                runCatching { onCleared(count) }
            }
        }
    }

    fun saveModelConfig(
        baseUrl: String,
        modelName: String,
        timeoutSeconds: Int,
        apiKey: String?
    ): Result<GalleryModelConfig> {
        val result = modelConfigStore.save(baseUrl, modelName, timeoutSeconds, apiKey)
        result.onSuccess { cfg ->
            _uiState.update { it.copy(modelConfig = cfg, connectionTestResult = null) }
        }
        return result
    }

    fun clearApiKey(): Result<GalleryModelConfig> {
        val result = modelConfigStore.clearApiKey()
        result.onSuccess { cfg ->
            _uiState.update { it.copy(modelConfig = cfg, connectionTestResult = null) }
        }
        return result
    }

    fun testModelConnection(
        draftBaseUrl: String,
        draftModelName: String,
        draftTimeoutSeconds: Int,
        draftApiKey: String
    ) {
        activeTestCancel?.cancel()
        val signal = CancelSignal()
        activeTestCancel = signal
        val effectiveKey = draftApiKey.trim().ifEmpty { modelConfigStore.readApiKeyForCurrentConfig().orEmpty() }
        val credentials = GalleryModelCredentials(
            baseUrl = draftBaseUrl.trim(),
            modelName = draftModelName.trim(),
            apiKey = effectiveKey,
            timeoutSeconds = draftTimeoutSeconds
        )
        _uiState.update { it.copy(isTestingConnection = true, connectionTestResult = null) }
        scope.launch {
            val result = visionProvider.testConnection(credentials, signal)
            _uiState.update { it.copy(isTestingConnection = false, connectionTestResult = result) }
        }
    }

    fun dismissStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    private suspend fun refreshHandoffTaskState() {
        val store = tasks ?: return
        val currentActive = _uiState.value.activeTask?.let { store.getTask(it.id) }
        val keptActive = currentActive?.takeIf {
            it.phase in setOf(GalleryTaskPhase.WAITING_SELECTION, GalleryTaskPhase.ANALYZING, GalleryTaskPhase.COMPLETED)
        }
        val pending = if (keptActive == null) store.nextActiveTask() else null
        _uiState.update {
            it.copy(
                activeTask = keptActive,
                unclaimedTask = pending
            )
        }
    }

    private fun recomputeDerived(state: GalleryUiState): GalleryUiState {
        val displayed = analysisRepository.filterAnalyzedPhotos(
            query = state.searchQuery,
            accessiblePhotos = state.allPhotos,
            analysesByRef = state.analysesByRef
        )
        val groups = PhotoGrouping.groupByDate(displayed)
        return state.copy(
            displayedPhotos = displayed,
            dateGroups = groups
        )
    }

    fun shutdown() {
        activeCancelSignal?.cancel()
        activeTestCancel?.cancel()
        scope.cancel()
    }
}
