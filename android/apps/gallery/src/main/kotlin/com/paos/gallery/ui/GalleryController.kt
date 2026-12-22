package com.paos.gallery.ui

import com.paos.gallery.agent.GalleryTasks
import com.paos.gallery.ai.CancelSignal
import com.paos.gallery.ai.GalleryConnectionTestResult
import com.paos.gallery.ai.GalleryModelConfigStore
import com.paos.gallery.ai.GalleryVisionProtocol
import com.paos.gallery.ai.GalleryVisionProvider
import com.paos.gallery.ai.GalleryVisionRequest
import com.paos.gallery.ai.MultiPhotoExecutionResult
import com.paos.gallery.ai.MultiPhotoVisionEngine
import com.paos.gallery.data.GalleryAnalysisRepository
import com.paos.gallery.data.GalleryTaskPhase
import com.paos.gallery.data.GalleryVisionTaskEntity
import com.paos.gallery.media.PhotoGrouping
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.AlbumChangeLogRecord
import com.paos.gallery.model.GalleryModelConfig
import com.paos.gallery.model.GalleryModelCredentials
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.MultiPhotoConfirmMode
import com.paos.gallery.model.MultiPhotoExecutionStrategy
import com.paos.gallery.model.MultiPhotoItemState
import com.paos.gallery.model.MultiPhotoItemStatus
import com.paos.gallery.model.MultiPhotoMergedResult
import com.paos.gallery.model.MultiPhotoSessionState
import com.paos.gallery.model.OrganizeJobProgress
import com.paos.gallery.model.VirtualAlbum
import com.paos.gallery.model.VirtualAlbumTheme
import com.paos.gallery.model.OrganizeJobState
import com.paos.gallery.model.ParsedTimeRange
import com.paos.gallery.model.PhotoAccessCheckResult
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoClusterGroup
import com.paos.gallery.model.PhotoDateGroup
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoLoadResult
import com.paos.gallery.model.PhotoPageCursor
import com.paos.gallery.model.PhotoSearchHit
import com.paos.gallery.model.PhotoSearchResponse
import com.paos.gallery.model.PhotoVisualFeatureRecord
import com.paos.gallery.model.SemanticIndexProgress
import com.paos.gallery.model.SemanticModelInfo
import com.paos.gallery.model.SimilarPhotoSearchResponse
import com.paos.gallery.model.SmartCategorySummary
import com.paos.gallery.model.SmartPhotoCategory
import com.paos.gallery.organize.ImageSimilaritySearchEngine
import com.paos.gallery.organize.PerceptualHashAndQuality
import com.paos.gallery.organize.PhotoClusteringAndDuplicateEngine
import com.paos.gallery.organize.SmartCategoryEngine
import com.paos.gallery.semantic.HybridPhotoSearchEngine
import com.paos.gallery.semantic.LocalSemanticEmbedder
import com.paos.gallery.semantic.NaturalLanguageQueryParser
import com.paos.gallery.semantic.OnnxSigLip2Embedder
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.SemanticIndexEngine
import com.paos.gallery.semantic.SemanticModelManager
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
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
    val nextPageCursor: PhotoPageCursor? = null,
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
    // 0.2 Audit Fix #1: Store selectedPhotoItem directly so search hits, AAP targets, category photos,
    // similar results, and cluster members open cleanly even when beyond page 1!
    val selectedPhotoRef: String? = null,
    val selectedPhotoItem: PhotoItem? = null,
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
    val indexProgress: SemanticIndexProgress = SemanticIndexProgress(),
    // Gallery 0.3 — Smart Categories, Image-to-Image Search, Similar Clustering & Cleanup
    val categoriesByPhotoRef: Map<String, Set<SmartPhotoCategory>> = emptyMap(),
    val categorySummaries: List<SmartCategorySummary> = emptyList(),
    val uncategorizedCount: Int = 0,
    val activeCategoryFilter: SmartPhotoCategory? = null,
    val activeCategoryPhotos: List<PhotoItem> = emptyList(),
    val showingUncategorized: Boolean = false,
    val similarSearchResponse: SimilarPhotoSearchResponse? = null,
    val isSearchingSimilar: Boolean = false,
    val similarSearchError: String? = null,
    val similarFilterCategory: SmartPhotoCategory? = null,
    val similarFilterTimeQuery: String = "",
    val clusterGroups: List<PhotoClusterGroup> = emptyList(),
    val organizeProgress: OrganizeJobProgress = OrganizeJobProgress(),
    // Gallery 0.4 — Multi-Photo Comprehensive Understanding Session
    val multiPhotoSession: MultiPhotoSessionState? = null,
    // Gallery 0.5 — Persistent Custom Virtual Albums & Undoable Change Log
    val virtualAlbums: List<VirtualAlbum> = emptyList(),
    val albumChangeLogs: List<AlbumChangeLogRecord> = emptyList(),
    val selectedAlbumId: String? = null
) {
    val selectedAlbum: VirtualAlbum?
        get() = selectedAlbumId?.let { id -> virtualAlbums.firstOrNull { it.albumId == id } }
    val allPhotos: List<PhotoItem> get() = loadedPhotos

    val selectedPhoto: PhotoItem?
        get() = selectedPhotoItem
            ?: selectedPhotoRef?.let { ref ->
                loadedPhotos.firstOrNull { it.stableRef == ref }
                    ?: searchHitsByRef[ref]?.photo
                    ?: activeCategoryPhotos.firstOrNull { it.stableRef == ref }
                    ?: similarSearchResponse?.hits?.firstOrNull { it.photo.stableRef == ref }?.photo
            }

    val selectedAnalysis: PhotoAnalysisRecord?
        get() {
            val photo = selectedPhoto ?: return null
            val rec = analysesByRef[photo.stableRef] ?: return null
            return rec.takeIf { it.versionFingerprint == photo.versionFingerprint }
        }

    val selectedPhotoCategories: Set<SmartPhotoCategory>
        get() = selectedPhoto?.let { categoriesByPhotoRef[it.stableRef] }.orEmpty()

    val analyzedAccessibleCount: Int
        get() = loadedPhotos.count { photo ->
            val rec = analysesByRef[photo.stableRef]
            rec != null && rec.versionFingerprint == photo.versionFingerprint
        }

    val unanalyzedAccessibleCount: Int
        get() = (totalAccessibleCount - analyzedAccessibleCount).coerceAtLeast(0)

    val unindexedAccessibleCount: Int
        get() = (totalAccessibleCount - indexedAccessibleCount).coerceAtLeast(0)

    val duplicateGroups: List<PhotoClusterGroup>
        get() = clusterGroups.filter { it.isDuplicateTier }

    val similarOnlyGroups: List<PhotoClusterGroup>
        get() = clusterGroups.filter { !it.isDuplicateTier }

    val totalReclaimableBytes: Long
        get() = duplicateGroups.sumOf { it.reclaimableBytes.coerceAtLeast(0L) }
}

