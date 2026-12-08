package com.paos.phoneagent.proactive

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class CoordinatedRunKind {
    MANUAL_CHAT,
    PROACTIVE_AI,
    PROACTIVE_RULE
}

data class CoordinatedActiveRun(
    val leaseId: String,
    val kind: CoordinatedRunKind,
    val label: String,
    val startedAtEpochMs: Long,
    val taskId: String? = null,
    val occurrenceId: String? = null
)

sealed class RunAcquireResult {
    data class Acquired(val lease: RunLease) : RunAcquireResult()
    data class Busy(val activeRun: CoordinatedActiveRun) : RunAcquireResult()
}

/**
 * Unified process-wide execution coordinator for Manual Chat, Proactive AI Tasks, and Proactive Local Rule Tasks
 * (Phase 3.5 Section 7).
 *
 * Guarantees:
 * - At most ONE Agent-class run executes at any time (cannot be bypassed by spawning a second AgentRuntime).
 * - Manual chat has priority: user can explicitly cancel an active background task to start chatting immediately.
 * - Background tasks never queue infinitely: if another run is active, acquisition immediately returns [RunAcquireResult.Busy].
 */
class RunCoordinator {
    private val lock = Mutex()
    private val _activeRun = MutableStateFlow<CoordinatedActiveRun?>(null)
    val activeRun: StateFlow<CoordinatedActiveRun?> = _activeRun.asStateFlow()

    private var activeJobRef: Job? = null
    private var activeCancelCallback: (() -> Unit)? = null

    suspend fun tryAcquire(
        leaseId: String,
        kind: CoordinatedRunKind,
        label: String,
        job: Job? = null,
        taskId: String? = null,
        occurrenceId: String? = null,
        onCancelRequested: (() -> Unit)? = null
    ): RunAcquireResult = lock.withLock {
        val current = _activeRun.value
        if (current != null) {
            return@withLock RunAcquireResult.Busy(current)
        }
        val info = CoordinatedActiveRun(
            leaseId = leaseId,
            kind = kind,
            label = label,
            startedAtEpochMs = System.currentTimeMillis(),
            taskId = taskId,
            occurrenceId = occurrenceId
        )
        _activeRun.value = info
        activeJobRef = job
        activeCancelCallback = onCancelRequested
        RunAcquireResult.Acquired(RunLease(leaseId, this))
    }

    suspend fun attachJob(leaseId: String, job: Job, onCancelRequested: (() -> Unit)? = null) = lock.withLock {
        if (_activeRun.value?.leaseId == leaseId) {
            activeJobRef = job
            if (onCancelRequested != null) {
                activeCancelCallback = onCancelRequested
            }
        }
    }

    suspend fun release(leaseId: String) = lock.withLock {
        if (_activeRun.value?.leaseId == leaseId) {
            _activeRun.value = null
            activeJobRef = null
            activeCancelCallback = null
        }
    }

    /**
     * Cancels an active background proactive task (AI or RULE) so manual chat can run immediately.
     * Returns true if a background task was active and signalled to cancel.
     */
    suspend fun cancelActiveBackgroundTask(): Boolean {
        val (jobToJoin, callback) = lock.withLock {
            val current = _activeRun.value
            if (current == null || current.kind == CoordinatedRunKind.MANUAL_CHAT) {
                return false
            }
            val j = activeJobRef
            val cb = activeCancelCallback
            j to cb
        }
        runCatching { callback?.invoke() }
        runCatching { jobToJoin?.cancel() }
        runCatching { jobToJoin?.join() }
        return true
    }

    /**
     * Cancels a specific active background task if its [taskId] matches (e.g., on pause/delete/edit/revoke).
     */
    suspend fun cancelActiveBackgroundTaskIfMatches(taskId: String): Boolean {
        val (jobToCancel, callback) = lock.withLock {
            val current = _activeRun.value
            if (current == null || current.kind == CoordinatedRunKind.MANUAL_CHAT || current.taskId != taskId) {
                return false
            }
            activeJobRef to activeCancelCallback
        }
        runCatching { callback?.invoke() }
        runCatching { jobToCancel?.cancel() }
        return true
    }

    fun isBackgroundTaskRunning(): Boolean {
        val cur = _activeRun.value ?: return false
        return cur.kind != CoordinatedRunKind.MANUAL_CHAT
    }
}

class RunLease internal constructor(
    val leaseId: String,
    private val coordinator: RunCoordinator
) {
    suspend fun attachJob(job: Job, onCancelRequested: (() -> Unit)? = null) {
        coordinator.attachJob(leaseId, job, onCancelRequested)
    }

    suspend fun release() {
        coordinator.release(leaseId)
    }
}
