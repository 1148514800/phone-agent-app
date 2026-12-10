package com.paos.phoneagent.proactive

import android.content.Context
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.ModelRoutingPolicy
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.TaskAuthorizationHandle
import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.PhoneGateway
import com.paos.locale.AppLocaleManager
import com.paos.memory.MemoryContextPayload
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryLifecycleManager
import com.paos.memory.MemoryMutationEvent
import com.paos.memory.MemoryMutationKind
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.memory.MemorySettingsStore
import com.paos.phoneagent.security.ModelConfigStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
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
    calculator: ScheduleCalculator = ScheduleCalculator(),
    private val memoryManager: MemoryLifecycleManager? = null,
    private val memorySettingsStore: MemorySettingsStore? = null,
    private val localModelManager: LocalModelManager? = null,
    private val modelRoutingPolicy: ModelRoutingPolicy? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localRuleExecutor = LocalRuleTaskExecutor(secureToolExecutor)
    private val calculatorRef = AtomicReference(calculator)
    private val processStartEpochMs: Long = calculator.nowEpochMs()
    private val policyRevocationEpoch = AtomicLong(0L)
    private val activeCloudProviderRef = AtomicReference<ModelProvider?>(null)
    private val activeBgTaskAuthRef = AtomicReference<TaskAuthorizationHandle?>(null)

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

    @Volatile
    private var lastObservedCredentialRev: Long = modelConfigStore.state.value.credentialRevision

    init {
        // Startup crash recovery & schedule reconciliation (Phase 3.6 Section 2.3:
        // only marks pre-startup RUNNING rows as INTERRUPTED and never cancels newly claimed active runs!)
        scope.launch {
            runCatching {
                val activeOcc = runCoordinator.activeRun.value?.occurrenceId
                repository.markInterruptedRunsOnStartup(
                    nowEpochMs = calculatorRef.get().nowEpochMs(),
                    cutoffEpochMs = processStartEpochMs,
                    excludeOccurrenceId = activeOcc
                )
                scheduler.ensureRecoveryCheckScheduled()
                reconcileAllSchedules(clockChanged = false)
            }
        }

        // Revoking local APP permissions immediately cancels any affected active background task
        scope.launch {
            gateway.permissionStore.grants.collect { currentMap ->
                val current = flattenGrants(currentMap)
                val revoked = lastObservedLocalPerms - current
                lastObservedLocalPerms = current
                if (revoked.isNotEmpty()) {
                    policyRevocationEpoch.incrementAndGet()
                    cancelAffectedBackgroundRunIfNeeded()
                }
            }
        }

        // Changing cloud model provider OR rotating/clearing API key immediately cancels any active background AI task
        scope.launch {
            modelConfigStore.state.collect { state ->
                val nextFp = state.config?.computeFingerprint()
                val nextCredRev = state.credentialRevision
                val fpChanged = lastObservedProviderFp != null && nextFp != lastObservedProviderFp
                val credChanged = nextCredRev != lastObservedCredentialRev
                lastObservedProviderFp = nextFp
                lastObservedCredentialRev = nextCredRev
                if (fpChanged || credChanged) {
                    policyRevocationEpoch.incrementAndGet()
                    val reason = if (credChanged && !fpChanged) "CLOUD_CREDENTIAL_CHANGED" else "CLOUD_PROVIDER_CHANGED"
                    val bgAuth = activeBgTaskAuthRef.get()
                    if (bgAuth != null) {
                        bgAuth.markRevoked(reason)
                        modelRoutingPolicy?.cancelPermitsForTask(bgAuth.context.taskRunId, reason)
                    }
                    val cur = runCoordinator.activeRun.value
                    if (cur != null && cur.kind == CoordinatedRunKind.PROACTIVE_AI) {
                        activeCloudProviderRef.get()?.cancelActiveRequest()
                        runCoordinator.cancelActiveBackgroundTask()
                    }
                }
            }
        }

        // Phase 3.7.1 & 3.7.2: Observe unified ModelRoutingPolicy; latch sticky revocation on active background AI task
        // and cancel its request permits immediately when cloud authorization, provider, or API key credential changes.
        // Local RULE tasks are NEVER affected by cloud routing policy changes!
        modelRoutingPolicy?.let { routingPol ->
            var lastObservedPolicyRev = routingPol.currentRevision()
            scope.launch {
                routingPol.snapshot.collect { snap ->
                    if (snap.revision != lastObservedPolicyRev) {
                        lastObservedPolicyRev = snap.revision
                        val bgAuth = activeBgTaskAuthRef.get()
                        val decision = if (bgAuth != null) {
                            bgAuth.evaluateAgainst(snap, ModelRequestOrigin.BACKGROUND_PROACTIVE_AI)
                        } else {
                            snap.isCloudAllowedFor(ModelRequestOrigin.BACKGROUND_PROACTIVE_AI)
                        }
                        val cur = runCoordinator.activeRun.value
                        if (!decision.allowed) {
                            bgAuth?.markRevoked(decision.reasonCode)
                            if (bgAuth != null) {
                                routingPol.cancelPermitsForTask(bgAuth.context.taskRunId, decision.reasonCode)
                            }
                            if (cur != null && cur.kind == CoordinatedRunKind.PROACTIVE_AI) {
                                activeCloudProviderRef.get()?.cancelActiveRequest()
                                runCoordinator.cancelActiveBackgroundTask()
                            }
                        }
                    }
                }
            }
        }

        // Phase 3.6 Section 11.4 & 13: Observe memory mutations to cancel affected AI tasks and redact derived runs
        memoryManager?.let { mgr ->
            scope.launch {
                mgr.mutations.collect { event ->
                    when (event.kind) {
                        MemoryMutationKind.UPDATED,
                        MemoryMutationKind.DISABLED,
                        MemoryMutationKind.DELETED,
                        MemoryMutationKind.GRANT_REVOKED -> onMemoryRevokedOrMutated(event)
                        else -> Unit
                    }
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

    fun observeRecentRuns(limit: Int = 50): Flow<List<ScheduledTaskRun>> =
        repository.observeRecentRuns(limit)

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
            policyRevocationEpoch.incrementAndGet()
            runCoordinator.cancelActiveBackgroundTaskIfMatches(existing.taskId)
        }

        repository.saveTask(finalTask)
        if (confirmAuthorizationNow && finalTask.taskType == ProactiveTaskType.AI) {
            memoryManager?.setBackgroundTaskMemoryGrants(
                taskId = finalTask.taskId,
                taskRevision = finalTask.revision,
                memoryIds = finalTask.authConfig.authorizedMemoryIds,
                providerFingerprint = finalTask.authConfig.providerFingerprint.orEmpty(),
                nowEpochMs = now
            )
        } else if (finalTask.taskType == ProactiveTaskType.RULE || substantiveChange) {
            memoryManager?.repository?.revokeGrantsForTask(finalTask.taskId)
        }
        recordSkippedDstOccurrences(finalTask, triggerResult.skippedDstOccurrences)

        if (!settingsStore.globalPaused.value && finalTask.enabled && finalTask.nextRunAtEpochMs != null) {
            scheduler.scheduleNextOccurrence(finalTask, now, forceReplace = substantiveChange)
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
        memoryManager?.repository?.revokeGrantsForTask(taskId)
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
     * - Phase 3.6 Section 2.3: Does NOT cancel valid ENQUEUED/RUNNING WorkManager instances for the
     *   same occurrenceId unless [clockChanged] is true (and even then skips currently running tasks).
     * - Missed windows are recorded ONCE as MISSED and advanced to the next future slot (zero batch catch-up).
     * - Disabled / unauthorized / globally-paused tasks have their WorkManager jobs cancelled.
     */
    suspend fun reconcileAllSchedules(clockChanged: Boolean = false) {
        val calc = calculatorRef.get()
        val now = calc.nowEpochMs()
        val paused = settingsStore.globalPaused.value
        val all = repository.listTasks()
        val activeTaskId = runCoordinator.activeRun.value?.taskId

        for (task in all) {
            if (paused || !task.enabled || !task.authConfig.hasValidAuthorizationForRevision(task.revision)) {
                scheduler.cancelTask(task.taskId)
                continue
            }
            if (activeTaskId == task.taskId) {
                // Never disrupt a task that is actively executing right now
                continue
            }
            val currentNext = task.nextRunAtEpochMs
            if (currentNext != null && calc.evaluateWindow(currentNext, now) == TriggerWindowEvaluation.MISSED_WINDOW) {
                val missedOccId = ScheduleCalculator.stableScheduledOccurrenceId(task.taskId, task.revision, currentNext)
                val claimed = repository.tryClaimRunAtomically(
                    occurrenceId = missedOccId,
                    taskId = task.taskId,
                    taskRevision = task.revision,
                    scheduledAtEpochMs = currentNext,
                    initialStatus = TaskRunStatus.MISSED,
                    startedAtEpochMs = null,
                    completedAtEpochMs = now,
                    errorCode = "MISSED_EXECUTION_WINDOW",
                    summaryText = "",
                    requireEnabled = true,
                    expectedNextRunAtEpochMs = currentNext
                )
                if (claimed) {
                    advanceAndScheduleNext(task, afterEpochMs = now, lastRunAt = null, lastRunStatus = TaskRunStatus.MISSED)
                }
            } else if (currentNext == null) {
                advanceAndScheduleNext(task, afterEpochMs = now, lastRunAt = null, lastRunStatus = null)
            } else {
                val existingRun = repository.getRun(
                    ScheduleCalculator.stableScheduledOccurrenceId(task.taskId, task.revision, currentNext)
                )
                if (existingRun != null && existingRun.status != TaskRunStatus.RUNNING) {
                    // Occurrence already finalized (e.g. INTERRUPTED after crash) -> advance cleanly to next future slot!
                    advanceAndScheduleNext(task, afterEpochMs = maxOf(now, currentNext), lastRunAt = null, lastRunStatus = null)
                } else {
                    scheduler.scheduleNextOccurrence(task, now, forceReplace = clockChanged)
                }
            }
        }
    }

    /**
     * Retries ONLY notification delivery for an already-persisted run (Phase 3.6 Section 2.5).
     * NEVER re-executes the Agent or tool queries!
     */
    suspend fun retryNotificationDelivery(occurrenceId: String): NotificationDeliveryStatus? {
        val run = repository.getRun(occurrenceId) ?: return null
        if (run.status == TaskRunStatus.RUNNING || run.status == TaskRunStatus.SCHEDULED) return null
        val task = repository.getTask(run.taskId) ?: return null
        if (settingsStore.globalPaused.value || task.revision != run.taskRevision) {
            repository.updateNotificationStatus(occurrenceId, NotificationDeliveryStatus.SUPPRESSED_BY_POLICY)
            return NotificationDeliveryStatus.SUPPRESSED_BY_POLICY
        }
        val status = notificationManager.notifyRunOutcome(task, occurrenceId, run.status)
        repository.updateNotificationStatus(occurrenceId, status)
        return status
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

        // 3. Scheduled window & current-slot evaluation (Phase 3.6 Section 2.2: TOO_EARLY MUST NOT execute!)
        if (!isManualRun) {
            if (task.nextRunAtEpochMs != scheduledAtEpochMs) {
                // Stale worker for a superseded trigger slot -> reject cleanly with zero execution
                return null
            }
            when (calc.evaluateWindow(scheduledAtEpochMs, now)) {
                TriggerWindowEvaluation.TOO_EARLY -> {
                    // Reschedule accurately for the remaining delay; NEVER claim or execute early!
                    scheduler.scheduleNextOccurrence(task, now, forceReplace = true)
                    return null
                }
                TriggerWindowEvaluation.MISSED_WINDOW -> {
                    val claimed = repository.tryClaimRunAtomically(
                        occurrenceId = occurrenceId,
                        taskId = taskId,
                        taskRevision = task.revision,
                        scheduledAtEpochMs = scheduledAtEpochMs,
                        initialStatus = TaskRunStatus.MISSED,
                        startedAtEpochMs = null,
                        completedAtEpochMs = now,
                        errorCode = "MISSED_EXECUTION_WINDOW",
                        requireEnabled = true,
                        expectedNextRunAtEpochMs = scheduledAtEpochMs
                    )
                    if (claimed) {
                        advanceAndScheduleNext(task, afterEpochMs = now, lastRunAt = null, lastRunStatus = TaskRunStatus.MISSED)
                        return repository.getRun(occurrenceId)
                    }
                    return null
                }
                TriggerWindowEvaluation.READY_TO_RUN -> Unit
            }
        }

        // 4. ATOMIC occurrence claim inside Room transaction validating revision, enabled, nextRunAt, window & globalPause!
        val claimed = repository.tryClaimRunAtomically(
            occurrenceId = occurrenceId,
            taskId = taskId,
            taskRevision = task.revision,
            scheduledAtEpochMs = scheduledAtEpochMs,
            initialStatus = TaskRunStatus.RUNNING,
            startedAtEpochMs = now,
            requireEnabled = !isManualRun,
            expectedNextRunAtEpochMs = if (isManualRun) null else scheduledAtEpochMs,
            claimValidator = { live ->
                !settingsStore.globalPaused.value &&
                    (isManualRun || calc.evaluateWindow(scheduledAtEpochMs, calc.nowEpochMs()) == TriggerWindowEvaluation.READY_TO_RUN) &&
                    (isManualRun || live.nextRunAtEpochMs == scheduledAtEpochMs)
            }
        )
        if (!claimed) {
            return null
        }

        // 5. Evaluate independent proactive task authorization & live APP permissions/tool hashes
        val policyResult = policy.evaluateBeforeRun(task)
        if (policyResult is PolicyValidationResult.NeedsAuthorization) {
            // Phase 3.6 Section 2.5: Persist run result FIRST, then send notification and update notificationStatus!
            val doneAt = calc.nowEpochMs()
            repository.completeRun(
                occurrenceId = occurrenceId,
                status = TaskRunStatus.NEEDS_AUTHORIZATION,
                runId = null,
                resultSummary = "",
                errorCode = policyResult.reasonCode,
                toolRecords = emptyList(),
                notificationStatus = NotificationDeliveryStatus.NOT_NEEDED,
                completedAtEpochMs = doneAt
            )
            val notif = notificationManager.notifyRunOutcome(task, occurrenceId, TaskRunStatus.NEEDS_AUTHORIZATION)
            repository.updateNotificationStatus(occurrenceId, notif)
            if (!isManualRun) {
                advanceAndScheduleNext(task, afterEpochMs = doneAt, lastRunAt = now, lastRunStatus = TaskRunStatus.NEEDS_AUTHORIZATION)
            } else {
                repository.updateTaskLastRunConditional(
                    taskId = task.taskId,
                    expectedRevision = task.revision,
                    lastRunAtEpochMs = now,
                    lastRunStatus = TaskRunStatus.NEEDS_AUTHORIZATION,
                    nowEpochMs = doneAt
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
            val doneAt = calc.nowEpochMs()
            repository.completeRun(
                occurrenceId = occurrenceId,
                status = TaskRunStatus.SKIPPED,
                runId = null,
                resultSummary = "",
                errorCode = "CONCURRENT_RUN_ACTIVE",
                toolRecords = emptyList(),
                notificationStatus = NotificationDeliveryStatus.NOT_NEEDED,
                completedAtEpochMs = doneAt
            )
            if (!isManualRun) {
                advanceAndScheduleNext(task, afterEpochMs = doneAt, lastRunAt = now, lastRunStatus = TaskRunStatus.SKIPPED)
            }
            return repository.getRun(occurrenceId)
        }
        val lease = (acquire as RunAcquireResult.Acquired).lease

        val runId = "ptask-run-${UUID.randomUUID().toString().take(10)}"
        val startRevocationEpoch = policyRevocationEpoch.get()
        val maxDurationMs = (task.authConfig.maxDurationSec.coerceIn(10, 120)) * 1000L
        val liveRecheck: () -> String? = {
            if (policyRevocationEpoch.get() != startRevocationEpoch) {
                "POLICY_REVOKED_DURING_RUN"
            } else {
                checkLiveTaskValiditySync(taskId = task.taskId, expectedRevision = task.revision, isManualRun = isManualRun)
            }
        }

        var finalStatus: TaskRunStatus = TaskRunStatus.CANCELLED
        var finalSummary = ""
        var finalError: String? = "CANCELLED"
        var finalTools: List<ToolExecutionRecord> = emptyList()
        var actualRunId: String? = runId
        var persistedTerminal = false
        var usedMemoryProvenance: Set<String> = emptySet()
        var usedMemoryEntries: List<MemoryEntry> = emptyList()

        try {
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
                                // Phase 3.7.1 & 3.7.2: Immutable TaskAuthorizationHandle + Unified ModelRoutingPolicy enforcement!
                                // Covers STRICT LOCAL, LOCAL_FIRST without cloud fallback authorization, privacy-local-only,
                                // provider switches, and API key credential rotation.
                                val bgTaskAuth = modelRoutingPolicy?.createTaskAuthorization(
                                    taskRunId = runId,
                                    origin = ModelRequestOrigin.BACKGROUND_PROACTIVE_AI
                                )
                                val cloudPolicyDecision = if (bgTaskAuth != null) {
                                    bgTaskAuth.evaluateAgainst(
                                        liveSnapshot = modelRoutingPolicy.currentSnapshot(),
                                        requestOrigin = ModelRequestOrigin.BACKGROUND_PROACTIVE_AI
                                    )
                                } else {
                                    modelRoutingPolicy?.evaluateCloudRequest(
                                        origin = ModelRequestOrigin.BACKGROUND_PROACTIVE_AI
                                    )
                                }
                                val fallbackCfg = localModelManager?.currentConfig()
                                val blockedReason: String? = when {
                                    cloudPolicyDecision != null && !cloudPolicyDecision.allowed -> cloudPolicyDecision.reasonCode
                                    cloudPolicyDecision == null && fallbackCfg?.routingMode == ModelRoutingMode.LOCAL ->
                                        "STRICT_LOCAL_BACKGROUND_DEFERRED"
                                    cloudPolicyDecision == null && fallbackCfg?.routingMode == ModelRoutingMode.LOCAL_FIRST &&
                                        !fallbackCfg.allowCloudFallbackInLocalFirst ->
                                        "LOCAL_FIRST_BACKGROUND_CLOUD_NOT_AUTHORIZED"
                                    else -> null
                                }

                                if (blockedReason != null) {
                                    finalStatus = TaskRunStatus.SKIPPED
                                    finalError = blockedReason
                                    finalSummary = when (blockedReason) {
                                        "STRICT_LOCAL_BACKGROUND_DEFERRED" -> if (isZh) {
                                            "当前处于严格本地模式，禁止后台调用云端模型；由于 Android 后台资源限制，端侧模型不在后台常驻运行，本次 AI 定时任务已跳过（本地规则任务不受影响）。"
                                        } else {
                                            "Strict Local Mode blocks background cloud LLM calls, and on-device LLMs are not kept resident in Android background workers. This AI task was skipped; deterministic local rule tasks remain available offline."
                                        }
                                        "LOCAL_FIRST_BACKGROUND_CLOUD_NOT_AUTHORIZED" -> if (isZh) {
                                            "当前处于本地优先模式且未授权云端降级，后台 AI 任务不可静默调用云端模型，本次已跳过（本地规则任务不受影响）。"
                                        } else {
                                            "Local-First mode without authorized cloud fallback blocks background cloud LLM calls. This AI task was skipped; local rule tasks remain unaffected."
                                        }
                                        else -> if (isZh) {
                                            "受当前模型路由策略限制（$blockedReason），后台 AI 任务已跳过。"
                                        } else {
                                            "Background AI task skipped due to active model routing policy ($blockedReason)."
                                        }
                                    }
                                } else {
                                val capturedPolicyRev = bgTaskAuth?.context?.createdPolicyRevision
                                    ?: cloudPolicyDecision?.snapshot?.revision
                                val provider = modelConfigStore.buildProvider(
                                    origin = ModelRequestOrigin.BACKGROUND_PROACTIVE_AI,
                                    expectedRevision = capturedPolicyRev,
                                    policyOverride = modelRoutingPolicy,
                                    taskAuthorization = bgTaskAuth
                                )
                                if (provider == null) {
                                    finalStatus = TaskRunStatus.NEEDS_AUTHORIZATION
                                    finalSummary = ""
                                    finalError = "MODEL_NOT_CONFIGURED"
                                } else {
                                    // Phase 3.6 Section 11.3 & 13: Resolve ONLY explicitly task-bound memories
                                    // (never inherits foreground grants, never auto-fetches unrelated memories!)
                                    val taskMemPayload = resolveTaskAuthorizedMemoryContext(
                                        task = task,
                                        providerFingerprint = provider.providerFingerprint,
                                        nowEpochMs = calc.nowEpochMs()
                                    )
                                    usedMemoryEntries = taskMemPayload.usedMemories
                                    usedMemoryProvenance = taskMemPayload.provenanceTokens

                                    val combinedLiveRecheck: () -> String? = {
                                        val routingDenial = if (bgTaskAuth != null && modelRoutingPolicy != null) {
                                            bgTaskAuth.evaluateAgainst(
                                                liveSnapshot = modelRoutingPolicy.currentSnapshot(),
                                                requestOrigin = ModelRequestOrigin.BACKGROUND_PROACTIVE_AI
                                            ).takeIf { !it.allowed }?.reasonCode
                                        } else {
                                            modelRoutingPolicy?.evaluateCloudRequest(
                                                origin = ModelRequestOrigin.BACKGROUND_PROACTIVE_AI,
                                                expectedProviderFingerprint = provider.providerFingerprint,
                                                expectedRevision = capturedPolicyRev
                                            )?.takeIf { !it.allowed }?.reasonCode
                                        }
                                        routingDenial ?: liveRecheck() ?: if (usedMemoryEntries.isEmpty()) {
                                            null
                                        } else {
                                            checkLiveBackgroundMemoryValiditySync(
                                                task = task,
                                                usedMemories = usedMemoryEntries,
                                                providerFingerprint = provider.providerFingerprint
                                            )
                                        }
                                    }

                                    val aiPolicy = AgentRunExecutionPolicy(
                                        readOnlyOnly = true,
                                        allowRemoteDevices = false,
                                        allowInteractivePrompts = false,
                                        allowedToolBindings = allowed.allowedBindingKeys,
                                        maxModelTurnsOverride = task.authConfig.maxModelTurns.coerceIn(1, 4),
                                        maxToolCallsOverride = task.authConfig.maxToolCalls.coerceIn(1, 10),
                                        maxRunActiveDurationMsOverride = maxDurationMs,
                                        livePolicyRecheck = combinedLiveRecheck,
                                        taskCloudEgressEvaluator = { tool, classification, scope ->
                                            policy.isTaskCloudEgressAllowed(task, tool, classification, scope)
                                        },
                                        memoryContextBlock = taskMemPayload.contextBlock.ifBlank { null },
                                        memoryProvenanceTokens = taskMemPayload.provenanceTokens,
                                        usedOneTimeMemoryGrant = false
                                    )
                                    activeBgTaskAuthRef.set(bgTaskAuth)
                                    activeCloudProviderRef.set(provider)
                                    val agentRes = try {
                                        agentRuntime.executeRun(
                                            userMessage = task.instruction,
                                            priorMessages = emptyList(),
                                            modelProvider = provider,
                                            executionPolicy = aiPolicy
                                        )
                                    } finally {
                                        activeCloudProviderRef.compareAndSet(provider, null)
                                        activeBgTaskAuthRef.compareAndSet(bgTaskAuth, null)
                                        modelRoutingPolicy?.cancelPermitsForTask(runId, "BG_RUN_FINISHED")
                                    }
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
                                            val postPolicyRevoked = if (bgTaskAuth != null && modelRoutingPolicy != null) {
                                                bgTaskAuth.evaluateAgainst(
                                                    liveSnapshot = modelRoutingPolicy.currentSnapshot(),
                                                    requestOrigin = ModelRequestOrigin.BACKGROUND_PROACTIVE_AI
                                                ).takeIf { !it.allowed }?.reasonCode
                                            } else {
                                                modelRoutingPolicy?.evaluateCloudRequest(
                                                    origin = ModelRequestOrigin.BACKGROUND_PROACTIVE_AI,
                                                    expectedProviderFingerprint = provider.providerFingerprint,
                                                    expectedRevision = capturedPolicyRev
                                                )?.takeIf { !it.allowed }?.reasonCode
                                            }
                                            if (postPolicyRevoked != null) {
                                                finalStatus = TaskRunStatus.CANCELLED
                                                finalError = "CLOUD_AUTH_REVOKED:$postPolicyRevoked"
                                            } else {
                                                finalStatus = TaskRunStatus.CANCELLED
                                                finalError = "CANCELLED"
                                            }
                                            finalSummary = ""
                                        }
                                        else -> {
                                            val errText = agentRes.errorMessage.orEmpty()
                                            finalStatus = when {
                                                errText.contains("AUTHORIZATION_REVOKED") || errText.contains("POLICY_BLOCKED") ->
                                                    TaskRunStatus.CANCELLED
                                                errText.startsWith("POLICY_REVOKED") ->
                                                    TaskRunStatus.NEEDS_AUTHORIZATION
                                                else -> TaskRunStatus.FAILED
                                            }
                                            finalError = errText.take(120).ifBlank { "AI_RUN_FAILED" }
                                            finalSummary = ""
                                        }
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
        } catch (_: CancellationException) {
            finalStatus = TaskRunStatus.CANCELLED
            finalError = "WORKER_CANCELLED"
            finalSummary = ""
        } catch (t: Throwable) {
            finalStatus = TaskRunStatus.FAILED
            finalError = "UNEXPECTED_ERROR:${t.javaClass.simpleName}"
            finalSummary = ""
        } finally {
            // Phase 3.6 Section 2.3, 2.4 & 2.5:
            // Guarantee NonCancellable finalization, summary redaction on revocation,
            // result persistence BEFORE notification delivery, conditional schedule advance, and lease release!
            withContext(NonCancellable) {
                try {
                    val postRevocation = liveRecheck()
                    if (postRevocation != null) {
                        finalSummary = ""
                        if (finalStatus == TaskRunStatus.COMPLETED || finalStatus == TaskRunStatus.PARTIAL || finalStatus == TaskRunStatus.CANCELLED) {
                            finalStatus = TaskRunStatus.NEEDS_AUTHORIZATION
                            finalError = "POST_RUN_REVOKED:$postRevocation"
                        }
                    } else if (finalStatus == TaskRunStatus.NEEDS_AUTHORIZATION) {
                        finalSummary = ""
                    }

                    val doneAt = calc.nowEpochMs()
                    val initialNotifStatus = if (postRevocation != null) {
                        NotificationDeliveryStatus.SUPPRESSED_BY_POLICY
                    } else {
                        NotificationDeliveryStatus.NOT_NEEDED
                    }
                    repository.completeRun(
                        occurrenceId = occurrenceId,
                        status = finalStatus,
                        runId = actualRunId,
                        resultSummary = finalSummary,
                        errorCode = finalError,
                        toolRecords = finalTools,
                        notificationStatus = initialNotifStatus,
                        completedAtEpochMs = doneAt,
                        memoryProvenanceTokens = if (postRevocation == null) usedMemoryProvenance else emptySet()
                    )
                    if (postRevocation == null && usedMemoryEntries.isNotEmpty() &&
                        (finalStatus == TaskRunStatus.COMPLETED || finalStatus == TaskRunStatus.PARTIAL)
                    ) {
                        runCatching {
                            memoryManager?.repository?.touchLastUsed(usedMemoryEntries.map { it.memoryId }, doneAt)
                        }
                    }
                    persistedTerminal = true

                    // Send system notification STRICTLY AFTER result persistence!
                    if (postRevocation == null) {
                        val deliveredNotifStatus = notificationManager.notifyRunOutcome(task, occurrenceId, finalStatus)
                        repository.updateNotificationStatus(occurrenceId, deliveredNotifStatus)
                    }

                    // Conditional schedule update: NEVER overwrite concurrent user edits or re-enable paused tasks!
                    val latestTask = repository.getTask(task.taskId)
                    if (latestTask != null && latestTask.revision == task.revision) {
                        if (!isManualRun && latestTask.enabled) {
                            advanceAndScheduleNext(latestTask, afterEpochMs = doneAt, lastRunAt = doneAt, lastRunStatus = finalStatus)
                        } else if (isManualRun) {
                            repository.updateTaskLastRunConditional(
                                taskId = latestTask.taskId,
                                expectedRevision = latestTask.revision,
                                lastRunAtEpochMs = doneAt,
                                lastRunStatus = finalStatus,
                                nowEpochMs = doneAt
                            )
                        }
                    }
                } finally {
                    lease.release()
                }
            }
        }
        return if (persistedTerminal) repository.getRun(occurrenceId) else null
    }

    private suspend fun advanceAndScheduleNext(
        task: ScheduledTask,
        afterEpochMs: Long,
        lastRunAt: Long?,
        lastRunStatus: TaskRunStatus?
    ) {
        val calc = calculatorRef.get()
        if (task.scheduleType == ScheduleType.ONCE) {
            val updated = repository.updateTaskScheduleStateConditional(
                taskId = task.taskId,
                expectedRevision = task.revision,
                expectedEnabled = task.enabled,
                enabled = false,
                nextRunAtEpochMs = null,
                lastRunAtEpochMs = lastRunAt,
                lastRunStatus = lastRunStatus,
                nowEpochMs = afterEpochMs
            )
            if (updated) {
                scheduler.cancelTask(task.taskId)
            }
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
        val updated = repository.updateTaskScheduleStateConditional(
            taskId = task.taskId,
            expectedRevision = task.revision,
            expectedEnabled = task.enabled,
            enabled = task.enabled && nextRes.nextTriggerAtEpochMs != null,
            nextRunAtEpochMs = nextRes.nextTriggerAtEpochMs,
            lastRunAtEpochMs = lastRunAt,
            lastRunStatus = lastRunStatus,
            nowEpochMs = afterEpochMs
        )
        if (!updated) {
            // Task was concurrently modified, paused, or deleted -> do NOT touch WorkManager!
            return
        }
        val refreshed = repository.getTask(task.taskId) ?: return
        if (refreshed.revision != task.revision || !refreshed.enabled) return
        recordSkippedDstOccurrences(refreshed, nextRes.skippedDstOccurrences)
        if (!settingsStore.globalPaused.value && refreshed.nextRunAtEpochMs != null) {
            scheduler.scheduleNextOccurrence(refreshed, afterEpochMs, forceReplace = false)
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

    private suspend fun onMemoryRevokedOrMutated(event: MemoryMutationEvent) {
        policyRevocationEpoch.incrementAndGet()
        val active = runCoordinator.activeRun.value
        if (active != null && active.kind == CoordinatedRunKind.PROACTIVE_AI) {
            val taskId = active.taskId
            val task = taskId?.let { repository.getTask(it) }
            if (task == null || event.memoryId in task.authConfig.authorizedMemoryIds) {
                if (taskId != null) {
                    runCoordinator.cancelActiveBackgroundTaskIfMatches(taskId)
                }
            }
        }
        runCatching {
            repository.redactRunsForRevokedMemory(
                memoryId = event.memoryId,
                revokedRevision = if (event.kind == MemoryMutationKind.UPDATED) event.previousRevision else null
            )
        }
    }

    private suspend fun resolveTaskAuthorizedMemoryContext(
        task: ScheduledTask,
        providerFingerprint: String,
        nowEpochMs: Long
    ): MemoryContextPayload {
        val mgr = memoryManager ?: return MemoryContextPayload.EMPTY
        if (memorySettingsStore?.memoryEnabled?.value == false) return MemoryContextPayload.EMPTY
        if (task.authConfig.authorizedMemoryIds.isEmpty()) return MemoryContextPayload.EMPTY
        val allActive = runCatching { mgr.repository.listActive(nowEpochMs) }.getOrDefault(emptyList())
        val taskGrants = runCatching {
            mgr.repository.listGrantsForTask(task.taskId, task.revision)
        }.getOrDefault(emptyList())
        val (allowedEntries, grantIds) = mgr.policy.filterAuthorizedForBackgroundTask(
            allMemories = allActive,
            taskId = task.taskId,
            taskRevision = task.revision,
            providerFingerprint = providerFingerprint,
            grants = taskGrants,
            nowEpochMs = nowEpochMs
        )
        if (allowedEntries.isEmpty()) return MemoryContextPayload.EMPTY
        return mgr.contextBuilder.build(
            authorizedMemories = allowedEntries,
            usedGrantIds = grantIds,
            usedOneTimeGrant = false
        )
    }

    private fun checkLiveBackgroundMemoryValiditySync(
        task: ScheduledTask,
        usedMemories: List<MemoryEntry>,
        providerFingerprint: String
    ): String? {
        if (memorySettingsStore?.memoryEnabled?.value == false) return "MEMORY_GLOBALLY_DISABLED"
        val mgr = memoryManager ?: return "MEMORY_MANAGER_UNAVAILABLE"
        return runBlocking {
            val allActive = mgr.repository.listActive()
            val taskGrants = mgr.repository.listGrantsForTask(task.taskId, task.revision)
            val (allowedNow, _) = mgr.policy.filterAuthorizedForBackgroundTask(
                allMemories = allActive,
                taskId = task.taskId,
                taskRevision = task.revision,
                providerFingerprint = providerFingerprint,
                grants = taskGrants
            )
            val allowedByKey = allowedNow.associateBy { "${it.memoryId}:r${it.revision}" }
            for (mem in usedMemories) {
                if ("${mem.memoryId}:r${mem.revision}" !in allowedByKey) {
                    return@runBlocking "TASK_MEMORY_REVOKED:${mem.memoryId}"
                }
            }
            null
        }
    }
}
