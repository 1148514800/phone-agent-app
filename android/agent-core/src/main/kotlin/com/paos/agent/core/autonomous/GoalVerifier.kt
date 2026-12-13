package com.paos.agent.core.autonomous

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.protocol.AapCodec
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Evidence-first Goal Verifier (Phase 3.9 Section 8).
 *
 * Security & honesty invariants:
 * - NEVER declares [GoalVerificationStatus.COMPLETED] based solely on model prose!
 * - Programmatically verifies evidence existence, execution states, permissions, business rejections,
 *   and unresolved writes BEFORE consulting optional model semantic verification.
 * - Optional model semantic verification can ONLY downgrade COMPLETED -> PARTIALLY_COMPLETED / UNVERIFIED / FAILED,
 *   never fabricate evidence or upgrade a missing-evidence/failed run to COMPLETED.
 * - Clearly distinguishes write-succeeded vs. goal-unverified when read verification lacks permission
 *   or cloud data egress was denied.
 */
class GoalVerifier(
    private val modelTimeoutMs: Long = 20_000L
) {
    suspend fun verify(
        userGoal: String,
        plan: TaskPlan,
        evidenceRefs: List<TaskEvidenceRef>,
        hasUncertainWrite: Boolean,
        cancelled: Boolean,
        interrupted: Boolean,
        budgetExhaustedReason: String?,
        modelProvider: ModelProvider?,
        budget: ExecutionBudgetTracker,
        livePolicyRecheck: (() -> String?)?,
        allowSemanticCheck: Boolean = true
    ): GoalVerificationReport {
        val verifiedToolEvidence = evidenceRefs.filter {
            !it.outcomeUncertain && !it.businessRejected && !it.permissionDenied &&
                (it.status == "SUCCESS" || it.status == "REPLAYED" || it.status == "SUCCESS_EGRESS_DENIED")
        }
        val committedWrites = evidenceRefs.filter { it.writeCommitted }
        val completedSteps = plan.steps.filter { it.status == PlanStepStatus.COMPLETED }
        val failedOrBlockedSteps = plan.steps.filter { it.status == PlanStepStatus.FAILED || it.status == PlanStepStatus.BLOCKED }
        val pendingSteps = plan.steps.filter { it.status == PlanStepStatus.PENDING || it.status == PlanStepStatus.IN_PROGRESS }

        // 1. Hard programmatic terminal states
        if (hasUncertainWrite || evidenceRefs.any { it.outcomeUncertain }) {
            return GoalVerificationReport(
                status = GoalVerificationStatus.WAITING_USER,
                summary = "At least one write operation has OUTCOME_UNKNOWN. User confirmation or safe same-key retry is required before continuing.",
                verifiedEvidenceCount = verifiedToolEvidence.size,
                writeCommittedCount = committedWrites.size,
                unverifiedReasonCode = "OUTCOME_UNKNOWN_WRITE"
            )
        }
        if (interrupted) {
            return GoalVerificationReport(
                status = GoalVerificationStatus.INTERRUPTED,
                summary = "Task was interrupted before completion (${completedSteps.size}/${plan.steps.size} steps completed).",
                verifiedEvidenceCount = verifiedToolEvidence.size,
                writeCommittedCount = committedWrites.size,
                unverifiedReasonCode = "TASK_INTERRUPTED"
            )
        }
        if (cancelled) {
            return GoalVerificationReport(
                status = GoalVerificationStatus.CANCELLED,
                summary = "Task was cancelled (${completedSteps.size}/${plan.steps.size} steps completed).",
                verifiedEvidenceCount = verifiedToolEvidence.size,
                writeCommittedCount = committedWrites.size,
                unverifiedReasonCode = "TASK_CANCELLED"
            )
        }

        // 2. Check for write succeeded but read-only verification / egress blocked
        val readVerifyDeniedAfterWrite = committedWrites.isNotEmpty() &&
            (evidenceRefs.any { it.sideEffect == SideEffect.READ_ONLY && it.permissionDenied } ||
                committedWrites.any { it.cloudEgressBlocked })

        // 3. Check if steps that declared tool actions actually produced tool evidence (anti-hallucination gate!)
        val toolExpectedSteps = plan.steps.filter { it.suggestedTools.isNotEmpty() }
        val completedStepsMissingEvidence = toolExpectedSteps.filter { st ->
            st.status == PlanStepStatus.COMPLETED &&
                evidenceRefs.none { ev ->
                    ev.stepId == st.stepId &&
                        (ev.status == "SUCCESS" || ev.status == "REPLAYED" || ev.status == "SUCCESS_EGRESS_DENIED")
                }
        }

        if (failedOrBlockedSteps.isNotEmpty() || pendingSteps.isNotEmpty() || budgetExhaustedReason != null) {
            // Check specifically whether writes succeeded and only a trailing read verification step failed due to permission
            val onlyReadVerifyFailed = committedWrites.isNotEmpty() &&
                pendingSteps.isEmpty() &&
                failedOrBlockedSteps.all { st ->
                    st.errorCode == "DENIED_PERMISSION" || st.errorCode == "USER_REJECTED" ||
                        st.evidenceRefs.any { it.sideEffect == SideEffect.READ_ONLY && it.permissionDenied }
                } &&
                plan.steps.filter { it !in failedOrBlockedSteps }.all { it.isTerminalSuccess }

            if (onlyReadVerifyFailed) {
                return GoalVerificationReport(
                    status = GoalVerificationStatus.UNVERIFIED,
                    summary = "Write operation(s) succeeded (${committedWrites.size}), but post-write verification could not run due to missing read permission.",
                    verifiedEvidenceCount = verifiedToolEvidence.size,
                    writeCommittedCount = committedWrites.size,
                    writeCommittedButUnverified = true,
                    unverifiedReasonCode = "VERIFICATION_PERMISSION_DENIED"
                )
            }

            val waitingForPermission = failedOrBlockedSteps.any {
                it.errorCode == "DENIED_PERMISSION" || it.errorCode == "USER_REJECTED"
            } && completedSteps.isEmpty()

            val status = when {
                completedSteps.isNotEmpty() || committedWrites.isNotEmpty() -> GoalVerificationStatus.PARTIALLY_COMPLETED
                waitingForPermission -> GoalVerificationStatus.WAITING_USER
                else -> GoalVerificationStatus.FAILED
            }
            val reason = budgetExhaustedReason
                ?: failedOrBlockedSteps.firstOrNull()?.errorCode
                ?: "INCOMPLETE_STEPS"
            return GoalVerificationReport(
                status = status,
                summary = "Completed ${completedSteps.size}/${plan.steps.size} steps (${verifiedToolEvidence.size} verified tool actions; reason=$reason).",
                verifiedEvidenceCount = verifiedToolEvidence.size,
                writeCommittedCount = committedWrites.size,
                unverifiedReasonCode = reason
            )
        }

        // 4. All steps marked COMPLETED — enforce programmatic evidence existence!
        if (toolExpectedSteps.isNotEmpty() && completedStepsMissingEvidence.isNotEmpty()) {
            return GoalVerificationReport(
                status = GoalVerificationStatus.UNVERIFIED,
                summary = "Model claimed completion, but ${completedStepsMissingEvidence.size} tool-requiring step(s) have NO verified tool execution evidence.",
                verifiedEvidenceCount = verifiedToolEvidence.size,
                writeCommittedCount = committedWrites.size,
                unverifiedReasonCode = "MISSING_TOOL_EVIDENCE"
            )
        }

        if (readVerifyDeniedAfterWrite) {
            return GoalVerificationReport(
                status = GoalVerificationStatus.UNVERIFIED,
                summary = "Write operation(s) succeeded (${committedWrites.size}), but result/verification data was withheld or unverified.",
                verifiedEvidenceCount = verifiedToolEvidence.size,
                writeCommittedCount = committedWrites.size,
                writeCommittedButUnverified = true,
                unverifiedReasonCode = "WRITE_COMMITTED_VERIFICATION_RESTRICTED"
            )
        }

        // 5. Optional bounded semantic verification using privacy-safe evidence metadata ONLY.
        if (allowSemanticCheck &&
            modelProvider != null &&
            livePolicyRecheck?.invoke() == null &&
            budget.canStartModelCall() is BudgetCheckResult.Allowed
        ) {
            val semantic = runOptionalSemanticCheck(
                userGoal = userGoal,
                plan = plan,
                evidenceRefs = verifiedToolEvidence,
                modelProvider = modelProvider,
                budget = budget,
                livePolicyRecheck = livePolicyRecheck
            )
            if (semantic != null && !semantic.goalSatisfied) {
                val downgraded = if (verifiedToolEvidence.isNotEmpty() || committedWrites.isNotEmpty()) {
                    GoalVerificationStatus.PARTIALLY_COMPLETED
                } else {
                    GoalVerificationStatus.UNVERIFIED
                }
                return GoalVerificationReport(
                    status = downgraded,
                    summary = semantic.reason.ifBlank { "Semantic goal verification identified unmet criteria." },
                    verifiedEvidenceCount = verifiedToolEvidence.size,
                    writeCommittedCount = committedWrites.size,
                    unverifiedReasonCode = "SEMANTIC_CRITERIA_UNMET",
                    semanticCheckPerformed = true
                )
            }
            if (semantic != null) {
                return GoalVerificationReport(
                    status = GoalVerificationStatus.COMPLETED,
                    summary = semantic.reason.ifBlank {
                        "Verified ${completedSteps.size}/${plan.steps.size} steps with ${verifiedToolEvidence.size} tool evidence record(s)."
                    },
                    verifiedEvidenceCount = verifiedToolEvidence.size,
                    writeCommittedCount = committedWrites.size,
                    semanticCheckPerformed = true
                )
            }
        }

        return GoalVerificationReport(
            status = GoalVerificationStatus.COMPLETED,
            summary = "Verified ${completedSteps.size}/${plan.steps.size} steps with ${verifiedToolEvidence.size} real tool execution evidence record(s).",
            verifiedEvidenceCount = verifiedToolEvidence.size,
            writeCommittedCount = committedWrites.size,
            semanticCheckPerformed = false
        )
    }

    private data class SemanticVerdict(val goalSatisfied: Boolean, val reason: String)

    private suspend fun runOptionalSemanticCheck(
        userGoal: String,
        plan: TaskPlan,
        evidenceRefs: List<TaskEvidenceRef>,
        modelProvider: ModelProvider,
        budget: ExecutionBudgetTracker,
        livePolicyRecheck: (() -> String?)?
    ): SemanticVerdict? {
        currentCoroutineContext().ensureActive()
        if (livePolicyRecheck?.invoke() != null) return null
        val remainingMs = budget.remainingActiveDurationMs()
        if (remainingMs < 1_000L) return null

        val prompt = buildString {
            appendLine("Verify whether the recorded execution evidence satisfies the user's original goal.")
            appendLine("Return ONLY JSON: {\"goalSatisfied\": true|false, \"reason\": \"concise factual summary\"}")
            appendLine("Original Goal: ${userGoal.trim().take(400)}")
            if (plan.successCriteria.isNotEmpty()) {
                appendLine("Success Criteria: ${plan.successCriteria.joinToString("; ")}")
            }
            appendLine("Completed Steps:")
            for (st in plan.steps) {
                appendLine("- ${st.stepId} [${st.status.name}]: ${st.stepGoal} | summary=${st.summary?.take(180).orEmpty()}")
            }
            appendLine("Verified Tool Evidence Metadata:")
            for (ev in evidenceRefs) {
                appendLine("- step=${ev.stepId} app=${ev.appId} tool=${ev.aapToolName} sideEffect=${ev.sideEffect.name} status=${ev.status} writeCommitted=${ev.writeCommitted}")
            }
        }

        val timeout = modelTimeoutMs.coerceAtMost(remainingMs).coerceAtLeast(1_000L)
        val startNs = System.nanoTime()
        budget.recordModelCalls(1)
        val req = ModelRequest(
            messages = listOf(
                ModelMessage(
                    role = ChatRole.SYSTEM,
                    content = "You are a strict goal verifier. Judge ONLY from factual step summaries and tool evidence. Return ONLY JSON."
                ),
                ModelMessage(role = ChatRole.USER, content = prompt)
            ),
            tools = emptyList(),
            maxOutputTokens = 256,
            timeoutMs = timeout,
            cloudSendRecheck = livePolicyRecheck
        )
        val res = try {
            withTimeout(timeout) {
                if (livePolicyRecheck?.invoke() != null) return@withTimeout null
                if (modelProvider.streamingEnabled) {
                    modelProvider.completeStream(req) { _ -> }
                } else {
                    modelProvider.complete(req)
                }
            }
        } catch (ce: CancellationException) {
            if (ce is kotlinx.coroutines.TimeoutCancellationException) {
                runCatching { modelProvider.cancelActiveRequest() }
                null
            } else {
                throw ce
            }
        } finally {
            budget.recordActiveDurationMs((System.nanoTime() - startNs) / 1_000_000L)
        }
        val success = res as? ModelResult.Success ?: return null
        val jsonStr = PlanValidator.extractJsonObject(success.assistantText.orEmpty()) ?: return null
        val obj = runCatching { AapCodec.json.parseToJsonElement(jsonStr).jsonObject }.getOrNull() ?: return null
        val satisfied = obj["goalSatisfied"]?.jsonPrimitive?.booleanOrNull ?: return null
        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().take(240)
        return SemanticVerdict(satisfied, reason)
    }
}
