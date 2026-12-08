package com.paos.calendar.agent

import com.paos.calendar.BuildConfig
import com.paos.calendar.CalendarApplication
import com.paos.protocol.AapDispatcher
import com.paos.sdk.AgentAapService

/**
 * Exported AAP v0.1 Binder Service for PAOS Calendar (com.paos.calendar / appId=paos.calendar).
 * Protected by signature permission `com.paos.permission.BIND_AGENT_APP` and runtime
 * UID + package + certificate SHA-256 verification inside [AgentAapService].
 */
class CalendarAgentService : AgentAapService() {
    override fun createDispatcher(): AapDispatcher {
        val app = application as CalendarApplication
        return CalendarToolsFactory.createDispatcher(app.repository)
    }

    override fun pinnedCertSha256(): String? =
        BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
}
