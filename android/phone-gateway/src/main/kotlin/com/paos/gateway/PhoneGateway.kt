package com.paos.gateway

import com.paos.protocol.AapClient
import com.paos.protocol.AapCodec
import com.paos.protocol.AapConstants
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.CallerContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Transport-agnostic Phone Gateway.
 * Handles app discovery, capability caching, default-deny permission enforcement,
 * tool routing, and privacy-safe call history.
 *
 * Adding a new PAOS app requires ZERO code changes here.
 */
class PhoneGateway(
    private val discovery: EndpointDiscovery,
    val permissionStore: PermissionStore,
    val historyStore: CallHistoryStore,
    private val gatewayCallerId: String = "paos.phone-gateway"
) {
    private val registryMutex = Mutex()
    private val endpointsByAppId = mutableMapOf<String, DiscoveredEndpoint>()
    private val allEndpoints = mutableListOf<DiscoveredEndpoint>()

    private val _apps = MutableStateFlow<List<DiscoveredApp>>(emptyList())
    val apps: StateFlow<List<DiscoveredApp>> = _apps.asStateFlow()

    private val _rejectedEndpoints = MutableStateFlow<List<RejectedEndpoint>>(emptyList())
    val rejectedEndpoints: StateFlow<List<RejectedEndpoint>> = _rejectedEndpoints.asStateFlow()

    suspend fun rescanApps(timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS): List<DiscoveredApp> =
        registryMutex.withLock {
            allEndpoints.forEach { runCatching { it.disconnect() } }
            allEndpoints.clear()
            endpointsByAppId.clear()

            val discoveryResult = discovery.discover()
            _rejectedEndpoints.value = discoveryResult.rejectedEndpoints
            allEndpoints.addAll(discoveryResult.trustedEndpoints)

            val discoveredApps = mutableListOf<DiscoveredApp>()
            for (endpoint in discoveryResult.trustedEndpoints) {
                val client = AapClient(endpoint.transport)
                val caller = CallerContext(callerId = gatewayCallerId, grantedPermissions = emptySet())

                val describeEnv = client.describe(caller, timeoutMs = timeoutMs)
                if (describeEnv.isError) {
                    val err = describeEnv.error
                    val status = if (err?.data?.errorType == AapErrorType.UNSUPPORTED_PROTOCOL_VERSION.name) {
                        AppConnectionStatus.INCOMPATIBLE_PROTOCOL
                    } else {
                        AppConnectionStatus.UNAVAILABLE
                    }
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = "unverified:${endpoint.packageName}",
                            appName = endpoint.packageName,
                            appVersion = "unknown",
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = emptyList(),
                            status = status,
                            statusDetail = "${err?.data?.errorType ?: "ERROR"}: ${err?.message ?: "describe failed"}",
                            tools = emptyList()
                        )
                    )
                    continue
                }

                val describe = runCatching { client.decodeDescribe(describeEnv) }.getOrNull()
                if (describe == null) {
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = "invalid:${endpoint.packageName}",
                            appName = endpoint.packageName,
                            appVersion = "unknown",
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = emptyList(),
                            status = AppConnectionStatus.UNAVAILABLE,
                            statusDetail = "Malformed app/describe response",
                            tools = emptyList()
                        )
                    )
                    continue
                }

                if (AapConstants.PROTOCOL_VERSION !in describe.supportedProtocolVersions) {
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = describe.appId,
                            appName = describe.appName,
                            appVersion = describe.appVersion,
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = describe.supportedProtocolVersions,
                            status = AppConnectionStatus.INCOMPATIBLE_PROTOCOL,
                            statusDetail = "Requires AAP ${AapConstants.PROTOCOL_VERSION}, app supports ${describe.supportedProtocolVersions}",
                            tools = emptyList()
                        )
                    )
                    continue
                }

                val toolsEnv = client.listTools(caller, timeoutMs = timeoutMs)
                if (toolsEnv.isError) {
                    val err = toolsEnv.error
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = describe.appId,
                            appName = describe.appName,
                            appVersion = describe.appVersion,
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = describe.supportedProtocolVersions,
                            status = AppConnectionStatus.UNAVAILABLE,
                            statusDetail = "tools/list failed: ${err?.data?.errorType}: ${err?.message}",
                            tools = emptyList()
                        )
                    )
                    continue
                }

                val toolsList = runCatching { client.decodeToolsList(toolsEnv) }.getOrNull()
                if (toolsList == null) {
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = describe.appId,
                            appName = describe.appName,
                            appVersion = describe.appVersion,
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = describe.supportedProtocolVersions,
                            status = AppConnectionStatus.UNAVAILABLE,
                            statusDetail = "Malformed tools/list response",
                            tools = emptyList()
                        )
                    )
                    continue
                }

                endpointsByAppId[describe.appId] = endpoint
                discoveredApps.add(
                    DiscoveredApp(
                        appId = describe.appId,
                        appName = describe.appName,
                        appVersion = describe.appVersion,
                        packageName = endpoint.packageName,
                        serviceName = endpoint.serviceName,
                        supportedProtocolVersions = describe.supportedProtocolVersions,
                        status = AppConnectionStatus.CONNECTED,
                        statusDetail = "Verified & connected (${toolsList.tools.size} tools)",
                        tools = toolsList.tools
                    )
                )
            }

            val sorted = discoveredApps.sortedBy { it.appId }
            _apps.value = sorted
            sorted
        }

    suspend fun callTool(
        appId: String,
        toolName: String,
        arguments: JsonObject,
        idempotencyKey: String? = null,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
    ): GatewayCallResult {
        val startedNs = System.nanoTime()
        val endpoint = registryMutex.withLock { endpointsByAppId[appId] }
        val appRecord = _apps.value.firstOrNull { it.appId == appId }

        if (endpoint == null) {
            val env = AapResponseEnvelope.error(
                id = JsonPrimitive("gw-${UUID.randomUUID()}"),
                errorType = AapErrorType.APP_UNAVAILABLE,
                message = "App '$appId' is not installed or not currently discovered"
            )
            val raw = AapCodec.encodeResponse(env)
            val dur = elapsedMs(startedNs)
            recordHistory(appId, toolName, arguments, env, dur)
            return GatewayCallResult(env, raw, dur)
        }

        // Authoritative Gateway-side permission enforcement (never relies on UI)
        val granted = permissionStore.grantedFor(appId)
        val knownTool = appRecord?.tools?.firstOrNull { it.name == toolName }
        if (knownTool != null && protocolVersion == AapConstants.PROTOCOL_VERSION) {
            val missing = knownTool.requiredPermissions.filterNot { it in granted }
            if (missing.isNotEmpty()) {
                val env = AapResponseEnvelope.error(
                    id = JsonPrimitive("gw-${UUID.randomUUID()}"),
                    errorType = AapErrorType.PERMISSION_DENIED,
                    message = "Gateway denied call: user has not granted ${missing.joinToString()} for '$appId'",
                    details = buildJsonObject {
                        put("missingPermissions", JsonArray(missing.map { JsonPrimitive(it) }))
                    }
                )
                val raw = AapCodec.encodeResponse(env)
                val dur = elapsedMs(startedNs)
                recordHistory(appId, toolName, arguments, env, dur)
                return GatewayCallResult(env, raw, dur)
            }
        }

        val params = buildJsonObject {
            put("protocolVersion", protocolVersion)
            put("name", toolName)
            put("arguments", arguments)
            if (idempotencyKey != null) {
                put("idempotencyKey", idempotencyKey)
            }
        }
        val rawReq = AapCodec.buildRequestJson(
            id = "call-${UUID.randomUUID()}",
            method = AapConstants.METHOD_TOOLS_CALL,
            params = params
        )
        val caller = CallerContext(callerId = gatewayCallerId, grantedPermissions = granted)
        val rawResp = endpoint.transport.sendRaw(rawReq, caller, timeoutMs)
        val envelope = AapCodec.parseResponse(rawResp)
        val dur = elapsedMs(startedNs)

        if (envelope.error?.data?.errorType == AapErrorType.APP_UNAVAILABLE.name) {
            markAppUnavailable(appId, envelope.error?.message ?: "App unavailable")
        }

        recordHistory(appId, toolName, arguments, envelope, dur)
        return GatewayCallResult(envelope, rawResp, dur)
    }

    suspend fun sendRawToApp(
        appId: String,
        rawRequestJson: String,
        overridePermissions: Set<String>? = null,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
    ): String {
        val endpoint = registryMutex.withLock { endpointsByAppId[appId] }
            ?: return AapCodec.encodeResponse(
                AapResponseEnvelope.error(
                    errorType = AapErrorType.APP_UNAVAILABLE,
                    message = "App '$appId' is unavailable"
                )
            )
        val perms = overridePermissions ?: permissionStore.grantedFor(appId)
        return endpoint.transport.sendRaw(
            requestJson = rawRequestJson,
            caller = CallerContext(callerId = gatewayCallerId, grantedPermissions = perms),
            timeoutMs = timeoutMs
        )
    }

    suspend fun shutdown() = registryMutex.withLock {
        allEndpoints.forEach { runCatching { it.disconnect() } }
        allEndpoints.clear()
        endpointsByAppId.clear()
    }

    private fun markAppUnavailable(appId: String, reason: String) {
        _apps.value = _apps.value.map { app ->
            if (app.appId == appId) {
                app.copy(status = AppConnectionStatus.UNAVAILABLE, statusDetail = reason)
            } else {
                app
            }
        }
    }

    private fun recordHistory(
        appId: String,
        toolName: String,
        arguments: JsonObject,
        envelope: AapResponseEnvelope,
        durationMs: Long
    ) {
        val replayed = envelope.result?.get("replayed")?.jsonPrimitive?.booleanOrNull ?: false
        historyStore.record(
            CallHistoryEntry(
                id = UUID.randomUUID().toString(),
                timestampIso = Instant.now().toString(),
                appId = appId,
                toolName = toolName,
                argumentsSummary = redactArgumentsForHistory(arguments),
                success = envelope.isSuccess,
                errorType = envelope.error?.data?.errorType,
                errorMessage = envelope.error?.message,
                replayed = replayed,
                durationMs = durationMs
            )
        )
    }

    private fun elapsedMs(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000L

    companion object {
        /**
         * Privacy-preserving summary: never persists full private note content bodies in logs/history.
         */
        fun redactArgumentsForHistory(arguments: JsonObject): String {
            if (arguments.isEmpty()) return "{}"
            return arguments.entries.joinToString(prefix = "{", postfix = "}") { (k, v) ->
                if (k == "content") {
                    val len = (v as? JsonPrimitive)?.content?.length ?: 0
                    "content=<redacted:$len chars>"
                } else {
                    "$k=$v"
                }
            }
        }
    }
}
