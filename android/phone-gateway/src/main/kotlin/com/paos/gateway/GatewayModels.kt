package com.paos.gateway

import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.AapTransport
import com.paos.protocol.ToolDescriptor
import kotlinx.serialization.Serializable

enum class AppConnectionStatus {
    CONNECTED,
    DISCONNECTED,
    UNAVAILABLE,
    INCOMPATIBLE_PROTOCOL
}

data class DiscoveredEndpoint(
    val endpointKey: String,
    val packageName: String,
    val serviceName: String,
    val verifiedUid: Int,
    val certSha256: String,
    val transport: AapTransport,
    val disconnect: () -> Unit = {}
)

data class RejectedEndpoint(
    val packageName: String,
    val serviceName: String,
    val reason: String
)

data class DiscoveredApp(
    val appId: String,
    val appName: String,
    val appVersion: String,
    val packageName: String,
    val serviceName: String,
    val supportedProtocolVersions: List<String>,
    val status: AppConnectionStatus,
    val statusDetail: String,
    val tools: List<ToolDescriptor>
) {
    val allRequiredPermissions: List<String>
        get() = tools.flatMap { it.requiredPermissions }.distinct().sorted()
}

@Serializable
data class CallHistoryEntry(
    val id: String,
    val timestampIso: String,
    val appId: String,
    val toolName: String,
    val argumentsSummary: String,
    val success: Boolean,
    val errorType: String? = null,
    val errorMessage: String? = null,
    val replayed: Boolean = false,
    val durationMs: Long
)

data class GatewayCallResult(
    val envelope: AapResponseEnvelope,
    val rawResponseJson: String,
    val durationMs: Long
)
