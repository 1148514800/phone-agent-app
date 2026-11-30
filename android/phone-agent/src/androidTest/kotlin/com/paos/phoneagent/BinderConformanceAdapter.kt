package com.paos.phoneagent

import android.content.ComponentName
import android.content.Context
import com.paos.protocol.AapTransport
import com.paos.protocol.CallerContext
import com.paos.transport.binder.BinderAapTransport

/**
 * Test-only Binder transport adapter for executing cross-language AAP v0.1 conformance
 * vectors directly against NotesAgentService, keeping production PhoneGateway free of any
 * permission-override entry point.
 */
class BinderConformanceAdapter(
    context: Context,
    pinnedCertSha256: String?
) : AapTransport {
    private val binderTransport = BinderAapTransport(
        context = context,
        componentName = ComponentName("com.paos.notes", "com.paos.notes.agent.NotesAgentService"),
        pinnedCertSha256 = pinnedCertSha256
    )

    override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String =
        binderTransport.sendRaw(requestJson, caller, timeoutMs)

    fun disconnect() {
        binderTransport.disconnect()
    }
}
