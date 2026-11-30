package com.paos.phoneagent.session

import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentRunStatusSnapshot
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.PendingWriteRetry
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolExecutionRecord
import com.paos.agent.core.ToolExecutionStatus
import com.paos.phoneagent.security.ModelConfigStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID

data class ChatUiMessage(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val text: String,
    val toolRecords: List<ToolExecutionRecord> = emptyList(),
    val isError: Boolean = false,
    val hasUncertainWrite: Boolean = false,
    val timestampIso: String = Instant.now().toString()
)

data class PendingApprovalUi(
    val request: ApprovalRequest,
    val deferred: CompletableDeferred<ApprovalReceipt>
)

data class PendingEgressUi(
    val request: CloudEgressPromptRequest,
    val deferred: CompletableDeferred<CloudEgressPromptDecision>
)

/**
 * Coordinates interactive chat sessions, approval modals, one-time cloud egress prompts,
 * cancellation, and safe same-key write retries.
 *
 * Holds ONLY the restricted [AgentToolExecutor] via [AgentRuntime] — never PhoneGateway or PermissionStore.
 */
class AgentSessionController(
    toolExecutor: AgentToolExecutor,
    private val modelConfigStore: ModelConfigStore,
    cloudEgressStore: CloudEgressStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _messages = MutableStateFlow<List<ChatUiMessage>>(emptyList())
    val messages: StateFlow<List<ChatUiMessage>> = _messages.asStateFlow()

    private val _pendingApproval = MutableStateFlow<PendingApprovalUi?>(null)
    val pendingApproval: StateFlow<PendingApprovalUi?> = _pendingApproval.asStateFlow()

    private val _pendingEgress = MutableStateFlow<PendingEgressUi?>(null)
    val pendingEgress: StateFlow<PendingEgressUi?> = _pendingEgress.asStateFlow()

    private val _pendingWriteRetry = MutableStateFlow<PendingWriteRetry?>(null)
    val pendingWriteRetry: StateFlow<PendingWriteRetry?> = _pendingWriteRetry.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val sessionHistory = mutableListOf<ModelMessage>()
    @Volatile
    private var activeJob: Job? = null

    private val approvalGate = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            val deferred = CompletableDeferred<ApprovalReceipt>()
            _pendingApproval.value = PendingApprovalUi(request, deferred)
            return try {
                deferred.await()
            } finally {
                if (_pendingApproval.value?.request?.approvalId == request.approvalId) {
                    _pendingApproval.value = null
                }
            }
        }
    }

    private val egressPrompt = object : CloudEgressPrompt {
        override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
            val deferred = CompletableDeferred<CloudEgressPromptDecision>()
            _pendingEgress.value = PendingEgressUi(request, deferred)
            return try {
                deferred.await()
            } finally {
                if (_pendingEgress.value?.request?.runId == request.runId) {
                    _pendingEgress.value = null
                }
            }
        }
    }

    private val runtime = AgentRuntime(
        toolExecutor = toolExecutor,
        approvalGate = approvalGate,
        cloudEgressStore = cloudEgressStore,
        cloudEgressPrompt = egressPrompt
    )

    val runStatus: StateFlow<AgentRunStatusSnapshot> = runtime.status

    fun sendMessage(rawInput: String) {
        val text = rawInput.trim()
        if (text.isEmpty()) return
        if (activeJob?.isActive == true) {
            _lastError.value = "A task is already running. Stop it or wait for completion."
            return
        }

        val provider = modelConfigStore.buildProvider()
        if (provider == null) {
            _lastError.value = "Model API is not configured. Open Settings to configure Base URL, Model ID, and API Key."
            return
        }

        _lastError.value = null
        _pendingWriteRetry.value = null
        _messages.value = _messages.value + ChatUiMessage(isUser = true, text = text)
        val priorSnapshot = synchronized(sessionHistory) { sessionHistory.toList() }

        activeJob = scope.launch {
            val result = runtime.executeRun(
                userMessage = text,
                priorMessages = priorSnapshot,
                modelProvider = provider
            )

            _pendingWriteRetry.value = result.pendingWriteRetry

            when (result.finalState) {
                RunState.COMPLETED -> {
                    val reply = result.assistantMessage.orEmpty()
                    synchronized(sessionHistory) {
                        sessionHistory.add(ModelMessage(role = ChatRole.USER, content = text))
                        sessionHistory.add(ModelMessage(role = ChatRole.ASSISTANT, content = reply))
                    }
                    _messages.value = _messages.value + ChatUiMessage(
                        isUser = false,
                        text = reply,
                        toolRecords = result.toolRecords,
                        hasUncertainWrite = result.hasUncertainWrite
                    )
                }
                RunState.CANCELLED -> {
                    val msg = result.errorMessage ?: "Task stopped by user."
                    _messages.value = _messages.value + ChatUiMessage(
                        isUser = false,
                        text = msg,
                        toolRecords = result.toolRecords,
                        isError = true,
                        hasUncertainWrite = result.hasUncertainWrite
                    )
                }
                else -> {
                    val msg = result.errorMessage ?: "Agent run failed."
                    _lastError.value = msg
                    _messages.value = _messages.value + ChatUiMessage(
                        isUser = false,
                        text = msg,
                        toolRecords = result.toolRecords,
                        isError = true,
                        hasUncertainWrite = result.hasUncertainWrite
                    )
                }
            }
        }
    }

    fun stopActiveRun() {
        _pendingApproval.value?.let { pending ->
            pending.deferred.complete(pending.request.reject())
            _pendingApproval.value = null
        }
        _pendingEgress.value?.let { pending ->
            pending.deferred.complete(CloudEgressPromptDecision.DENY)
            _pendingEgress.value = null
        }
        activeJob?.cancel()
    }

    fun resolveApproval(approved: Boolean) {
        val pending = _pendingApproval.value ?: return
        _pendingApproval.value = null
        val receipt = if (approved) pending.request.approve() else pending.request.reject()
        pending.deferred.complete(receipt)
    }

    fun resolveCloudEgress(allowOnce: Boolean) {
        val pending = _pendingEgress.value ?: return
        _pendingEgress.value = null
        pending.deferred.complete(
            if (allowOnce) CloudEgressPromptDecision.ALLOW_ONCE else CloudEgressPromptDecision.DENY
        )
    }

    fun retryPendingWriteWithSameKey() {
        val retry = _pendingWriteRetry.value ?: return
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            val res = runtime.retryTimedOutWriteWithSameKey(retry)
            if (res.isSuccess) {
                _pendingWriteRetry.value = null
                val label = if (res.status == ToolExecutionStatus.REPLAYED) {
                    "Safe retry confirmed original write succeeded (replayed with same idempotencyKey; no duplicate created)."
                } else {
                    "Safe retry succeeded with original idempotencyKey."
                }
                _messages.value = _messages.value + ChatUiMessage(isUser = false, text = label)
            } else {
                _lastError.value = res.safeErrorMessage ?: "Retry failed (${res.status})."
            }
        }
    }

    fun startNewChat() {
        stopActiveRun()
        synchronized(sessionHistory) { sessionHistory.clear() }
        _messages.value = emptyList()
        _pendingWriteRetry.value = null
        _lastError.value = null
    }
}
