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
import com.paos.gallery.model.PhotoAccessCheckResult
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoDateGroup
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoLoadResult
import com.paos.gallery.model.PhotoSearchHit
import com.paos.gallery.model.PhotoSearchResponse
import com.paos.gallery.model.SearchExecutionMode
import com.paos.gallery.model.SemanticIndexProgress
import com.paos.gallery.model.SemanticModelInfo
import com.paos.gallery.semantic.HybridPhotoSearchEngine
import com.paos.gallery.semantic.LocalSemanticEmbedder
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.SemanticIndexEngine
import com.paos.gallery.semantic.SemanticModelManager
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
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class GalleryUiState(
    val accessLevel: PhotoAccessLevel = PhotoAccessLevel.DENIED,
    val loadedPhotos: List<PhotoItem> = emptyList(),
    val totalAccessibleCount: Int = 0,
    val hasMorePages: Boolean = false,
    val isLoadingNextPage: Boolean = false,
    val loadError: String? = null,
    val displayedPhotos: List<PhotoItem> = emptyList(),
    val dateGroups: List<PhotoDateGroup> = emptyList(),
    val analysesByRef: Map<String, PhotoAnalysisRecord> = emptyMap(),
    val indexedRefs: Set<String> = emptySet(),
    val indexedAccessibleCount: Int = 0,
    val searchQuery: String = "",
    val isSearching: Boolean = false,
    val lastSearchResponse: PhotoSearchResponse? = null,
    val searchHitsByRef: Map<String, PhotoSearchHit> = emptyMap(),
    val isLoadingPhotos: Boolean = false,
    val selectedPhotoRef: String? = null,
    val selectionMode: Boolean = false,
    val multiSelectedRefs: Set<String> = emptySet(),
    val pendingConfirmPhoto: PhotoItem? = null,
    val analyzingPhotoRef: String? = null,
    val analysisError: String? = null,
    val statusMessage: String? = null,
    val modelConfig: GalleryModelConfig = GalleryModelConfig(),
    val isTestingConnection: Boolean = false,
    val connectionTestResult: GalleryConnectionTestResult? = null,
    val activeTask: GalleryVisionTaskEntity? = null,
    val unclaimedTask: GalleryVisionTaskEntity? = null,
    val semanticModelInfo: SemanticModelInfo = SemanticModelInfo(),
    val localSemanticIndexEnabled: Boolean = false,
    val indexProgress: SemanticIndexProgress = SemanticIndexProgress()
) {
    val allPhotos: List<PhotoItem> get() = loadedPhotos

    val selectedPhoto: PhotoItem?
        get() = selectedPhotoRef?.let { ref -> loadedPhotos.firstOrNull { it.stableRef == ref } }

    val selectedAnalysis: PhotoAnalysisRecord?
        get() {
            val photo = selectedPhoto ?: return null
            val rec = analysesByRef[photo.stableRef] ?: return null
            return rec.takeIf { it.versionFingerprint == photo.versionFingerprint }
        }

    val analyzedAccessibleCount: Int
        get() = loadedPhotos.count { photo ->
            val rec = analysesByRef[photo.stableRef]
            rec != null && rec.versionFingerprint == photo.versionFingerprint
        }

    val unanalyzedAccessibleCount: Int
        get() = (totalAccessibleCount - analyzedAccessibleCount).coerceAtLeast(0)

    val unindexedAccessibleCount: Int
        get() = (totalAccessibleCount - indexedAccessibleCount).coerceAtLeast(0)
}

/**
 * Coordinates paginated read-only photo browsing (>2,000 photos), persisted Photo Picker grants,
 * foreground-bound single-photo cloud uploads, local semantic indexing, hybrid NL search,
 * and AAP vision/search handoffs.
 */
