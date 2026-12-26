package com.paos.memory

import kotlin.math.min

/**
 * Pluggable local memory retrieval interface (Phase 3.6 Section 9).
 * Designed so future on-device embeddings or hybrid retrieval can replace or wrap the
 * deterministic v1 retriever without changing AgentRuntime or UI contracts.
 */
interface MemoryRetriever {
    fun retrieve(
        query: String,
        candidates: List<MemoryEntry>,
        categoryFilter: MemoryCategory? = null,
        maxResults: Int = DEFAULT_MAX_RESULTS,
        nowEpochMs: Long = System.currentTimeMillis()
    ): List<RetrievedMemory>

    companion object {
        const val DEFAULT_MAX_RESULTS = 5
        const val HARD_MAX_RESULTS = 8
    }
}

/**
 * Deterministic, zero-embedding, zero-vector-DB on-device retriever supporting Simplified Chinese
 * and English over bounded in-memory decrypted entries (Phase 3.6 Section 9).
 *
 * Guarantees:
 * - Only inspects `ACTIVE` and non-expired memories.
 * - Normalizes English casing and removes common stop words; extracts Chinese character bigrams
 *   plus meaningful unigrams/phrases.
 * - Scores subject > tags > content matches, with mild recency tie-breaking.
 * - Returns EMPTY list when no candidate crosses relevance threshold (NEVER pads with unrelated memories!).
 */
class DeterministicLocalMemoryRetriever : MemoryRetriever {

