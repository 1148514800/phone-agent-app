package com.paos.phoneagent.proactive

import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.SecureToolExecutor
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect

sealed class PolicyValidationResult {
    data class Allowed(
        val resolvedTools: List<AgentCallableTool>,
        val allowedBindingKeys: Set<String>
    ) : PolicyValidationResult()

    data class NeedsAuthorization(
        val reasonCode: String,
        val detail: String
    ) : PolicyValidationResult()
}

/**
 * Independent security & data-authorization gate for proactive scheduled tasks (Phase 3.5 Section 8).
 *
 * Enforces:
 * 1. Foreground chat permissions NEVER implicitly authorize background tasks.
 * 2. Background tasks ONLY execute local Binder `READ_ONLY` tools bound to exact `TrustedAppIdentity`
 *    and live `toolDefinitionHash`.
 * 3. Background AI tasks require explicit task-level model provider binding (`providerFingerprint`)
 *    and explicit task-level cloud data scopes (NEVER allowing `SENSITIVE` data).
 * 4. Re-evaluated before execution AND before every model turn, tool call, cloud upload, and notification.
 */
class ScheduledTaskPolicy(
    private val secureToolExecutor: SecureToolExecutor,
    private val modelConfigStore: ModelConfigStore
) {
    /**
     * Discovers currently eligible local Binder READ_ONLY tools for task creation / authorization UI.
     */
    suspend fun listEligibleLocalReadOnlyTools(): List<AgentCallableTool> = localTools(null)

    private suspend fun localTools(ids: Set<String>?, reconnect: Boolean = true): List<AgentCallableTool> {
        val executor = secureToolExecutor.liveToolExecutor
        if (reconnect) executor.prepareLocalApps(ids)
        val tools = if (executor is com.paos.agent.core.LocalBinderToolSource)
            executor.listAuthorizedLocalBinderTools() else executor.listAuthorizedTools()
        return tools.filter { it.sideEffect == SideEffect.READ_ONLY && it.trustRef.isLocalBinderTransport }
    }

    suspend fun evaluateBeforeRun(task: ScheduledTask, prepare: Boolean = false): PolicyValidationResult {
        val auth = task.authConfig
        if (!auth.hasValidAuthorizationForRevision(task.revision)) {
            return PolicyValidationResult.NeedsAuthorization(
                reasonCode = "TASK_NOT_AUTHORIZED_FOR_REVISION",
                detail = "Task requires explicit user authorization for revision ${task.revision}."
            )
        }
        if (auth.allowedTools.isEmpty()) {
            return PolicyValidationResult.NeedsAuthorization(
                reasonCode = "NO_AUTHORIZED_TOOLS",
                detail = "Task has no authorized local read-only tools."
            )
        }
        if (DataClassification.SENSITIVE.name in auth.allowedDataClassifications ||
            CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY.id in auth.allowedCloudScopes
        ) {
            return PolicyValidationResult.NeedsAuthorization(
                reasonCode = "SENSITIVE_BACKGROUND_EGRESS_PROHIBITED",
                detail = "Persistent cloud egress of SENSITIVE data is prohibited for background tasks."
            )
        }

        if (task.taskType == ProactiveTaskType.AI) {
            val activeConfig = modelConfigStore.state.value.config
            if (!modelConfigStore.state.value.isReady || activeConfig == null) {
                return PolicyValidationResult.NeedsAuthorization(
                    reasonCode = "MODEL_NOT_CONFIGURED",
                    detail = "Cloud model configuration is missing or incomplete."
                )
            }
            val liveFp = activeConfig.computeFingerprint()
            if (auth.providerFingerprint.isNullOrBlank() || auth.providerFingerprint != liveFp) {
                return PolicyValidationResult.NeedsAuthorization(
                    reasonCode = "MODEL_PROVIDER_CHANGED",
                    detail = "Active model provider changed since task authorization; re-confirmation required."
                )
            }
        }

        val ids = auth.allowedTools.mapTo(linkedSetOf()) { it.appId }
        val current = localTools(ids, reconnect = false)
        val missing = ids - current.map { it.trustRef.appId }.toSet()
        val liveTools = if (!prepare || missing.isEmpty()) current else localTools(missing)
        val liveByBinding = liveTools.associateBy { tool ->
            "${tool.trustRef.grantScopeKey}|${tool.aapToolName}|${tool.toolDefinitionHash()}"
        }

        val resolved = mutableListOf<AgentCallableTool>()
        val bindingKeys = mutableSetOf<String>()

        for (binding in auth.allowedTools) {
            val key = binding.bindingKey()
            val live = liveByBinding[key]
                ?: return PolicyValidationResult.NeedsAuthorization(
                    reasonCode = "APP_PERMISSION_OR_TOOL_DRIFT",
                    detail = "Tool '${binding.aapToolName}' on '${binding.appName}' is no longer authorized, connected, or matching its pinned definition."
                )
            if (live.sideEffect != SideEffect.READ_ONLY) {
                return PolicyValidationResult.NeedsAuthorization(
                    reasonCode = "NON_READ_ONLY_TOOL_PROHIBITED",
                    detail = "Background tasks prohibit non-read-only tool '${live.aapToolName}'."
                )
            }
            if (!live.trustRef.isLocalBinderTransport) {
                return PolicyValidationResult.NeedsAuthorization(
                    reasonCode = "REMOTE_DEVICE_TOOL_PROHIBITED",
                    detail = "Background tasks prohibit remote device tool '${live.aapToolName}'."
                )
            }
            resolved.add(live)
            bindingKeys.add(key)
        }

        return PolicyValidationResult.Allowed(
            resolvedTools = resolved,
            allowedBindingKeys = bindingKeys
        )
    }

    /**
     * Task-scoped cloud egress gate for background AI tasks.
     * NEVER inherits foreground chat `CloudEgressStore` grants and NEVER allows `SENSITIVE` data.
     */
    fun isTaskCloudEgressAllowed(
        task: ScheduledTask,
        tool: AgentCallableTool,
        classification: DataClassification,
        requiredScope: CloudEgressDataScope
    ): Boolean {
        if (task.taskType != ProactiveTaskType.AI) return false
        if (classification == DataClassification.SENSITIVE || requiredScope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY) {
            return false
        }
        val auth = task.authConfig
        if (!auth.hasValidAuthorizationForRevision(task.revision)) return false
        val bindingKey = "${tool.trustRef.grantScopeKey}|${tool.aapToolName}|${tool.toolDefinitionHash()}"
        if (auth.allowedTools.none { it.bindingKey() == bindingKey }) return false
        if (classification == DataClassification.PUBLIC) return true
        return classification.name in auth.allowedDataClassifications &&
            requiredScope.id in auth.allowedCloudScopes
    }

    companion object {
        const val LOCAL_BINDER_TRANSPORT = "binder"

        fun toBinding(tool: AgentCallableTool): AuthorizedToolBinding = AuthorizedToolBinding(
            grantScopeKey = tool.trustRef.grantScopeKey,
            appId = tool.trustRef.appId,
            appName = tool.trustRef.appName,
            aapToolName = tool.aapToolName,
            toolDefinitionHash = tool.toolDefinitionHash()
        )
    }
}
