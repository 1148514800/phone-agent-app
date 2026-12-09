package com.paos.agent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Identifies every entry point capable of triggering an external cloud model request.
 * All origins are governed uniformly by [ModelRoutingPolicy].
 */
enum class ModelRequestOrigin {
    FOREGROUND_CHAT,
    FOREGROUND_FALLBACK,
    BACKGROUND_PROACTIVE_AI,
    CONNECTION_TEST
}

/**
 * Immutable snapshot of live cloud-routing authorization state paired with a monotonic [revision].
 * Any mutation to [routingMode], [allowCloudFallbackInLocalFirst], [privacyRequiresLocalOnly],
 * or [cloudProviderFingerprint] increments [revision] immediately.
 */
data class ModelAuthorizationSnapshot(
    val revision: Long = 1L,
    val routingMode: ModelRoutingMode = ModelRoutingMode.CLOUD,
    val allowCloudFallbackInLocalFirst: Boolean = false,
    val privacyRequiresLocalOnly: Boolean = false,
    val cloudProviderFingerprint: String? = null
) {
    fun isCloudAllowedFor(
        origin: ModelRequestOrigin,
        expectedProviderFingerprint: String? = null,
        expectedRevision: Long? = null
    ): ModelPolicyDecision {
        if (expectedRevision != null && revision != expectedRevision) {
            return ModelPolicyDecision(
                allowed = false,
                reasonCode = "CLOUD_AUTH_REVOKED_OR_CHANGED",
                revoked = true,
                snapshot = this
            )
        }
        if (expectedProviderFingerprint != null && cloudProviderFingerprint != expectedProviderFingerprint) {
            return ModelPolicyDecision(
                allowed = false,
                reasonCode = "CLOUD_PROVIDER_IDENTITY_CHANGED",
                revoked = true,
                snapshot = this
            )
        }
        if (privacyRequiresLocalOnly) {
            return ModelPolicyDecision(
                allowed = false,
                reasonCode = "PRIVACY_REQUIRES_LOCAL_ONLY",
                revoked = false,
                snapshot = this
            )
        }
        return when (routingMode) {
            ModelRoutingMode.LOCAL -> ModelPolicyDecision(
                allowed = false,
                reasonCode = when (origin) {
                    ModelRequestOrigin.BACKGROUND_PROACTIVE_AI -> "STRICT_LOCAL_BACKGROUND_DEFERRED"
                    ModelRequestOrigin.CONNECTION_TEST -> "STRICT_LOCAL_BLOCKS_CONNECTION_TEST"
                    else -> "STRICT_LOCAL_MODE_BLOCKS_CLOUD"
                },
                revoked = false,
                snapshot = this
            )
            ModelRoutingMode.LOCAL_FIRST -> {
                if (!allowCloudFallbackInLocalFirst) {
                    ModelPolicyDecision(
                        allowed = false,
                        reasonCode = when (origin) {
                            ModelRequestOrigin.BACKGROUND_PROACTIVE_AI -> "LOCAL_FIRST_BACKGROUND_CLOUD_NOT_AUTHORIZED"
                            ModelRequestOrigin.CONNECTION_TEST -> "LOCAL_FIRST_BLOCKS_CONNECTION_TEST"
                            else -> "CLOUD_FALLBACK_NOT_AUTHORIZED"
                        },
                        revoked = false,
                        snapshot = this
                    )
                } else {
                    ModelPolicyDecision(
                        allowed = true,
                        reasonCode = "LOCAL_FIRST_CLOUD_AUTHORIZED",
                        revoked = false,
                        snapshot = this
                    )
                }
            }
            ModelRoutingMode.CLOUD,
            ModelRoutingMode.AUTO -> ModelPolicyDecision(
                allowed = true,
                reasonCode = if (routingMode == ModelRoutingMode.CLOUD) "CLOUD_MODE_AUTHORIZED" else "AUTO_CLOUD_AUTHORIZED",
                revoked = false,
                snapshot = this
            )
        }
    }
}

