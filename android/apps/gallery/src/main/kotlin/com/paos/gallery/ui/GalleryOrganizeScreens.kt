package com.paos.gallery.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.gallery.R
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.OrganizeJobState
import com.paos.gallery.model.PhotoClusterGroup
import com.paos.gallery.model.PhotoClusterTier
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.SmartPhotoCategory
import com.paos.gallery.organize.PerceptualHashAndQuality
import com.paos.locale.PaosMotion
import com.paos.locale.PaosReveal
import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import com.paos.locale.paosPress
import java.util.Locale

@Composable
fun categoryDisplayName(category: SmartPhotoCategory): String {
    val isZh = Locale.getDefault().language.startsWith("zh", ignoreCase = true)
    return if (isZh) category.zhLabel else category.enLabel
}

@Composable
fun qualityReasonText(code: String): String = when (code) {
    PerceptualHashAndQuality.REASON_BALANCED -> stringResource(R.string.quality_reason_balanced)
    PerceptualHashAndQuality.REASON_SHARPER -> stringResource(R.string.quality_reason_sharper)
    PerceptualHashAndQuality.REASON_BETTER_EXPOSURE -> stringResource(R.string.quality_reason_exposure)
    PerceptualHashAndQuality.REASON_HIGHER_RESOLUTION -> stringResource(R.string.quality_reason_resolution)
    PerceptualHashAndQuality.REASON_BLURRY -> stringResource(R.string.quality_reason_blurry)
    PerceptualHashAndQuality.REASON_OVEREXPOSED -> stringResource(R.string.quality_reason_overexposed)
    PerceptualHashAndQuality.REASON_UNDEREXPOSED -> stringResource(R.string.quality_reason_underexposed)
    PerceptualHashAndQuality.REASON_LOW_RESOLUTION -> stringResource(R.string.quality_reason_low_res)
    else -> stringResource(R.string.quality_reason_balanced)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartCategoriesScreen(
    state: GalleryUiState,
    photoRepository: PhotoSourceRepository,
    onBack: () -> Unit,
    onRunCategorize: () -> Unit,
    onSelectCategory: (SmartPhotoCategory?) -> Unit,
    onSelectUncategorized: () -> Unit,
    onOpenPhoto: (PhotoItem) -> Unit
) {
    val viewingPhotos = state.activeCategoryFilter != null || state.showingUncategorized
    val categorizedCount = (state.totalAccessibleCount - state.uncategorizedCount).coerceAtLeast(0)
    val running = state.organizeProgress.jobState == OrganizeJobState.RUNNING
    val canRun = state.localSemanticIndexEnabled && state.semanticModelInfo.isReady && !running

    Scaffold(
        modifier = Modifier.paosChange(viewingPhotos, direction = if (viewingPhotos) 1 else -1),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (viewingPhotos) onSelectCategory(null) else onBack()
                        },
                        modifier = Modifier.paosPress().testTag("btn_categories_back")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                    }
                },
                title = {
                    val title = when {
                        state.activeCategoryFilter != null -> categoryDisplayName(state.activeCategoryFilter)
                        state.showingUncategorized -> stringResource(R.string.viewer_uncategorized)
                        else -> stringResource(R.string.categories_title)
                    }
                    Text(title, fontWeight = FontWeight.SemiBold)
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (!viewingPhotos) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.categories_subtitle, categorizedCount, state.uncategorizedCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.paosChange(state.organizeProgress.jobState).testTag("text_categories_coverage")
                    )
                    PaosReveal(visible = running) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    OrganizeError(state.organizeProgress.jobState)
                    Button(
                        enabled = canRun,
                        onClick = onRunCategorize,
                        modifier = Modifier.paosPress(canRun).testTag("btn_run_categorization")
                    ) {
                        Icon(Icons.Default.Category, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.categories_btn_run))
                    }
                }

                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 152.dp),
                    contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("grid_smart_categories")
                ) {
                    items(state.categorySummaries, key = { it.category.id }) { summary ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .paosPress()
                                .clickable { onSelectCategory(summary.category) }
                                .testTag("category_card_${summary.category.id}"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                        ) {
                            Column {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(104.dp)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (summary.coverPhoto != null) {
                                        MiniPhotoThumb(summary.coverPhoto, photoRepository, Modifier.fillMaxSize())
                                    } else {
                                        Icon(
                                            Icons.Default.Category,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                        )
                                    }
                                }
                                Column(Modifier.padding(10.dp)) {
                                    Text(
                                        text = categoryDisplayName(summary.category),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${summary.photoCount}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    item(key = "uncategorized") {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .paosPress()
                                .clickable(onClick = onSelectUncategorized)
                                .testTag("category_card_uncategorized"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(158.dp)
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(Icons.Default.PhotoLibrary, contentDescription = null)
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.categories_uncategorized_card, state.uncategorizedCount),
                                    style = MaterialTheme.typography.titleSmall
                                )
                            }
                        }
                    }
                }
            } else {
                if (state.activeCategoryPhotos.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.categories_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 112.dp),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("grid_category_photos")
                    ) {
                        items(state.activeCategoryPhotos, key = { it.stableRef }) { photo ->
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .paosPress()
                                    .clickable { onOpenPhoto(photo) }
                                    .testTag("cat_photo_${photo.stableRef}")
                            ) {
                                MiniPhotoThumb(photo, photoRepository, Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SimilarPhotosSearchScreen(
    state: GalleryUiState,
    photoRepository: PhotoSourceRepository,
    onBack: () -> Unit,
    onFilterChange: (SmartPhotoCategory?, String) -> Unit,
    onOpenPhoto: (PhotoItem) -> Unit
) {
    val resp = state.similarSearchResponse
    var timeDraft by remember(state.similarFilterTimeQuery) { mutableStateOf(state.similarFilterTimeQuery) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.paosPress().testTag("btn_similar_search_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                    }
                },
                title = { Text(stringResource(R.string.similar_search_title), fontWeight = FontWeight.SemiBold) }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = timeDraft,
                    onValueChange = { timeDraft = it },
                    placeholder = { Text(stringResource(R.string.similar_search_time_hint)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = { onFilterChange(state.similarFilterCategory, timeDraft) },
                    modifier = Modifier.paosPress()
                ) {
                    Text(stringResource(R.string.gallery_menu_refresh))
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    modifier = Modifier.paosPress(),
                    selected = state.similarFilterCategory == null,
                    onClick = { onFilterChange(null, timeDraft) },
                    label = { Text(stringResource(R.string.similar_search_all_categories)) }
                )
                SmartPhotoCategory.entries.forEach { cat ->
                    FilterChip(
                        modifier = Modifier.paosPress(),
                        selected = state.similarFilterCategory == cat,
                        onClick = { onFilterChange(cat, timeDraft) },
                        label = { Text(categoryDisplayName(cat)) }
                    )
                }
            }

            if (state.isSearchingSimilar) {
                Box(Modifier.fillMaxWidth().padding(24.dp).paosEnter(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.similar_search_loading))
                    }
                }
            } else if (!state.similarSearchError.isNullOrBlank()) {
                Text(
                    text = state.similarSearchError,
                    modifier = Modifier.paosEnter(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            } else if (resp != null) {
                Text(
                    text = stringResource(
                        R.string.similar_search_coverage,
                        resp.indexedAccessiblePhotos,
                        resp.totalAccessiblePhotos,
                        resp.unindexedAccessiblePhotos,
                        resp.searchLatencyMs
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("text_similar_coverage")
                )
                if (resp.referenceWasEncodedOnDemand) {
                    Text(
                        text = stringResource(R.string.similar_search_encoded_once),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (resp.hits.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.similar_search_no_matches),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.paosEnter().testTag("text_similar_no_matches")
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 112.dp),
                        contentPadding = PaddingValues(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .paosEnter()
                            .testTag("grid_similar_results")
                    ) {
                        items(resp.hits, key = { it.photo.stableRef }) { hit ->
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .paosPress()
                                    .clickable { onOpenPhoto(hit.photo) }
                                    .testTag("similar_hit_${hit.photo.stableRef}")
                            ) {
                                MiniPhotoThumb(hit.photo, photoRepository, Modifier.fillMaxSize())
                                Surface(
                                    color = Color.Black.copy(alpha = 0.65f),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(5.dp)
                                ) {
                                    Text(
                                        text = "${(hit.similarityScore * 100).toInt()}%",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClusterGroupsScreen(
    cleanupMode: Boolean,
    state: GalleryUiState,
    photoRepository: PhotoSourceRepository,
    onBack: () -> Unit,
    onStartScan: (Boolean) -> Unit,
    onPauseScan: () -> Unit,
    onResumeScan: () -> Unit,
    onCancelScan: () -> Unit,
    onClearClusters: () -> Unit,
    onSelectBestPhoto: (groupId: String, stableRef: String) -> Unit,
    onOpenPhoto: (PhotoItem) -> Unit
) {
    val groups = if (cleanupMode) state.duplicateGroups else state.similarOnlyGroups
    val prog = state.organizeProgress
    val isRunning = prog.jobState == OrganizeJobState.RUNNING
    val isPaused = prog.jobState == OrganizeJobState.PAUSED
    val canStart = state.localSemanticIndexEnabled && state.totalAccessibleCount > 1

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.paosPress().testTag("btn_cluster_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                    }
                },
                title = {
                    Text(
                        stringResource(if (cleanupMode) R.string.cleanup_title else R.string.similar_groups_title),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (cleanupMode) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Text(
                        text = stringResource(
                            R.string.cleanup_privacy_note,
                            formatSizeCompact(state.totalReclaimableBytes),
                            state.duplicateGroups.size
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .padding(12.dp)
                            .testTag("text_cleanup_summary")
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.organize_quality_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isRunning || isPaused) {
                Column(
                    modifier = Modifier.paosChange(prog.jobState),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = stringResource(R.string.organize_progress, prog.jobState.name, prog.stage, prog.processed, prog.total),
                        style = MaterialTheme.typography.labelMedium
                    )
                    if (prog.total > 0) {
                        val progress = PaosMotion.progress(prog.processed.toFloat() / prog.total)
                        LinearProgressIndicator(
                            progress = { progress.value },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }

            OrganizeError(state.organizeProgress.jobState)
            Row(
                modifier = Modifier.paosChange(prog.jobState),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when {
                    isRunning -> {
                        OutlinedButton(onClick = onPauseScan, modifier = Modifier.paosPress()) { Text(stringResource(R.string.semantic_btn_pause)) }
                        OutlinedButton(onClick = onCancelScan, modifier = Modifier.paosPress()) { Text(stringResource(R.string.semantic_btn_cancel)) }
                    }
                    isPaused -> {
                        Button(onClick = onResumeScan, modifier = Modifier.paosPress()) { Text(stringResource(R.string.semantic_btn_resume)) }
                        OutlinedButton(onClick = onCancelScan, modifier = Modifier.paosPress()) { Text(stringResource(R.string.semantic_btn_cancel)) }
                    }
                    else -> {
                        Button(
                            enabled = canStart,
                            onClick = { onStartScan(false) },
                            modifier = Modifier.paosPress(canStart).testTag("btn_start_organize_scan")
                        ) {
                            Icon(
                                if (cleanupMode) Icons.Default.CleaningServices else Icons.Default.Collections,
                                null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.organize_btn_scan))
                        }
                        OutlinedButton(
                            enabled = canStart,
                            onClick = { onStartScan(true) },
                            modifier = Modifier.paosPress(canStart)
                        ) {
                            Text(stringResource(R.string.organize_btn_rebuild))
                        }
                        if (state.clusterGroups.isNotEmpty()) {
                            TextButton(onClick = onClearClusters, modifier = Modifier.paosPress()) {
                                Text(stringResource(R.string.organize_btn_clear))
                            }
                        }
                    }
                }
            }

            if (groups.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(if (cleanupMode) R.string.organize_empty_cleanup else R.string.organize_empty_similar),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("text_cluster_empty")
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("list_cluster_groups")
                ) {
                    items(groups, key = { it.groupId }) { group ->
                        ClusterGroupCard(
                            group = group,
                            photoRepository = photoRepository,
                            onSelectBest = { ref -> onSelectBestPhoto(group.groupId, ref) },
                            onOpenPhoto = onOpenPhoto
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OrganizeError(jobState: OrganizeJobState) {
    if (jobState == OrganizeJobState.ERROR) {
        Text(
            text = stringResource(R.string.organize_error),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.paosEnter()
        )
    }
}

@Composable
private fun ClusterGroupCard(
    group: PhotoClusterGroup,
    photoRepository: PhotoSourceRepository,
    onSelectBest: (String) -> Unit,
    onOpenPhoto: (PhotoItem) -> Unit
) {
    val tierLabel = when (group.tier) {
        PhotoClusterTier.EXACT_DUPLICATE -> stringResource(R.string.organize_tier_exact)
        PhotoClusterTier.NEAR_DUPLICATE -> stringResource(R.string.organize_tier_near)
        PhotoClusterTier.BURST_SAME_SCENE -> stringResource(R.string.organize_tier_burst)
        PhotoClusterTier.SEMANTIC_SIMILAR -> stringResource(R.string.organize_tier_semantic)
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("cluster_card_${group.groupId}")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = tierLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(
                text = if (group.isDuplicateTier) {
                    stringResource(R.string.organize_group_meta, group.members.size, formatSizeCompact(group.reclaimableBytes))
                } else {
                    stringResource(R.string.organize_group_meta_no_savings, group.members.size)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(group.members, key = { it.stableRef }) { member ->
                    val photo = member.photo ?: return@items
                    val isActiveBest = member.stableRef == group.activeBestRef
                    Column(
                        modifier = Modifier.width(124.dp).paosChange(isActiveBest),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(124.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .then(
                                    if (isActiveBest) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp))
                                    else Modifier
                                )
                                .paosPress()
                                .clickable { onOpenPhoto(photo) }
                        ) {
                            MiniPhotoThumb(photo, photoRepository, Modifier.fillMaxSize())
                            if (isActiveBest) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primary,
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Default.Star, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(12.dp))
                                        Spacer(Modifier.width(2.dp))
                                        Text(
                                            text = stringResource(
                                                if (member.isUserSelectedBest) R.string.organize_user_best_badge else R.string.organize_best_badge
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimary
                                        )
                                    }
                                }
                            }
                        }
                        Text(
                            text = qualityReasonText(member.qualityReasonCode),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (!isActiveBest) {
                            TextButton(
                                onClick = { onSelectBest(member.stableRef) },
                                modifier = Modifier.paosPress(),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                            ) {
                                Text(stringResource(R.string.organize_btn_set_best), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EditCategoriesDialog(
    selectedCategories: Set<SmartPhotoCategory>,
    onToggleCategory: (SmartPhotoCategory, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_edit_categories"),
        title = { Text(stringResource(R.string.categories_edit_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.categories_edit_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SmartPhotoCategory.entries.forEach { cat ->
                        val active = cat in selectedCategories
                        FilterChip(
                            selected = active,
                            onClick = { onToggleCategory(cat, !active) },
                            label = { Text(categoryDisplayName(cat)) },
                            modifier = Modifier.paosPress().testTag("chip_edit_cat_${cat.id}")
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text(stringResource(R.string.categories_done)) }
        }
    )
}

@Composable
private fun MiniPhotoThumb(
    photo: PhotoItem,
    photoRepository: PhotoSourceRepository,
    modifier: Modifier = Modifier
) {
    var bmp by remember(photo.stableRef, photo.versionFingerprint) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(photo.stableRef, photo.versionFingerprint) {
        bmp = photoRepository.loadThumbnail(photo, maxEdgePx = 320)
    }
    val current = bmp
    if (current != null && !current.isRecycled) {
        Image(
            bitmap = current.asImageBitmap(),
            contentDescription = photo.displayName,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.PhotoLibrary,
                contentDescription = photo.displayName,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            )
        }
    }
}

private fun formatSizeCompact(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    return when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
