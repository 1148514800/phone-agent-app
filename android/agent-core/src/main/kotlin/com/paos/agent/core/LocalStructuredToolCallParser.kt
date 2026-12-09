package com.paos.agent.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

sealed class ParsedLocalModelOutput {
    data class PlainText(val text: String) : ParsedLocalModelOutput()
    data class ToolCall(val spec: ToolCallSpec) : ParsedLocalModelOutput()
    data class InvalidToolCall(val reasonCode: String, val safeMessage: String) : ParsedLocalModelOutput()
}

/**
 * Strict structured JSON tool-calling protocol & parser for on-device LLMs that lack native
 * OpenAI-style `tool_calls` wire frames (Phase 3.7 Section 6 & Section 9).
 *
 * Security invariants:
 * - NEVER treats arbitrary natural-language text as executable commands.
 * - Requires a single well-formed JSON object `{"tool_call":{"name":"...","arguments":{...}}}`
 *   (optionally wrapped in a single ```json ... ``` fence).
 * - Rejects missing/non-object `arguments` (never auto-fills `{}`).
 * - Rejects any tool `name` not explicitly registered in the current run's authorized `ModelToolDefinition`s.
 * - Parsed [ToolCallSpec] STILL passes through full `AgentRuntime` -> `ToolRegistry` -> `JsonSchemaValidator`
 *   -> `SecureToolExecutor` -> `PhoneGateway` security pipeline!
 */
object LocalStructuredToolCallParser {
    private val json = Json { ignoreUnknownKeys = false; isLenient = false }

    /**
     * Builds a concise, token-efficient system instruction appendix describing ONLY the
     * currently authorized tools so compact 0.5B–2B models reliably emit valid JSON tool calls.
     */
    fun buildToolPromptAppendix(tools: List<ModelToolDefinition>): String {
        if (tools.isEmpty()) return ""
        return buildString {
            appendLine()
            appendLine("[LOCAL_TOOL_CALL_PROTOCOL]")
            appendLine("You have access to the following authorized local tools:")
            for (tool in tools) {
                val propsObj = tool.parametersSchema["properties"] as? JsonObject
                val req = (tool.parametersSchema["required"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty().toSet()
                append("- ")
                append(tool.name)
                append(": ")
                append(tool.description.take(100))
                if (propsObj != null && propsObj.isNotEmpty()) {
                    append(" | args: ")
                    append(
                        propsObj.entries.sortedBy { it.key }.joinToString(", ") { (key, schemaEl) ->
                            val propObj = schemaEl as? JsonObject
                            val typeStr = (propObj?.get("type") as? JsonPrimitive)?.content ?: "any"
                            val enumVals = (propObj?.get("enum") as? kotlinx.serialization.json.JsonArray)
                                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                            val typeHint = if (!enumVals.isNullOrEmpty()) {
                                enumVals.joinToString("|", prefix = "\"", postfix = "\"")
                            } else {
                                typeStr
                            }
                            if (key in req) "$key(required:$typeHint)" else "$key($typeHint)"
                        }
                    )
                }
                appendLine()
            }
            appendLine("If the user asks to view/query/list/search their todos, notes, or calendar events, you MUST call the matching tool by outputting ONLY this exact JSON object (no extra text before or after):")
            appendLine("""{"tool_call":{"name":"<exact_tool_name>","arguments":{...}}}""")
            val exampleTool = tools.firstOrNull { it.name.contains("todo_list") }
                ?: tools.firstOrNull { it.name.contains("notes_list") }
                ?: tools.first()
            appendLine("""Example: {"tool_call":{"name":"${exampleTool.name}","arguments":{}}}""")
            appendLine("Rules:")
            appendLine("- Only include required arguments or optional arguments whose exact type/enum matches the schema; omit unnecessary optional arguments.")
            appendLine("1. Use ONLY an exact tool name listed above.")
            appendLine("2. Always include an \"arguments\" JSON object (use {} only if no arguments are needed).")
            appendLine("3. After receiving tool results, answer the user directly in plain natural language (do NOT repeat the JSON).")
            appendLine("4. If no tool is needed, reply directly in natural language.")
            append("[/LOCAL_TOOL_CALL_PROTOCOL]")
        }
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

        // Unwrap a single markdown fenced block if the entire output is a code fence
        val candidateJson = unwrapSingleFenceIfPresent(trimmed)
        if (!candidateJson.startsWith("{")) {
            // Also check if a small model appended a single {"tool_call":...} block inside a short fence
            val fencedBlock = extractSingleToolCallJsonBlock(trimmed)
                ?: return ParsedLocalModelOutput.PlainText(trimmed)
            return parseToolCallJson(fencedBlock, allowedTools)
        }

        // Only treat as tool-call JSON if it actually contains the "tool_call" key (ordinary JSON answers stay text)
        if (!candidateJson.contains("\"tool_call\"")) {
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

        val allowedNames = allowedTools.map { it.name }.toSet()
        if (name !in allowedNames) {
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

    private fun unwrapSingleFenceIfPresent(text: String): String {
        if (!text.startsWith("```")) return text
        val lines = text.lines()
        if (lines.size < 3 || !lines.last().trim().startsWith("```")) return text
        return lines.subList(1, lines.size - 1).joinToString("\n").trim()
    }

    private fun extractSingleToolCallJsonBlock(text: String): String? {
        val fenceRegex = Regex("""```(?:json)?\s*(\{[\s\S]*?"tool_call"[\s\S]*?\})\s*```""", RegexOption.IGNORE_CASE)
        val matches = fenceRegex.findAll(text).toList()
        if (matches.size == 1) return matches.first().groupValues[1].trim()
        return null
    }
}
