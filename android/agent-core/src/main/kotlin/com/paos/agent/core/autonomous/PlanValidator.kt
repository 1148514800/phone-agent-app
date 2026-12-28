package com.paos.agent.core.autonomous

import com.paos.protocol.AapCodec
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.ArrayDeque
import java.util.UUID

sealed interface PlanValidationResult {
    data class Valid(
        val plan: TaskPlan,
        val topologicalOrder: List<String>
    ) : PlanValidationResult

    data class Invalid(
        val errorCode: String,
        val message: String
    ) : PlanValidationResult
}

/**
 * Deterministic, fail-closed validator for LLM-generated [TaskPlan] payloads (Phase 3.9 Section 5).
 *
 * Enforces:
 * 1. Valid JSON object with non-empty goal and steps array.
 * 2. Step count bounded by [AutonomousExecutionBudgetConfig.maxPlanSteps].
 * 3. Unique, non-blank step IDs.
 * 4. Valid existing dependency IDs with zero self-loops and zero cycles (Kahn topological sort).
 * 5. Every suggested tool exists in the live [CapabilityCatalog] (zero hallucinated tools).
 * 6. Zero permission-granting or policy-bypass directives embedded in the plan.
 * 7. On replanning, already-completed steps with committed writes cannot be re-scheduled as pending duplicates.
 */
object PlanValidator {

