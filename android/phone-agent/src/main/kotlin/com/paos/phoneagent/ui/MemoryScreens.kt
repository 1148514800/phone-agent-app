package com.paos.phoneagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.locale.AppLocaleManager
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryConflictResolution
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryGrant
import com.paos.memory.MemoryGrantScope
import com.paos.memory.MemoryLifecycleManager
import com.paos.memory.MemorySourceType
import com.paos.memory.MemoryStatus
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.R
import com.paos.phoneagent.memory.MemorySettingsStore
import com.paos.phoneagent.memory.RoomMemoryRepository
import com.paos.phoneagent.security.ModelConfigState
import com.paos.phoneagent.session.MemoryCloudEgressDecision
import com.paos.phoneagent.session.PendingMemoryCandidateUi
import com.paos.phoneagent.session.PendingMemoryEgressUi
import com.paos.phoneagent.session.UsedMemoryUiRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryManagementScreen(
    memoryRepository: RoomMemoryRepository,
    memoryManager: MemoryLifecycleManager,
    memorySettingsStore: MemorySettingsStore,
    modelState: ModelConfigState,
    onBack: () -> Unit,
    embeddedInTab: Boolean = false,
    openCreateTrigger: Int = 0
) {
    val entries by memoryRepository.observeAllEntries().collectAsState(initial = emptyList())
    val grants by memoryRepository.observeAllGrants().collectAsState(initial = emptyList())
    val memoryEnabled by memorySettingsStore.memoryEnabled.collectAsState()
    val cryptoError by memoryRepository.lastCryptoError.collectAsState()
    val scope = rememberCoroutineScope()

    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<MemoryCategory?>(null) }
    var showCreateEditor by remember { mutableStateOf(false) }
    var editingEntry by remember { mutableStateOf<MemoryEntry?>(null) }
    var detailEntryId by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(openCreateTrigger) {
        if (openCreateTrigger > 0) {
            showCreateEditor = true
        }
    }

    val now = System.currentTimeMillis()
    val activeCount = entries.count { it.isActiveAt(now) }
    val filteredEntries = remember(entries, searchQuery, selectedCategory) {
        val q = searchQuery.trim().lowercase()
        entries.filter { entry ->
            val catOk = selectedCategory == null || entry.category == selectedCategory
            val qOk = q.isEmpty() ||
                entry.subject.lowercase().contains(q) ||
                entry.content.lowercase().contains(q) ||
                entry.tags.any { it.lowercase().contains(q) }
            catOk && qOk
        }
    }
    val detailEntry = detailEntryId?.let { id -> entries.firstOrNull { it.memoryId == id } }

    val bodyContent: @Composable (Modifier) -> Unit = { containerMod ->
        LazyColumn(
            modifier = containerMod
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 16.dp)
                .testTag("screen_memory"),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item { Spacer(Modifier.height(4.dp)) }

            // Global Memory Toggle & Stats Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.memory_global_switch_label),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = stringResource(R.string.memory_stats_active, activeCount, entries.size),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.testTag("txt_memory_stats")
                                )
                            }
                            Switch(
                                checked = memoryEnabled,
                                onCheckedChange = { memorySettingsStore.setMemoryEnabled(it) },
                                modifier = Modifier.testTag("switch_memory_global")
                            )
                        }
                        Text(
                            text = stringResource(R.string.memory_global_switch_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (!cryptoError.isNullOrBlank() || !actionError.isNullOrBlank()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth().testTag("card_memory_error"),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF2F2))
                    ) {
                        Text(
                            text = actionError ?: cryptoError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF991B1B),
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }

            // Search box
            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(stringResource(R.string.memory_search_placeholder)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_memory_search")
                )
            }

            // Category filter chips with live counts
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = selectedCategory == null,
                        onClick = { selectedCategory = null },
                        label = {
                            Text("${stringResource(R.string.memory_filter_all)} (${entries.size})")
                        },
                        modifier = Modifier.testTag("chip_mem_cat_all")
                    )
                    MemoryCategory.entries.forEach { cat ->
                        val catCount = entries.count { it.category == cat }
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = cat },
                            label = {
                                Text("${localizedMemoryCategory(cat)} ($catCount)")
                            },
                            modifier = Modifier.testTag("chip_mem_cat_${cat.name.lowercase()}")
                        )
                    }
                }
            }

            if (filteredEntries.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth().testTag("card_memory_empty"),
                        colors = CardDefaults.cardColors(containerColor = Color.White)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.memory_empty_state),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = { showCreateEditor = true },
                                modifier = Modifier.testTag("btn_memory_empty_create")
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.memory_btn_new))
                            }
                        }
                    }
                }
            } else {
                items(filteredEntries, key = { it.memoryId }) { entry ->
                    val fgCloudGrantCount = grants.count { g ->
                        g.memoryId == entry.memoryId &&
                            g.enabled &&
                            g.scope == MemoryGrantScope.FOREGROUND_CLOUD &&
                            g.memoryRevision == entry.revision
                    }
                    val bgGrantCount = grants.count { g ->
                        g.memoryId == entry.memoryId &&
                            g.enabled &&
                            g.scope == MemoryGrantScope.BACKGROUND_TASK &&
                            g.memoryRevision == entry.revision
                    }
                    MemoryListCard(
                        entry = entry,
                        fgCloudGrantCount = fgCloudGrantCount,
                        bgGrantCount = bgGrantCount,
                        onClick = { detailEntryId = entry.memoryId }
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    if (embeddedInTab) {
        bodyContent(Modifier)
    } else {
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onBack, modifier = Modifier.testTag("btn_memory_back")) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.action_close)
                            )
                        }
                    },
                    title = {
                        Text(
                            text = stringResource(R.string.memory_screen_title),
                            fontWeight = FontWeight.Bold
                        )
                    },
                    actions = {
                        IconButton(
                            onClick = { showCreateEditor = true },
                            modifier = Modifier.testTag("btn_new_memory")
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = stringResource(R.string.memory_btn_new)
                            )
                        }
                    }
                )
            }
        ) { innerPadding ->
            bodyContent(Modifier.padding(innerPadding))
        }
    }

    if (showCreateEditor) {
        MemoryEditorDialog(
            initialEntry = null,
            onSave = { category, subject, content, tags ->
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        memoryManager.createMemory(
                            category = category,
                            subject = subject,
                            content = content,
                            tags = tags
                        )
                    }
                    if (res.isSuccess) {
                        actionError = null
                        showCreateEditor = false
                    } else {
                        actionError = res.exceptionOrNull()?.message
                    }
                }
            },
            onDismiss = { showCreateEditor = false }
        )
    }

    val editTarget = editingEntry
    if (editTarget != null) {
        MemoryEditorDialog(
            initialEntry = editTarget,
            onSave = { category, subject, content, tags ->
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        memoryManager.updateMemory(
                            memoryId = editTarget.memoryId,
                            expectedRevision = editTarget.revision,
                            category = category,
                            subject = subject,
                            content = content,
                            tags = tags
                        )
                    }
                    if (res.isSuccess) {
                        actionError = null
                        editingEntry = null
                    } else {
                        actionError = res.exceptionOrNull()?.message
                    }
                }
            },
            onDismiss = { editingEntry = null }
        )
    }

    if (detailEntry != null) {
        val memContext = LocalContext.current
        val paosApp = memContext.applicationContext as? PhoneAgentApplication
        val entryGrants = grants.filter { it.memoryId == detailEntry.memoryId }
        MemoryDetailDialog(
            entry = detailEntry,
            grants = entryGrants,
            modelState = modelState,
            onToggleCloudGrant = { enabled ->
                val fp = modelState.config?.computeFingerprint() ?: return@MemoryDetailDialog
                scope.launch {
                    withContext(Dispatchers.IO) {
                        if (paosApp != null) {
                            paosApp.userSetMemoryCloudAccess(detailEntry.memoryId, fp, enabled)
                        } else if (enabled) {
                            memoryManager.grantForegroundCloudAccess(detailEntry.memoryId, fp)
                        } else {
                            memoryManager.revokeForegroundGrant(detailEntry.memoryId, fp)
                        }
                    }
                }
            },
            onRevokeAllGrants = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        paosApp?.autonomousGrantLedger?.recordUserMemoryCloudRevoked(detailEntry.memoryId)
                        memoryManager.revokeAllGrantsForMemory(detailEntry.memoryId)
                    }
                }
            },
            onToggleEnabled = { enable ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        memoryManager.setMemoryStatus(
                            detailEntry.memoryId,
                            if (enable) MemoryStatus.ACTIVE else MemoryStatus.DISABLED
                        )
                    }
                }
            },
            onEdit = {
                editingEntry = detailEntry
            },
            onDelete = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        memoryManager.deleteMemory(detailEntry.memoryId)
                    }
                    detailEntryId = null
                }
            },
            onDismiss = { detailEntryId = null }
        )
    }
}

