package com.paos.phoneagent.ui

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
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import com.paos.phoneagent.voice.VoiceInputPhase
import com.paos.phoneagent.voice.VoiceInputUiState
import com.paos.phoneagent.voice.VoiceNoticeCode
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
            .background(Color(0xFFEEF2FF), RoundedCornerShape(10.dp))
            .padding(8.dp)
            .testTag("card_tool_steps"),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .testTag("btn_toggle_tool_steps"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = headerText,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF1E3A8A),
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = stringResource(
                    if (expanded) R.string.chat_tools_collapse else R.string.chat_tools_expand
                ),
                tint = Color(0xFF1E3A8A),
                modifier = Modifier.size(18.dp)
            )
        }

        if (expanded) {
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
                    ToolStepRow(
                        originText = "${step.appName} • ${step.aapToolName}",
                        statusText = if (step.durationMs > 0L) "$statusLabel • ${step.durationMs}ms" else statusLabel,
                        statusColor = statusColor,
                        isActive = step.status in setOf("PREPARED", "WAITING_APPROVAL", "EXECUTING", "WAITING_EGRESS")
                    )
                }
            } else {
                toolRecords.forEach { rec ->
                    val statusColor = statusBadgeColor(rec.status, rec.outcomeUncertain, rec.cloudEgressBlocked)
                    val statusLabel = LocalizedStatusFormatter.toolRecordStatusLabel(rec)
                    ToolStepRow(
                        originText = rec.displayOrigin(),
                        statusText = "$statusLabel • ${rec.durationMs}ms",
                        statusColor = statusColor,
                        isActive = false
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
    isActive: Boolean
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFFF1F5F9), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = originText,
            fontFamily = FontFamily.Monospace,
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
                color = statusColor
            )
        }
    }
}

private fun statusBadgeColor(status: String, outcomeUncertain: Boolean, cloudEgressBlocked: Boolean): Color = when {
    outcomeUncertain || status == "OUTCOME_UNKNOWN" || status == "TIMEOUT_OUTCOME_UNKNOWN" -> Color(0xFFC2410C)
    status == "BUSINESS_REJECTED" -> Color(0xFFB45309)
    status == "SUCCESS_EGRESS_DENIED" -> Color(0xFF15803D)
    cloudEgressBlocked || status == "CLOUD_EGRESS_DENIED" -> Color(0xFFB45309)
    status == "SUCCESS" || status == "REPLAYED" -> Color(0xFF15803D)
    status in setOf("PREPARED", "WAITING_APPROVAL", "EXECUTING", "WAITING_EGRESS") -> Color(0xFF1D4ED8)
    else -> Color(0xFFB91C1C)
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
                                    .clickable {
                                        onSelectConversation(conv.conversationId)
                                        onDismiss()
                                    }
                                    .testTag("item_conv_${conv.conversationId}"),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) Color(0xFFDBEAFE) else Color(0xFFF8FAFC)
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
                                        tint = Color(0xFFB91C1C),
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
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFB91C1C)),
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
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C)),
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

@Composable
fun VoiceInputStatusBar(
    voiceState: VoiceInputUiState,
    onDone: () -> Unit,
    onCancel: () -> Unit,
    onDismissNotice: () -> Unit
) {
    if (voiceState.isActive) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFFFEF3C7))
                .padding(horizontal = 14.dp, vertical = 8.dp)
                .testTag("bar_voice_listening"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.Mic, contentDescription = null, tint = Color(0xFFB45309), modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        text = stringResource(
                            if (voiceState.phase == VoiceInputPhase.PROCESSING) R.string.voice_status_processing
                            else R.string.voice_status_listening
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF92400E)
                    )
                    if (voiceState.partialTranscript.isNotBlank()) {
                        Text(
                            text = voiceState.partialTranscript,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF78350F),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onDone, modifier = Modifier.testTag("btn_voice_done")) {
                    Text(stringResource(R.string.voice_btn_done))
                }
                TextButton(onClick = onCancel, modifier = Modifier.testTag("btn_voice_cancel")) {
                    Text(stringResource(R.string.voice_btn_cancel), color = Color(0xFFB91C1C))
                }
            }
        }
    } else if (voiceState.noticeCode != null) {
        val noticeRes = when (voiceState.noticeCode) {
            VoiceNoticeCode.PERMISSION_DENIED -> R.string.voice_notice_permission_denied
            VoiceNoticeCode.SERVICE_UNAVAILABLE -> R.string.voice_notice_unavailable
            VoiceNoticeCode.NO_SPEECH_MATCH -> R.string.voice_notice_no_match
            VoiceNoticeCode.RECOGNITION_ERROR -> R.string.voice_notice_error
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFFFFF7ED))
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .testTag("bar_voice_notice"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(noticeRes),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF9A3412),
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onDismissNotice) {
                Text(stringResource(R.string.action_close))
            }
        }
    }
}

@Composable
fun VoiceOnlineConsentDialog(
    onAgree: () -> Unit,
    onDecline: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDecline,
        modifier = Modifier.testTag("dialog_voice_online_consent"),
        title = { Text(stringResource(R.string.voice_online_consent_title), fontWeight = FontWeight.Bold) },
        text = { Text(stringResource(R.string.voice_online_consent_body)) },
        confirmButton = {
            Button(onClick = onAgree, modifier = Modifier.testTag("btn_voice_consent_agree")) {
                Text(stringResource(R.string.voice_online_consent_agree))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDecline, modifier = Modifier.testTag("btn_voice_consent_cancel")) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