    override fun retrieve(
        query: String,
        candidates: List<MemoryEntry>,
        categoryFilter: MemoryCategory?,
        maxResults: Int,
        nowEpochMs: Long
    ): List<RetrievedMemory> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || candidates.isEmpty()) return emptyList()

        val boundedLimit = maxResults.coerceIn(1, MemoryRetriever.HARD_MAX_RESULTS)
        val queryTokens = tokenize(cleanQuery)
        if (queryTokens.strongTokens.isEmpty() && queryTokens.cjkChars.isEmpty()) return emptyList()

        // Every query token is then a contiguous BMP Han substring. Its stop-character
        // rule depends only on the token itself, so any occurrence belongs to the
        // candidate's token set. Exclude surrogate pairs and bound repeated scans.
        val directHan = cleanQuery.length <= 8 && cleanQuery.none { it.isSurrogate() } &&
            HAN_RUN_REGEX.matches(cleanQuery)
        val queryLower = cleanQuery.lowercase()
        val scored = ArrayList<RetrievedMemory>(boundedLimit)
        for (entry in candidates) {
            if (!entry.isActiveAt(nowEpochMs)) continue
            if (categoryFilter != null && entry.category != categoryFilter) continue

            val subjectTokens = if (directHan) null else tokenize(entry.subject)
            // A Han token cannot cross the space between two tags.
            val tagTokens = when {
                entry.tags.isEmpty() -> EMPTY_TOKENS
                directHan -> null
                else -> tokenize(entry.tags.joinToString(" "))
            }
            val contentTokens = if (directHan) null else tokenize(entry.content)

            var score = 0.0
            val matched = LinkedHashSet<String>()

            // Direct phrase containment bonuses (case-insensitive)
            val subjectLower = entry.subject.trim().lowercase()
            if (subjectLower.length >= 2 && (queryLower.contains(subjectLower) || subjectLower.contains(queryLower))) {
                score += 6.0
                matched.add(entry.subject.trim())
            }
            for (tag in entry.tags) {
                val tl = tag.trim().lowercase()
                if (tl.length >= 2 && queryLower.contains(tl)) {
                    score += 4.5
                    matched.add(tag.trim())
                }
            }

            // Strong tokens: English words (>=2 chars) + Chinese bigrams/phrases (>=2 Han chars)
            for (tok in queryTokens.strongTokens) {
                var tokenHit = false
                if (subjectTokens?.strongTokens?.contains(tok) ?: entry.subject.contains(tok)) {
                    score += 3.5
                    tokenHit = true
                }
                if (tagTokens?.strongTokens?.contains(tok) ?: entry.tags.any { tok in it }) {
                    score += 3.0
                    tokenHit = true
                }
                if (contentTokens?.strongTokens?.contains(tok) ?: entry.content.contains(tok)) {
                    score += 2.0
                    tokenHit = true
                }
                if (tokenHit) matched.add(tok)
            }

            // Soft Chinese single-character overlap (lower weight; requires >= 2 distinct hits or a strong hit)
            var cjkCharHits = 0
            for (ch in queryTokens.cjkChars) {
                score += when {
                    subjectTokens?.cjkChars?.contains(ch) ?: entry.subject.contains(ch[0]) -> 0.55
                    tagTokens?.cjkChars?.contains(ch) ?: entry.tags.any { ch[0] in it } -> 0.45
                    contentTokens?.cjkChars?.contains(ch) ?: entry.content.contains(ch[0]) -> 0.30
                    else -> continue
                }
                cjkCharHits += 1
                matched.add(ch)
            }

            // Require genuine relevance: at least one strong/phrase match OR >= 2 meaningful CJK character hits
            val hasGenuineRelevance = (score >= MIN_RELEVANCE_SCORE) &&
                (matched.any { it.length >= 2 } || cjkCharHits >= 2)
            if (!hasGenuineRelevance) continue

            // Mild recency boost (at most +0.5) so newer updated memories break ties cleanly
            val ageDays = ((nowEpochMs - entry.updatedAtEpochMs).coerceAtLeast(0L)) / 86_400_000.0
            val recencyBoost = 0.5 / (1.0 + min(ageDays, 365.0) / 30.0)

            // The result limit is at most eight. Insert after ties to preserve stable ordering.
            val hit = RetrievedMemory(entry = entry, score = score + recencyBoost, matchedTerms = matched)
            if (scored.size == boundedLimit) {
                if (RANKING.compare(hit, scored.last()) >= 0) continue
                scored.removeAt(scored.lastIndex)
            }
            val index = scored.indexOfFirst { RANKING.compare(hit, it) < 0 }
            scored.add(if (index < 0) scored.size else index, hit)
        }
        return scored
    }

    internal data class TokenBag(
        val strongTokens: Set<String>,
        val cjkChars: Set<String>
    ) {
        val allTokens: Set<String> get() = strongTokens + cjkChars
    }

    companion object {
        private val EMPTY_TOKENS = TokenBag(emptySet(), emptySet())
        private val RANKING = compareByDescending<RetrievedMemory> { it.score }
            .thenByDescending { it.entry.updatedAtEpochMs }
            .thenBy { it.entry.memoryId }

        private const val MIN_RELEVANCE_SCORE = 1.1

        private val EN_STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "have", "has", "was", "were",
            "are", "you", "your", "about", "into", "please", "help", "can", "could", "would",
            "should", "what", "when", "where", "how", "who", "make", "give", "tell", "need",
            "want", "like", "just", "some", "more", "very", "also", "then", "than", "today",
            "tomorrow", "my", "me", "to", "in", "on", "of", "at", "by", "an", "as", "is", "it", "be"
        )

        private val ZH_STOP_CHARS = setOf(
            "的", "了", "在", "是", "我", "有", "和", "就", "不", "人", "都", "一", "个", "上",
            "也", "很", "到", "说", "要", "去", "你", "会", "着", "没", "看", "好", "自", "己",
            "这", "那", "吗", "呢", "吧", "啊", "帮", "请", "给", "把", "被", "让", "为", "以",
            "及", "与", "或", "但", "而", "比", "较", "更", "最", "还", "再", "可", "能", "想",
            "记", "住", "下", "今", "天", "明", "些", "什", "么"
        )

        private val ASCII_WORD_REGEX = Regex("""[a-z0-9][a-z0-9_\-]{1,}""")
        private val HAN_RUN_REGEX = Regex("""[\p{IsHan}]+""")

        internal fun tokenize(text: String): TokenBag {
            val lower = text.lowercase()
            val strong = LinkedHashSet<String>()
            val cjkChars = LinkedHashSet<String>()

            for (m in ASCII_WORD_REGEX.findAll(lower)) {
                val word = m.value
                if (word !in EN_STOP_WORDS && word.length >= 2) {
                    strong.add(word)
                    // Basic English plural normalization (e.g. runs/running/plans/notes -> stem)
                    if (word.length >= 4 && word.endsWith("s") && !word.endsWith("ss")) {
                        strong.add(word.dropLast(1))
                    }
                    if (word.length >= 6 && word.endsWith("ing")) {
                        strong.add(word.dropLast(3))
                    }
                }
            }

            for (m in HAN_RUN_REGEX.findAll(text)) {
                val run = m.value
                var previousMeaningful = false
                for (i in run.indices) {
                    val ch = run[i].toString()
                    val meaningful = ch !in ZH_STOP_CHARS
                    if (meaningful) cjkChars.add(ch)
                    if (i > 0 && (meaningful || previousMeaningful)) strong.add(run.substring(i - 1, i + 1))
                    previousMeaningful = meaningful
                }
                if (run.length >= 3) {
                    // Add 3-char trigrams for richer Chinese compound nouns
                    for (i in 0 until run.length - 2) {
                        strong.add(run.substring(i, i + 3))
                    }
                }
            }
            return TokenBag(strongTokens = strong, cjkChars = cjkChars)
        }
    }
}
