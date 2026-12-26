package com.paos.phoneagent.ui

import com.paos.locale.PaosMotion
import com.paos.locale.paosChange
import com.paos.locale.paosPage
import androidx.compose.ui.draw.clipToBounds
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.CloudEgressDataScope
import com.paos.locale.AppLocaleManager
import com.paos.memory.MemoryEntry
import com.paos.phoneagent.R
import com.paos.phoneagent.proactive.CoordinatedRunKind
import com.paos.phoneagent.proactive.NotificationDeliveryStatus
import com.paos.phoneagent.proactive.ProactiveTaskEngine
import com.paos.phoneagent.proactive.ProactiveTaskTemplate
import com.paos.phoneagent.proactive.ProactiveTaskTemplates
import com.paos.phoneagent.proactive.ProactiveTaskType
import com.paos.phoneagent.proactive.ProactiveTemplateId
import com.paos.phoneagent.proactive.RuleTaskKind
import com.paos.phoneagent.proactive.ScheduleType
import com.paos.phoneagent.proactive.ScheduledTask
import com.paos.phoneagent.proactive.ScheduledTaskPolicy
import com.paos.phoneagent.proactive.TaskAuthorizationConfig
import com.paos.phoneagent.proactive.TaskRunStatus
import com.paos.phoneagent.security.ModelConfigState
import com.paos.phoneagent.session.AgentSessionController
import com.paos.protocol.DataClassification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@Composable
fun TasksTabScreen(
    engine: ProactiveTaskEngine,
    modelState: ModelConfigState,
    sessionController: AgentSessionController? = null,
    activeMemories: List<MemoryEntry> = emptyList(),
    openEditorTrigger: Int,
    deepLinkTaskId: String?,
    deepLinkOccurrenceId: String?,
    onDeepLinkConsumed: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tasks by engine.tasks.collectAsState(initial = emptyList())
    val recentRuns by remember(engine) { engine.observeRecentRuns(limit = 50) }
        .collectAsState(initial = emptyList())
    val globalPaused by engine.globalPaused.collectAsState()
    val activeRun by engine.activeRun.collectAsState()
    val lastError by engine.lastError.collectAsState()
    val fgRunStatus = sessionController?.runStatus?.collectAsState()?.value
    val fgLiveTools = sessionController?.liveToolSteps?.collectAsState()?.value.orEmpty()
    val fgPendingApproval = sessionController?.pendingApproval?.collectAsState()?.value
    val fgRecoverableCheckpoint = sessionController?.recoverableCheckpoint?.collectAsState()?.value

    // Phase 3.8 Section 7: 3-section Task Center (Scheduled default for full backward E2E compatibility)
    var selectedSection by remember { mutableStateOf("SCHEDULED") } // RUNNING, SCHEDULED, HISTORY
    var editingTask by remember { mutableStateOf<ScheduledTask?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var historyTask by remember { mutableStateOf<ScheduledTask?>(null) }
    var highlightedOccurrenceId by remember { mutableStateOf<String?>(null) }
    var eligibleTools by remember { mutableStateOf<List<AgentCallableTool>>(emptyList()) }
    var hasNotifPermission by remember { mutableStateOf(engine.notificationManager.hasNotificationPermission()) }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        hasNotifPermission = engine.notificationManager.hasNotificationPermission()
    }

    LaunchedEffect(openEditorTrigger) {
        if (openEditorTrigger > 0) {
            eligibleTools = withContext(Dispatchers.IO) { engine.listEligibleTools() }
            editingTask = null
            showEditor = true
        }
    }

    LaunchedEffect(deepLinkTaskId, deepLinkOccurrenceId, tasks) {
        if (!deepLinkTaskId.isNullOrBlank()) {
            val match = tasks.firstOrNull { it.taskId == deepLinkTaskId }
            if (match != null) {
                historyTask = match
                highlightedOccurrenceId = deepLinkOccurrenceId
                onDeepLinkConsumed()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp)
            .testTag("screen_tasks"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Spacer(Modifier.height(4.dp))

        // Phase 3.8 Section 7: Task Center 3-section switcher (Running / Scheduled / History)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val runningCount = (if (activeRun != null) 1 else 0) +
                (if (activeRun == null && fgRecoverableCheckpoint?.isResumable == true) 1 else 0)
            FilterChip(
                selected = selectedSection == "SCHEDULED",
                onClick = { selectedSection = "SCHEDULED" },
                label = { Text(stringResource(R.string.tasks_section_scheduled, tasks.size), Modifier.paosChange(tasks.size)) },
                modifier = Modifier.testTag("chip_tasks_section_scheduled")
            )
            FilterChip(
                selected = selectedSection == "RUNNING",
                onClick = { selectedSection = "RUNNING" },
                label = { Text(stringResource(R.string.tasks_section_running, runningCount), Modifier.paosChange(runningCount)) },
                modifier = Modifier.testTag("chip_tasks_section_running")
            )
            FilterChip(
                selected = selectedSection == "HISTORY",
                onClick = { selectedSection = "HISTORY" },
                label = { Text(stringResource(R.string.tasks_section_history, recentRuns.size), Modifier.paosChange(recentRuns.size)) },
                modifier = Modifier.testTag("chip_tasks_section_history")
            )
        }

        val sectionIndex = when (selectedSection) {
            "SCHEDULED" -> 0
            "RUNNING" -> 1
            else -> 2
        }
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds().paosPage(sectionIndex),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (selectedSection == "RUNNING") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
                    modifier = Modifier.fillMaxWidth().testTag("section_tasks_running")
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.tasks_running_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        val cur = activeRun
                        val pausedCp = fgRecoverableCheckpoint?.takeIf { it.isResumable }
                        if (cur == null && pausedCp == null) {
                            Text(
                                text = stringResource(R.string.tasks_running_idle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else if (cur == null && pausedCp != null) {
                            val cpCompleted = pausedCp.plan?.completedStepCount ?: 0
                            val cpTotal = pausedCp.plan?.steps?.size ?: 0
                            val activeStep = pausedCp.plan?.steps?.firstOrNull {
                                it.status == com.paos.agent.core.autonomous.PlanStepStatus.WAITING_HANDOFF ||
                                    it.status == com.paos.agent.core.autonomous.PlanStepStatus.WAITING_CLARIFICATION ||
                                    it.status == com.paos.agent.core.autonomous.PlanStepStatus.PENDING
                            }
                            Text(
                                text = when {
                                    pausedCp.pendingHandoff != null -> stringResource(R.string.checkpoint_handoff_title, pausedCp.pendingHandoff!!.appName)
                                    pausedCp.pendingClarification != null -> stringResource(R.string.checkpoint_clarification_title)
                                    else -> stringResource(R.string.tasks_paused_title)
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = paosInfoContentColor(),
                                modifier = Modifier.testTag("txt_tasks_paused_status")
                            )
                            Text(
                                text = pausedCp.userGoal,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.checkpoint_card_progress, cpCompleted, cpTotal),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (activeStep != null) {
                                Text(
                                    text = activeStep.stepGoal,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (pausedCp.pendingClarification == null) {
                                    Button(
                                        onClick = { sessionController?.resumeRecoverableCheckpoint(pausedCp) },
                                        modifier = Modifier.testTag("btn_tasks_resume_paused")
                                    ) {
                                        Text(
                                            if (pausedCp.pendingHandoff != null) stringResource(R.string.checkpoint_handoff_btn_resume)
                                            else stringResource(R.string.checkpoint_btn_resume)
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = { sessionController?.dismissRecoverableCheckpoint(pausedCp.taskId) },
                                    modifier = Modifier.testTag("btn_tasks_dismiss_paused")
                                ) {
                                    Text(stringResource(R.string.checkpoint_btn_dismiss))
                                }
                            }
                        } else if (cur != null) {
                            val elapsedSec = ((System.currentTimeMillis() - cur.startedAtEpochMs).coerceAtLeast(0L) / 1000L)
                            Text(
                                text = "${cur.label} (${cur.kind.name})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (fgRunStatus != null && cur.kind == CoordinatedRunKind.MANUAL_CHAT) {
                                Text(
                                    text = stringResource(
                                        R.string.tasks_running_detail_line,
                                        LocalizedStatusFormatter.runStateLabel(fgRunStatus.state),
                                        fgLiveTools.count { it.status !in setOf("PREPARED", "WAITING_APPROVAL", "EXECUTING", "WAITING_EGRESS") },
                                        elapsedSec
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (fgLiveTools.isNotEmpty()) {
                                    Text(
                                        text = stringResource(
                                            R.string.tasks_running_apps_called,
                                            fgLiveTools.map { it.appName }.distinct().joinToString(", ")
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                if (fgPendingApproval != null) {
                                    val simpleMode = LocalSimpleMode.current
                                    val toolDisp = FriendlyLabels.toolLabel(fgPendingApproval.request.aapToolName, simpleMode)
                                    Text(
                                        text = stringResource(R.string.tasks_running_waiting_approval, toolDisp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = paosWarningContentColor(),
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                OutlinedButton(
                                    onClick = { sessionController?.stopActiveRun() },
                                    modifier = Modifier.testTag("btn_tasks_cancel_fg")
                                ) {
                                    Text(stringResource(R.string.chat_btn_stop_generation))
                                }
                            } else {
                                Text(
                                    text = stringResource(R.string.tasks_running_bg_elapsed, elapsedSec),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(
                                    onClick = { scope.launch(Dispatchers.IO) { engine.runCoordinator.cancelActiveBackgroundTask() } },
                                    modifier = Modifier.testTag("btn_tasks_cancel_running_bg")
                                ) {
                                    Text(stringResource(R.string.chat_btn_cancel_bg_task))
                                }
                            }
                        }
                    }
                }
            } else if (selectedSection == "HISTORY") {
                if (recentRuns.isEmpty()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
                        modifier = Modifier.fillMaxWidth().testTag("section_tasks_history")
                    ) {
                        Text(
                            text = stringResource(R.string.tasks_history_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth().testTag("section_tasks_history"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(recentRuns, key = { it.occurrenceId }) { run ->
                            val taskTitle = tasks.firstOrNull { it.taskId == run.taskId }?.title ?: run.taskId
                            Card(
                                colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(taskTitle, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                        Text(
                                            text = run.status.name,
                                            modifier = Modifier.paosChange(run.status),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = when (run.status) {
                                                TaskRunStatus.COMPLETED -> paosSuccessContentColor()
                                                TaskRunStatus.FAILED, TaskRunStatus.NEEDS_AUTHORIZATION, TaskRunStatus.INTERRUPTED -> paosDangerContentColor()
                                                else -> paosWarningContentColor()
                                            }
                                        )
                                    }
                                    Text(
                                        text = Instant.ofEpochMilli(run.completedAtEpochMs ?: run.startedAtEpochMs ?: run.scheduledAtEpochMs)
                                            .atZone(ZoneId.systemDefault())
                                            .toLocalDateTime()
                                            .toString()
                                            .replace('T', ' ')
                                            .take(16),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (!run.resultSummary.isNullOrBlank()) {
                                        Text(
                                            text = run.resultSummary,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                        item { Spacer(Modifier.height(12.dp)) }
                    }
                }
            } else {
                GlobalPauseCard(globalPaused) { paused ->
                    scope.launch(Dispatchers.IO) { engine.setGlobalPaused(paused) }
                }

                if (!hasNotifPermission) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = paosInfoContainerColor()),
                        modifier = Modifier.fillMaxWidth().testTag("banner_notif_permission")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.proactive_notif_perm_missing),
                                style = MaterialTheme.typography.labelSmall,
                                color = paosInfoContentColor(),
                                modifier = Modifier.weight(1f)
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                TextButton(
                                    onClick = { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                                    modifier = Modifier.testTag("btn_enable_notif_perm")
                                ) {
                                    Text(stringResource(R.string.proactive_notif_perm_btn))
                                }
                            }
                        }
                    }
                }

                val currentBg = activeRun
                if (currentBg != null && currentBg.kind != CoordinatedRunKind.MANUAL_CHAT) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = paosInfoContainerColor()),
                        modifier = Modifier.fillMaxWidth().testTag("banner_tasks_active_run")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.chat_banner_bg_task_running, currentBg.label),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = paosInfoContentColor(),
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = { scope.launch(Dispatchers.IO) { engine.runCoordinator.cancelActiveBackgroundTask() } },
                                modifier = Modifier.testTag("btn_tasks_cancel_active")
                            ) {
                                Text(stringResource(R.string.chat_btn_cancel_bg_task))
                            }
                        }
                    }
                }

                if (!lastError.isNullOrBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = paosDangerContainerColor()),
                        modifier = Modifier.fillMaxWidth().testTag("banner_tasks_error")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = lastError.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = paosDangerContentColor(),
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { engine.clearError() }) {
                                Text(stringResource(R.string.action_close))
                            }
                        }
                    }
                }

                if (tasks.isEmpty()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
                        modifier = Modifier.fillMaxWidth().testTag("card_tasks_empty")
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.proactive_empty_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = stringResource(R.string.proactive_empty_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = {
                                    scope.launch {
                                        eligibleTools = withContext(Dispatchers.IO) { engine.listEligibleTools() }
                                        editingTask = null
                                        showEditor = true
                                    }
                                },
                                modifier = Modifier.testTag("btn_empty_create_task")
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.proactive_btn_create_task))
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth().testTag("list_proactive_tasks"),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(tasks, key = { it.taskId }) { task ->
                            ScheduledTaskCard(
                                task = task,
                                onToggleEnabled = { enable ->
                                    if (enable && !task.authConfig.hasValidAuthorizationForRevision(task.revision)) {
                                        scope.launch {
                                            eligibleTools = withContext(Dispatchers.IO) { engine.listEligibleTools() }
                                            editingTask = task
                                            showEditor = true
                                        }
                                    } else {
                                        scope.launch(Dispatchers.IO) { engine.setTaskEnabled(task.taskId, enable) }
                                    }
                                },
                                onRunNow = {
                                    scope.launch(Dispatchers.IO) {
                                        engine.runTaskNow(task.taskId)
                                    }
                                },
                                onOpenHistory = {
                                    highlightedOccurrenceId = null
                                    historyTask = task
                                },
                                onEdit = {
                                    scope.launch {
                                        eligibleTools = withContext(Dispatchers.IO) { engine.listEligibleTools() }
                                        editingTask = task
                                        showEditor = true
                                    }
                                },
                                onDelete = {
                                    scope.launch(Dispatchers.IO) { engine.deleteTask(task.taskId) }
                                }
                            )
                        }
                        item { Spacer(Modifier.height(12.dp)) }
                    }
                }
            }
        }
    }

    if (showEditor) {
        TaskEditorDialog(
            initialTask = editingTask,
            eligibleTools = eligibleTools,
            activeMemories = activeMemories,
            modelState = modelState,
            onSave = { draft, confirmAuth ->
                scope.launch(Dispatchers.IO) {
                    val res = engine.saveTask(draft, confirmAuthorizationNow = confirmAuth)
                    if (res.isSuccess) {
                        withContext(Dispatchers.Main) { showEditor = false }
                    }
                }
            },
            onDismiss = { showEditor = false }
        )
    }

    val selectedHistoryTask = historyTask
    if (selectedHistoryTask != null) {
        TaskRunHistoryDialog(
            task = selectedHistoryTask,
            engine = engine,
            highlightedOccurrenceId = highlightedOccurrenceId,
            onDismiss = {
                historyTask = null
                highlightedOccurrenceId = null
            }
        )
    }
}

@Composable
private fun ScheduledTaskCard(
    task: ScheduledTask,
    onToggleEnabled: (Boolean) -> Unit,
    onRunNow: () -> Unit,
    onOpenHistory: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val needsAuth = !task.authConfig.hasValidAuthorizationForRevision(task.revision)
    val scheduleSummary = formatScheduleSummary(task)
    val nextRunText = task.nextRunAtEpochMs?.let { epoch ->
        stringResource(
            R.string.proactive_next_run_label,
            AppLocaleManager.formatIsoTimestamp(Instant.ofEpochMilli(epoch).toString(), context)
        )
    } ?: stringResource(R.string.proactive_next_run_none)

    Card(
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
        modifier = Modifier.fillMaxWidth().testTag("card_task_${task.taskId}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            color = if (task.taskType == ProactiveTaskType.RULE) paosSuccessContainerColor() else paosInfoContainerColor(),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = stringResource(
                                    if (task.taskType == ProactiveTaskType.RULE) R.string.proactive_type_rule else R.string.proactive_type_ai
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (task.taskType == ProactiveTaskType.RULE) paosSuccessContentColor() else paosInfoContentColor(),
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        if (needsAuth) {
                            Surface(color = paosWarningContainerColor(), shape = RoundedCornerShape(6.dp)) {
                                Text(
                                    text = stringResource(R.string.proactive_needs_auth_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = paosWarningContentColor(),
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
                Switch(
                    checked = task.enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.testTag("switch_task_enable_${task.taskId}")
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Default.Schedule, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = "$scheduleSummary • ${task.timeZone}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                text = nextRunText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )

            task.lastRunStatus?.let { lastStatus ->
                Text(
                    text = stringResource(R.string.proactive_last_run_label, localizedRunStatus(lastStatus)),
                    style = MaterialTheme.typography.labelSmall,
                    color = runStatusColor(lastStatus),
                    modifier = Modifier.paosChange(lastStatus)
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = onRunNow,
                        modifier = Modifier.testTag("btn_task_run_${task.taskId}")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(2.dp))
                        Text(stringResource(R.string.proactive_btn_run_now))
                    }
                    TextButton(
                        onClick = onOpenHistory,
                        modifier = Modifier.testTag("btn_task_history_${task.taskId}")
                    ) {
                        Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(2.dp))
                        Text(stringResource(R.string.proactive_btn_history))
                    }
                }
                Row {
                    IconButton(onClick = onEdit, modifier = Modifier.testTag("btn_task_edit_${task.taskId}")) {
                        Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.proactive_btn_edit), modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.testTag("btn_task_delete_${task.taskId}")) {
                        Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.proactive_btn_delete), tint = paosDangerContentColor(), modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskEditorDialog(
    initialTask: ScheduledTask?,
    eligibleTools: List<AgentCallableTool>,
    activeMemories: List<MemoryEntry>,
    modelState: ModelConfigState,
    onSave: (ScheduledTask, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val isZh = LocalConfiguration.current.locales[0]?.language == "zh"
    var title by remember { mutableStateOf(initialTask?.title ?: "") }
    var taskType by remember { mutableStateOf(initialTask?.taskType ?: ProactiveTaskType.RULE) }
    var ruleKind by remember { mutableStateOf(initialTask?.ruleKind ?: RuleTaskKind.UPCOMING_TODOS) }
    var instruction by remember { mutableStateOf(initialTask?.instruction ?: "") }
    var scheduleType by remember { mutableStateOf(initialTask?.scheduleType ?: ScheduleType.DAILY) }
    var localTime by remember { mutableStateOf(initialTask?.localTime ?: "08:00") }
    var onceDateIso by remember { mutableStateOf(initialTask?.onceDateIso ?: LocalDate.now().toString()) }
    var daysOfWeek by remember { mutableStateOf(initialTask?.daysOfWeek?.ifEmpty { setOf(7) } ?: setOf(7)) }
    var timeZone by remember { mutableStateOf(initialTask?.timeZone ?: ZoneId.systemDefault().id) }
    var selectedToolKeys by remember {
        mutableStateOf(
            initialTask?.authConfig?.allowedTools?.map { "${it.appId}|${it.aapToolName}" }?.toSet()
                ?: eligibleTools.map { "${it.trustRef.appId}|${it.aapToolName}" }.toSet()
        )
    }
    var allowCloudSummary by remember {
        mutableStateOf(initialTask?.authConfig?.allowedCloudScopes?.contains(CloudEgressDataScope.APP_SUMMARY.id) ?: true)
    }
    var allowCloudPrivate by remember {
        mutableStateOf(initialTask?.authConfig?.allowedCloudScopes?.contains(CloudEgressDataScope.PRIVATE_CONTENT.id) ?: false)
    }
    var selectedMemoryIds by remember {
        mutableStateOf(initialTask?.authConfig?.authorizedMemoryIds?.toSet() ?: emptySet())
    }
    var notifyOnComplete by remember { mutableStateOf(initialTask?.authConfig?.notifyOnComplete ?: true) }
    var pendingDraftForAuthReview by remember { mutableStateOf<ScheduledTask?>(null) }

    fun applyTemplate(tpl: ProactiveTaskTemplate) {
        title = if (isZh) tpl.defaultTitleZh else tpl.defaultTitleEn
        taskType = tpl.taskType
        ruleKind = tpl.ruleKind ?: RuleTaskKind.UPCOMING_TODOS
        instruction = if (isZh) tpl.defaultInstructionZh else tpl.defaultInstructionEn
        scheduleType = tpl.scheduleType
        localTime = tpl.defaultLocalTime
        if (tpl.defaultDaysOfWeek.isNotEmpty()) daysOfWeek = tpl.defaultDaysOfWeek
        val suggestedKeys = tpl.suggestedAppTools.map { "${it.first}|${it.second}" }.toSet()
        val matched = eligibleTools.filter { "${it.trustRef.appId}|${it.aapToolName}" in suggestedKeys }
        selectedToolKeys = if (matched.isNotEmpty()) {
            matched.map { "${it.trustRef.appId}|${it.aapToolName}" }.toSet()
        } else {
            eligibleTools.map { "${it.trustRef.appId}|${it.aapToolName}" }.toSet()
        }
    }

    fun buildDraft(wantEnabled: Boolean): ScheduledTask {
        val bindings = eligibleTools
            .filter { "${it.trustRef.appId}|${it.aapToolName}" in selectedToolKeys }
            .map { ScheduledTaskPolicy.toBinding(it) }
        val allowedClasses = mutableSetOf(DataClassification.PUBLIC.name)
        val allowedScopes = mutableSetOf<String>()
        if (taskType == ProactiveTaskType.AI) {
            if (allowCloudSummary) {
                allowedClasses.add(DataClassification.METADATA.name)
                allowedScopes.add(CloudEgressDataScope.APP_SUMMARY.id)
            }
            if (allowCloudPrivate) {
                allowedClasses.add(DataClassification.PRIVATE_CONTENT.name)
                allowedScopes.add(CloudEgressDataScope.PRIVATE_CONTENT.id)
            }
        }
        val activeCfg = modelState.config
        val now = System.currentTimeMillis()
        return ScheduledTask(
            taskId = initialTask?.taskId ?: UUID.randomUUID().toString(),
            title = title.trim(),
            taskType = taskType,
            ruleKind = if (taskType == ProactiveTaskType.RULE) ruleKind else null,
            instruction = instruction.trim(),
            scheduleType = scheduleType,
            localTime = localTime.trim(),
            onceDateIso = if (scheduleType == ScheduleType.ONCE) onceDateIso.trim() else null,
            daysOfWeek = if (scheduleType == ScheduleType.WEEKLY) daysOfWeek else emptySet(),
            timeZone = timeZone.trim(),
            enabled = wantEnabled,
            revision = initialTask?.revision ?: 1,
            nextRunAtEpochMs = initialTask?.nextRunAtEpochMs,
            lastRunAtEpochMs = initialTask?.lastRunAtEpochMs,
            lastRunStatus = initialTask?.lastRunStatus,
            createdAtEpochMs = initialTask?.createdAtEpochMs ?: now,
            updatedAtEpochMs = now,
            authConfig = TaskAuthorizationConfig(
                allowedTools = bindings,
                allowedDataClassifications = allowedClasses,
                allowedCloudScopes = allowedScopes,
                providerName = if (taskType == ProactiveTaskType.AI) activeCfg?.providerName else null,
                providerFingerprint = if (taskType == ProactiveTaskType.AI) activeCfg?.computeFingerprint() else null,
                notifyOnComplete = notifyOnComplete,
                notifyPrivacyMode = TaskAuthorizationConfig.PRIVACY_MODE_TITLE_ONLY,
                authorizedMemoryIds = if (taskType == ProactiveTaskType.AI) selectedMemoryIds.sorted() else emptyList()
            )
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_task_editor"),
        title = {
            Text(
                stringResource(
                    if (initialTask == null) R.string.proactive_editor_title_new else R.string.proactive_editor_title_edit
                ),
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 4 Preset Templates
                Text(stringResource(R.string.proactive_templates_label), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ProactiveTaskTemplates.all.forEach { tpl ->
                        val tplLabel = when (tpl.id) {
                            ProactiveTemplateId.DAILY_MORNING_BRIEFING -> stringResource(R.string.proactive_tpl_morning_briefing)
                            ProactiveTemplateId.TODO_DUE_REMINDER -> stringResource(R.string.proactive_tpl_todo_reminder)
                            ProactiveTemplateId.DAILY_SUMMARY -> stringResource(R.string.proactive_tpl_daily_summary)
                            ProactiveTemplateId.WEEKLY_PLAN -> stringResource(R.string.proactive_tpl_weekly_plan)
                        }
                        FilterChip(
                            selected = false,
                            onClick = { applyTemplate(tpl) },
                            label = { Text(tplLabel) },
                            modifier = Modifier.testTag("chip_tpl_${tpl.id.name}")
                        )
                    }
                }

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.proactive_field_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_task_title")
                )

                Text(stringResource(R.string.proactive_field_type), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = taskType == ProactiveTaskType.RULE,
                        onClick = { taskType = ProactiveTaskType.RULE },
                        label = { Text(stringResource(R.string.proactive_type_rule)) },
                        modifier = Modifier.testTag("chip_type_rule")
                    )
                    FilterChip(
                        selected = taskType == ProactiveTaskType.AI,
                        onClick = { taskType = ProactiveTaskType.AI },
                        label = { Text(stringResource(R.string.proactive_type_ai)) },
                        modifier = Modifier.testTag("chip_type_ai")
                    )
                }

                if (taskType == ProactiveTaskType.RULE) {
                    Text(stringResource(R.string.proactive_field_rule_kind), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RuleTaskKind.entries.forEach { rk ->
                            val lbl = when (rk) {
                                RuleTaskKind.UPCOMING_TODOS -> stringResource(R.string.proactive_rule_upcoming_todos)
                                RuleTaskKind.OVERDUE_TODOS -> stringResource(R.string.proactive_rule_overdue_todos)
                                RuleTaskKind.TODAY_SCHEDULE -> stringResource(R.string.proactive_rule_today_schedule)
                                RuleTaskKind.DAILY_TASK_STATS -> stringResource(R.string.proactive_rule_daily_stats)
                            }
                            FilterChip(
                                selected = ruleKind == rk,
                                onClick = { ruleKind = rk },
                                label = { Text(lbl) },
                                modifier = Modifier.testTag("chip_rule_${rk.name}")
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = instruction,
                    onValueChange = { instruction = it },
                    label = { Text(stringResource(R.string.proactive_field_instruction)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth().testTag("input_task_instruction")
                )

                Text(stringResource(R.string.proactive_field_schedule_type), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = scheduleType == ScheduleType.ONCE,
                        onClick = { scheduleType = ScheduleType.ONCE },
                        label = { Text(stringResource(R.string.proactive_freq_once)) },
                        modifier = Modifier.testTag("chip_freq_once")
                    )
                    FilterChip(
                        selected = scheduleType == ScheduleType.DAILY,
                        onClick = { scheduleType = ScheduleType.DAILY },
                        label = { Text(stringResource(R.string.proactive_freq_daily)) },
                        modifier = Modifier.testTag("chip_freq_daily")
                    )
                    FilterChip(
                        selected = scheduleType == ScheduleType.WEEKLY,
                        onClick = { scheduleType = ScheduleType.WEEKLY },
                        label = { Text(stringResource(R.string.proactive_freq_weekly)) },
                        modifier = Modifier.testTag("chip_freq_weekly")
                    )
                }

                if (scheduleType == ScheduleType.ONCE) {
                    OutlinedTextField(
                        value = onceDateIso,
                        onValueChange = { onceDateIso = it },
                        label = { Text(stringResource(R.string.proactive_field_date)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_task_date")
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = localTime,
                        onValueChange = { localTime = it },
                        label = { Text(stringResource(R.string.proactive_field_time)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("input_task_time")
                    )
                    OutlinedTextField(
                        value = timeZone,
                        onValueChange = { timeZone = it },
                        label = { Text(stringResource(R.string.proactive_field_timezone)) },
                        singleLine = true,
                        modifier = Modifier.weight(1.3f).testTag("input_task_tz")
                    )
                }

                if (scheduleType == ScheduleType.WEEKLY) {
                    Text(stringResource(R.string.proactive_field_days), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val dayRes = listOf(
                            1 to R.string.proactive_day_mon,
                            2 to R.string.proactive_day_tue,
                            3 to R.string.proactive_day_wed,
                            4 to R.string.proactive_day_thu,
                            5 to R.string.proactive_day_fri,
                            6 to R.string.proactive_day_sat,
                            7 to R.string.proactive_day_sun
                        )
                        dayRes.forEach { (dayNum, resId) ->
                            val selected = dayNum in daysOfWeek
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    daysOfWeek = if (selected && daysOfWeek.size > 1) {
                                        daysOfWeek - dayNum
                                    } else {
                                        daysOfWeek + dayNum
                                    }
                                },
                                label = { Text(stringResource(resId)) }
                            )
                        }
                    }
                }

                Text(stringResource(R.string.proactive_field_tools), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                if (eligibleTools.isEmpty()) {
                    Text(
                        text = stringResource(R.string.proactive_no_eligible_tools),
                        style = MaterialTheme.typography.bodySmall,
                        color = paosWarningContentColor()
                    )
                } else {
                    eligibleTools.forEach { tool ->
                        val key = "${tool.trustRef.appId}|${tool.aapToolName}"
                        val checked = key in selectedToolKeys
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { isChecked ->
                                    selectedToolKeys = if (isChecked) selectedToolKeys + key else selectedToolKeys - key
                                }
                            )
                            val simpleMode = LocalSimpleMode.current
                            val toolDisp = FriendlyLabels.toolLabel(tool.aapToolName, simpleMode)
                            Text(
                                text = "${tool.trustRef.appName}: $toolDisp",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                if (taskType == ProactiveTaskType.AI) {
                    Text(stringResource(R.string.proactive_field_cloud_scopes), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = allowCloudSummary, onCheckedChange = { allowCloudSummary = it })
                        Text(stringResource(R.string.proactive_scope_summary), style = MaterialTheme.typography.bodySmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = allowCloudPrivate, onCheckedChange = { allowCloudPrivate = it })
                        Text(stringResource(R.string.proactive_scope_private), style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        text = stringResource(R.string.proactive_scope_sensitive_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = paosWarningContentColor()
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.proactive_field_memories),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (activeMemories.isEmpty()) {
                        Text(
                            text = stringResource(R.string.proactive_memories_empty_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        activeMemories.forEach { mem ->
                            val memChecked = mem.memoryId in selectedMemoryIds
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Checkbox(
                                    checked = memChecked,
                                    onCheckedChange = { checked ->
                                        selectedMemoryIds = if (checked) {
                                            selectedMemoryIds + mem.memoryId
                                        } else {
                                            selectedMemoryIds - mem.memoryId
                                        }
                                    },
                                    modifier = Modifier.testTag("chk_task_mem_${mem.memoryId}")
                                )
                                val simpleMode = LocalSimpleMode.current
                                Text(
                                    text = if (simpleMode) mem.subject else "${mem.subject} (r${mem.revision})",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = notifyOnComplete, onCheckedChange = { notifyOnComplete = it })
                    Text(stringResource(R.string.proactive_field_notify), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { pendingDraftForAuthReview = buildDraft(wantEnabled = true) },
                enabled = title.isNotBlank() && selectedToolKeys.isNotEmpty(),
                modifier = Modifier.testTag("btn_task_review_auth")
            ) {
                Text(stringResource(R.string.proactive_btn_review_auth))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
                OutlinedButton(
                    onClick = { onSave(buildDraft(wantEnabled = false), false) },
                    enabled = title.isNotBlank() && selectedToolKeys.isNotEmpty(),
                    modifier = Modifier.testTag("btn_task_save_disabled")
                ) {
                    Text(stringResource(R.string.proactive_btn_save_disabled))
                }
            }
        }
    )

    val reviewDraft = pendingDraftForAuthReview
    if (reviewDraft != null) {
        TaskAuthorizationReviewDialog(
            draft = reviewDraft,
            modelState = modelState,
            onConfirm = {
                pendingDraftForAuthReview = null
                onSave(reviewDraft, true)
            },
            onCancel = { pendingDraftForAuthReview = null }
        )
    }
}

@Composable
private fun TaskAuthorizationReviewDialog(
    draft: ScheduledTask,
    modelState: ModelConfigState,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    val toolSummary = draft.authConfig.allowedTools.joinToString(", ") { "${it.appName}/${it.aapToolName}" }
    val cloudDataSummary = if (draft.taskType == ProactiveTaskType.RULE || draft.authConfig.allowedCloudScopes.isEmpty()) {
        stringResource(R.string.proactive_auth_row_data_none)
    } else {
        draft.authConfig.allowedCloudScopes.joinToString(", ")
    }

    AlertDialog(
        onDismissRequest = onCancel,
        modifier = Modifier.testTag("dialog_task_auth_review"),
        title = { Text(stringResource(R.string.proactive_auth_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.proactive_auth_row_task, draft.title), fontWeight = FontWeight.SemiBold)
                Text(
                    stringResource(R.string.proactive_auth_row_schedule, formatScheduleSummary(draft), draft.timeZone),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(R.string.proactive_auth_row_tools, toolSummary),
                    style = MaterialTheme.typography.bodySmall
                )
                if (draft.taskType == ProactiveTaskType.RULE) {
                    Text(stringResource(R.string.proactive_auth_row_cloud_no), style = MaterialTheme.typography.bodySmall, color = paosSuccessContentColor())
                } else {
                    val cfg = modelState.config
                    Text(
                        stringResource(
                            R.string.proactive_auth_row_cloud_yes,
                            cfg?.providerName ?: "-",
                            cfg?.modelId ?: "-"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = paosInfoContentColor()
                    )
                }
                Text(stringResource(R.string.proactive_auth_row_data, cloudDataSummary), style = MaterialTheme.typography.bodySmall)
                if (draft.taskType == ProactiveTaskType.AI) {
                    Text(
                        stringResource(R.string.proactive_review_memories, draft.authConfig.authorizedMemoryIds.size),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text(stringResource(R.string.proactive_auth_row_notif), style = MaterialTheme.typography.bodySmall)
                Text(
                    text = stringResource(R.string.proactive_auth_security_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = paosWarningContentColor()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.testTag("btn_task_confirm_auth")
            ) {
                Text(stringResource(R.string.proactive_auth_btn_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

@Composable
private fun TaskRunHistoryDialog(
    task: ScheduledTask,
    engine: ProactiveTaskEngine,
    highlightedOccurrenceId: String?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val runs by remember(engine, task.taskId) { engine.observeRunsForTask(task.taskId) }
        .collectAsState(initial = emptyList())
    val listState = rememberLazyListState()

    LaunchedEffect(runs, highlightedOccurrenceId) {
        val target = highlightedOccurrenceId ?: return@LaunchedEffect
        val idx = runs.indexOfFirst { it.occurrenceId == target }
        if (idx >= 0) {
            listState.scrollToItem(idx)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_task_runs"),
        title = {
            Text(
                stringResource(R.string.proactive_runs_title, task.title),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            if (runs.isEmpty()) {
                Text(
                    text = stringResource(R.string.proactive_runs_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("txt_task_runs_empty")
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).testTag("list_task_runs"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(runs, key = { it.occurrenceId }) { run ->
                        val isHighlighted = run.occurrenceId == highlightedOccurrenceId
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (isHighlighted) paosInfoContainerColor() else paosSubtleContainerColor()
                            ),
                            modifier = Modifier.fillMaxWidth().testTag("item_run_${run.occurrenceId}")
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = localizedRunStatus(run.status),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = runStatusColor(run.status),
                                        modifier = Modifier.paosChange(run.status)
                                    )
                                    if (run.startedAtEpochMs != null && run.completedAtEpochMs != null) {
                                        val dur = (run.completedAtEpochMs - run.startedAtEpochMs).coerceAtLeast(0L)
                                        Text(
                                            text = stringResource(R.string.proactive_run_duration, dur),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Text(
                                    text = stringResource(
                                        R.string.proactive_run_scheduled_at,
                                        AppLocaleManager.formatIsoTimestamp(Instant.ofEpochMilli(run.scheduledAtEpochMs).toString(), context)
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                run.startedAtEpochMs?.let { started ->
                                    Text(
                                        text = stringResource(
                                            R.string.proactive_run_actual_at,
                                            AppLocaleManager.formatIsoTimestamp(Instant.ofEpochMilli(started).toString(), context)
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (!run.errorCode.isNullOrBlank()) {
                                    Text(
                                        text = stringResource(R.string.proactive_run_error_code, run.errorCode),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = paosDangerContentColor()
                                    )
                                }
                                if (run.notificationStatus == NotificationDeliveryStatus.PERMISSION_DENIED) {
                                    Text(
                                        text = stringResource(R.string.proactive_run_notif_denied),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = paosWarningContentColor()
                                    )
                                } else if (run.notificationStatus == NotificationDeliveryStatus.SUPPRESSED_BY_POLICY) {
                                    Text(
                                        text = stringResource(R.string.proactive_run_notif_suppressed),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = paosWarningContentColor()
                                    )
                                }
                                if (run.toolRecords.isNotEmpty()) {
                                    CollapsibleToolStepsCard(
                                        toolRecords = run.toolRecords,
                                        liveSteps = emptyList(),
                                        isLive = false
                                    )
                                }
                                if (run.resultSummary.isNotBlank()) {
                                    SafeMarkdownText(
                                        markdown = run.resultSummary,
                                        textColor = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_task_runs_close")) {
                Text(stringResource(R.string.action_close))
            }
        }
    )
}

@Composable
private fun formatScheduleSummary(task: ScheduledTask): String = when (task.scheduleType) {
    ScheduleType.ONCE -> stringResource(R.string.proactive_schedule_once, task.onceDateIso.orEmpty(), task.localTime)
    ScheduleType.DAILY -> stringResource(R.string.proactive_schedule_daily, task.localTime)
    ScheduleType.WEEKLY -> {
        val dayNames = task.daysOfWeek.sorted().map { d ->
            when (d) {
                1 -> stringResource(R.string.proactive_day_mon)
                2 -> stringResource(R.string.proactive_day_tue)
                3 -> stringResource(R.string.proactive_day_wed)
                4 -> stringResource(R.string.proactive_day_thu)
                5 -> stringResource(R.string.proactive_day_fri)
                6 -> stringResource(R.string.proactive_day_sat)
                else -> stringResource(R.string.proactive_day_sun)
            }
        }.joinToString("/")
        stringResource(R.string.proactive_schedule_weekly, dayNames, task.localTime)
    }
}

@Composable
private fun localizedRunStatus(status: TaskRunStatus): String = when (status) {
    TaskRunStatus.SCHEDULED -> stringResource(R.string.proactive_status_scheduled)
    TaskRunStatus.RUNNING -> stringResource(R.string.proactive_status_running)
    TaskRunStatus.COMPLETED -> stringResource(R.string.proactive_status_completed)
    TaskRunStatus.PARTIAL -> stringResource(R.string.proactive_status_partial)
    TaskRunStatus.FAILED -> stringResource(R.string.proactive_status_failed)
    TaskRunStatus.CANCELLED -> stringResource(R.string.proactive_status_cancelled)
    TaskRunStatus.INTERRUPTED -> stringResource(R.string.proactive_status_interrupted)
    TaskRunStatus.MISSED -> stringResource(R.string.proactive_status_missed)
    TaskRunStatus.SKIPPED -> stringResource(R.string.proactive_status_skipped)
    TaskRunStatus.NEEDS_AUTHORIZATION -> stringResource(R.string.proactive_status_needs_auth)
}

@Composable
private fun runStatusColor(status: TaskRunStatus): Color = when (status) {
    TaskRunStatus.COMPLETED -> paosSuccessContentColor()
    TaskRunStatus.RUNNING, TaskRunStatus.SCHEDULED -> paosInfoContentColor()
    TaskRunStatus.PARTIAL, TaskRunStatus.NEEDS_AUTHORIZATION, TaskRunStatus.MISSED, TaskRunStatus.SKIPPED -> paosWarningContentColor()
    TaskRunStatus.FAILED, TaskRunStatus.CANCELLED, TaskRunStatus.INTERRUPTED -> paosDangerContentColor()
}

@Composable
private fun GlobalPauseCard(globalPaused: Boolean, onChange: (Boolean) -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = PaosMotion.color(if (globalPaused) paosWarningContainerColor() else paosCardContainerColor()).value
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.proactive_global_pause_title),
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = stringResource(R.string.proactive_global_pause_desc),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = globalPaused,
                onCheckedChange = onChange,
                modifier = Modifier.testTag("switch_global_pause")
            )
        }
    }
}
