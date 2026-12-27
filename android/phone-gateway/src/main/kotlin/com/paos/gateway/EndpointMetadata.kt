package com.paos.gateway

import com.paos.protocol.AapClient
import com.paos.protocol.AapTransport
import com.paos.transport.binder.BinderAapTransport
import com.paos.protocol.AapConstants
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import com.paos.protocol.ToolDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive

internal fun DiscoveredEndpoint.connectedTransport(): AapTransport =
    (transport as? BinderAapTransport)?.connectedTransport() ?: transport

/** Reuse only the same signed component of the same installation. No grant is cached here. */
internal fun DiscoveredEndpoint.sameInstallation(other: DiscoveredEndpoint): Boolean =
    endpointKey == other.endpointKey && deviceId == other.deviceId &&
        transportKind == other.transportKind && packageName == other.packageName &&
        principalId == other.principalId && serviceName == other.serviceName &&
        verifiedUid == other.verifiedUid && certSha256 == other.certSha256 &&
        installVersion == other.installVersion && expectedAppId == other.expectedAppId

internal fun DiscoveredEndpoint.snapshot(
    status: AppConnectionStatus,
    detail: String,
    description: AppDescribeResult? = null,
    tools: List<ToolDescriptor> = emptyList()
): DiscoveredApp {
    val id = description?.appId ?: expectedAppId ?: "unverified:$packageName"
    return DiscoveredApp(
        appId = id, appName = description?.appName ?: packageName,
        appVersion = description?.appVersion ?: "unknown",
        packageName = packageName, serviceName = serviceName,
        supportedProtocolVersions = description?.supportedProtocolVersions.orEmpty(),
        status = status, statusDetail = detail, tools = tools,
        identity = TrustedAppIdentity(deviceId, transportKind, principalId, id),
        instanceGeneration = description?.instanceGeneration
    )
}

/** Read-only requests may be retried once inside the original budget after rechecking identity. */
internal suspend fun DiscoveredEndpoint.readMetadata(
    timeoutMs: Long,
    firstLimitMs: Long = timeoutMs,
    request: suspend (Long) -> AapResponseEnvelope
): AapResponseEnvelope {
    val start = System.nanoTime()
    val first = request(minOf(firstLimitMs, timeoutMs))
    val error = first.error?.data ?: return first
    val details = error.details
    val transient = when (error.errorType) {
        AapErrorType.APP_UNAVAILABLE.name ->
            details?.get("dispatched") == JsonPrimitive(false) ||
                details?.get("reason") == JsonPrimitive("deadObjectAfterDispatch") ||
                details?.get("reason") == JsonPrimitive("remoteExceptionAfterDispatch")
        AapErrorType.EXECUTION_TIMEOUT.name -> true
        else -> false
    }
    fun remaining() = timeoutMs - (System.nanoTime() - start) / 1_000_000L
    if (!transient || remaining() < 500L) return first
    val trusted = try {
        stillTrustedForDiscovery()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        false
    }
    val budget = remaining()
    return if (trusted && budget >= 500L) traceStage(TraceStage.RECOVERY) { request(budget) } else first
}

internal suspend fun DiscoveredEndpoint.verifyMetadata(
    caller: CallerContext, timeoutMs: Long, onVerified: ((AapClient.ListTemplate) -> Unit)? = null
): DiscoveredApp {
    val client = AapClient(transport)
    fun failure(reply: AapResponseEnvelope, method: String, description: AppDescribeResult? = null): DiscoveredApp {
        val data = reply.error?.data
        val status = when {
            data?.errorType == AapErrorType.UNSUPPORTED_PROTOCOL_VERSION.name -> AppConnectionStatus.INCOMPATIBLE_PROTOCOL
            data?.details?.get("reason") == JsonPrimitive("protocolResponseViolation") -> AppConnectionStatus.INVALID_MANIFEST
            else -> AppConnectionStatus.UNAVAILABLE
        }
        return snapshot(status, "$method failed: ${data?.errorType ?: "ERROR"}", description)
    }
    // Cold Binder startup competes with app initialization. Borrow at most half the
    // list budget. The enclosing deadline for both calls remains 2 * timeoutMs.
    val describeMs = if (connectionState != null && !isConnected()) timeoutMs + timeoutMs / 2 else timeoutMs
    lateinit var description: AppDescribeResult
    val reply = traceStage(TraceStage.DESCRIBE) {
        readMetadata(describeMs) { client.describe(caller, timeoutMs = it) { value -> description = value } }
    }
    if (reply.isError) return failure(reply, "app/describe")
    if (expectedAppId != null && description.appId != expectedAppId) {
        return snapshot(AppConnectionStatus.INVALID_MANIFEST, "Component appId does not match app/describe")
    }
    if (AapConstants.PROTOCOL_VERSION !in description.supportedProtocolVersions) {
        return snapshot(AppConnectionStatus.INCOMPATIBLE_PROTOCOL, "Incompatible protocol", description)
    }
    val connected = AapClient(connectedTransport())
    val list = traceStage(TraceStage.LIST) {
        readMetadata(timeoutMs) { connected.listTools(caller, expectedAppId = description.appId, timeoutMs = it, onVerified = onVerified) }
    }
    if (list.isError) return failure(list, "tools/list", description)
    val tools = client.decodeToolsList(list).tools
    return snapshot(AppConnectionStatus.CONNECTED, "Verified (${tools.size} tools)", description, tools)
}
