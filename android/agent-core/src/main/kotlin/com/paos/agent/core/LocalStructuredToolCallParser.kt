package com.paos.agent.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.util.UUID

sealed class ParsedLocalModelOutput {
    data class PlainText(val text: String) : ParsedLocalModelOutput()
    data class ToolCall(val spec: ToolCallSpec) : ParsedLocalModelOutput()
    data class InvalidToolCall(val reasonCode: String, val safeMessage: String) : ParsedLocalModelOutput()
}

/**
 * Strict structured JSON tool-calling protocol & parser for on-device LLMs that lack native
 * OpenAI-style `tool_calls` wire frames (Phase 3.7 & Phase 3.7.1 Section 8).
 *
 * Security invariants:
 * - NEVER treats arbitrary natural-language text as executable commands.
 * - Requires a single well-formed JSON object `{"tool_call":{"name":"...","arguments":{...}}}`
 *   (optionally wrapped in a single ```json ... ``` fence).
 * - Rejects missing/non-object `arguments` (never auto-fills `{}`).
 * - Rejects any tool `name` not explicitly registered in the current run's authorized `ModelToolDefinition`s.
 * - Candidate filtering ONLY narrows within the already-authorized list (NEVER expands permissions!).
 * - Parsed [ToolCallSpec] STILL passes through full `AgentRuntime` -> `ToolRegistry` -> `JsonSchemaValidator`
 *   -> `SecureToolExecutor` -> `PhoneGateway` security pipeline!
 */
object LocalStructuredToolCallParser {
    private val json = Json { ignoreUnknownKeys = false; isLenient = false }
    private val domainWord = Regex("[a-z0-9_-]+")

    /**
     * Narrows candidate tools offered in the compact on-device prompt appendix based on the
     * user's query domain, reducing prompt bloat and argument confusion for 0.5B–2B models.
     *
     * Security invariant: returned list is ALWAYS a subset of [authorizedTools].
     */
    fun selectCandidateTools(
        userMessage: String,
        authorizedTools: List<ModelToolDefinition>
    ): List<ModelToolDefinition> {
        if (authorizedTools.isEmpty()) return emptyList()
        val lower = userMessage.lowercase()
        val wantNotes = listOf("笔记", "备忘", "便签", "note", "notes", "memo").any { lower.contains(it) }
        val wantTodo = listOf("待办", "任务", "清单", "todo", "todos", "to-do", "task").any { lower.contains(it) }
        val wantCalendar = listOf("日程", "日历", "行程", "会议", "什么安排", "哪些安排", "有什么安排", "有哪些安排", "calendar", "schedule", "event", "meeting").any { lower.contains(it) }

        val wantAlarm = com.paos.agent.core.autonomous.BusinessOutcomes.isAlarmRequest(lower)
        val activeDomains = listOf(wantNotes, wantTodo, wantCalendar, wantAlarm).count { it }
        if (activeDomains == 0) {
            // Avoid distracting small 0.5B–2B local models with tool schemas on pure inline-text
            // summarization/translation/rewrite prompts that reference zero APP domains.
            val isInlineTextTask = listOf("这段文字", "以下文字", "下面这段", "这段话", "这句话", "this text", "following text", "this sentence")
                .any { lower.contains(it) } &&
                listOf("总结", "概括", "提炼", "翻译", "改写", "润色", "summarize", "summary", "translate", "rewrite", "paraphrase")
                    .any { lower.contains(it) }
            if (isInlineTextTask) return emptyList()
            return authorizedTools
        }
        if (authorizedTools.size <= 2) return authorizedTools

        // A known domain must not hide another explicitly named app in a mixed request.
        // Use whole namespace words and localized schema titles, never free-form descriptions.
        val words = domainWord.findAll(lower).map { it.value }.toHashSet()
        fun mentioned(name: String): Boolean = name.length in 3..64 && (name in words || "${name}s" in words)
        val filtered = authorizedTools.filter { tool ->
            val n = tool.name.lowercase()
            (wantNotes && n.contains("note")) ||
                (wantAlarm && n.contains("alarm")) ||
                (wantTodo && n.contains("todo")) ||
                (wantCalendar && (n.contains("calendar") || n.contains("event"))) ||
                mentioned(n.substringBefore("__", "")) ||
                (tool.parametersSchema["title"] as? JsonPrimitive)?.content?.split('/')?.any {
                    val label = it.trim().lowercase()
                    mentioned(label) || (label.length in 2..32 && label.all { ch -> ch in '一'..'鿿' } && label in lower)
                } == true
        }
        return if (filtered.isNotEmpty()) filtered else authorizedTools
    }