@Composable
private fun MemoryListCard(
    entry: MemoryEntry,
    fgCloudGrantCount: Int,
    bgGrantCount: Int,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("card_memory_${entry.memoryId}"),
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = paosInfoContainerColor(), shape = RoundedCornerShape(6.dp)) {
                        Text(
                            text = localizedMemoryCategory(entry.category),
                            style = MaterialTheme.typography.labelSmall,
                            color = paosInfoContentColor(),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Surface(
                        color = if (entry.status == MemoryStatus.ACTIVE) paosSuccessContainerColor() else paosSubtleContainerColor(),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = localizedMemoryStatus(entry.status),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (entry.status == MemoryStatus.ACTIVE) paosSuccessContentColor() else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Surface(
                        color = if (fgCloudGrantCount > 0) paosWarningContainerColor() else paosSubtleContainerColor(),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = stringResource(
                                if (fgCloudGrantCount > 0) R.string.memory_scope_cloud_authorized else R.string.memory_scope_local_only
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (fgCloudGrantCount > 0) paosWarningContentColor() else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                if (!LocalSimpleMode.current) {
                    Text(
                        text = "r${entry.revision}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Text(
                text = entry.subject,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = entry.content,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            if (entry.tags.isNotEmpty() || bgGrantCount > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = entry.tags.joinToString(" • ") { "#$it" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (bgGrantCount > 0) {
                        Text(
                            text = stringResource(R.string.memory_detail_bg_grants_title, bgGrantCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryEditorDialog(
    initialEntry: MemoryEntry?,
    onSave: (MemoryCategory, String, String, List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    var category by remember(initialEntry) { mutableStateOf(initialEntry?.category ?: MemoryCategory.PREFERENCE) }
    var subject by remember(initialEntry) { mutableStateOf(initialEntry?.subject ?: "") }
    var content by remember(initialEntry) { mutableStateOf(initialEntry?.content ?: "") }
    var tagsInput by remember(initialEntry) { mutableStateOf(initialEntry?.tags?.joinToString(", ") ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_memory_editor"),
        title = {
            Text(
                text = stringResource(
                    if (initialEntry == null) R.string.memory_editor_title_new else R.string.memory_editor_title_edit
                ),
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.memory_field_category),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MemoryCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(localizedMemoryCategory(cat)) }
                        )
                    }
                }
                OutlinedTextField(
                    value = subject,
                    onValueChange = { subject = it },
                    label = { Text(stringResource(R.string.memory_field_subject)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_memory_subject")
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text(stringResource(R.string.memory_field_content)) },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().testTag("input_memory_content")
                )
                OutlinedTextField(
                    value = tagsInput,
                    onValueChange = { tagsInput = it },
                    label = { Text(stringResource(R.string.memory_field_tags)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_memory_tags")
                )
                Text(
                    text = stringResource(R.string.memory_secret_policy_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF92400E)
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val tags = tagsInput.split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
                    onSave(category, subject, content, tags)
                },
                enabled = subject.isNotBlank() && content.isNotBlank(),
                modifier = Modifier.testTag("btn_memory_save")
            ) {
                Text(stringResource(R.string.memory_btn_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun MemoryDetailDialog(
    entry: MemoryEntry,
    grants: List<MemoryGrant>,
    modelState: ModelConfigState,
    onToggleCloudGrant: (Boolean) -> Unit,
    onRevokeAllGrants: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val providerCfg = modelState.config
    val providerFp = providerCfg?.computeFingerprint()
    val hasForegroundGrant = providerFp != null && grants.any { g ->
        g.enabled &&
            g.scope == MemoryGrantScope.FOREGROUND_CLOUD &&
            g.memoryRevision == entry.revision &&
            g.providerFingerprint == providerFp
    }
    val bgGrantCount = grants.count { g ->
        g.enabled && g.scope == MemoryGrantScope.BACKGROUND_TASK && g.memoryRevision == entry.revision
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_memory_detail"),
        title = {
            Text(stringResource(R.string.memory_detail_title), fontWeight = FontWeight.Bold)
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(entry.subject, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(entry.content, style = MaterialTheme.typography.bodyMedium)
                if (entry.tags.isNotEmpty()) {
                    Text(
                        text = entry.tags.joinToString(" • ") { "#$it" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                HorizontalDivider()
                Text(
                    text = stringResource(R.string.memory_detail_source, localizedMemorySource(entry.sourceType)),
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    text = stringResource(R.string.memory_detail_revision, entry.revision),
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    text = stringResource(
                        R.string.memory_detail_created,
                        AppLocaleManager.formatIsoTimestamp(Instant.ofEpochMilli(entry.createdAtEpochMs).toString(), context)
                    ),
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    text = stringResource(
                        R.string.memory_detail_updated,
                        AppLocaleManager.formatIsoTimestamp(Instant.ofEpochMilli(entry.updatedAtEpochMs).toString(), context)
                    ),
                    style = MaterialTheme.typography.labelSmall
                )
                HorizontalDivider()
                Text(
                    text = stringResource(R.string.memory_detail_cloud_grant_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                if (providerCfg != null && entry.status == MemoryStatus.ACTIVE) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.memory_detail_cloud_grant_allow, providerCfg.providerName),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = hasForegroundGrant,
                            onCheckedChange = onToggleCloudGrant,
                            modifier = Modifier.testTag("switch_memory_cloud_grant")
                        )
                    }
                    Text(
                        text = stringResource(R.string.memory_detail_cloud_grant_hint, entry.revision),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        text = stringResource(R.string.memory_detail_cloud_grant_unconfigured),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = stringResource(R.string.memory_detail_bg_grants_title, bgGrantCount),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = stringResource(R.string.memory_detail_bg_grants_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (grants.isNotEmpty()) {
                    OutlinedButton(
                        onClick = onRevokeAllGrants,
                        modifier = Modifier.testTag("btn_memory_revoke_all")
                    ) {
                        Text(stringResource(R.string.memory_detail_revoke_all))
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(
                    onClick = { onToggleEnabled(entry.status != MemoryStatus.ACTIVE) },
                    modifier = Modifier.testTag("btn_memory_toggle_status")
                ) {
                    Text(
                        stringResource(
                            if (entry.status == MemoryStatus.ACTIVE) R.string.memory_btn_disable else R.string.memory_btn_enable
                        )
                    )
                }
                TextButton(
                    onClick = onEdit,
                    modifier = Modifier.testTag("btn_memory_edit")
                ) {
                    Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.memory_btn_edit))
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onDelete,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFB91C1C)),
                    modifier = Modifier.testTag("btn_memory_delete")
                ) {
                    Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.memory_btn_delete))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_close))
                }
            }
        }
    )
}

/**
 * Lightweight expandable memory-usage badge rendered inside Chat ONLY when real authorized memories
 * participated in generating that assistant response (Phase 3.6 Section 12.3).
 */
@Composable
fun UsedMemoriesInlineCard(
    usedMemories: List<UsedMemoryUiRef>
) {
    if (usedMemories.isEmpty()) return
    var expanded by remember(usedMemories) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth(0.92f)
            .padding(bottom = 4.dp)
            .background(Color(0xFFF0FDF4), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("card_used_memories"),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .testTag("btn_toggle_used_memories"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    Icons.Default.Bookmark,
                    contentDescription = null,
                    tint = Color(0xFF15803D),
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = if (usedMemories.size == 1) {
                        stringResource(R.string.chat_memory_used_header_single)
                    } else {
                        stringResource(R.string.chat_memory_used_header, usedMemories.size)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF166534)
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
                tint = Color(0xFF15803D),
                modifier = Modifier.size(16.dp)
            )
        }
        if (expanded) {
            val simpleMode = LocalSimpleMode.current
            usedMemories.forEach { ref ->
                Text(
                    text = if (simpleMode) "• ${ref.subject}" else "• [${ref.category}] ${ref.subject} (r${ref.revision})",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF14532D)
                )
            }
        }
    }
}

/**
 * Confirmation & Conflict Resolution Modal for natural-language memory drafts and "Save as Memory"
 * (Phase 3.6 Sections 7 & 8).
 */
@Composable
fun MemoryCandidateConfirmDialog(
    pending: PendingMemoryCandidateUi,
    onConfirm: (MemoryCategory, String, String, List<String>, MemoryConflictResolution, MemoryEntry?) -> Unit,
    onDismiss: () -> Unit
) {
    var category by remember(pending.candidate.candidateId) { mutableStateOf(pending.candidate.category) }
    var subject by remember(pending.candidate.candidateId) { mutableStateOf(pending.candidate.subject) }
    var content by remember(pending.candidate.candidateId) { mutableStateOf(pending.candidate.content) }
    var tagsInput by remember(pending.candidate.candidateId) {
        mutableStateOf(pending.candidate.tags.joinToString(", "))
    }
    val topConflict = pending.conflicts.firstOrNull()
    var resolution by remember(pending.candidate.candidateId) {
        mutableStateOf(
            if (topConflict != null) MemoryConflictResolution.UPDATE_EXISTING else MemoryConflictResolution.CREATE_NEW
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_memory_candidate"),
        title = { Text(stringResource(R.string.memory_candidate_dialog_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.memory_candidate_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (topConflict != null) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7)),
                        modifier = Modifier.fillMaxWidth().testTag("card_memory_conflict")
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = stringResource(R.string.memory_conflict_banner_title),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF92400E)
                            )
                            Text(
                                text = stringResource(
                                    R.string.memory_conflict_existing_label,
                                    topConflict.existingMemory.revision,
                                    topConflict.existingMemory.subject,
                                    topConflict.existingMemory.content
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF78350F)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                FilterChip(
                                    selected = resolution == MemoryConflictResolution.UPDATE_EXISTING,
                                    onClick = { resolution = MemoryConflictResolution.UPDATE_EXISTING },
                                    label = { Text(stringResource(R.string.memory_conflict_action_update)) }
                                )
                                FilterChip(
                                    selected = resolution == MemoryConflictResolution.KEEP_EXISTING,
                                    onClick = { resolution = MemoryConflictResolution.KEEP_EXISTING },
                                    label = { Text(stringResource(R.string.memory_conflict_action_keep)) }
                                )
                                FilterChip(
                                    selected = resolution == MemoryConflictResolution.CREATE_NEW,
                                    onClick = { resolution = MemoryConflictResolution.CREATE_NEW },
                                    label = { Text(stringResource(R.string.memory_conflict_action_create_new)) }
                                )
                                FilterChip(
                                    selected = resolution == MemoryConflictResolution.DISABLE_OLD_AND_CREATE_NEW,
                                    onClick = { resolution = MemoryConflictResolution.DISABLE_OLD_AND_CREATE_NEW },
                                    label = { Text(stringResource(R.string.memory_conflict_action_disable_old)) }
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MemoryCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(localizedMemoryCategory(cat)) }
                        )
                    }
                }
                OutlinedTextField(
                    value = subject,
                    onValueChange = { subject = it },
                    label = { Text(stringResource(R.string.memory_field_subject)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_candidate_subject")
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text(stringResource(R.string.memory_field_content)) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth().testTag("input_candidate_content")
                )
                OutlinedTextField(
                    value = tagsInput,
                    onValueChange = { tagsInput = it },
                    label = { Text(stringResource(R.string.memory_field_tags)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val tags = tagsInput.split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
                    onConfirm(category, subject, content, tags, resolution, topConflict?.existingMemory)
                },
                enabled = subject.isNotBlank() && content.isNotBlank(),
                modifier = Modifier.testTag("btn_confirm_memory_candidate")
            ) {
                Text(stringResource(R.string.memory_btn_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

/**
 * Independent Foreground Cloud Memory Egress Authorization Modal (Phase 3.6 Section 11.2).
 */
@Composable
fun MemoryCloudEgressDialog(
    pending: PendingMemoryEgressUi,
    onResolve: (MemoryCloudEgressDecision) -> Unit
) {
    AlertDialog(
        onDismissRequest = { onResolve(MemoryCloudEgressDecision.DENY) },
        modifier = Modifier.testTag("dialog_memory_egress"),
        title = { Text(stringResource(R.string.memory_egress_dialog_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.memory_egress_dialog_hint, pending.providerName),
                    style = MaterialTheme.typography.bodySmall
                )
                pending.memories.forEach { mem ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFF8FAFC)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text(
                                text = "${mem.subject} (r${mem.revision})",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = mem.content,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(
                    onClick = { onResolve(MemoryCloudEgressDecision.ALLOW_ONCE) },
                    modifier = Modifier.testTag("btn_memory_egress_once")
                ) {
                    Text(stringResource(R.string.memory_egress_btn_allow_once))
                }
                OutlinedButton(
                    onClick = { onResolve(MemoryCloudEgressDecision.ALLOW_PERSISTENT) },
                    modifier = Modifier.testTag("btn_memory_egress_persistent")
                ) {
                    Text(stringResource(R.string.memory_egress_btn_allow_persistent))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = { onResolve(MemoryCloudEgressDecision.DENY) },
                modifier = Modifier.testTag("btn_memory_egress_deny")
            ) {
                Text(stringResource(R.string.memory_egress_btn_deny))
            }
        }
    )
}

@Composable
fun localizedMemoryCategory(category: MemoryCategory): String = when (category) {
    MemoryCategory.PREFERENCE -> stringResource(R.string.memory_cat_preference)
    MemoryCategory.HABIT -> stringResource(R.string.memory_cat_habit)
    MemoryCategory.GOAL -> stringResource(R.string.memory_cat_goal)
    MemoryCategory.PROJECT -> stringResource(R.string.memory_cat_project)
    MemoryCategory.KNOWLEDGE -> stringResource(R.string.memory_cat_knowledge)
    MemoryCategory.INTERACTION -> stringResource(R.string.memory_cat_interaction)
}

@Composable
fun localizedMemoryStatus(status: MemoryStatus): String = when (status) {
    MemoryStatus.ACTIVE -> stringResource(R.string.memory_status_active)
    MemoryStatus.DISABLED -> stringResource(R.string.memory_status_disabled)
    MemoryStatus.SUPERSEDED -> stringResource(R.string.memory_status_superseded)
    MemoryStatus.EXPIRED -> stringResource(R.string.memory_status_expired)
}

@Composable
fun localizedMemorySource(source: MemorySourceType): String = when (source) {
    MemorySourceType.USER_MANUAL -> stringResource(R.string.memory_source_manual)
    MemorySourceType.USER_CONFIRMED -> stringResource(R.string.memory_source_confirmed)
    MemorySourceType.APP_DERIVED -> stringResource(R.string.memory_source_app_derived)
}
