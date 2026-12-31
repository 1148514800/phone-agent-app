package com.paos.phoneagent.session

import com.paos.agent.core.AgentCallableTool
import com.paos.expense.EntryReview
import kotlinx.serialization.json.JsonObject
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.phoneagent.security.AutonomousGrantLedger
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.protocol.SideEffect
import com.paos.transport.https.CrossDeviceEgressPrompt
import com.paos.transport.https.CrossDeviceEgressPromptRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PendingApprovalUi(
    val request: ApprovalRequest,
    val deferred: CompletableDeferred<ApprovalReceipt>
)

data class PendingCrossDeviceEgressUi(
    val request: CrossDeviceEgressPromptRequest,
    val deferred: CompletableDeferred<Boolean>
)

/**
 * Shared UI interaction coordinator used by ALL execution sources on Phone:
 * - Local Phone Agent LLM ([com.paos.agent.core.AgentRuntime])
 * - Manual Debug Console ([com.paos.phoneagent.ui.AdvancedDebugConsoleScreen])
 * - Paired Mac Remote Server ([com.paos.gateway.PhoneNetworkServer])
 *
 * Serializes modal prompts cleanly and dismisses immediately on coroutine cancellation or timeout.
 */
class SharedUiInteractionCoordinator(
    entryGateway: com.paos.gateway.PhoneGateway? = null,
    private val authorityLevelProvider: () -> ExecutionAuthorityLevel = { ExecutionAuthorityLevel.STANDARD }
) : ApprovalGate, CrossDeviceEgressPrompt {
    private val approvalPromptMutex = Mutex()
    private val egressPromptMutex = Mutex()

    private val _pendingApproval = MutableStateFlow<PendingApprovalUi?>(null)
    val pendingApproval: StateFlow<PendingApprovalUi?> = _pendingApproval.asStateFlow()

    private val _pendingCrossDeviceEgress = MutableStateFlow<PendingCrossDeviceEgressUi?>(null)
    val pendingCrossDeviceEgress: StateFlow<PendingCrossDeviceEgressUi?> = _pendingCrossDeviceEgress.asStateFlow()

    val entryEditor = EntryEditor(entryGateway)
    // A valid wire marker by itself is never sufficient. Only a reviewed local form
    // may open this window for exactly one run, destination and canonical argument set.
    private class ReviewedPhoto(val run: String, val scope: String, val args: JsonObject)
    private val photo = java.util.concurrent.atomic.AtomicReference<ReviewedPhoto?>(null)

    internal suspend fun <T> withReviewedPhoto(run: String, scope: String, args: JsonObject, block: suspend () -> T): T {
        require(com.paos.expense.ImageEntry.verified(args))
        val grant = ReviewedPhoto(run,scope,args)
        check(photo.compareAndSet(null,grant))
        return try { block() } finally { photo.compareAndSet(grant,null) }
    }

    override fun acceptsEntry(arguments: JsonObject) = EntryReview.verified(arguments) ||
        (photo.get()?.args == arguments && com.paos.expense.ImageEntry.verified(arguments))
    override fun canReviewEntry(arguments: JsonObject) = entryEditor.eligible(arguments)
    override suspend fun reviewEntry(runId: String, tool: AgentCallableTool, arguments: JsonObject) =
        approvalPromptMutex.withLock { entryEditor.review(runId,tool,arguments) }

    override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
        if (request.aapToolName == "expense.create" && !EntryReview.verified(request.arguments)) {
            val grant = photo.get() ?: return request.reject()
            if (!request.requireExplicitApproval || request.runId != grant.run ||
                request.trustRef.grantScopeKey != grant.scope || request.arguments != grant.args ||
                !com.paos.expense.ImageEntry.verified(request.arguments)) return request.reject()
        }
        val isLocalAgent = request.callerNamespace == "local:agent" ||
            request.callerNamespace.startsWith("local:agent:")
        val isMandatoryExplicitAlbumMutation = request.aapToolName in setOf(
            "gallery.manage_album",
            "gallery.update_album_photos",
            "gallery.undo_album_change"
        )
        if (isLocalAgent &&
            request.trustRef.isLocalBinderTransport &&
            !request.isAdditionalDuplicateWarning &&
            !request.requireExplicitApproval && request.aapToolName != "expense.create" &&
            !isMandatoryExplicitAlbumMutation
        ) {
            when (authorityLevelProvider()) {
                ExecutionAuthorityLevel.FULL_AUTONOMOUS -> {
                    val identity = AutonomousGrantLedger.parseIdentity(request.trustRef.grantScopeKey)
                    if (identity != null && AutonomousGrantLedger.isFirstPartyIdentity(identity)) return request.approve()
                }
                ExecutionAuthorityLevel.AUTO_APPROVE_WRITES -> {
                    if (request.sideEffect == SideEffect.WRITE) return request.approve()
                }
                ExecutionAuthorityLevel.STANDARD -> Unit
            }
        }
        return approvalPromptMutex.withLock {
            val deferred = CompletableDeferred<ApprovalReceipt>()
            _pendingApproval.value = PendingApprovalUi(request, deferred)
            try {
                deferred.await()
            } finally {
                if (_pendingApproval.value?.request?.approvalId == request.approvalId) {
                    _pendingApproval.value = null
                }
            }
        }
    }

    override suspend fun requestOneTimeCrossDeviceEgress(request: CrossDeviceEgressPromptRequest): Boolean =
        egressPromptMutex.withLock {
            val deferred = CompletableDeferred<Boolean>()
            _pendingCrossDeviceEgress.value = PendingCrossDeviceEgressUi(request, deferred)
            try {
                deferred.await()
            } finally {
                if (_pendingCrossDeviceEgress.value?.request === request) {
                    _pendingCrossDeviceEgress.value = null
                }
            }
        }

    fun resolveApproval(approved: Boolean, id: String? = null) {
        val pending = _pendingApproval.value ?: return
        if (id != null && id != pending.request.approvalId || !_pendingApproval.compareAndSet(pending,null)) return
        val receipt = if (approved) pending.request.approve() else pending.request.reject()
        pending.deferred.complete(receipt)
    }

    fun resolveCrossDeviceEgress(allowOnce: Boolean) {
        val pending = _pendingCrossDeviceEgress.value ?: return
        _pendingCrossDeviceEgress.value = null
        pending.deferred.complete(allowOnce)
    }

    fun rejectActiveApprovalForRun(runId: String? = null) {
        entryEditor.cancel(runId)
        val pending = _pendingApproval.value ?: return
        if (runId == null || pending.request.runId == runId) {
            _pendingApproval.value = null
            pending.deferred.complete(pending.request.reject())
        }
    }
}
