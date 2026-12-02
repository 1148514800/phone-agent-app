package com.paos.agent.core

import java.security.MessageDigest

data class RegisteredModelTool(
    val modelAlias: String,
    val tool: AgentCallableTool
) {
    fun toModelDefinition(): ModelToolDefinition = ModelToolDefinition(
        name = modelAlias,
        description = "[${tool.trustRef.deviceName} / ${tool.trustRef.appName} / ${tool.aapToolName}] ${tool.description}",
        parametersSchema = tool.inputSchema
    )
}

/**
 * Deterministic, collision-free mapping between AAP tools and model-safe function aliases.
 *
 * Security rule:
 * - Aliases strictly conform to `^[a-zA-Z0-9_-]{1,64}$`.
 * - Routing NEVER parses or trusts raw strings returned by the model; every model tool call
 *   MUST resolve via exact lookup in this immutable run-scoped registry.
 */
class ToolRegistry private constructor(
    val registeredTools: List<RegisteredModelTool>,
    private val byAlias: Map<String, RegisteredModelTool>
) {
    fun toModelDefinitions(): List<ModelToolDefinition> =
        registeredTools.map { it.toModelDefinition() }

    fun resolveByAlias(alias: String): RegisteredModelTool? = byAlias[alias]

    companion object {
        private val NON_ALIAS_CHARS = Regex("[^a-zA-Z0-9_-]")
        private const val MAX_ALIAS_LEN = 64

        fun fromAuthorizedTools(tools: List<AgentCallableTool>): ToolRegistry {
            val sorted = tools.sortedWith(
                compareBy<AgentCallableTool> { it.trustRef.grantScopeKey }.thenBy { it.aapToolName }
            )

            // Compute base aliases and detect any collision deterministically
            val baseAliases = sorted.map { baseAliasFor(it.aapToolName) }
            val counts = baseAliases.groupingBy { it }.eachCount()

            val entries = mutableListOf<RegisteredModelTool>()
            val map = LinkedHashMap<String, RegisteredModelTool>()

            sorted.forEachIndexed { idx, tool ->
                val base = baseAliases[idx]
                val finalAlias = if ((counts[base] ?: 0) == 1 && base !in map) {
                    base
                } else {
                    disambiguatedAlias(base, tool.trustRef.grantScopeKey, tool.aapToolName)
                }
                val reg = RegisteredModelTool(modelAlias = finalAlias, tool = tool)
                entries.add(reg)
                map[finalAlias] = reg
            }

            return ToolRegistry(entries.toList(), map)
        }

        internal fun baseAliasFor(aapToolName: String): String {
            val replaced = aapToolName
                .replace(".", "__")
                .replace(NON_ALIAS_CHARS, "_")
                .trim('_')
                .ifEmpty { "tool" }
            return replaced.take(MAX_ALIAS_LEN)
        }

        private fun disambiguatedAlias(base: String, grantScopeKey: String, aapToolName: String): String {
            val suffix = sha256Prefix("$grantScopeKey|$aapToolName", 6)
            val prefix = base.take(MAX_ALIAS_LEN - 7).trimEnd('_')
            return "${prefix}_$suffix"
        }

        private fun sha256Prefix(input: String, hexChars: Int): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(hexChars)
        }
    }
}
