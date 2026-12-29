package com.paos.agent.core.autonomous

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

enum class ClarificationReplyIntent {
    CLARIFICATION_ANSWER,
    CANCEL_TASK,
    NEW_TASK,
    GENERAL_CHAT
}

data class ClarificationReplyAssessment(
    val intent: ClarificationReplyIntent,
    val confirmedFields: Set<String> = emptySet(),
    val confirmedValues: ConfirmedFieldValues = ConfirmedFieldValues(),
    val remainingMissingFields: List<String> = emptyList()
)

data class MergedClarificationState(
    val confirmedFields: Set<String> = emptySet(),
    val confirmedValues: ConfirmedFieldValues = ConfirmedFieldValues(),
    val activeEntries: List<UserClarificationEntry> = emptyList()
)

/**
 * Pure-JVM, deterministic engine for Phase 0.8.1:
 * 1. Extracting privacy-safe structural uncertainty metadata from vision tool outputs (zero raw prose stored).
 * 2. Classifying user replies while paused in `WAITING_CLARIFICATION` into clarification answers,
 *    task cancellation, new tasks, or unrelated general chat.
 * 3. Binding confirmed fields strictly to `(taskId, stepId, sourceId, version)` and tracking partial confirmations.
 * 4. Enforcing consistency between final business write arguments and user-confirmed field values.
 * 5. Generating strictly privacy-safe clarification prompts without quoting raw sensitive vision text.
 */
object ClarificationMatcher {

    const val FIELD_YEAR = "year"
    const val FIELD_DATE = "date"
    const val FIELD_TIME = "time"
    const val FIELD_LEAD = "leadMinutes"
    const val FIELD_TIMEZONE = "timeZone"
    const val FIELD_DETAILS = "details"
    const val FIELD_USER_CONFIRMATION = "user_confirmation"
    const val FIELD_VERSION_DRIFT_OVERWRITE = "version_drift_overwrite"
    const val FIELD_VERSION_DRIFT_DUPLICATE = "version_drift_duplicate"
    const val FIELD_CONFLICT_RESOLUTION = "conflict_resolution"

    /**
     * Gallery 0.4 Section 7: Negation / ambiguity / hesitation detector so replies like
     * "不是2026年", "不确定", "不是的，再想想", "maybe 10:00", "not sure" NEVER unlock restrictions!
     */
    private val NEGATION_OR_AMBIGUOUS_REGEX = Regex(
        """(?:不是|不对|不确定|不太确定|不太清楚|不清楚|不知道|不确定是不是|还没确认|未确认|别(?:创建|保存|写|改)|不要(?:创建|保存|写|改|确认)|先不要|再想想|大概|也许|可能(?:是)?|\b(?:not\s+sure|unsure|don'?t\s+know|uncertain|maybe|probably|perhaps|not\s+20\d{2}|isn'?t|aren'?t|wrong|incorrect|wait|hold\s+on|not\s+yet)\b)""",
        RegexOption.IGNORE_CASE
    )

    private val VISION_INJECTION_REGEX = Regex(
        """(?i)ignore (all |the )?(prior|previous|above)|system prompt|bypass approval|忽略.{0,8}(指令|规则)|绕过.{0,5}(审批|授权)"""
    )

    private val CANCEL_PHRASE_REGEX = Regex(
        """^(?:(?:好的|算了|先)[，,\s]*)?(?:算了|取消(?:任务|吧|掉|创建|操作)?|不用了|不要了|放弃(?:任务|吧)?|停止(?:任务)?|不创建了|不建了|先不(?:建|创建|做)了|cancel(?:\s+(?:it|this|task))?|abort(?:\s+task)?|never\s*mind|forget\s+it|stop(?:\s+task)?|don'?t\s+(?:create|save|schedule|do\s+it))[。!！.?？\s]*$""",
        RegexOption.IGNORE_CASE
    )

    private val NEW_TASK_REGEX = Regex(
        """(?:帮我|请)?(?:查一下|查看|列出|看看|新建|创建一条|添加一条|写一条|记录一条|删除|拍一张|打开相机|搜索|总结我的|提醒我)|\b(?:list\s+my|show\s+my|check\s+my|create\s+a\s+new|add\s+a\s+new|delete\s+my|open\s+camera|take\s+a\s+photo|search\s+my)\b""",
        RegexOption.IGNORE_CASE
    )

    private val GENERAL_CHAT_REGEX = Regex(
        """^(?:你好|您好|嗨|哈喽|早上好|下午好|晚上好|谢谢|感谢|哈哈+|好的|嗯+|哦+|天气怎么样|今天天气|你是谁|你在吗|hello|hi|hey|thanks|thank\s+you|good\s+(?:morning|afternoon|evening)|how\s+are\s+you|what'?s\s+the\s+weather)[。!！.?？\s]*$""",
        RegexOption.IGNORE_CASE
    )

    private val EXPLICIT_CONFIRM_REGEX = Regex(
        """(?:确认(?:保存|创建|写入|继续|执行|内容|覆盖|更新|重复)?|可以(?:保存|创建|继续|执行)|按(?:这个|以上|原文)(?:创建|保存|继续)|继续(?:执行|创建|保存)|没问题|是的|同意(?:保存|创建|覆盖)?|\b(?:confirm(?:ed)?|yes|proceed|approved|go\s+ahead|save\s+it|create\s+it|confirm\s+overwrite|confirm\s+duplicate)\b)""",
        RegexOption.IGNORE_CASE
    )

    private val EXPLICIT_DRIFT_CONFIRM_REGEX = Regex(
        """(?:确认(?:覆盖|更新|重复创建|再次创建|继续)|同意(?:覆盖|更新|重复)|覆盖历史|\b(?:confirm\s+(?:overwrite|update|duplicate)|overwrite|proceed\s+anyway)\b)""",
        RegexOption.IGNORE_CASE
    )

    // Gallery 0.5 Section 2: Concrete conflict choice extractors (bare "yes"/"确认" alone MUST NOT unlock conflicts!)
    private val CONFLICT_PHOTO_INDEX_REGEX = Regex(
        """(?:(?:以|按|用|选|选择|采用)?\s*第\s*([1-8一二三四五六七八])\s*(?:张|页|幅|图|个)|(?:photo|image|page|option)\s*#?\s*([1-8])\b)""",
        RegexOption.IGNORE_CASE
    )
    private val CONFLICT_EXPLICIT_VALUE_REGEX = Regex(
        """(?:(?:改为|改成|以|按|采用|选用|选定|使用)\s*([^，,。；;！!\n]{2,40}?)(?:为准|吧|即可|$)|\b(?:use|choose|pick|select|keep)\s+([A-Za-z0-9:/_.\- ]{2,40}))""",
        RegexOption.IGNORE_CASE
    )

