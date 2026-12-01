package com.paos.todo.agent

import com.paos.protocol.AapDispatcher
import com.paos.sdk.AgentAapService
import com.paos.todo.BuildConfig
import com.paos.todo.TodoApplication

/**
 * Exported AAP v0.1 Binder Service for PAOS Todo (com.paos.todo / appId=paos.todo).
 * Protected by signature permission `com.paos.permission.BIND_AGENT_APP` and runtime
 * UID + package + certificate SHA-256 verification inside [AgentAapService].
 */
class TodoAgentService : AgentAapService() {
    override fun createDispatcher(): AapDispatcher {
        val app = application as TodoApplication
        return TodoToolsFactory.createDispatcher(app.repository)
    }

    override fun pinnedCertSha256(): String? =
        BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
}
