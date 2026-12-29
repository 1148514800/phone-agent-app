package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.ConditionEvidence
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A closed list of explicitly named goals can be matched across plans. Unparsed text, an
 * ambiguous title, a condition or a model-generated step cannot open a committed app.
 * Slot order always comes from the original request, never a tool call or a plan.
 */
internal object OperationGoals {
    private val create = Regex("""(?:创建|新建|添加|建|create\b|add\b)\s*""", RegexOption.IGNORE_CASE)
    private val target = Regex(
        """(?:一[条个份]\s*|a\s+)?(笔记|待办|note|todo|to-do)(?:\s+(?:titled|named))?\s*[《“「"]([^》”」"《“「\n]{1,120})[》”」"]""",
        RegexOption.IGNORE_CASE
    )
    private val next = Regex(
        """\s*(?:[;；]\s*|(?:[,，]\s*)?(?:然后\s*再?|并且|再|和|并|、|and(?:\s+then)?\b|then\b)\s*)""",
        RegexOption.IGNORE_CASE
    )
    private val complete = Regex("""(?:将其|把它)?标记为?已?完成|mark it (?:as )?complete(?:d)?""", RegexOption.IGNORE_CASE)

    fun parse(goal: String): List<GoalRequirement> {
        if (goal.length !in 5..400 || ConditionEvidence.applies(goal)) return emptyList()
        val text = goal.trim().removePrefix("请").trimStart().removePrefix("帮我").trimStart()
            .removePrefix("先").removeSuffix("。").removeSuffix(".").trim()
        val goals = mutableListOf<GoalRequirement>()
        var pos = 0
        while (goals.size < 12) {
            val verb = create.matchAt(text, pos)
            if (goals.isEmpty() && verb == null) return emptyList()
            val finish = verb == null && goals.singleOrNull()?.expectedToolHint == "todo.create" &&
                complete.matchAt(text, pos)?.range?.last == text.lastIndex
            val match = if (finish) null else target.matchAt(text, pos + (verb?.value?.length ?: 0)) ?: return emptyList()
            val title = match?.groupValues?.get(2)?.trim()
            val app = if (match?.groupValues?.get(1)?.lowercase() in listOf("笔记", "note")) "notes" else "todo"
            val tool = if (finish) "todo.complete" else "$app.create"
            if (title == "" || goals.any { it.expectedToolHint == tool && it.expectedTitle == title }) return emptyList()
            goals += GoalRequirement(
                requirementId = "named-" + goals.size, description = tool, expectedToolHint = tool,
                expectedSideEffect = SideEffect.WRITE, expectedAppIdHint = "paos.$app", expectedTitle = title,
                expectedStatus = if (finish) "completed" else null,
                expectedActionKind = if (finish) BusinessActionKind.UPDATE else BusinessActionKind.CREATE
            )
            if (match == null || match.range.last == text.lastIndex) return goals.takeIf { it.size > 1 }.orEmpty()
            pos = next.matchAt(text, match.range.last + 1)?.range?.last?.plus(1) ?: return emptyList()
        }
        return emptyList()
    }

    fun slot(goals: List<GoalRequirement>, tool: AgentCallableTool, args: JsonObject): Int? {
        if (goals.isEmpty()) return null
        val title = (args["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        return goals.indexOfFirst {
            it.expectedToolHint == tool.aapToolName && it.expectedAppIdHint == tool.trustRef.appId &&
                it.expectedSideEffect == tool.sideEffect && it.expectedTitle == title
        }
    }
}