class GalleryController(
    private val photoRepository: PhotoSourceRepository,
    private val analysisRepository: GalleryAnalysisRepository,
    private val modelConfigStore: GalleryModelConfigStore,
    private val visionProvider: GalleryVisionProvider,
    private val tasks: GalleryTasks?,
    private val semanticModelManager: SemanticModelManager,
    private val embedderProvider: () -> LocalSemanticEmbedder,
    private val semanticIndexEngine: SemanticIndexEngine,
    private val searchEngine: HybridPhotoSearchEngine,
    private val opaqueTokenMapper: OpaquePhotoTokenMapper,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pageSize: Int = DEFAULT_PAGE_SIZE
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val pickerUris = CopyOnWriteArrayList<String>()

    private val isInForeground = AtomicBoolean(true)
    private val foregroundGeneration = AtomicLong(1L)
    private val activeRequestId = AtomicReference<String?>(null)

    private val _uiState = MutableStateFlow(
        GalleryUiState(
            accessLevel = photoRepository.checkAccessLevel(),
            modelConfig = modelConfigStore.load(),
            semanticModelInfo = semanticModelManager.inspectModelFiles(),
            localSemanticIndexEnabled = semanticModelManager.isLocalSemanticIndexEnabled(),
            indexProgress = semanticIndexEngine.progress.value
        )
    )
    val uiState: StateFlow<GalleryUiState> = _uiState.asStateFlow()

    @Volatile
    private var activeCancelSignal: CancelSignal? = null
    private var activeAnalysisJob: Job? = null
    private var activeTestCancel: CancelSignal? = null
    private var activeDownloadCancel: CancelSignal? = null
    private var activeSearchJob: Job? = null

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
        scope.launch {
            semanticModelManager.modelInfo.collect { info ->
                _uiState.update { it.copy(semanticModelInfo = info) }
                refreshIndexCoverage()
            }
        }
        scope.launch {
            semanticIndexEngine.progress.collect { prog ->
                _uiState.update { it.copy(indexProgress = prog) }
            }
        }
        scope.launch {
            analysisRepository.observeAllEmbeddings().collect {
                refreshIndexCoverage()
            }
        }
    }

    fun currentPickerUris(): List<String> = pickerUris.toList()

    /**
     * Persists System Photo Picker URIs to Room so they survive process restarts.
     */
    fun addPickedPhotoUris(uris: List<String>) {
        val clean = uris.filter { it.isNotBlank() }.distinct()
        if (clean.isEmpty()) return
        scope.launch {
            analysisRepository.savePersistedPickerUris(clean)
            clean.forEach { u -> if (u !in pickerUris) pickerUris.add(u) }
            refreshPhotosSuspend()
        }
    }

    fun onForegroundStarted(trustedRequestedTaskId: String?) {
        isInForeground.set(true)
        foregroundGeneration.incrementAndGet()
        scope.launch {
            restorePersistedPickerUris()
            refreshPhotosSuspend()
            refreshModelConfig()
            val store = tasks ?: return@launch
            if (!trustedRequestedTaskId.isNullOrBlank()) {
                val claimed = store.claim(trustedRequestedTaskId)
                _uiState.update { it.copy(activeTask = claimed, unclaimedTask = null) }
                // If Phone Agent guided to a specific searched opaquePhotoId, highlight/open it cleanly (NO auto-upload!)
                val targetOpaque = claimed?.targetOpaquePhotoId
                if (!targetOpaque.isNullOrBlank()) {
                    val match = opaqueTokenMapper.resolveStableRef(targetOpaque, _uiState.value.loadedPhotos)
                    if (match != null) {
                        _uiState.update { it.copy(selectedPhotoRef = match.stableRef) }
                    }
                }
            } else {
                refreshHandoffTaskState()
            }
        }
    }

    /**
     * 0.1 Audit Fix: Leaving foreground immediately cancels any in-flight cloud upload and increments
     * [foregroundGeneration] so stale responses can NEVER save or commit after exiting foreground!
     */
    fun onForegroundStopped() {
        isInForeground.set(false)
        foregroundGeneration.incrementAndGet()
        if (activeAnalysisJob?.isActive == true) {
            cancelActiveAnalysis()
        }
    }

    private suspend fun restorePersistedPickerUris() {
        val stored = runCatching { analysisRepository.listPersistedPickerUris() }.getOrDefault(emptyList())
        if (stored.isEmpty()) return
        val (valid, revoked) = photoRepository.filterReadablePickerUris(stored)
        if (revoked.isNotEmpty()) {
            runCatching { analysisRepository.removePersistedPickerUris(revoked) }
        }
        pickerUris.clear()
        pickerUris.addAll(valid)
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
            val targetOpaque = claimed?.targetOpaquePhotoId
            if (!targetOpaque.isNullOrBlank()) {
                val match = opaqueTokenMapper.resolveStableRef(targetOpaque, _uiState.value.loadedPhotos)
                if (match != null) {
                    _uiState.update { it.copy(selectedPhotoRef = match.stableRef) }
                }
            }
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
            restorePersistedPickerUris()
            refreshPhotosSuspend()
        }
    }

    /**
     * Loads the first page cleanly (for fast UI on >2,000 photos) AND performs authoritative reconciliation
     * ONLY when a complete snapshot succeeds — NEVER pruning records on [PhotoLoadResult.QueryFailed] or [PhotoLoadResult.Partial]!
     */
    private suspend fun refreshPhotosSuspend() {
        _uiState.update { it.copy(isLoadingPhotos = true, loadError = null) }
        val pageRes = photoRepository.loadPhotoPage(limit = pageSize, offset = 0, pickerUris = pickerUris.toList())
        when (pageRes) {
            is PhotoLoadResult.QueryFailed -> {
                // CRITICAL 0.1 FIX: Do NOT wipe analyses or embeddings when MediaStore query fails!
                _uiState.update {
                    it.copy(
                        accessLevel = pageRes.accessLevel,
                        isLoadingPhotos = false,
                        loadError = pageRes.reason
                    )
                }
                return
            }
            is PhotoLoadResult.Complete -> {
                runCatching { analysisRepository.reconcileWithSnapshot(pageRes) }
                applyLoadedPhotos(pageRes.accessLevel, pageRes.photos, pageRes.totalCount, hasMore = false)
            }
            is PhotoLoadResult.Partial -> {
                applyLoadedPhotos(pageRes.accessLevel, pageRes.photos, pageRes.totalCount, hasMore = pageRes.hasMore)
                // Reconcile asynchronously using a full authoritative snapshot so >2,000-photo galleries stay accurate without truncating!
                scope.launch {
                    val full = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
                    if (full is PhotoLoadResult.Complete) {
                        runCatching { analysisRepository.reconcileWithSnapshot(full) }
                        refreshIndexCoverage(full.photos)
                    }
                }
            }
        }
        refreshHandoffTaskState()
    }

    fun loadNextPage() {
        val state = _uiState.value
        if (!state.hasMorePages || state.isLoadingNextPage || state.isLoadingPhotos) return
        scope.launch {
            _uiState.update { it.copy(isLoadingNextPage = true) }
            val nextOffset = _uiState.value.loadedPhotos.size
            val res = photoRepository.loadPhotoPage(limit = pageSize, offset = nextOffset, pickerUris = pickerUris.toList())
            when (res) {
                is PhotoLoadResult.Partial -> {
                    val merged = PhotoGrouping.deduplicatePhotos(_uiState.value.loadedPhotos, res.photos)
                    _uiState.update { st ->
                        recomputeDerived(
                            st.copy(
                                loadedPhotos = merged,
                                totalAccessibleCount = res.totalCount,
                                hasMorePages = res.hasMore,
                                isLoadingNextPage = false
                            )
                        )
                    }
                }
                is PhotoLoadResult.Complete -> {
                    val merged = PhotoGrouping.deduplicatePhotos(_uiState.value.loadedPhotos, res.photos)
                    _uiState.update { st ->
                        recomputeDerived(
                            st.copy(
                                loadedPhotos = merged,
                                totalAccessibleCount = res.totalCount,
                                hasMorePages = false,
                                isLoadingNextPage = false
                            )
                        )
                    }
                }
                is PhotoLoadResult.QueryFailed -> {
                    _uiState.update { it.copy(isLoadingNextPage = false, loadError = res.reason) }
                }
            }
        }
    }

    private suspend fun applyLoadedPhotos(
        access: PhotoAccessLevel,
        photos: List<PhotoItem>,
        totalCount: Int,
        hasMore: Boolean
    ) {
        val liveAnalyses = runCatching {
            analysisRepository.listValidAnalyses().associateBy { it.stableRef }
        }.getOrDefault(emptyMap())
        val embedder = embedderProvider()
        val liveEmbeddings = runCatching {
            analysisRepository.listValidEmbeddings(embedder.modelId, embedder.modelVersion)
        }.getOrDefault(emptyList())
        val loadedVer = photos.associate { it.stableRef to it.versionFingerprint }
        val indexedSet = liveEmbeddings.filter { emb ->
            val v = loadedVer[emb.stableRef]
            v == null || v == emb.versionFingerprint
        }.map { it.stableRef }.toSet()

        _uiState.update { state ->
            val keptSelection = state.selectedPhotoRef?.takeIf { ref -> photos.any { it.stableRef == ref } }
            val keptPending = state.pendingConfirmPhoto?.takeIf { p ->
                photos.any { it.stableRef == p.stableRef && it.versionFingerprint == p.versionFingerprint }
            }
            recomputeDerived(
                state.copy(
                    accessLevel = access,
                    loadedPhotos = photos,
                    totalAccessibleCount = totalCount,
                    hasMorePages = hasMore,
                    analysesByRef = liveAnalyses,
                    indexedRefs = indexedSet,
                    indexedAccessibleCount = minOf(indexedSet.size, totalCount),
                    isLoadingPhotos = false,
                    loadError = null,
                    selectedPhotoRef = keptSelection,
                    pendingConfirmPhoto = keptPending
                )
            )
        }
    }

    private suspend fun refreshIndexCoverage(overrideAllPhotos: List<PhotoItem>? = null) {
        val embedder = embedderProvider()
        val embeddings = runCatching {
            analysisRepository.listValidEmbeddings(embedder.modelId, embedder.modelVersion)
        }.getOrDefault(emptyList())
        val photos = overrideAllPhotos ?: _uiState.value.loadedPhotos
        val verMap = photos.associate { it.stableRef to it.versionFingerprint }
        val validSet = embeddings.filter { emb ->
            val v = verMap[emb.stableRef]
            v == null || v == emb.versionFingerprint
        }.map { it.stableRef }.toSet()
        _uiState.update { state ->
            state.copy(
                indexedRefs = validSet,
                indexedAccessibleCount = minOf(validSet.size, state.totalAccessibleCount)
            )
        }
    }

    fun refreshModelConfig() {
        val cfg = modelConfigStore.load()
        _uiState.update { it.copy(modelConfig = cfg) }
    }

    // =========================================================================
    // Natural Language Hybrid Search (Local-Only, Zero Cloud Upload)
    // =========================================================================

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        activeSearchJob?.cancel()
        if (query.isBlank()) {
            _uiState.update { state ->
                recomputeDerived(
                    state.copy(
                        isSearching = false,
                        lastSearchResponse = null,
                        searchHitsByRef = emptyMap()
                    )
                )
            }
            return
        }
        activeSearchJob = scope.launch {
            _uiState.update { it.copy(isSearching = true) }
            val result = executeLocalSearchInternal(
                rawQuery = query,
                explicitStartDate = null,
                explicitEndDate = null,
                limit = 100
            )
            result.fold(
                onSuccess = { response ->
                    val hitPhotos = response.hits.map { it.photo }
                    val hitMap = response.hits.associateBy { it.photo.stableRef }
                    _uiState.update { state ->
                        if (state.searchQuery != query) return@update state
                        state.copy(
                            isSearching = false,
                            lastSearchResponse = response,
                            searchHitsByRef = hitMap,
                            displayedPhotos = hitPhotos,
                            dateGroups = PhotoGrouping.groupByDate(hitPhotos)
                        )
                    }
                },
                onFailure = {
                    _uiState.update { it.copy(isSearching = false) }
                }
            )
        }
    }

    /**
     * Used by AAP `gallery.search_photos`: executes strictly locally over currently accessible photos
     * WITHOUT auto-uploading any photo or starting background indexing!
     */
    suspend fun executeLocalSearchForAap(
        rawQuery: String,
        explicitStartDate: String? = null,
        explicitEndDate: String? = null,
        limit: Int = 8
    ): Result<PhotoSearchResponse> {
        restorePersistedPickerUris()
        return executeLocalSearchInternal(rawQuery, explicitStartDate, explicitEndDate, limit)
    }

    private suspend fun executeLocalSearchInternal(
        rawQuery: String,
        explicitStartDate: String?,
        explicitEndDate: String?,
        limit: Int
    ): Result<PhotoSearchResponse> {
        val snapshot = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snapshot) {
            is PhotoLoadResult.Complete -> snapshot.photos
            is PhotoLoadResult.Partial -> snapshot.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snapshot.reason))
        }

        val embedder = embedderProvider()
        val semEnabled = semanticModelManager.isLocalSemanticIndexEnabled()
        val analysesMap = analysisRepository.listValidAnalyses().associateBy { it.stableRef }
        val embeddingsMap = if (semEnabled) {
            analysisRepository.listValidEmbeddings(embedder.modelId, embedder.modelVersion)
                .associateBy { it.stableRef }
        } else {
            emptyMap()
        }

        val parsedPreview = com.paos.gallery.semantic.NaturalLanguageQueryParser.parse(
            rawQuery = rawQuery,
            explicitStartDate = explicitStartDate,
            explicitEndDate = explicitEndDate
        )
        val queryVec = if (semEnabled && embedder.isAvailable() && embeddingsMap.isNotEmpty()) {
            embedder.encodeText(parsedPreview.semanticText).getOrNull()
        } else {
            null
        }

        val response = searchEngine.search(
            rawQuery = rawQuery,
            accessiblePhotos = allPhotos,
            embeddingsByRef = embeddingsMap,
            analysesByRef = analysesMap,
            queryVector = queryVec,
            explicitStartDate = explicitStartDate,
            explicitEndDate = explicitEndDate,
            limit = limit
        )
        return Result.success(response)
    }

    // =========================================================================
    // Multi-Select & Local Semantic Index Controls (User-Initiated Only)
    // =========================================================================

    fun toggleSelectionMode() {
        _uiState.update { state ->
            val next = !state.selectionMode
            state.copy(selectionMode = next, multiSelectedRefs = if (next) state.multiSelectedRefs else emptySet())
        }
    }

    fun togglePhotoSelection(stableRef: String) {
        _uiState.update { state ->
            val next = if (stableRef in state.multiSelectedRefs) {
                state.multiSelectedRefs - stableRef
            } else {
                state.multiSelectedRefs + stableRef
            }
            state.copy(multiSelectedRefs = next)
        }
    }

    fun setLocalSemanticIndexEnabled(enabled: Boolean) {
        semanticModelManager.setLocalSemanticIndexEnabled(enabled)
        if (!enabled) {
            semanticIndexEngine.cancel()
        }
        _uiState.update { it.copy(localSemanticIndexEnabled = enabled) }
    }

    fun downloadSemanticModel() {
        activeDownloadCancel?.cancel()
        val sig = CancelSignal()
        activeDownloadCancel = sig
        scope.launch {
            semanticModelManager.downloadOfficialModel(sig)
        }
    }

    fun cancelSemanticModelDownload() {
        activeDownloadCancel?.cancel()
        activeDownloadCancel = null
    }

    fun importSemanticModelFromDirectory(dir: File, onDone: (Result<SemanticModelInfo>) -> Unit = {}) {
        scope.launch {
            val res = semanticModelManager.importFromDirectory(dir)
            refreshIndexCoverage()
            withContext(Dispatchers.Main.immediate) { onDone(res) }
        }
    }

    fun deleteSemanticModel() {
        semanticIndexEngine.cancel()
        scope.launch {
            runCatching { embedderProvider().close() }
            semanticModelManager.deleteModelFiles()
            analysisRepository.clearAllEmbeddings()
            refreshIndexCoverage()
        }
    }

    fun startIndexAllAccessible(forceRebuild: Boolean = false) {
        scope.launch {
            val snapshot = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
            val photos = when (snapshot) {
                is PhotoLoadResult.Complete -> snapshot.photos
                is PhotoLoadResult.Partial -> snapshot.photos
                is PhotoLoadResult.QueryFailed -> {
                    _uiState.update { it.copy(loadError = snapshot.reason) }
                    return@launch
                }
            }
            semanticIndexEngine.startIndexing(photos, forceRebuild = forceRebuild) {
                scope.launch { refreshIndexCoverage(photos) }
            }
        }
    }

    fun startIndexSelectedPhotos() {
        val selectedRefs = _uiState.value.multiSelectedRefs
        if (selectedRefs.isEmpty()) return
        val selectedPhotos = _uiState.value.loadedPhotos.filter { it.stableRef in selectedRefs }
        _uiState.update { it.copy(selectionMode = false, multiSelectedRefs = emptySet()) }
        semanticIndexEngine.startIndexing(selectedPhotos, forceRebuild = false) {
            scope.launch { refreshIndexCoverage() }
        }
    }

    fun pauseIndexing() = semanticIndexEngine.pause()
    fun resumeIndexing() = semanticIndexEngine.resume()
    fun cancelIndexing() = semanticIndexEngine.cancel()

    fun clearAllSemanticIndex(onCleared: (Int) -> Unit = {}) {
        semanticIndexEngine.resetProgress()
        scope.launch {
            val removed = analysisRepository.clearAllEmbeddings()
            refreshIndexCoverage()
            withContext(Dispatchers.Main.immediate) { runCatching { onCleared(removed) } }
        }
    }

    // =========================================================================
    // Photo Viewer & Foreground-Bound Single-Photo Cloud Analysis (0.1 Audit Fixes)
    // =========================================================================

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
     * Step 2: ONLY invoked after explicit user confirmation.
     * Strictly bound to `(requestId, foregroundGeneration, photoStableRef, photoVersionFingerprint, taskId)`.
     * If an active AAP handoff task fails `beginVision`, ABORTS immediately (zero unattached cloud upload!).
     */
    fun confirmUploadAndAnalyze(goal: GalleryVisionGoal, userQuestion: String? = null) {
        val photo = _uiState.value.pendingConfirmPhoto ?: return
        if (!isInForeground.get()) {
            _uiState.update { it.copy(pendingConfirmPhoto = null, analysisError = "App must be in foreground to upload.") }
            return
        }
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
        val requestId = UUID.randomUUID().toString()
        val capturedFgGen = foregroundGeneration.get()
        activeRequestId.set(requestId)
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

        fun stillAuthorizedInForeground(): Boolean =
            isInForeground.get() &&
                foregroundGeneration.get() == capturedFgGen &&
                activeRequestId.get() == requestId &&
                !signal.isCancelled

        activeAnalysisJob = scope.launch {
            val boundTaskId = handoffTask?.id
            // 0.1 Audit Fix: If a handoff task is active, beginVision MUST succeed BEFORE encoding/uploading!
            if (boundTaskId != null && tasks != null) {
                val started = tasks.beginVision(boundTaskId, requestId)
                if (!started) {
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            activeTask = null,
                            analysisError = "Assistant vision task expired or permission was revoked; upload cancelled."
                        )
                    }
                    refreshHandoffTaskState()
                    return@launch
                }
            }

            try {
                // Re-verify live photo access & version + foreground binding before reading/uploading
                val check = photoRepository.checkPhotoVersion(photo.stableRef, photo.versionFingerprint, pickerUris.toList())
                if (check != PhotoAccessCheckResult.ACCESSIBLE_MATCH || !stillAuthorizedInForeground()) {
                    if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            analysisError = if (check == PhotoAccessCheckResult.QUERY_FAILED) {
                                "Unable to verify photo access right now."
                            } else {
                                "Photo is no longer accessible or was modified."
                            }
                        )
                    }
                    if (check == PhotoAccessCheckResult.DELETED_OR_REVOKED) refreshPhotos()
                    return@launch
                }

                val jpegBytes = photoRepository.encodePhotoForUpload(
                    photo = photo,
                    maxEdgePx = effectiveGoal.maxEdgePx,
                    jpegQuality = effectiveGoal.jpegQuality
                ).getOrElse { err ->
                    if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            analysisError = err.message ?: "Failed to prepare photo for upload."
                        )
                    }
                    return@launch
                }

                // Final pre-flight check right before HTTP upload
                if (!stillAuthorizedInForeground() ||
                    (boundTaskId != null && tasks != null && !tasks.validVision(boundTaskId, requestId))
                ) {
                    throw CancellationException("Upload cancelled before network transmission.")
                }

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
                    if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                    val isCancelled = err is CancellationException || signal.isCancelled
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            analysisError = if (isCancelled) null else (err.message ?: "Cloud analysis failed.")
                        )
                    }
                    return@launch
                }

                // Re-verify foreground, requestId, photo version & live grant BEFORE committing!
                val postCheck = photoRepository.checkPhotoVersion(photo.stableRef, photo.versionFingerprint, pickerUris.toList())
                if (!stillAuthorizedInForeground() || postCheck != PhotoAccessCheckResult.ACCESSIBLE_MATCH) {
                    if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                    _uiState.update { it.copy(analyzingPhotoRef = null) }
                    return@launch
                }

                val parsed = runCatching { GalleryVisionProtocol.parse(rawResponse.rawModelText) }.getOrElse { err ->
                    if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                    _uiState.update {
                        it.copy(
                            analyzingPhotoRef = null,
                            analysisError = "Malformed JSON from cloud model: ${err.message}"
                        )
                    }
                    return@launch
                }

                // Unified atomic transaction: persist local analysis + commit AAP task result together!
                val (savedRecord, _) = analysisRepository.saveAnalysisAndCommitTask(
                    photo = photo,
                    goal = effectiveGoal,
                    parsed = parsed,
                    modelName = rawResponse.modelReturned ?: cfg.modelName,
                    taskId = boundTaskId,
                    attemptToken = if (boundTaskId != null) requestId else null,
                    canCommitTask = { liveTask ->
                        stillAuthorizedInForeground() && (tasks?.isVisionGranted(liveTask) == true)
                    }
                )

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
                    runCatching { tasks?.abortVisionAttempt(boundTaskId, requestId) }
                }
                _uiState.update { it.copy(analyzingPhotoRef = null) }
            } finally {
                activeRequestId.compareAndSet(requestId, null)
            }
        }
    }

    fun cancelActiveAnalysis() {
        activeRequestId.set(null)
        activeCancelSignal?.cancel()
        activeCancelSignal = null
        activeAnalysisJob?.cancel()
        activeAnalysisJob = null
        _uiState.update { it.copy(analyzingPhotoRef = null) }
    }

    fun clearAnalysisForPhoto(stableRef: String) {
        scope.launch {
            analysisRepository.deleteAnalysisAndInvalidateTasks(stableRef)
            _uiState.update { state ->
                recomputeDerived(state.copy(analysesByRef = state.analysesByRef - stableRef))
            }
            refreshHandoffTaskState()
        }
    }

    fun clearAllAnalyses(onCleared: (Int) -> Unit = {}) {
        scope.launch {
            val count = analysisRepository.clearAllAnalysesAndInvalidateTasks()
            _uiState.update { state ->
                recomputeDerived(state.copy(analysesByRef = emptyMap()))
            }
            refreshHandoffTaskState()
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
        if (state.searchQuery.isNotBlank() && state.lastSearchResponse != null) {
            return state
        }
        val displayed = if (state.searchQuery.isBlank()) {
            state.loadedPhotos
        } else {
            analysisRepository.filterAnalyzedPhotos(
                query = state.searchQuery,
                accessiblePhotos = state.loadedPhotos,
                analysesByRef = state.analysesByRef
            )
        }
        return state.copy(
            displayedPhotos = displayed,
            dateGroups = PhotoGrouping.groupByDate(displayed)
        )
    }

    fun shutdown() {
        activeRequestId.set(null)
        activeCancelSignal?.cancel()
        activeTestCancel?.cancel()
        activeDownloadCancel?.cancel()
        activeSearchJob?.cancel()
        scope.cancel()
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 180
    }
}