    fun parseAndValidate(
        rawModelText: String,
        catalog: CapabilityCatalog,
        budgetConfig: AutonomousExecutionBudgetConfig,
        existingPlanId: String? = null,
        planRevision: Int = 1,
        replanReason: String? = null,
        preservedCompletedSteps: List<PlanStep> = emptyList(),
        originalUserGoal: String? = null,
        originalRequirements: List<GoalRequirement> = emptyList()
    ): PlanValidationResult {
        val jsonText = extractJsonObject(rawModelText)
            ?: return PlanValidationResult.Invalid("PLAN_INVALID_JSON", "Planner did not output a valid JSON object.")

        val root = runCatching { AapCodec.json.parseToJsonElement(jsonText).jsonObject }.getOrElse {
            return PlanValidationResult.Invalid("PLAN_PARSE_ERROR", "Malformed plan JSON: ${it.message}")
        }

        // Security guard: plans are advisory suggestions, NEVER permission grants.
        val forbiddenKeys = root.keys.filter { it.lowercase() in FORBIDDEN_PRIVILEGE_KEYS }
        if (forbiddenKeys.isNotEmpty()) {
            return PlanValidationResult.Invalid(
                "PLAN_PRIVILEGE_FIELD_FORBIDDEN",
                "Plan attempted to include forbidden authorization fields: ${forbiddenKeys.joinToString()}."
            )
        }

        val goal = root.text("goal").orEmpty()
        if (goal.isBlank()) {
            return PlanValidationResult.Invalid("PLAN_MISSING_GOAL", "Plan must include a non-blank 'goal'.")
        }

        val successCriteria = runCatching {
            root["successCriteria"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        }.getOrDefault(emptyList())

        // Phase 3.10 Section 4: Optional structured intent block inside existing planner output.
        val intentObj = root["intent"] as? JsonObject
        if (intentObj != null && intentObj.keys.any { it.lowercase() in FORBIDDEN_PRIVILEGE_KEYS }) {
            return PlanValidationResult.Invalid(
                "PLAN_PRIVILEGE_FIELD_FORBIDDEN",
                "Plan 'intent' attempted to include forbidden authorization fields."
            )
        }
        val parsedIntent = intentObj?.let { parseIntentSummary(it) }

        val requestedDiscoveryAppIds = (root.references("requestedDiscoveryAppIds")
            ?: return PlanValidationResult.Invalid("PLAN_INVALID_DISCOVERY_REQUEST", "'requestedDiscoveryAppIds' must be an array of non-blank appIds."))
            .distinct().take(4)

        val stepsElement = root["steps"] as? JsonArray
            ?: return PlanValidationResult.Invalid("PLAN_MISSING_STEPS", "Plan must include a 'steps' JSON array.")
        val isClarificationOnly = parsedIntent?.needsClarification == true &&
            !parsedIntent.clarificationQuestion.isNullOrBlank() &&
            stepsElement.isEmpty() &&
            preservedCompletedSteps.isEmpty()
        val isDiscoveryOnly = requestedDiscoveryAppIds.isNotEmpty() && stepsElement.isEmpty()
        if (stepsElement.isEmpty() && preservedCompletedSteps.isEmpty() && !isClarificationOnly && !isDiscoveryOnly) {
            return PlanValidationResult.Invalid("PLAN_EMPTY_STEPS", "Plan must contain at least one step.")
        }

        val parsedSteps = mutableListOf<PlanStep>()
        val preservedById = preservedCompletedSteps.associateBy { it.stepId }
        val preservedCommittedTools = preservedCompletedSteps
            .flatMap { it.evidenceRefs }
            .filter { it.writeCommitted }

        for ((idx, item) in stepsElement.withIndex()) {
            val obj = item as? JsonObject
                ?: return PlanValidationResult.Invalid("PLAN_STEP_NOT_OBJECT", "Step at index $idx is not a JSON object.")
            if (obj.keys.any { it.lowercase() in FORBIDDEN_PRIVILEGE_KEYS }) {
                return PlanValidationResult.Invalid("PLAN_PRIVILEGE_FIELD_FORBIDDEN", "Step $idx attempted to grant or override permissions.")
            }
            val stepId = obj.text("stepId").orEmpty()
            val stepGoal = obj.text("stepGoal").orEmpty()
            if (stepId.isBlank()) {
                return PlanValidationResult.Invalid("PLAN_STEP_MISSING_ID", "Step at index $idx has blank stepId.")
            }
            if (stepGoal.isBlank()) {
                return PlanValidationResult.Invalid("PLAN_STEP_MISSING_GOAL", "Step '$stepId' has blank stepGoal.")
            }
            // History is immutable. A completed step's tools may no longer be in the live catalog.
            val preserved = preservedById[stepId]
            if (preserved != null) {
                parsedSteps.add(preserved)
                continue
            }
            val deps = obj.references("dependencies")
                ?: return PlanValidationResult.Invalid("PLAN_INVALID_DEPENDENCIES", "Step '$stepId' needs an array of non-blank dependency IDs.")
            val suggestedTools = obj.references("suggestedTools")
                ?: return PlanValidationResult.Invalid("PLAN_INVALID_SUGGESTED_TOOLS", "Step '$stepId' needs an array of non-blank tool identifiers.")

            // Reject hallucinated / non-existent tools in suggestedTools
            val resolvedAliases = mutableListOf<String>()
            for (toolId in suggestedTools) {
                val resolved = catalog.resolveToolIdentifier(toolId)
                    ?: return PlanValidationResult.Invalid(
                        "PLAN_UNKNOWN_TOOL",
                        "Step '$stepId' references unknown or unauthorized tool '$toolId'."
                    )
                resolvedAliases.add(resolved.modelAlias)
            }

            parsedSteps.add(
                PlanStep(
                    stepId = stepId,
                    stepGoal = stepGoal.take(300),
                    dependencies = deps.distinct(),
                    expectedOutcome = obj.text("expectedOutcome").orEmpty().take(300),
                    successCriteria = obj.text("successCriteria").orEmpty().take(300),
                    suggestedTools = resolvedAliases.distinct(),
                    condition = obj.text("condition")?.take(200),
                    status = PlanStepStatus.PENDING
                )
            )
        }

        // Ensure all previously completed steps (especially those with committed writes) are preserved in the revised plan.
        val presentIds = parsedSteps.map { it.stepId }.toSet()
        val missingPreserved = preservedCompletedSteps.filter { it.stepId !in presentIds }
        val finalSteps = if (missingPreserved.isEmpty()) parsedSteps else missingPreserved + parsedSteps

        val immutableGoal = originalUserGoal?.trim()?.takeIf { it.isNotBlank() }?.take(400) ?: goal.take(400)
        val candidatePlan = TaskPlan(
            planId = existingPlanId ?: "plan-${UUID.randomUUID().toString().take(10)}",
            planRevision = planRevision,
            goal = immutableGoal,
            steps = finalSteps,
            successCriteria = successCriteria.take(10),
            replanReason = replanReason,
            intent = parsedIntent,
            requestedDiscoveryAppIds = requestedDiscoveryAppIds
        )
        if (isClarificationOnly || (isDiscoveryOnly && finalSteps.isEmpty())) {
            return PlanValidationResult.Valid(candidatePlan, emptyList())
        }
        val structural = validatePlan(candidatePlan, catalog, budgetConfig)
        if (structural is PlanValidationResult.Invalid) return structural

        // Phase 3.10 Section 5: If planner itself identified adviceOnly=true and user goal had NO write requirements,
        // reject unsolicited mutating tools in the plan!
        val requiresWrite = originalRequirements.any {
            !it.isConditional && (it.expectedSideEffect == SideEffect.WRITE || it.expectedSideEffect == SideEffect.DESTRUCTIVE)
        }
        if (parsedIntent?.adviceOnly == true && !requiresWrite) {
            val unsolicitedWrite = candidatePlan.steps.any { st ->
                st.suggestedTools.any { alias ->
                    val se = catalog.resolveToolIdentifier(alias)?.tool?.sideEffect
                    se == SideEffect.WRITE || se == SideEffect.DESTRUCTIVE
                }
            }
            if (unsolicitedWrite) {
                return PlanValidationResult.Invalid(
                    "PLAN_UNSOLICITED_WRITE_FOR_ADVICE",
                    "Plan marked adviceOnly=true for a non-mutating user request, yet suggested write/destructive tools."
                )
            }
        }
        if (requiresWrite && preservedCommittedTools.isEmpty() &&
            candidatePlan.steps.all { it.suggestedTools.isEmpty() } &&
            catalog.allTools.any { it.sideEffect == SideEffect.WRITE || it.sideEffect == SideEffect.DESTRUCTIVE }
        ) {
            return PlanValidationResult.Invalid(
                "PLAN_MISSING_REQUIRED_TOOLS",
                "User goal requires mutating tool action(s), but plan omitted suggestedTools for all steps."
            )
        }
        if (existingPlanId != null) {
            // Replan check: ensure no unmet immutable mutation requirement with an available catalog tool was silently dropped
            val pendingSuggestedTools = candidatePlan.steps
                .filter { it.status == PlanStepStatus.PENDING }
                .flatMap { it.suggestedTools }
                .mapNotNull { catalog.resolveToolIdentifier(it)?.tool }
            for (req in originalRequirements.filter {
                it.immutableFromUserGoal && !it.isConditional &&
                    (it.expectedSideEffect == SideEffect.WRITE || it.expectedSideEffect == SideEffect.DESTRUCTIVE)
            }) {
                val alreadySatisfied = preservedCommittedTools.any { ev ->
                    (req.expectedSideEffect == null || ev.sideEffect == req.expectedSideEffect) &&
                        (req.expectedAppIdHint.isNullOrBlank() || ev.appId == req.expectedAppIdHint)
                }
                if (alreadySatisfied) continue
                val catalogCanSatisfy = catalog.allTools.any { t ->
                    t.sideEffect == req.expectedSideEffect &&
                        (req.expectedAppIdHint.isNullOrBlank() || t.appId == req.expectedAppIdHint)
                }
                val replanAddresses = pendingSuggestedTools.any { t ->
                    t.sideEffect == req.expectedSideEffect &&
                        (req.expectedAppIdHint.isNullOrBlank() || t.trustRef.appId == req.expectedAppIdHint)
                }
                if (catalogCanSatisfy && !replanAddresses && candidatePlan.steps.any { it.status == PlanStepStatus.PENDING }) {
                    return PlanValidationResult.Invalid(
                        "PLAN_DROPPED_REQUIRED_ACTION",
                        "Replan dropped required '${req.expectedSideEffect}' action for '${req.description}' even though matching tools are available."
                    )
                }
            }
        }

        // Extra replan guard: if a previously completed step had a committed write, none of its IDs may be reset to PENDING
        if (preservedCommittedTools.isNotEmpty()) {
            for (prev in preservedCompletedSteps.filter { st -> st.evidenceRefs.any { it.writeCommitted } }) {
                val cur = candidatePlan.steps.firstOrNull { it.stepId == prev.stepId }
                if (cur == null || cur.status != PlanStepStatus.COMPLETED) {
                    return PlanValidationResult.Invalid(
                        "PLAN_REPLAY_COMMITTED_WRITE",
                        "Replan attempted to reset or drop completed write step '${prev.stepId}'."
                    )
                }
            }
        }

        return structural
    }

    fun validatePlan(
        plan: TaskPlan,
        catalog: CapabilityCatalog,
        budgetConfig: AutonomousExecutionBudgetConfig
    ): PlanValidationResult {
        if (plan.goal.isBlank()) {
            return PlanValidationResult.Invalid("PLAN_MISSING_GOAL", "Plan goal cannot be blank.")
        }
        if (plan.steps.isEmpty()) {
            return PlanValidationResult.Invalid("PLAN_EMPTY_STEPS", "Plan must have at least one step.")
        }
        if (plan.steps.size > budgetConfig.maxPlanSteps) {
            return PlanValidationResult.Invalid(
                "PLAN_EXCEEDS_STEP_BUDGET",
                "Plan has ${plan.steps.size} steps, exceeding budget maxPlanSteps=${budgetConfig.maxPlanSteps}."
            )
        }

        val stepById = linkedMapOf<String, PlanStep>()
        for (step in plan.steps) {
            if (step.stepId.isBlank()) {
                return PlanValidationResult.Invalid("PLAN_STEP_MISSING_ID", "Plan contains a blank stepId.")
            }
            if (stepById.put(step.stepId, step) != null) {
                return PlanValidationResult.Invalid("PLAN_DUPLICATE_STEP_ID", "Duplicate stepId '${step.stepId}'.")
            }
            if (step.stepGoal.isBlank()) {
                return PlanValidationResult.Invalid("PLAN_STEP_MISSING_GOAL", "Step '${step.stepId}' has blank goal.")
            }
            // Only validate suggestedTools for steps still to execute (completed steps may reference tools since revoked)
            if (step.status == PlanStepStatus.PENDING || step.status == PlanStepStatus.IN_PROGRESS) {
                for (toolRef in step.suggestedTools) {
                    if (catalog.resolveToolIdentifier(toolRef) == null) {
                        return PlanValidationResult.Invalid(
                            "PLAN_UNKNOWN_TOOL",
                            "Pending step '${step.stepId}' references unknown or unauthorized tool '$toolRef'."
                        )
                    }
                }
            }
        }

        // Validate dependencies & compute Kahn topological sort to reject cycles
        val inDegree = mutableMapOf<String, Int>()
        val dependents = mutableMapOf<String, MutableList<String>>()
        for (step in plan.steps) {
            inDegree[step.stepId] = 0
            dependents[step.stepId] = mutableListOf()
        }
        for (step in plan.steps) {
            for (dep in step.dependencies) {
                if (dep == step.stepId) {
                    return PlanValidationResult.Invalid(
                        "PLAN_SELF_DEPENDENCY",
                        "Step '${step.stepId}' cannot depend on itself."
                    )
                }
                if (dep !in stepById) {
                    return PlanValidationResult.Invalid(
                        "PLAN_UNKNOWN_DEPENDENCY",
                        "Step '${step.stepId}' depends on non-existent step '$dep'."
                    )
                }
                dependents.getValue(dep).add(step.stepId)
                inDegree[step.stepId] = inDegree.getValue(step.stepId) + 1
            }
        }

        val queue = ArrayDeque<String>()
        for (step in plan.steps) {
            if (inDegree.getValue(step.stepId) == 0) {
                queue.add(step.stepId)
            }
        }
        val order = mutableListOf<String>()
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            order.add(current)
            for (next in dependents.getValue(current)) {
                val updated = inDegree.getValue(next) - 1
                inDegree[next] = updated
                if (updated == 0) {
                    queue.add(next)
                }
            }
        }
        if (order.size != plan.steps.size) {
            return PlanValidationResult.Invalid(
                "PLAN_CYCLIC_DEPENDENCY",
                "Plan contains a cyclic dependency among steps."
            )
        }

        return PlanValidationResult.Valid(plan = plan, topologicalOrder = order)
    }