data class ModelPolicyDecision(
    val allowed: Boolean,
    val reasonCode: String,
    val revoked: Boolean = false,
    val snapshot: ModelAuthorizationSnapshot
)

/**
 * Unified, single source of truth governing whether an execution target is PERMITTED.
 *
 * Architectural separation (Phase 3.7.1 Section 3 & 4):
 * - [HybridModelRouter] decides which target is best suited for a task.
 * - [ModelRoutingPolicy] decides whether a target (especially any external Cloud LLM request)
 *   is currently AUTHORIZED, tracks monotonic authorization revisions, and notifies active
 *   callers/transports immediately upon revocation.
 */
interface ModelRoutingPolicy {
    val snapshot: StateFlow<ModelAuthorizationSnapshot>

    fun currentSnapshot(): ModelAuthorizationSnapshot = snapshot.value

    fun currentRevision(): Long = snapshot.value.revision

    fun evaluateCloudRequest(
        origin: ModelRequestOrigin,
        expectedProviderFingerprint: String? = null,
        expectedRevision: Long? = null
    ): ModelPolicyDecision = snapshot.value.isCloudAllowedFor(
        origin = origin,
        expectedProviderFingerprint = expectedProviderFingerprint,
        expectedRevision = expectedRevision
    )

    /**
     * Atomically evaluates cloud authorization under the policy state lock and executes [onAuthorized]
     * only if authorized. Eliminates check-then-act races between configuration revocation and request dispatch.
     */
    fun <T> withCloudAuthorizationGate(
        origin: ModelRequestOrigin,
        expectedProviderFingerprint: String? = null,
        expectedRevision: Long? = null,
        onDenied: (ModelPolicyDecision) -> T,
        onAuthorized: (ModelPolicyDecision) -> T
    ): T

    /**
     * Registers a synchronous listener invoked immediately when policy state changes.
     * Returns an unsubscribe handle.
     */
    fun addChangeListener(listener: (ModelAuthorizationSnapshot) -> Unit): () -> Unit
}

/**
 * Thread-safe default [ModelRoutingPolicy] implementation synchronized around a single lock
 * so policy mutations and cloud-dispatch authorization gates serialize cleanly without TOCTOU races.
 */
