package com.paos.notes.agent

import com.paos.notes.BuildConfig
import com.paos.notes.NotesApplication
import com.paos.protocol.AapDispatcher
import com.paos.sdk.AgentAapService

/**
 * Exported Bound Service exposing PAOS Notes capabilities over AAP v0.1 / Binder.
 * Protected by signature-level permission + runtime UID/package/cert verification in AgentAapService.
 */
class NotesAgentService : AgentAapService() {
    override fun createDispatcher(): AapDispatcher {
        val repo = (application as NotesApplication).repository
        return NotesToolsFactory.createDispatcher(repo)
    }

    override fun pinnedCertSha256(): String? = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
}
