package com.paos.phoneagent.proactive

import android.content.Context
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.PhoneGateway
import com.paos.locale.AppLocaleManager
import com.paos.phoneagent.security.ModelConfigStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Central orchestrator for PAOS Proactive Scheduled Tasks (Phase 3.5 Sections 3–10).
 *
 * Reuses the SINGLE shared [AgentRuntime], [SecureToolExecutor], [PhoneGateway], [RunCoordinator],
 * and AndroidKeyStore AES-GCM encryption — never creating a second Agent Loop.
 */
class ProactiveTaskEngine(
    private val context: Context,
    val repository: ScheduleRepository,
    val settingsStore: ProactiveSettingsStore,
    val policy: ScheduledTaskPolicy,
    val scheduler: TaskScheduler,
    val runCoordinator: RunCoordinator,
    val notificationManager: TaskNotificationManager,
    private val agentRuntime: AgentRuntime,
    private val secureToolExecutor: SecureToolExecutor,
    private val gateway: PhoneGateway,
    private val modelConfigStore: ModelConfigStore,
    calculator: ScheduleCalculator = ScheduleCalculator()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localRuleExecutor = LocalRuleTaskExecutor(secureToolExecutor)
    private val calculatorRef = AtomicReference(calculator)

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    val tasks: Flow<List<ScheduledTask>> = repository.observeTasks()
    val recentRuns: Flow<List<ScheduledTaskRun>> = repository.observeRecentRuns()
    val globalPaused: StateFlow<Boolean> = settingsStore.globalPaused
    val activeRun: StateFlow<CoordinatedActiveRun?> = runCoordinator.activeRun

    @Volatile
    private var lastObservedLocalPerms: Set<String> = flattenGrants(gateway.permissionStore.grants.value)

    @Volatile
    private var lastObservedProviderFp: String? = modelConfigStore.state.value.config?.computeFingerprint()

    init {
        // Startup crash recovery & schedule reconciliation
        scope.launch {
            runCatching {
                repository.markInterruptedRunsOnStartup(calculatorRef.get().nowEpochMs())
                scheduler.ensureRecoveryCheckScheduled()
                reconcileAllSchedules()
            }
        }

        // Revoking local APP permissions immediately cancels any affected active background task
        scope.launch {
            gateway.permissionStore.grants.collect { currentMap ->
                val current = flattenGrants(currentMap)
                val revoked = lastObservedLocalPerms - current
                lastObservedLocalPerms = current
                if (revoked.isNotEmpty()) {
                    cancelAffectedBackgroundRunIfNeeded()
                }
            }
        }

        // Changing cloud model provider immediately cancels any active background AI task
        scope.launch {
            modelConfigStore.state.collect { state ->
                val nextFp = state.config?.computeFingerprint()
                if (lastObservedProviderFp != null && nextFp != lastObservedProviderFp) {
                    lastObservedProviderFp = nextFp
                    val cur = runCoordinator.activeRun.value
                    if (cur != null && cur.kind == CoordinatedRunKind.PROACTIVE_AI) {
                        runCoordinator.cancelActiveBackgroundTask()
                    }
                } else {
                    lastObservedProviderFp = nextFp
                }
            }
        }
    }

    /** Test hook for deterministic clock injection. */
    fun setCalculatorForTests(calculator: ScheduleCalculator) {
        calculatorRef.set(calculator)
    }

    fun currentCalculator(): ScheduleCalculator = calculatorRef.get()

    fun observeRunsForTask(taskId: String): Flow<List<ScheduledTaskRun>> =
        repository.observeRunsForTask(taskId)

    fun clearError() {
        _lastError.value = null
    }

    suspend fun listEligibleTools() = policy.listEligibleLocalReadOnlyTools()

    /**
     * Creates a new task or updates an existing task.
     * - Validates schedule & IANA timezone via [ScheduleCalculator].
     * - On substantive edits, increments `revision` and forces re-authorization (`isAuthorized = false`, `enabled = false`)
     *   unless the caller explicitly passes [confirmAuthorizationNow] = true (from the explicit Authorization Review step).
     */
    suspend fun saveTask(
        draft: ScheduledTask,
        confirmAuthorizationNow: Boolean
    ): Result<ScheduledTask> = runCatching {
        val calc = calculatorRef.get()
        val now = calc.nowEpochMs()
        calc.validateIanaZone(draft.timeZone)
        calc.parseLocalTime(draft.localTime)
        if (draft.scheduleType == ScheduleType.ONCE) {
            calc.parseLocalDate(requireNotNull(draft.onceDateIso) { "ONCE schedule requires a date" })
        }
        if (draft.scheduleType == ScheduleType.WEEKLY) {
            require(draft.daysOfWeek.isNotEmpty() && draft.daysOfWeek.all { it in 1..7 }) {
                "WEEKLY schedule requires at least one day of week"
            }
        }
        require(draft.title.trim().isNotEmpty()) { "Task title must not be blank" }
        require(draft.authConfig.allowedTools.isNotEmpty()) { "Select at least one local read-only tool" }
        require("SENSITIVE" !in draft.authConfig.allowedDataClassifications) {
            "SENSITIVE data cannot be authorized for background cloud tasks"
        }

        val existing = repository.getTask(draft.taskId)
        val substantiveChange = existing == null || ScheduleRepository.requiresReauthorization(existing, draft)
        val nextRevision = when {
            existing == null -> 1
            substantiveChange -> existing.revision + 1
            else -> existing.revision
        }

        val finalAuth = when {
            confirmAuthorizationNow -> draft.authConfig.copy(
                authorizedRevision = nextRevision,
                authorizedAtEpochMs = now,
                isAuthorized = true,
                allowedDataClassifications = draft.authConfig.allowedDataClassifications - "SENSITIVE",
                allowedCloudScopes = draft.authConfig.allowedCloudScopes - "cloud.egress.sensitive"
            )
            substantiveChange -> draft.authConfig.copy(
                authorizedRevision = 0,
                authorizedAtEpochMs = null,
                isAuthorized = false
            )
            else -> existing!!.authConfig.copy(notifyOnComplete = draft.authConfig.notifyOnComplete)
        }

        val wantEnabled = draft.enabled && finalAuth.hasValidAuthorizationForRevision(nextRevision)
        val triggerResult = if (wantEnabled) {
            calc.computeNextTrigger(
                scheduleType = draft.scheduleType,
                localTime = draft.localTime,
                timeZone = draft.timeZone,
                onceDateIso = draft.onceDateIso,
                daysOfWeek = draft.daysOfWeek,
                afterEpochMs = now
            )
        } else {
            NextTriggerResult(null)
        }

        val finalTask = draft.copy(
            title = draft.title.trim(),
            instruction = draft.instruction.trim(),
            enabled = wantEnabled && triggerResult.nextTriggerAtEpochMs != null,
            revision = nextRevision,
            nextRunAtEpochMs = triggerResult.nextTriggerAtEpochMs,
            createdAtEpochMs = existing?.createdAtEpochMs ?: now,
            updatedAtEpochMs = now,
            authConfig = finalAuth
        )

        if (existing != null && substantiveChange) {
            // Cancel any in-flight run from the old revision immediately
            runCoordinator.cancelActiveBackgroundTaskIfMatches(existing.taskId)
        }

        repository.saveTask(finalTask)
        recordSkippedDstOccurrences(finalTask, triggerResult.skippedDstOccurrences)

        if (!settingsStore.globalPaused.value && finalTask.enabled && finalTask.nextRunAtEpochMs != null) {
            scheduler.scheduleNextOccurrence(finalTask, now)
        } else {
            scheduler.cancelTask(finalTask.taskId)
        }
        _lastError.value = null
        finalTask
    }.onFailure { err ->
        _lastError.value = err.message ?: "Failed to save task"
    }

    suspend fun setTaskEnabled(taskId: String, enabled: Boolean): Result<ScheduledTask> = runCatching {
        val calc = calculatorRef.get()
        val now = calc.nowEpochMs()
        val task = requireNotNull(repository.getTask(taskId)) { "Task not found" }
        if (!enabled) {
            runCoordinator.cancelActiveBackgroundTaskIfMatches(taskId)
            scheduler.cancelTask(taskId)
            repository.updateTaskScheduleState(
                taskId = taskId,
                enabled = false,
                nextRunAtEpochMs = null,
                nowEpochMs = now
            )
            return@runCatching repository.getTask(taskId)!!
        }

        require(task.authConfig.hasValidAuthorizationForRevision(task.revision)) {
            "NEEDS_AUTHORIZATION: Task must be explicitly authorized before enabling."
        }
        val next = calc.computeNextTrigger(
            scheduleType = task.scheduleType,
            localTime = task.localTime,
            timeZone = task.timeZone,
            onceDateIso = task.onceDateIso,
            daysOfWeek = task.daysOfWeek,
            afterEpochMs = now
        )
        requireNotNull(next.nextTriggerAtEpochMs) {
            "No future trigger time exists for this schedule."
        }
        repository.updateTaskScheduleState(
            taskId = taskId,
            enabled = true,
            nextRunAtEpochMs = next.nextTriggerAtEpochMs,
            nowEpochMs = now
        )
        val updated = repository.getTask(taskId)!!
        recordSkippedDstOccurrences(updated, next.skippedDstOccurrences)
        if (!settingsStore.globalPaused.value) {
            scheduler.scheduleNextOccurrence(updated, now)
        }
        _lastError.value = null
        updated
    }.onFailure { err ->
        _lastError.value = err.message ?: "Failed to update task state"
    }

    suspend fun deleteTask(taskId: String) {
        runCoordinator.cancelActiveBackgroundTaskIfMatches(taskId)
        scheduler.cancelTask(taskId)
        repository.deleteTask(taskId)
    }

    suspend fun setGlobalPaused(paused: Boolean) {
        settingsStore.setGlobalPaused(paused)
        if (paused) {
            runCoordinator.cancelActiveBackgroundTask()
            scheduler.cancelAllScheduledTasks()
        } else {
            reconcileAllSchedules()
        }
    }

    /**
     * Reconciles all stored tasks after reboot, clock change, timezone change, or recovery check.
     * - Missed windows are recorded ONCE as MISSED and advanced to the next future slot (zero batch catch-up).
     * - Disabled / unauthorized / globally-paused tasks have their WorkManager jobs cancelled.
     */
    suspend fun reconcileAllSchedules() {
        val calc = calculatorRef.get()
        val now = calc.nowEpochMs()
        val paused = settingsStore.globalPaused.value
        val all = repository.listTasks()

        for (task in all) {
            if (paused || !task.enabled || !task.authConfig.hasValidAuthorizationForRevision(task.revision)) {
                scheduler.cancelTask(task.taskId)
                continue
            }
            val currentNext = task.nextRunAtEpochMs
            if (currentNext != null && calc.evaluateWindow(currentNext, now) == TriggerWindowEvaluation.MISSED_WINDOW) {
                val missedOccId = ScheduleCalculator.stableScheduledOccurrenceId(task.taskId, task.revision, currentNext)
                repository.tryClaimRunAtomically(
                    occurrenceId = missedOccId,
                    taskId = task.taskId,
                    taskRevision = task.revision,
                    scheduledAtEpochMs = currentNext,
                    initialStatus = TaskRunStatus.MISSED,
                    startedAtEpochMs = null,
                    completedAtEpochMs = now,
                    errorCode = "MISSED_EXECUTION_WINDOW",
                    summaryText = ""
                )
                advanceAndScheduleNext(task, afterEpochMs = now, lastRunAt = null, lastRunStatus = TaskRunStatus.MISSED)
            } else if (currentNext == null) {
                advanceAndScheduleNext(task, afterEpochMs = now, lastRunAt = null, lastRunStatus = null)
            } else {
                scheduler.scheduleNextOccurrence(task, now)
            }
        }
    }

    /**
     * Manual "Run Now" from Tasks UI.
     * Obeys the EXACT SAME security policy, read-only restrictions, global pause, and RunCoordinator limits!
     */
    suspend fun runTaskNow(taskId: String): ScheduledTaskRun? {
        val task = repository.getTask(taskId) ?: return null
        val now = calculatorRef.get().nowEpochMs()
        val occId = ScheduleCalculator.manualOccurrenceId(
            taskId = task.taskId,
            revision = task.revision,
            nowEpochMs = now,
            nonce = UUID.randomUUID().toString().take(8)
        )
        return executeScheduledOccurrence(
            taskId = task.taskId,
            expectedRevision = task.revision,
            occurrenceId = occId,
            scheduledAtEpochMs = now,
            isManualRun = true
        )
    }

    /**
     * Core occurrence execution entry point shared by WorkManager (`ScheduledTaskWorker`) and manual Run Now.
     */
    suspend fun executeScheduledOccurrence(
        taskId: String,
        expectedRevision: Int,
        occurrenceId: String,
        scheduledAtEpochMs: Long,
        isManualRun: Boolean
    ): ScheduledTaskRun? {
        val calc = calculatorRef.get()
        val now = calc.nowEpochMs()

        // 1. Check global pause
        if (settingsStore.globalPaused.value) {
            val task = repository.getTask(taskId) ?: return null
            if (task.revision != expectedRevision) return null
            val claimed = repository.tryClaimRunAtomically(
                occurrenceId = occurrenceId,
                taskId = taskId,
                taskRevision = expectedRevision,
                scheduledAtEpochMs = scheduledAtEpochMs,
                initialStatus = TaskRunStatus.SKIPPED,
                startedAtEpochMs = now,
                completedAtEpochMs = now,
                errorCode = "GLOBAL_PAUSED"
            )
            return if (claimed) repository.getRun(occurrenceId) else null
        }

        // 2. Load live task & reject deleted / disabled / stale-revision workers BEFORE claiming!
        val task = repository.getTask(taskId) ?: return null
        if (task.revision != expectedRevision) {
            // Old revision worker MUST invalidate cleanly with zero execution or notification
            return null
        }
        if (!isManualRun && !task.enabled) {
            return null
        }

        // 3. Scheduled window evaluation (skip missed windows without batch catch-up)
        if (!isManualRun) {
            when (calc.evaluateWindow(scheduledAtEpochMs, now)) {
                TriggerWindowEvaluation.MISSED_WINDOW -> {
                    val claimed = repository.tryClaimRunAtomically(
                        occurrenceId = occurrenceId,
                        taskId = taskId,
                        taskRevision = task.revision,
                        scheduledAtEpochMs = scheduledAtEpochMs,
                        initialStatus = TaskRunStatus.MISSED,
                        startedAtEpochMs = null,
                        completedAtEpochMs = now,
                        errorCode = "MISSED_EXECUTION_WINDOW"
                    )
                    if (claimed) {
                        advanceAndScheduleNext(task, afterEpochMs = now, lastRunAt = null, lastRunStatus = TaskRunStatus.MISSED)
                        return repository.getRun(occurrenceId)
                    }
                    return null
                }
                TriggerWindowEvaluation.TOO_EARLY,
                TriggerWindowEvaluation.READY_TO_RUN -> Unit
            }
        }

        // 4. ATOMIC occurrence claim via Room PRIMARY KEY constraint (blocks duplicate WorkManager callbacks!)
        val claimed = repository.tryClaimRunAtomically(
            occurrenceId = occurrenceId,
            taskId = taskId,
            taskRevision = task.revision,
            scheduledAtEpochMs = scheduledAtEpochMs,
            initialStatus = TaskRunStatus.RUNNING,
            startedAtEpochMs = now
        )
        if (!claimed) {
            return null
        }

        // 5. Evaluate independent proactive task authorization & live APP permissions/tool hashes
        val policyResult = policy.evaluateBeforeRun(task)
        if (policyResult is PolicyValidationResult.NeedsAuthorization) {
            val notif = notificationManager.notifyRunOutcome(task, occurrenceId, TaskRunStatus.NEEDS_AUTHORIZATION)
            repository.completeRun(
                occurrenceId = occurrenceId,
                status = TaskRunStatus.NEEDS_AUTHORIZATION,
                runId = null,
                resultSummary = policyResult.detail,
                errorCode = policyResult.reasonCode,
                toolRecords = emptyList(),
                notificationStatus = notif,
                completedAtEpochMs = calc.nowEpochMs()
            )
            if (!isManualRun) {
                advanceAndScheduleNext(task, afterEpochMs = calc.nowEpochMs(), lastRunAt = now, lastRunStatus = TaskRunStatus.NEEDS_AUTHORIZATION)
            } else {
                repository.updateTaskScheduleState(
                    taskId = task.taskId,
                    enabled = task.enabled,
                    nextRunAtEpochMs = task.nextRunAtEpochMs,
                    lastRunAtEpochMs = now,
                    lastRunStatus = TaskRunStatus.NEEDS_AUTHORIZATION,
                    nowEpochMs = calc.nowEpochMs()
                )
            }
            return repository.getRun(occurrenceId)
        }
        val allowed = policyResult as PolicyValidationResult.Allowed

        // 6. Acquire unified RunCoordinator (no concurrent Agent runs, no infinite queueing)
        val leaseId = "proactive-${UUID.randomUUID().toString().take(10)}"
        val runKind = if (task.taskType == ProactiveTaskType.AI) CoordinatedRunKind.PROACTIVE_AI else CoordinatedRunKind.PROACTIVE_RULE
        val acquire = runCoordinator.tryAcquire(
            leaseId = leaseId,
            kind = runKind,
            label = task.title,
            taskId = task.taskId,
            occurrenceId = occurrenceId
        )
        if (acquire is RunAcquireResult.Busy) {
            repository.completeRun(
                occurrenceId = occurrenceId,
                status = TaskRunStatus.SKIPPED,
                runId = null,
                resultSummary = "",
                errorCode = "CONCURRENT_RUN_ACTIVE",
                toolRecords = emptyList(),
                notificationStatus = NotificationDeliveryStatus.NOT_NEEDED,
                completedAtEpochMs = calc.nowEpochMs()
            )
            if (!isManualRun) {
                advanceAndScheduleNext(task, afterEpochMs = calc.nowEpochMs(), lastRunAt = now, lastRunStatus = TaskRunStatus.SKIPPED)
            }
            return repository.getRun(occurrenceId)
        }
        val lease = (acquire as RunAcquireResult.Acquired).lease

        val runId = "ptask-run-${UUID.randomUUID().toString().take(10)}"
        val maxDurationMs = (task.authConfig.maxDurationSec.coerceIn(10, 120)) * 1000L
        val liveRecheck: () -> String? = {
            checkLiveTaskValiditySync(taskId = task.taskId, expectedRevision = task.revision, isManualRun = isManualRun)
        }

        try {
            var finalStatus: TaskRunStatus = TaskRunStatus.CANCELLED
            var finalSummary = ""
            var finalError: String? = "CANCELLED"
            var finalTools: List<ToolExecutionRecord> = emptyList()
            var actualRunId: String? = runId

            coroutineScope {
                val execJob = launch {
                    val isZh = AppLocaleManager.createLocalizedContext(context).resources.configuration.locales[0]?.language == "zh"
                    try {
                        withTimeout(maxDurationMs) {
                            if (task.taskType == ProactiveTaskType.RULE) {
                                val ruleOutcome = localRuleExecutor.execute(
                                    task = task,
                                    runId = runId,
                                    resolvedTools = allowed.resolvedTools,
                                    nowEpochMs = calc.nowEpochMs(),
                                    isZhLocale = isZh,
                                    livePolicyRecheck = liveRecheck
                                )
                                finalStatus = ruleOutcome.status
                                finalSummary = ruleOutcome.summary
                                finalError = ruleOutcome.errorCode
                                finalTools = ruleOutcome.toolRecords
                            } else {
                                val provider = modelConfigStore.buildProvider()
                                if (provider == null) {
                                    finalStatus = TaskRunStatus.NEEDS_AUTHORIZATION
                                    finalSummary = "Model provider is not configured."
                                    finalError = "MODEL_NOT_CONFIGURED"
                                } else {
                                    val aiPolicy = AgentRunExecutionPolicy(
                                        readOnlyOnly = true,
                                        allowRemoteDevices = false,
                                        allowInteractivePrompts = false,
                                        allowedToolBindings = allowed.allowedBindingKeys,
                                        maxModelTurnsOverride = task.authConfig.maxModelTurns.coerceIn(1, 4),
                                        maxToolCallsOverride = task.authConfig.maxToolCalls.coerceIn(1, 10),
                                        maxRunActiveDurationMsOverride = maxDurationMs,
                                        livePolicyRecheck = liveRecheck,
                                        taskCloudEgressEvaluator = { tool, classification, scope ->
                                            policy.isTaskCloudEgressAllowed(task, tool, classification, scope)
                                        }
                                    )
                                    val agentRes = agentRuntime.executeRun(
                                        userMessage = task.instruction,
                                        priorMessages = emptyList(),
                                        modelProvider = provider,
                                        executionPolicy = aiPolicy
                                    )
                                    actualRunId = agentRes.runId
                                    finalTools = agentRes.toolRecords

                                    val succeededTools = agentRes.toolRecords.count { it.status == "SUCCESS" || it.status == "REPLAYED" }
                                    val deniedOrFailedTools = agentRes.toolRecords.count { it.status != "SUCCESS" && it.status != "REPLAYED" }

                                    when (agentRes.finalState) {
                                        RunState.COMPLETED -> {
                                            if (agentRes.toolRecords.isEmpty() || succeededTools == 0) {
                                                // Section 9.3: Do NOT mark a task COMPLETED if zero authorized queries actually succeeded!
                                                val anyBlocked = agentRes.toolRecords.any { it.status.startsWith("DENIED") || it.cloudEgressBlocked }
                                                finalStatus = if (anyBlocked) TaskRunStatus.FAILED else TaskRunStatus.PARTIAL
                                                finalError = if (anyBlocked) "NO_AUTHORIZED_TOOL_SUCCEEDED" else "NO_TOOL_QUERY_EXECUTED"
                                                finalSummary = agentRes.assistantMessage.orEmpty()
                                            } else if (deniedOrFailedTools > 0) {
                                                finalStatus = TaskRunStatus.PARTIAL
                                                finalError = "PARTIAL_TOOL_FAILURES"
                                                finalSummary = agentRes.assistantMessage.orEmpty()
                                            } else {
                                                finalStatus = TaskRunStatus.COMPLETED
                                                finalError = null
                                                finalSummary = agentRes.assistantMessage.orEmpty()
                                            }
                                        }
                                        RunState.CANCELLED -> {
                                            finalStatus = TaskRunStatus.CANCELLED
                                            finalError = "CANCELLED"
                                            finalSummary = agentRes.partialAssistantText.orEmpty()
                                        }
                                        else -> {
                                            val errText = agentRes.errorMessage.orEmpty()
                                            finalStatus = if (errText.startsWith("POLICY_REVOKED")) {
                                                TaskRunStatus.NEEDS_AUTHORIZATION
                                            } else {
                                                TaskRunStatus.FAILED
                                            }
                                            finalError = errText.take(120).ifBlank { "AI_RUN_FAILED" }
                                            finalSummary = agentRes.partialAssistantText.orEmpty()
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: TimeoutCancellationException) {
                        finalStatus = TaskRunStatus.FAILED
                        finalError = "EXECUTION_TIMEOUT"
                        finalSummary = ""
                    } catch (_: CancellationException) {
                        finalStatus = TaskRunStatus.CANCELLED
                        finalError = "CANCELLED"
                        finalSummary = ""
                    }
                }

                lease.attachJob(execJob)
                execJob.join()
            }

            // Re-verify live task status & authorization right BEFORE delivering result/notification!
            val postRevocation = liveRecheck()
            val deliveredNotifStatus = if (postRevocation != null) {
                if (finalStatus == TaskRunStatus.COMPLETED || finalStatus == TaskRunStatus.PARTIAL) {
                    finalStatus = TaskRunStatus.NEEDS_AUTHORIZATION
                    finalError = "POST_RUN_REVOKED:$postRevocation"
                    finalSummary = ""
                }
                NotificationDeliveryStatus.SUPPRESSED_BY_POLICY
            } else {
                notificationManager.notifyRunOutcome(task, occurrenceId, finalStatus)
            }

            val doneAt = calc.nowEpochMs()
            repository.completeRun(
                occurrenceId = occurrenceId,
                status = finalStatus,
                runId = actualRunId,
                resultSummary = finalSummary,
                errorCode = finalError,
                toolRecords = finalTools,
                notificationStatus = deliveredNotifStatus,
                completedAtEpochMs = doneAt
            )

            // Update task schedule state & enqueue next occurrence if still active and enabled
            val latestTask = repository.getTask(task.taskId)
            if (latestTask != null && latestTask.revision == task.revision) {
                if (!isManualRun) {
                    advanceAndScheduleNext(latestTask, afterEpochMs = doneAt, lastRunAt = doneAt, lastRunStatus = finalStatus)
                } else {
                    repository.updateTaskScheduleState(
                        taskId = latestTask.taskId,
                        enabled = latestTask.enabled,
                        nextRunAtEpochMs = latestTask.nextRunAtEpochMs,
                        lastRunAtEpochMs = doneAt,
                        lastRunStatus = finalStatus,
                        nowEpochMs = doneAt
                    )
                }
            }
            return repository.getRun(occurrenceId)
        } finally {
            lease.release()
        }
    }

    private suspend fun advanceAndScheduleNext(
        task: ScheduledTask,
        afterEpochMs: Long,
        lastRunAt: Long?,
        lastRunStatus: TaskRunStatus?
    ) {
        val calc = calculatorRef.get()
        if (task.scheduleType == ScheduleType.ONCE) {
            scheduler.cancelTask(task.taskId)
            repository.updateTaskScheduleState(
                taskId = task.taskId,
                enabled = false,
                nextRunAtEpochMs = null,
                lastRunAtEpochMs = lastRunAt,
                lastRunStatus = lastRunStatus,
                nowEpochMs = afterEpochMs
            )
            return
        }

        val nextRes = calc.computeNextTrigger(
            scheduleType = task.scheduleType,
            localTime = task.localTime,
            timeZone = task.timeZone,
            onceDateIso = task.onceDateIso,
            daysOfWeek = task.daysOfWeek,
            afterEpochMs = afterEpochMs
        )
        repository.updateTaskScheduleState(
            taskId = task.taskId,
            enabled = task.enabled && nextRes.nextTriggerAtEpochMs != null,
            nextRunAtEpochMs = nextRes.nextTriggerAtEpochMs,
            lastRunAtEpochMs = lastRunAt,
            lastRunStatus = lastRunStatus,
            nowEpochMs = afterEpochMs
        )
        val refreshed = repository.getTask(task.taskId) ?: return
        recordSkippedDstOccurrences(refreshed, nextRes.skippedDstOccurrences)
        if (!settingsStore.globalPaused.value && refreshed.enabled && refreshed.nextRunAtEpochMs != null) {
            scheduler.scheduleNextOccurrence(refreshed, afterEpochMs)
        } else {
            scheduler.cancelTask(refreshed.taskId)
        }
    }

    private suspend fun recordSkippedDstOccurrences(
        task: ScheduledTask,
        skipped: List<SkippedDstOccurrence>
    ) {
        if (skipped.isEmpty()) return
        val now = calculatorRef.get().nowEpochMs()
        for (item in skipped) {
            val occId = "dst-skip:${task.taskId}:r${task.revision}:${item.localDateTimeIso}"
            repository.tryClaimRunAtomically(
                occurrenceId = occId,
                taskId = task.taskId,
                taskRevision = task.revision,
                scheduledAtEpochMs = now,
                initialStatus = TaskRunStatus.SKIPPED,
                startedAtEpochMs = null,
                completedAtEpochMs = now,
                errorCode = item.reason,
                summaryText = "Skipped non-existent DST local time ${item.localDateTimeIso} (${item.timeZone})."
            )
        }
    }

    /**
     * Synchronous live check invoked inside `AgentRuntime` and `LocalRuleTaskExecutor` right before
     * every model call, tool execution, cloud egress, and notification delivery.
     */
    private fun checkLiveTaskValiditySync(
        taskId: String,
        expectedRevision: Int,
        isManualRun: Boolean
    ): String? {
        if (settingsStore.globalPaused.value) return "GLOBAL_PAUSED"
        return runBlocking {
            val liveTask = repository.getTask(taskId) ?: return@runBlocking "TASK_DELETED"
            if (liveTask.revision != expectedRevision) return@runBlocking "TASK_REVISION_CHANGED"
            if (!isManualRun && !liveTask.enabled) return@runBlocking "TASK_DISABLED"
            when (val res = policy.evaluateBeforeRun(liveTask)) {
                is PolicyValidationResult.Allowed -> null
                is PolicyValidationResult.NeedsAuthorization -> res.reasonCode
            }
        }
    }

    private fun flattenGrants(grantsMap: Map<String, Set<String>>): Set<String> =
        grantsMap.entries.flatMap { (scopeKey, perms) -> perms.map { "$scopeKey|$it" } }.toSet()

    private suspend fun cancelAffectedBackgroundRunIfNeeded() {
        val active = runCoordinator.activeRun.value ?: return
        if (active.kind == CoordinatedRunKind.MANUAL_CHAT) return
        val taskId = active.taskId ?: return
        val task = repository.getTask(taskId)
        if (task == null || policy.evaluateBeforeRun(task) is PolicyValidationResult.NeedsAuthorization) {
            runCoordinator.cancelActiveBackgroundTaskIfMatches(taskId)
        }
    }
}
