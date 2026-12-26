package com.paos.gallery.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.gallery.R
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.GalleryModelConfig
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.MultiPhotoConfirmMode
import com.paos.gallery.model.MultiPhotoItemState
import com.paos.gallery.model.MultiPhotoItemStatus
import com.paos.gallery.model.MultiPhotoSessionState
import com.paos.locale.PaosSwap
import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import com.paos.locale.paosPress

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MultiPhotoVisionScreen(
    session: MultiPhotoSessionState,
    modelConfig: GalleryModelConfig,
    photoRepository: PhotoSourceRepository,
    onBack: () -> Unit,
    onMoveItem: (Int, Int) -> Unit,
    onRemoveItem: (String) -> Unit,
    onGoalChange: (GalleryVisionGoal) -> Unit,
    onQuestionChange: (String) -> Unit,
    onRequestConfirmUpload: (mode: MultiPhotoConfirmMode, reanalyzeSingleRef: String?) -> Unit,
    onDismissConfirmUpload: () -> Unit,
    onConfirmRun: (retryFailedOnly: Boolean, reanalyzeSingleRef: String?) -> Unit,
    onCancelRun: () -> Unit,
    onOpenPhotoByOpaqueId: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onReturnToPhoneAgent: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.paosPress().testTag("btn_multi_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                    }
                },
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.multi_vision_title),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.multi_vision_subtitle, session.items.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Privacy & ordering explanation
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.multi_vision_order_hint),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (session.allowCrossAppWritesRequested) {
                        Text(
                            text = stringResource(R.string.multi_vision_cross_app_notice),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Duplicate pre-screen warning (non-destructive)
            session.duplicateWarning?.takeIf { it.hasDuplicates }?.let { warn ->
                val groupsText = warn.duplicatePageGroups.joinToString("; ") { grp ->
                    grp.joinToString(", ") { "#$it" }
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosChange(groupsText)
                        .testTag("card_multi_duplicate_warning")
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Warning, contentDescription = null)
                        Text(
                            text = stringResource(R.string.multi_vision_duplicate_warning, groupsText),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // Ordered photo cards with Up / Down / Remove / Per-photo Re-analyze
            session.items.forEachIndexed { index, item ->
                // Keep each thumbnail and its load effect with the photo across reordering.
                key(item.photo.stableRef) {
                    MultiPhotoItemRow(
                        item = item,
                        canMoveUp = !session.isRunning && index > 0,
                        canMoveDown = !session.isRunning && index < session.items.lastIndex,
                        canRemove = !session.isRunning && session.items.size > 1,
                        canReanalyzeSingle = !session.isRunning && item.status == MultiPhotoItemStatus.COMPLETED,
                        photoRepository = photoRepository,
                        onMoveUp = { onMoveItem(index, index - 1) },
                        onMoveDown = { onMoveItem(index, index + 1) },
                        onRemove = { onRemoveItem(item.photo.stableRef) },
                        onOpen = { onOpenPhotoByOpaqueId(item.opaquePhotoId) },
                        onReanalyzeSingle = { onRequestConfirmUpload(MultiPhotoConfirmMode.REANALYZE_SINGLE, item.photo.stableRef) }
                    )
                }
            }

            // Goal picker
            Text(
                text = stringResource(R.string.confirm_upload_goal),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                GalleryVisionGoal.entries.forEach { goal ->
                    FilterChip(
                        selected = session.goal == goal,
                        modifier = Modifier.paosPress(!session.isRunning),
                        enabled = !session.isRunning,
                        onClick = { onGoalChange(goal) },
                        label = { Text(goalLabelRes(goal)) }
                    )
                }
            }

            // Optional question / focus
            OutlinedTextField(
                value = session.userQuestion,
                onValueChange = onQuestionChange,
                enabled = !session.isRunning,
                label = { Text(stringResource(R.string.confirm_upload_question_label)) },
                placeholder = { Text(stringResource(R.string.multi_vision_question_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 3
            )

            // Progress bar & Cancel
            if (session.isRunning) {
                Column(
                    modifier = Modifier.paosEnter(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(
                                R.string.multi_vision_progress,
                                session.completedCount,
                                session.items.size,
                                session.stageLabel
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedButton(
                            onClick = onCancelRun,
                            modifier = Modifier.paosPress().testTag("btn_multi_cancel")
                        ) {
                            Text(stringResource(R.string.viewer_cancel_analysis))
                        }
                    }
                }
            } else {
                // Action buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (session.canRetryFailedOnly) {
                        Button(
                            onClick = { onRequestConfirmUpload(MultiPhotoConfirmMode.RETRY_FAILED_ONLY, null) },
                            modifier = Modifier
                                .weight(1f)
                                .paosPress()
                                .testTag("btn_multi_retry_failed")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.multi_vision_btn_retry_failed, session.failedCount))
                        }
                    } else {
                        Button(
                            onClick = { onRequestConfirmUpload(MultiPhotoConfirmMode.FULL_RUN, null) },
                            modifier = Modifier
                                .weight(1f)
                                .paosPress()
                                .testTag("btn_multi_analyze")
                        ) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.multi_vision_btn_start, session.items.size))
                        }
                    }
                }
            }

            // Error display
            session.errorMessage?.let { err ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth().paosEnter()
                ) {
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // Merged Multi-Photo Result Card
            session.result?.let { result ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosEnter()
                        .testTag("card_multi_result")
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = stringResource(R.string.multi_vision_result_title, result.sources.size, result.strategy.name),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(text = result.description, style = MaterialTheme.typography.bodyMedium)

                        if (result.conflicts.isNotEmpty()) {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("card_multi_conflicts")
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = stringResource(R.string.multi_vision_conflicts_title),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    result.conflicts.forEach { c ->
                                        Text(
                                            text = "• $c",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                }
                            }
                        }

                        if (result.uncertainty.isNotBlank()) {
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(
                                        text = stringResource(R.string.analysis_uncertainty_label),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(text = result.uncertainty, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }

                        if (result.fields.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.analysis_fields_label),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            result.fields.forEach { f ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val detail = listOfNotNull(f.date, f.time, f.end?.let { "-$it" }, f.location, f.due?.let { "due $it" })
                                        .joinToString(" ")
                                    Text(
                                        text = "• ${f.item}" + if (detail.isNotEmpty()) " ($detail)" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (f.sourcePhotoIndex != null && f.sourceOpaqueId != null) {
                                        AssistChip(
                                            onClick = { onOpenPhotoByOpaqueId(f.sourceOpaqueId) },
                                            modifier = Modifier.paosPress(),
                                            label = { Text(stringResource(R.string.multi_vision_source_chip, f.sourcePhotoIndex)) }
                                        )
                                    }
                                }
                            }
                        }

                        if (result.ocrText.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.analysis_ocr_label),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(text = result.ocrText, style = MaterialTheme.typography.bodySmall)
                        }

                        val kb = (result.telemetry.uploadedBytes / 1024L).coerceAtLeast(0L)
                        Text(
                            text = stringResource(
                                R.string.multi_vision_telemetry_footer,
                                result.telemetry.totalLatencyMs,
                                kb,
                                result.telemetry.modelCallCount,
                                result.telemetry.totalTokens,
                                result.telemetry.reusedCompletedPhotos
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (session.handoffCommitted) {
                            Button(
                                onClick = onReturnToPhoneAgent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .paosPress()
                                    .testTag("btn_multi_return_agent")
                            ) {
                                Text(stringResource(R.string.handoff_btn_return))
                            }
                        }
                    }
                }
            }
        }
    }

    // Explicit Multi-Photo Upload Confirmation Dialog
    if (session.pendingUploadConfirmation) {
        if (!modelConfig.isConfigured) {
            AlertDialog(
                onDismissRequest = onDismissConfirmUpload,
                title = { Text(stringResource(R.string.multi_vision_confirm_title, session.items.size)) },
                text = { Text(stringResource(R.string.confirm_upload_model_missing)) },
                confirmButton = {
                    Button(onClick = {
                        onDismissConfirmUpload()
                        onOpenSettings()
                    }) {
                        Text(stringResource(R.string.confirm_upload_open_settings))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissConfirmUpload) {
                        Text(stringResource(R.string.confirm_upload_btn_cancel))
                    }
                }
            )
        } else {
            val uploadCount = session.pendingUploadCount.coerceAtLeast(1)
            val estKb = (session.estimatedUploadBytes / 1024L).coerceAtLeast(1L)
            val confirmTitle = when (session.pendingConfirmMode) {
                MultiPhotoConfirmMode.RETRY_FAILED_ONLY ->
                    stringResource(R.string.multi_vision_confirm_retry_title, uploadCount)
                MultiPhotoConfirmMode.REANALYZE_SINGLE ->
                    stringResource(R.string.multi_vision_confirm_reanalyze_title)
                MultiPhotoConfirmMode.FULL_RUN ->
                    stringResource(R.string.multi_vision_confirm_title, uploadCount)
            }
            AlertDialog(
                onDismissRequest = onDismissConfirmUpload,
                title = { Text(confirmTitle) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(
                                R.string.multi_vision_confirm_body,
                                uploadCount,
                                estKb,
                                modelConfig.modelName,
                                modelConfig.baseUrl
                            ),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (session.allowCrossAppWritesRequested) {
                            Text(
                                text = stringResource(R.string.multi_vision_confirm_cross_app_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            when (session.pendingConfirmMode) {
                                MultiPhotoConfirmMode.RETRY_FAILED_ONLY -> onConfirmRun(true, null)
                                MultiPhotoConfirmMode.REANALYZE_SINGLE -> onConfirmRun(false, session.pendingReanalyzeRef)
                                MultiPhotoConfirmMode.FULL_RUN -> onConfirmRun(false, null)
                            }
                        },
                        modifier = Modifier.paosPress().testTag("btn_multi_confirm_upload")
                    ) {
                        Text(stringResource(R.string.confirm_upload_btn_confirm))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissConfirmUpload) {
                        Text(stringResource(R.string.confirm_upload_btn_cancel))
                    }
                }
            )
        }
    }
}