class DefaultModelRoutingPolicy(
    initialRoutingMode: ModelRoutingMode = ModelRoutingMode.CLOUD,
    initialAllowCloudFallbackInLocalFirst: Boolean = false,
    initialPrivacyRequiresLocalOnly: Boolean = false,
    initialCloudProviderFingerprint: String? = null
) : ModelRoutingPolicy {

    private val stateLock = Any()
    private val listeners = CopyOnWriteArrayList<(ModelAuthorizationSnapshot) -> Unit>()

    private val _snapshot = MutableStateFlow(
        ModelAuthorizationSnapshot(
            revision = 1L,
            routingMode = initialRoutingMode,
            allowCloudFallbackInLocalFirst = initialAllowCloudFallbackInLocalFirst,
            privacyRequiresLocalOnly = initialPrivacyRequiresLocalOnly,
            cloudProviderFingerprint = initialCloudProviderFingerprint
        )
    )
    override val snapshot: StateFlow<ModelAuthorizationSnapshot> = _snapshot.asStateFlow()

    fun update(
        routingMode: ModelRoutingMode? = null,
        allowCloudFallbackInLocalFirst: Boolean? = null,
        privacyRequiresLocalOnly: Boolean? = null,
        cloudProviderFingerprint: String? = null,
        updateProviderFingerprint: Boolean = false
    ): ModelAuthorizationSnapshot {
        val updated: ModelAuthorizationSnapshot? = synchronized(stateLock) {
            val cur = _snapshot.value
            val nextMode = routingMode ?: cur.routingMode
            val nextFallback = allowCloudFallbackInLocalFirst ?: cur.allowCloudFallbackInLocalFirst
            val nextPrivacy = privacyRequiresLocalOnly ?: cur.privacyRequiresLocalOnly
            val nextFp = if (updateProviderFingerprint) cloudProviderFingerprint else cur.cloudProviderFingerprint

            if (nextMode == cur.routingMode &&
                nextFallback == cur.allowCloudFallbackInLocalFirst &&
                nextPrivacy == cur.privacyRequiresLocalOnly &&
                nextFp == cur.cloudProviderFingerprint
            ) {
                null
            } else {
                val next = ModelAuthorizationSnapshot(
                    revision = cur.revision + 1L,
                    routingMode = nextMode,
                    allowCloudFallbackInLocalFirst = nextFallback,
                    privacyRequiresLocalOnly = nextPrivacy,
                    cloudProviderFingerprint = nextFp
                )
                _snapshot.value = next
                next
            }
        }
        if (updated != null) {
            for (listener in listeners) {
                runCatching { listener(updated) }
            }
            return updated
        }
        return _snapshot.value
    }

    override fun <T> withCloudAuthorizationGate(
        origin: ModelRequestOrigin,
        expectedProviderFingerprint: String?,
        expectedRevision: Long?,
        onDenied: (ModelPolicyDecision) -> T,
        onAuthorized: (ModelPolicyDecision) -> T
    ): T {
        val decision = synchronized(stateLock) {
            _snapshot.value.isCloudAllowedFor(
                origin = origin,
                expectedProviderFingerprint = expectedProviderFingerprint,
                expectedRevision = expectedRevision
            )
        }
        return if (decision.allowed) onAuthorized(decision) else onDenied(decision)
    }

    override fun addChangeListener(listener: (ModelAuthorizationSnapshot) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }
}

/**
 * Mandatory unified cloud-egress wrapper around ANY cloud [ModelProvider] (Phase 3.7.1 Section 3 & 4).
 *
 * Guarantees:
 * - Every `complete`, `completeStream`, and `testConnection` call is re-checked atomically against
 *   live [ModelRoutingPolicy] BEFORE touching the delegate transport.
 * - While a cloud request is in flight, any policy revocation immediately invokes
 *   [ModelProvider.cancelActiveRequest] on the delegate to abort active sockets/streams ASAP.
 * - Cannot be bypassed by foreground chat, fallback, background proactive tasks, or connection tests.
 */
