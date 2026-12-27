package com.paos.gateway

import com.paos.agent.core.LocalCapabilityHint
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.AapTransport
import com.paos.protocol.ToolDescriptor
import kotlinx.serialization.Serializable

enum class AppConnectionStatus {
    CONNECTED,
    DISCONNECTED,
    UNAVAILABLE,
    INCOMPATIBLE_PROTOCOL,
    IDENTITY_CONFLICT,
    INVALID_MANIFEST
}

/**
 * Cryptographically bound, cross-device extensible app identity.
 * Permission grants are ALWAYS bound to [grantScopeKey] (never bare self-declared appId).
 */
@Serializable
data class TrustedAppIdentity(
    val deviceId: String = LOCAL_DEVICE_ID,
    val transportKind: String,
    val principalId: String,
    val appId: String
) {
    val grantScopeKey: String
        get() = "$deviceId|$transportKind|$principalId|$appId"

    companion object {
        const val LOCAL_DEVICE_ID = "local"
        const val TRANSPORT_ANDROID_BINDER = "android-binder"
        const val TRANSPORT_IN_MEMORY = "in-memory"
    }
}

data class DiscoveredEndpoint(
    val endpointKey: String,
    val packageName: String,
    val serviceName: String,
    val verifiedUid: Int,
    val certSha256: String,
    val transport: AapTransport,
    val deviceId: String = TrustedAppIdentity.LOCAL_DEVICE_ID,
    val transportKind: String = TrustedAppIdentity.TRANSPORT_ANDROID_BINDER,
    val principalId: String = "pkg=$packageName;cert=$certSha256",
    /** A second metadata probe needs a fresh match against the original package, UID and signer. */
    val stillTrustedForDiscovery: () -> Boolean = { false },
    val disconnect: () -> Unit = {},
    /** A trusted discovery constraint, never an executable identity without live AAP verification. */
    val expectedAppId: String? = null,
    val installVersion: Long = 0L,
    val isConnected: () -> Boolean = { true },
    val connectionState: kotlinx.coroutines.flow.StateFlow<com.paos.transport.binder.BinderConnectionState>? = null,
    val installMatches: suspend () -> Boolean = { true }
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
    val tools: List<ToolDescriptor>,
    val identity: TrustedAppIdentity,
    val instanceGeneration: String? = null
) {
    val allRequiredPermissions: List<String>
        get() = tools.flatMap { it.requiredPermissions }.distinct().sorted()

    // Derived from this installation snapshot only. Never retain a connection or an authorization.
    internal val discoveryHint = when (status) {
        AppConnectionStatus.CONNECTED, AppConnectionStatus.DISCONNECTED, AppConnectionStatus.UNAVAILABLE ->
            LocalCapabilityHint.from(appId, appName, tools, status == AppConnectionStatus.CONNECTED)
        else -> null
    }
}

/**
 * Privacy-safe call history record.
 * By default, NEVER persists raw argument values or raw provider error messages.
 * Retains only safe operational metadata: tool name, timestamp, status, duration,
 * argument key names, and standardized error code/type.
 */
@Serializable
data class CallHistoryEntry(
    val id: String,
    val timestampIso: String,
    val appId: String,
    val toolName: String,
    val argumentKeys: List<String> = emptyList(),
    val success: Boolean,
    val errorCode: Int? = null,
    val errorType: String? = null,
    val replayed: Boolean = false,
    val durationMs: Long
)

data class GatewayCallResult(
    val envelope: AapResponseEnvelope,
    val rawResponseJson: String,
    val durationMs: Long
)
