package com.paos.agent.core

import com.paos.agent.core.autonomous.*
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.*

/**
 * One user predicate per run. The model may propose steps, never the predicate,
 * the truth value or an exemption. Unsupported/multiple predicates stay UNKNOWN.
 * Only the source digests in SourceReadChecks survive until the approval boundary.
 */
internal class ConditionEvidence private constructor(
    val goal: String, private val source: AlarmEvidence
) {
    enum class Truth { TRUE, FALSE, UNKNOWN }
    private data class Target(val name: String, val title: String? = null) {
        fun accepts(tool: AgentCallableTool) = tool.trustRef.isLocalBinderTransport &&
            tool.trustRef.appId == "paos." + name.substringBefore('.') &&
            tool.sideEffect == SideEffect.WRITE && tool.aapToolName == name
    }
    private val text = goal.lowercase().trim().trimEnd('.', '。')
    private val single = marker.findAll(text.replace(redundantSkip, "")).take(2).count() == 1
    private val parts: List<String> = fallback.split(text, limit = 2)
    private val instruction = parts.first().replaceFirst(sourcePrefix, "")
    private val clauses: List<String> = delimiter.split(instruction, limit = 2)
    private val subject = clauses.first().removePrefix("如果").removePrefix("若").trim()
        .replace(Regex("""(?:日历|日程)(?:中|里)(?=有)"""), "")
    private val missingTitle = absent.matchEntire(subject)?.groupValues?.get(1)
    private val literal = mentions.matchEntire(subject)?.groupValues?.get(1)
    private val threshold = noteThreshold.matchEntire(subject)?.groupValues
    private fun noteTime() = threshold?.let { source.sourceTimes.noteOccurrence(it[1], it[2]) }
    private val schedule = when {
        calendarZh.matches(subject) -> subject.replace("有没有", "有")
        calendarEn.matches(subject) -> subject.removePrefix("if ").removePrefix("there is ")
        calendarQuestion.matches(subject) -> subject.substringBefore("有没有")
        else -> null
    }
    private val yes = target(clauses.getOrNull(1).orEmpty())
    private val other = parts.getOrNull(1)?.trim(' ', '，', ',', '。', '.')?.takeUnless { noAction.matches(it) }
    private val no = other?.let(::target)
    private val understood = single && yes != null && (other == null || no != null) &&
        parts.none { additional.containsMatchIn(it) || ';' in it || '；' in it } && (schedule != null || missingTitle != null && "待办" in text ||
            literal != null && "笔记" in text || threshold != null)
    private val sourceTool = when {
        missingTitle != null -> "todo.list"
        literal != null || threshold != null -> "notes.list"
        else -> "calendar.list"
    }
    private val coverage = ReadCoverage(if (missingTitle != null) "todoId" else "noteId", 400)
    private val pages = mutableListOf<Pair<String, JsonObject>>()
    private var found = false
    private var committedStep: String? = null
    private var committedTarget: Target? = null
    private val inactive = mutableSetOf<String>()
    // A single planned step may read the predicate and propose one or both branches.
    // Only the matching, unselected write may be waived, never the read itself.
    private val mixed = mutableMapOf<String, Set<String>>()
    private var writeSteps: Set<String>? = null
    private var allowed = true

    private fun target(raw: String): Target? {
        val action = raw.trim(' ', '；', ';', '，', ',', '。', '.').removePrefix("就").trim()
        if (negative.containsMatchIn(action)) return null
        val zh = todo.matchEntire(action)
        if (zh != null) {
            val title = zh.groupValues.drop(1).joinToString("").trim(' ', '的', '《', '》', '「', '」', '“', '”', '"', '\'')
            return Target("todo.create", title.ifEmpty { null })
        }
        createEnglish.matchEntire(action)?.let { return Target("todo.create", it.groupValues[1].trim().ifEmpty { null }) }
        if (missingTitle != null && Regex("""(?:创建|添加|新建)(?:一条|一个)?""").matches(action)) return Target("todo.create", missingTitle)
        if (alarm.containsMatchIn(action)) return Target("alarm.create")
        if (note.containsMatchIn(action)) return Target("notes.create", quoted.find(action)?.groupValues?.get(1))
        return null
    }

    // No raw notes retained. Partial summaries cannot prove that a literal is absent.
    fun observe(tool: AgentCallableTool, args: JsonObject, output: JsonObject?) {
        if (sourceTool != tool.aapToolName || schedule != null || threshold != null) return
        fun clear() { pages.clear(); coverage.reset(); found = false }
        if ("offset" !in args || args["offset"] == JsonPrimitive(0)) clear()
        if (output == null || args.keys.any { it !in setOf("offset", "limit") } ||
            pages.size >= 8 || !coverage.add(args, output)) return clear()
        for (item in output.getValue("items").jsonArray) {
            val row = item.jsonObject
            if ((row["revision"] as? JsonPrimitive)?.longOrNull?.let { it > 0 } != true) return clear()
            val value = (row[if (missingTitle != null) "title" else "content"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.lowercase() ?: return clear()
            if (missingTitle != null && value == missingTitle || literal != null && literal in value) found = true
        }
        pages += sourceTool to args
    }

    val truth: Truth get() {
        if (!understood) return Truth.UNKNOWN
        val matches = if (threshold != null) {
            val time = noteTime()?.first ?: return Truth.UNKNOWN
            time.toLocalTime() < (SourceTimeParser.singleTime(threshold[3]) ?: return Truth.UNKNOWN)
        } else if (schedule != null) {
            val cue = when {
                "call" in schedule -> schedule.substringBefore(" tomorrow").substringBefore(" today")
                    .substringAfter("have ").removePrefix("a ").removePrefix("any ")
                calendarQuestion.matches(subject) -> subject.substringAfter("有没有").removeSuffix("日程")
                "面试" in subject -> "面试"
                else -> null
            }
            source.calendar.condition(schedule, cue) ?: return Truth.UNKNOWN
        } else {
            if (!coverage.complete) return Truth.UNKNOWN
            if (missingTitle != null) !found else found
        }
        return if (matches) Truth.TRUE else Truth.FALSE
    }

    private fun selected() = when (truth) {
        Truth.TRUE -> yes
        Truth.FALSE -> no
        Truth.UNKNOWN -> null
    }
    fun reads() = when {
        threshold != null -> noteTime()?.second.orEmpty()
        schedule != null -> source.calendar.conditionReads()
        else -> pages.toList()
    }

    fun prepareStep(step: PlanStep, catalog: CapabilityCatalog, alreadyCommitted: Boolean): Boolean {
        val declared = step.suggestedTools.mapNotNull { catalog.resolveToolIdentifier(it)?.tool }
        val mutations = declared.filter { it.sideEffect != SideEffect.READ_ONLY }
        writeSteps = mutations.mapTo(mutableSetOf()) { it.aapToolName }
        allowed = !alreadyCommitted && committedStep == null
        if (declared.size == step.suggestedTools.size && mutations.isNotEmpty() &&
            declared.any { it.sideEffect == SideEffect.READ_ONLY && it.aapToolName == sourceTool &&
                it.trustRef.appId == "paos." + sourceTool.substringBefore('.') } &&
            declared.filter { it.sideEffect == SideEffect.READ_ONLY }.all {
                it.trustRef.appId == "paos." + sourceTool.substringBefore('.') && it.aapToolName == sourceTool
            } && mutations.all { yes?.accepts(it) == true || no?.accepts(it) == true } &&
            writeSteps?.size == mutations.size) mixed[step.stepId] = writeSteps.orEmpty()
        if (truth == Truth.UNKNOWN || mutations.isEmpty() || declared.size != step.suggestedTools.size) return false
        val unused = if (truth == Truth.FALSE) yes else no
        if (unused == null || mutations.any { !unused.accepts(it) || selected()?.accepts(it) == true } ||
            declared.any { it.trustRef.appId != mutations.first().trustRef.appId }) return false
        inactive += step.stepId
        return true
    }

    fun denies(tool: AgentCallableTool, args: JsonObject): Boolean {
        val target = selected() ?: return true
        if (!allowed || committedStep != null || !target.accepts(tool) ||
            writeSteps?.contains(target.name) == false || reads().isEmpty()) return true
        if (threshold != null) {
            val occurrence = noteTime()?.first ?: return true
            val expected = if (truth == Truth.TRUE) {
                val lead = AlarmEvidence.leadMinutes(clauses.last()) ?: return true
                occurrence.minusMinutes(lead)
            } else occurrence.toLocalDate().atTime(SourceTimeParser.singleTime(other.orEmpty()) ?: return true)
            if (args["date"] != JsonPrimitive(expected.toLocalDate().toString()) ||
                args["hour"] != JsonPrimitive(expected.hour) || args["minute"] != JsonPrimitive(expected.minute) ||
                "inMinutes" in args || "weekdays" in args) return true
        }
        if (target.name == "todo.create" && "紧急" in text && args["priority"] != JsonPrimitive("high")) return true
        val title = (args["title"] as? JsonPrimitive)?.content?.trim()?.lowercase()
        return target.title != null && target.title != title
    }

    fun committed(step: String) {
        committedStep = step
        committedTarget = selected()
    }

    fun inactiveRequirement(req: GoalRequirement): Boolean {
        if (inactive.any { req.requirementId.startsWith("req-plan-$it-") }) return true
        val inactiveTarget = (if (truth == Truth.TRUE) no else yes) ?: return false
        if (!req.immutableFromUserGoal) {
            return req.expectedToolHint == inactiveTarget.name && selected()?.name != inactiveTarget.name &&
                mixed.any { (step, tools) -> step == committedStep && inactiveTarget.name in tools &&
                    req.requirementId.substringAfter("req-plan-").substringBeforeLast('-') == step }
        }
        if (!req.isConditional) return false
        val app = "paos." + inactiveTarget.name.substringBefore('.')
        // Two alternatives can use the same operation. Match the immutable
        // clause ordinal, never exempt every requirement for that tool.
        val index = if (truth == Truth.TRUE) 2 else 1
        return req.requirementId == "req-user-clause-$index" &&
            (req.expectedAppIdHint == null || req.expectedAppIdHint == app)
    }

    fun skipped(step: String) = step in inactive
    fun verifiedNoAction(step: String, refs: List<TaskEvidenceRef>): Boolean =
        truth == Truth.FALSE && no == null && mixed[step] == setOf(yes?.name) &&
            refs.any { it.stepId == step && it.aapToolName == sourceTool && it.status == "SUCCESS" &&
                !it.cloudEgressBlocked && it.appId == "paos." + sourceTool.substringBefore('.') }

    suspend fun validated(
        userGoal: String, evidence: List<TaskEvidenceRef>, count: Int, secure: SecureToolExecutor,
        runId: String, timeout: Long, recheck: () -> String?, direct: Boolean = false
    ): Boolean {
        if (userGoal != goal || truth == Truth.UNKNOWN || recheck() != null ||
            evidence.none { it.aapToolName == sourceTool && it.appId == "paos." + sourceTool.substringBefore('.') &&
                it.status == "SUCCESS" && !it.cloudEgressBlocked && it.sideEffect == SideEffect.READ_ONLY }) return false
        val target = selected()
        if (target == null) {
            val keys = reads()
            return (direct || inactive.isNotEmpty() || mixed.keys.any { verifiedNoAction(it, evidence) }) && keys.isNotEmpty() && count == 0 && committedStep == null &&
                source.sourceChecks.pin(keys, secure, runId, timeout, recheck)?.invoke() == true
        }
        return count == 1 && target == committedTarget && evidence.any {
            it.stepId == committedStep && it.writeCommitted && it.aapToolName == target.name &&
                it.appId == "paos." + target.name.substringBefore('.')
        }
    }

    companion object {
        private val flexibleSlot = Regex("""(?:如果|若)冲突(?:就)?(?:调整|顺延|改到|改期)(?:到)?(?:空闲时间|\d\d?:\d\d)[。]?$|\bif (?:it )?conflicts? (?:then )?(?:move|adjust|reschedule) (?:it )?to \d\d?:\d\d[.]?$""")
        private val sourcePrefix = Regex("""^(?:查看|检查|读取|看看|查询)(?:我的?)?(?:笔记|待办|日程|日历)[，,]\s*""")
        private val noteThreshold = Regex("""if (?:my |the )?([a-z0-9 -]{2,48}) note mentions (?:an? )?([a-z0-9 -]{2,48}) before (\d{1,2}:\d\d)""")
        // Recognition is intentionally broader than the closed predicates above.
        // A prerequisite may follow the action. Unparsed conjunctions and "only
        // when" constraints must stay UNKNOWN rather than authorize a bare write.
        private val marker = Regex(
            """如果|若|假如|要是|只要|只有|唯有|仅当|除非|前提是|(?:仅在|当)(?=[^。！？\n]*才)|""" +
                """\b(?:if|unless|provided\s+that|in\s+case|only\s+(?:when|after|once)|as\s+long\s+as|on\s+condition\s+that)\b"""
        )
        private val redundantSkip = Regex("""如果(?:已经|已)?有了就跳过$""")
        private val fallback = Regex("""[；;，, ]*(?:否则|不然|如果(?:已经|已)?有了就|没有就|\b(?:otherwise|else)\b)""")
        private val delimiter = Regex("""[，,]\s*(?:就|如果有就)?|就(?=设置|设|创建|添加)|\s+then\s+""")
        private val absent = Regex("""还?没有['“"]([^'”"]{1,100})['”"]""")
        private val mentions = Regex("""里面提到(?:了)?([^，,。；;]{2,64})""")
        private val calendarZh = Regex("""(?:明天|今天|后天|明早|\d{4}-\d\d-\d\d)(?:上午|下午|晚上|早上)?有(?:客户|团队|项目|部门|标题为「[^」]+」的)?(?:会议|早会|例会|周会|航班|日程|面试)""")
        private val calendarEn = Regex("""if (?:there (?:is|are) |i have )?(?:an? |any )?(?:client |team )?(?:meetings?|call|events?|flights?) (?:today|tomorrow)(?: morning| afternoon)?""")
        private val calendarQuestion = Regex("""(?:看看|查一下)?(?:明天|今天)(?:上午|下午)?有没有(?:面试|培训|考试|出差)日程""")
        private val todo = Regex("""(?:创建|新建|添加)(?:一条|一个)?(?:紧急)?([^，。；;]{0,80}?)待办(?:事项)?[：: ]*([^，。；;]{0,80})""")
        private val createEnglish = Regex("""(?:create|add) (?:a |an )?([a-z0-9 -]*?)\s*todo""")
        private val note = Regex("""(?:创建|新建|添加|写入).{0,32}笔记|\b(?:create|add|write) (?:a )?note\b""")
        private val quoted = Regex("""[《「“"']([^》」”"']+)[》」”"']""")
        private val alarm = Regex("""(?:设|创建|添加|定).{0,30}闹钟|起床|叫醒我|\b(?:set|create).{0,30}\balarm\b""")
        private val noAction = Regex("""(?:不用|无需|不要|不|什么都不用)(?:设闹钟|设置闹钟|创建待办|操作|创建|建|做|执行)?|跳过|do nothing|skip|(?:do not|don't) (?:add|create|set)(?: any)?(?: todo| alarm)?""")
        private val negative = Regex("""不要|不许|不用|无需|\b(?:not|never|don't)\b""")
        private val additional = Regex("""(?:并且?|然后|同时|还要|另外|以及|\band\b).{0,16}(?:添加|创建|新建|设置|写入|设个|删除|create|set|add|delete)""")
        fun slotRetry(goal: String): Pair<String, String?>? {
            val text = goal.lowercase()
            val suffix = flexibleSlot.find(text) ?: return null
            val prefix = text.substring(0, suffix.range.first)
            if (marker.containsMatchIn(prefix) || !Regex("""日程|会议|calendar|meeting""").containsMatchIn(prefix)) return null
            val times = Regex("""(?:[01]?\d|2[0-3]):[0-5]\d""")
            val original = times.findAll(prefix).singleOrNull()?.value ?: return null
            return original.padStart(5, '0') to times.find(suffix.value)?.value?.padStart(5, '0')
        }
        // A final instruction to retry a failed read is not an external business
        // predicate. Exempt only a closed suffix on an explicitly read-only scope.
        private val readRetry = Regex("""[，,。；; ](?:若|如果)(?:读取失败|临时不可用|查询失败)[，,]?(?:则|请)?(?:重试|再试)(?:一次)?(?:[，,]再报告结果)?[。.！]?$|[,. ;]retry once if (?:the )?(?:read|query) fails[.]?$""")
        fun retryOnly(goal: String): Boolean {
            val text = goal.lowercase().trim()
            val prefix = readRetry.find(text)?.let { text.take(it.range.first) } ?: return false
            return !marker.containsMatchIn(prefix) && Regex("""^(?:请)?(?:查|读取|列出|获取|查看)|^(?:read|list|show|get|query) """).containsMatchIn(prefix) &&
                !Regex("""创建|新建|设置|删除|写入|修改|添加|\b(?:create|set|update|add|delete)\b""").containsMatchIn(prefix)
        }
        fun applies(goal: String): Boolean {
            val text = goal.lowercase()
            return marker.containsMatchIn(text) && !text.startsWith("translate:") &&
                !text.startsWith("翻译：") && !text.startsWith("翻译:") &&
                slotRetry(text) == null && !retryOnly(text)
        }
        fun forGoal(goal: String, source: AlarmEvidence) = if (applies(goal)) ConditionEvidence(goal, source) else null
    }
}

/** Created only after live source or committed receipt verification. */
class VerifiedCondition internal constructor(internal val evidence: ConditionEvidence)