@Composable
private fun MultiPhotoItemRow(
    item: MultiPhotoItemState,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    canRemove: Boolean,
    canReanalyzeSingle: Boolean,
    photoRepository: PhotoSourceRepository,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
    onOpen: () -> Unit,
    onReanalyzeSingle: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth().paosChange(item.pageOrder)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .paosPress()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(onClick = onOpen),
                contentAlignment = Alignment.Center
            ) {
                var bmp by remember(item.photo.stableRef, item.photo.versionFingerprint) {
                    mutableStateOf<Bitmap?>(null)
                }
                LaunchedEffect(item.photo.stableRef, item.photo.versionFingerprint) {
                    bmp = photoRepository.loadThumbnail(item.photo, 160)
                }
                val img = bmp
                if (img != null && !img.isRecycled) {
                    Image(
                        bitmap = img.asImageBitmap(),
                        contentDescription = item.photo.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "#${item.pageOrder} · ${item.photo.displayName}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                PaosSwap(item.status) { status ->
                    val statusLabel = when (status) {
                        MultiPhotoItemStatus.PENDING -> stringResource(R.string.multi_status_pending)
                        MultiPhotoItemStatus.UPLOADING -> stringResource(R.string.multi_status_uploading)
                        MultiPhotoItemStatus.COMPLETED -> stringResource(R.string.multi_status_completed, item.perPhotoVersion.coerceAtLeast(1))
                        MultiPhotoItemStatus.FAILED -> stringResource(R.string.multi_status_failed)
                        MultiPhotoItemStatus.STALE -> stringResource(R.string.multi_status_stale)
                    }
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (status == MultiPhotoItemStatus.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                item.errorMessage?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (canReanalyzeSingle) {
                    IconButton(onClick = onReanalyzeSingle, modifier = Modifier.paosPress()) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.viewer_reanalyze))
                    }
                }
                IconButton(enabled = canMoveUp, onClick = onMoveUp, modifier = Modifier.paosPress(canMoveUp)) {
                    Icon(Icons.Default.ArrowUpward, contentDescription = null)
                }
                IconButton(enabled = canMoveDown, onClick = onMoveDown, modifier = Modifier.paosPress(canMoveDown)) {
                    Icon(Icons.Default.ArrowDownward, contentDescription = null)
                }
                IconButton(enabled = canRemove, onClick = onRemove, modifier = Modifier.paosPress(canRemove)) {
                    Icon(Icons.Default.Close, contentDescription = null)
                }
            }
        }
    }
}

@Composable
private fun goalLabelRes(goal: GalleryVisionGoal): String = when (goal) {
    GalleryVisionGoal.DESCRIBE -> stringResource(R.string.goal_describe)
    GalleryVisionGoal.READ -> stringResource(R.string.goal_read)
    GalleryVisionGoal.EXTRACT -> stringResource(R.string.goal_extract)
    GalleryVisionGoal.SUMMARIZE -> stringResource(R.string.goal_summarize)
    GalleryVisionGoal.QUESTION -> stringResource(R.string.goal_question)
    GalleryVisionGoal.TAGS -> stringResource(R.string.goal_tags)
}