    /**
     * Builds a concise, schema-accurate system instruction appendix describing ONLY the
     * offered authorized tools, including explicit parameter types, enums, regex/ISO date formats,
     * and compact valid examples derived from the actual schemas.
     */
    fun buildToolPromptAppendix(
        tools: List<ModelToolDefinition>,
        currentDateTimeHint: String? = null
    ): String {
        if (tools.isEmpty()) return ""
        val nowLocal = java.time.ZonedDateTime.now()
        val extractedDate = extractIsoDate(currentDateTimeHint) ?: nowLocal.toLocalDate().toString()
        val extractedOffset = extractUtcOffset(currentDateTimeHint) ?: nowLocal.offset.id.let { if (it == "Z") "+00:00" else it }

        return buildString {
            appendLine("[LOCAL_TOOL_CALL_PROTOCOL]")
            appendLine("Authorized read-only tools:")
            for (tool in tools) {
                val propsObj = tool.parametersSchema["properties"] as? JsonObject
                val req = (tool.parametersSchema["required"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty().toSet()
                append("- ")
                append(tool.name)
                append(": ")
                append(tool.description.take(96))
                if (propsObj != null && propsObj.isNotEmpty()) {
                    append(" | params: ")
                    append(
                        propsObj.entries.sortedBy { it.key }.joinToString(", ") { (key, schemaEl) ->
                            val propObj = schemaEl as? JsonObject
                            val typeStr = (propObj?.get("type") as? JsonPrimitive)?.content ?: "any"
                            val enumVals = (propObj?.get("enum") as? JsonArray)
                                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                            val pattern = (propObj?.get("pattern") as? JsonPrimitive)?.content
                            val formatHint = when {
                                !enumVals.isNullOrEmpty() -> enumVals.joinToString("|", prefix = "\"", postfix = "\"")
                                pattern == "^\\d{4}-\\d{2}-\\d{2}$" -> "string YYYY-MM-DD"
                                key == "rangeStart" || key == "rangeEnd" -> "ISO-8601 e.g. ${extractedDate}T00:00:00$extractedOffset"
                                else -> typeStr
                            }
                            if (key in req) "$key[REQUIRED:$formatHint]" else "$key[optional:$formatHint]"
                        }
                    )
                }
                appendLine()
            }
            appendLine("To call a tool, output ONLY a single valid JSON object (no prose before/after):")
            appendLine("""{"tool_call":{"name":"<exact_tool_name>","arguments":{...}}}""")

            // Schema-derived valid format examples (strictly generated from offered tools' schemas!)
            val examples = buildSchemaDerivedExamples(tools, extractedDate, extractedOffset)
            if (examples.isNotEmpty()) {
                appendLine("Valid format examples:")
                for (ex in examples) {
                    appendLine(ex)
                }
            }
            appendLine("Strict rules:")
            appendLine("1. Use ONLY an exact tool name listed above.")
            appendLine("2. Always include \"arguments\" as a JSON object; omit optional fields you do not need (e.g. do NOT put 'today' or timestamps into YYYY-MM-DD fields; omit optional dueDate to list all/pending todos).")
            appendLine("3. For ISO-8601 rangeStart/rangeEnd, always include date, time, and UTC offset (e.g. ${extractedDate}T00:00:00$extractedOffset to ${extractedDate}T23:59:59$extractedOffset).")
            appendLine("4. Never invent extra keys not listed in params.")
            appendLine("5. If no tool is needed, reply directly in plain natural language.")
            append("[/LOCAL_TOOL_CALL_PROTOCOL]")
        }
    }

    private fun buildSchemaDerivedExamples(
        tools: List<ModelToolDefinition>,
        isoDate: String,
        utcOffset: String
    ): List<String> {
        val out = mutableListOf<String>()
        for (tool in tools) {
            if (out.size >= 3) break
            val propsObj = tool.parametersSchema["properties"] as? JsonObject ?: continue
            val req = (tool.parametersSchema["required"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty().toSet()
            // Prioritize list/query tools for concise examples
            if (!tool.name.contains("list")) continue
            val sampleArgs = when {
                "rangeStart" in req && "rangeEnd" in req ->
                    """{"rangeStart":"${isoDate}T00:00:00$utcOffset","rangeEnd":"${isoDate}T23:59:59$utcOffset"}"""
                "status" in propsObj ->
                    """{"status":"pending"}"""
                req.isEmpty() ->
                    "{}"
                else -> continue
            }
            out.add("""- {"tool_call":{"name":"${tool.name}","arguments":$sampleArgs}}""")
        }
        return out
    }

    private fun extractIsoDate(hint: String?): String? {
        if (hint.isNullOrBlank()) return null
        return Regex("""(?<!\d)(\d{4}-\d{2}-\d{2})(?!\d)""").find(hint)?.groupValues?.getOrNull(1)
    }

    private fun extractUtcOffset(hint: String?): String? {
        if (hint.isNullOrBlank()) return null
        return Regex("""([+-]\d{2}:\d{2}|Z)(?!\w)""").find(hint)?.groupValues?.getOrNull(1)
    }

    /**
     * Returns true if [bufferedPrefix] could be the start of a structured JSON tool call
     * (used to avoid flashing raw `{"tool_call":...}` JSON into the streaming chat bubble).
     */
    fun looksLikePotentialToolCallPrefix(bufferedPrefix: String): Boolean {
        val t = bufferedPrefix.trimStart()
        if (t.isEmpty()) return true
        return t.startsWith("{") || t.startsWith("```")
    }

    fun parse(rawOutput: String, allowedTools: List<ModelToolDefinition>): ParsedLocalModelOutput {
        val trimmed = rawOutput.trim()
        if (trimmed.isEmpty()) return ParsedLocalModelOutput.PlainText("")

        // Examples embedded in prose and multiple code blocks are answers, never commands.
        val candidateJson = if (trimmed.startsWith("```")) {
            val header = trimmed.substringBefore('\n').trimEnd()
            if (header != "```" && !header.equals("```json", ignoreCase = true) ||
                !trimmed.endsWith("\n```") || trimmed.indexOf("```", 3) != trimmed.length - 3
            ) return ParsedLocalModelOutput.PlainText(trimmed)
            trimmed.substringAfter('\n').dropLast(3).trim()
        } else trimmed
        if (!candidateJson.startsWith("{") || !candidateJson.contains("\"tool_call\"")) {
            return ParsedLocalModelOutput.PlainText(trimmed)
        }
        return parseToolCallJson(candidateJson, allowedTools)
    }

    private fun parseToolCallJson(
        jsonText: String,
        allowedTools: List<ModelToolDefinition>
    ): ParsedLocalModelOutput {
        val root: JsonElement = runCatching { json.parseToJsonElement(jsonText) }.getOrElse {
            return ParsedLocalModelOutput.InvalidToolCall(
                reasonCode = "LOCAL_MALFORMED_TOOL_JSON",
                safeMessage = "On-device model produced malformed tool-call JSON."
            )
        }
        val rootObj = root as? JsonObject ?: return ParsedLocalModelOutput.InvalidToolCall(
            reasonCode = "LOCAL_TOOL_ROOT_NOT_OBJECT",
            safeMessage = "On-device tool call must be a JSON object."
        )
        val tcEl = rootObj["tool_call"] ?: return ParsedLocalModelOutput.PlainText(jsonText)
        val tcObj = tcEl as? JsonObject ?: return ParsedLocalModelOutput.InvalidToolCall(
            reasonCode = "LOCAL_TOOL_CALL_NOT_OBJECT",
            safeMessage = "On-device 'tool_call' field must be a JSON object."
        )
        val namePrim = tcObj["name"] as? JsonPrimitive
        val name = namePrim?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (name.isEmpty()) {
            return ParsedLocalModelOutput.InvalidToolCall(
                reasonCode = "LOCAL_TOOL_NAME_MISSING",
                safeMessage = "On-device tool call is missing a valid tool name."
            )
        }
        val argsEl = tcObj["arguments"]
        val argsObj = argsEl as? JsonObject ?: return ParsedLocalModelOutput.InvalidToolCall(
            reasonCode = "LOCAL_TOOL_ARGUMENTS_INVALID",
            safeMessage = "On-device tool call 'arguments' must be an explicit JSON object."
        )

        if (allowedTools.none { it.name == name }) {
            return ParsedLocalModelOutput.InvalidToolCall(
                reasonCode = "LOCAL_TOOL_NOT_ALLOWED",
                safeMessage = "On-device model requested unregistered or disallowed tool '$name'."
            )
        }

        val argsStr = json.encodeToString(JsonObject.serializer(), argsObj)
        return ParsedLocalModelOutput.ToolCall(
            ToolCallSpec(
                id = "local-tc-${UUID.randomUUID().toString().take(10)}",
                name = name,
                argumentsJson = argsStr
            )
        )
    }
}
