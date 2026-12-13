package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunEvent
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.AgentRunStatusSnapshot
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.PendingWriteRetry
import com.paos.agent.core.RunState
import com.paos.agent.core.TokenUsage
import com.paos.agent.core.ToolExecutionRecord
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID

/**
 * Pure-JVM Autonomous Planning & Execution Orchestrator (Phase 3.9).
 *
 * Architectural guarantees:
 * - Sits directly above the existing [AgentRuntime] and [com.paos.agent.core.SecureToolExecutor].
 * - NEVER creates a second tool execution pipeline or bypasses permissions, approvals, schema
 *   validation, idempotency, Cloud Egress gates, ModelRoutingPolicy, or PendingWriteJournal.
 * - Shares one unified [ExecutionBudgetTracker], one `logicalRunId`, one [AgentRuntime.events]
 *   stream, and live [AgentRunExecutionPolicy.livePolicyRecheck] across routing, planning,
 *   serial step execution, dynamic replanning, goal verification, and safe checkpoint recovery.
 */
class AutonomousTaskOrchestrator(
    private val runtime: AgentRuntime,
    private val router: TaskRouter = TaskRouter(),
    private val planningEngine: PlanningEngine = PlanningEngine(),
    private val goalVerifier: GoalVerifier = GoalVerifier(),
    private val defaultBudgetConfig: AutonomousExecutionBudgetConfig = AutonomousExecutionBudgetConfig()
) {
    suspend fun execute(
        userGoal: String,
        priorMessages: List<ModelMessage>,
        modelProvider: ModelProvider,
        executionPolicy: AgentRunExecutionPolicy = AgentRunExecutionPolicy.INTERACTIVE_DEFAULT,
        conversationId: String = "ephemeral",
        budgetConfig: AutonomousExecutionBudgetConfig = defaultBudgetConfig,
        checkpointSink: TaskCheckpointSink? = null,
        enableSemanticVerification: Boolean = true,
        forcePath: TaskExecutionPath? = null
    ): AutonomousExecutionResult {
        val taskId = "task-${UUID.randomUUID().toString().take(10)}"
        val logicalRunId = executionPolicy.runIdOverride?.takeIf { it.isNotBlank() }
            ?: "auto-${UUID.randomUUID().toString().take(10)}"
        val budget = ExecutionBudgetTracker(budgetConfig)

        val initialCatalog = discoverLiveCatalog(executionPolicy, modelProvider)
        val routeDecision = if (forcePath == TaskExecutionPath.FAST || forcePath == TaskExecutionPath.SLOW) {
            TaskRouteDecision(forcePath, "FORCED_${forcePath.name}")
        } else {
            router.routeInitial(userGoal, initialCatalog, modelProvider.capabilities)
        }

        runtime.publishEvent { ts, seq -> AgentRunEvent.RunStarted(logicalRunId, ts, seq) }
        runtime.publishEvent { ts, seq ->
            AgentRunEvent.TaskRouted(
                runId = logicalRunId,
                timestampMs = ts,
                sequence = seq,
                taskId = taskId,
                path = routeDecision.path.name,
                reasonCode = routeDecision.reasonCode
            )
        }

        // === FAST PATH (zero extra LLM planning overhead) ===
        if (routeDecision.path == TaskExecutionPath.FAST) {
            val fastStartNs = System.nanoTime()
            val fastResult = runtime.executeRun(
                userMessage = userGoal,
                priorMessages = priorMessages,
                modelProvider = modelProvider,
                executionPolicy = executionPolicy.copy(
                    runIdOverride = logicalRunId,
                    emitOuterLifecycleEvents = false
                )
            )
            budget.recordModelCalls(fastResult.totalModelTurns)
            budget.recordToolCalls(fastResult.totalToolCalls)
            budget.recordActiveDurationMs((System.nanoTime() - fastStartNs) / 1_000_000L)

            val escalation = if (forcePath == TaskExecutionPath.FAST || fastResult.finalState == RunState.COMPLETED) {
                FastToSlowEscalationDecision(false, "FAST_PATH_COMPLETED")
            } else {
                val liveCatalogAfterFast = discoverLiveCatalog(executionPolicy, modelProvider)
                router.evaluateMidRunEscalation(userGoal, fastResult, liveCatalogAfterFast, modelProvider.capabilities)
            }

            if (escalation.shouldEscalate &&
                executionPolicy.livePolicyRecheck?.invoke() == null &&
                !runtime.hasUnresolvedWrite() &&
                budget.canStartModelCall() is BudgetCheckResult.Allowed
            ) {
                runtime.publishEvent { ts, seq ->
                    AgentRunEvent.TaskEscalatedToSlowPath(
                        runId = logicalRunId,
                        timestampMs = ts,
                        sequence = seq,
                        taskId = taskId,
                        reasonCode = escalation.reasonCode,
                        preservedToolCount = fastResult.toolRecords.size
                    )
                }
                val preservedEvidence = fastResult.toolRecords.map { rec ->
                    TaskEvidenceRef.fromToolRecord("fast-prior", rec)
                }
                val preservedSteps = if (preservedEvidence.any { it.writeCommitted || it.status == "SUCCESS" || it.status == "REPLAYED" }) {
                    listOf(
                        PlanStep(
                            stepId = "fast-prior",
                            stepGoal = "Prior actions executed before escalation",
                            status = PlanStepStatus.COMPLETED,
                            summary = "Completed ${preservedEvidence.count { it.status == "SUCCESS" || it.status == "REPLAYED" || it.status == "SUCCESS_EGRESS_DENIED" }} prior action(s).",
                            evidenceRefs = preservedEvidence
                        )
                    )
                } else {
                    emptyList()
                }
                return executeSlowPath(
                    taskId = taskId,
                    logicalRunId = logicalRunId,
                    conversationId = conversationId,
                    userGoal = userGoal,
                    priorMessages = priorMessages,
                    modelProvider = modelProvider,
                    executionPolicy = executionPolicy,
                    executionPath = TaskExecutionPath.FAST_ESCALATED_TO_SLOW,
                    routingReasonCode = escalation.reasonCode,
                    budget = budget,
                    initialPlan = null,
                    preservedCompletedSteps = preservedSteps,
                    priorToolRecords = fastResult.toolRecords,
                    priorEvidenceRefs = preservedEvidence,
                    priorEgressGrants = fastResult.egressProvenanceUsed,
                    priorUsedOneTimeEgress = fastResult.usedOneTimeEgress,
                    observedAppGenerations = mutableMapOf(),
                    checkpointSink = checkpointSink,
                    enableSemanticVerification = enableSemanticVerification,
                    escalationReason = "${escalation.reasonCode}: ${fastResult.errorMessage.orEmpty()}"
                )
            }

            // Fast Path finished without escalation — emit outer terminal event cleanly.
            emitTerminalRunEvent(logicalRunId, fastResult)
            val evidence = fastResult.toolRecords.map { TaskEvidenceRef.fromToolRecord("fast", it) }
            val verification = buildFastPathVerification(fastResult, evidence)
            return AutonomousExecutionResult(
                taskId = taskId,
                logicalRunId = logicalRunId,
                executionPath = TaskExecutionPath.FAST,
                routingReasonCode = routeDecision.reasonCode,
                plan = null,
                verification = verification,
                budgetUsage = budget.snapshot(),
                evidenceRefs = evidence,
                runResult = fastResult,
                checkpoint = null
            )
        }

        // === SLOW PATH (Plan -> Execute -> Observe -> Replan -> Verify) ===
        return executeSlowPath(
            taskId = taskId,
            logicalRunId = logicalRunId,
            conversationId = conversationId,
            userGoal = userGoal,
            priorMessages = priorMessages,
            modelProvider = modelProvider,
            executionPolicy = executionPolicy,
            executionPath = TaskExecutionPath.SLOW,
            routingReasonCode = routeDecision.reasonCode,
            budget = budget,
            initialPlan = null,
            preservedCompletedSteps = emptyList(),
            priorToolRecords = emptyList(),
            priorEvidenceRefs = emptyList(),
            priorEgressGrants = emptySet(),
            priorUsedOneTimeEgress = false,
            observedAppGenerations = mutableMapOf(),
            checkpointSink = checkpointSink,
            enableSemanticVerification = enableSemanticVerification,
            escalationReason = null
        )
    }

    /**
     * Explicitly resumes a previously interrupted/partially-completed task checkpoint ONLY upon user action.
     *
     * Security invariants (Phase 3.9 Section 10):
     * - Refuses continuation if an unresolved [com.paos.agent.core.WriteOperationState.OUTCOME_UNKNOWN] write exists.
     * - Re-verifies [AgentRunExecutionPolicy.livePolicyRecheck] and live [CapabilityCatalog].
     * - Verifies live APP `instanceGeneration` for any APP that had committed writes prior to interruption.
     * - Never re-executes steps already marked [PlanStepStatus.COMPLETED] with confirmed writes.
     */
    suspend fun resumeFromCheckpoint(
        checkpoint: AutonomousTaskCheckpoint,
        modelProvider: ModelProvider,
        executionPolicy: AgentRunExecutionPolicy = AgentRunExecutionPolicy.INTERACTIVE_DEFAULT,
        budgetConfig: AutonomousExecutionBudgetConfig = defaultBudgetConfig,
        checkpointSink: TaskCheckpointSink? = null,
        enableSemanticVerification: Boolean = true
    ): AutonomousExecutionResult {
        val logicalRunId = executionPolicy.runIdOverride?.takeIf { it.isNotBlank() }
            ?: "resume-${UUID.randomUUID().toString().take(10)}"
        val budget = ExecutionBudgetTracker(
            config = budgetConfig,
            initialModelCalls = checkpoint.budgetUsage.modelCallsUsed.coerceAtMost(budgetConfig.maxModelCalls),
            initialToolCalls = checkpoint.budgetUsage.toolCallsUsed.coerceAtMost(budgetConfig.maxToolCalls),
            initialReplans = checkpoint.budgetUsage.replansUsed.coerceAtMost(budgetConfig.maxReplans),
            initialActiveElapsedMs = checkpoint.budgetUsage.activeElapsedMs.coerceAtMost(budgetConfig.maxActiveDurationMs)
        )

        runtime.publishEvent { ts, seq -> AgentRunEvent.RunStarted(logicalRunId, ts, seq) }

        fun refuseResume(code: String, message: String, status: GoalVerificationStatus): AutonomousExecutionResult {
            val runRes = AgentRunResult(
                runId = logicalRunId,
                finalState = RunState.FAILED,
                assistantMessage = message,
                toolRecords = emptyList(),
                errorMessage = "$code: $message",
                hasUncertainWrite = runtime.hasUnresolvedWrite() || checkpoint.hasUncertainWrite,
                pendingWriteRetry = runtime.unresolvedWrite.value
            )
            val report = GoalVerificationReport(
                status = status,
                summary = message,
                verifiedEvidenceCount = checkpoint.evidenceRefs.count { it.status == "SUCCESS" || it.status == "REPLAYED" },
                writeCommittedCount = checkpoint.evidenceRefs.count { it.writeCommitted },
                unverifiedReasonCode = code
            )
            emitTerminalRunEvent(logicalRunId, runRes)
            return AutonomousExecutionResult(
                taskId = checkpoint.taskId,
                logicalRunId = logicalRunId,
                executionPath = checkpoint.path,
                routingReasonCode = "CHECKPOINT_RESUME_BLOCKED_$code",
                plan = checkpoint.plan,
                verification = report,
                budgetUsage = budget.snapshot(),
                evidenceRefs = checkpoint.evidenceRefs,
                runResult = runRes,
                checkpoint = checkpoint.copy(status = status, lastErrorCode = code)
            )
        }

        if (checkpoint.plan == null) {
            return refuseResume("NO_PLAN_TO_RESUME", "Checkpoint contains no executable plan.", GoalVerificationStatus.FAILED)
        }
        if (checkpoint.hasUncertainWrite || runtime.hasUnresolvedWrite()) {
            return refuseResume(
                "UNRESOLVED_WRITE_BLOCKS_RESUME",
                "Cannot resume while an OUTCOME_UNKNOWN write is unresolved. Use Safe Retry or Mark Resolved first.",
                GoalVerificationStatus.WAITING_USER
            )
        }
        executionPolicy.livePolicyRecheck?.invoke()?.let { denial ->
            return refuseResume("POLICY_REVOKED", "Resume blocked by live authorization policy ($denial).", GoalVerificationStatus.CANCELLED)
        }

        // Verify live APP instance generations for any APP that already had committed writes in this checkpoint
        val liveCatalog = discoverLiveCatalog(executionPolicy, modelProvider)
        val liveToolsByScope = liveCatalog.registry.registeredTools.groupBy { it.tool.trustRef.grantScopeKey }
        val committedAppIds = checkpoint.evidenceRefs.filter { it.writeCommitted }.map { it.appId }.toSet()
        for ((scopeKey, recordedGen) in checkpoint.observedAppInstanceGenerations) {
            val matchingTool = liveToolsByScope[scopeKey]?.firstOrNull()?.tool
            if (matchingTool == null) {
                if (checkpoint.evidenceRefs.any { it.writeCommitted && scopeKey.endsWith("|${it.appId}") }) {
                    return refuseResume(
                        "APP_UNAVAILABLE_ON_RESUME",
                        "An app with previously committed writes is no longer connected or authorized. Re-verify permissions before resuming.",
                        GoalVerificationStatus.WAITING_USER
                    )
                }
                continue
            }
            val liveGen = runCatching { runtime.secureExecutor.queryAppInstanceGeneration(matchingTool.trustRef) }.getOrNull()
            if (matchingTool.trustRef.appId in committedAppIds && liveGen != null && liveGen != recordedGen) {
                return refuseResume(
                    "APP_INSTANCE_CHANGED",
                    "Target app '${matchingTool.trustRef.appName}' data was cleared or reset since interruption (instance generation changed). Refused automatic resume.",
                    GoalVerificationStatus.WAITING_USER
                )
            }
        }

        // Reset any IN_PROGRESS step back to PENDING (unless it had a committed write, in which case keep it COMPLETED!)
        val normalizedPlan = checkpoint.plan.copy(
            steps = checkpoint.plan.steps.map { st ->
                when {
                    st.status == PlanStepStatus.IN_PROGRESS && st.evidenceRefs.any { it.writeCommitted } ->
                        st.copy(status = PlanStepStatus.COMPLETED)
                    st.status == PlanStepStatus.IN_PROGRESS ->
                        st.copy(status = PlanStepStatus.PENDING)
                    else -> st
                }
            }
        )

        return executeSlowPath(
            taskId = checkpoint.taskId,
            logicalRunId = logicalRunId,
            conversationId = checkpoint.conversationId,
            userGoal = checkpoint.userGoal,
            priorMessages = emptyList(),
            modelProvider = modelProvider,
            executionPolicy = executionPolicy,
            executionPath = checkpoint.path,
            routingReasonCode = "EXPLICIT_CHECKPOINT_RESUME",
            budget = budget,
            initialPlan = normalizedPlan,
            preservedCompletedSteps = normalizedPlan.steps.filter { it.status == PlanStepStatus.COMPLETED },
            priorToolRecords = emptyList(),
            priorEvidenceRefs = (checkpoint.evidenceRefs + normalizedPlan.steps.flatMap { it.evidenceRefs })
                .distinctBy { "${it.stepId}:${it.toolCallId}" },
            priorEgressGrants = emptySet(),
            priorUsedOneTimeEgress = false,
            observedAppGenerations = checkpoint.observedAppInstanceGenerations.toMutableMap(),
            checkpointSink = checkpointSink,
            enableSemanticVerification = enableSemanticVerification,
            escalationReason = null
        )
    }

    private suspend fun executeSlowPath(
        taskId: String,
        logicalRunId: String,
        conversationId: String,
        userGoal: String,
        priorMessages: List<ModelMessage>,
        modelProvider: ModelProvider,
        executionPolicy: AgentRunExecutionPolicy,
        executionPath: TaskExecutionPath,
        routingReasonCode: String,
        budget: ExecutionBudgetTracker,
        initialPlan: TaskPlan?,
        preservedCompletedSteps: List<PlanStep>,
        priorToolRecords: List<ToolExecutionRecord>,
        priorEvidenceRefs: List<TaskEvidenceRef>,
        priorEgressGrants: Set<CloudEgressGrantKey>,
        priorUsedOneTimeEgress: Boolean,
        observedAppGenerations: MutableMap<String, String>,
        checkpointSink: TaskCheckpointSink?,
        enableSemanticVerification: Boolean,
        escalationReason: String?
    ): AutonomousExecutionResult {
        val allToolRecords = priorToolRecords.toMutableList()
        val allEvidenceRefs = priorEvidenceRefs.toMutableList()
        val accumulatedEgressGrants = priorEgressGrants.toMutableSet()
        var anyOneTimeEgress = priorUsedOneTimeEgress
        var promptTokensSum = 0
        var completionTokensSum = 0
        var hasUsage = false
        var hasUncertainWrite = runtime.hasUnresolvedWrite()
        var pendingWriteRetry: PendingWriteRetry? = runtime.unresolvedWrite.value
        var hadSideEffects = priorEvidenceRefs.any { it.writeCommitted }
        var budgetExhaustedReason: String? = null
        var revokedError: String? = null
        var currentPlan: TaskPlan? = initialPlan
        val stepOutputsForDependents = mutableMapOf<String, String>()
        var lastSuccessfulStepText: String? = null

        suspend fun persistCheckpoint(status: GoalVerificationStatus, errorCode: String? = null): AutonomousTaskCheckpoint {
            val cp = AutonomousTaskCheckpoint(
                taskId = taskId,
                conversationId = conversationId,
                logicalRunId = logicalRunId,
                userGoal = userGoal.take(400),
                path = executionPath,
                plan = currentPlan,
                status = status,
                evidenceRefs = allEvidenceRefs.toList(),
                observedAppInstanceGenerations = observedAppGenerations.toMap(),
                budgetUsage = budget.snapshot(),
                providerFingerprint = modelProvider.providerFingerprint,
                hasUncertainWrite = hasUncertainWrite || runtime.hasUnresolvedWrite(),
                lastErrorCode = errorCode,
                updatedAtEpochMs = System.currentTimeMillis()
            )
            if (checkpointSink != null) {
                runCatching {
                    checkpointSink.saveCheckpoint(
                        checkpoint = cp,
                        egressGrantKeys = accumulatedEgressGrants.map { it.storageKey }.toSet(),
                        usedOneTimeEgress = anyOneTimeEgress,
                        memoryProvenanceTokens = executionPolicy.memoryProvenanceTokens
                    )
                }
            }
            currentPlan?.let { p ->
                runtime.publishEvent { ts, seq ->
                    AgentRunEvent.TaskCheckpointSaved(
                        runId = logicalRunId,
                        timestampMs = ts,
                        sequence = seq,
                        taskId = taskId,
                        planId = p.planId,
                        planRevision = p.planRevision,
                        completedStepCount = p.completedStepCount,
                        totalStepCount = p.steps.size,
                        checkpointStatus = status.name
                    )
                }
            }
            return cp
        }

        try {
            currentCoroutineContext().ensureActive()

            // === PHASE A: Generate & Validate Initial Plan (unless resuming an existing plan) ===
            var liveCatalog = discoverLiveCatalog(executionPolicy, modelProvider)
            var executionOrder: List<String>

            if (currentPlan == null) {
                runtime.updateStatusSnapshot(
                    AgentRunStatusSnapshot(
                        runId = logicalRunId,
                        state = RunState.THINKING,
                        hasUncertainWrite = hasUncertainWrite,
                        statusMessage = "Planning task steps..."
                    )
                )
                val planOutcome = planningEngine.createInitialPlan(
                    userGoal = userGoal,
                    catalog = liveCatalog,
                    budget = budget,
                    modelProvider = modelProvider,
                    livePolicyRecheck = executionPolicy.livePolicyRecheck,
                    memoryContextBlock = executionPolicy.memoryContextBlock,
                    preservedCompletedSteps = preservedCompletedSteps,
                    escalationReason = escalationReason
                )
                when (planOutcome) {
                    is PlanningOutcome.DirectToolCallsFallback -> {
                        // Explicit bounded degradation: endpoint emitted direct tool_calls on initial planning turn;
                        // continue safely through unified AgentRuntime without losing Turn 1 or bypassing security!
                        runtime.publishEvent { ts, seq ->
                            AgentRunEvent.PlanValidated(
                                runId = logicalRunId,
                                timestampMs = ts,
                                sequence = seq,
                                taskId = taskId,
                                planId = "degraded-direct",
                                planRevision = 1,
                                valid = false,
                                errorCode = "PLANNER_DEGRADED_TO_DIRECT_EXECUTION"
                            )
                        }
                        val degradedResult = runtime.executeRun(
                            userMessage = userGoal,
                            priorMessages = priorMessages,
                            modelProvider = modelProvider,
                            executionPolicy = executionPolicy.copy(
                                runIdOverride = logicalRunId,
                                emitOuterLifecycleEvents = false,
                                initialPrefetchedModelResult = planOutcome.firstTurnResult
                            )
                        )
                        emitTerminalRunEvent(logicalRunId, degradedResult)
                        val evidence = degradedResult.toolRecords.map { TaskEvidenceRef.fromToolRecord("direct", it) }
                        return AutonomousExecutionResult(
                            taskId = taskId,
                            logicalRunId = logicalRunId,
                            executionPath = TaskExecutionPath.FAST,
                            routingReasonCode = "PLANNER_DEGRADED_TO_DIRECT_EXECUTION",
                            plan = null,
                            verification = buildFastPathVerification(degradedResult, evidence),
                            budgetUsage = budget.snapshot(),
                            evidenceRefs = evidence,
                            runResult = degradedResult,
                            checkpoint = null
                        )
                    }
                    is PlanningOutcome.Failure -> {
                        runtime.publishEvent { ts, seq ->
                            AgentRunEvent.PlanValidated(
                                runId = logicalRunId,
                                timestampMs = ts,
                                sequence = seq,
                                taskId = taskId,
                                planId = "none",
                                planRevision = 1,
                                valid = false,
                                errorCode = planOutcome.errorCode
                            )
                        }
                        val finalState = if (planOutcome.isRevoked) RunState.CANCELLED else RunState.FAILED
                        val verStatus = if (planOutcome.isRevoked) GoalVerificationStatus.CANCELLED else GoalVerificationStatus.FAILED
                        val runRes = AgentRunResult(
                            runId = logicalRunId,
                            finalState = finalState,
                            assistantMessage = null,
                            toolRecords = allToolRecords.toList(),
                            errorMessage = "${planOutcome.errorCode}: ${planOutcome.message}",
                            hasUncertainWrite = hasUncertainWrite,
                            pendingWriteRetry = pendingWriteRetry,
                            totalModelTurns = budget.modelCallsUsed,
                            totalToolCalls = budget.toolCallsUsed,
                            egressProvenanceUsed = accumulatedEgressGrants.toSet(),
                            usedOneTimeEgress = anyOneTimeEgress,
                            memoryProvenanceUsed = executionPolicy.memoryProvenanceTokens,
                            usedOneTimeMemory = executionPolicy.usedOneTimeMemoryGrant,
                            hadSideEffects = hadSideEffects
                        )
                        emitTerminalRunEvent(logicalRunId, runRes)
                        return AutonomousExecutionResult(
                            taskId = taskId,
                            logicalRunId = logicalRunId,
                            executionPath = executionPath,
                            routingReasonCode = routingReasonCode,
                            plan = null,
                            verification = GoalVerificationReport(
                                status = verStatus,
                                summary = planOutcome.message,
                                verifiedEvidenceCount = allEvidenceRefs.count { it.status == "SUCCESS" || it.status == "REPLAYED" },
                                writeCommittedCount = allEvidenceRefs.count { it.writeCommitted },
                                unverifiedReasonCode = planOutcome.errorCode
                            ),
                            budgetUsage = budget.snapshot(),
                            evidenceRefs = allEvidenceRefs.toList(),
                            runResult = runRes
                        )
                    }
                    is PlanningOutcome.Success -> {
                        currentPlan = planOutcome.plan
                        executionOrder = planOutcome.topologicalOrder
                        runtime.publishEvent { ts, seq ->
                            AgentRunEvent.PlanCreated(
                                runId = logicalRunId,
                                timestampMs = ts,
                                sequence = seq,
                                taskId = taskId,
                                planId = planOutcome.plan.planId,
                                planRevision = planOutcome.plan.planRevision,
                                goalSummary = planOutcome.plan.goal,
                                stepCount = planOutcome.plan.steps.size,
                                stepIds = planOutcome.plan.steps.map { it.stepId },
                                stepTitles = planOutcome.plan.steps.map { it.stepGoal }
                            )
                        }
                        runtime.publishEvent { ts, seq ->
                            AgentRunEvent.PlanValidated(
                                runId = logicalRunId,
                                timestampMs = ts,
                                sequence = seq,
                                taskId = taskId,
                                planId = planOutcome.plan.planId,
                                planRevision = planOutcome.plan.planRevision,
                                valid = true
                            )
                        }
                        persistCheckpoint(GoalVerificationStatus.INTERRUPTED)
                    }
                }
            } else {
                val validated = PlanValidator.validatePlan(currentPlan!!, liveCatalog, budget.config)
                when (validated) {
                    is PlanValidationResult.Valid -> {
                        executionOrder = validated.topologicalOrder
                        runtime.publishEvent { ts, seq ->
                            AgentRunEvent.PlanCreated(
                                runId = logicalRunId,
                                timestampMs = ts,
                                sequence = seq,
                                taskId = taskId,
                                planId = validated.plan.planId,
                                planRevision = validated.plan.planRevision,
                                goalSummary = validated.plan.goal,
                                stepCount = validated.plan.steps.size,
                                stepIds = validated.plan.steps.map { it.stepId },
                                stepTitles = validated.plan.steps.map { it.stepGoal }
                            )
                        }
                    }
                    is PlanValidationResult.Invalid -> {
                        // Capabilities changed since interruption -> attempt bounded replan before giving up
                        val replanned = planningEngine.replan(
                            userGoal = userGoal,
                            currentPlan = currentPlan!!,
                            failureReasonCode = validated.errorCode,
                            failureSummary = validated.message,
                            catalog = liveCatalog,
                            budget = budget,
                            modelProvider = modelProvider,
                            livePolicyRecheck = executionPolicy.livePolicyRecheck,
                            memoryContextBlock = executionPolicy.memoryContextBlock
                        )
                        if (replanned is PlanningOutcome.Success) {
                            currentPlan = replanned.plan
                            executionOrder = replanned.topologicalOrder
                            runtime.publishEvent { ts, seq ->
                                AgentRunEvent.PlanReplanned(
                                    runId = logicalRunId,
                                    timestampMs = ts,
                                    sequence = seq,
                                    taskId = taskId,
                                    planId = replanned.plan.planId,
                                    newPlanRevision = replanned.plan.planRevision,
                                    replanCount = budget.replansUsed,
                                    reasonCode = validated.errorCode,
                                    stepCount = replanned.plan.steps.size,
                                    stepIds = replanned.plan.steps.map { it.stepId },
                                    stepTitles = replanned.plan.steps.map { it.stepGoal }
                                )
                            }
                        } else {
                            val failCode = (replanned as? PlanningOutcome.Failure)?.errorCode ?: "REPLAN_FAILED"
                            val failMsg = (replanned as? PlanningOutcome.Failure)?.message
                                ?: "Failed to replan after capability drift."
                            val runRes = AgentRunResult(
                                runId = logicalRunId,
                                finalState = RunState.FAILED,
                                assistantMessage = failMsg,
                                toolRecords = allToolRecords.toList(),
                                errorMessage = "$failCode: $failMsg",
                                hasUncertainWrite = hasUncertainWrite
                            )
                            emitTerminalRunEvent(logicalRunId, runRes)
                            return AutonomousExecutionResult(
                                taskId = taskId,
                                logicalRunId = logicalRunId,
                                executionPath = executionPath,
                                routingReasonCode = routingReasonCode,
                                plan = currentPlan,
                                verification = GoalVerificationReport(
                                    status = GoalVerificationStatus.FAILED,
                                    summary = failMsg,
                                    unverifiedReasonCode = failCode
                                ),
                                budgetUsage = budget.snapshot(),
                                evidenceRefs = allEvidenceRefs.toList(),
                                runResult = runRes
                            )
                        }
                    }
                }
            }

            // === PHASE B: Serial Dependency-Aware Step Execution + Dynamic Replanning ===
            loop@ while (true) {
                currentCoroutineContext().ensureActive()

                val plan = currentPlan ?: break
                // Find next PENDING step in topological order
                val nextStepId = executionOrder.firstOrNull { id ->
                    plan.steps.firstOrNull { it.stepId == id }?.status == PlanStepStatus.PENDING
                } ?: break

                // Live policy / revocation recheck before EVERY step
                val liveDenial = executionPolicy.livePolicyRecheck?.invoke()
                if (liveDenial != null) {
                    revokedError = "POLICY_REVOKED: $liveDenial"
                    break@loop
                }

                // Never continue if an uncertain write exists in PendingWriteJournal!
                if (runtime.hasUnresolvedWrite() || hasUncertainWrite) {
                    hasUncertainWrite = true
                    pendingWriteRetry = runtime.unresolvedWrite.value
                    break@loop
                }

                // Governance budget check before EVERY step
                val stepBudgetCheck = budget.canStartNextStep()
                if (stepBudgetCheck is BudgetCheckResult.Exhausted) {
                    budgetExhaustedReason = stepBudgetCheck.budgetKind
                    runtime.publishEvent { ts, seq ->
                        AgentRunEvent.BudgetExhausted(
                            runId = logicalRunId,
                            timestampMs = ts,
                            sequence = seq,
                            taskId = taskId,
                            budgetKind = stepBudgetCheck.budgetKind,
                            used = stepBudgetCheck.used,
                            limit = stepBudgetCheck.limit
                        )
                    }
                    break@loop
                }

                val stepIndex = plan.steps.indexOfFirst { it.stepId == nextStepId }
                val step = plan.steps[stepIndex]

                // Check dependencies
                val unmetDep = step.dependencies.firstOrNull { depId ->
                    val depStep = plan.steps.firstOrNull { it.stepId == depId }
                    depStep == null || !depStep.isTerminalSuccess
                }
                if (unmetDep != null) {
                    currentPlan = updateStepInPlan(plan, step.stepId) {
                        it.copy(status = PlanStepStatus.BLOCKED, errorCode = "DEPENDENCY_FAILED:$unmetDep")
                    }
                    runtime.publishEvent { ts, seq ->
                        AgentRunEvent.PlanStepFailed(
                            runId = logicalRunId,
                            timestampMs = ts,
                            sequence = seq,
                            taskId = taskId,
                            planId = plan.planId,
                            stepId = step.stepId,
                            stepIndex = stepIndex,
                            totalSteps = plan.steps.size,
                            reasonCode = "DEPENDENCY_FAILED"
                        )
                    }
                    budget.recordStepProgress(madeProgress = false, failed = true, failureSignature = "DEP:$unmetDep")
                    continue@loop
                }

                // Refresh live capabilities before each step to detect mid-task permission revocations or APP drift!
                liveCatalog = discoverLiveCatalog(executionPolicy, modelProvider)
                val missingTool = step.suggestedTools.firstOrNull { liveCatalog.resolveToolIdentifier(it) == null }
                if (missingTool != null) {
                    currentPlan = updateStepInPlan(plan, step.stepId) {
                        it.copy(
                            status = PlanStepStatus.BLOCKED,
                            errorCode = "TOOL_CAPABILITY_UNAVAILABLE",
                            summary = "Required capability '$missingTool' is no longer authorized or connected."
                        )
                    }
                    runtime.publishEvent { ts, seq ->
                        AgentRunEvent.PlanStepFailed(
                            runId = logicalRunId,
                            timestampMs = ts,
                            sequence = seq,
                            taskId = taskId,
                            planId = plan.planId,
                            stepId = step.stepId,
                            stepIndex = stepIndex,
                            totalSteps = plan.steps.size,
                            reasonCode = "TOOL_CAPABILITY_UNAVAILABLE"
                        )
                    }
                    budget.recordStepProgress(madeProgress = false, failed = true, failureSignature = "MISSING_TOOL:$missingTool")
                    val replanAttempt = tryReplanAfterFailure(
                        taskId = taskId,
                        logicalRunId = logicalRunId,
                        userGoal = userGoal,
                        currentPlan = currentPlan!!,
                        failureReasonCode = "TOOL_CAPABILITY_UNAVAILABLE",
                        failureSummary = "Tool '$missingTool' is unavailable or unauthorized; do not retry unauthorized tools.",
                        catalog = liveCatalog,
                        budget = budget,
                        modelProvider = modelProvider,
                        executionPolicy = executionPolicy
                    )
                    if (replanAttempt != null) {
                        if (replanAttempt.revokedError != null) {
                            revokedError = replanAttempt.revokedError
                            break@loop
                        }
                        currentPlan = replanAttempt.plan
                        executionOrder = replanAttempt.order
                        persistCheckpoint(GoalVerificationStatus.INTERRUPTED)
                    }
                    continue@loop
                }

                // Mark IN_PROGRESS & emit PlanStepStarted
                currentPlan = updateStepInPlan(plan, step.stepId) { it.copy(status = PlanStepStatus.IN_PROGRESS) }
                runtime.publishEvent { ts, seq ->
                    AgentRunEvent.PlanStepStarted(
                        runId = logicalRunId,
                        timestampMs = ts,
                        sequence = seq,
                        taskId = taskId,
                        planId = plan.planId,
                        stepId = step.stepId,
                        stepIndex = stepIndex,
                        totalSteps = plan.steps.size,
                        stepTitle = step.stepGoal
                    )
                }

                // Snapshot live app instance generations for tools this step may touch
                for (toolRef in step.suggestedTools) {
                    val reg = liveCatalog.resolveToolIdentifier(toolRef) ?: continue
                    val scopeKey = reg.tool.trustRef.grantScopeKey
                    if (scopeKey !in observedAppGenerations) {
                        val gen = runCatching { runtime.secureExecutor.queryAppInstanceGeneration(reg.tool.trustRef) }.getOrNull()
                        if (!gen.isNullOrBlank()) {
                            observedAppGenerations[scopeKey] = gen
                        }
                    }
                }

                val stepDirective = buildStepExecutionDirective(
                    userGoal = userGoal,
                    plan = currentPlan!!,
                    step = step,
                    stepOutputs = stepOutputsForDependents,
                    committedWrites = allEvidenceRefs.filter { it.writeCommitted }
                )

                val stepStartNs = System.nanoTime()
                val stepPolicy = executionPolicy.copy(
                    runIdOverride = logicalRunId,
                    emitOuterLifecycleEvents = false,
                    extraSystemDirective = stepDirective,
                    preExistingEgressGrants = accumulatedEgressGrants.toSet(),
                    suppressStreamingDeltas = true,
                    maxModelTurnsOverride = budget.remainingModelCalls().coerceAtMost(6).coerceAtLeast(1),
                    maxToolCallsOverride = budget.remainingToolCalls().coerceAtMost(10),
                    maxRunActiveDurationMsOverride = budget.remainingActiveDurationMs().coerceAtLeast(1_000L)
                )

                val stepResult = runtime.executeRun(
                    userMessage = "Execute step ${step.stepId}: ${step.stepGoal}",
                    priorMessages = if (stepIndex == 0) priorMessages else emptyList(),
                    modelProvider = modelProvider,
                    executionPolicy = stepPolicy
                )
                val stepDurationMs = (System.nanoTime() - stepStartNs) / 1_000_000L

                // Update unified governance counters
                budget.recordModelCalls(stepResult.totalModelTurns)
                budget.recordToolCalls(stepResult.totalToolCalls)
                budget.recordActiveDurationMs(stepDurationMs)
                allToolRecords.addAll(stepResult.toolRecords)
                accumulatedEgressGrants.addAll(stepResult.egressProvenanceUsed)
                anyOneTimeEgress = anyOneTimeEgress || stepResult.usedOneTimeEgress
                if (stepResult.hadSideEffects) hadSideEffects = true
                stepResult.usage?.let { u ->
                    hasUsage = true
                    promptTokensSum += (u.promptTokens ?: 0)
                    completionTokensSum += (u.completionTokens ?: 0)
                }

                // Capture live instance generation for any app actually touched by tool execution
                val stepEvidence = stepResult.toolRecords.map { rec ->
                    val matchedTool = liveCatalog.registry.registeredTools.firstOrNull {
                        it.tool.trustRef.appId == rec.appId && it.tool.aapToolName == rec.aapToolName
                    }?.tool
                    val gen = matchedTool?.let { t ->
                        observedAppGenerations[t.trustRef.grantScopeKey]
                            ?: runCatching { runtime.secureExecutor.queryAppInstanceGeneration(t.trustRef) }.getOrNull()
                                ?.also { observedAppGenerations[t.trustRef.grantScopeKey] = it }
                    }
                    TaskEvidenceRef.fromToolRecord(step.stepId, rec, appInstanceGeneration = gen)
                }
                allEvidenceRefs.addAll(stepEvidence)

                // Check for uncertain writes FIRST (highest safety priority!)
                if (stepResult.hasUncertainWrite || runtime.hasUnresolvedWrite() || stepEvidence.any { it.outcomeUncertain }) {
                    hasUncertainWrite = true
                    pendingWriteRetry = stepResult.pendingWriteRetry ?: runtime.unresolvedWrite.value
                    currentPlan = updateStepInPlan(currentPlan!!, step.stepId) {
                        it.copy(
                            status = PlanStepStatus.BLOCKED,
                            errorCode = "OUTCOME_UNKNOWN",
                            summary = "Write operation has OUTCOME_UNKNOWN; paused safely pending user resolution.",
                            evidenceRefs = stepEvidence,
                            durationMs = stepDurationMs
                        )
                    }
                    runtime.publishEvent { ts, seq ->
                        AgentRunEvent.PlanStepFailed(
                            runId = logicalRunId,
                            timestampMs = ts,
                            sequence = seq,
                            taskId = taskId,
                            planId = currentPlan!!.planId,
                            stepId = step.stepId,
                            stepIndex = stepIndex,
                            totalSteps = currentPlan!!.steps.size,
                            reasonCode = "OUTCOME_UNKNOWN"
                        )
                    }
                    persistCheckpoint(GoalVerificationStatus.WAITING_USER, errorCode = "OUTCOME_UNKNOWN")
                    break@loop
                }

                // Check if authorization was revoked during step execution
                if (stepResult.errorMessage?.startsWith("POLICY_REVOKED") == true ||
                    stepResult.errorMessage?.startsWith("CLOUD_EGRESS_REVOKED") == true ||
                    stepResult.errorMessage?.startsWith("AUTHORIZATION_REVOKED") == true ||
                    executionPolicy.livePolicyRecheck?.invoke() != null
                ) {
                    revokedError = stepResult.errorMessage ?: "POLICY_REVOKED: ${executionPolicy.livePolicyRecheck?.invoke()}"
                    currentPlan = updateStepInPlan(currentPlan!!, step.stepId) {
                        it.copy(
                            status = PlanStepStatus.CANCELLED,
                            errorCode = "POLICY_REVOKED",
                            evidenceRefs = stepEvidence,
                            durationMs = stepDurationMs
                        )
                    }
                    break@loop
                }

                if (stepResult.finalState == RunState.CANCELLED) {
                    throw CancellationException(stepResult.errorMessage ?: "Cancelled")
                }

                // Inspect step business rejection, permission denial, or failure
                val hadBusinessReject = stepEvidence.any { it.businessRejected }
                val hadPermDenied = stepEvidence.any { it.permissionDenied }
                val hadVerifiedSuccessInStep = stepEvidence.any {
                    it.status == "SUCCESS" || it.status == "REPLAYED" || it.status == "SUCCESS_EGRESS_DENIED"
                }
                val hadUnrecoveredReject = hadBusinessReject && !hadVerifiedSuccessInStep
                val hadUnrecoveredPermDeny = hadPermDenied && !hadVerifiedSuccessInStep
                val stepFailed = stepResult.finalState != RunState.COMPLETED || hadUnrecoveredReject || hadUnrecoveredPermDeny

                if (!stepFailed) {
                    // Preserve privacy-safe summary for downstream dependent steps
                    val anyEgressBlocked = stepEvidence.any { it.cloudEgressBlocked }
                    val safeSummary = if (anyEgressBlocked) {
                        "Executed ${stepEvidence.size} tool(s); return data was withheld by privacy policy."
                    } else {
                        stepResult.assistantMessage?.trim()?.take(400).orEmpty()
                    }
                    currentPlan = updateStepInPlan(currentPlan!!, step.stepId) {
                        it.copy(
                            status = PlanStepStatus.COMPLETED,
                            summary = safeSummary,
                            evidenceRefs = stepEvidence,
                            durationMs = stepDurationMs
                        )
                    }
                    if (!anyEgressBlocked && safeSummary.isNotBlank()) {
                        stepOutputsForDependents[step.stepId] = safeSummary
                        lastSuccessfulStepText = stepResult.assistantMessage?.trim()
                    } else {
                        stepOutputsForDependents[step.stepId] =
                            "Step ${step.stepId} completed (${stepEvidence.joinToString { "${it.aapToolName}:${it.status}" }})."
                    }
                    val madeProgress = hadVerifiedSuccessInStep || step.suggestedTools.isEmpty()
                    budget.recordStepProgress(madeProgress = madeProgress, failed = false)
                    runtime.publishEvent { ts, seq ->
                        AgentRunEvent.PlanStepCompleted(
                            runId = logicalRunId,
                            timestampMs = ts,
                            sequence = seq,
                            taskId = taskId,
                            planId = currentPlan!!.planId,
                            stepId = step.stepId,
                            stepIndex = stepIndex,
                            totalSteps = currentPlan!!.steps.size,
                            status = PlanStepStatus.COMPLETED.name,
                            durationMs = stepDurationMs
                        )
                    }
                    persistCheckpoint(GoalVerificationStatus.INTERRUPTED)
                } else {
                    val reasonCode = when {
                        hadUnrecoveredPermDeny -> stepEvidence.firstOrNull { it.permissionDenied }?.status ?: "DENIED_PERMISSION"
                        hadUnrecoveredReject -> "BUSINESS_REJECTED"
                        else -> stepResult.errorMessage?.substringBefore(':')?.take(48) ?: "STEP_FAILED"
                    }
                    val stepStatus = if (hadUnrecoveredPermDeny) PlanStepStatus.BLOCKED else PlanStepStatus.FAILED
                    val safeFailureSummary = if (stepEvidence.any { it.cloudEgressBlocked }) {
                        "Step failed with $reasonCode (details restricted by privacy egress policy)."
                    } else {
                        (stepResult.errorMessage ?: stepResult.assistantMessage ?: "Step failed ($reasonCode)").take(300)
                    }
                    currentPlan = updateStepInPlan(currentPlan!!, step.stepId) {
                        it.copy(
                            status = stepStatus,
                            errorCode = reasonCode,
                            summary = safeFailureSummary,
                            evidenceRefs = stepEvidence,
                            durationMs = stepDurationMs
                        )
                    }
                    runtime.publishEvent { ts, seq ->
                        AgentRunEvent.PlanStepFailed(
                            runId = logicalRunId,
                            timestampMs = ts,
                            sequence = seq,
                            taskId = taskId,
                            planId = currentPlan!!.planId,
                            stepId = step.stepId,
                            stepIndex = stepIndex,
                            totalSteps = currentPlan!!.steps.size,
                            reasonCode = reasonCode
                        )
                    }
                    val failureSig = "${step.stepId}:$reasonCode"
                    budget.recordStepProgress(madeProgress = false, failed = true, failureSignature = failureSig)

                    // Security invariant: NEVER replan to bypass a user refusal or permission denial on a required step!
                    if (hadUnrecoveredPermDeny) {
                        persistCheckpoint(GoalVerificationStatus.WAITING_USER, errorCode = reasonCode)
                        break@loop
                    }

                    // Dynamic Replanning for recoverable failures (e.g., Calendar overlap BUSINESS_REJECTED, INVALID_ARGUMENTS, unavailable tool)
                    val canReplan = budget.canReplan()
                    if (canReplan is BudgetCheckResult.Allowed && executionPolicy.livePolicyRecheck?.invoke() == null) {
                        val refreshedCatalog = discoverLiveCatalog(executionPolicy, modelProvider)
                        val replanAttempt = tryReplanAfterFailure(
                            taskId = taskId,
                            logicalRunId = logicalRunId,
                            userGoal = userGoal,
                            currentPlan = currentPlan!!,
                            failureReasonCode = reasonCode,
                            failureSummary = safeFailureSummary,
                            catalog = refreshedCatalog,
                            budget = budget,
                            modelProvider = modelProvider,
                            executionPolicy = executionPolicy
                        )
                        if (replanAttempt != null) {
                            if (replanAttempt.revokedError != null) {
                                revokedError = replanAttempt.revokedError
                                break@loop
                            }
                            currentPlan = replanAttempt.plan
                            executionOrder = replanAttempt.order
                            persistCheckpoint(GoalVerificationStatus.INTERRUPTED, errorCode = reasonCode)
                            continue@loop
                        }
                    } else if (canReplan is BudgetCheckResult.Exhausted) {
                        budgetExhaustedReason = canReplan.budgetKind
                        runtime.publishEvent { ts, seq ->
                            AgentRunEvent.BudgetExhausted(
                                runId = logicalRunId,
                                timestampMs = ts,
                                sequence = seq,
                                taskId = taskId,
                                budgetKind = canReplan.budgetKind,
                                used = canReplan.used,
                                limit = canReplan.limit
                            )
                        }
                    }
                    persistCheckpoint(GoalVerificationStatus.PARTIALLY_COMPLETED, errorCode = reasonCode)
                    break@loop
                }
            }

            // === PHASE C: Goal Verification ===
            val finalPlan = currentPlan!!
            if (revokedError != null) {
                val cp = persistCheckpoint(GoalVerificationStatus.CANCELLED, errorCode = "POLICY_REVOKED")
                val runRes = AgentRunResult(
                    runId = logicalRunId,
                    finalState = RunState.CANCELLED,
                    assistantMessage = null,
                    toolRecords = allToolRecords.toList(),
                    errorMessage = revokedError,
                    hasUncertainWrite = hasUncertainWrite,
                    pendingWriteRetry = pendingWriteRetry,
                    totalModelTurns = budget.modelCallsUsed,
                    totalToolCalls = budget.toolCallsUsed,
                    usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
                    egressProvenanceUsed = accumulatedEgressGrants.toSet(),
                    usedOneTimeEgress = anyOneTimeEgress,
                    memoryProvenanceUsed = executionPolicy.memoryProvenanceTokens,
                    usedOneTimeMemory = executionPolicy.usedOneTimeMemoryGrant,
                    hadSideEffects = hadSideEffects
                )
                emitTerminalRunEvent(logicalRunId, runRes)
                return AutonomousExecutionResult(
                    taskId = taskId,
                    logicalRunId = logicalRunId,
                    executionPath = executionPath,
                    routingReasonCode = routingReasonCode,
                    plan = finalPlan,
                    verification = GoalVerificationReport(
                        status = GoalVerificationStatus.CANCELLED,
                        summary = revokedError!!,
                        verifiedEvidenceCount = allEvidenceRefs.count { it.status == "SUCCESS" || it.status == "REPLAYED" },
                        writeCommittedCount = allEvidenceRefs.count { it.writeCommitted },
                        unverifiedReasonCode = "POLICY_REVOKED"
                    ),
                    budgetUsage = budget.snapshot(),
                    evidenceRefs = allEvidenceRefs.toList(),
                    runResult = runRes,
                    checkpoint = cp
                )
            }

            runtime.publishEvent { ts, seq ->
                AgentRunEvent.GoalVerificationStarted(
                    runId = logicalRunId,
                    timestampMs = ts,
                    sequence = seq,
                    taskId = taskId,
                    planId = finalPlan.planId,
                    planRevision = finalPlan.planRevision
                )
            }

            val verification = goalVerifier.verify(
                userGoal = userGoal,
                plan = finalPlan,
                evidenceRefs = allEvidenceRefs,
                hasUncertainWrite = hasUncertainWrite || runtime.hasUnresolvedWrite(),
                cancelled = false,
                interrupted = false,
                budgetExhaustedReason = budgetExhaustedReason,
                modelProvider = if (enableSemanticVerification && modelProvider.capabilities.kind == ModelProviderKind.CLOUD) modelProvider else null,
                budget = budget,
                livePolicyRecheck = executionPolicy.livePolicyRecheck,
                allowSemanticCheck = enableSemanticVerification
            )

            runtime.publishEvent { ts, seq ->
                AgentRunEvent.GoalVerified(
                    runId = logicalRunId,
                    timestampMs = ts,
                    sequence = seq,
                    taskId = taskId,
                    planId = finalPlan.planId,
                    verificationStatus = verification.status.name,
                    evidenceCount = verification.verifiedEvidenceCount,
                    unverifiedReason = verification.unverifiedReasonCode
                )
            }

            val finalCp = persistCheckpoint(verification.status, errorCode = verification.unverifiedReasonCode)
            val finalAssistantText = buildFinalUserResponse(
                plan = finalPlan,
                verification = verification,
                lastStepText = lastSuccessfulStepText
            )
            val runState = when (verification.status) {
                GoalVerificationStatus.COMPLETED,
                GoalVerificationStatus.PARTIALLY_COMPLETED,
                GoalVerificationStatus.UNVERIFIED,
                GoalVerificationStatus.WAITING_USER -> RunState.COMPLETED
                GoalVerificationStatus.CANCELLED,
                GoalVerificationStatus.INTERRUPTED -> RunState.CANCELLED
                GoalVerificationStatus.FAILED -> RunState.FAILED
            }

            val runRes = AgentRunResult(
                runId = logicalRunId,
                finalState = runState,
                assistantMessage = finalAssistantText,
                toolRecords = allToolRecords.toList(),
                errorMessage = if (runState == RunState.FAILED) verification.summary else null,
                hasUncertainWrite = hasUncertainWrite || runtime.hasUnresolvedWrite(),
                pendingWriteRetry = pendingWriteRetry ?: runtime.unresolvedWrite.value,
                totalModelTurns = budget.modelCallsUsed,
                totalToolCalls = budget.toolCallsUsed,
                usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
                egressProvenanceUsed = accumulatedEgressGrants.toSet(),
                usedOneTimeEgress = anyOneTimeEgress,
                memoryProvenanceUsed = executionPolicy.memoryProvenanceTokens,
                usedOneTimeMemory = executionPolicy.usedOneTimeMemoryGrant,
                hadSideEffects = hadSideEffects,
                producedVisibleOutput = finalAssistantText.isNotBlank()
            )
            emitTerminalRunEvent(logicalRunId, runRes)
            runtime.updateStatusSnapshot(
                AgentRunStatusSnapshot(
                    runId = logicalRunId,
                    state = runState,
                    hasUncertainWrite = runRes.hasUncertainWrite,
                    statusMessage = verification.status.name
                )
            )
            return AutonomousExecutionResult(
                taskId = taskId,
                logicalRunId = logicalRunId,
                executionPath = executionPath,
                routingReasonCode = routingReasonCode,
                plan = finalPlan,
                verification = verification,
                budgetUsage = budget.snapshot(),
                evidenceRefs = allEvidenceRefs.toList(),
                runResult = runRes,
                checkpoint = finalCp
            )
        } catch (ce: CancellationException) {
            val uncertain = hasUncertainWrite || runtime.hasUnresolvedWrite()
            val cancelledPlan = currentPlan?.let { p ->
                p.copy(
                    steps = p.steps.map { st ->
                        if (st.status == PlanStepStatus.IN_PROGRESS) {
                            st.copy(status = PlanStepStatus.PENDING)
                        } else {
                            st
                        }
                    }
                )
            }
            currentPlan = cancelledPlan
            val cp = AutonomousTaskCheckpoint(
                taskId = taskId,
                conversationId = conversationId,
                logicalRunId = logicalRunId,
                userGoal = userGoal.take(400),
                path = executionPath,
                plan = cancelledPlan,
                status = if (uncertain) GoalVerificationStatus.WAITING_USER else GoalVerificationStatus.INTERRUPTED,
                evidenceRefs = allEvidenceRefs.toList(),
                observedAppInstanceGenerations = observedAppGenerations.toMap(),
                budgetUsage = budget.snapshot(),
                providerFingerprint = modelProvider.providerFingerprint,
                hasUncertainWrite = uncertain,
                lastErrorCode = "CANCELLED",
                updatedAtEpochMs = System.currentTimeMillis()
            )
            runCatching {
                checkpointSink?.saveCheckpoint(
                    checkpoint = cp,
                    egressGrantKeys = accumulatedEgressGrants.map { it.storageKey }.toSet(),
                    usedOneTimeEgress = anyOneTimeEgress,
                    memoryProvenanceTokens = executionPolicy.memoryProvenanceTokens
                )
            }
            runtime.publishEvent { ts, seq -> AgentRunEvent.RunCancelled(logicalRunId, ts, seq, uncertain) }
            runtime.updateStatusSnapshot(
                AgentRunStatusSnapshot(
                    runId = logicalRunId,
                    state = RunState.CANCELLED,
                    hasUncertainWrite = uncertain,
                    statusMessage = "Cancelled"
                )
            )
            val runRes = AgentRunResult(
                runId = logicalRunId,
                finalState = RunState.CANCELLED,
                assistantMessage = null,
                toolRecords = allToolRecords.toList(),
                errorMessage = ce.message ?: "Task stopped by user.",
                hasUncertainWrite = uncertain,
                pendingWriteRetry = pendingWriteRetry ?: runtime.unresolvedWrite.value,
                totalModelTurns = budget.modelCallsUsed,
                totalToolCalls = budget.toolCallsUsed,
                egressProvenanceUsed = accumulatedEgressGrants.toSet(),
                usedOneTimeEgress = anyOneTimeEgress,
                memoryProvenanceUsed = executionPolicy.memoryProvenanceTokens,
                usedOneTimeMemory = executionPolicy.usedOneTimeMemoryGrant,
                hadSideEffects = hadSideEffects || uncertain
            )
            return AutonomousExecutionResult(
                taskId = taskId,
                logicalRunId = logicalRunId,
                executionPath = executionPath,
                routingReasonCode = routingReasonCode,
                plan = cancelledPlan,
                verification = GoalVerificationReport(
                    status = if (uncertain) GoalVerificationStatus.WAITING_USER else GoalVerificationStatus.CANCELLED,
                    summary = runRes.errorMessage ?: "Task cancelled.",
                    verifiedEvidenceCount = allEvidenceRefs.count { it.status == "SUCCESS" || it.status == "REPLAYED" },
                    writeCommittedCount = allEvidenceRefs.count { it.writeCommitted },
                    unverifiedReasonCode = "CANCELLED"
                ),
                budgetUsage = budget.snapshot(),
                evidenceRefs = allEvidenceRefs.toList(),
                runResult = runRes,
                checkpoint = cp
            )
        }
    }

    private data class ReplanAttemptResult(
        val plan: TaskPlan,
        val order: List<String>,
        val revokedError: String? = null
    )

    private suspend fun tryReplanAfterFailure(
        taskId: String,
        logicalRunId: String,
        userGoal: String,
        currentPlan: TaskPlan,
        failureReasonCode: String,
        failureSummary: String,
        catalog: CapabilityCatalog,
        budget: ExecutionBudgetTracker,
        modelProvider: ModelProvider,
        executionPolicy: AgentRunExecutionPolicy
    ): ReplanAttemptResult? {
        val outcome = planningEngine.replan(
            userGoal = userGoal,
            currentPlan = currentPlan,
            failureReasonCode = failureReasonCode,
            failureSummary = failureSummary,
            catalog = catalog,
            budget = budget,
            modelProvider = modelProvider,
            livePolicyRecheck = executionPolicy.livePolicyRecheck,
            memoryContextBlock = executionPolicy.memoryContextBlock
        )
        return when (outcome) {
            is PlanningOutcome.Success -> {
                runtime.publishEvent { ts, seq ->
                    AgentRunEvent.PlanReplanned(
                        runId = logicalRunId,
                        timestampMs = ts,
                        sequence = seq,
                        taskId = taskId,
                        planId = outcome.plan.planId,
                        newPlanRevision = outcome.plan.planRevision,
                        replanCount = budget.replansUsed,
                        reasonCode = failureReasonCode,
                        stepCount = outcome.plan.steps.size,
                        stepIds = outcome.plan.steps.map { it.stepId },
                        stepTitles = outcome.plan.steps.map { it.stepGoal }
                    )
                }
                runtime.publishEvent { ts, seq ->
                    AgentRunEvent.PlanValidated(
                        runId = logicalRunId,
                        timestampMs = ts,
                        sequence = seq,
                        taskId = taskId,
                        planId = outcome.plan.planId,
                        planRevision = outcome.plan.planRevision,
                        valid = true
                    )
                }
                ReplanAttemptResult(outcome.plan, outcome.topologicalOrder)
            }
            is PlanningOutcome.DirectToolCallsFallback -> {
                runtime.publishEvent { ts, seq ->
                    AgentRunEvent.PlanValidated(
                        runId = logicalRunId,
                        timestampMs = ts,
                        sequence = seq,
                        taskId = taskId,
                        planId = currentPlan.planId,
                        planRevision = currentPlan.planRevision + 1,
                        valid = false,
                        errorCode = "REPLAN_RETURNED_TOOL_CALLS"
                    )
                }
                null
            }
            is PlanningOutcome.Failure -> {
                runtime.publishEvent { ts, seq ->
                    AgentRunEvent.PlanValidated(
                        runId = logicalRunId,
                        timestampMs = ts,
                        sequence = seq,
                        taskId = taskId,
                        planId = currentPlan.planId,
                        planRevision = currentPlan.planRevision + 1,
                        valid = false,
                        errorCode = outcome.errorCode
                    )
                }
                if (outcome.isRevoked) {
                    ReplanAttemptResult(currentPlan, emptyList(), revokedError = outcome.message)
                } else {
                    null
                }
            }
        }
    }

    private suspend fun discoverLiveCatalog(
        executionPolicy: AgentRunExecutionPolicy,
        modelProvider: ModelProvider
    ): CapabilityCatalog {
        val discovered = runCatching { runtime.secureExecutor.listAuthorizedTools() }.getOrDefault(emptyList())
        return CapabilityCatalog.build(discovered, executionPolicy, modelProvider.capabilities)
    }

    private fun updateStepInPlan(
        plan: TaskPlan,
        stepId: String,
        transform: (PlanStep) -> PlanStep
    ): TaskPlan = plan.copy(
        steps = plan.steps.map { if (it.stepId == stepId) transform(it) else it }
    )

    private fun buildStepExecutionDirective(
        userGoal: String,
        plan: TaskPlan,
        step: PlanStep,
        stepOutputs: Map<String, String>,
        committedWrites: List<TaskEvidenceRef>
    ): String = buildString {
        appendLine("=== AUTONOMOUS_PLAN_STEP_DIRECTIVE ===")
        appendLine("Overall User Goal: ${userGoal.take(300)}")
        appendLine("Current Plan Revision: ${plan.planRevision}")
        appendLine("Current Step (${step.stepId}): ${step.stepGoal}")
        if (step.expectedOutcome.isNotBlank()) {
            appendLine("Expected Outcome: ${step.expectedOutcome}")
        }
        if (step.suggestedTools.isNotEmpty()) {
            appendLine("Suggested Tool Aliases (advisory only): ${step.suggestedTools.joinToString(", ")}")
        }
        val relevantDeps = step.dependencies.mapNotNull { depId ->
            stepOutputs[depId]?.let { depId to it }
        }
        if (relevantDeps.isNotEmpty()) {
            appendLine("Completed Dependency Outcomes:")
            for ((depId, summary) in relevantDeps) {
                appendLine("- $depId: $summary")
            }
        }
        if (committedWrites.isNotEmpty()) {
            appendLine("ALREADY COMMITTED WRITES (DO NOT REPEAT OR DUPLICATE THESE OPERATIONS):")
            for (w in committedWrites) {
                appendLine("- app=${w.appId} tool=${w.aapToolName} idempotencyKey=${w.idempotencyKey ?: "recorded"}")
            }
        }
        appendLine("Execute ONLY what is needed for this step using real tool calls. Report factual outcomes concisely; never claim an action succeeded unless its tool call succeeded.")
        appendLine("=== END_STEP_DIRECTIVE ===")
    }

    private fun buildFastPathVerification(
        result: AgentRunResult,
        evidence: List<TaskEvidenceRef>
    ): GoalVerificationReport {
        val verifiedCount = evidence.count {
            it.status == "SUCCESS" || it.status == "REPLAYED" || it.status == "SUCCESS_EGRESS_DENIED"
        }
        val committedWrites = evidence.count { it.writeCommitted }
        return when {
            result.hasUncertainWrite -> GoalVerificationReport(
                status = GoalVerificationStatus.WAITING_USER,
                summary = "Write operation has OUTCOME_UNKNOWN.",
                verifiedEvidenceCount = verifiedCount,
                writeCommittedCount = committedWrites,
                unverifiedReasonCode = "OUTCOME_UNKNOWN_WRITE"
            )
            result.finalState == RunState.COMPLETED -> GoalVerificationReport(
                status = GoalVerificationStatus.COMPLETED,
                summary = "Fast Path completed.",
                verifiedEvidenceCount = verifiedCount,
                writeCommittedCount = committedWrites
            )
            result.finalState == RunState.CANCELLED -> GoalVerificationReport(
                status = GoalVerificationStatus.CANCELLED,
                summary = result.errorMessage ?: "Cancelled.",
                verifiedEvidenceCount = verifiedCount,
                writeCommittedCount = committedWrites,
                unverifiedReasonCode = "CANCELLED"
            )
            else -> GoalVerificationReport(
                status = GoalVerificationStatus.FAILED,
                summary = result.errorMessage ?: "Failed.",
                verifiedEvidenceCount = verifiedCount,
                writeCommittedCount = committedWrites,
                unverifiedReasonCode = "FAST_PATH_FAILED"
            )
        }
    }

    private fun buildFinalUserResponse(
        plan: TaskPlan,
        verification: GoalVerificationReport,
        lastStepText: String?
    ): String {
        if (verification.status == GoalVerificationStatus.COMPLETED && !lastStepText.isNullOrBlank()) {
            return lastStepText
        }
        return buildString {
            appendLine("[${verification.status.name}] ${verification.summary}")
            val completed = plan.steps.filter { it.status == PlanStepStatus.COMPLETED }
            if (completed.isNotEmpty()) {
                appendLine()
                for (st in completed) {
                    val summaryPart = st.summary?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                    appendLine("- ${st.stepGoal}$summaryPart")
                }
            }
            val pendingOrFailed = plan.steps.filter { it.status != PlanStepStatus.COMPLETED && it.status != PlanStepStatus.SKIPPED }
            if (pendingOrFailed.isNotEmpty()) {
                appendLine()
                for (st in pendingOrFailed) {
                    val code = st.errorCode?.let { " ($it)" }.orEmpty()
                    appendLine("- [${st.status.name}] ${st.stepGoal}$code")
                }
            }
        }.trim()
    }

    private fun emitTerminalRunEvent(runId: String, result: AgentRunResult) {
        when (result.finalState) {
            RunState.COMPLETED -> runtime.publishEvent { ts, seq ->
                AgentRunEvent.RunCompleted(
                    runId = runId,
                    timestampMs = ts,
                    sequence = seq,
                    totalModelTurns = result.totalModelTurns,
                    totalToolCalls = result.totalToolCalls,
                    hasUncertainWrite = result.hasUncertainWrite
                )
            }
            RunState.CANCELLED -> runtime.publishEvent { ts, seq ->
                AgentRunEvent.RunCancelled(
                    runId = runId,
                    timestampMs = ts,
                    sequence = seq,
                    hasUncertainWrite = result.hasUncertainWrite
                )
            }
            else -> runtime.publishEvent { ts, seq ->
                AgentRunEvent.RunFailed(
                    runId = runId,
                    timestampMs = ts,
                    sequence = seq,
                    errorCode = result.errorMessage?.substringBefore(':')?.take(48),
                    hasUncertainWrite = result.hasUncertainWrite
                )
            }
        }
    }
}
