package com.paos.agent.core

import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import com.paos.agent.core.autonomous.AutonomousOperationLedger
import com.paos.agent.core.autonomous.AutonomousOperationRecord
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.BusinessOutcomes
import com.paos.agent.core.autonomous.LogicalIdempotencyKeyGenerator
import com.paos.protocol.DataClassification
import com.paos.protocol.JsonSchemaValidator
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicBoolean

/** All transports, including explicit retries, must supply a consistent receipt.
 * A failed read never creates a pending write. Only a definite refusal, not a
 * missing reply, may release the write barrier without a committed receipt. */
internal suspend fun AgentToolExecutor.invokeBound(
    tool: AgentCallableTool,
    arguments: JsonObject,
    idempotencyKey: String?,
    expectedGeneration: String?,
    timeoutMs: Long,
    definitionHash: String = tool.toolDefinitionHash(),
    verificationBudgetMs: Long = 0L,
    preDispatchAuthorize: (() -> String?)? = null,
    onConfirmedNotDispatched: (() -> Unit)? = null
): AgentToolCallResult {
    val remaining = ActiveDeadline.remaining()
    if (remaining <= 0) return AgentToolCallResult(
        status = ToolExecutionStatus.DENIED_UNAVAILABLE, errorType = "EXECUTION_TIMEOUT",
        safeErrorMessage = "Task deadline reached before dispatch."
    )
    val businessMs = minOf(timeoutMs.coerceAtLeast(1L), remaining)
    val confirmedNotDispatched = AtomicBoolean(false)
    val request = AgentToolCallRequest(
        trustRef = tool.trustRef, aapToolName = tool.aapToolName, arguments = arguments,
        idempotencyKey = idempotencyKey, timeoutMs = businessMs,
        expectedAppInstanceGeneration = expectedGeneration, expectedToolDefinitionHash = definitionHash,
        verificationBudgetMs = verificationBudgetMs.coerceIn(0L, minOf(remaining - businessMs, com.paos.protocol.AapConstants.DEFAULT_TIMEOUT_MS)),
        preDispatchAuthorize = preDispatchAuthorize,
        onConfirmedNotDispatched = {
            confirmedNotDispatched.set(true)
            onConfirmedNotDispatched?.invoke()
        }
    )
    val write = tool.sideEffect != SideEffect.READ_ONLY
    val start = System.nanoTime()
    fun missing(code: String) = AgentToolCallResult(
        status = when {
            !write -> ToolExecutionStatus.FAILED
            code == "EXECUTION_TIMEOUT" -> ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN
            else -> ToolExecutionStatus.OUTCOME_UNKNOWN
        },
        errorType = code,
        safeErrorMessage = if (write) "Cannot verify this write. Check the app or retry only the original operation."
            else "The app did not return a valid read result.",
        durationMs = (System.nanoTime() - start) / 1_000_000L
    )
    // withTimeout can win the completion race *after* the adapter returned.
    // Only a write reply delivered to this invocation can still enter receipt validation.
    var delivered: AgentToolCallResult? = null
    val result = try {
        withTimeout(request.timeoutMs + request.verificationBudgetMs) {
            executeTool(request).also { if (write && it.isSuccess) delivered = it }
        }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive() // propagate outer cancellation
        delivered ?: if (write && confirmedNotDispatched.get()) {
            return AgentToolCallResult(
                status = ToolExecutionStatus.DENIED_UNAVAILABLE,
                errorType = "EXECUTION_TIMEOUT",
                safeErrorMessage = "Binder deadline reached before dispatch.",
                durationMs = (System.nanoTime() - start) / 1_000_000L
            )
        } else {
            return missing("EXECUTION_TIMEOUT")
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        return missing("TRANSPORT_FAILED")
    }
    if (!write && result.isOutcomeUncertain)
        return missing(if (result.status == ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN) "EXECUTION_TIMEOUT" else "READ_FAILED")
    if (!result.isSuccess) return result
    if (result.errorType != null || result.errorCode != null || result.errorDetails != null)
        return missing("INCONSISTENT_RECEIPT")
    if (result.remoteEgressDenied) {
        return if (tool.trustRef.transportKind == "https-mtls" && result.output == null) result
            else missing("INCONSISTENT_RECEIPT")
    }
    val output = result.output ?: return missing("MISSING_RECEIPT")
    // Read payloads are already schema-validated in AAP. Only recheck the small
    // write receipt at this final point before making a durable commit claim.
    if (tool.aapToolName == "expense.create" && (output["approvedHash"] !=
            kotlinx.serialization.json.JsonPrimitive(com.paos.protocol.CanonicalJson.sha256Hex(arguments)) ||
            listOf("amount","currency","category","date","time","timeZone").any { output[it] != arguments[it] } ||
            output["revision"] != kotlinx.serialization.json.JsonPrimitive(1) ||
            (arguments["ledgerVersion"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()?.let {
                it in 0 until Long.MAX_VALUE && output["version"] == kotlinx.serialization.json.JsonPrimitive(it + 1)
            } != true || LogicalIdempotencyKeyGenerator.extractBusinessReceiptMetadata(output).businessObjectId.isNullOrBlank()))
        return missing("INVALID_WRITE_RECEIPT")
    if (write && traceStage(TraceStage.RECEIPT) { JsonSchemaValidator.validate(tool.outputSchema, output).isNotEmpty() ||
            !BusinessOutcomes.consistentWrite(tool.trustRef.appId, tool.aapToolName, arguments, output) })
        return missing("INVALID_WRITE_RECEIPT")
    return result
}

/** One commit path for initial delivery and explicit same-key recovery.
 * Returns the exact metadata written to the ledger, or null on persistence failure. */
internal suspend fun AutonomousOperationLedger.confirmReceipt(
    operation: AutonomousOperationRecord,
    arguments: JsonObject,
    result: AgentToolCallResult
): AutonomousOperationRecord? = traceStage(TraceStage.LEDGER) {
    val metadata = LogicalIdempotencyKeyGenerator.extractBusinessReceiptMetadata(result.output)
    val confirmation = operation.copy(
        state = AutonomousOperationState.CONFIRMED_SUCCESS,
        businessObjectId = metadata.businessObjectId,
        businessRevision = metadata.businessRevision,
        statusCode = result.status.name,
        businessOutcome = BusinessOutcomes.assess(operation.targetAppId, operation.aapToolName, arguments, result.output),
        cloudEgressBlocked = result.remoteEgressDenied,
        cloudEgressApproved = !result.remoteEgressDenied && operation.dataClassification == DataClassification.PUBLIC,
        updatedAtEpochMs = System.currentTimeMillis()
    )
    val saved = runCatching {
        markConfirmedSuccess(
            taskId = operation.taskId, logicalOperationId = operation.logicalOperationId,
            businessObjectId = metadata.businessObjectId, businessRevision = metadata.businessRevision,
            statusCode = result.status.name, businessOutcome = confirmation.businessOutcome,
            dataClassification = operation.dataClassification, cloudEgressBlocked = confirmation.cloudEgressBlocked,
            cloudEgressApproved = confirmation.cloudEgressApproved, updatedAtEpochMs = confirmation.updatedAtEpochMs
        )
    }.getOrDefault(false)
    return confirmation.takeIf { saved }
}
