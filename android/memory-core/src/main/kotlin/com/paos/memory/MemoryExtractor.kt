package com.paos.memory

import com.paos.protocol.DataClassification
import java.util.UUID

/**
 * Deterministic extractor for explicit user memory instructions, local memory listing queries,
 * chat-message-to-memory drafts, and potential memory update conflicts (Phase 3.6 Sections 7, 8 & 10).
 *
 * Never auto-scans chat history and never directly persists to the database — always produces
 * a [MemoryCandidate] requiring explicit user confirmation.
 */
object MemoryExtractor {

    private val LOCAL_LIST_QUERY_PATTERNS = listOf(
        Regex("""(查看|列出|显示|看看|查询).{0,6}(我的)?(长期)?记忆"""),
        Regex("""我(保存|存|记住)了(哪些|什么).{0,6}记忆"""),
        Regex("""(?i)\b(show|list|view|display|what are)\b.{0,12}\b(my )?(long[\-\s]?term )?memor(y|ies)\b"""),
        Regex("""(?i)\bwhat do you remember about me\b""")
    )

    private val EXPLICIT_MEMORY_PREFIXES = listOf(
        Regex("""^\s*(请)?(帮我)?(记住|记一下|记下来|记录一下|牢记)[，,：:\s]*(.+)$"""),
        Regex("""^\s*(以后|今后|从现在开始|之后)(给我|回答我|帮我|回复我|提供)?(.+)$"""),
        Regex("""^\s*(我现在更喜欢|我更喜欢|我习惯|我平时喜欢)(.+)$"""),
        Regex("""(?i)^\s*(please\s+)?(remember|keep in mind|note that|save to memory)(?:\s+that)?[,:\s]+(.+)$"""),
        Regex("""(?i)^\s*(from now on|in the future)[,:\s]+(.+)$""")
    )

    private val OPPOSING_TIME_PAIRS = listOf(
        setOf("早上", "上午", "晨", "morning") to setOf("晚上", "傍晚", "夜", "evening", "night"),
        setOf("简洁", "简短", "concise", "brief") to setOf("详细", "详尽", "detailed", "verbose"),
        setOf("中文", "chinese") to setOf("英文", "english")
    )

    /**
     * Detects when the user explicitly asks to inspect their own stored memories so Phone Agent
     * can respond locally via deterministic query with ZERO cloud model calls (Phase 3.6 Section 10).
     */
    fun isLocalMemoryListQuery(rawInput: String): Boolean {
        val text = rawInput.trim()
        if (text.isEmpty() || text.length > 120) return false
        return LOCAL_LIST_QUERY_PATTERNS.any { it.containsMatchIn(text) }
    }

    /**
     * Extracts a structured [MemoryCandidate] ONLY when the user gives an explicit natural-language
     * instruction to remember a preference, habit, goal, project background, or interaction style.
     * Returns `null` for ordinary chat prompts so we never silently guess or auto-extract memories.
     */
    fun extractCandidateFromUserInstruction(
        rawInput: String,
        sourceReference: String = "chat"
    ): MemoryCandidate? {
        val trimmed = rawInput.trim()
        if (trimmed.length < 4 || trimmed.length > 500) return null
        if (isLocalMemoryListQuery(trimmed)) return null

        var extractedBody: String? = null
        for (pattern in EXPLICIT_MEMORY_PREFIXES) {
            val match = pattern.find(trimmed)
            if (match != null) {
                extractedBody = if (pattern.pattern.contains("我现在更喜欢") || pattern.pattern.contains("以后")) {
                    trimmed
                } else {
                    match.groupValues.last().trim()
                }
                break
            }
        }
        val body = extractedBody?.trim()?.trimStart('，', ',', '：', ':') ?: return null
        if (body.length < 3) return null

        val category = inferCategory(body)
        val subject = deriveSubject(body)
        val tags = deriveTags(body, category)

        return MemoryCandidate(
            candidateId = "cand-${UUID.randomUUID().toString().take(12)}",
            category = category,
            subject = subject,
            content = body,
            tags = tags,
            sourceType = MemorySourceType.USER_CONFIRMED,
            sourceReference = sourceReference,
            dataClassification = DataClassification.PRIVATE_CONTENT
        )
    }

    /**
     * Builds an editable draft candidate when the user explicitly taps "Save as Memory" on a chat message.
     */
    fun buildCandidateFromChatMessage(
        messageText: String,
        sourceReference: String
    ): MemoryCandidate {
        val clean = messageText.trim().take(400)
        val category = inferCategory(clean)
        return MemoryCandidate(
            candidateId = "cand-${UUID.randomUUID().toString().take(12)}",
            category = category,
            subject = deriveSubject(clean),
            content = clean,
            tags = deriveTags(clean, category),
            sourceType = MemorySourceType.USER_CONFIRMED,
            sourceReference = sourceReference,
            dataClassification = DataClassification.PRIVATE_CONTENT
        )
    }

