package com.paos.gateway

import com.paos.protocol.AapClient
import com.paos.protocol.AapCodec
import com.paos.protocol.AapConstants
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.JsonSchemaValidator
import com.paos.protocol.ToolsListResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Transport-agnostic Phone Gateway.
 *
 * Security invariants enforced in Phase 0.1:
 * 1. Zero permission-override backdoors; every production call goes through [callTool] and
 *    checks [PermissionStore] bound to [TrustedAppIdentity.grantScopeKey].
 * 2. Strict `app/describe.appId == tools/list.appId` validation.
 * 3. Duplicate or colliding `appId` registrations NEVER silently overwrite an existing owner
 *    and NEVER inherit another app's permissions; conflicting endpoints are quarantined as
 *    [AppConnectionStatus.IDENTITY_CONFLICT].
 * 4. Strict response validation via [AapClient.callToolDetailed] (response ID, mutual exclusion,
 *    protocolVersion, toolName, payload limits).
 * 5. Privacy-safe call history stores only metadata (toolName, timestamp, argumentKeys, status,
 *    errorCode/errorType, durationMs) — never argument values or raw error messages.
 */
class PhoneGateway(
    private val discovery: EndpointDiscovery,
    val permissionStore: PermissionStore,
    val historyStore: CallHistoryStore,
    val identityRegistryStore: AppIdentityRegistryStore = InMemoryAppIdentityRegistryStore(),
    private val gatewayCallerId: String = "paos.phone-gateway",
    private val permissionAllowed: (TrustedAppIdentity, String) -> Boolean = { _, _ -> true }
) {
    private data class BoundRoute(val endpoint: DiscoveredEndpoint, val app: DiscoveredApp)

    private data class VerifiedCandidate(
        val endpoint: DiscoveredEndpoint,
        val describe: AppDescribeResult,
        val toolsList: ToolsListResult,
        val identity: TrustedAppIdentity
    )

    private val registryMutex = Mutex()
    private val routesByAppId = mutableMapOf<String, BoundRoute>()
    private val allEndpoints = mutableListOf<DiscoveredEndpoint>()

    private val _apps = MutableStateFlow<List<DiscoveredApp>>(emptyList())
    val apps: StateFlow<List<DiscoveredApp>> = _apps.asStateFlow()

    private val _rejectedEndpoints = MutableStateFlow<List<RejectedEndpoint>>(emptyList())
    val rejectedEndpoints: StateFlow<List<RejectedEndpoint>> = _rejectedEndpoints.asStateFlow()

    /** A policy veto can narrow a stored grant, never create one. Do not cache across calls or approvals. */
    fun effectiveGrantsFor(identity: TrustedAppIdentity): Set<String> {
        if (permissionStore.loadFailed) return emptySet()
        return permissionStore.grantedFor(identity).filterTo(mutableSetOf()) { permission ->
            try {
                permissionAllowed(identity, permission)
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun rescanApps(timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS): List<DiscoveredApp> =
        registryMutex.withLock {
            disconnectAll()
            try {
                scan(timeoutMs)
            } catch (failure: Throwable) {
                // Never advertise a detached or partially rebuilt catalog after cancellation.
                clearCatalog()
                throw failure
            }
        }

    /** Execution waits for a complete scan. The UI can keep the prior snapshot until publication. */
    internal suspend fun currentApps(): List<DiscoveredApp> = registryMutex.withLock { _apps.value }

    // Read-only metadata only. A stalled bind may finish warming the process while other
    // peers are probed. One retry shares the original budget, without any tools/call replay.
    private suspend fun DiscoveredEndpoint.readMetadata(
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
            // Both calls are side-effect free. The adapter may be unable to tell
            // whether a timeout occurred during bind or after the metadata RPC.
            AapErrorType.EXECUTION_TIMEOUT.name -> true
            else -> false
        }
        if (!transient || timeoutMs - elapsedMs(start) < 500L) return first
        val trusted = try {
            stillTrustedForDiscovery()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
        val remaining = timeoutMs - elapsedMs(start)
        return if (trusted && remaining >= 500L) request(remaining) else first
    }

    private suspend fun scan(timeoutMs: Long): List<DiscoveredApp> =
        coroutineScope {
            val discoveryResult = discovery.discover()
            _rejectedEndpoints.value = discoveryResult.rejectedEndpoints
            allEndpoints.addAll(discoveryResult.trustedEndpoints)

            val discoveredApps = mutableListOf<DiscoveredApp>()
            val verifiedCandidates = mutableListOf<VerifiedCandidate>()

            // Overlap independent cold binds. Keep conflict resolution in discovery order,
            // and leave wake activities serialized by the foreground host.
            val caller = CallerContext(callerId = gatewayCallerId, grantedPermissions = emptySet())
            val parallelism = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            val descriptions = discoveryResult.trustedEndpoints.chunked(parallelism).flatMap { group ->
                coroutineScope {
                    group.map { endpoint ->
                        async {
                            val client = AapClient(endpoint.transport)
                            val reply = endpoint.readMetadata(timeoutMs) { client.describe(caller, timeoutMs = it) }
                            Triple(endpoint, client, reply)
                        }
                    }.awaitAll()
                }
            }
            for ((endpoint, client, describeEnv) in descriptions) {
                if (describeEnv.isError) {
                    val err = describeEnv.error
                    val status = if (err?.data?.errorType == AapErrorType.UNSUPPORTED_PROTOCOL_VERSION.name) {
                        AppConnectionStatus.INCOMPATIBLE_PROTOCOL
                    } else {
                        AppConnectionStatus.UNAVAILABLE
                    }
                    val fallbackId = "unverified:${endpoint.packageName}"
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = fallbackId,
                            appName = endpoint.packageName,
                            appVersion = "unknown",
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = emptyList(),
                            status = status,
                            statusDetail = "app/describe failed: ${err?.data?.errorType ?: "ERROR"}",
                            tools = emptyList(),
                            identity = TrustedAppIdentity(
                                deviceId = endpoint.deviceId,
                                transportKind = endpoint.transportKind,
                                principalId = endpoint.principalId,
                                appId = fallbackId
                            )
                        )
                    )
                    continue
                }

                val describe = runCatching { client.decodeDescribe(describeEnv) }.getOrNull()
                if (describe == null) {
                    val fallbackId = "invalid:${endpoint.packageName}"
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = fallbackId,
                            appName = endpoint.packageName,
                            appVersion = "unknown",
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = emptyList(),
                            status = AppConnectionStatus.INVALID_MANIFEST,
                            statusDetail = "Malformed app/describe response",
                            tools = emptyList(),
                            identity = TrustedAppIdentity(
                                deviceId = endpoint.deviceId,
                                transportKind = endpoint.transportKind,
                                principalId = endpoint.principalId,
                                appId = fallbackId
                            )
                        )
                    )
                    continue
                }

                val candidateIdentity = TrustedAppIdentity(
                    deviceId = endpoint.deviceId,
                    transportKind = endpoint.transportKind,
                    principalId = endpoint.principalId,
                    appId = describe.appId
                )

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
                            tools = emptyList(),
                            identity = candidateIdentity
                        )
                    )
                    continue
                }

                // Strictly enforce tools/list appId == app/describe appId
                val toolsEnv = endpoint.readMetadata(timeoutMs) {
                    client.listTools(caller, expectedAppId = describe.appId, timeoutMs = it)
                }
                if (toolsEnv.isError) {
                    val err = toolsEnv.error
                    val isManifestViolation = err?.data?.details?.get("reason") == JsonPrimitive("protocolResponseViolation")
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = describe.appId,
                            appName = describe.appName,
                            appVersion = describe.appVersion,
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = describe.supportedProtocolVersions,
                            status = if (isManifestViolation) AppConnectionStatus.INVALID_MANIFEST else AppConnectionStatus.UNAVAILABLE,
                            statusDetail = "tools/list failed: ${err?.data?.errorType ?: "ERROR"}",
                            tools = emptyList(),
                            identity = candidateIdentity
                        )
                    )
                    continue
                }

                val toolsList = runCatching { client.decodeToolsList(toolsEnv) }.getOrNull()
                if (toolsList == null || toolsList.appId != describe.appId) {
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = describe.appId,
                            appName = describe.appName,
                            appVersion = describe.appVersion,
                            packageName = endpoint.packageName,
                            serviceName = endpoint.serviceName,
                            supportedProtocolVersions = describe.supportedProtocolVersions,
                            status = AppConnectionStatus.INVALID_MANIFEST,
                            statusDetail = "tools/list appId mismatch or malformed manifest",
                            tools = emptyList(),
                            identity = candidateIdentity
                        )
                    )
                    continue
                }

                verifiedCandidates.add(VerifiedCandidate(endpoint, describe, toolsList, candidateIdentity))
            }

            // Resolve appId ownership deterministically without silent overwrite
            val groupedByAppId = verifiedCandidates.groupBy { it.identity.deviceId to it.describe.appId }
            for ((deviceAndApp, candidates) in groupedByAppId) {
                val (deviceId, appId) = deviceAndApp
                val pinnedPrincipal = identityRegistryStore.ownerPrincipalOf(deviceId, appId)

                if (pinnedPrincipal != null) {
                    // Only the pinned principal owns this appId; all others are quarantined as IDENTITY_CONFLICT
                    val matchingOwners = candidates.filter { it.endpoint.principalId == pinnedPrincipal }
                    val ownerWinner = if (matchingOwners.size == 1) matchingOwners.first() else null

                    for (cand in candidates) {
                        if (cand == ownerWinner) {
                            discoveredApps.add(
                                DiscoveredApp(
                                    appId = cand.describe.appId,
                                    appName = cand.describe.appName,
                                    appVersion = cand.describe.appVersion,
                                    packageName = cand.endpoint.packageName,
                                    serviceName = cand.endpoint.serviceName,
                                    supportedProtocolVersions = cand.describe.supportedProtocolVersions,
                                    status = AppConnectionStatus.CONNECTED,
                                    statusDetail = "Verified & pinned (${cand.toolsList.tools.size} tools)",
                                    tools = cand.toolsList.tools,
                                    identity = cand.identity,
                                    instanceGeneration = cand.describe.instanceGeneration
                                )
                            )
                            routesByAppId[appId] = BoundRoute(cand.endpoint, discoveredApps.last())
                        } else {
                            runCatching { cand.endpoint.disconnect() }
                            val reason = if (cand.endpoint.principalId != pinnedPrincipal) {
                                "Conflict: appId '$appId' is pinned to another trusted app identity"
                            } else {
                                "Conflict: multiple services from same principal claimed '$appId'"
                            }
                            discoveredApps.add(
                                DiscoveredApp(
                                    appId = cand.describe.appId,
                                    appName = cand.describe.appName,
                                    appVersion = cand.describe.appVersion,
                                    packageName = cand.endpoint.packageName,
                                    serviceName = cand.endpoint.serviceName,
                                    supportedProtocolVersions = cand.describe.supportedProtocolVersions,
                                    status = AppConnectionStatus.IDENTITY_CONFLICT,
                                    statusDetail = reason,
                                    tools = emptyList(),
                                    identity = cand.identity
                                )
                            )
                        }
                    }
                } else if (candidates.size == 1) {
                    val only = candidates.first()
                    identityRegistryStore.pinOwner(deviceId, appId, only.endpoint.principalId)
                    discoveredApps.add(
                        DiscoveredApp(
                            appId = only.describe.appId,
                            appName = only.describe.appName,
                            appVersion = only.describe.appVersion,
                            packageName = only.endpoint.packageName,
                            serviceName = only.endpoint.serviceName,
                            supportedProtocolVersions = only.describe.supportedProtocolVersions,
                            status = AppConnectionStatus.CONNECTED,
                            statusDetail = "Verified & connected (${only.toolsList.tools.size} tools)",
                            tools = only.toolsList.tools,
                            identity = only.identity,
                            instanceGeneration = only.describe.instanceGeneration
                        )
                    )
                    routesByAppId[appId] = BoundRoute(only.endpoint, discoveredApps.last())
                } else {
                    // Multiple unpinned candidates simultaneously claim the same appId -> quarantine ALL
                    for (cand in candidates) {
                        runCatching { cand.endpoint.disconnect() }
                        discoveredApps.add(
                            DiscoveredApp(
                                appId = cand.describe.appId,
                                appName = cand.describe.appName,
                                appVersion = cand.describe.appVersion,
                                packageName = cand.endpoint.packageName,
                                serviceName = cand.endpoint.serviceName,
                                supportedProtocolVersions = cand.describe.supportedProtocolVersions,
                                status = AppConnectionStatus.IDENTITY_CONFLICT,
                                statusDetail = "Duplicate appId '$appId' claimed by ${candidates.size} services; routing blocked",
                                tools = emptyList(),
                                identity = cand.identity
                            )
                        )
                    }
                }
            }

            val sorted = discoveredApps.sortedWith(compareBy<DiscoveredApp> { it.appId }.thenBy { it.packageName })
            _apps.value = sorted
            sorted
        }

    /** Test-only hook invoked immediately before crossing Binder/transport in [callTool] (for TOCTOU race tests). */
    @Volatile
    var onBeforeToolCallDispatchForTests: (suspend (appId: String, toolName: String) -> Unit)? = null

    /**
     * Queries the target APP's LIVE data-lifecycle generation UUID via `app/describe` over Binder
     * (Phase 3.8 Section 3.2 Problem B & Phase 3.8.1 P1-01).
     * Never falls back to cached discovery snapshots; returns `null` if the live query fails.
     */
    suspend fun queryLiveAppInstanceGeneration(
        appId: String,
        timeoutMs: Long = 4_500L,
        expectedApp: DiscoveredApp? = null
    ): String? {
        val route = registryMutex.withLock { routesByAppId[appId] } ?: return null
        if (expectedApp != null && expectedApp != route.app) return null
        val client = AapClient(route.endpoint.transport)
        val caller = CallerContext(callerId = gatewayCallerId, grantedPermissions = emptySet())
        // Keep the normal probe at two seconds. Only transient metadata failures can
        // use the remaining budget, once, after rechecking the original peer identity.
        val env = route.endpoint.readMetadata(timeoutMs, firstLimitMs = 2_000L) {
            if (registryMutex.withLock { routesByAppId[appId] !== route }) return@readMetadata AapResponseEnvelope.error(
                id = JsonNull, errorType = AapErrorType.APP_UNAVAILABLE, message = "Discovery changed"
            )
            client.describe(caller, timeoutMs = it)
        }
        if (!env.isSuccess) return null
        val desc = runCatching { client.decodeDescribe(env) }.getOrNull() ?: return null
        if (desc.appId != appId || registryMutex.withLock { routesByAppId[appId] !== route }) return null
        return desc.instanceGeneration?.takeIf { it.isNotBlank() }
    }

    /**
     * Sole production entry point for invoking an app tool.
     * Enforces Gateway permission grants bound to [TrustedAppIdentity.grantScopeKey] and
     * strict client-side AAP v0.1 response validation.
     *
     * Revocation semantics: permission state is read atomically when initiating a call.
     * Revoking a permission immediately blocks all subsequent calls; calls already in flight
     * across Binder IPC are not forcibly cancelled mid-transaction.
     */
    suspend fun callTool(
        appId: String,
        toolName: String,
        arguments: JsonObject,
        idempotencyKey: String? = null,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS,
        expectedAppInstanceGeneration: String? = null,
        expectedApp: DiscoveredApp? = null
    ): GatewayCallResult {
        val startedNs = System.nanoTime()
        fun reject(type: AapErrorType, message: String, details: JsonObject? = null): GatewayCallResult {
            val env = AapResponseEnvelope.error(
                id = JsonPrimitive("gw-${UUID.randomUUID()}"),
                errorType = type,
                message = message,
                details = details
            )
            val dur = elapsedMs(startedNs)
            recordHistory(appId, toolName, arguments, env, dur)
            return GatewayCallResult(env, AapCodec.encodeResponse(env), dur)
        }

        // Resolve the trusted manifest and endpoint together, including when retrying an unavailable route.
        val route = registryMutex.withLock { routesByAppId[appId] }
        if (route == null) {
            val conflictExists = _apps.value.any {
                it.appId == appId && it.status == AppConnectionStatus.IDENTITY_CONFLICT
            }
            val msg = if (conflictExists) {
                "App '$appId' is blocked due to appId identity conflict"
            } else {
                "App '$appId' is not installed or not currently connected"
            }
            return reject(AapErrorType.APP_UNAVAILABLE, msg)
        }

        // StateFlow may retain a structurally equal object after a rescan. Compare the
        // whole description (including identity, tool schemas and generation), not its address.
        if (expectedApp != null && expectedApp != route.app) {
            return reject(AapErrorType.APP_UNAVAILABLE, "The app catalog changed before dispatch")
        }

        if (protocolVersion != AapConstants.PROTOCOL_VERSION) {
            return reject(AapErrorType.UNSUPPORTED_PROTOCOL_VERSION, "Unsupported protocolVersion '$protocolVersion'")
        }
        val knownTool = route.app.tools.firstOrNull { it.name == toolName }
            ?: return reject(AapErrorType.TOOL_NOT_FOUND, "Tool '$toolName' is not registered by '$appId'")

        fun checkPermissions(granted: Set<String>): GatewayCallResult? {
            val missing = knownTool.requiredPermissions.filterNot { it in granted }
            if (missing.isEmpty()) return null
            return reject(
                AapErrorType.PERMISSION_DENIED,
                "Gateway denied call: missing permission(s) ${missing.joinToString()} for '$appId'",
                buildJsonObject { put("missingPermissions", JsonArray(missing.map { JsonPrimitive(it) })) }
            )
        }

        checkPermissions(effectiveGrantsFor(route.app.identity))?.let { return it }
        val first = JsonSchemaValidator.validate(knownTool.inputSchema, arguments).firstOrNull()
        if (first != null) {
            return reject(
                AapErrorType.INVALID_ARGUMENTS,
                "Gateway inputSchema check failed at ${first.path}: ${first.message}",
                buildJsonObject { put("path", first.path) }
            )
        }

        onBeforeToolCallDispatchForTests?.invoke(appId, toolName)

        if (registryMutex.withLock { routesByAppId[appId] !== route }) {
            return reject(AapErrorType.APP_UNAVAILABLE, "The app route changed before dispatch")
        }
        // A grant may have been revoked during validation. Never forward vetoed grants to the provider.
        val granted = effectiveGrantsFor(route.app.identity)
        checkPermissions(granted)?.let { return it }
        val caller = CallerContext(callerId = gatewayCallerId, grantedPermissions = granted)
        val client = AapClient(route.endpoint.transport)
        val verified = client.callToolDetailed(
            caller = caller,
            toolName = toolName,
            arguments = arguments,
            idempotencyKey = idempotencyKey,
            protocolVersion = protocolVersion,
            timeoutMs = timeoutMs,
            expectedAppInstanceGeneration = expectedAppInstanceGeneration
        )
        var envelope = verified.envelope
        var rawResponse = verified.rawResponseJson

        // Gateway-side outputSchema verification against trusted tool descriptor (Phase 1 4.2)
        if (envelope.isSuccess) {
            val outputObj = envelope.result?.get("output") as? JsonObject
            val outputViolations = if (outputObj == null) {
                listOf(com.paos.protocol.SchemaViolation("$.output", "missing JSON object output"))
            } else {
                JsonSchemaValidator.validate(knownTool.outputSchema, outputObj)
            }
            if (outputViolations.isNotEmpty()) {
                val first = outputViolations.first()
                envelope = AapResponseEnvelope.error(
                    id = envelope.id,
                    errorType = AapErrorType.EXECUTION_FAILED,
                    message = "Provider output violated declared outputSchema at ${first.path}: ${first.message}",
                    details = buildJsonObject {
                        put("reason", "outputSchemaViolation")
                        put("outcomeUnknown", true)
                    },
                    retryable = false
                )
                rawResponse = AapCodec.encodeResponse(envelope)
            }
        }

        val dur = elapsedMs(startedNs)

        if (envelope.error?.data?.errorType == AapErrorType.APP_UNAVAILABLE.name) {
            markAppUnavailable(route)
        }

        recordHistory(appId, toolName, arguments, envelope, dur)
        return GatewayCallResult(envelope, rawResponse, dur)
    }

    suspend fun shutdown() = registryMutex.withLock { clearCatalog() }

    private fun clearCatalog() {
        disconnectAll()
        _apps.value = emptyList()
        _rejectedEndpoints.value = emptyList()
    }

    private fun disconnectAll() {
        allEndpoints.forEach { runCatching { it.disconnect() } }
        allEndpoints.clear()
        routesByAppId.clear()
    }

    private suspend fun markAppUnavailable(route: BoundRoute) = registryMutex.withLock {
        // A delayed failure from a retired binding must not disable its replacement.
        if (routesByAppId[route.app.appId] !== route) return@withLock
        _apps.value = _apps.value.map { app ->
            if (app == route.app) {
                app.copy(status = AppConnectionStatus.UNAVAILABLE, statusDetail = "tools/call failed: APP_UNAVAILABLE")
            } else app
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
                argumentKeys = arguments.keys.sorted(),
                success = envelope.isSuccess,
                errorCode = envelope.error?.code,
                errorType = envelope.error?.data?.errorType,
                replayed = replayed,
                durationMs = durationMs
            )
        )
    }

    private fun elapsedMs(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000L
}
