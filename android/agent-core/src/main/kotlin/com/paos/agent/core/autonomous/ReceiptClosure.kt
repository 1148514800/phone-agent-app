package com.paos.agent.core.autonomous

import com.paos.agent.core.*
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException

/** Close a proven goal or preserve progress after a lost turn. A tool failure, denial, handoff or cancellation never enters as success. */
internal suspend fun AgentRunResult.closeFromReceipts(
    goal: String, binding: AutonomousStepExecutionBinding?, factsUsed: Boolean
): AgentRunResult? {
    val evidence = toolRecords.map { TaskEvidenceRef.fromToolRecord(binding?.stepId ?: "direct", it) }
    val committed = evidence.filter { it.writeCommitted }
    if (committed.isEmpty() && !hasUncertainWrite) return null
    val ledger = if (binding == null) emptyList() else try {
        (binding.operationLedger.listForTask(binding.taskId) as? LedgerReadResult.Success)?.value
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    val writes = toolRecords.filter { it.sideEffect != SideEffect.READ_ONLY }
    val trusted = writes.all { record ->
        record.appId == "paos." + record.aapToolName.substringBefore('.') &&
            record.deviceId in setOf("local","local-android") && record.aapToolName in setOf("notes.create","todo.create","expense.create") &&
            record.status in setOf("SUCCESS","REPLAYED") && !record.businessObjectId.isNullOrBlank() &&
            !record.idempotencyKey.isNullOrBlank() && record.targetGrantScopeKey != null &&
            (binding == null && record.verifiedGeneration != null || ledger?.any {
                it.logicalOperationId == record.logicalOperationId && it.idempotencyKey == record.idempotencyKey &&
                    it.targetGrantScopeKey == record.targetGrantScopeKey && it.canonicalArgsHash == record.canonicalArgsHash &&
                    it.state == AutonomousOperationState.CONFIRMED_SUCCESS && it.businessObjectId == record.businessObjectId &&
                    it.aapToolName == record.aapToolName
            } == true)
    }
    val entry = writes.singleOrNull()?.aapToolName == "expense.create" && binding != null
    val requirements = if (entry) listOf(GoalRequirement(requirementId="approved-entry",
        description="Explicitly confirmed entry",expectedSideEffect=SideEffect.WRITE,
        expectedAppIdHint="paos.expense",expectedActionKind=BusinessActionKind.CREATE))
        else GoalRequirementExtractor.extract(goal)
    val targets = TaskRouter.namespaceHints(goal.lowercase().replace(Regex("""[《“「"][^》”」"]*[》”」"]""")," ")).filter { it in setOf("notes","todo","calendar","alarm") }
    val closed = requirements.isNotEmpty() && requirements.all {
        it.expectedActionKind == BusinessActionKind.CREATE && !it.isConditional
    } && requirements.sumOf { it.expectedMinCount } == writes.size &&
        (entry || targets.isNotEmpty() && targets.toSet() == writes.map { it.appId.substringAfter('.') }.toSet()) &&
        !ConditionEvidence.applies(goal) && !CapabilityDemand.forbidsWrites(goal) &&
        !Regex("""(?:并|还|再|然后)(?:请|帮我)?(?:告诉|回答|总结|查询|比较|分析|发送|提醒|列出)|\b(?:also|then|and) (?:tell|show|summarize|send|report)\b""",RegexOption.IGNORE_CASE).containsMatchIn(goal) &&
        (writes.size == 1 || OperationGoals.parse(goal).size == writes.size) &&
        (factsUsed || toolRecords.all { read -> read.sideEffect != SideEffect.READ_ONLY ||
            read.status == "SUCCESS" && read.businessObjectId != null && writes.any { write ->
                write.targetGrantScopeKey == read.targetGrantScopeKey && write.businessObjectId == read.businessObjectId &&
                    read.aapToolName == write.aapToolName.substringBefore('.') + ".get"
            } })
    // A matching app alone does not prove the model covered an implicit extra goal.
    val verified = GoalVerifier().verifyParsedGoal(goal,copy(finalState = RunState.COMPLETED),evidence,true,requirements)
    val report = when {
        hasUncertainWrite || evidence.any { it.outcomeUncertain } -> verified
        ledger == null -> verified.copy(status = GoalVerificationStatus.UNVERIFIED,unverifiedReasonCode = "OPERATION_LEDGER_UNAVAILABLE")
        trusted && closed && toolRecords.none { it.cloudEgressBlocked } && verified.status == GoalVerificationStatus.COMPLETED -> verified
        else -> verified.copy(status = if (committed.isNotEmpty()) GoalVerificationStatus.PARTIALLY_COMPLETED else GoalVerificationStatus.UNVERIFIED)
    }
    val complete = report.status == GoalVerificationStatus.COMPLETED
    return copy(finalState = when {
        complete -> RunState.COMPLETED
        report.status == GoalVerificationStatus.WAITING_USER -> RunState.WAITING_APPROVAL
        else -> RunState.FAILED
    }, assistantMessage = TaskFeedback.reply(goal, report, evidence, null),
        verificationStatus = report.status.name, partialAssistantText = null,
        errorMessage = if (complete) null else report.unverifiedReasonCode ?: "INCOMPLETE_GOAL")
}