    /**
     * Detects potential conflicts or updates against existing ACTIVE memories (Phase 3.6 Section 8),
     * e.g., existing "我喜欢晚上跑步" vs candidate "我现在更喜欢早上跑步".
     */
    fun detectConflicts(
        candidate: MemoryCandidate,
        existingActive: List<MemoryEntry>,
        nowEpochMs: Long = System.currentTimeMillis()
    ): List<MemoryConflict> {
        val candTokens = DeterministicLocalMemoryRetriever.tokenize(
            "${candidate.subject} ${candidate.content} ${candidate.tags.joinToString(" ")}"
        )
        val candLower = "${candidate.subject} ${candidate.content}".lowercase()
        val conflicts = mutableListOf<MemoryConflict>()

        for (entry in existingActive) {
            if (!entry.isActiveAt(nowEpochMs)) continue
            val entryTokens = DeterministicLocalMemoryRetriever.tokenize(
                "${entry.subject} ${entry.content} ${entry.tags.joinToString(" ")}"
            )
            val entryLower = "${entry.subject} ${entry.content}".lowercase()

            val sharedStrong = candTokens.strongTokens.intersect(entryTokens.strongTokens)
            val sharedCjk = candTokens.cjkChars.intersect(entryTokens.cjkChars)
            val unionStrongSize = candTokens.strongTokens.union(entryTokens.strongTokens).size.coerceAtLeast(1)
            val jaccard = sharedStrong.size.toDouble() / unionStrongSize.toDouble()

            val sameSubject = entry.subject.trim().equals(candidate.subject.trim(), ignoreCase = true)
            val hasOpposingCue = OPPOSING_TIME_PAIRS.any { (left, right) ->
                (left.any { candLower.contains(it) } && right.any { entryLower.contains(it) }) ||
                    (right.any { candLower.contains(it) } && left.any { entryLower.contains(it) })
            }

            val isConflict = when {
                sameSubject -> true
                hasOpposingCue && (sharedStrong.isNotEmpty() || sharedCjk.size >= 2) -> true
                entry.category == candidate.category && (jaccard >= 0.30 || sharedStrong.size >= 2) -> true
                jaccard >= 0.45 -> true
                else -> false
            }

            if (isConflict) {
                val reason = when {
                    sameSubject -> "SAME_SUBJECT"
                    hasOpposingCue -> "OPPOSING_PREFERENCE_UPDATE"
                    else -> "OVERLAPPING_TOPIC"
                }
                val score = when {
                    sameSubject -> 1.0
                    hasOpposingCue -> (jaccard + 0.5).coerceAtMost(0.99)
                    else -> jaccard
                }
                conflicts.add(
                    MemoryConflict(
                        existingMemory = entry,
                        reason = reason,
                        similarityScore = score
                    )
                )
            }
        }
        return conflicts.sortedByDescending { it.similarityScore }.take(3)
    }

    internal fun inferCategory(text: String): MemoryCategory {
        val lower = text.lowercase()
        return when {
            listOf("以后", "回答", "回复", "步骤", "格式", "输出", "方案", "from now on", "reply", "format", "step", "concise", "style")
                .any { lower.contains(it) } -> MemoryCategory.INTERACTION
            listOf("项目", "架构", "代码", "模块", "仓库", "project", "repo", "architecture", "sprint")
                .any { lower.contains(it) } -> MemoryCategory.PROJECT
            listOf("目标", "计划", "今年", "达成", "考证", "减肥", "goal", "target", "milestone", "objective")
                .any { lower.contains(it) } -> MemoryCategory.GOAL
            listOf("习惯", "每天", "每周", "早上", "晚上", "跑步", "运动", "睡觉", "起床", "habit", "daily", "routine", "run", "running", "workout")
                .any { lower.contains(it) } -> MemoryCategory.HABIT
            listOf("知识", "概念", "定义", "术语", "笔记", "knowledge", "fact", "reference")
                .any { lower.contains(it) } -> MemoryCategory.KNOWLEDGE
            else -> MemoryCategory.PREFERENCE
        }
    }

    internal fun deriveSubject(body: String): String {
        val single = body.replace(Regex("\\s+"), " ").trim()
        val firstClause = single.split(Regex("[。！？.!?\n]")).firstOrNull()?.trim().orEmpty().ifBlank { single }
        return if (firstClause.length <= 28) firstClause else firstClause.take(27).trimEnd() + "…"
    }

    internal fun deriveTags(body: String, category: MemoryCategory): List<String> {
        val bag = DeterministicLocalMemoryRetriever.tokenize(body)
        val picked = LinkedHashSet<String>()
        picked.add(category.name.lowercase())
        for (tok in bag.strongTokens) {
            if (picked.size >= 5) break
            if (tok.length in 2..20) {
                picked.add(tok)
            }
        }
        return picked.toList()
    }
}