/**
 * Coordinates keyset-paginated read-only photo browsing (>10,000 photos), persisted Photo Picker grants,
 * foreground-bound single-photo cloud uploads, local semantic indexing, hybrid NL search,
 * smart zero-shot categorization, image-to-image search, scalable clustering & 3-tier duplicate detection,
 * and AAP v0.1 vision/search/organization tools.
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
    private val smartCategoryEngine: SmartCategoryEngine = SmartCategoryEngine(),
    private val imageSimilarityEngine: ImageSimilaritySearchEngine = ImageSimilaritySearchEngine(opaqueTokenMapper),
    private val clusteringEngine: PhotoClusteringAndDuplicateEngine = PhotoClusteringAndDuplicateEngine(opaqueTokenMapper),
    private val foregroundFlag: AtomicBoolean = AtomicBoolean(true),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pageSize: Int = DEFAULT_PAGE_SIZE
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val pickerUris = CopyOnWriteArrayList<String>()

    private val foregroundGeneration = AtomicLong(1L)
    private val activeRequestId = AtomicReference<String?>(null)
    private val organizePaused = AtomicBoolean(false)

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
    @Volatile
    private var activeMultiCancelSignal: CancelSignal? = null
    private var activeMultiAnalysisJob: Job? = null
    private val activeMultiRequestId = AtomicReference<String?>(null)
    private var activeTestCancel: CancelSignal? = null
    private var activeDownloadCancel: CancelSignal? = null
    private var activeSearchJob: Job? = null
    private var activeSimilarJob: Job? = null
    private var activeOrganizeJob: Job? = null
    private val multiPhotoVisionEngine = MultiPhotoVisionEngine(visionProvider)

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
        scope.launch {
            analysisRepository.observeAllCategories().collect {
                refreshOrganizationViews()
            }
        }
        scope.launch {
            analysisRepository.observeClusterGroups().collect {
                refreshOrganizationViews()
            }
        }
        scope.launch {
            analysisRepository.observeVirtualAlbums().collect {
                refreshVirtualAlbums()
            }
        }
        scope.launch {
            analysisRepository.observeAllVirtualAlbumPhotos().collect {
                refreshVirtualAlbums()
            }
        }
        scope.launch {
            analysisRepository.observeRecentAlbumChangeLogs().collect {
                val logs = runCatching { analysisRepository.listRecentAlbumChangeLogs() }.getOrDefault(emptyList())
                _uiState.update { it.copy(albumChangeLogs = logs) }
            }
        }
    }

    fun currentPickerUris(): List<String> = pickerUris.toList()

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
        foregroundFlag.set(true)
        foregroundGeneration.incrementAndGet()
        scope.launch {
            val store = tasks
            val claimedTask = if (store != null && !trustedRequestedTaskId.isNullOrBlank()) {
                store.claim(trustedRequestedTaskId).also { claimed ->
                    _uiState.update { it.copy(activeTask = claimed, unclaimedTask = null) }
                }
            } else {
                null
            }
            restorePersistedPickerUris()
            refreshPhotosSuspend()
            refreshModelConfig()
            if (claimedTask != null) {
                prepareUiForClaimedTaskSuspend(claimedTask)
            } else if (store != null) {
                refreshHandoffTaskState()
            }
        }
    }

    private suspend fun prepareUiForClaimedTaskSuspend(claimedTask: GalleryVisionTaskEntity) {
        val candidates = claimedTask.candidateOpaquePhotoIds()
        if (candidates.size >= 2) {
            val resolved = resolveOpaquePhotoIdsSuspend(candidates)
            if (resolved.isNotEmpty()) {
                openMultiPhotoSessionInternal(resolved, boundTask = claimedTask)
                return
            }
        } else if (candidates.size == 1) {
            openPhotoByOpaqueIdSuspend(candidates.first())
        }
    }

    private suspend fun resolveOpaquePhotoIdsSuspend(opaqueIds: List<String>): List<PhotoItem> {
        if (opaqueIds.isEmpty()) return emptyList()
        val loaded = _uiState.value.loadedPhotos
        val quickResolved = opaqueIds.mapNotNull { id -> opaqueTokenMapper.resolveStableRef(id, loaded) }
        if (quickResolved.size == opaqueIds.size) return quickResolved
        val full = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (full) {
            is PhotoLoadResult.Complete -> full.photos
            is PhotoLoadResult.Partial -> full.photos
            is PhotoLoadResult.QueryFailed -> loaded
        }
        return opaqueIds.mapNotNull { id -> opaqueTokenMapper.resolveStableRef(id, allPhotos) }
    }

    /**
     * 0.1 + 0.2 Audit Fixes:
     * - Immediately cancels any in-flight cloud upload and increments [foregroundGeneration].
     * - Immediately pauses any active local indexing or clustering/categorization job on background exit!
     */
    fun onForegroundStopped() {
        foregroundFlag.set(false)
        foregroundGeneration.incrementAndGet()
        if (activeAnalysisJob?.isActive == true) {
            cancelActiveAnalysis()
        }
        if (activeMultiAnalysisJob?.isActive == true) {
            cancelMultiPhotoAnalysis()
        }
        semanticIndexEngine.pauseForBackground()
        pauseOrganizeScan()
    }

    /**
     * 0.2 Audit Fix #1: Resolves an AAP [opaquePhotoId] across the FULL accessible library
     * (never restricted to page 1!) and opens it directly in the viewer without auto-uploading.
     */
    suspend fun openPhotoByOpaqueIdSuspend(opaquePhotoId: String): Boolean {
        val quick = opaqueTokenMapper.resolveStableRef(opaquePhotoId, _uiState.value.loadedPhotos)
        if (quick != null) {
            _uiState.update { it.copy(selectedPhotoRef = quick.stableRef, selectedPhotoItem = quick, analysisError = null) }
            return true
        }
        val full = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (full) {
            is PhotoLoadResult.Complete -> full.photos
            is PhotoLoadResult.Partial -> full.photos
            is PhotoLoadResult.QueryFailed -> return false
        }
        val match = opaqueTokenMapper.resolveStableRef(opaquePhotoId, allPhotos) ?: return false
        _uiState.update { it.copy(selectedPhotoRef = match.stableRef, selectedPhotoItem = match, analysisError = null) }
        return true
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
            if (claimed != null) {
                prepareUiForClaimedTaskSuspend(claimed)
            }
        }
    }

    fun cancelActiveTask() {
        val id = _uiState.value.activeTask?.id ?: _uiState.value.unclaimedTask?.id ?: return
        cancelActiveAnalysis()
        cancelMultiPhotoAnalysis()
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

    private suspend fun refreshPhotosSuspend() {
        _uiState.update { it.copy(isLoadingPhotos = true, loadError = null) }
        val pageRes = photoRepository.loadPhotoPage(
            limit = pageSize,
            offset = 0,
            pickerUris = pickerUris.toList(),
            cursor = null
        )
        when (pageRes) {
            is PhotoLoadResult.QueryFailed -> {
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
                applyLoadedPhotos(
                    access = pageRes.accessLevel,
                    photos = pageRes.photos,
                    totalCount = pageRes.totalCount,
                    hasMore = false,
                    nextCursor = null,
                    isAuthoritativeComplete = true
                )
                refreshOrganizationViews(pageRes.photos)
                refreshVirtualAlbums(pageRes.photos)
            }
            is PhotoLoadResult.Partial -> {
                applyLoadedPhotos(
                    access = pageRes.accessLevel,
                    photos = pageRes.photos,
                    totalCount = pageRes.totalCount,
                    hasMore = pageRes.hasMore,
                    nextCursor = pageRes.nextCursor,
                    isAuthoritativeComplete = false
                )
                scope.launch {
                    val full = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
                    if (full is PhotoLoadResult.Complete) {
                        runCatching { analysisRepository.reconcileWithSnapshot(full) }
                        refreshIndexCoverage(full.photos)
                        refreshOrganizationViews(full.photos)
                        refreshVirtualAlbums(full.photos)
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
            val currentState = _uiState.value
            val mediaOnlyCount = currentState.loadedPhotos.count { !it.fromPhotoPicker }
            val res = photoRepository.loadPhotoPage(
                limit = pageSize,
                offset = mediaOnlyCount,
                pickerUris = pickerUris.toList(),
                cursor = currentState.nextPageCursor
            )
            when (res) {
                is PhotoLoadResult.Partial -> {
                    val merged = PhotoGrouping.deduplicatePhotos(_uiState.value.loadedPhotos, res.photos)
                    _uiState.update { st ->
                        recomputeDerived(
                            st.copy(
                                loadedPhotos = merged,
                                totalAccessibleCount = res.totalCount,
                                hasMorePages = res.hasMore,
                                nextPageCursor = res.nextCursor,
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
                                nextPageCursor = null,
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
        hasMore: Boolean,
        nextCursor: PhotoPageCursor?,
        isAuthoritativeComplete: Boolean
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
            // 0.2 Audit Fix #1: Never drop selectedPhotoItem merely because it came from page > 1!
            val currentSel = state.selectedPhotoItem
            val refreshedSel = when {
                currentSel == null -> null
                photos.any { it.stableRef == currentSel.stableRef } -> photos.first { it.stableRef == currentSel.stableRef }
                isAuthoritativeComplete -> null // Genuinely deleted/revoked in full snapshot
                else -> currentSel // Keep open photo from search/AAP/page > 1 cleanly!
            }
            val keptPending = state.pendingConfirmPhoto?.let { p ->
                when {
                    photos.any { it.stableRef == p.stableRef && it.versionFingerprint == p.versionFingerprint } -> p
                    isAuthoritativeComplete -> null
                    else -> p
                }
            }
            recomputeDerived(
                state.copy(
                    accessLevel = access,
                    loadedPhotos = photos,
                    totalAccessibleCount = totalCount,
                    hasMorePages = hasMore,
                    nextPageCursor = nextCursor,
                    analysesByRef = liveAnalyses,
                    indexedRefs = indexedSet,
                    indexedAccessibleCount = minOf(indexedSet.size, totalCount),
                    isLoadingPhotos = false,
                    loadError = null,
                    selectedPhotoRef = refreshedSel?.stableRef,
                    selectedPhotoItem = refreshedSel,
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

    private suspend fun refreshOrganizationViews(overrideAllPhotos: List<PhotoItem>? = null) {
        val photos = overrideAllPhotos ?: run {
            val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
            when (snap) {
                is PhotoLoadResult.Complete -> snap.photos
                is PhotoLoadResult.Partial -> snap.photos
                is PhotoLoadResult.QueryFailed -> _uiState.value.loadedPhotos
            }
        }
        val embedder = embedderProvider()
        val assignments = runCatching { analysisRepository.listCategoryAssignments() }.getOrDefault(emptyList())
        val effectiveCats = SmartCategoryEngine.resolveEffectiveCategoriesByPhoto(
            accessiblePhotos = photos,
            assignments = assignments,
            activeModelId = embedder.modelId,
            activeModelVersion = embedder.modelVersion
        )
        val (summaries, uncategorized) = SmartCategoryEngine.buildSummaries(photos, effectiveCats)
        val photoMap = photos.associateBy { it.stableRef }
        val clusters = runCatching {
            analysisRepository.listPersistedClusterGroups(photoMap, opaqueTokenMapper::toOpaqueId)
        }.getOrDefault(emptyList())

        _uiState.update { st ->
            val catPhotos = when {
                st.activeCategoryFilter != null -> photos.filter { st.activeCategoryFilter in effectiveCats[it.stableRef].orEmpty() }
                st.showingUncategorized -> photos.filter { effectiveCats[it.stableRef].isNullOrEmpty() }
                else -> emptyList()
            }
            st.copy(
                categoriesByPhotoRef = effectiveCats,
                categorySummaries = summaries,
                uncategorizedCount = uncategorized,
                activeCategoryPhotos = catPhotos,
                clusterGroups = clusters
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
                categoryFilter = null,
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

    suspend fun executeLocalSearchForAap(
        rawQuery: String,
        explicitStartDate: String? = null,
        explicitEndDate: String? = null,
        categoryId: String? = null,
        limit: Int = 8
    ): Result<PhotoSearchResponse> {
        restorePersistedPickerUris()
        val cat = categoryId?.takeIf { it.isNotBlank() }?.let { SmartPhotoCategory.fromId(it) }
        return executeLocalSearchInternal(rawQuery, explicitStartDate, explicitEndDate, cat, limit)
    }

    private suspend fun executeLocalSearchInternal(
        rawQuery: String,
        explicitStartDate: String?,
        explicitEndDate: String?,
        categoryFilter: SmartPhotoCategory?,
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

        val categoryRefs: Set<String>? = if (categoryFilter != null) {
            val assignments = analysisRepository.listCategoryAssignments()
            val eff = SmartCategoryEngine.resolveEffectiveCategoriesByPhoto(
                allPhotos,
                assignments,
                embedder.modelId,
                embedder.modelVersion
            )
            eff.filterValues { categoryFilter in it }.keys
        } else {
            null
        }

        val parsedPreview = NaturalLanguageQueryParser.parse(
            rawQuery = rawQuery,
            explicitStartDate = explicitStartDate,
            explicitEndDate = explicitEndDate
        )
        // 0.2 Audit Fix #8: Do NOT encode pure-date strings or invalid date ranges into SigLIP 2!
        val queryVec = if (!parsedPreview.isPureDateQuery &&
            !parsedPreview.invalidDateRange &&
            parsedPreview.semanticText.isNotBlank() &&
            semEnabled &&
            embedder.isAvailable() &&
            embeddingsMap.isNotEmpty()
        ) {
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
            categoryFilterRefs = categoryRefs,
            limit = limit
        )
        return Result.success(response)
    }

    // =========================================================================
    // Gallery 0.3 — Smart Categories, Image-to-Image Search, Clustering & Cleanup
    // =========================================================================

    fun selectSmartCategory(category: SmartPhotoCategory?) {
        scope.launch {
            _uiState.update { it.copy(activeCategoryFilter = category, showingUncategorized = false) }
            refreshOrganizationViews()
        }
    }

    fun selectUncategorized() {
        scope.launch {
            _uiState.update { it.copy(activeCategoryFilter = null, showingUncategorized = true) }
            refreshOrganizationViews()
        }
    }

    fun setUserCategoryOverride(photo: PhotoItem, category: SmartPhotoCategory, include: Boolean) {
        scope.launch {
            analysisRepository.setUserCategoryOverride(photo, category.id, include)
            refreshOrganizationViews()
        }
    }

    /**
     * User-initiated image-to-image search from a reference photo.
     * Reuses existing embedding or encodes ONLY this single photo locally on demand (zero cloud upload!).
     */
    fun findSimilarToPhoto(
        referencePhoto: PhotoItem,
        categoryFilter: SmartPhotoCategory? = null,
        timeFilterQuery: String = ""
    ) {
        activeSimilarJob?.cancel()
        _uiState.update {
            it.copy(
                isSearchingSimilar = true,
                similarSearchError = null,
                similarFilterCategory = categoryFilter,
                similarFilterTimeQuery = timeFilterQuery
            )
        }
        activeSimilarJob = scope.launch {
            val res = executeImageToImageSearchInternal(
                referencePhoto = referencePhoto,
                allowEncodeReferenceOnDemand = true,
                categoryFilter = categoryFilter,
                timeFilterQuery = timeFilterQuery,
                limit = 40
            )
            res.fold(
                onSuccess = { resp ->
                    _uiState.update {
                        it.copy(
                            isSearchingSimilar = false,
                            similarSearchResponse = resp,
                            similarSearchError = null
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isSearchingSimilar = false,
                            similarSearchError = err.message ?: "Similar photo search failed."
                        )
                    }
                }
            )
        }
    }

    fun closeSimilarSearch() {
        activeSimilarJob?.cancel()
        _uiState.update {
            it.copy(
                similarSearchResponse = null,
                isSearchingSimilar = false,
                similarSearchError = null,
                similarFilterCategory = null,
                similarFilterTimeQuery = ""
            )
        }
    }

    private suspend fun executeImageToImageSearchInternal(
        referencePhoto: PhotoItem,
        allowEncodeReferenceOnDemand: Boolean,
        categoryFilter: SmartPhotoCategory?,
        timeFilterQuery: String,
        explicitStartDate: String? = null,
        explicitEndDate: String? = null,
        limit: Int = 20
    ): Result<SimilarPhotoSearchResponse> {
        val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snap) {
            is PhotoLoadResult.Complete -> snap.photos
            is PhotoLoadResult.Partial -> snap.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snap.reason))
        }
        val embedder = embedderProvider()
        val semEnabled = semanticModelManager.isLocalSemanticIndexEnabled()
        val embeddingsMap = if (semEnabled) {
            analysisRepository.listValidEmbeddings(embedder.modelId, embedder.modelVersion).associateBy { it.stableRef }
        } else {
            emptyMap()
        }

        val existingRefEmb = embeddingsMap[referencePhoto.stableRef]
            ?.takeIf { it.versionFingerprint == referencePhoto.versionFingerprint && it.vector.isNotEmpty() }

        var encodedOnDemand = false
        val refVector: FloatArray = if (existingRefEmb != null) {
            existingRefEmb.vector
        } else {
            if (!allowEncodeReferenceOnDemand) {
                return Result.failure(IllegalStateException("Reference photo is not yet locally indexed."))
            }
            if (!semEnabled || !embedder.isAvailable()) {
                return Result.failure(IllegalStateException("Local semantic model must be installed and enabled."))
            }
            // 0.3 Audit Fix #4: Capture epochs, model version, and verify live photo access before on-demand encoding!
            val capturedIndexEpoch = analysisRepository.currentIndexEpoch()
            val capturedClusterEpoch = analysisRepository.currentClusterEpoch()
            val capturedModelId = embedder.modelId
            val capturedModelVersion = embedder.modelVersion
            val preCheck = photoRepository.checkPhotoVersion(
                referencePhoto.stableRef,
                referencePhoto.versionFingerprint,
                pickerUris.toList()
            )
            if (preCheck != PhotoAccessCheckResult.ACCESSIBLE_MATCH) {
                return Result.failure(IllegalStateException("Reference photo is no longer accessible or was modified."))
            }
            val bmp = photoRepository.loadSemanticInputBitmap(referencePhoto, OnnxSigLip2Embedder.INPUT_SIZE)
                .getOrElse { return Result.failure(it) }
            val vec = try {
                val feat = PerceptualHashAndQuality.analyzeBitmap(bmp, referencePhoto)
                val v = embedder.encodeImageBitmap(bmp).getOrElse { return Result.failure(it) }
                val postCheck = photoRepository.checkPhotoVersion(
                    referencePhoto.stableRef,
                    referencePhoto.versionFingerprint,
                    pickerUris.toList()
                )
                val stillValidToCommit = {
                    foregroundFlag.get() &&
                        semanticModelManager.isLocalSemanticIndexEnabled() &&
                        embedder.modelId == capturedModelId &&
                        embedder.modelVersion == capturedModelVersion &&
                        postCheck == PhotoAccessCheckResult.ACCESSIBLE_MATCH
                }
                if (stillValidToCommit()) {
                    analysisRepository.upsertEmbedding(
                        photo = referencePhoto,
                        modelId = capturedModelId,
                        modelVersion = capturedModelVersion,
                        vector = v,
                        expectedIndexEpoch = capturedIndexEpoch,
                        canCommit = stillValidToCommit
                    )
                    analysisRepository.upsertVisualFeature(
                        record = feat,
                        expectedEpoch = capturedClusterEpoch,
                        canCommit = stillValidToCommit
                    )
                }
                v
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
                runCatching { embedder.releaseVisionSession() }
            }
            encodedOnDemand = true
            vec
        }

        val parsedTime: ParsedTimeRange? = if (timeFilterQuery.isNotBlank() || !explicitStartDate.isNullOrBlank() || !explicitEndDate.isNullOrBlank()) {
            val p = NaturalLanguageQueryParser.parse(
                rawQuery = timeFilterQuery,
                explicitStartDate = explicitStartDate,
                explicitEndDate = explicitEndDate
            )
            if (p.invalidDateRange) return Result.failure(IllegalArgumentException("Invalid date range."))
            p.timeRange
        } else {
            null
        }

        val visualMap = analysisRepository.listVisualFeatures()
        val assignments = analysisRepository.listCategoryAssignments()
        val effectiveCats = SmartCategoryEngine.resolveEffectiveCategoriesByPhoto(
            allPhotos,
            assignments,
            embedder.modelId,
            embedder.modelVersion
        )

        val resp = imageSimilarityEngine.searchByVector(
            referencePhoto = referencePhoto,
            referenceVector = refVector,
            referenceWasEncodedOnDemand = encodedOnDemand,
            accessiblePhotos = allPhotos,
            embeddingsByRef = embeddingsMap,
            visualFeaturesByRef = visualMap,
            categoriesByRef = effectiveCats,
            timeRange = parsedTime,
            categoryFilter = categoryFilter,
            limit = limit
        )
        return Result.success(resp)
    }

    /**
     * User-initiated foreground incremental smart categorization + visual quality/hash extraction +
     * scalable clustering & 3-tier duplicate detection.
     * Supports Pause, Resume, Cancel, Rebuild, and Background auto-pause!
     */
    fun startOrganizeScan(
        runCategorization: Boolean = true,
        runClustering: Boolean = true,
        forceRebuild: Boolean = false
    ) {
        if (!semanticModelManager.isLocalSemanticIndexEnabled()) {
            _uiState.update {
                it.copy(
                    organizeProgress = OrganizeJobProgress(
                        jobState = OrganizeJobState.ERROR,
                        lastError = "Local semantic indexing permission is disabled."
                    )
                )
            }
            return
        }
        cancelOrganizeScan()
        organizePaused.set(false)
        _uiState.update {
            it.copy(organizeProgress = OrganizeJobProgress(jobState = OrganizeJobState.RUNNING, stage = "preparing"))
        }

        activeOrganizeJob = scope.launch {
            val embedder = embedderProvider()
            val activeModelId = embedder.modelId
            val activeModelVersion = embedder.modelVersion
            try {
                val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
                val photos = when (snap) {
                    is PhotoLoadResult.Complete -> snap.photos
                    is PhotoLoadResult.Partial -> snap.photos
                    is PhotoLoadResult.QueryFailed -> {
                        _uiState.update {
                            it.copy(
                                organizeProgress = OrganizeJobProgress(
                                    jobState = OrganizeJobState.ERROR,
                                    lastError = snap.reason
                                )
                            )
                        }
                        return@launch
                    }
                }
                if (forceRebuild) {
                    if (runCategorization) analysisRepository.clearAllAutoCategories()
                    if (runClustering) analysisRepository.clearAllClusters()
                }
                val capturedIndexEpoch = analysisRepository.currentIndexEpoch()
                val capturedClusterEpoch = analysisRepository.currentClusterEpoch()

                suspend fun checkPauseOrAbort(): Boolean {
                    if (!isActive || !semanticModelManager.isLocalSemanticIndexEnabled()) return true
                    if (!foregroundFlag.get()) organizePaused.set(true)
                    while (organizePaused.get() && isActive) {
                        _uiState.update { st -> st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.PAUSED)) }
                        delay(150L)
                    }
                    if (!isActive || !semanticModelManager.isLocalSemanticIndexEnabled()) return true
                    _uiState.update { st ->
                        if (st.organizeProgress.jobState == OrganizeJobState.PAUSED) {
                            st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.RUNNING))
                        } else {
                            st
                        }
                    }
                    return false
                }

                val embeddingsMap = analysisRepository
                    .listValidEmbeddings(activeModelId, activeModelVersion)
                    .associateBy { it.stableRef }
                val analysesMap = analysisRepository.listValidAnalyses().associateBy { it.stableRef }

                // Stage 1: Incremental zero-shot multi-label categorization using cached SigLIP 2 embeddings
                if (runCategorization && embeddingsMap.isNotEmpty() && embedder.isAvailable()) {
                    _uiState.update {
                        it.copy(
                            organizeProgress = OrganizeJobProgress(
                                jobState = OrganizeJobState.RUNNING,
                                stage = "categorizing",
                                processed = 0,
                                total = photos.size
                            )
                        )
                    }
                    val prototypes = smartCategoryEngine.getOrBuildPrototypes(embedder).getOrThrow()
                    val existingCats = analysisRepository.listCategoryAssignments().groupBy { it.stableRef }
                    var done = 0
                    for (photo in photos) {
                        if (checkPauseOrAbort() || analysisRepository.currentIndexEpoch() != capturedIndexEpoch) {
                            _uiState.update { st -> st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.CANCELLED)) }
                            return@launch
                        }
                        val emb = embeddingsMap[photo.stableRef]?.takeIf { it.versionFingerprint == photo.versionFingerprint }
                        if (emb != null) {
                            val alreadyUpToDate = !forceRebuild && existingCats[photo.stableRef].orEmpty().any {
                                it.source == com.paos.gallery.model.CategoryAssignmentSource.AUTO &&
                                    it.versionFingerprint == photo.versionFingerprint &&
                                    it.modelId == activeModelId &&
                                    it.modelVersion == activeModelVersion
                            }
                            if (!alreadyUpToDate) {
                                val labels = smartCategoryEngine.classifyPhoto(
                                    photo = photo,
                                    embedding = emb,
                                    prototypes = prototypes,
                                    analysis = analysesMap[photo.stableRef]
                                )
                                analysisRepository.replaceAutoCategoriesForPhoto(
                                    photo = photo,
                                    modelId = activeModelId,
                                    modelVersion = activeModelVersion,
                                    autoCategories = labels.map { (c, s) -> c.id to s },
                                    expectedIndexEpoch = capturedIndexEpoch,
                                    canCommit = {
                                        isActive && foregroundFlag.get() &&
                                            semanticModelManager.isLocalSemanticIndexEnabled() &&
                                            embedder.modelVersion == activeModelVersion
                                    }
                                )
                            }
                        }
                        done++
                        if (done % 10 == 0 || done == photos.size) {
                            _uiState.update { st ->
                                st.copy(organizeProgress = st.organizeProgress.copy(processed = done, total = photos.size))
                            }
                            yield()
                        }
                    }
                    runCatching { embedder.releaseTextSession() }
                }

                // Stage 2: Extract missing local perceptual hashes & technical quality metrics (lightweight CPU)
                if (runClustering) {
                    val visualMap = analysisRepository.listVisualFeatures().toMutableMap()
                    val missingVisual = photos.filter { p ->
                        val f = visualMap[p.stableRef]
                        f == null || f.versionFingerprint != p.versionFingerprint
                    }
                    if (missingVisual.isNotEmpty()) {
                        _uiState.update {
                            it.copy(
                                organizeProgress = OrganizeJobProgress(
                                    jobState = OrganizeJobState.RUNNING,
                                    stage = "analyzing_quality",
                                    processed = 0,
                                    total = missingVisual.size
                                )
                            )
                        }
                        var vDone = 0
                        for (photo in missingVisual) {
                            if (checkPauseOrAbort() || analysisRepository.currentClusterEpoch() != capturedClusterEpoch) {
                                _uiState.update { st -> st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.CANCELLED)) }
                                return@launch
                            }
                            val bmpRes = photoRepository.loadSemanticInputBitmap(photo, targetSize = 160)
                            bmpRes.onSuccess { bmp ->
                                try {
                                    val rec = PerceptualHashAndQuality.analyzeBitmap(bmp, photo)
                                    val saved = analysisRepository.upsertVisualFeature(
                                        record = rec,
                                        expectedEpoch = capturedClusterEpoch,
                                        canCommit = {
                                            isActive && foregroundFlag.get() &&
                                                semanticModelManager.isLocalSemanticIndexEnabled() &&
                                                embedder.modelVersion == activeModelVersion
                                        }
                                    )
                                    if (saved) visualMap[photo.stableRef] = rec
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                            }
                            vDone++
                            if (vDone % 10 == 0 || vDone == missingVisual.size) {
                                _uiState.update { st ->
                                    st.copy(organizeProgress = st.organizeProgress.copy(processed = vDone, total = missingVisual.size))
                                }
                                yield()
                            }
                        }
                    }

                    // Stage 3: Scalable multi-index clustering & 3-tier duplicate detection (lazy SHA-256 on same-size only!)
                    _uiState.update {
                        it.copy(
                            organizeProgress = OrganizeJobProgress(
                                jobState = OrganizeJobState.RUNNING,
                                stage = "clustering",
                                processed = 0,
                                total = photos.size
                            )
                        )
                    }
                    val groups = clusteringEngine.buildClusters(
                        accessiblePhotos = photos,
                        embeddingsByRef = embeddingsMap,
                        visualFeaturesByRef = visualMap,
                        modelId = activeModelId,
                        modelVersion = activeModelVersion,
                        contentSha256Provider = { photo ->
                            val sha = photoRepository.computeContentSha256(photo).getOrNull()
                            if (sha != null) {
                                visualMap[photo.stableRef]?.let { prev ->
                                    val updated = prev.copy(contentSha256 = sha)
                                    analysisRepository.upsertVisualFeature(
                                        record = updated,
                                        expectedEpoch = capturedClusterEpoch,
                                        canCommit = {
                                            isActive && foregroundFlag.get() &&
                                                semanticModelManager.isLocalSemanticIndexEnabled() &&
                                                embedder.modelVersion == activeModelVersion
                                        }
                                    )
                                    visualMap[photo.stableRef] = updated
                                }
                            }
                            sha
                        },
                        shouldAbort = {
                            !isActive || !foregroundFlag.get() ||
                                analysisRepository.currentClusterEpoch() != capturedClusterEpoch
                        }
                    )
                    if (!isActive || !foregroundFlag.get() || analysisRepository.currentClusterEpoch() != capturedClusterEpoch) {
                        _uiState.update { st -> st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.CANCELLED)) }
                        return@launch
                    }
                    val versionByRef = photos.associate { it.stableRef to it.versionFingerprint }
                    analysisRepository.replaceClusters(
                        groups = groups,
                        versionByRef = versionByRef,
                        expectedClusterEpoch = capturedClusterEpoch,
                        canCommit = {
                            isActive && foregroundFlag.get() &&
                                semanticModelManager.isLocalSemanticIndexEnabled() &&
                                embedder.modelVersion == activeModelVersion
                        }
                    )
                }

                refreshOrganizationViews(photos)
                _uiState.update {
                    it.copy(
                        organizeProgress = OrganizeJobProgress(
                            jobState = OrganizeJobState.COMPLETED,
                            stage = "done",
                            processed = photos.size,
                            total = photos.size
                        )
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update { st -> st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.CANCELLED)) }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        organizeProgress = OrganizeJobProgress(
                            jobState = OrganizeJobState.ERROR,
                            lastError = t.message ?: t::class.java.simpleName
                        )
                    )
                }
            }
        }
    }

    fun pauseOrganizeScan() {
        if (activeOrganizeJob?.isActive == true) {
            organizePaused.set(true)
            _uiState.update { st -> st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.PAUSED)) }
        }
    }

    fun resumeOrganizeScan() {
        if (activeOrganizeJob?.isActive == true) {
            organizePaused.set(false)
            _uiState.update { st -> st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.RUNNING)) }
        }
    }

    fun cancelOrganizeScan() {
        organizePaused.set(false)
        activeOrganizeJob?.cancel()
        activeOrganizeJob = null
        if (_uiState.value.organizeProgress.jobState in setOf(OrganizeJobState.RUNNING, OrganizeJobState.PAUSED)) {
            _uiState.update { st -> st.copy(organizeProgress = st.organizeProgress.copy(jobState = OrganizeJobState.CANCELLED)) }
        }
    }

    fun clearAllClusters(onCleared: (Int) -> Unit = {}) {
        cancelOrganizeScan()
        scope.launch {
            val removed = analysisRepository.clearAllClusters()
            refreshOrganizationViews()
            withContext(Dispatchers.Main.immediate) { runCatching { onCleared(removed) } }
        }
    }

    fun selectBestPhotoForGroup(groupId: String, stableRef: String) {
        scope.launch {
            analysisRepository.setUserBestPhotoForGroup(groupId, stableRef)
            refreshOrganizationViews()
        }
    }

    // =========================================================================
    // AAP 0.3 Read-Only Helpers (ZERO auto-indexing, ZERO auto-upload, ZERO auto-delete!)
    // =========================================================================

    data class AapCategoriesReport(
        val totalAccessiblePhotos: Int,
        val categorizedPhotos: Int,
        val uncategorizedPhotos: Int,
        val summaries: List<SmartCategorySummary>
    )

    suspend fun getCategoriesSummaryForAap(): Result<AapCategoriesReport> {
        restorePersistedPickerUris()
        val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snap) {
            is PhotoLoadResult.Complete -> snap.photos
            is PhotoLoadResult.Partial -> snap.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snap.reason))
        }
        val embedder = embedderProvider()
        val assignments = analysisRepository.listCategoryAssignments()
        val effective = SmartCategoryEngine.resolveEffectiveCategoriesByPhoto(
            allPhotos,
            assignments,
            embedder.modelId,
            embedder.modelVersion
        )
        val (summaries, uncat) = SmartCategoryEngine.buildSummaries(allPhotos, effective)
        val catCount = (allPhotos.size - uncat).coerceAtLeast(0)
        return Result.success(AapCategoriesReport(allPhotos.size, catCount, uncat, summaries))
    }

    suspend fun findSimilarForAap(
        opaquePhotoId: String,
        categoryId: String? = null,
        startDate: String? = null,
        endDate: String? = null,
        limit: Int = 8
    ): Result<SimilarPhotoSearchResponse> {
        restorePersistedPickerUris()
        val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snap) {
            is PhotoLoadResult.Complete -> snap.photos
            is PhotoLoadResult.Partial -> snap.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snap.reason))
        }
        val refPhoto = opaqueTokenMapper.resolveStableRef(opaquePhotoId, allPhotos)
            ?: return Result.failure(IllegalArgumentException("Unknown or inaccessible opaquePhotoId."))
        val cat = categoryId?.takeIf { it.isNotBlank() }?.let {
            SmartPhotoCategory.fromId(it) ?: return Result.failure(IllegalArgumentException("Unknown categoryId: $it"))
        }
        // Strictly read-only: NEVER trigger on-demand indexing or upload from AAP!
        return executeImageToImageSearchInternal(
            referencePhoto = refPhoto,
            allowEncodeReferenceOnDemand = false,
            categoryFilter = cat,
            timeFilterQuery = "",
            explicitStartDate = startDate,
            explicitEndDate = endDate,
            limit = limit.coerceIn(1, 20)
        )
    }

    data class AapDuplicateGroupsReport(
        val totalAccessiblePhotos: Int,
        val groups: List<PhotoClusterGroup>,
        val totalReclaimableBytes: Long
    )

    suspend fun getDuplicateGroupsForAap(includeSimilarOnly: Boolean = false): Result<AapDuplicateGroupsReport> {
        restorePersistedPickerUris()
        val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snap) {
            is PhotoLoadResult.Complete -> snap.photos
            is PhotoLoadResult.Partial -> snap.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snap.reason))
        }
        val photoMap = allPhotos.associateBy { it.stableRef }
        val allGroups = analysisRepository.listPersistedClusterGroups(photoMap, opaqueTokenMapper::toOpaqueId)
        val filtered = if (includeSimilarOnly) allGroups else allGroups.filter { it.isDuplicateTier }
        val reclaimable = filtered.filter { it.isDuplicateTier }.sumOf { it.reclaimableBytes.coerceAtLeast(0L) }
        return Result.success(AapDuplicateGroupsReport(allPhotos.size, filtered, reclaimable))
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
            // 0.3 Audit Fix #5: Bump epochs immediately so in-flight organize/on-demand writes cannot commit!
            analysisRepository.bumpIndexAndClusterEpochs()
            semanticIndexEngine.cancel()
            cancelOrganizeScan()
        }
        _uiState.update { it.copy(localSemanticIndexEnabled = enabled) }
    }

    private suspend fun onSemanticModelBundleChanged() {
        // 0.2 Audit Fix #5: Release old ONNX sessions, clear cached category prototypes & invalidate old model indexes!
        semanticIndexEngine.cancel()
        cancelOrganizeScan()
        runCatching { embedderProvider().close() }
        smartCategoryEngine.clearPrototypeCache()
        val emb = embedderProvider()
        analysisRepository.invalidateEmbeddingsForModelChange(emb.modelId, emb.modelVersion)
        refreshIndexCoverage()
        refreshOrganizationViews()
    }

    fun downloadSemanticModel() {
        activeDownloadCancel?.cancel()
        val sig = CancelSignal()
        activeDownloadCancel = sig
        scope.launch {
            val res = semanticModelManager.downloadOfficialModel(sig)
            if (res.isSuccess) {
                onSemanticModelBundleChanged()
            }
        }
    }

    fun cancelSemanticModelDownload() {
        activeDownloadCancel?.cancel()
        activeDownloadCancel = null
    }

    fun importSemanticModelFromDirectory(
        dir: File,
        verifyOfficialSha256: Boolean = true,
        onDone: (Result<SemanticModelInfo>) -> Unit = {}
    ) {
        scope.launch {
            val res = semanticModelManager.importFromDirectory(dir, verifyOfficialSha256 = verifyOfficialSha256)
            if (res.isSuccess) {
                onSemanticModelBundleChanged()
            }
            withContext(Dispatchers.Main.immediate) { onDone(res) }
        }
    }

    fun deleteSemanticModel() {
        semanticIndexEngine.cancel()
        cancelOrganizeScan()
        scope.launch {
            runCatching { embedderProvider().close() }
            smartCategoryEngine.clearPrototypeCache()
            semanticModelManager.deleteModelFiles()
            analysisRepository.clearAllEmbeddings()
            refreshIndexCoverage()
            refreshOrganizationViews()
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
        cancelOrganizeScan()
        scope.launch {
            val removed = analysisRepository.clearAllEmbeddings()
            refreshIndexCoverage()
            refreshOrganizationViews()
            withContext(Dispatchers.Main.immediate) { runCatching { onCleared(removed) } }
        }
    }

    // =========================================================================
    // Photo Viewer & Foreground-Bound Single-Photo Cloud Analysis
    // =========================================================================

    fun openPhoto(photo: PhotoItem) {
        _uiState.update {
            it.copy(
                selectedPhotoRef = photo.stableRef,
                selectedPhotoItem = photo,
                analysisError = null
            )
        }
    }

    fun closePhotoViewer() {
        _uiState.update {
            it.copy(
                selectedPhotoRef = null,
                selectedPhotoItem = null,
                pendingConfirmPhoto = null,
                analysisError = null
            )
        }
    }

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

    fun confirmUploadAndAnalyze(goal: GalleryVisionGoal, userQuestion: String? = null) {
        val photo = _uiState.value.pendingConfirmPhoto ?: return
        if (!foregroundFlag.get()) {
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
        val capturedAnalysisEpoch = analysisRepository.currentAnalysisEpoch()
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
            foregroundFlag.get() &&
                foregroundGeneration.get() == capturedFgGen &&
                activeRequestId.get() == requestId &&
                analysisRepository.currentAnalysisEpoch() == capturedAnalysisEpoch &&
                !signal.isCancelled

        activeAnalysisJob = scope.launch {
            val boundTaskId = handoffTask?.id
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

                // 0.2 Audit Fix #7: Atomic pre-commit verification INSIDE SQLite transaction!
                val (savedRecord, _) = analysisRepository.saveAnalysisAndCommitTask(
                    photo = photo,
                    goal = effectiveGoal,
                    parsed = parsed,
                    modelName = rawResponse.modelReturned ?: cfg.modelName,
                    taskId = boundTaskId,
                    attemptToken = if (boundTaskId != null) requestId else null,
                    canCommitTask = { liveTask ->
                        stillAuthorizedInForeground() && (tasks?.isVisionGranted(liveTask) == true)
                    },
                    expectedAnalysisEpoch = capturedAnalysisEpoch,
                    canCommitAnalysis = { stillAuthorizedInForeground() },
                    userConfirmedCrossAppWrites = handoffTask?.allowCrossAppWrites == true
                )

                val updatedTask = boundTaskId?.let { tasks?.getTask(it) } ?: _uiState.value.activeTask
                _uiState.update { state ->
                    val nextMap = if (savedRecord != null) {
                        state.analysesByRef + (savedRecord.stableRef to savedRecord)
                    } else {
                        state.analysesByRef
                    }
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

    // =========================================================================
    // Gallery 0.4 — Multi-Photo Comprehensive Understanding Session
    // =========================================================================

    fun startMultiPhotoSessionFromSelection() {
        val state = _uiState.value
        val selectedRefs = state.multiSelectedRefs
        if (selectedRefs.isEmpty()) return
        val selectedPhotos = state.loadedPhotos
            .filter { it.stableRef in selectedRefs }
            .take(MultiPhotoVisionEngine.MAX_PHOTOS)
        if (selectedPhotos.isEmpty()) return
        val activeTask = state.activeTask?.takeIf {
            it.phase in setOf(GalleryTaskPhase.WAITING_SELECTION, GalleryTaskPhase.COMPLETED)
        }
        _uiState.update { it.copy(selectionMode = false, multiSelectedRefs = emptySet()) }
        scope.launch {
            openMultiPhotoSessionInternal(selectedPhotos, boundTask = activeTask)
        }
    }

    fun openMultiPhotoSessionWithPhotos(photos: List<PhotoItem>, boundTask: GalleryVisionTaskEntity? = null) {
        if (photos.isEmpty()) return
        scope.launch {
            openMultiPhotoSessionInternal(photos.take(MultiPhotoVisionEngine.MAX_PHOTOS), boundTask = boundTask)
        }
    }

    private suspend fun openMultiPhotoSessionInternal(
        orderedPhotos: List<PhotoItem>,
        boundTask: GalleryVisionTaskEntity?
    ) {
        val bounded = orderedPhotos.take(MultiPhotoVisionEngine.MAX_PHOTOS)
        val sessionId = boundTask?.id ?: "multi-${UUID.randomUUID()}"
        val persisted = runCatching { analysisRepository.listMultiPhotoItems(sessionId) }.getOrDefault(emptyMap())
        val items = bounded.mapIndexed { idx, photo ->
            val prev = persisted[photo.stableRef]
            val validPrev = prev?.takeIf { it.versionFingerprint == photo.versionFingerprint }
            MultiPhotoItemState(
                pageOrder = idx + 1,
                photo = photo,
                opaquePhotoId = opaqueTokenMapper.toOpaqueId(photo.stableRef),
                status = validPrev?.status ?: MultiPhotoItemStatus.PENDING,
                perPhotoSourceId = validPrev?.perPhotoSourceId,
                perPhotoVersion = validPrev?.perPhotoVersion ?: 0,
                errorMessage = validPrev?.errorMessage
            )
        }
        val goal = boundTask?.let { runCatching { GalleryVisionGoal.valueOf(it.visionGoal) }.getOrNull() }
            ?: GalleryVisionGoal.EXTRACT
        val question = boundTask?.intent.orEmpty()
        val dupWarning = runCatching {
            multiPhotoVisionEngine.detectExactDuplicates(bounded) { p ->
                photoRepository.computeContentSha256(p).getOrNull()
            }
        }.getOrNull()?.takeIf { it.hasDuplicates }

        _uiState.update {
            it.copy(
                modelConfig = modelConfigStore.load(),
                multiPhotoSession = MultiPhotoSessionState(
                    sessionId = sessionId,
                    boundTaskId = boundTask?.id,
                    allowCrossAppWritesRequested = boundTask?.allowCrossAppWrites == true,
                    items = items,
                    goal = goal,
                    userQuestion = question,
                    duplicateWarning = dupWarning
                )
            )
        }
    }

    fun closeMultiPhotoSession() {
        cancelMultiPhotoAnalysis()
        _uiState.update { it.copy(multiPhotoSession = null) }
    }

    fun moveMultiPhotoItem(fromIndex: Int, toIndex: Int) {
        _uiState.update { state ->
            val session = state.multiPhotoSession ?: return@update state
            if (session.isRunning) return@update state
            if (fromIndex !in session.items.indices || toIndex !in session.items.indices || fromIndex == toIndex) {
                return@update state
            }
            val mutable = session.items.toMutableList()
            val moved = mutable.removeAt(fromIndex)
            mutable.add(toIndex, moved)
            val renumbered = mutable.mapIndexed { i, item -> item.copy(pageOrder = i + 1) }
            state.copy(multiPhotoSession = session.copy(items = renumbered, result = null, handoffCommitted = false))
        }
    }

    fun removeMultiPhotoItem(stableRef: String) {
        val currentSessionId = _uiState.value.multiPhotoSession?.sessionId
        _uiState.update { state ->
            val session = state.multiPhotoSession ?: return@update state
            if (session.isRunning) return@update state
            val kept = session.items.filterNot { it.photo.stableRef == stableRef }
                .mapIndexed { i, item -> item.copy(pageOrder = i + 1) }
            if (kept.isEmpty()) {
                state.copy(multiPhotoSession = null)
            } else {
                state.copy(multiPhotoSession = session.copy(items = kept, result = null, handoffCommitted = false))
            }
        }
        // Gallery 0.5 Section 2: Invalidate removed photo's cached extraction & any stale merged result!
        if (!currentSessionId.isNullOrBlank()) {
            scope.launch {
                runCatching { analysisRepository.deleteAnalysisAndInvalidateTasks(stableRef) }
            }
        }
    }

    fun updateMultiPhotoGoal(goal: GalleryVisionGoal) {
        _uiState.update { state ->
            val session = state.multiPhotoSession ?: return@update state
            state.copy(multiPhotoSession = session.copy(goal = goal))
        }
    }

    fun updateMultiPhotoQuestion(question: String) {
        _uiState.update { state ->
            val session = state.multiPhotoSession ?: return@update state
            state.copy(multiPhotoSession = session.copy(userQuestion = question.take(400)))
        }
    }

    fun requestMultiPhotoUploadConfirmation(
        mode: MultiPhotoConfirmMode = MultiPhotoConfirmMode.FULL_RUN,
        reanalyzeSingleRef: String? = null
    ) {
        val session = _uiState.value.multiPhotoSession ?: return
        if (session.isRunning || session.items.isEmpty()) return
        val itemsToUpload = when (mode) {
            MultiPhotoConfirmMode.REANALYZE_SINGLE ->
                session.items.filter { it.photo.stableRef == reanalyzeSingleRef }
            MultiPhotoConfirmMode.RETRY_FAILED_ONLY ->
                session.items.filter { it.status != MultiPhotoItemStatus.COMPLETED }
            MultiPhotoConfirmMode.FULL_RUN ->
                session.items.filter { it.status != MultiPhotoItemStatus.COMPLETED }.ifEmpty { session.items }
        }
        val estimatedBytes = itemsToUpload.sumOf { item ->
            minOf(item.photo.sizeBytes.coerceAtLeast(120_000L), 480_000L)
        }
        _uiState.update {
            it.copy(
                modelConfig = modelConfigStore.load(),
                multiPhotoSession = session.copy(
                    pendingUploadConfirmation = true,
                    pendingConfirmMode = mode,
                    pendingReanalyzeRef = reanalyzeSingleRef,
                    pendingUploadCount = itemsToUpload.size,
                    estimatedUploadBytes = estimatedBytes,
                    errorMessage = null
                )
            )
        }
    }

    fun dismissMultiPhotoUploadConfirmation() {
        _uiState.update { state ->
            val session = state.multiPhotoSession ?: return@update state
            state.copy(
                multiPhotoSession = session.copy(
                    pendingUploadConfirmation = false,
                    pendingReanalyzeRef = null
                )
            )
        }
    }

    fun confirmAndRunMultiPhotoAnalysis(
        retryFailedOnly: Boolean = false,
        reanalyzeSingleRef: String? = null,
        forceStrategy: MultiPhotoExecutionStrategy? = null
    ) {
        val session = _uiState.value.multiPhotoSession ?: return
        if (!foregroundFlag.get()) {
            _uiState.update { st ->
                st.copy(multiPhotoSession = session.copy(pendingUploadConfirmation = false, errorMessage = "App must be in foreground to upload."))
            }
            return
        }
        val cfg = modelConfigStore.load()
        val apiKey = modelConfigStore.readApiKeyForCurrentConfig()
        if (!cfg.isConfigured || apiKey.isNullOrBlank()) {
            _uiState.update { st ->
                st.copy(multiPhotoSession = session.copy(pendingUploadConfirmation = false, errorMessage = "Cloud multimodal model is not configured."))
            }
            return
        }

        cancelMultiPhotoAnalysis()
        val requestId = UUID.randomUUID().toString()
        val capturedFgGen = foregroundGeneration.get()
        val capturedAnalysisEpoch = analysisRepository.currentAnalysisEpoch()
        activeMultiRequestId.set(requestId)
        val signal = CancelSignal()
        activeMultiCancelSignal = signal

        val boundTaskId = session.boundTaskId
        val orderedPhotos = session.items.map { it.photo }
        val forceRefs = if (!reanalyzeSingleRef.isNullOrBlank()) {
            setOf(reanalyzeSingleRef)
        } else if (!retryFailedOnly && session.result == null && session.items.all { it.status != MultiPhotoItemStatus.COMPLETED }) {
            emptySet()
        } else {
            emptySet()
        }

        _uiState.update { st ->
            st.copy(
                multiPhotoSession = session.copy(
                    pendingUploadConfirmation = false,
                    isRunning = true,
                    stageLabel = "preparing",
                    errorMessage = null
                )
            )
        }

        fun stillAuthorizedInForeground(): Boolean =
            foregroundFlag.get() &&
                foregroundGeneration.get() == capturedFgGen &&
                activeMultiRequestId.get() == requestId &&
                analysisRepository.currentAnalysisEpoch() == capturedAnalysisEpoch &&
                !signal.isCancelled

        activeMultiAnalysisJob = scope.launch {
            if (boundTaskId != null && tasks != null) {
                val started = tasks.beginVision(boundTaskId, requestId)
                if (!started) {
                    _uiState.update { st ->
                        st.copy(
                            activeTask = null,
                            multiPhotoSession = st.multiPhotoSession?.copy(
                                isRunning = false,
                                errorMessage = "Assistant vision task expired or permission was revoked; upload cancelled."
                            )
                        )
                    }
                    refreshHandoffTaskState()
                    return@launch
                }
            }

            try {
                // Verify live access & versions for ALL selected photos before uploading
                for (photo in orderedPhotos) {
                    val check = photoRepository.checkPhotoVersion(photo.stableRef, photo.versionFingerprint, pickerUris.toList())
                    if (check != PhotoAccessCheckResult.ACCESSIBLE_MATCH || !stillAuthorizedInForeground()) {
                        if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                        _uiState.update { st ->
                            st.copy(
                                multiPhotoSession = st.multiPhotoSession?.copy(
                                    isRunning = false,
                                    errorMessage = "One or more selected photos are no longer accessible or were modified."
                                )
                            )
                        }
                        if (check == PhotoAccessCheckResult.DELETED_OR_REVOKED) refreshPhotos()
                        return@launch
                    }
                }

                val persistedItems = analysisRepository.listMultiPhotoItems(session.sessionId)
                val credentials = GalleryModelCredentials(
                    baseUrl = cfg.baseUrl,
                    modelName = cfg.modelName,
                    apiKey = apiKey,
                    timeoutSeconds = cfg.timeoutSeconds
                )

                val execResult = multiPhotoVisionEngine.execute(
                    sessionId = session.sessionId,
                    orderedPhotos = orderedPhotos,
                    opaqueIdMapper = opaqueTokenMapper::toOpaqueId,
                    goal = session.goal,
                    userQuestion = session.userQuestion.takeIf { it.isNotBlank() },
                    credentials = credentials,
                    existingItems = persistedItems,
                    forceReanalyzeRefs = forceRefs,
                    forceStrategy = forceStrategy,
                    encodePhoto = { photo, edge, quality ->
                        photoRepository.encodePhotoForUpload(photo, edge, quality)
                    },
                    stillAuthorized = {
                        // Gallery 0.5 Section 2: Live foreground, epoch, cancel AND live DB/GrantCheckProvider
                        // verification BEFORE every upload and before text-only synthesis!
                        val ok = stillAuthorizedInForeground() &&
                            (boundTaskId == null || tasks == null || tasks.validVision(boundTaskId, requestId))
                        if (!ok) signal.cancel()
                        ok
                    },
                    verifyPhotoAccessible = { photo ->
                        photoRepository.checkPhotoVersion(
                            photo.stableRef,
                            photo.versionFingerprint,
                            pickerUris.toList()
                        ) == PhotoAccessCheckResult.ACCESSIBLE_MATCH
                    },
                    cancelSignal = signal,
                    onStageChanged = { stage ->
                        _uiState.update { st ->
                            st.copy(multiPhotoSession = st.multiPhotoSession?.copy(stageLabel = stage))
                        }
                    },
                    onItemChanged = { outcome ->
                        // Gallery 0.5.1 Section 2.2: Re-verify live task grant & foreground state BEFORE persisting
                        // per-photo cache so revoked/cancelled requests NEVER save stale outcomes!
                        val taskStillValid = boundTaskId == null || tasks == null || tasks.validVision(boundTaskId, requestId)
                        if (outcome.status == MultiPhotoItemStatus.COMPLETED || outcome.status == MultiPhotoItemStatus.FAILED) {
                            if (stillAuthorizedInForeground() && taskStillValid) {
                                analysisRepository.upsertMultiPhotoItem(
                                    sessionId = session.sessionId,
                                    outcome = outcome,
                                    expectedAnalysisEpoch = capturedAnalysisEpoch,
                                    canCommit = { stillAuthorizedInForeground() }
                                )
                            } else {
                                signal.cancel()
                            }
                        }
                        _uiState.update { st ->
                            val cur = st.multiPhotoSession ?: return@update st
                            val updatedItems = cur.items.map { item ->
                                if (item.photo.stableRef == outcome.stableRef) {
                                    item.copy(
                                        status = outcome.status,
                                        perPhotoSourceId = outcome.perPhotoSourceId,
                                        perPhotoVersion = outcome.perPhotoVersion,
                                        errorMessage = outcome.errorMessage,
                                        summarySnippet = outcome.summarySnippet
                                    )
                                } else {
                                    item
                                }
                            }
                            st.copy(multiPhotoSession = cur.copy(items = updatedItems))
                        }
                    }
                )

                when (execResult) {
                    is MultiPhotoExecutionResult.Failed -> {
                        if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                        _uiState.update { st ->
                            st.copy(
                                multiPhotoSession = st.multiPhotoSession?.copy(
                                    isRunning = false,
                                    stageLabel = "",
                                    errorMessage = if (execResult.cancelled) null else execResult.message
                                )
                            )
                        }
                    }
                    is MultiPhotoExecutionResult.PartialFailure -> {
                        if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                        _uiState.update { st ->
                            st.copy(
                                multiPhotoSession = st.multiPhotoSession?.copy(
                                    isRunning = false,
                                    stageLabel = "",
                                    errorMessage = execResult.message
                                )
                            )
                        }
                    }
                    is MultiPhotoExecutionResult.Success -> {
                        // Post-upload live access & task grant check for ALL selected photos before committing
                        val preCommitTaskOk = boundTaskId == null || tasks == null || tasks.validVision(boundTaskId, requestId)
                        if (!preCommitTaskOk || !stillAuthorizedInForeground()) {
                            if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                            _uiState.update { st ->
                                st.copy(multiPhotoSession = st.multiPhotoSession?.copy(isRunning = false, stageLabel = ""))
                            }
                            return@launch
                        }
                        for (photo in orderedPhotos) {
                            val postCheck = photoRepository.checkPhotoVersion(photo.stableRef, photo.versionFingerprint, pickerUris.toList())
                            if (postCheck != PhotoAccessCheckResult.ACCESSIBLE_MATCH || !stillAuthorizedInForeground()) {
                                if (boundTaskId != null) tasks?.abortVisionAttempt(boundTaskId, requestId)
                                _uiState.update { st ->
                                    st.copy(multiPhotoSession = st.multiPhotoSession?.copy(isRunning = false, stageLabel = ""))
                                }
                                return@launch
                            }
                        }

                        val (taskCommitted, committedVersion) = analysisRepository.commitMultiPhotoResultToTask(
                            orderedPhotos = orderedPhotos,
                            parsed = execResult.parsed,
                            taskId = boundTaskId,
                            attemptToken = if (boundTaskId != null) requestId else null,
                            userConfirmedCrossAppWrites = session.allowCrossAppWritesRequested,
                            canCommitTask = { liveTask ->
                                stillAuthorizedInForeground() && (tasks?.isVisionGranted(liveTask) == true)
                            },
                            expectedAnalysisEpoch = capturedAnalysisEpoch,
                            canCommitAnalysis = { stillAuthorizedInForeground() }
                        )

                        val updatedTask = boundTaskId?.let { tasks?.getTask(it) } ?: _uiState.value.activeTask
                        val mergedResult = MultiPhotoMergedResult(
                            sessionId = session.sessionId,
                            sourceId = execResult.parsed.sourceId,
                            version = committedVersion.coerceAtLeast(1),
                            strategy = execResult.parsed.strategy,
                            description = execResult.parsed.description,
                            scene = execResult.parsed.scene,
                            objects = execResult.parsed.objects,
                            ocrText = execResult.parsed.ocrText,
                            tags = execResult.parsed.tags,
                            fields = execResult.parsed.fields,
                            uncertainty = execResult.parsed.uncertainty,
                            conflicts = execResult.parsed.conflicts,
                            needsConfirmation = execResult.parsed.needsConfirmation,
                            sources = execResult.parsed.sources,
                            telemetry = execResult.parsed.telemetry ?: com.paos.gallery.model.MultiPhotoTelemetry(
                                totalLatencyMs = 0L,
                                uploadedBytes = 0L,
                                modelCallCount = 1,
                                strategy = execResult.parsed.strategy
                            ),
                            modelName = execResult.modelReturned ?: cfg.modelName,
                            completedAtEpochMs = System.currentTimeMillis()
                        )
                        _uiState.update { st ->
                            st.copy(
                                activeTask = updatedTask,
                                multiPhotoSession = st.multiPhotoSession?.copy(
                                    isRunning = false,
                                    stageLabel = "",
                                    result = mergedResult,
                                    errorMessage = null,
                                    handoffCommitted = taskCommitted
                                )
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (boundTaskId != null) runCatching { tasks?.abortVisionAttempt(boundTaskId, requestId) }
                _uiState.update { st ->
                    st.copy(multiPhotoSession = st.multiPhotoSession?.copy(isRunning = false, stageLabel = ""))
                }
            } finally {
                activeMultiRequestId.compareAndSet(requestId, null)
            }
        }
    }

    fun cancelMultiPhotoAnalysis() {
        val prevReqId = activeMultiRequestId.getAndSet(null)
        val boundTaskId = _uiState.value.multiPhotoSession?.boundTaskId
        activeMultiCancelSignal?.cancel()
        activeMultiCancelSignal = null
        activeMultiAnalysisJob?.cancel()
        activeMultiAnalysisJob = null
        if (!boundTaskId.isNullOrBlank() && !prevReqId.isNullOrBlank()) {
            scope.launch { runCatching { tasks?.abortVisionAttempt(boundTaskId, prevReqId) } }
        }
        _uiState.update { st ->
            st.copy(multiPhotoSession = st.multiPhotoSession?.copy(isRunning = false, stageLabel = ""))
        }
    }

    fun openPhotoFromMultiSession(opaquePhotoId: String) {
        scope.launch {
            openPhotoByOpaqueIdSuspend(opaquePhotoId)
        }
    }

    // =========================================================================
    // Gallery 0.5 — Persistent Custom Virtual Albums & Undoable Change Log
    // =========================================================================

    private suspend fun refreshVirtualAlbums(overrideAllPhotos: List<PhotoItem>? = null) {
        val photos = overrideAllPhotos ?: run {
            val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
            when (snap) {
                is PhotoLoadResult.Complete -> snap.photos
                is PhotoLoadResult.Partial -> snap.photos
                is PhotoLoadResult.QueryFailed -> _uiState.value.loadedPhotos
            }
        }
        val photoMap = photos.associateBy { it.stableRef }
        val albums = runCatching {
            analysisRepository.listVirtualAlbums(photoMap, opaqueTokenMapper::toOpaqueId)
        }.getOrDefault(emptyList())
        val logs = runCatching { analysisRepository.listRecentAlbumChangeLogs() }.getOrDefault(emptyList())
        _uiState.update { st ->
            val keptSelectedId = st.selectedAlbumId?.takeIf { id -> albums.any { it.albumId == id } }
            st.copy(
                virtualAlbums = albums,
                albumChangeLogs = logs,
                selectedAlbumId = keptSelectedId
            )
        }
    }

    fun openVirtualAlbum(albumId: String?) {
        _uiState.update { it.copy(selectedAlbumId = albumId) }
    }

    fun createVirtualAlbum(
        name: String,
        description: String = "",
        theme: VirtualAlbumTheme = VirtualAlbumTheme.CUSTOM,
        initialPhotos: List<PhotoItem> = emptyList(),
        onDone: (Result<VirtualAlbum>) -> Unit = {}
    ) {
        scope.launch {
            val res = runCatching {
                val r = analysisRepository.createVirtualAlbum(
                    name = name,
                    description = description,
                    theme = theme,
                    initialPhotos = initialPhotos,
                    isManualOverride = true,
                    opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                )
                refreshVirtualAlbums()
                requireNotNull(r.album)
            }
            withContext(Dispatchers.Main.immediate) { onDone(res) }
        }
    }

    fun addSelectedPhotosToNewOrExistingAlbum(
        existingAlbumId: String?,
        newAlbumName: String? = null,
        theme: VirtualAlbumTheme = VirtualAlbumTheme.CUSTOM
    ) {
        val selectedRefs = _uiState.value.multiSelectedRefs
        if (selectedRefs.isEmpty()) return
        val selectedPhotos = _uiState.value.loadedPhotos.filter { it.stableRef in selectedRefs }
        _uiState.update { it.copy(selectionMode = false, multiSelectedRefs = emptySet()) }
        scope.launch {
            if (!existingAlbumId.isNullOrBlank()) {
                runCatching {
                    analysisRepository.addPhotosToVirtualAlbum(
                        albumId = existingAlbumId,
                        photosToAdd = selectedPhotos,
                        isManualOverride = true,
                        opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                    )
                }
            } else if (!newAlbumName.isNullOrBlank()) {
                runCatching {
                    analysisRepository.createVirtualAlbum(
                        name = newAlbumName,
                        theme = theme,
                        initialPhotos = selectedPhotos,
                        isManualOverride = true,
                        opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                    )
                }
            }
            refreshVirtualAlbums()
        }
    }

    fun renameOrUpdateVirtualAlbum(
        albumId: String,
        newName: String,
        newDescription: String,
        newTheme: VirtualAlbumTheme
    ) {
        scope.launch {
            runCatching {
                analysisRepository.updateVirtualAlbum(
                    albumId = albumId,
                    newName = newName,
                    newDescription = newDescription,
                    newTheme = newTheme,
                    opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                )
            }
            refreshVirtualAlbums()
        }
    }

    fun deleteVirtualAlbum(albumId: String) {
        scope.launch {
            runCatching { analysisRepository.deleteVirtualAlbum(albumId) }
            _uiState.update { st ->
                if (st.selectedAlbumId == albumId) st.copy(selectedAlbumId = null) else st
            }
            refreshVirtualAlbums()
        }
    }

    fun removePhotoFromVirtualAlbum(albumId: String, stableRef: String) {
        scope.launch {
            runCatching {
                analysisRepository.removePhotosFromVirtualAlbum(
                    albumId = albumId,
                    refsToRemove = listOf(stableRef),
                    opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                )
            }
            refreshVirtualAlbums()
        }
    }

    fun undoAlbumChange(changeId: String) {
        scope.launch {
            runCatching {
                analysisRepository.undoAlbumChange(changeId, opaqueIdMapper = opaqueTokenMapper::toOpaqueId)
            }
            refreshVirtualAlbums()
        }
    }

    // AAP 0.5 Virtual Album Helpers (Local reference-only, ZERO file delete/modify/upload!)
    data class AapVirtualAlbumsReport(
        val albums: List<VirtualAlbum>,
        val recentChanges: List<AlbumChangeLogRecord>
    )

    suspend fun listVirtualAlbumsForAap(
        albumId: String? = null,
        memberLimit: Int = 100
    ): Result<AapVirtualAlbumsReport> {
        restorePersistedPickerUris()
        val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snap) {
            is PhotoLoadResult.Complete -> snap.photos
            is PhotoLoadResult.Partial -> snap.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snap.reason))
        }
        val photoMap = allPhotos.associateBy { it.stableRef }
        val albums = if (!albumId.isNullOrBlank()) {
            listOfNotNull(analysisRepository.getVirtualAlbum(albumId, photoMap, opaqueTokenMapper::toOpaqueId))
        } else {
            analysisRepository.listVirtualAlbums(photoMap, opaqueTokenMapper::toOpaqueId)
        }
        val boundedAlbums = albums.map { a -> a.copy(photos = a.photos.take(memberLimit.coerceIn(1, 200))) }
        val logs = analysisRepository.listRecentAlbumChangeLogs(20)
        return Result.success(AapVirtualAlbumsReport(boundedAlbums, logs))
    }

    suspend fun manageVirtualAlbumForAap(
        action: String,
        albumId: String?,
        name: String?,
        description: String?,
        theme: VirtualAlbumTheme?,
        expectedRevision: Int?,
        initialOpaquePhotoIds: List<String>
    ): Result<GalleryAnalysisRepository.AlbumMutationResult> {
        restorePersistedPickerUris()
        val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snap) {
            is PhotoLoadResult.Complete -> snap.photos
            is PhotoLoadResult.Partial -> snap.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snap.reason))
        }
        val photoMap = allPhotos.associateBy { it.stableRef }
        return runCatching {
            val result = when (action) {
                "CREATE" -> {
                    val cleanName = name?.takeIf { it.isNotBlank() }
                        ?: throw IllegalArgumentException("name is required for action=CREATE.")
                    val resolvedPhotos = initialOpaquePhotoIds.mapNotNull { id ->
                        opaqueTokenMapper.resolveStableRef(id, allPhotos)
                    }
                    analysisRepository.createVirtualAlbum(
                        name = cleanName,
                        description = description.orEmpty(),
                        theme = theme ?: VirtualAlbumTheme.CUSTOM,
                        initialPhotos = resolvedPhotos,
                        isManualOverride = false,
                        photosByRef = photoMap,
                        opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                    )
                }
                "UPDATE" -> {
                    val id = albumId?.takeIf { it.isNotBlank() }
                        ?: throw IllegalArgumentException("albumId is required for action=UPDATE.")
                    analysisRepository.updateVirtualAlbum(
                        albumId = id,
                        newName = name,
                        newDescription = description,
                        newTheme = theme,
                        expectedRevision = expectedRevision,
                        photosByRef = photoMap,
                        opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                    )
                }
                "DELETE" -> {
                    val id = albumId?.takeIf { it.isNotBlank() }
                        ?: throw IllegalArgumentException("albumId is required for action=DELETE.")
                    analysisRepository.deleteVirtualAlbum(id, expectedRevision = expectedRevision)
                }
                else -> throw IllegalArgumentException("Unsupported album action: $action")
            }
            refreshVirtualAlbums(allPhotos)
            result
        }
    }

    suspend fun updateVirtualAlbumPhotosForAap(
        albumId: String,
        operation: String,
        opaquePhotoIds: List<String>
    ): Result<GalleryAnalysisRepository.AlbumMutationResult> {
        restorePersistedPickerUris()
        val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snap) {
            is PhotoLoadResult.Complete -> snap.photos
            is PhotoLoadResult.Partial -> snap.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snap.reason))
        }
        val photoMap = allPhotos.associateBy { it.stableRef }
        val resolved = opaquePhotoIds.mapNotNull { id -> opaqueTokenMapper.resolveStableRef(id, allPhotos) }
        val unresolvedCount = (opaquePhotoIds.distinct().size - resolved.size).coerceAtLeast(0)
        return runCatching {
            val raw = when (operation) {
                "ADD" -> analysisRepository.addPhotosToVirtualAlbum(
                    albumId = albumId,
                    photosToAdd = resolved,
                    isManualOverride = false,
                    photosByRef = photoMap,
                    opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                )
                "REMOVE" -> analysisRepository.removePhotosFromVirtualAlbum(
                    albumId = albumId,
                    refsToRemove = resolved.map { it.stableRef },
                    photosByRef = photoMap,
                    opaqueIdMapper = opaqueTokenMapper::toOpaqueId
                )
                else -> throw IllegalArgumentException("Unsupported operation: $operation")
            }
            refreshVirtualAlbums(allPhotos)
            raw.copy(skippedCount = raw.skippedCount + unresolvedCount)
        }
    }

    suspend fun undoAlbumChangeForAap(changeId: String): Result<GalleryAnalysisRepository.AlbumMutationResult> {
        restorePersistedPickerUris()
        val snap = photoRepository.loadAllAccessiblePhotos(pickerUris.toList())
        val allPhotos = when (snap) {
            is PhotoLoadResult.Complete -> snap.photos
            is PhotoLoadResult.Partial -> snap.photos
            is PhotoLoadResult.QueryFailed -> return Result.failure(IllegalStateException(snap.reason))
        }
        val photoMap = allPhotos.associateBy { it.stableRef }
        return runCatching {
            val res = analysisRepository.undoAlbumChange(changeId, photoMap, opaqueTokenMapper::toOpaqueId)
            refreshVirtualAlbums(allPhotos)
            res
        }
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
        cancelActiveAnalysis()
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
        activeMultiRequestId.set(null)
        activeMultiCancelSignal?.cancel()
        activeTestCancel?.cancel()
        activeDownloadCancel?.cancel()
        activeSearchJob?.cancel()
        activeSimilarJob?.cancel()
        activeOrganizeJob?.cancel()
        scope.cancel()
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 180
    }
}
