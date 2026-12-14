package com.paos.agent.core

import com.paos.protocol.sha256Utf8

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
        private const val MAX_ALIAS_LEN = 64

        fun fromAuthorizedTools(tools: List<AgentCallableTool>): ToolRegistry {
            val sorted = tools.sortedWith(
                compareBy<AgentCallableTool> { it.trustRef.grantScopeKey }.thenBy { it.aapToolName }
            )

            val bases = sorted.map { baseAliasFor(it.aapToolName) }
            val counts = bases.groupingBy { it }.eachCount()
            val aliases = LinkedHashMap<String, RegisteredModelTool>(sorted.size)
            sorted.forEachIndexed { index, tool ->
                val scope = tool.trustRef.grantScopeKey
                val name = tool.aapToolName
                // Duplicate definitions for the same live identity cannot be routed unambiguously.
                fun sameTarget(other: AgentCallableTool?) =
                    other?.aapToolName == name && other.trustRef.grantScopeKey == scope
                if (sameTarget(sorted.getOrNull(index - 1)) || sameTarget(sorted.getOrNull(index + 1))) {
                    return@forEachIndexed
                }
                val base = bases[index]
                var alias = base
                if (counts[base] != 1) {
                    val hash = sha256Utf8("$scope|$name").take(6)
                    // Reserve all natural aliases. A truncated hash may also collide with another suffix.
                    var attempt = 0
                    do {
                        val suffix = if (attempt == 0) "_$hash" else "_${hash}_$attempt"
                        alias = base.take(MAX_ALIAS_LEN - suffix.length).trimEnd('_') + suffix
                        attempt++
                    } while (alias in counts || alias in aliases)
                }
                aliases[alias] = RegisteredModelTool(alias, tool)
            }
            return ToolRegistry(aliases.values.toList(), aliases)
        }

        internal fun baseAliasFor(aapToolName: String): String = buildString {
            for (ch in aapToolName) {
                when (ch) {
                    in 'a'..'z', in 'A'..'Z', in '0'..'9', '-' -> append(ch)
                    '.' -> append("__")
                    else -> append('_')
                }
            }
        }.trim('_').ifEmpty { "tool" }.take(MAX_ALIAS_LEN)
    }
}
