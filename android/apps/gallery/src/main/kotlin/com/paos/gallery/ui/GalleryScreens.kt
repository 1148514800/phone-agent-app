package com.paos.gallery.ui

import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.LocalConfiguration
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import com.paos.gallery.BuildConfig
import com.paos.transport.binder.ReceiptImageContract
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.gallery.R
import com.paos.gallery.ai.GalleryConnectionTestResult
import com.paos.gallery.data.GalleryTaskPhase
import com.paos.gallery.data.GalleryVisionTaskEntity
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.GalleryModelConfig
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.PhotoAccessLevel
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoSearchHit
import com.paos.gallery.model.SearchExecutionMode
import com.paos.gallery.model.SearchNoMatchReason
import com.paos.gallery.model.SemanticIndexJobState
import com.paos.gallery.model.SemanticModelStatus
import com.paos.gallery.model.SmartPhotoCategory
import com.paos.locale.EmptySheet
import com.paos.locale.PaosMotion
import com.paos.locale.PaosReveal
import com.paos.locale.PaosSwap
import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import com.paos.locale.paosPress
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryHomeScreen(
    state: GalleryUiState,
    photoRepository: PhotoSourceRepository,
    onSearchChange: (String) -> Unit,
    onPhotoClick: (PhotoItem) -> Unit,
    onToggleSelectionMode: () -> Unit,
    onIndexSelected: () -> Unit,
    onAnalyzeSelected: () -> Unit = {},
    onLoadMore: () -> Unit,
    onRequestPermission: () -> Unit,
    onPickWithSystemPicker: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onRefresh: () -> Unit,
    onOpenSemanticIndex: () -> Unit,
    onOpenVirtualAlbums: () -> Unit = {},
    onOpenCategories: () -> Unit = {},
    onOpenSimilarGroups: () -> Unit = {},
    onOpenCleanup: () -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenLanguage: () -> Unit,
    onClearAllAnalyses: () -> Unit,
    onClaimPendingTask: () -> Unit,
    onCancelTask: () -> Unit,
    onReturnToPhoneAgent: () -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }
    var showSearchBar by rememberSaveable { mutableStateOf(false) }
    var showClearAllDialog by rememberSaveable { mutableStateOf(false) }
    val canAnalyze = state.multiSelectedRefs.size in 1..8
    val canIndex = state.multiSelectedRefs.isNotEmpty()

    Scaffold(
        topBar = {
            if (state.selectionMode) {
                TopAppBar(
                    modifier = Modifier.paosEnter(),
                    navigationIcon = {
                        IconButton(onClick = onToggleSelectionMode, modifier = Modifier.paosPress()) {
                            Icon(Icons.Default.Close, contentDescription = null)
                        }
                    },
                    title = {
                        Text(stringResource(R.string.gallery_selection_title, state.multiSelectedRefs.size))
                    },
                    actions = {
                        OutlinedButton(
                            enabled = canAnalyze,
                            onClick = onAnalyzeSelected,
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .paosPress(canAnalyze)
                                .testTag("btn_analyze_selected")
                        ) {
                            Text(stringResource(R.string.gallery_selection_analyze_btn))
                        }
                        Button(
                            enabled = canIndex,
                            onClick = onIndexSelected,
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .paosPress(canIndex)
                                .testTag("btn_index_selected")
                        ) {
                            Text(stringResource(R.string.gallery_selection_index_btn))
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = if (LocalConfiguration.current.screenWidthDp < 360)
                                    MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = stringResource(
                                    R.string.gallery_subtitle_count,
                                    state.totalAccessibleCount,
                                    state.indexedAccessibleCount,
                                    state.analyzedAccessibleCount
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.paosChange(state.totalAccessibleCount).testTag("gallery_subtitle_count")
                            )
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                if (showSearchBar && state.searchQuery.isNotEmpty()) {
                                    onSearchChange("")
                                }
                                showSearchBar = !showSearchBar
                            },
                            modifier = Modifier.paosPress().testTag("btn_toggle_search")
                        ) {
                            Icon(Icons.Default.Search, contentDescription = stringResource(R.string.gallery_menu_search))
                        }
                        IconButton(
                            onClick = onOpenSemanticIndex,
                            modifier = Modifier.paosPress().testTag("btn_open_semantic_index")
                        ) {
                            Icon(Icons.Default.Hub, contentDescription = stringResource(R.string.gallery_menu_semantic_index))
                        }
                        IconButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.paosPress().testTag("btn_open_settings")
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.gallery_menu_settings))
                        }
                        Box {
                            IconButton(
                                onClick = { showMenu = true },
                                modifier = Modifier.paosPress().testTag("btn_more_menu")
                            ) {
                                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.gallery_menu_more))
                            }
                            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.gallery_menu_select_photos)) },
                                    leadingIcon = { Icon(Icons.Default.SelectAll, null) },
                                    onClick = {
                                        showMenu = false
                                        onToggleSelectionMode()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.gallery_menu_pick_photos)) },
                                    leadingIcon = { Icon(Icons.Default.PhotoLibrary, null) },
                                    onClick = {
                                        showMenu = false
                                        onPickWithSystemPicker()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.gallery_menu_manage_access)) },
                                    onClick = {
                                        showMenu = false
                                        onRequestPermission()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.gallery_menu_refresh)) },
                                    leadingIcon = { Icon(Icons.Default.Refresh, null) },
                                    onClick = {
                                        showMenu = false
                                        onRefresh()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.gallery_menu_language)) },
                                    leadingIcon = { Icon(Icons.Default.Language, null) },
                                    onClick = {
                                        showMenu = false
                                        onOpenLanguage()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.gallery_menu_clear_all_analyses)) },
                                    leadingIcon = { Icon(Icons.Default.DeleteOutline, null) },
                                    onClick = {
                                        showMenu = false
                                        showClearAllDialog = true
                                    }
                                )
                            }
                        }
                    }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (state.activeTask != null) {
                HandoffTaskBanner(
                    task = state.activeTask,
                    claimed = true,
                    onClaim = {},
                    onCancel = onCancelTask,
                    onReturn = onReturnToPhoneAgent
                )
            } else if (state.unclaimedTask != null) {
                HandoffTaskBanner(
                    task = state.unclaimedTask,
                    claimed = false,
                    onClaim = onClaimPendingTask,
                    onCancel = onCancelTask,
                    onReturn = onReturnToPhoneAgent
                )
            }

            PaosReveal(visible = state.isLoadingPhotos || state.isLoadingNextPage) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // Live non-blocking indexing progress strip when indexing in foreground
            if (state.indexProgress.jobState == SemanticIndexJobState.INDEXING ||
                state.indexProgress.jobState == SemanticIndexJobState.PAUSED
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosPress()
                        .clickable(onClick = onOpenSemanticIndex)
                        .testTag("banner_indexing_progress")
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        val p = state.indexProgress
                        val ratio = if (p.totalInJob > 0) p.processedInJob.toFloat() / p.totalInJob.toFloat() else 0f
                        Text(
                            text = stringResource(
                                R.string.semantic_progress_detail,
                                p.jobState.name,
                                p.processedInJob,
                                p.totalInJob,
                                p.newlyIndexedInJob,
                                p.skippedAlreadyIndexed,
                                p.failedInJob,
                                p.avgEncodeMs
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.paosChange(p.jobState)
                        )
                        Spacer(Modifier.height(4.dp))
                        val progress = PaosMotion.progress(ratio.coerceIn(0f, 1f))
                        LinearProgressIndicator(progress = { progress.value }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }

            if (!state.loadError.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(MaterialTheme.shapes.small)
                        .paosEnter()
                        .testTag("banner_load_error")
                ) {
                    Text(
                        text = stringResource(R.string.gallery_load_error, state.loadError),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // Clean 3-entry organization shortcut strip (Smart Categories / Similar / Cleanup)
            if (!state.selectionMode && state.loadedPhotos.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AssistChip(
                        onClick = onOpenVirtualAlbums,
                        leadingIcon = { Icon(Icons.Default.FolderSpecial, null, modifier = Modifier.size(16.dp)) },
                        label = { Text(stringResource(R.string.gallery_nav_albums)) },
                        modifier = Modifier.paosPress().testTag("chip_nav_albums")
                    )
                    AssistChip(
                        onClick = onOpenCategories,
                        leadingIcon = { Icon(Icons.Default.Category, null, modifier = Modifier.size(16.dp)) },
                        label = { Text(stringResource(R.string.gallery_nav_categories)) },
                        modifier = Modifier.paosPress().testTag("chip_nav_categories")
                    )
                    AssistChip(
                        onClick = onOpenSimilarGroups,
                        leadingIcon = { Icon(Icons.Default.Collections, null, modifier = Modifier.size(16.dp)) },
                        label = { Text(stringResource(R.string.gallery_nav_similar)) },
                        modifier = Modifier.paosPress().testTag("chip_nav_similar")
                    )
                    AssistChip(
                        onClick = onOpenCleanup,
                        leadingIcon = { Icon(Icons.Default.CleaningServices, null, modifier = Modifier.size(16.dp)) },
                        label = { Text(stringResource(R.string.gallery_nav_cleanup)) },
                        modifier = Modifier.paosPress().testTag("chip_nav_cleanup")
                    )
                }
            }

            // Natural language search bar + honest coverage & parsed time chip
            if (showSearchBar || state.searchQuery.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosEnter()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = state.searchQuery,
                        onValueChange = onSearchChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("input_gallery_search"),
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.gallery_search_placeholder)) },
                        leadingIcon = { Icon(Icons.Default.Search, null) },
                        trailingIcon = {
                            if (state.isSearching) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else if (state.searchQuery.isNotEmpty()) {
                                IconButton(onClick = { onSearchChange("") }, modifier = Modifier.paosPress()) {
                                    Icon(Icons.Default.Clear, contentDescription = null)
                                }
                            }
                        }
                    )
                    val resp = state.lastSearchResponse
                    if (resp?.parsedQuery?.timeRange != null) {
                        AssistChip(
                            onClick = {},
                            label = {
                                Text(stringResource(R.string.gallery_search_time_chip, resp.parsedQuery.timeRange.label))
                            },
                            modifier = Modifier.testTag("chip_search_time_range")
                        )
                    }
                    val coverageText = when {
                        resp != null && resp.parsedQuery.invalidDateRange ->
                            stringResource(R.string.gallery_search_invalid_date)
                        resp != null && resp.parsedQuery.isPureDateQuery ->
                            stringResource(R.string.gallery_search_pure_date_coverage, resp.hits.size, resp.totalAccessiblePhotos)
                        resp != null && resp.mode == SearchExecutionMode.HYBRID_SEMANTIC ->
                            stringResource(
                                R.string.gallery_search_coverage_hybrid,
                                resp.indexedAccessiblePhotos,
                                resp.totalAccessiblePhotos,
                                resp.unindexedAccessiblePhotos,
                                resp.searchLatencyMs
                            )
                        else ->
                            stringResource(
                                R.string.gallery_search_coverage,
                                state.analyzedAccessibleCount,
                                state.totalAccessibleCount,
                                maxOf(state.unanalyzedAccessibleCount, state.unindexedAccessibleCount)
                            )
                    }
                    Text(
                        text = coverageText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("text_search_coverage")
                    )
                }
            }

            if (state.accessLevel == PhotoAccessLevel.PARTIAL_ACCESS) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(MaterialTheme.shapes.small)
                        .testTag("banner_partial_access")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.perm_partial_banner, state.totalAccessibleCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRequestPermission) {
                            Text(stringResource(R.string.perm_partial_select_more))
                        }
                    }
                }
            }

            when {
                state.accessLevel == PhotoAccessLevel.DENIED && state.loadedPhotos.isEmpty() -> {
                    PermissionDeniedCard(
                        onGrant = onRequestPermission,
                        onPick = onPickWithSystemPicker,
                        onOpenSettings = onOpenAppSettings
                    )
                }
                state.loadedPhotos.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            EmptySheet(Icons.Default.PhotoLibrary)
                            Text(
                                text = stringResource(R.string.gallery_empty_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = stringResource(R.string.gallery_empty_body),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(onClick = onPickWithSystemPicker) {
                                Text(stringResource(R.string.perm_btn_pick))
                            }
                        }
                    }
                }
                state.displayedPhotos.isEmpty() && state.searchQuery.isNotBlank() && !state.isSearching -> {
                    val emptyMsg = when (state.lastSearchResponse?.noMatchReason) {
                        SearchNoMatchReason.INVALID_DATE_RANGE -> stringResource(R.string.gallery_search_invalid_date)
                        SearchNoMatchReason.NOT_INDEXED -> stringResource(R.string.gallery_search_not_indexed)
                        else -> stringResource(R.string.gallery_search_no_results, state.searchQuery.trim())
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = emptyMsg,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.paosEnter().testTag("text_search_no_results")
                        )
                    }
                }
                else -> {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 112.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .paosChange(state.searchQuery.isNotBlank())
                            .testTag("gallery_photo_grid")
                    ) {
                        state.dateGroups.forEach { group ->
                            item(
                                key = "header_${group.dateKey}",
                                span = { GridItemSpan(maxLineSpan) }
                            ) {
                                Text(
                                    text = group.dateKey,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier
                                        .padding(top = 10.dp, bottom = 4.dp, start = 4.dp)
                                        .testTag("date_header_${group.dateKey}")
                                )
                            }
                            items(
                                items = group.photos,
                                key = { it.stableRef }
                            ) { photo ->
                                val rec = state.analysesByRef[photo.stableRef]
                                val isAnalyzed = rec != null && rec.versionFingerprint == photo.versionFingerprint
                                val isIndexed = photo.stableRef in state.indexedRefs
                                val isMultiSelected = photo.stableRef in state.multiSelectedRefs
                                val hit: PhotoSearchHit? = state.searchHitsByRef[photo.stableRef]
                                PhotoThumbnailTile(
                                    photo = photo,
                                    isAnalyzed = isAnalyzed,
                                    isIndexed = isIndexed,
                                    selectionMode = state.selectionMode,
                                    isSelected = isMultiSelected,
                                    searchScore = hit?.relevanceScore,
                                    photoRepository = photoRepository,
                                    onClick = { onPhotoClick(photo) }
                                )
                            }
                        }
                        if (state.hasMorePages && state.searchQuery.isBlank()) {
                            item(key = "footer_load_more", span = { GridItemSpan(maxLineSpan) }) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    OutlinedButton(
                                        enabled = !state.isLoadingNextPage,
                                        onClick = onLoadMore,
                                        modifier = Modifier.paosPress(!state.isLoadingNextPage).testTag("btn_load_more_photos")
                                    ) {
                                        Text(
                                            stringResource(
                                                R.string.gallery_load_more,
                                                state.loadedPhotos.size,
                                                state.totalAccessibleCount
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearAllDialog) {
        AlertDialog(
            onDismissRequest = { showClearAllDialog = false },
            title = { Text(stringResource(R.string.clear_all_dialog_title)) },
            text = { Text(stringResource(R.string.clear_all_dialog_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        showClearAllDialog = false
                        onClearAllAnalyses()
                    }
                ) {
                    Text(stringResource(R.string.clear_all_btn_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllDialog = false }) {
                    Text(stringResource(R.string.confirm_upload_btn_cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SemanticIndexScreen(
    state: GalleryUiState,
    onBack: () -> Unit,
    onToggleConsent: (Boolean) -> Unit,
    onDownloadModel: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteModel: () -> Unit,
    onIndexAll: () -> Unit,
    onRebuildAll: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancelIndexing: () -> Unit,
    onClearIndex: () -> Unit
) {
    val model = state.semanticModelInfo
    val prog = state.indexProgress
    val isRunning = prog.jobState == SemanticIndexJobState.INDEXING
    val isPaused = prog.jobState == SemanticIndexJobState.PAUSED
    val canStart = state.localSemanticIndexEnabled && model.isReady && state.totalAccessibleCount > 0
    val canClear = !isRunning && !isPaused && state.indexedAccessibleCount > 0

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.paosPress().testTag("btn_semantic_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                    }
                },
                title = { Text(stringResource(R.string.semantic_title)) }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Text(
                    text = stringResource(R.string.semantic_privacy_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }

            // Explicit separate consent switch
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.semantic_consent_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.semantic_consent_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.localSemanticIndexEnabled,
                        onCheckedChange = onToggleConsent,
                        modifier = Modifier.testTag("switch_semantic_consent")
                    )
                }
            }

            // Local Vision-Text Model Card
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.semantic_model_section),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(text = model.displayName, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = stringResource(
                            R.string.semantic_model_meta,
                            model.license,
                            model.hardwareAcceleration,
                            formatBytes(model.storageBytes)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PaosSwap(model.status) { status ->
                        Text(
                            text = stringResource(R.string.semantic_model_status, status.name),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("text_semantic_model_status")
                        )
                    }
                    if (model.status == SemanticModelStatus.DOWNLOADING) {
                        LinearProgressIndicator(
                            progress = { model.downloadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (model.statusDetail.isNotBlank()) {
                            Text(model.statusDetail, style = MaterialTheme.typography.labelSmall)
                        }
                        OutlinedButton(onClick = onCancelDownload, modifier = Modifier.paosPress()) {
                            Text(stringResource(R.string.semantic_btn_cancel_download))
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (model.status != SemanticModelStatus.READY) {
                                Button(
                                    onClick = onDownloadModel,
                                    modifier = Modifier.paosPress().testTag("btn_download_semantic_model")
                                ) {
                                    Text(stringResource(R.string.semantic_btn_download))
                                }
                            }
                            if (model.storageBytes > 0L) {
                                OutlinedButton(
                                    onClick = onDeleteModel,
                                    modifier = Modifier.paosPress().testTag("btn_delete_semantic_model")
                                ) {
                                    Text(stringResource(R.string.semantic_btn_delete_model))
                                }
                            }
                        }
                    }
                }
            }

            // Coverage & Index Controls Card
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.semantic_coverage_section),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    val coverageRatio = if (state.totalAccessibleCount > 0) {
                        state.indexedAccessibleCount.toFloat() / state.totalAccessibleCount.toFloat()
                    } else 0f
                    val coverage = PaosMotion.progress(coverageRatio.coerceIn(0f, 1f))
                    LinearProgressIndicator(
                        progress = { coverage.value },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = stringResource(
                            R.string.semantic_coverage_detail,
                            state.indexedAccessibleCount,
                            state.totalAccessibleCount,
                            state.unindexedAccessibleCount
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("text_semantic_coverage")
                    )
                    if (prog.jobState != SemanticIndexJobState.IDLE) {
                        Text(
                            text = stringResource(
                                R.string.semantic_progress_detail,
                                prog.jobState.name,
                                prog.processedInJob,
                                prog.totalInJob,
                                prog.newlyIndexedInJob,
                                prog.skippedAlreadyIndexed,
                                prog.failedInJob,
                                prog.avgEncodeMs
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.paosChange(prog.jobState).testTag("text_semantic_job_progress")
                        )
                    }
                    if (!prog.lastError.isNullOrBlank()) {
                        Text(
                            text = prog.lastError,
                            modifier = Modifier.paosEnter(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Row(
                        modifier = Modifier.paosChange(prog.jobState),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (isRunning) {
                            Button(onClick = onPause, modifier = Modifier.paosPress().testTag("btn_pause_index")) {
                                Text(stringResource(R.string.semantic_btn_pause))
                            }
                            OutlinedButton(onClick = onCancelIndexing, modifier = Modifier.paosPress().testTag("btn_cancel_index")) {
                                Text(stringResource(R.string.semantic_btn_cancel))
                            }
                        } else if (isPaused) {
                            Button(onClick = onResume, modifier = Modifier.paosPress().testTag("btn_resume_index")) {
                                Text(stringResource(R.string.semantic_btn_resume))
                            }
                            OutlinedButton(onClick = onCancelIndexing, modifier = Modifier.paosPress().testTag("btn_cancel_index")) {
                                Text(stringResource(R.string.semantic_btn_cancel))
                            }
                        } else {
                            Button(
                                enabled = canStart,
                                onClick = onIndexAll,
                                modifier = Modifier.paosPress(canStart).testTag("btn_index_all")
                            ) {
                                Text(stringResource(R.string.semantic_btn_index_all))
                            }
                            OutlinedButton(
                                enabled = canStart,
                                onClick = onRebuildAll,
                                modifier = Modifier.paosPress(canStart).testTag("btn_rebuild_index")
                            ) {
                                Text(stringResource(R.string.semantic_btn_rebuild))
                            }
                        }
                    }

                    TextButton(
                        enabled = canClear,
                        onClick = onClearIndex,
                        modifier = Modifier.paosPress(canClear).testTag("btn_clear_semantic_index")
                    ) {
                        Text(stringResource(R.string.semantic_btn_clear_index))
                    }
                }
            }
        }
    }
}

@Composable
private fun HandoffTaskBanner(
    task: GalleryVisionTaskEntity,
    claimed: Boolean,
    onClaim: () -> Unit,
    onCancel: () -> Unit,
    onReturn: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .paosChange(task.phase)
            .testTag("banner_handoff_task")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = stringResource(R.string.handoff_banner_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            if (task.intent.isNotBlank()) {
                Text(
                    text = task.intent,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val hint = if (task.phase == GalleryTaskPhase.COMPLETED) {
                stringResource(R.string.handoff_banner_completed)
            } else {
                stringResource(R.string.handoff_banner_select_hint)
            }
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!claimed) {
                    Button(onClick = onClaim, modifier = Modifier.paosPress().testTag("btn_claim_handoff")) {
                        Text(stringResource(R.string.handoff_btn_claim))
                    }
                } else if (task.phase == GalleryTaskPhase.COMPLETED) {
                    Button(onClick = onReturn, modifier = Modifier.paosPress().testTag("btn_return_phone_agent")) {
                        Text(stringResource(R.string.handoff_btn_return))
                    }
                }
                OutlinedButton(onClick = onCancel, modifier = Modifier.paosPress().testTag("btn_cancel_handoff")) {
                    Text(stringResource(R.string.handoff_btn_cancel))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PermissionDeniedCard(
    onGrant: () -> Unit,
    onPick: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .paosEnter()
                .testTag("card_permission_denied")
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                EmptySheet(Icons.Default.PhotoLibrary)
                Text(
                    text = stringResource(R.string.perm_denied_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.perm_denied_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Button(onClick = onGrant, modifier = Modifier.paosPress().testTag("btn_grant_access")) {
                        Text(stringResource(R.string.perm_btn_grant))
                    }
                    OutlinedButton(onClick = onPick, modifier = Modifier.paosPress().testTag("btn_pick_photos")) {
                        Text(stringResource(R.string.perm_btn_pick))
                    }
                }
                TextButton(onClick = onOpenSettings, modifier = Modifier.paosPress()) {
                    Text(stringResource(R.string.perm_btn_settings))
                }
            }
        }
    }
}

@Composable
private fun PhotoThumbnailTile(
    photo: PhotoItem,
    isAnalyzed: Boolean,
    isIndexed: Boolean,
    selectionMode: Boolean,
    isSelected: Boolean,
    searchScore: Float?,
    photoRepository: PhotoSourceRepository,
    onClick: () -> Unit
) {
    var bitmap by remember(photo.stableRef, photo.versionFingerprint) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(photo.stableRef, photo.versionFingerprint) {
        bitmap = photoRepository.loadThumbnail(photo, maxEdgePx = 360)
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .paosPress()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .testTag("photo_tile_${photo.stableRef}")
    ) {
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = photo.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Default.PhotoLibrary,
                contentDescription = photo.displayName,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier
                    .size(28.dp)
                    .align(Alignment.Center)
            )
        }
        if (selectionMode || isSelected) SelectionOverlay(isSelected)
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (isIndexed) {
                Surface(
                    color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.88f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.testTag("badge_idx_${photo.stableRef}")
                ) {
                    Text(
                        text = stringResource(R.string.gallery_badge_idx),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondary,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
            if (isAnalyzed) {
                Surface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.90f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.testTag("badge_ai_${photo.stableRef}")
                ) {
                    Text(
                        text = stringResource(R.string.gallery_badge_ai),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
        }
        if (searchScore != null && searchScore > 0f) {
            Surface(
                color = Color.Black.copy(alpha = 0.65f),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(5.dp)
            ) {
                Text(
                    text = String.format(Locale.US, "%.2f", searchScore),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
        }
    }
}

// Keep selection frames local to the decoration. Scrolling into view never
// animates a tile, and changing the selection never rebinds its bitmap.
@Composable
private fun SelectionOverlay(selected: Boolean) {
    val tint by PaosMotion.color(MaterialTheme.colorScheme.primary.copy(alpha = if (selected) 1f else 0f))
    if (tint.alpha > 0f) {
        Box(Modifier.fillMaxSize().border(3.dp, tint, RoundedCornerShape(10.dp))) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.padding(5.dp).size(22.dp)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PhotoDetailViewerScreen(
    photo: PhotoItem,
    analysis: PhotoAnalysisRecord?,
    categories: Set<SmartPhotoCategory> = emptySet(),
    photoRepository: PhotoSourceRepository,
    isAnalyzing: Boolean,
    analysisError: String?,
    modelConfig: GalleryModelConfig,
    activeTask: GalleryVisionTaskEntity?,
    pendingConfirmPhoto: PhotoItem?,
    onBack: () -> Unit,
    onRequestAnalyze: () -> Unit,
    onFindSimilar: () -> Unit = {},
    onToggleCategory: (SmartPhotoCategory, Boolean) -> Unit = { _, _ -> },
    onDismissConfirm: () -> Unit,
    onConfirmUpload: (GalleryVisionGoal, String?) -> Unit,
    onCancelAnalysis: () -> Unit,
    onClearAnalysis: () -> Unit,
    onOpenSettings: () -> Unit,
    onReturnToPhoneAgent: () -> Unit
) {
    var previewBitmap by remember(photo.stableRef, photo.versionFingerprint) { mutableStateOf<Bitmap?>(null) }
    var showInfoDialog by rememberSaveable { mutableStateOf(false) }
    var showEditCategoriesDialog by rememberSaveable { mutableStateOf(false) }
    var zoomScale by remember(photo.stableRef) { mutableFloatStateOf(1f) }
    var panOffset by remember(photo.stableRef) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(photo.stableRef, photo.versionFingerprint) {
        previewBitmap = photoRepository.loadPreviewBitmap(photo, maxEdgePx = 1600)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.paosPress().testTag("btn_viewer_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                    }
                },
                title = {
                    Text(
                        text = photo.displayName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                actions = {
                    IconButton(
                        onClick = { showInfoDialog = true },
                        modifier = Modifier.paosPress().testTag("btn_viewer_info")
                    ) {
                        Icon(Icons.Default.Info, contentDescription = stringResource(R.string.viewer_info))
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .background(Color.Black)
                    .pointerInput(photo.stableRef) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                            zoomScale = nextScale
                            panOffset = if (nextScale > 1f) {
                                Offset(
                                    x = (panOffset.x + pan.x).coerceIn(-600f, 600f),
                                    y = (panOffset.y + pan.y).coerceIn(-600f, 600f)
                                )
                            } else {
                                Offset.Zero
                            }
                        }
                    }
                    .pointerInput(photo.stableRef) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (zoomScale > 1.2f) {
                                    zoomScale = 1f
                                    panOffset = Offset.Zero
                                } else {
                                    zoomScale = 2.4f
                                }
                            }
                        )
                    }
                    .testTag("photo_preview_canvas"),
                contentAlignment = Alignment.Center
            ) {
                val bmp = previewBitmap
                if (bmp != null && !bmp.isRecycled) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = photo.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                // Read gesture state at draw time, without recomposing the viewer.
                                scaleX = zoomScale
                                scaleY = zoomScale
                                translationX = panOffset.x
                                translationY = panOffset.y
                            }
                    )
                } else {
                    CircularProgressIndicator(color = Color.White)
                }
                Text(
                    text = stringResource(R.string.viewer_zoom_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.72f),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(6.dp)
                )
            }

            val context = LocalContext.current
            OutlinedButton(
                enabled = previewBitmap != null && !isAnalyzing,
                onClick = {
                    if (!ReceiptImageContract.open(context, BuildConfig.PAOS_CERT_SHA256, Uri.parse(photo.contentUri))) {
                        Toast.makeText(context, R.string.receipt_unavailable, Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth()
                    .paosPress(enabled = previewBitmap != null && !isAnalyzing).testTag("receipt_gallery")
            ) { Text(stringResource(R.string.receipt_agent)) }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .paosChange(isAnalyzing),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isAnalyzing) {
                    Button(
                        onClick = onCancelAnalysis,
                        modifier = Modifier.paosPress().testTag("btn_cancel_analysis")
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.viewer_cancel_analysis))
                    }
                } else {
                    Button(
                        onClick = onRequestAnalyze,
                        modifier = Modifier.paosPress().testTag("btn_ai_analyze")
                    ) {
                        Icon(Icons.Default.AutoAwesome, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(
                                if (analysis == null) R.string.viewer_analyze else R.string.viewer_reanalyze
                            )
                        )
                    }
                }
                if (analysis != null && !isAnalyzing) {
                    OutlinedButton(
                        onClick = onClearAnalysis,
                        modifier = Modifier.paosPress().testTag("btn_clear_single_analysis")
                    ) {
                        Text(stringResource(R.string.viewer_clear_analysis))
                    }
                }
                OutlinedButton(
                    onClick = onFindSimilar,
                    modifier = Modifier.paosPress().testTag("btn_find_similar")
                ) {
                    Icon(Icons.Default.ImageSearch, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.viewer_find_similar))
                }
            }

            // Virtual Smart Categories strip + Edit button (preserves manual overrides)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.viewer_categories_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (categories.isEmpty()) {
                    Text(
                        text = stringResource(R.string.viewer_uncategorized),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .paosChange(categories)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        categories.forEach { cat ->
                            AssistChip(onClick = { showEditCategoriesDialog = true }, label = { Text(categoryDisplayName(cat)) })
                        }
                    }
                }
                TextButton(
                    onClick = { showEditCategoriesDialog = true },
                    modifier = Modifier.paosPress().testTag("btn_edit_photo_categories")
                ) {
                    Icon(Icons.Default.Edit, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.viewer_edit_categories))
                }
            }

            if (activeTask?.phase == GalleryTaskPhase.COMPLETED) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosEnter()
                        .padding(horizontal = 16.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.handoff_banner_completed),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = onReturnToPhoneAgent) {
                            Text(stringResource(R.string.handoff_btn_return))
                        }
                    }
                }
            }

            if (!analysisError.isNullOrBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .paosEnter()
                        .testTag("card_analysis_error")
                ) {
                    Text(
                        text = analysisError,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
                    .paosChange(analysis?.analyzedAtEpochMs)
                    .testTag("card_analysis_result")
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.analysis_section_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (analysis == null) {
                        Text(
                            text = stringResource(R.string.analysis_not_yet),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        if (analysis.description.isNotBlank()) {
                            Text(text = analysis.description, style = MaterialTheme.typography.bodyLarge)
                        }
                        if (analysis.scene.isNotBlank()) {
                            LabeledDetail(stringResource(R.string.analysis_scene_label), analysis.scene)
                        }
                        if (analysis.tags.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.analysis_tags_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                analysis.tags.forEach { tag ->
                                    AssistChip(onClick = {}, label = { Text(tag) })
                                }
                            }
                        }
                        if (analysis.objects.isNotEmpty()) {
                            LabeledDetail(
                                stringResource(R.string.analysis_objects_label),
                                analysis.objects.joinToString(", ")
                            )
                        }
                        if (analysis.ocrText.isNotBlank()) {
                            LabeledDetail(stringResource(R.string.analysis_ocr_label), analysis.ocrText)
                        }
                        if (analysis.fields.isNotEmpty()) {
                            val summary = analysis.fields.joinToString("\n") { f ->
                                buildString {
                                    append("• ").append(f.item)
                                    f.date?.let { append(" | ").append(it) }
                                    f.time?.let { append(" ").append(it) }
                                    f.end?.let { append("-").append(it) }
                                    f.zone?.let { append(" (").append(it).append(")") }
                                    f.due?.let { append(" [due: ").append(it).append("]") }
                                    f.location?.let { append(" @").append(it) }
                                }
                            }
                            LabeledDetail(stringResource(R.string.analysis_fields_label), summary)
                        }
                        if (analysis.uncertainty.isNotBlank()) {
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(
                                        text = stringResource(R.string.analysis_uncertainty_label),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = analysis.uncertainty,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer
                                    )
                                }
                            }
                        }
                        HorizontalDivider()
                        Text(
                            text = stringResource(
                                R.string.analysis_meta_label,
                                analysis.modelName,
                                formatTimestamp(analysis.analyzedAtEpochMs),
                                analysis.analysisVersion
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    if (showInfoDialog) {
        PhotoInfoDialog(photo = photo, onDismiss = { showInfoDialog = false })
    }
    if (showEditCategoriesDialog) {
        EditCategoriesDialog(
            selectedCategories = categories,
            onToggleCategory = onToggleCategory,
            onDismiss = { showEditCategoriesDialog = false }
        )
    }

    if (pendingConfirmPhoto != null) {
        ConfirmSinglePhotoUploadDialog(
            photo = pendingConfirmPhoto,
            modelConfig = modelConfig,
            activeTask = activeTask,
            onDismiss = onDismissConfirm,
            onConfirm = onConfirmUpload,
            onOpenSettings = onOpenSettings
        )
    }
}

@Composable
private fun ConfirmSinglePhotoUploadDialog(
    photo: PhotoItem,
    modelConfig: GalleryModelConfig,
    activeTask: GalleryVisionTaskEntity?,
    onDismiss: () -> Unit,
    onConfirm: (GalleryVisionGoal, String?) -> Unit,
    onOpenSettings: () -> Unit
) {
    val defaultGoal = remember(activeTask?.id) {
        activeTask?.visionGoal?.let { runCatching { GalleryVisionGoal.valueOf(it) }.getOrNull() }
            ?: GalleryVisionGoal.DESCRIBE
    }
    var selectedGoal by remember(photo.stableRef, activeTask?.id) { mutableStateOf(defaultGoal) }
    var question by remember(photo.stableRef, activeTask?.id) { mutableStateOf(activeTask?.intent.orEmpty()) }

    val hostLabel = remember(modelConfig.baseUrl) {
        runCatching { java.net.URI(modelConfig.baseUrl).host ?: modelConfig.baseUrl }.getOrDefault(modelConfig.baseUrl)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_confirm_upload"),
        title = { Text(stringResource(R.string.confirm_upload_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!modelConfig.isConfigured) {
                    Text(
                        text = stringResource(R.string.confirm_upload_model_missing),
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    Text(
                        text = stringResource(
                            R.string.confirm_upload_body,
                            selectedGoal.maxEdgePx,
                            photo.displayName,
                            hostLabel,
                            modelConfig.modelName
                        ),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = stringResource(R.string.confirm_upload_goal),
                        style = MaterialTheme.typography.labelMedium
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        GalleryVisionGoal.entries.forEach { goal ->
                            FilterChip(
                                selected = selectedGoal == goal,
                                onClick = { selectedGoal = goal },
                                label = { Text(stringResource(goalLabelRes(goal))) },
                                modifier = Modifier.paosPress().testTag("chip_goal_${goal.name}")
                            )
                        }
                    }
                    OutlinedTextField(
                        value = question,
                        onValueChange = { question = it.take(400) },
                        label = { Text(stringResource(R.string.confirm_upload_question_label)) },
                        placeholder = { Text(stringResource(R.string.confirm_upload_question_placeholder)) },
                        maxLines = 3,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("input_confirm_question")
                    )
                }
            }
        },
        confirmButton = {
            if (!modelConfig.isConfigured) {
                Button(onClick = onOpenSettings) {
                    Text(stringResource(R.string.confirm_upload_open_settings))
                }
            } else {
                Button(
                    onClick = { onConfirm(selectedGoal, question.trim().ifEmpty { null }) },
                    modifier = Modifier.paosPress().testTag("btn_confirm_upload_go")
                ) {
                    Text(stringResource(R.string.confirm_upload_btn_confirm))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.paosPress().testTag("btn_confirm_upload_cancel")) {
                Text(stringResource(R.string.confirm_upload_btn_cancel))
            }
        }
    )
}

@Composable
private fun PhotoInfoDialog(
    photo: PhotoItem,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_photo_info"),
        title = { Text(stringResource(R.string.info_sheet_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LabeledDetail(stringResource(R.string.info_filename), photo.displayName)
                LabeledDetail(stringResource(R.string.info_date), formatTimestamp(photo.dateTakenEpochMs))
                LabeledDetail(stringResource(R.string.info_dimensions), "${photo.width} × ${photo.height}")
                LabeledDetail(stringResource(R.string.info_size), formatBytes(photo.sizeBytes))
                LabeledDetail(stringResource(R.string.info_mime), photo.mimeType)
                LabeledDetail(
                    stringResource(R.string.info_source),
                    stringResource(
                        if (photo.fromPhotoPicker) R.string.info_source_picker else R.string.info_source_mediastore
                    )
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.confirm_upload_btn_cancel))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryModelSettingsScreen(
    config: GalleryModelConfig,
    isTesting: Boolean,
    testResult: GalleryConnectionTestResult?,
    onBack: () -> Unit,
    onSave: (baseUrl: String, modelName: String, timeoutSeconds: Int, apiKey: String?) -> Unit,
    onTest: (baseUrl: String, modelName: String, timeoutSeconds: Int, apiKey: String) -> Unit,
    onClearKey: () -> Unit
) {
    var baseUrl by rememberSaveable(config.baseUrl) { mutableStateOf(config.baseUrl) }
    var modelName by rememberSaveable(config.modelName) { mutableStateOf(config.modelName) }
    var apiKey by rememberSaveable { mutableStateOf("") }
    var timeoutText by rememberSaveable(config.timeoutSeconds) { mutableStateOf(config.timeoutSeconds.toString()) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.paosPress().testTag("btn_settings_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                    }
                },
                title = { Text(stringResource(R.string.settings_title)) }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Text(
                    text = stringResource(R.string.settings_privacy_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }

            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                label = { Text(stringResource(R.string.settings_base_url)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_base_url")
            )

            OutlinedTextField(
                value = modelName,
                onValueChange = { modelName = it },
                label = { Text(stringResource(R.string.settings_model_name)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_model_name")
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text(stringResource(R.string.settings_api_key)) },
                placeholder = {
                    if (config.hasApiKey) {
                        Text(stringResource(R.string.settings_api_key_saved_hint))
                    }
                },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_api_key")
            )

            OutlinedTextField(
                value = timeoutText,
                onValueChange = { timeoutText = it.filter(Char::isDigit).take(2) },
                label = { Text(stringResource(R.string.settings_timeout)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        val t = timeoutText.toIntOrNull() ?: GalleryModelConfig.DEFAULT_TIMEOUT_SECONDS
                        onSave(baseUrl, modelName, t, apiKey.takeIf { it.isNotBlank() })
                        apiKey = ""
                    },
                    modifier = Modifier.paosPress().testTag("btn_save_model_config")
                ) {
                    Text(stringResource(R.string.settings_btn_save))
                }
                OutlinedButton(
                    enabled = !isTesting,
                    onClick = {
                        val t = timeoutText.toIntOrNull() ?: GalleryModelConfig.DEFAULT_TIMEOUT_SECONDS
                        onTest(baseUrl, modelName, t, apiKey)
                    },
                    modifier = Modifier.paosPress(!isTesting).testTag("btn_test_model_config")
                ) {
                    PaosSwap(isTesting) { testing ->
                        Text(stringResource(if (testing) R.string.settings_testing else R.string.settings_btn_test))
                    }
                }
            }

            if (config.hasApiKey) {
                TextButton(
                    onClick = onClearKey,
                    modifier = Modifier.paosPress().testTag("btn_clear_api_key")
                ) {
                    Text(stringResource(R.string.settings_btn_clear_key))
                }
            }

            if (testResult != null) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (testResult.success) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosEnter()
                        .testTag("card_test_result")
                ) {
                    Text(
                        text = testResult.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (testResult.success) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        },
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun LabeledDetail(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun goalLabelRes(goal: GalleryVisionGoal): Int = when (goal) {
    GalleryVisionGoal.DESCRIBE -> R.string.goal_describe
    GalleryVisionGoal.READ -> R.string.goal_read
    GalleryVisionGoal.EXTRACT -> R.string.goal_extract
    GalleryVisionGoal.SUMMARIZE -> R.string.goal_summarize
    GalleryVisionGoal.QUESTION -> R.string.goal_question
    GalleryVisionGoal.TAGS -> R.string.goal_tags
}

private fun formatTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return "—"
    return runCatching {
        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.getDefault())
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(formatter)
    }.getOrDefault("—")
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    return when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
