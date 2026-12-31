package com.paos.gateway

import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceResult
import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import com.paos.protocol.AapClient
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.AapCodec
import com.paos.protocol.AapConstants
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.CallerContext
import com.paos.protocol.JsonSchemaValidator
import com.paos.protocol.SideEffect
import com.paos.transport.binder.DispatchAuthorizationResult
import com.paos.transport.binder.PinnedBinderTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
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
    private val metadataCaller = CallerContext(callerId = gatewayCallerId, grantedPermissions = emptySet())
    private val catalog = EndpointCatalog(discovery, identityRegistryStore, metadataCaller)
    val apps = catalog.apps
    val connectingAppIds = catalog.connectingAppIds
    val rejectedEndpoints = catalog.rejectedEndpoints

    /** Verify installed components and retire removed/replaced bindings without binding a service. */
    suspend fun discoverApps(): List<DiscoveredApp> = ensureApps(emptySet())

    suspend fun ensureApps(
        appIds: Set<String>,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
    ): List<DiscoveredApp> = catalog.prepare(appIds, timeoutMs)

    suspend fun ensureAllApps(timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS): List<DiscoveredApp> =
        catalog.prepare(null, timeoutMs)

    /** Explicit user refresh, including revalidation of previously connected tool definitions. */
    suspend fun rescanApps(timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS): List<DiscoveredApp> =
        catalog.prepare(null, timeoutMs, force = true)

    /** Re-probe a dynamic manifest after the user returns from settings. Grants are unchanged. */
    suspend fun refreshConnectedApp(appId: String) {
        if (catalog.retireIdle(appId)) ensureApps(setOf(appId))
    }

    internal suspend fun currentApps(): List<DiscoveredApp> = catalog.current()

    internal suspend fun connectedApp(appId: String, scope: String) = catalog.candidate(appId)?.takeIf {
        it.status == AppConnectionStatus.CONNECTED && it.identity.grantScopeKey == scope
    }

    suspend fun releaseIdleConnections(exceptAppIds: Set<String> = emptySet()) = catalog.releaseIdle(exceptAppIds)

    suspend fun shutdown() = catalog.shutdown()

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
    ): String? = catalog.withRoute(appId) { route ->
        if (route == null || (expectedApp != null && expectedApp != route.app)) return@withRoute null
        val client = AapClient(route.transport)
        lateinit var desc: AppDescribeResult
        val env = route.endpoint.readMetadata(timeoutMs, firstLimitMs = 2_000L) {
            if (!catalog.isCurrent(route)) return@readMetadata AapResponseEnvelope.error(
                id = JsonNull, errorType = AapErrorType.APP_UNAVAILABLE, message = "Discovery changed"
            )
            client.describe(metadataCaller, timeoutMs = it) { value -> desc = value }
        }
        if (!env.isSuccess || !catalog.isCurrent(route)) return@withRoute null
        if (desc.appId != appId || desc.appVersion != route.app.appVersion ||
            AapConstants.PROTOCOL_VERSION !in desc.supportedProtocolVersions) {
            catalog.invalidate(route, "App identity or version changed")
            return@withRoute null
        }
        if (desc.instanceGeneration != route.app.instanceGeneration) {
            catalog.invalidate(route, "App data changed")
        }
        desc.instanceGeneration?.takeIf { it.isNotBlank() }
    }

    /**
     * A Binder may have died between planning and dispatch. Only an already authorized read
     * may rebind here. The previous descriptor constrains a fresh handshake, never dispatches.
     * A changed or missing manifest returns the original (non-callable) snapshot.
     */
    internal suspend fun resolveForCall(
        appId: String,
        toolName: String,
        timeoutMs: Long,
        requiredScope: String? = null
    ): DiscoveredApp? {
        val prior = catalog.candidate(appId) ?: return null
        if (requiredScope != null && requiredScope != prior.identity.grantScopeKey) return null
        if (prior.status != AppConnectionStatus.DISCONNECTED && prior.status != AppConnectionStatus.UNAVAILABLE) return prior
        val read = prior.tools.singleOrNull { it.name == toolName && it.sideEffect == SideEffect.READ_ONLY }
            ?: return prior
        if (!effectiveGrantsFor(prior.identity).containsAll(read.requiredPermissions)) return prior
        val current = withTimeoutOrNull(timeoutMs) {
            ensureApps(setOf(appId), timeoutMs).singleOrNull {
                it.appId == appId && it.status == AppConnectionStatus.CONNECTED
            }
        } ?: return prior
        return if (current == prior.copy(status = current.status, statusDetail = current.statusDetail)) current else prior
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
        expectedApp: DiscoveredApp? = null,
        verifyToolDefinition: Boolean = false,
        verificationBudgetMs: Long = 0L,
        callerAuthorizeAtDispatch: (() -> String?)? = null,
        onConfirmedNotDispatched: (() -> Unit)? = null
    ): GatewayCallResult {
        val started = System.nanoTime()
        val expected = expectedApp ?: resolveForCall(appId, toolName, timeoutMs)
        return catalog.withRoute(appId) { route ->
            invokeOnRoute(
                route, appId, toolName, arguments, idempotencyKey, protocolVersion, timeoutMs,
                expectedAppInstanceGeneration, expected, verifyToolDefinition, started,
                verificationBudgetMs, callerAuthorizeAtDispatch, onConfirmedNotDispatched
            )
        }
    }

    private suspend fun invokeOnRoute(
        route: BoundRoute?,
        appId: String,
        toolName: String,
        arguments: JsonObject,
        idempotencyKey: String?,
        protocolVersion: String,
        timeoutMs: Long,
        expectedAppInstanceGeneration: String?,
        expectedApp: DiscoveredApp?,
        verifyToolDefinition: Boolean,
        startedNs: Long,
        verificationBudgetMs: Long,
        callerAuthorizeAtDispatch: (() -> String?)?,
        onConfirmedNotDispatched: (() -> Unit)?
    ): GatewayCallResult {
        fun reject(type: AapErrorType, message: String, details: JsonObject? = null): GatewayCallResult {
            TaskTrace.current()?.record(TraceStage.DISPATCH, 0, TraceResult.NOT_SENT)
            val env = AapResponseEnvelope.error(
                id = JsonPrimitive("gw-${UUID.randomUUID()}"),
                errorType = type,
                message = message,
                details = buildJsonObject {
                    details?.forEach { (key, value) -> put(key, value) }
                    put("dispatched", false)
                    put("outcomeUnknown", false)
                }
            )
            val dur = elapsedMs(startedNs)
            recordHistory(appId, toolName, arguments, env, dur)
            return GatewayCallResult(env, AapCodec.encodeResponse(env), dur)
        }

        if (route == null) {
            val conflictExists = apps.value.any {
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

        val initialRevocationEpoch = permissionStore.revocationEpoch(route.app.identity, knownTool.requiredPermissions)

        fun authorizeAtDispatch(requestCaller: CallerContext): DispatchAuthorizationResult {
            if (requestCaller.callerId != gatewayCallerId) {
                return DispatchAuthorizationResult.Denied("Gateway denied call: caller identity mismatch")
            }
            val callerDenial = try {
                callerAuthorizeAtDispatch?.invoke()
            } catch (_: Exception) {
                "POLICY_CHECK_FAILED"
            }
            if (callerDenial != null) {
                return DispatchAuthorizationResult.Denied("Gateway denied call: $callerDenial")
            }
            if (route.retired || !route.endpoint.isConnected()) {
                return DispatchAuthorizationResult.Unavailable("The app route changed before dispatch")
            }
            val owner = try {
                identityRegistryStore.ownerPrincipalOf(route.endpoint.deviceId, route.app.appId)
            } catch (_: Exception) {
                return DispatchAuthorizationResult.Unavailable("Could not verify app identity ownership before dispatch")
            }
            if (owner != route.endpoint.principalId) {
                return DispatchAuthorizationResult.Unavailable("App identity ownership changed before dispatch")
            }
            if (permissionStore.loadFailed) {
                return DispatchAuthorizationResult.Denied("Gateway denied call: permission store unavailable")
            }
            val liveGranted = effectiveGrantsFor(route.app.identity)
            val missing = knownTool.requiredPermissions.filterNot { it in liveGranted }
            if (missing.isNotEmpty()) {
                return DispatchAuthorizationResult.Denied(
                    "Gateway denied call: missing permission(s) ${missing.joinToString()} for '$appId'",
                    missing
                )
            }
            // Read epoch AFTER grants so any revoke-then-regrant race while queued is rejected.
            if (permissionStore.revocationEpoch(route.app.identity, knownTool.requiredPermissions) != initialRevocationEpoch) {
                return DispatchAuthorizationResult.Denied(
                    "Gateway denied call: authorization for '$appId' was revoked before dispatch"
                )
            }
            return DispatchAuthorizationResult.Allowed(liveGranted)
        }

        fun checkAuthorization(requestCaller: CallerContext): Pair<Set<String>?, GatewayCallResult?> =
            when (val auth = authorizeAtDispatch(requestCaller)) {
                is DispatchAuthorizationResult.Allowed -> auth.grantedPermissions to null
                is DispatchAuthorizationResult.Denied -> null to reject(
                    AapErrorType.PERMISSION_DENIED,
                    auth.message,
                    if (auth.missingPermissions.isNotEmpty()) {
                        buildJsonObject {
                            put("missingPermissions", JsonArray(auth.missingPermissions.map { JsonPrimitive(it) }))
                        }
                    } else null
                )
                is DispatchAuthorizationResult.Unavailable -> null to reject(AapErrorType.APP_UNAVAILABLE, auth.message)
            }

        checkAuthorization(metadataCaller).second?.let { return it }
        val first = JsonSchemaValidator.validate(knownTool.inputSchema, arguments).firstOrNull()
        if (first != null) {
            return reject(
                AapErrorType.INVALID_ARGUMENTS,
                "Gateway inputSchema check failed at ${first.path}: ${first.message}",
                buildJsonObject { put("path", first.path) }
            )
        }

        val client = AapClient(route.transport)
        val extra = if (verifyToolDefinition) verificationBudgetMs.coerceIn(0L, AapConstants.DEFAULT_TIMEOUT_MS) else 0L
        fun remaining() = timeoutMs - elapsedMs(startedNs) + extra
        // Keep the requested business window intact when a separate reserve exists.
        // Direct clients without a reserve still share one end-to-end deadline.
        fun verificationRemaining() = (if (extra > 0) extra else timeoutMs) - elapsedMs(startedNs)
        val (caller, businessBudget) = try {
            // A provider may change its security declarations without dying. Never rely solely
            // on a candidate catalog or an approval made against an older tools/list.
            if (verifyToolDefinition) {
                val budget = minOf(timeoutMs, verificationRemaining())
                val reply = withTimeoutOrNull(budget) {
                    route.endpoint.readMetadata(budget) {
                        if (!catalog.isCurrent(route)) return@readMetadata AapResponseEnvelope.error(
                            id = JsonNull, errorType = AapErrorType.APP_UNAVAILABLE, message = "Discovery changed"
                        )
                        traceStage(TraceStage.MANIFEST) { client.confirmTools(metadataCaller, appId, route.app.tools, it, route.template) }
                    }
                }
                if (reply == null) return reject(AapErrorType.EXECUTION_TIMEOUT, "Manifest deadline reached before dispatch")
                if (!reply.isSuccess) {
                    catalog.invalidate(route, "Tool definitions changed or unavailable")
                    return reject(AapErrorType.APP_UNAVAILABLE, "Could not confirm the approved tool definition")
                }
            }

            onBeforeToolCallDispatchForTests?.invoke(appId, toolName)
            val installed = try {
                withTimeoutOrNull(verificationRemaining()) { route.endpoint.installMatches() }
                    ?: return reject(AapErrorType.EXECUTION_TIMEOUT, "Installation deadline reached before dispatch")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                false
            }
            if (!installed || !catalog.isCurrent(route)) {
                catalog.invalidate(route, "The app route changed before dispatch")
                return reject(AapErrorType.APP_UNAVAILABLE, "The app route changed before dispatch")
            }
            // A grant may have been revoked during validation. Re-verify right before entering IPC,
            // and ALSO bind live dispatch-boundary verification inside PinnedBinderTransport's post-queue
            // commit section so queued requests never cross Binder with stale permissions.
            val (granted, preQueueReject) = checkAuthorization(metadataCaller)
            if (preQueueReject != null || granted == null) return preQueueReject!!
            val budget = minOf(timeoutMs, remaining())
            if (budget <= 0) return reject(AapErrorType.EXECUTION_TIMEOUT, "Deadline reached before dispatch")
            CallerContext(callerId = gatewayCallerId, grantedPermissions = granted) to budget
        } catch (cancel: CancellationException) {
            onConfirmedNotDispatched?.invoke()
            throw cancel
        }
        val dispatchTransport = (route.transport as? PinnedBinderTransport)
            ?.withDispatchAuthorization(::authorizeAtDispatch, onConfirmedNotDispatched) ?: route.transport
        val callClient = if (dispatchTransport === route.transport) client else AapClient(dispatchTransport)
        val verified = traceStage(TraceStage.EXECUTION) { callClient.callToolDetailed(
            caller = caller,
            toolName = toolName,
            arguments = arguments,
            idempotencyKey = idempotencyKey,
            protocolVersion = protocolVersion,
            timeoutMs = businessBudget,
            expectedAppInstanceGeneration = expectedAppInstanceGeneration ?: route.app.instanceGeneration
        ) }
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

        // A delayed read from a retired, dead, drifted, or post-revocation route cannot become task evidence.
        // A matching validated write receipt, by contrast, still records a committed operation.
        if (envelope.isSuccess && knownTool.sideEffect == SideEffect.READ_ONLY) {
            if (!catalog.isCurrent(route)) {
                envelope = AapResponseEnvelope.error(
                    id = envelope.id, errorType = AapErrorType.APP_UNAVAILABLE,
                    message = "Read arrived from a retired connection",
                    details = buildJsonObject { put("dispatched", true); put("outcomeUnknown", false) }
                )
                rawResponse = AapCodec.encodeResponse(envelope)
            } else {
                when (val postReadAuth = authorizeAtDispatch(caller)) {
                    is DispatchAuthorizationResult.Allowed -> Unit
                    is DispatchAuthorizationResult.Denied -> {
                        envelope = AapResponseEnvelope.error(
                            id = envelope.id, errorType = AapErrorType.PERMISSION_DENIED,
                            message = postReadAuth.message,
                            details = buildJsonObject { put("dispatched", true); put("outcomeUnknown", false) }
                        )
                        rawResponse = AapCodec.encodeResponse(envelope)
                    }
                    is DispatchAuthorizationResult.Unavailable -> {
                        envelope = AapResponseEnvelope.error(
                            id = envelope.id, errorType = AapErrorType.APP_UNAVAILABLE,
                            message = postReadAuth.message,
                            details = buildJsonObject { put("dispatched", true); put("outcomeUnknown", false) }
                        )
                        rawResponse = AapCodec.encodeResponse(envelope)
                    }
                }
            }
        }
        val dur = elapsedMs(startedNs)

        val errorType = envelope.error?.data?.errorType
        if (errorType == AapErrorType.APP_UNAVAILABLE.name || errorType == AapErrorType.APP_INSTANCE_CHANGED.name) {
            catalog.invalidate(route, "tools/call failed: $errorType",
                transientLoss = errorType == AapErrorType.APP_UNAVAILABLE.name)
        }

        recordHistory(appId, toolName, arguments, envelope, dur)
        return GatewayCallResult(envelope, rawResponse, dur)
    }

    private fun recordHistory(
        appId: String,
        toolName: String,
        arguments: JsonObject,
        envelope: AapResponseEnvelope,
        durationMs: Long
    ) {
        val replayed = envelope.result?.get("replayed")?.jsonPrimitive?.booleanOrNull ?: false
        // This is the diagnostic history, not the durable write barrier. A storage
        // failure here must not destroy a verified reply or turn a refusal into doubt.
        try {
            traceStage(TraceStage.HISTORY) {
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
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // No raw arguments, results or exception messages in production logs.
        }
    }

    private fun elapsedMs(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000L
}
