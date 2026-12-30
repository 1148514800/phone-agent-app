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
    private val prefix = Regex("""^(?:(?:请|帮我|please\b)\s*)*(先|first\b[,，]?)?\s*""", RegexOption.IGNORE_CASE)
    private val noExtras = Regex(
        """[,，;；]\s*(?:请?(?:不要|别|禁止)(?:再)?(?:多|重复)(?:创建|添加|新建|建)|no (?:extras|duplicates))$""",
        RegexOption.IGNORE_CASE
    )
    private val target = Regex(
        """(?:一[条个份]\s*|a\s+)?(笔记|待办|note|todo|to-do|task)(?:\s+(?:titled|named|called))?\s*[《“「"]([^》”」"《“「\n]{1,120})[》”」"]""",
        RegexOption.IGNORE_CASE
    )
    private val next = Regex(
        """\s*(?:[;；]\s*|(?:[,，]\s*)?(?:(然后\s*再?|(?:之)?后\s*再?|接着|再|(?:and\s+)?then\b|followed\s+by\b)|并且|和|并|、|and\b)\s*)""",
        RegexOption.IGNORE_CASE
    )
    private val complete = Regex("""(?:将其|把它)?标记为?已?完成|mark it (?:as )?complete(?:d)?""", RegexOption.IGNORE_CASE)

    private val body = Regex("""\s*[,，]?\s*(?:正文|内容|with (?:body|content))\s*(?:是|为|[:：])?\s*[“「"]([^”」"\n]{1,400})[”」"]""", RegexOption.IGNORE_CASE)
    private val sequence = Regex("""先|然后|再|接着|之后|完成后|成功后|^first\b|\b(?:then|after|before|followed by)\b""", RegexOption.IGNORE_CASE)
    private val mutation = Regex("""创建|新建|添加|建|写入|写笔记|保存|生成|修改|更新|删除|标记|\b(?:create|add|save|write|update|delete|mark)\b""", RegexOption.IGNORE_CASE)

    // A plan cannot supply missing dependencies. In particular, resuming from
    // a truncated goal must not turn an unsupported sequence into free writes.
    private val simplePair = Regex("""(?:first\s+)?(?:create|add) (?:a )?(note|todo) then (?:create|add) (?:a )?(note|todo)[.]?""", RegexOption.IGNORE_CASE)

    fun unresolved(goal: String, slots: List<GoalRequirement>, tool: AgentCallableTool, prior: Set<String>): Boolean {
        if (!sequence.containsMatchIn(goal)) return false
        if (slots.isNotEmpty()) return false
        // A read followed by one creation is a different case from two mutations.
        if ("笔记" in goal && "待办" in goal && ("再" in goal || "然后" in goal || "接着" in goal)) {
            val first = goal.substringBefore("再").substringBefore("然后").substringBefore("接着")
            if (mutation.containsMatchIn(first) || Regex("""先\s*(?:写|做|记|笔记|待办)""").containsMatchIn(first)) return true
        }
        simplePair.matchEntire(goal.trim())?.let { pair ->
            fun app(i: Int) = if (pair.groupValues[i].equals("note", true)) "notes" else "todo"
            if (app(1) != app(2)) {
                val expected = if ("${app(1)}.create" in prior) app(2) else app(1)
                return !tool.trustRef.isLocalBinderTransport || "${app(2)}.create" in prior || tool.trustRef.appId != "paos.$expected" || tool.aapToolName != "$expected.create"
            }
        }
        return mutation.findAll(goal).take(2).count() == 2 ||
            (mutation.containsMatchIn(goal) && target.findAll(goal).take(2).count() == 2)
    }

    fun parse(goal: String): List<GoalRequirement> {
        if (goal.length !in 5..400 || ConditionEvidence.applies(goal)) return emptyList()
        val start = prefix.find(goal.trim()) ?: return emptyList()
        val text = noExtras.replace(goal.trim().drop(start.value.length).removeSuffix("。").removeSuffix("."), "").trim()
        var priorCount = 0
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
            val content = if (app == "notes" && match != null) body.matchAt(text, match.range.last + 1) else null
            goals += GoalRequirement(
                expectedContentKeywords = listOfNotNull(content?.groupValues?.get(1)),
                requirementId = "named-" + goals.size, description = tool, expectedToolHint = tool,
                expectedSideEffect = SideEffect.WRITE, expectedAppIdHint = "paos.$app", expectedTitle = title,
                expectedStatus = if (finish) "completed" else null,
                requiredPriorCount = if (finish) 1 else priorCount,
                expectedActionKind = if (finish) BusinessActionKind.UPDATE else BusinessActionKind.CREATE
            )
            val end = content?.range?.last ?: match?.range?.last
            if (end == null || end == text.lastIndex) return goals.takeIf { it.size > 1 }.orEmpty()
            val separator = next.matchAt(text, end + 1) ?: return emptyList()
            // "A and B then C" requires both receipts for C. "A then B and C" only
            // requires A for each. A bare conjunction does not impose an order.
            if (separator.groups[1] != null || goals.size == 1 && start.groups[1] != null) priorCount = goals.size
            pos = separator.range.last + 1
        }
        return emptyList()
    }

    fun slot(goals: List<GoalRequirement>, tool: AgentCallableTool, args: JsonObject): Int? {
        if (goals.isEmpty()) return null
        val title = (args["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        return goals.indexOfFirst {
            it.expectedToolHint == tool.aapToolName && it.expectedAppIdHint == tool.trustRef.appId &&
                it.expectedSideEffect == tool.sideEffect && it.expectedTitle == title &&
                (it.expectedContentKeywords.isEmpty() || args["content"] == JsonPrimitive(it.expectedContentKeywords.single()))
        }
    }
}