class PolicyEnforcingCloudModelProvider(
    private val delegate: ModelProvider,
    private val policy: ModelRoutingPolicy,
    private val origin: ModelRequestOrigin,
    private val boundRevision: Long? = null
) : ModelProvider {

    private val activeRevocationReason = AtomicReference<String?>(null)

    override val providerName: String get() = delegate.providerName
    override val modelId: String get() = delegate.modelId
    override val providerFingerprint: String get() = delegate.providerFingerprint
    override val endpointHost: String get() = delegate.endpointHost
    override val streamingEnabled: Boolean get() = delegate.streamingEnabled
    override val capabilities: ModelCapabilities get() = delegate.capabilities

    override fun availabilityState(): ModelAvailabilityState {
        val decision = evaluateLive()
        return if (!decision.allowed) {
            ModelAvailabilityState.OFFLINE
        } else {
            delegate.availabilityState()
        }
    }

    fun evaluateLive(): ModelPolicyDecision = policy.evaluateCloudRequest(
        origin = origin,
        expectedProviderFingerprint = delegate.providerFingerprint,
        expectedRevision = boundRevision
    )

    override suspend fun complete(request: ModelRequest): ModelResult {
        return runGuarded {
            delegate.complete(request)
        }
    }

    override suspend fun completeStream(
        request: ModelRequest,
        onTextDelta: (String) -> Unit
    ): ModelResult {
        return runGuarded {
            delegate.completeStream(request) { delta ->
                val live = evaluateLive()
                if (!live.allowed) {
                    activeRevocationReason.compareAndSet(null, live.reasonCode)
                    delegate.cancelActiveRequest()
                } else {
                    onTextDelta(delta)
                }
            }
        }
    }

    override suspend fun testConnection(): ConnectionTestReport {
        val preDecision = policy.withCloudAuthorizationGate(
            origin = ModelRequestOrigin.CONNECTION_TEST,
            expectedProviderFingerprint = delegate.providerFingerprint,
            expectedRevision = boundRevision,
            onDenied = { it },
            onAuthorized = { it }
        )
        if (!preDecision.allowed) {
            return ConnectionTestReport(
                networkReachable = false,
                authValid = false,
                toolCallingSupported = false,
                summary = "Blocked by model routing policy (${preDecision.reasonCode}).",
                error = ModelError(
                    type = if (preDecision.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                    message = "Cloud connection test blocked: ${preDecision.reasonCode}"
                )
            )
        }
        val unregister = policy.addChangeListener { updated ->
            val check = updated.isCloudAllowedFor(
                origin = ModelRequestOrigin.CONNECTION_TEST,
                expectedProviderFingerprint = delegate.providerFingerprint,
                expectedRevision = boundRevision
            )
            if (!check.allowed) {
                activeRevocationReason.compareAndSet(null, check.reasonCode)
                delegate.cancelActiveRequest()
            }
        }
        return try {
            val report = delegate.testConnection()
            val revokedReason = activeRevocationReason.get()
            val postCheck = policy.evaluateCloudRequest(
                origin = ModelRequestOrigin.CONNECTION_TEST,
                expectedProviderFingerprint = delegate.providerFingerprint,
                expectedRevision = boundRevision
            )
            if (revokedReason != null || !postCheck.allowed) {
                val reason = revokedReason ?: postCheck.reasonCode
                ConnectionTestReport(
                    networkReachable = false,
                    authValid = false,
                    toolCallingSupported = false,
                    summary = "Cloud connection test aborted due to authorization change ($reason).",
                    error = ModelError(
                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                        message = "Cloud connection test aborted: $reason"
                    )
                )
            } else {
                report
            }
        } finally {
            unregister()
            activeRevocationReason.set(null)
        }
    }

    override fun cancelActiveRequest() {
        delegate.cancelActiveRequest()
    }

    override fun releaseResources() {
        delegate.releaseResources()
    }

    private suspend fun runGuarded(block: suspend () -> ModelResult): ModelResult {
        activeRevocationReason.set(null)
        // Register revocation listener BEFORE checking gate so concurrent revocation right after
        // gate evaluation is NEVER missed!
        val unregister = policy.addChangeListener { updated ->
            val check = updated.isCloudAllowedFor(
                origin = origin,
                expectedProviderFingerprint = delegate.providerFingerprint,
                expectedRevision = boundRevision
            )
            if (!check.allowed) {
                activeRevocationReason.compareAndSet(null, check.reasonCode)
                delegate.cancelActiveRequest()
            }
        }
        return try {
            val gateDenied: ModelResult? = policy.withCloudAuthorizationGate(
                origin = origin,
                expectedProviderFingerprint = delegate.providerFingerprint,
                expectedRevision = boundRevision,
                onDenied = { dec ->
                    ModelResult.Failure(
                        ModelError(
                            type = if (dec.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                            message = "Cloud model request blocked by policy: ${dec.reasonCode}",
                            retryable = false
                        )
                    )
                },
                onAuthorized = { null }
            )
            if (gateDenied != null) {
                return gateDenied
            }
            val result = block()
            val revokedReason = activeRevocationReason.get()
            if (revokedReason != null) {
                return ModelResult.Failure(
                    ModelError(
                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                        message = "Cloud model request aborted because authorization changed: $revokedReason",
                        retryable = false
                    )
                )
            }
            result
        } finally {
            unregister()
            activeRevocationReason.set(null)
        }
    }
}