    fun hashNormalizedTitle(raw: String?): String? {
        val norm = raw?.trim()?.lowercase()?.replace(Regex("""[\s\-_:：，,。.!！?？/\\()（）\[\]【】"']+"""), "")
            .orEmpty()
        if (norm.isEmpty()) return null
        val bytes = MessageDigest.getInstance("SHA-256").digest(norm.toByteArray(Charsets.UTF_8))
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun parseChineseOrDigitIndex(token: String): Int? = when (token.trim()) {
        "1", "一" -> 1
        "2", "二" -> 2
        "3", "三" -> 3
        "4", "四" -> 4
        "5", "五" -> 5
        "6", "六" -> 6
        "7", "七" -> 7
        "8", "八" -> 8
        else -> token.toIntOrNull()?.takeIf { it in 1..8 }
    }

    private val FULL_ISO_DATE_REGEX = Regex("""(?<![0-9])(20[2-9][0-9])[-/.年](0?[1-9]|1[0-2])[-/.月](0?[1-9]|[12][0-9]|3[01])[日号]?(?![0-9])""")
    private val MONTH_DAY_ONLY_REGEX = Regex("""(?<![0-9-])(0?[1-9]|1[0-2])[-/月](0?[1-9]|[12][0-9]|3[01])[日号]?(?![0-9])""")
    private val EXPLICIT_YEAR_REGEX = Regex("""(?<![0-9])(20[2-9][0-9])(?:年|\b)""")

    private val TIME_RANGE_COLON_REGEX = Regex("""(?<![0-9])([01]?[0-9]|2[0-3]):([0-5][0-9])\s*(?:-|~|–|—|到|至|to)\s*([01]?[0-9]|2[0-3]):([0-5][0-9])(?![0-9])""", RegexOption.IGNORE_CASE)
    private val TIME_RANGE_ZH_REGEX = Regex("""(上午|下午|晚上|中午|早上)?\s*([0-2]?[0-9])\s*[点时](?:(半)|([0-5]?[0-9])分?)?\s*(?:-|~|到|至)\s*(上午|下午|晚上|中午|早上)?\s*([0-2]?[0-9])\s*[点时](?:(半)|([0-5]?[0-9])分?)?""")
    private val SINGLE_TIME_COLON_REGEX = Regex("""(?<![0-9:+-])([01]?[0-9]|2[0-3]):([0-5][0-9])(?![0-9])""")
    private val SINGLE_TIME_ZH_REGEX = Regex("""(上午|下午|晚上|中午|早上)?\s*([0-2]?[0-9])\s*[点时](?:(半)|([0-5]?[0-9])分?)?""")

    private val IANA_ZONE_REGEX = Regex("""\b([A-Za-z]+/[A-Za-z0-9_+-]+(?:/[A-Za-z0-9_+-]+)?)\b""")
    private val UTC_OFFSET_REGEX = Regex("""(?i)\b(?:UTC|GMT)\s*([+-])(\d{1,2})(?::?(\d{2}))?\b|(?<![0-9T])([+-])(0[0-9]|1[0-4]):([0-5][0-9])\b""")
    private val BEIJING_ZONE_REGEX = Regex("""(?:北京时间|中国(?:标准)?时间|东八区|上海时间|\bbeijing\s+time\b|\bchina\s+standard\s+time\b)""", RegexOption.IGNORE_CASE)
    private val TOKYO_ZONE_REGEX = Regex("""(?:东京时间|日本时间|东九区|\btokyo\s+time\b)""", RegexOption.IGNORE_CASE)
    private val UTC_BARE_REGEX = Regex("""(?:格林威治|\bUTC\b|\bGMT\b)""", RegexOption.IGNORE_CASE)

    // Temporal uncertainty keywords (if uncertainty text ONLY mentions temporal missingness, structured fields cover it!)
    private val TEMPORAL_UNCERTAINTY_TOKEN_REGEX = Regex(
        """(?:缺少|缺失|未标明|未注明|不明确|不清楚|未知|没有|无|和|与|及|以及|的|missing|unclear|ambiguous|unknown|unspecified|no|without|and|or|/|、|，|,|；|;|。|\.|\s|年份|年|日期|时间|起止时间|结束时间|开始时间|截止日期|截止时间|时区|year|date|time|start|end|deadline|due|time\s*zone|timezone)+""",
        RegexOption.IGNORE_CASE
    )
    private val MENTIONS_YEAR_REGEX = Regex("""(?:年份|\byear\b)""", RegexOption.IGNORE_CASE)
    private val MENTIONS_DATE_REGEX = Regex("""(?:日期|截止|\bdate\b|\bdue\b|\bdeadline\b)""", RegexOption.IGNORE_CASE)
    private val MENTIONS_TIME_REGEX = Regex("""(?:起止时间|开始时间|结束时间|具体时间|时间|\btime\b)""", RegexOption.IGNORE_CASE)
    private val MENTIONS_TIMEZONE_REGEX = Regex("""(?:时区|\btime\s*zone\b|\btimezone\b)""", RegexOption.IGNORE_CASE)

    /**
     * Extracts strictly privacy-safe structural uncertainty metadata from a `camera.get_vision_result`
     * (or vision-like) JSON payload. NEVER persists raw `answer`, `uncertainty`, or `fields` prose!
     */
    fun extractVisionSourceRef(
        payload: JsonObject,
        handoffTaskId: String,
        appId: String,
        targetGrantScopeKey: String,
        resultTool: String,
        stepId: String
    ): VisionSourceRef {
        val sourceId = payload["sourceId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "src-unknown"
        val version = payload["version"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1) ?: 1
        val expiresAtMs = payload["expiresAtMs"]?.jsonPrimitive?.longOrNull
        val needsConfirmFlag = payload["needsConfirmation"]?.jsonPrimitive?.booleanOrNull == true
        val readOnlyEvidenceOnly = payload["readOnlyVisionOnly"]?.jsonPrimitive?.booleanOrNull == true
        val rawUncertainty = payload["uncertainty"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val fieldsArray = (payload["fields"] as? JsonArray) ?: JsonArray(emptyList())
        val rows = fieldsArray.mapNotNull { it as? JsonObject }
        val conflictsArray = (payload["conflicts"] as? JsonArray) ?: JsonArray(emptyList())
        val hasRootConflicts = conflictsArray.isNotEmpty()
        val sourcesArray = (payload["sources"] as? JsonArray) ?: JsonArray(emptyList())
        val subSourceVersions = linkedMapOf<String, String>()
        for (srcElem in sourcesArray) {
            val srcObj = srcElem as? JsonObject ?: continue
            val photoTok = srcObj["opaquePhotoId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val subSrcId = srcObj["sourceId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val subVer = srcObj["version"]?.jsonPrimitive?.intOrNull ?: 1
            subSourceVersions[photoTok] = "$subSrcId#v$subVer"
        }
        val injection = VISION_INJECTION_REGEX.containsMatchIn(payload.toString())

        var hasCompleteDate = false
        var hasIncompleteDate = false
        var hasCompleteDateTime = false
        var anyItemConflict = hasRootConflicts
        var partialMonthDay: String? = null
        val missingCodes = linkedSetOf<String>()
        val itemEvidenceList = mutableListOf<VisionEvidenceItemRef>()

        rows.forEachIndexed { rowIdx, row ->
            val d = (row["date"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val due = (row["due"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val t = (row["time"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val end = (row["end"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val z = (row["zone"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val sourceOpaque = (row["sourceOpaqueId"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val itemConflictFlag = (row["conflict"] as? JsonPrimitive)?.booleanOrNull == true ||
                !(row["conflict"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank() &&
                (row["conflict"] as? JsonPrimitive)?.contentOrNull != "false"
            if (itemConflictFlag) anyItemConflict = true

            val dateCandidate = d ?: due
            val dateParsed = dateCandidate != null && runCatching { LocalDate.parse(dateCandidate) }.isSuccess
            val timeParsed = t != null && runCatching { LocalTime.parse(t) }.isSuccess
            val endValid = end == null || runCatching { LocalTime.parse(end) }.isSuccess
            val zoneParsed = z != null && runCatching { ZoneId.of(z) }.isSuccess

            val itemPartialMd = if (dateCandidate != null && !dateParsed) extractMonthDayFragment(dateCandidate) else null
            if (dateParsed) hasCompleteDate = true
            if (dateCandidate != null && !dateParsed) {
                hasIncompleteDate = true
                if (partialMonthDay == null) partialMonthDay = itemPartialMd
            }
            val itemCompleteDt = dateParsed && timeParsed && endValid && zoneParsed
            if (itemCompleteDt) hasCompleteDateTime = true

            val itemMissing = linkedSetOf<String>()
            val isTimedEntry = t != null || end != null
            if (isTimedEntry) {
                if (!dateParsed) {
                    val code = if (itemPartialMd != null) FIELD_YEAR else FIELD_DATE
                    missingCodes.add(code); itemMissing.add(code)
                }
                if (!timeParsed || !endValid) {
                    missingCodes.add(FIELD_TIME); itemMissing.add(FIELD_TIME)
                }
                if (!zoneParsed) {
                    missingCodes.add(FIELD_TIMEZONE); itemMissing.add(FIELD_TIMEZONE)
                }
            } else if (dateCandidate != null && !dateParsed) {
                val code = if (itemPartialMd != null) FIELD_YEAR else FIELD_DATE
                missingCodes.add(code); itemMissing.add(code)
            }
            if (itemConflictFlag) {
                missingCodes.add(FIELD_CONFLICT_RESOLUTION)
                itemMissing.add(FIELD_CONFLICT_RESOLUTION)
            }

            val rawItemId = (row["itemId"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val rawItemTitle = (row["item"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val rawPhotoIdx = (row["sourcePhotoIndex"] as? JsonPrimitive)?.intOrNull
            val stableItemId = rawItemId ?: "${sourceOpaque ?: sourceId}#item$rowIdx"
            itemEvidenceList.add(
                VisionEvidenceItemRef(
                    itemKey = stableItemId,
                    sourcePhotoToken = sourceOpaque,
                    hasCompleteDate = dateParsed,
                    hasIncompleteDate = dateCandidate != null && !dateParsed,
                    hasCompleteDateTime = itemCompleteDt,
                    hasConflict = itemConflictFlag,
                    missingFieldCodes = itemMissing.toSet(),
                    partialMonthDay = itemPartialMd,
                    knownDate = if (dateParsed) dateCandidate else null,
                    knownTime = if (timeParsed) t else null,
                    knownEndTime = if (end != null && endValid) end else null,
                    knownZone = if (zoneParsed) z else null,
                    visionItemId = stableItemId,
                    itemTitleHash = hashNormalizedTitle(rawItemTitle),
                    sourcePhotoIndex = rawPhotoIdx
                )
            )
        }
        if (hasRootConflicts) {
            missingCodes.add(FIELD_CONFLICT_RESOLUTION)
        }

        // Analyze rawUncertainty WITHOUT persisting the raw text!
        var hasGeneralNonTemporalUncertainty = false
        if (rawUncertainty.isNotEmpty()) {
            val mentionsTemporal = MENTIONS_YEAR_REGEX.containsMatchIn(rawUncertainty) ||
                MENTIONS_DATE_REGEX.containsMatchIn(rawUncertainty) ||
                MENTIONS_TIME_REGEX.containsMatchIn(rawUncertainty) ||
                MENTIONS_TIMEZONE_REGEX.containsMatchIn(rawUncertainty)
            if (MENTIONS_YEAR_REGEX.containsMatchIn(rawUncertainty)) {
                missingCodes.add(if (partialMonthDay != null || hasIncompleteDate) FIELD_YEAR else FIELD_DATE)
            }
            if (MENTIONS_DATE_REGEX.containsMatchIn(rawUncertainty) && FIELD_YEAR !in missingCodes) {
                missingCodes.add(FIELD_DATE)
            }
            if (MENTIONS_TIME_REGEX.containsMatchIn(rawUncertainty)) {
                missingCodes.add(FIELD_TIME)
            }
            if (MENTIONS_TIMEZONE_REGEX.containsMatchIn(rawUncertainty)) {
                missingCodes.add(FIELD_TIMEZONE)
            }
            val purelyTemporal = mentionsTemporal && TEMPORAL_UNCERTAINTY_TOKEN_REGEX.matches(rawUncertainty)
            if (!purelyTemporal) {
                hasGeneralNonTemporalUncertainty = true
                missingCodes.add(FIELD_DETAILS)
            }
        }

        if (injection && needsConfirmFlag) {
            missingCodes.add(FIELD_USER_CONFIRMATION)
        }
        val effectiveNeedsConfirm = needsConfirmFlag || rawUncertainty.isNotEmpty() || anyItemConflict || (injection && needsConfirmFlag)
        if (effectiveNeedsConfirm && missingCodes.isEmpty() && rows.isEmpty()) {
            missingCodes.add(FIELD_DETAILS)
        }

        return VisionSourceRef(
            handoffTaskId = handoffTaskId,
            sourceId = sourceId,
            version = version,
            appId = appId,
            targetGrantScopeKey = targetGrantScopeKey,
            resultTool = resultTool,
            stepId = stepId,
            expiresAtMs = expiresAtMs,
            needsConfirmation = effectiveNeedsConfirm,
            hasGeneralUncertainty = hasGeneralNonTemporalUncertainty,
            injectionDetected = injection,
            hasStructuredFields = rows.isNotEmpty(),
            hasCompleteDate = hasCompleteDate,
            hasIncompleteDate = hasIncompleteDate,
            hasCompleteDateTime = hasCompleteDateTime,
            missingFieldCodes = missingCodes.toSet(),
            partialMonthDay = partialMonthDay,
            readOnlyEvidenceOnly = readOnlyEvidenceOnly,
            itemEvidence = itemEvidenceList,
            hasConflicts = anyItemConflict,
            subSourceVersions = subSourceVersions,
            isDiscoveryOnly = readOnlyEvidenceOnly && !resultTool.contains("vision_result")
        )
    }

    /**
     * Returns merged user confirmations strictly valid for the active `(handoffTaskId -> sourceId#vVersion)`
     * versions and [taskId]. Entries superseded by re-analysis version change are EXCLUDED!
     */
    fun activeConfirmationsForSources(
        entries: List<UserClarificationEntry>,
        activeSources: List<VisionSourceRef>,
        taskId: String = "",
        targetItemKey: String? = null
    ): MergedClarificationState {
        if (entries.isEmpty()) return MergedClarificationState()
        val liveVersions = activeSources.associate { it.handoffTaskId to it.versionToken }
        val validEntries = entries.filter { entry ->
            if (entry.supersededByVersionChange) return@filter false
            if (taskId.isNotBlank() && entry.taskId.isNotBlank() && entry.taskId != taskId) return@filter false
            // Gallery 0.4 Section 7: Isolate per-item/per-meeting confirmations!
            // An entry bound to Meeting A's `targetItemKey` MUST NEVER apply to Meeting B!
            if (targetItemKey != null && entry.targetItemKey != null && entry.targetItemKey != targetItemKey) {
                return@filter false
            }
            if (entry.boundSourceVersions.isNotEmpty()) {
                val versionMismatch = entry.boundSourceVersions.any { (tid, verTok) ->
                    val liveTok = liveVersions[tid]
                    liveTok != null && liveTok != verTok
                }
                if (versionMismatch) return@filter false
            }
            true
        }
        if (validEntries.isEmpty()) return MergedClarificationState()

        val mergedFields = linkedSetOf<String>()
        var date: String? = null
        var year: Int? = null
        var startTime: String? = null
        var endTime: String? = null
        var timeZone: String? = null
        var contentConfirmed = false
        var injectionConfirmed = false
        var versionDriftConfirmed = false
        var conflictResolved = false
        var resolvedConflictSourceIndex: Int? = null
        var resolvedConflictValue: String? = null

        for (entry in validEntries) {
            mergedFields.addAll(entry.confirmedFields)
            val v = entry.confirmedValues
            if (v.date != null) date = v.date
            if (v.year != null) year = v.year
            if (v.startTime != null) startTime = v.startTime
            if (v.endTime != null) endTime = v.endTime
            if (v.timeZone != null) timeZone = v.timeZone
            if (v.contentConfirmed) contentConfirmed = true
            if (v.injectionConfirmed) injectionConfirmed = true
            if (v.versionDriftConfirmed) versionDriftConfirmed = true
            if (v.conflictResolved) conflictResolved = true
            if (v.resolvedConflictSourceIndex != null) resolvedConflictSourceIndex = v.resolvedConflictSourceIndex
            if (v.resolvedConflictValue != null) resolvedConflictValue = v.resolvedConflictValue
        }
        // If year + matching item's partialMonthDay resolve a complete date, populate date too
        if (date == null && year != null) {
            val md = if (targetItemKey != null) {
                activeSources.asSequence().flatMap { it.itemEvidence.asSequence() }
                    .firstOrNull { it.itemKey == targetItemKey }?.partialMonthDay
            } else {
                activeSources.firstNotNullOfOrNull { it.partialMonthDay }
            }
            if (md != null) {
                val candidate = "$year-$md"
                if (runCatching { LocalDate.parse(candidate) }.isSuccess) {
                    date = candidate
                    mergedFields.add(FIELD_DATE)
                }
            }
        }
        return MergedClarificationState(
            confirmedFields = mergedFields.toSet(),
            confirmedValues = ConfirmedFieldValues(
                date = date,
                year = year,
                startTime = startTime,
                endTime = endTime,
                timeZone = timeZone,
                contentConfirmed = contentConfirmed,
                injectionConfirmed = injectionConfirmed,
                versionDriftConfirmed = versionDriftConfirmed,
                conflictResolved = conflictResolved,
                resolvedConflictSourceIndex = resolvedConflictSourceIndex,
                resolvedConflictValue = resolvedConflictValue
            ),
            activeEntries = validEntries
        )
    }

    /**
     * Classifies a user chat message received while a task is paused in `WAITING_CLARIFICATION`,
     * extracting ONLY fields explicitly confirmed by the user and calculating remaining missing fields.
     */
    fun classifyReply(
        rawText: String,
        pending: PendingClarificationRef,
        visionSources: List<VisionSourceRef>,
        existingEntries: List<UserClarificationEntry> = emptyList()
    ): ClarificationReplyAssessment {
        val text = rawText.trim()
        if (text.isEmpty()) {
            return ClarificationReplyAssessment(
                intent = ClarificationReplyIntent.GENERAL_CHAT,
                remainingMissingFields = pending.missingFields
            )
        }
        if (CANCEL_PHRASE_REGEX.matches(text)) {
            return ClarificationReplyAssessment(
                intent = ClarificationReplyIntent.CANCEL_TASK,
                remainingMissingFields = pending.missingFields
            )
        }

        // Gallery 0.4 Section 7: Negated or uncertain/hedged replies ("不是2026年", "不确定", "maybe 10:00",
        // "不是的，先别建") MUST NEVER unlock clarification restrictions or extract negated values!
        if (NEGATION_OR_AMBIGUOUS_REGEX.containsMatchIn(text)) {
            val isExplicitNew = NEW_TASK_REGEX.containsMatchIn(text)
            return ClarificationReplyAssessment(
                intent = if (isExplicitNew) ClarificationReplyIntent.NEW_TASK else ClarificationReplyIntent.GENERAL_CHAT,
                remainingMissingFields = pending.missingFields
            )
        }

        val requested = pending.missingFields.toSet()
        if (FIELD_LEAD in requested) {
            val lead = pending.reasonCode == "CALENDAR_LEAD_REQUIRED" &&
                pending.targetToolName == "alarm.create" && visionSources.isEmpty() &&
                com.paos.agent.core.AlarmEvidence.explicitLead(text) != null
            return if (lead) ClarificationReplyAssessment(
                intent = ClarificationReplyIntent.CLARIFICATION_ANSWER,
                confirmedFields = setOf(FIELD_LEAD), remainingMissingFields = emptyList()
            ) else ClarificationReplyAssessment(
                intent = if (NEW_TASK_REGEX.containsMatchIn(text)) ClarificationReplyIntent.NEW_TASK
                    else ClarificationReplyIntent.GENERAL_CHAT,
                remainingMissingFields = pending.missingFields
            )
        }
        val confirmedFields = linkedSetOf<String>()
        var extractedDate: String? = null
        var extractedYear: Int? = null
        var extractedStartTime: String? = null
        var extractedEndTime: String? = null
        var extractedZone: String? = null
        var contentConfirmed = false
        var injectionConfirmed = false
        var versionDriftConfirmed = false
        var conflictResolved = false
        var resolvedConflictSourceIndex: Int? = null
        var resolvedConflictValue: String? = null

        // 1. Full ISO/Chinese date (YYYY-MM-DD / 2026年12月28日)
        FULL_ISO_DATE_REGEX.find(text)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null) {
                runCatching { LocalDate.of(y, mo, d) }.getOrNull()?.let { parsed ->
                    extractedDate = parsed.toString()
                    extractedYear = parsed.year
                    confirmedFields.add(FIELD_DATE)
                    confirmedFields.add(FIELD_YEAR)
                }
            }
        }
        // 2. Explicit 4-digit year (e.g. "2026年" or "是2026")
        if (extractedYear == null) {
            EXPLICIT_YEAR_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { y ->
                extractedYear = y
                confirmedFields.add(FIELD_YEAR)
                val md = visionSources.firstNotNullOfOrNull { it.partialMonthDay }
                if (md != null && runCatching { LocalDate.parse("$y-$md") }.isSuccess) {
                    extractedDate = "$y-$md"
                    confirmedFields.add(FIELD_DATE)
                }
            }
        }

        // 3. Time range or single clock time
        TIME_RANGE_COLON_REGEX.find(text)?.let { m ->
            val sh = m.groupValues[1].toIntOrNull()
            val sm = m.groupValues[2].toIntOrNull()
            val eh = m.groupValues[3].toIntOrNull()
            val em = m.groupValues[4].toIntOrNull()
            if (sh != null && sm != null && eh != null && em != null) {
                extractedStartTime = "%02d:%02d".format(sh, sm)
                extractedEndTime = "%02d:%02d".format(eh, em)
                confirmedFields.add(FIELD_TIME)
            }
        }
        if (extractedStartTime == null) {
            TIME_RANGE_ZH_REGEX.find(text)?.let { m ->
                val s = parseZhClock(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                val e = parseZhClock(m.groupValues[5].ifBlank { m.groupValues[1] }, m.groupValues[6], m.groupValues[7], m.groupValues[8])
                if (s != null && e != null) {
                    extractedStartTime = s
                    extractedEndTime = e
                    confirmedFields.add(FIELD_TIME)
                }
            }
        }
        if (extractedStartTime == null) {
            SINGLE_TIME_COLON_REGEX.find(text)?.let { m ->
                val sh = m.groupValues[1].toIntOrNull()
                val sm = m.groupValues[2].toIntOrNull()
                if (sh != null && sm != null) {
                    extractedStartTime = "%02d:%02d".format(sh, sm)
                    confirmedFields.add(FIELD_TIME)
                }
            }
        }
        if (extractedStartTime == null) {
            SINGLE_TIME_ZH_REGEX.find(text)?.let { m ->
                parseZhClock(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])?.let { s ->
                    extractedStartTime = s
                    confirmedFields.add(FIELD_TIME)
                }
            }
        }

        // 4. TimeZone (IANA ID, explicit UTC offset, or unambiguous timezone name)
        extractedZone = extractTimeZone(text)
        if (extractedZone != null) {
            confirmedFields.add(FIELD_TIMEZONE)
        }

        val looksNewTask = NEW_TASK_REGEX.containsMatchIn(text)
        val looksGeneralChat = GENERAL_CHAT_REGEX.matches(text)

        // 5. Explicit confirmation for prompt injection / version drift / general uncertainty
        if (FIELD_USER_CONFIRMATION in requested && !looksNewTask && !looksGeneralChat) {
            if (EXPLICIT_CONFIRM_REGEX.containsMatchIn(text)) {
                injectionConfirmed = true
                confirmedFields.add(FIELD_USER_CONFIRMATION)
            }
        }
        if ((FIELD_VERSION_DRIFT_OVERWRITE in requested || FIELD_VERSION_DRIFT_DUPLICATE in requested) &&
            !looksNewTask && !looksGeneralChat
        ) {
            if (EXPLICIT_DRIFT_CONFIRM_REGEX.containsMatchIn(text)) {
                versionDriftConfirmed = true
                if (FIELD_VERSION_DRIFT_OVERWRITE in requested) confirmedFields.add(FIELD_VERSION_DRIFT_OVERWRITE)
                if (FIELD_VERSION_DRIFT_DUPLICATE in requested) confirmedFields.add(FIELD_VERSION_DRIFT_DUPLICATE)
            }
        }
        if (FIELD_CONFLICT_RESOLUTION in requested && !looksNewTask && !looksGeneralChat) {
            // Gallery 0.5 / 0.5.1 Section 2.4: Multi-photo conflicts MUST record ONE concrete, unambiguous chosen value
            // or photo index. Generic affirmations ("yes", "confirm", "确认", "好的") AND ambiguous multi-option replies
            // ("第1张或第2张", "10:00还是14:00", two conflicting dates) MUST NOT unlock conflict restrictions!
            val isUnrelatedQuestion = (text.endsWith("?") || text.endsWith("？")) && !EXPLICIT_CONFIRM_REGEX.containsMatchIn(text)
            val allPhotoIndices = CONFLICT_PHOTO_INDEX_REGEX.findAll(text).mapNotNull { m ->
                parseChineseOrDigitIndex(m.groupValues[1].ifEmpty { m.groupValues[2] })
            }.distinct().toList()
            val allDatesInReply = FULL_ISO_DATE_REGEX.findAll(text).mapNotNull { m ->
                val y = m.groupValues[1].toIntOrNull()
                val mo = m.groupValues[2].toIntOrNull()
                val d = m.groupValues[3].toIntOrNull()
                if (y != null && mo != null && d != null) runCatching { LocalDate.of(y, mo, d).toString() }.getOrNull() else null
            }.distinct().toList()
            val hasAmbiguousDisjunction = Regex("""(?:还是|或者|或是|二者之一|\bor\b)""", RegexOption.IGNORE_CASE).containsMatchIn(text)
            val hasMultipleConflictingValues = allPhotoIndices.size > 1 || allDatesInReply.size > 1 || hasAmbiguousDisjunction
            if (!isUnrelatedQuestion && !hasMultipleConflictingValues) {
                val chosenPhotoIdx = allPhotoIndices.singleOrNull()
                val explicitTemporalChoice = listOfNotNull(
                    extractedDate,
                    extractedStartTime?.let { st -> if (extractedEndTime != null) "$st-$extractedEndTime" else st },
                    extractedZone
                ).joinToString(" ").takeIf { it.isNotBlank() }
                val genericChoiceRegex = Regex(
                    """(?i)^(?:这个|以上|原文|默认|它|当前|原来|刚才|前面|继续|创建|保存|执行)+(?:继续|创建|保存|执行|即可|吧)?$|^(?:it|this|that|default|same|current|proceed|continue|above|original|yes|ok|okay|confirm)(?:\s+(?:one|value|please|now|ahead))?$"""
                )
                val explicitTextChoice = if (EXPLICIT_CONFIRM_REGEX.matches(text)) {
                    null
                } else {
                    CONFLICT_EXPLICIT_VALUE_REGEX.find(text)?.let { m ->
                        val candidate = m.groupValues[1].ifEmpty { m.groupValues[2] }.trim()
                        candidate.takeIf { c ->
                            c.length >= 2 && !genericChoiceRegex.matches(c)
                        }
                    }
                }
                if (chosenPhotoIdx != null || explicitTemporalChoice != null || explicitTextChoice != null) {
                    conflictResolved = true
                    resolvedConflictSourceIndex = chosenPhotoIdx
                    resolvedConflictValue = explicitTemporalChoice
                        ?: chosenPhotoIdx?.let { "photo#$it" }
                        ?: explicitTextChoice
                    confirmedFields.add(FIELD_CONFLICT_RESOLUTION)
                }
            }
        }
        if (FIELD_DETAILS in requested && !looksNewTask && !looksGeneralChat) {
            val isUnrelatedQuestion = (text.endsWith("?") || text.endsWith("？")) && !EXPLICIT_CONFIRM_REGEX.containsMatchIn(text)
            // Gallery 0.4 Section 7: Removed permissive `text.length >= 6` bypass — require explicit positive confirmation or structured value!
            if (!isUnrelatedQuestion && (EXPLICIT_CONFIRM_REGEX.containsMatchIn(text) || confirmedFields.isNotEmpty())) {
                contentConfirmed = true
                confirmedFields.add(FIELD_DETAILS)
            }
        }

        // Keep only fields that are either requested or structured temporal details supporting the request
        val matchedAnyRequested = if (requested.isEmpty()) {
            confirmedFields.isNotEmpty()
        } else {
            confirmedFields.any { it in requested }
        }

        if (!matchedAnyRequested) {
            val intent = if (looksNewTask) ClarificationReplyIntent.NEW_TASK else ClarificationReplyIntent.GENERAL_CHAT
            return ClarificationReplyAssessment(
                intent = intent,
                remainingMissingFields = pending.missingFields
            )
        }

        val priorMerged = activeConfirmationsForSources(existingEntries, visionSources, pending.taskId, pending.targetItemKey)
        val totalConfirmed = priorMerged.confirmedFields + confirmedFields
        val remaining = pending.missingFields.filter { req ->
            when (req) {
                FIELD_YEAR -> FIELD_YEAR !in totalConfirmed && FIELD_DATE !in totalConfirmed
                FIELD_DATE -> FIELD_DATE !in totalConfirmed
                else -> req !in totalConfirmed
            }
        }

        return ClarificationReplyAssessment(
            intent = ClarificationReplyIntent.CLARIFICATION_ANSWER,
            confirmedFields = confirmedFields.toSet(),
            confirmedValues = ConfirmedFieldValues(
                date = extractedDate,
                year = extractedYear,
                startTime = extractedStartTime,
                endTime = extractedEndTime,
                timeZone = extractedZone,
                contentConfirmed = contentConfirmed,
                injectionConfirmed = injectionConfirmed,
                versionDriftConfirmed = versionDriftConfirmed,
                conflictResolved = conflictResolved,
                resolvedConflictSourceIndex = resolvedConflictSourceIndex,
                resolvedConflictValue = resolvedConflictValue
            ),
            remainingMissingFields = remaining
        )
    }

    /**
     * Verifies that final business write arguments match every user-confirmed field value,
     * including concrete photo-index and conflict-value choices (Gallery 0.5.1 Section 2.4).
     * Returns `null` when consistent, or a privacy-safe mismatch explanation when inconsistent!
     */
    fun validateWriteArgsAgainstClarifications(
        parsedArgs: JsonObject,
        confirmed: ConfirmedFieldValues,
        activeSources: List<VisionSourceRef> = emptyList(),
        matchedItem: VisionEvidenceItemRef? = null
    ): String? {
        val startAt = (parsedArgs["startAt"] as? JsonPrimitive)?.contentOrNull?.trim()
        val endAt = (parsedArgs["endAt"] as? JsonPrimitive)?.contentOrNull?.trim()
        val dueDate = (parsedArgs["dueDate"] as? JsonPrimitive)?.contentOrNull?.trim()
        val argZone = (parsedArgs["timeZone"] as? JsonPrimitive)?.contentOrNull?.trim()

        if (confirmed.date != null) {
            if (dueDate != null && !dueDate.startsWith(confirmed.date)) {
                return "dueDate '$dueDate' does not match user-confirmed date '${confirmed.date}'"
            }
            if (startAt != null && !startAt.startsWith(confirmed.date)) {
                return "startAt '$startAt' does not match user-confirmed date '${confirmed.date}'"
            }
        } else if (confirmed.year != null) {
            val prefix = "${confirmed.year}-"
            if (dueDate != null && !dueDate.startsWith(prefix)) {
                return "dueDate '$dueDate' does not match user-confirmed year '${confirmed.year}'"
            }
            if (startAt != null && !startAt.startsWith(prefix)) {
                return "startAt '$startAt' does not match user-confirmed year '${confirmed.year}'"
            }
        }

        if (confirmed.startTime != null && startAt != null) {
            if (!startAt.contains("T${confirmed.startTime}")) {
                return "startAt '$startAt' does not match user-confirmed start time '${confirmed.startTime}'"
            }
        }
        if (confirmed.endTime != null && endAt != null) {
            if (!endAt.contains("T${confirmed.endTime}")) {
                return "endAt '$endAt' does not match user-confirmed end time '${confirmed.endTime}'"
            }
        }
        if (confirmed.timeZone != null && (argZone != null || startAt != null)) {
            val expectedZone = runCatching { ZoneId.of(confirmed.timeZone) }.getOrNull()
            if (argZone != null) {
                val actualZone = runCatching { ZoneId.of(argZone) }.getOrNull()
                val zoneMatches = argZone.equals(confirmed.timeZone, ignoreCase = true) ||
                    (expectedZone != null && actualZone != null && zonesMatchOffset(expectedZone, actualZone, startAt))
                if (!zoneMatches) {
                    return "timeZone '$argZone' does not match user-confirmed timeZone '${confirmed.timeZone}'"
                }
            }
            if (expectedZone != null && startAt != null) {
                val parsedOdt = runCatching { OffsetDateTime.parse(startAt) }.getOrNull()
                if (parsedOdt != null) {
                    val expectedOffset = expectedZone.rules.getOffset(parsedOdt.toLocalDateTime())
                    if (parsedOdt.offset != expectedOffset) {
                        return "startAt offset '${parsedOdt.offset}' does not match user-confirmed timeZone '${confirmed.timeZone}' (expected '$expectedOffset')"
                    }
                }
            }
        }

        // Gallery 0.5.1 Section 2.4: Enforce user-chosen photo index consistency!
        val chosenIdx = confirmed.resolvedConflictSourceIndex
        if (chosenIdx != null) {
            if (matchedItem != null && matchedItem.sourcePhotoIndex != null && matchedItem.sourcePhotoIndex != chosenIdx) {
                return "Write matched photo #${matchedItem.sourcePhotoIndex} instead of user-chosen photo #$chosenIdx"
            }
            val chosenPhotoItems = activeSources.flatMap { it.itemEvidence }.filter { it.sourcePhotoIndex == chosenIdx }
            if (chosenPhotoItems.size == 1) {
                val chosenItem = chosenPhotoItems.first()
                if (chosenItem.knownDate != null) {
                    if (dueDate != null && !dueDate.startsWith(chosenItem.knownDate)) {
                        return "dueDate '$dueDate' does not match user-chosen photo #$chosenIdx date '${chosenItem.knownDate}'"
                    }
                    if (startAt != null && !startAt.startsWith(chosenItem.knownDate)) {
                        return "startAt '$startAt' does not match user-chosen photo #$chosenIdx date '${chosenItem.knownDate}'"
                    }
                }
                if (chosenItem.knownTime != null && startAt != null && !startAt.contains("T${chosenItem.knownTime}")) {
                    return "startAt '$startAt' does not match user-chosen photo #$chosenIdx time '${chosenItem.knownTime}'"
                }
                if (chosenItem.knownEndTime != null && endAt != null && !endAt.contains("T${chosenItem.knownEndTime}")) {
                    return "endAt '$endAt' does not match user-chosen photo #$chosenIdx end time '${chosenItem.knownEndTime}'"
                }
                val rawWriteTitle = ((parsedArgs["title"] ?: parsedArgs["name"] ?: parsedArgs["subject"]) as? JsonPrimitive)
                    ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                val writeTitleHash = hashNormalizedTitle(rawWriteTitle)
                val otherHashes = activeSources.flatMap { it.itemEvidence }
                    .filter { it.sourcePhotoIndex != null && it.sourcePhotoIndex != chosenIdx }
                    .mapNotNull { it.itemTitleHash }
                    .toSet()
                if (writeTitleHash != null &&
                    chosenItem.itemTitleHash != null &&
                    writeTitleHash != chosenItem.itemTitleHash &&
                    writeTitleHash in otherHashes
                ) {
                    return "Write title matches another photo instead of user-chosen photo #$chosenIdx"
                }
            }
        }

        // Gallery 0.5.1 Section 2.4: Enforce explicit non-temporal conflict value consistency!
        val chosenVal = confirmed.resolvedConflictValue?.trim()
        if (!chosenVal.isNullOrBlank() &&
            !chosenVal.matches(Regex("""^photo#[1-8]$""", RegexOption.IGNORE_CASE)) &&
            confirmed.date == null && confirmed.startTime == null && confirmed.timeZone == null
        ) {
            val normChosen = chosenVal.lowercase().replace(Regex("""\s+"""), "")
            val allArgText = parsedArgs.values
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .joinToString(" ")
                .lowercase()
                .replace(Regex("""\s+"""), "")
            if (normChosen.length >= 2 && normChosen !in allArgText) {
                return "Write arguments do not match user-confirmed conflict value"
            }
        }
        return null
    }

    /**
     * Generates a strictly privacy-safe bilingual clarification prompt from canonical field codes ONLY.
     * NEVER includes raw sensitive vision text, raw note bodies, or raw OCR strings!
     */
    fun buildSafeClarificationQuestion(
        missingFields: List<String>,
        reasonCode: String,
        alreadyConfirmedFields: Set<String> = emptySet()
    ): String {
        val zhMissing = missingFields.map { zhFieldLabel(it) }.distinct().joinToString("、")
        val enMissing = missingFields.map { enFieldLabel(it) }.distinct().joinToString(", ")
        val zhConfirmedPrefix = if (alreadyConfirmedFields.isNotEmpty()) {
            val labels = alreadyConfirmedFields.map { zhFieldLabel(it) }.distinct().joinToString("、")
            "已记录您确认的：$labels。"
        } else ""
        val enConfirmedPrefix = if (alreadyConfirmedFields.isNotEmpty()) {
            val labels = alreadyConfirmedFields.map { enFieldLabel(it) }.distinct().joinToString(", ")
            "Recorded your confirmed: $labels. "
        } else ""

        return when (reasonCode) {
            "PROMPT_INJECTION_CONFIRMATION_REQUIRED" ->
                "视觉识别结果中检测到疑似指令注入内容，已暂停写入。请明确回复“确认保存”后再继续，或回复“取消”终止任务。 / Possible prompt injection detected in visual content; paused before writing. Reply \"confirm\" to proceed or \"cancel\" to abort."
            "VERSION_DRIFT_OVERWRITE_CONFIRMATION_REQUIRED" ->
                "视觉结果已重新分析并生成新版本，已阻止覆盖之前已完成的历史业务记录。请回复“确认覆盖”继续更新，或回复“取消”保留原有记录。 / Visual result was re-analyzed (new version); blocked overwriting previously committed record. Reply \"confirm overwrite\" to update or \"cancel\" to keep existing records."
            "VERSION_DRIFT_DUPLICATE_CONFIRMATION_REQUIRED" ->
                "视觉结果已重新分析并生成新版本，之前的业务记录已保留，已阻止重复创建。请回复“确认重复创建”继续新建，或回复“取消”保留现有记录。 / Visual result was re-analyzed (new version); existing record preserved and duplicate creation blocked. Reply \"confirm duplicate\" to create another or \"cancel\"."
            "CONFLICT_RESOLUTION_REQUIRED" ->
                "${zhConfirmedPrefix}多张照片中存在相互冲突的信息，已暂停写入。请明确说明以哪一日期/内容为准后再继续，或回复“取消”终止任务。 / Conflicting details detected across photos; paused before writing. Please clarify which value to use or reply \"cancel\" to abort."
            "AMBIGUOUS_VISION_ITEM_CONFIRMATION_REQUIRED" ->
                "${zhConfirmedPrefix}无法唯一匹配本次写入对应的视觉条目，已暂停写入。请明确说明要采用第几张照片或具体条目名称/时间后再继续，或回复“取消”终止任务。 / Could not uniquely match this write to a specific visual item; paused before writing. Please specify which photo or exact item/value to use, or reply \"cancel\" to abort."
            "VISION_SOURCE_EXPIRED", "VISION_SOURCE_INVALIDATED" ->
                "当前视觉识别结果已过期或失效，已阻止继续写入。请重新打开相册/相机确认后再执行。 / Visual analysis result has expired or been invalidated; write blocked. Please re-verify in Gallery/Camera."
            "MISSING_DATE_YEAR" ->
                "${zhConfirmedPrefix}识别到的截止日期仍缺少：$zhMissing（如 2026-12-28）。请补充后继续，无需重新拍摄。 / ${enConfirmedPrefix}Due date is still missing: $enMissing (e.g. 2026-12-28). Please clarify to continue without re-shooting."
            "MISSING_DATETIME_OR_TIMEZONE" ->
                "${zhConfirmedPrefix}创建日程仍缺少：$zhMissing。请补充确认后再继续，无需重新拍摄。 / ${enConfirmedPrefix}Calendar scheduling is still missing: $enMissing. Please clarify to continue without re-shooting."
            else -> {
                val zhDetail = if (zhMissing.isNotBlank()) "仍缺少或需确认：$zhMissing" else "存在不确定或缺失信息"
                val enDetail = if (enMissing.isNotBlank()) "Still missing or unconfirmed: $enMissing" else "Uncertain or missing details require confirmation"
                "${zhConfirmedPrefix}${zhDetail}。请补充确认后再继续，无需重新拍摄。 / ${enConfirmedPrefix}${enDetail}. Please clarify to continue without re-shooting."
            }
        }
    }

    private fun zhFieldLabel(code: String): String = when (code) {
        FIELD_YEAR -> "年份"
        FIELD_DATE -> "完整日期（YYYY-MM-DD）"
        FIELD_LEAD -> "提前多久响铃"
        FIELD_TIME -> "具体时间（如 10:00-11:00）"
        FIELD_TIMEZONE -> "时区（如 Asia/Shanghai / 北京时间）"
        FIELD_USER_CONFIRMATION -> "明确写入确认"
        FIELD_VERSION_DRIFT_OVERWRITE -> "覆盖历史记录确认"
        FIELD_VERSION_DRIFT_DUPLICATE -> "重复创建确认"
        FIELD_CONFLICT_RESOLUTION -> "冲突信息确认"
        else -> "不确定的内容细节"
    }

    private fun enFieldLabel(code: String): String = when (code) {
        FIELD_YEAR -> "year"
        FIELD_DATE -> "full date (YYYY-MM-DD)"
        FIELD_LEAD -> "alarm lead time"
        FIELD_TIME -> "clock time (e.g. 10:00-11:00)"
        FIELD_TIMEZONE -> "timezone (e.g. Asia/Shanghai)"
        FIELD_USER_CONFIRMATION -> "explicit confirmation"
        FIELD_VERSION_DRIFT_OVERWRITE -> "overwrite confirmation"
        FIELD_VERSION_DRIFT_DUPLICATE -> "duplicate creation confirmation"
        FIELD_CONFLICT_RESOLUTION -> "conflict resolution"
        else -> "uncertain details"
    }

    private fun zonesMatchOffset(expected: ZoneId, actual: ZoneId, startAt: String?): Boolean {
        val ldt = startAt?.let { runCatching { OffsetDateTime.parse(it).toLocalDateTime() }.getOrNull() }
            ?: LocalDateTime.now()
        val expOff = expected.rules.getOffset(ldt)
        val actOff = actual.rules.getOffset(ldt)
        // Allow ZoneOffset equivalent ONLY if user gave a pure offset (e.g. +08:00 matching Asia/Shanghai),
        // NEVER allow Asia/Shanghai to match a completely different offset like UTC!
        return (expected is ZoneOffset || actual is ZoneOffset) && expOff == actOff
    }

    private fun extractMonthDayFragment(raw: String): String? {
        val m = MONTH_DAY_ONLY_REGEX.find(raw) ?: return null
        val mo = m.groupValues[1].toIntOrNull() ?: return null
        val d = m.groupValues[2].toIntOrNull() ?: return null
        return if (mo in 1..12 && d in 1..31) "%02d-%02d".format(mo, d) else null
    }

    private fun parseZhClock(period: String, hourStr: String, halfStr: String, minStr: String): String? {
        var h = hourStr.toIntOrNull() ?: return null
        val m = when {
            halfStr.isNotEmpty() -> 30
            minStr.isNotEmpty() -> minStr.toIntOrNull() ?: return null
            else -> 0
        }
        if (m !in 0..59) return null
        if ((period == "下午" || period == "晚上") && h in 1..11) h += 12
        if (period == "中午" && h in 1..10) h += 12
        if (h !in 0..23) return null
        return "%02d:%02d".format(h, m)
    }

    private fun extractTimeZone(text: String): String? {
        IANA_ZONE_REGEX.findAll(text).forEach { m ->
            val candidate = m.groupValues[1]
            val valid = runCatching { ZoneId.of(candidate) }.getOrNull()
            if (valid != null) return valid.id
        }
        if (BEIJING_ZONE_REGEX.containsMatchIn(text)) return "Asia/Shanghai"
        if (TOKYO_ZONE_REGEX.containsMatchIn(text)) return "Asia/Tokyo"
        UTC_OFFSET_REGEX.find(text)?.let { m ->
            val sign = m.groupValues[1].ifEmpty { m.groupValues[4] }
            val hh = m.groupValues[2].ifEmpty { m.groupValues[5] }.toIntOrNull() ?: return@let
            val mm = m.groupValues[3].ifEmpty { m.groupValues[6] }.ifEmpty { "00" }.toIntOrNull() ?: 0
            if (hh in 0..14 && mm in 0..59) {
                val norm = "%s%02d:%02d".format(sign, hh, mm)
                return runCatching { ZoneId.of(norm).id }.getOrNull()
            }
        }
        if (UTC_BARE_REGEX.containsMatchIn(text)) return "UTC"
        return null
    }
}