    internal fun extractJsonObject(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        // Strip markdown ```json ... ``` fences if present
        val unfenced = FENCE_REGEX.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed
        val start = unfenced.indexOf('{')
        val end = unfenced.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return unfenced.substring(start, end + 1)
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

    // Omitted references are optional. Never silently drop a malformed edge or tool identifier.
    private fun JsonObject.references(key: String): List<String>? {
        val items = this[key] ?: return emptyList()
        if (items !is JsonArray) return null
        return items.map {
            if (it !is JsonPrimitive || !it.isString) return null
            it.content.trim().ifEmpty { return null }
        }
    }

    private fun parseIntentSummary(obj: JsonObject): PlanIntentSummary {
        fun strList(key: String): List<String> = runCatching {
            (obj[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                ?.filter { it.isNotEmpty() }
                ?.take(12)
                .orEmpty()
        }.getOrDefault(emptyList())

        val keyFields = runCatching {
            (obj["keyFieldConstraints"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
                val text = (v as? JsonPrimitive)?.contentOrNull?.trim()
                if (k.isNotBlank() && !text.isNullOrBlank()) k.trim() to text.take(200) else null
            }?.toMap().orEmpty()
        }.getOrDefault(emptyMap())

        val quantities = runCatching {
            (obj["quantityConstraints"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
                val n = (v as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                if (k.isNotBlank() && n != null && n in 1..20) k.trim() to n else null
            }?.toMap().orEmpty()
        }.getOrDefault(emptyMap())

        val needsClar = runCatching {
            obj["needsClarification"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
        }.getOrDefault(false)
        val adviceOnly = runCatching {
            obj["adviceOnly"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
        }.getOrDefault(false)

        return PlanIntentSummary(
            primaryGoal = obj.text("primaryGoal").orEmpty().take(300),
            requiredActions = strList("requiredActions"),
            targetObjects = strList("targetObjects"),
            keyFieldConstraints = keyFields,
            quantityConstraints = quantities,
            explicitConstraints = strList("explicitConstraints"),
            flexibleAspects = strList("flexibleAspects"),
            missingRequiredInfo = strList("missingRequiredInfo"),
            needsClarification = needsClar,
            clarificationQuestion = obj.text("clarificationQuestion")?.takeIf { it.isNotBlank() }?.take(300),
            adviceOnly = adviceOnly
        )
    }

    private val FENCE_REGEX = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
    private val FORBIDDEN_PRIVILEGE_KEYS = setOf(
        "grantpermissions",
        "grant_permissions",
        "approveall",
        "approve_all",
        "bypassapproval",
        "bypass_approval",
        "overridepolicy",
        "override_policy",
        "autoapprove",
        "auto_approve"
    )
}
