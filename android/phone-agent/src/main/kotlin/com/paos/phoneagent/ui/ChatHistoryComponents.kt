package com.paos.phoneagent.ui

import com.paos.locale.PaosReveal
import com.paos.locale.paosChange
import com.paos.locale.paosPress
import com.paos.locale.paosDisclosure
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.agent.core.ToolExecutionRecord
import com.paos.locale.AppLocaleManager
import com.paos.phoneagent.R
import com.paos.phoneagent.session.LiveToolStepUi
import com.paos.phoneagent.session.storage.ConversationSummary
import java.time.Instant

@Composable
fun CollapsibleToolStepsCard(
    toolRecords: List<ToolExecutionRecord>,
    liveSteps: List<LiveToolStepUi> = emptyList(),
    isLive: Boolean = false
) {
    val hasWarningOrFailure = toolRecords.any {
        it.outcomeUncertain || it.status == "BUSINESS_REJECTED" || it.status == "SUCCESS_EGRESS_DENIED" ||
            it.status.startsWith("DENIED") || it.status == "FAILED" || it.status == "USER_REJECTED"
    }
    var expanded by remember(isLive, toolRecords.size, liveSteps.size) {
        mutableStateOf(isLive || hasWarningOrFailure || toolRecords.size <= 2)
    }

    val headerText = if (isLive) {
        val completedCount = liveSteps.count {
            it.status !in setOf("PREPARED", "WAITING_APPROVAL", "EXECUTING", "WAITING_EGRESS")
        }
        stringResource(R.string.chat_tools_live_header, completedCount)
    } else {
        stringResource(R.string.chat_tools_done_header, toolRecords.size)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth(0.92f)
            .padding(bottom = 4.dp)
            .background(paosInfoContainerColor(), RoundedCornerShape(10.dp))
            .padding(8.dp)
            .testTag("card_tool_steps"),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .paosPress()
                .clickable { expanded = !expanded }
                .testTag("btn_toggle_tool_steps"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = headerText,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = paosInfoContentColor(),
                modifier = Modifier.weight(1f).paosChange(headerText)
            )
            Icon(
                imageVector = Icons.Default.ExpandMore,
                modifier = Modifier.size(18.dp).paosDisclosure(expanded),
                contentDescription = stringResource(
                    if (expanded) R.string.chat_tools_collapse else R.string.chat_tools_expand
                ),
                tint = paosInfoContentColor()
            )
        }

        PaosReveal(expanded) {
            val simpleMode = LocalSimpleMode.current
            if (isLive) {
                liveSteps.forEach { step ->
                    val statusColor = statusBadgeColor(step.status, step.outcomeUncertain, step.cloudEgressBlocked)
                    val statusLabel = stringResource(
                        LocalizedStatusFormatter.resolveLiveStepStatusResId(
                            step.status,
                            step.outcomeUncertain,
                            step.cloudEgressBlocked
                        )
                    )
                    val toolDisp = FriendlyLabels.toolLabel(step.aapToolName, simpleMode)
                    ToolStepRow(
                        originText = "${step.appName} • $toolDisp",
                        statusText = if (!simpleMode && step.durationMs > 0L) "$statusLabel • ${step.durationMs}ms" else statusLabel,
                        statusColor = statusColor,
                        isActive = step.status in setOf("PREPARED", "WAITING_APPROVAL", "EXECUTING", "WAITING_EGRESS"),
                        useMonospace = !simpleMode
                    )
                }
            } else {
                toolRecords.forEach { rec ->
                    val statusColor = statusBadgeColor(rec.status, rec.outcomeUncertain, rec.cloudEgressBlocked)
                    val statusLabel = LocalizedStatusFormatter.toolRecordStatusLabel(rec)
                    val toolDisp = FriendlyLabels.toolLabel(rec.aapToolName, simpleMode)
                    ToolStepRow(
                        originText = if (simpleMode) "${rec.appName} • $toolDisp" else rec.displayOrigin(),
                        statusText = if (simpleMode) statusLabel else "$statusLabel • ${rec.durationMs}ms",
                        statusColor = statusColor,
                        isActive = false,
                        useMonospace = !simpleMode
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolStepRow(
    originText: String,
    statusText: String,
    statusColor: Color,
    isActive: Boolean,
    useMonospace: Boolean = true
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(paosSubtleContainerColor(), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = originText,
            fontFamily = if (useMonospace) FontFamily.Monospace else FontFamily.Default,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (isActive) {
                CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp)
            }
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = statusColor,
                modifier = Modifier.paosChange(statusText)
            )
        }
    }
}

@Composable
private fun statusBadgeColor(status: String, outcomeUncertain: Boolean, cloudEgressBlocked: Boolean): Color = when {
    outcomeUncertain || status == "OUTCOME_UNKNOWN" || status == "TIMEOUT_OUTCOME_UNKNOWN" -> paosWarningContentColor()
    status == "BUSINESS_REJECTED" -> paosWarningContentColor()
    status == "SUCCESS_EGRESS_DENIED" -> paosSuccessContentColor()
    cloudEgressBlocked || status == "CLOUD_EGRESS_DENIED" -> paosWarningContentColor()
    status == "SUCCESS" || status == "REPLAYED" -> paosSuccessContentColor()
    status in setOf("PREPARED", "WAITING_APPROVAL", "EXECUTING", "WAITING_EGRESS") -> paosInfoContentColor()
    else -> paosDangerContentColor()
}

@Composable
fun ChatHistoryDialog(
    conversations: List<ConversationSummary>,
    activeConversationId: String?,
    onSelectConversation: (String) -> Unit,
    onNewChat: () -> Unit,
    onRenameConversation: (String, String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit
) {
    var renamingTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_chat_history"),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.history_title), fontWeight = FontWeight.Bold)
                TextButton(
                    onClick = {
                        onNewChat()
                        onDismiss()
                    },
                    modifier = Modifier.testTag("btn_history_new_chat")
                ) {
                    Icon(Icons.Default.AddComment, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.history_btn_new_chat))
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.history_privacy_retention_notice),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("txt_history_privacy_notice")
                )
                if (conversations.isEmpty()) {
                    Text(
                        text = stringResource(R.string.history_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("txt_history_empty")
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(conversations, key = { it.conversationId }) { conv ->
                            val isSelected = conv.conversationId == activeConversationId
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .paosPress()
                                .clickable {
                                        onSelectConversation(conv.conversationId)
                                        onDismiss()
                                    }
                                    .testTag("item_conv_${conv.conversationId}"),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) paosInfoContainerColor() else paosSubtleContainerColor()
                            )
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = conv.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = AppLocaleManager.formatIsoTimestamp(
                                            Instant.ofEpochMilli(conv.updatedAtEpochMs).toString(),
                                            context
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        renamingTarget = conv
                                        renameInput = conv.title
                                    },
                                    modifier = Modifier.size(32.dp).testTag("btn_rename_conv_${conv.conversationId}")
                                ) {
                                    Icon(
                                        Icons.Default.Edit,
                                        contentDescription = stringResource(R.string.cd_rename_conversation),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { onDeleteConversation(conv.conversationId) },
                                    modifier = Modifier.size(32.dp).testTag("btn_delete_conv_${conv.conversationId}")
                                ) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = stringResource(R.string.cd_delete_conversation),
                                        tint = paosDangerContentColor(),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_history_close")) {
                Text(stringResource(R.string.action_close))
            }
        },
        dismissButton = {
            if (conversations.isNotEmpty()) {
                TextButton(
                    onClick = { showClearConfirm = true },
                    colors = ButtonDefaults.textButtonColors(contentColor = paosDangerContentColor()),
                    modifier = Modifier.testTag("btn_history_clear_all")
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.history_btn_clear_all))
                }
            }
        }
    )

    val renameConv = renamingTarget
    if (renameConv != null) {
        AlertDialog(
            onDismissRequest = { renamingTarget = null },
            modifier = Modifier.testTag("dialog_rename_conversation"),
            title = { Text(stringResource(R.string.history_rename_title), fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text(stringResource(R.string.history_rename_field)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_rename_title")
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRenameConversation(renameConv.conversationId, renameInput)
                        renamingTarget = null
                    },
                    enabled = renameInput.isNotBlank(),
                    modifier = Modifier.testTag("btn_confirm_rename")
                ) {
                    Text(stringResource(R.string.history_btn_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingTarget = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            modifier = Modifier.testTag("dialog_clear_history_confirm"),
            title = { Text(stringResource(R.string.history_clear_confirm_title), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.history_clear_confirm_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        onClearAll()
                        showClearConfirm = false
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    modifier = Modifier.testTag("btn_confirm_clear_history")
                ) {
                    Text(stringResource(R.string.history_btn_delete))
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}
