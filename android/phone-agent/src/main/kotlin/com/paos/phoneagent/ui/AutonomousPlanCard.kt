package com.paos.phoneagent.ui

import com.paos.locale.PaosMotion
import com.paos.locale.PaosReveal
import com.paos.locale.paosChange
import com.paos.locale.PaosSwap
import com.paos.locale.paosPress
import com.paos.locale.paosDisclosure
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.PauseCircleOutline
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.phoneagent.R
import com.paos.phoneagent.session.ActiveAutonomousPlanUi
import com.paos.phoneagent.session.AutonomousPlanStepUi

/**
 * Phase 3.9 Event-driven Autonomous Task Plan Card embedded cleanly inside Chat.
 *
 * Design & honesty invariants:
 * - Driven strictly by real `AgentRunEvent`s from `AgentRuntime.events` (never simulated timers).
 * - Displays user goal, real step progress, replan badge, final verification status, and Stop control.
 * - In Simple Mode (`LocalSimpleMode.current == true`), detailed steps default to collapsed while
 *   safety, blocked, failure, and verification notices remain clearly visible.
 * - Never displays hidden model reasoning, raw JSON, or API keys.
 */
@Composable
fun AutonomousPlanCard(
    planUi: ActiveAutonomousPlanUi,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val simpleMode = LocalSimpleMode.current
    var expanded by rememberSaveable(planUi.planId, simpleMode) { mutableStateOf(!simpleMode) }
    val total = planUi.steps.size.coerceAtLeast(1)
    val completed = planUi.completedCount.coerceIn(0, total)
    val progressFraction = completed.toFloat() / total.toFloat()

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("card_autonomous_plan"),
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .paosPress()
                    .clickable { expanded = !expanded }
                    .testTag("btn_toggle_plan_steps"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.plan_card_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (!simpleMode && planUi.planRevision > 1) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = paosInfoContainerColor()
                            ) {
                                Text(
                                    text = stringResource(R.string.plan_card_revision, planUi.planRevision),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = paosInfoContentColor(),
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.plan_card_progress, completed, planUi.steps.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.paosChange(completed).testTag("text_plan_progress")
                        )
                    }
                    if (planUi.goalSummary.isNotBlank()) {
                        Text(
                            text = planUi.goalSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("text_plan_goal")
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (planUi.isRunning) {
                        TextButton(
                            onClick = onStop,
                            modifier = Modifier.testTag("btn_plan_stop")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.StopCircle,
                                contentDescription = stringResource(R.string.plan_card_stop),
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.plan_card_stop),
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.Filled.ExpandMore,
                        modifier = Modifier.paosDisclosure(expanded),
                        contentDescription = stringResource(if (expanded) R.string.plan_card_collapse else R.string.plan_card_expand),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val progress = PaosMotion.progress(progressFraction)
            LinearProgressIndicator(
                progress = { progress.value },
                modifier = Modifier.fillMaxWidth()
            )

            // Replan & verification badges (always shown even in Simple Mode when relevant)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (planUi.replanCount > 0) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = paosWarningContainerColor(),
                        modifier = Modifier.testTag("badge_plan_replanned")
                    ) {
                        Text(
                            text = stringResource(R.string.plan_card_replanned, planUi.replanCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = paosWarningContentColor(),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                planUi.verificationStatus?.let { status ->
                    VerificationStatusBadge(
                        status = status,
                        evidenceCount = planUi.verifiedEvidenceCount
                    )
                }
            }

            // Budget exhaustion safety notice (always visible even in Simple Mode!)
            planUi.budgetExhaustedKind?.let { kind ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = paosWarningContainerColor(),
                    modifier = Modifier.fillMaxWidth().testTag("banner_plan_budget_exhausted")
                ) {
                    Text(
                        text = stringResource(R.string.plan_card_budget_exhausted, kind),
                        style = MaterialTheme.typography.labelSmall,
                        color = paosWarningContentColor(),
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }

            PaosReveal(expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("list_plan_steps"),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    planUi.steps.forEachIndexed { idx, step ->
                        PlanStepRow(index = idx + 1, step = step, simpleMode = simpleMode)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlanStepRow(
    index: Int,
    step: AutonomousPlanStepUi,
    simpleMode: Boolean
) {
    val (icon, tint, statusRes) = when (step.status) {
        PlanStepStatus.COMPLETED -> Triple(Icons.Filled.CheckCircle, paosSuccessContentColor(), R.string.plan_step_completed)
        PlanStepStatus.IN_PROGRESS -> Triple(Icons.Filled.HourglassTop, paosInfoContentColor(), R.string.plan_step_in_progress)
        PlanStepStatus.WAITING_HANDOFF -> Triple(Icons.Filled.PauseCircleOutline, paosInfoContentColor(), R.string.plan_step_waiting_handoff)
        PlanStepStatus.WAITING_CLARIFICATION -> Triple(Icons.Filled.PauseCircleOutline, paosWarningContentColor(), R.string.plan_step_waiting_clarification)
        PlanStepStatus.FAILED -> Triple(Icons.Filled.ErrorOutline, paosDangerContentColor(), R.string.plan_step_failed)
        PlanStepStatus.BLOCKED -> Triple(Icons.Filled.PauseCircleOutline, paosWarningContentColor(), R.string.plan_step_blocked)
        PlanStepStatus.SKIPPED -> Triple(Icons.Filled.CheckCircle, MaterialTheme.colorScheme.onSurfaceVariant, R.string.plan_step_skipped)
        PlanStepStatus.CANCELLED -> Triple(Icons.Filled.PauseCircleOutline, MaterialTheme.colorScheme.onSurfaceVariant, R.string.plan_step_cancelled)
        PlanStepStatus.PENDING -> Triple(Icons.Filled.RadioButtonUnchecked, MaterialTheme.colorScheme.onSurfaceVariant, R.string.plan_step_pending)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("plan_step_${step.stepId}"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        PaosSwap(icon, Modifier.padding(top = 2.dp).size(16.dp)) { glyph ->
            Icon(glyph, contentDescription = stringResource(statusRes), tint = tint, modifier = Modifier.size(16.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "$index. ${step.title}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!simpleMode || step.status == PlanStepStatus.FAILED || step.status == PlanStepStatus.BLOCKED ||
                step.status == PlanStepStatus.WAITING_HANDOFF || step.status == PlanStepStatus.WAITING_CLARIFICATION
            ) {
                val statusLabel = stringResource(statusRes)
                val suffix = step.reasonCode?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                Text(
                    text = "$statusLabel$suffix",
                    style = MaterialTheme.typography.labelSmall,
                    color = tint
                )
            }
        }
    }
}

@Composable
private fun VerificationStatusBadge(
    status: GoalVerificationStatus,
    evidenceCount: Int
) {
    val (bg, fg, labelRes) = when (status) {
        GoalVerificationStatus.COMPLETED -> Triple(paosSuccessContainerColor(), paosSuccessContentColor(), R.string.plan_verify_completed)
        GoalVerificationStatus.PARTIALLY_COMPLETED -> Triple(paosWarningContainerColor(), paosWarningContentColor(), R.string.plan_verify_partial)
        GoalVerificationStatus.WAITING_HANDOFF -> Triple(paosInfoContainerColor(), paosInfoContentColor(), R.string.plan_verify_waiting_handoff)
        GoalVerificationStatus.WAITING_USER,
        GoalVerificationStatus.UNVERIFIED -> Triple(paosWarningContainerColor(), paosWarningContentColor(), if (status == GoalVerificationStatus.WAITING_USER) R.string.plan_verify_waiting_user else R.string.plan_verify_unverified)
        GoalVerificationStatus.FAILED -> Triple(paosDangerContainerColor(), paosDangerContentColor(), R.string.plan_verify_failed)
        GoalVerificationStatus.CANCELLED -> Triple(paosInfoContainerColor(), paosInfoContentColor(), R.string.plan_verify_cancelled)
        GoalVerificationStatus.INTERRUPTED -> Triple(paosWarningContainerColor(), paosWarningContentColor(), R.string.plan_verify_interrupted)
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        modifier = Modifier.paosChange(status).testTag("badge_plan_verification")
    ) {
        val label = stringResource(labelRes)
        val detail = if (evidenceCount > 0) {
            "$label · ${stringResource(R.string.plan_card_evidence_summary, evidenceCount)}"
        } else {
            label
        }
        Text(
            text = detail,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

/**
 * Phase 3.9 Section 10: Safe Checkpoint Recovery Banner.
 * Appears ONLY when an encrypted resumable checkpoint exists on disk; NEVER auto-resumes!
 */
@Composable
fun RecoverableCheckpointCard(
    checkpoint: AutonomousTaskCheckpoint,
    onResume: () -> Unit,
    onDismiss: () -> Unit,
    onOpenHandoffApp: ((appId: String, targetGrantScopeKey: String, handoffTaskId: String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val completed = checkpoint.plan?.completedStepCount ?: 0
    val total = checkpoint.plan?.steps?.size ?: 0
    val handoff = checkpoint.pendingHandoff
    val clarification = checkpoint.pendingClarification
    val isHandoff = handoff != null
    val isClarification = clarification != null
    val containerColor = if (isClarification) paosWarningContainerColor() else paosInfoContainerColor()
    val contentColor = if (isClarification) paosWarningContentColor() else paosInfoContentColor()
    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("card_recoverable_checkpoint"),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = when {
                    isHandoff -> stringResource(R.string.checkpoint_handoff_title, handoff!!.appName)
                    isClarification -> stringResource(R.string.checkpoint_clarification_title)
                    else -> stringResource(R.string.checkpoint_card_title)
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = contentColor
            )
            Text(
                text = checkpoint.userGoal,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (isClarification) {
                    stringResource(R.string.checkpoint_clarification_hint, completed, total)
                } else {
                    stringResource(R.string.checkpoint_card_progress, completed, total)
                },
                style = MaterialTheme.typography.labelSmall,
                color = contentColor
            )
            if (isClarification && clarification!!.question.isNotBlank()) {
                Text(
                    text = clarification.question,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("text_checkpoint_clarification_question")
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isHandoff && onOpenHandoffApp != null) {
                    OutlinedButton(
                        onClick = {
                            onOpenHandoffApp(handoff!!.appId, handoff.targetGrantScopeKey, handoff.handoffTaskId)
                        },
                        modifier = Modifier.testTag("btn_checkpoint_open_handoff")
                    ) {
                        Text(stringResource(R.string.apps_btn_open_app))
                    }
                }
                if (!isClarification) {
                    Button(
                        onClick = onResume,
                        modifier = Modifier.testTag("btn_resume_checkpoint")
                    ) {
                        Text(
                            if (isHandoff) stringResource(R.string.checkpoint_handoff_btn_resume)
                            else stringResource(R.string.checkpoint_btn_resume)
                        )
                    }
                }
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("btn_dismiss_checkpoint")
                ) {
                    Text(stringResource(R.string.checkpoint_btn_dismiss))
                }
            }
        }
    }
}
