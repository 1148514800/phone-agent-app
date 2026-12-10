package com.paos.agent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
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
 * Explicit request-level permit lifecycle states (Phase 3.7.2 Section 3.2).
 *
 * Strictly distinguishes:
 * - [DENIED]: never obtained permission to send.
 * - [REGISTERED]: authorized & registered with cancel hook, but NOT YET entered network send.
 * - [IN_FLIGHT]: passed the linearized commit-to-send point (`tryEnterNetworkSend()`) and entered network I/O.
 * - [CANCELLED]: revoked or cancelled either before send (0 bytes sent) or during in-flight I/O (socket aborted).
 * - [COMPLETED]: finished and cleaned up from the active permit registry.
 */
enum class CloudRequestPermitState {
    DENIED,
    REGISTERED,
    IN_FLIGHT,
    CANCELLED,
    COMPLETED
}

/**
 * Authoritative health state of persisted cloud credentials & provider configuration (Phase 3.8.1 P1-02).
 * Any state other than [READY] globally blocks cloud requests & invalidates pre-existing tasks without
 * affecting local rules or on-device LLM execution.
 */
enum class CredentialStoreState {
    /** Persisted API key, bound endpoint, provider config, and credentialRevision are verified consistent. */
    READY,
    /** Credential or provider config mutation is currently in progress. */
    MUTATING,
    /** No valid cloud credential is currently bound (e.g., cleared or never configured). */
    UNAVAILABLE,
    /** A save/clear/config disk commit failed; in-memory SharedPreferences may have diverged from disk. */
    PERSISTENCE_UNCERTAIN
}

/**
 * Immutable snapshot of live cloud-routing authorization state paired with monotonic [revision],
 * [credentialRevision], and [credentialState] (Phase 3.7.1, 3.7.2 & 3.8.1 P1-02).
 *
 * Any mutation to [routingMode], [allowCloudFallbackInLocalFirst], [privacyRequiresLocalOnly],
 * [cloudProviderFingerprint], [credentialRevision], or [credentialState] increments [revision] immediately.
 * NEVER stores API keys or reversible credential material.
 */
data class ModelAuthorizationSnapshot(
    val revision: Long = 1L,
    val routingMode: ModelRoutingMode = ModelRoutingMode.CLOUD,
    val allowCloudFallbackInLocalFirst: Boolean = false,
    val privacyRequiresLocalOnly: Boolean = false,
    val cloudProviderFingerprint: String? = null,
    val credentialRevision: Long = 0L,
    val credentialState: CredentialStoreState = CredentialStoreState.READY
) {
    fun isCloudAllowedFor(
        origin: ModelRequestOrigin,
        expectedProviderFingerprint: String? = null,
        expectedRevision: Long? = null,
        expectedCredentialRevision: Long? = null
    ): ModelPolicyDecision {
        if (credentialState != CredentialStoreState.READY) {
            return ModelPolicyDecision(
                allowed = false,
                reasonCode = when (credentialState) {
                    CredentialStoreState.MUTATING -> "CREDENTIAL_MUTATION_IN_PROGRESS"
                    CredentialStoreState.PERSISTENCE_UNCERTAIN -> "CREDENTIAL_PERSISTENCE_UNCERTAIN"
                    CredentialStoreState.UNAVAILABLE -> "CREDENTIAL_UNAVAILABLE"
                    CredentialStoreState.READY -> "OK"
                },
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
        if (expectedCredentialRevision != null && credentialRevision != expectedCredentialRevision) {
            return ModelPolicyDecision(
                allowed = false,
                reasonCode = "CLOUD_CREDENTIAL_CHANGED",
                revoked = true,
                snapshot = this
            )
        }
        if (expectedRevision != null && revision != expectedRevision) {
            return ModelPolicyDecision(
                allowed = false,
                reasonCode = "CLOUD_AUTH_REVOKED_OR_CHANGED",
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
 * Immutable upper-bound cloud authorization ceiling captured at task creation time (Phase 3.7.2 Section 4.2).
 *
 * Security invariants:
 * - Runtime policy updates may ONLY restrict or revoke a task's cloud permission — NEVER expand it retroactively!
 * - Never stores plaintext API keys or reversible credential representations (only opaque [boundCredentialRevision]).
 * - Does NOT replace existing APP permissions, Tool schema checks, Memory egress, or Cloud Data Egress rules.
 */
data class TaskAuthorizationContext(
    val taskRunId: String,
    val origin: ModelRequestOrigin,
    val createdRoutingMode: ModelRoutingMode,
    val cloudAllowedAtCreation: Boolean,
    val cloudFallbackAllowedAtCreation: Boolean,
    val createdPolicyRevision: Long,
    val boundProviderFingerprint: String?,
    val boundCredentialRevision: Long,
    val createdAtEpochMs: Long = System.currentTimeMillis()
) {
    fun permitsOriginAtCreation(requestOrigin: ModelRequestOrigin): Boolean = when (requestOrigin) {
        ModelRequestOrigin.FOREGROUND_FALLBACK -> cloudFallbackAllowedAtCreation
        ModelRequestOrigin.FOREGROUND_CHAT -> cloudAllowedAtCreation
        ModelRequestOrigin.BACKGROUND_PROACTIVE_AI ->
            origin == ModelRequestOrigin.BACKGROUND_PROACTIVE_AI && cloudAllowedAtCreation
        ModelRequestOrigin.CONNECTION_TEST ->
            origin == ModelRequestOrigin.CONNECTION_TEST && cloudAllowedAtCreation
    }

    fun denialReasonForOriginAtCreation(requestOrigin: ModelRequestOrigin): String = when (requestOrigin) {
        ModelRequestOrigin.FOREGROUND_FALLBACK -> when (createdRoutingMode) {
            ModelRoutingMode.LOCAL -> "TASK_CREATED_IN_LOCAL_MODE_NO_CLOUD_FALLBACK"
            ModelRoutingMode.LOCAL_FIRST -> "TASK_CREATED_WITHOUT_CLOUD_FALLBACK_AUTH"
            else -> "TASK_CREATED_WITHOUT_CLOUD_AUTH"
        }
        ModelRequestOrigin.BACKGROUND_PROACTIVE_AI -> when (createdRoutingMode) {
            ModelRoutingMode.LOCAL -> "STRICT_LOCAL_BACKGROUND_DEFERRED"
            ModelRoutingMode.LOCAL_FIRST -> "LOCAL_FIRST_BACKGROUND_CLOUD_NOT_AUTHORIZED"
            else -> "TASK_CREATED_WITHOUT_CLOUD_AUTH"
        }
        ModelRequestOrigin.CONNECTION_TEST -> when (createdRoutingMode) {
            ModelRoutingMode.LOCAL -> "STRICT_LOCAL_BLOCKS_CONNECTION_TEST"
            ModelRoutingMode.LOCAL_FIRST -> "LOCAL_FIRST_BLOCKS_CONNECTION_TEST"
            else -> "TASK_CREATED_WITHOUT_CLOUD_AUTH"
        }
        else -> "TASK_CREATED_WITHOUT_CLOUD_AUTH"
    }
}

/**
 * Sticky runtime authorization handle wrapping an immutable [TaskAuthorizationContext].
 * Once [markRevoked] latches a revocation reason (e.g. mode change, fallback disabled, credential changed),
 * the task can NEVER regain cloud access even if the user later re-enables cloud mode (Section 4.3 Scenario D).
 */
class TaskAuthorizationHandle(
    val context: TaskAuthorizationContext
) {
    private val revokedReasonRef = AtomicReference<String?>(null)

    val revokedReason: String? get() = revokedReasonRef.get()
    val isRevoked: Boolean get() = revokedReasonRef.get() != null

    fun markRevoked(reasonCode: String) {
        revokedReasonRef.compareAndSet(null, reasonCode)
    }

    fun evaluateAgainst(
        liveSnapshot: ModelAuthorizationSnapshot,
        requestOrigin: ModelRequestOrigin = context.origin,
        expectedProviderFingerprint: String? = context.boundProviderFingerprint
    ): ModelPolicyDecision {
        val alreadyRevoked = revokedReasonRef.get()
        if (alreadyRevoked != null) {
            return ModelPolicyDecision(
                allowed = false,
                reasonCode = "TASK_CLOUD_AUTH_PERMANENTLY_REVOKED:$alreadyRevoked",
                revoked = true,
                snapshot = liveSnapshot
            )
        }
        if (!context.permitsOriginAtCreation(requestOrigin)) {
            return ModelPolicyDecision(
                allowed = false,
                reasonCode = context.denialReasonForOriginAtCreation(requestOrigin),
                revoked = false,
                snapshot = liveSnapshot
            )
        }
        val fpToCheck = expectedProviderFingerprint ?: context.boundProviderFingerprint
        val liveDecision = liveSnapshot.isCloudAllowedFor(
            origin = requestOrigin,
            expectedProviderFingerprint = fpToCheck,
            expectedRevision = context.createdPolicyRevision,
            expectedCredentialRevision = context.boundCredentialRevision
        )
        if (!liveDecision.allowed) {
            if (liveDecision.revoked || liveSnapshot.revision != context.createdPolicyRevision) {
                markRevoked(liveDecision.reasonCode)
            }
            return liveDecision
        }
        return liveDecision
    }
}

/**
 * Request-level permit returned by [ModelRoutingPolicy.acquireRequestPermit].
 * Provides a linearized commit-to-send transition ([tryEnterNetworkSend]), asynchronous cancellation
 * attachment ([attachCancelAction]), and leak-free cleanup ([completeOrRelease]).
 */
interface CloudRequestPermit {
    val requestId: String
    val taskRunId: String
    val origin: ModelRequestOrigin
    val policyRevision: Long
    val providerFingerprint: String?
    val credentialRevision: Long
    val state: CloudRequestPermitState
    val denialOrCancelReason: String?

    /** Attaches a non-blocking cancel hook (e.g., disconnecting an HttpURLConnection). */
    fun attachCancelAction(action: () -> Unit)

    /**
     * Exact linearization point between policy revocation and network transmission (Section 3.2).
     * Atomically transitions [CloudRequestPermitState.REGISTERED] -> [CloudRequestPermitState.IN_FLIGHT]
     * under the policy state lock ONLY if the permit and live policy remain valid.
     * Returns `false` if revoked/invalid (caller MUST NOT initiate network I/O).
     */
    fun tryEnterNetworkSend(): Boolean

    /** Checks whether this permit is still valid and not cancelled (non-blocking). */
    fun isStillValid(): Boolean

    /** Marks this permit cancelled (e.g. coroutine cancel/timeout) and triggers its cancel hook. */
    fun cancel(reasonCode: String)

    /** Finalizes and removes this permit from the active coordinator registry (idempotent). */
    fun completeOrRelease()
}

sealed class CloudRequestPermitResult {
    data class Granted(val permit: CloudRequestPermit) : CloudRequestPermitResult()
    data class Denied(val decision: ModelPolicyDecision) : CloudRequestPermitResult()
}

/**
 * Atomic credential snapshot binding an API key, its canonical bound endpoint URL,
 * and its opaque monotonic [credentialRevision].
 *
 * Security invariant: [toString] redacts [apiKey] so secret material can NEVER leak into logs or reports.
 */
data class BoundCredentialSnapshot(
    val apiKey: String,
    val boundBaseUrl: String,
    val credentialRevision: Long
) {
    override fun toString(): String =
        "BoundCredentialSnapshot(boundBaseUrl=$boundBaseUrl, credentialRevision=$credentialRevision, apiKey=[REDACTED])"
}

/**
 * Optional deterministic synchronization hooks for concurrency tests (null in production, zero overhead).
 * Allows tests to pause with latches/barriers at exact points between check, credential snapshot read,
 * permit registration, and the [CloudRequestPermit.tryEnterNetworkSend] linearization point.
 */
data class CloudDispatchTestHooks(
    val onBeforeReadCredentialSnapshot: (() -> Unit)? = null,
    val onAfterInitialCheckBeforeRegister: (() -> Unit)? = null,
    val onAfterPermitRegisteredBeforeSend: ((CloudRequestPermit) -> Unit)? = null,
    val onBeforeEnterNetworkSend: ((CloudRequestPermit) -> Unit)? = null,
    val onAfterEnterNetworkSend: ((CloudRequestPermit) -> Unit)? = null
)

/**
 * Unified, single source of truth governing whether an execution target is PERMITTED,
 * minting immutable [TaskAuthorizationHandle]s and linearized [CloudRequestPermit]s.
 */
interface ModelRoutingPolicy {
    val snapshot: StateFlow<ModelAuthorizationSnapshot>

    fun currentSnapshot(): ModelAuthorizationSnapshot = snapshot.value

    fun currentRevision(): Long = snapshot.value.revision

    fun currentCredentialRevision(): Long = snapshot.value.credentialRevision

    fun evaluateCloudRequest(
        origin: ModelRequestOrigin,
        expectedProviderFingerprint: String? = null,
        expectedRevision: Long? = null,
        expectedCredentialRevision: Long? = null
    ): ModelPolicyDecision = snapshot.value.isCloudAllowedFor(
        origin = origin,
        expectedProviderFingerprint = expectedProviderFingerprint,
        expectedRevision = expectedRevision,
        expectedCredentialRevision = expectedCredentialRevision
    )

    /**
     * Atomically captures an immutable [TaskAuthorizationHandle] from the live policy state.
     * Represents the MAXIMUM cloud authority this task may ever exercise.
     */
    fun createTaskAuthorization(
        taskRunId: String = "task-${UUID.randomUUID().toString().take(10)}",
        origin: ModelRequestOrigin,
        providerFingerprintOverride: String? = null
    ): TaskAuthorizationHandle

    /**
     * Step 1 & 2 of the linearized request lifecycle:
     * Validates both [taskAuth] and live policy under the coordinator lock, and if authorized,
     * registers a [CloudRequestPermit] in [CloudRequestPermitState.REGISTERED].
     */
    fun acquireRequestPermit(
        taskAuth: TaskAuthorizationHandle,
        requestOrigin: ModelRequestOrigin = taskAuth.context.origin,
        expectedProviderFingerprint: String? = taskAuth.context.boundProviderFingerprint,
        requestId: String = "req-${UUID.randomUUID().toString().take(12)}"
    ): CloudRequestPermitResult

    /** Cancels ONLY active permits belonging to [taskRunId] (never touches unrelated tasks!). */
    fun cancelPermitsForTask(taskRunId: String, reasonCode: String = "TASK_CANCELLED")

    /** Returns count of currently registered/in-flight permits (used to verify zero permit leaks). */
    fun activePermitCount(): Int

    /**
     * Backward-compatible gate helper delegating to the synchronized policy snapshot check.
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
 * Thread-safe default [ModelRoutingPolicy] implementation coordinating policy updates,
 * task authorization ceilings, and request-level [CloudRequestPermit]s around a single
 * non-blocking [stateLock].
 *
 * CRITICAL CONCURRENCY INVARIANT:
 * - [stateLock] protects ONLY fast in-memory state transitions (never held across network I/O!).
 * - Socket disconnection / cancel callbacks and listeners always execute strictly OUTSIDE [stateLock],
 *   so user revocation is NEVER blocked by slow connections or SSE reads.
 */
class DefaultModelRoutingPolicy(
    initialRoutingMode: ModelRoutingMode = ModelRoutingMode.CLOUD,
    initialAllowCloudFallbackInLocalFirst: Boolean = false,
    initialPrivacyRequiresLocalOnly: Boolean = false,
    initialCloudProviderFingerprint: String? = null,
    initialCredentialRevision: Long = 0L
) : ModelRoutingPolicy {

    private val stateLock = Any()
    private val listeners = CopyOnWriteArrayList<(ModelAuthorizationSnapshot) -> Unit>()
    private val activePermits = LinkedHashMap<String, ManagedCloudRequestPermit>()

    /**
     * Optional fast in-memory live credential revision supplier (e.g. `KeystoreSecretStore::credentialRevision`).
     * Closes the window between encrypted credential persistence and policy snapshot update without holding
     * [stateLock] across any disk or network I/O (Phase 3.8 Section 3.1).
     */
    @Volatile
    private var liveCredentialRevisionProvider: (() -> Long)? = null

    @Volatile
    private var liveCredentialStateProvider: (() -> CredentialStoreState)? = null

    fun bindLiveCredentialRevisionProvider(provider: (() -> Long)?) {
        liveCredentialRevisionProvider = provider
    }

    fun bindLiveCredentialStateProvider(provider: (() -> CredentialStoreState)?) {
        liveCredentialStateProvider = provider
    }

    /**
     * Global fail-closed invalidation on credential or provider config persistence failure (Phase 3.8.1 P1-02):
     * - Advances both policy [revision] and [credentialRevision] so even pre-existing tasks that have NOT
     *   yet acquired a [CloudRequestPermit] are immediately & permanently invalidated.
     * - Transitions [credentialState] to [newCredentialState] (blocking all cloud requests & new cloud task ceilings).
     * - Cancels & revokes all active permits (running cancel hooks outside [stateLock]).
     */
    fun invalidateCredentialsForPersistenceFailure(
        reasonCode: String,
        newCredentialState: CredentialStoreState = CredentialStoreState.PERSISTENCE_UNCERTAIN,
        newCredentialRevision: Long? = null
    ): ModelAuthorizationSnapshot {
        val hooks = mutableListOf<() -> Unit>()
        val next: ModelAuthorizationSnapshot
        synchronized(stateLock) {
            val cur = _snapshot.value
            val bumpedCredRev = maxOf(cur.credentialRevision + 1L, newCredentialRevision ?: (cur.credentialRevision + 1L))
            next = ModelAuthorizationSnapshot(
                revision = cur.revision + 1L,
                routingMode = cur.routingMode,
                allowCloudFallbackInLocalFirst = cur.allowCloudFallbackInLocalFirst,
                privacyRequiresLocalOnly = cur.privacyRequiresLocalOnly,
                cloudProviderFingerprint = null,
                credentialRevision = bumpedCredRev,
                credentialState = newCredentialState
            )
            _snapshot.value = next
            val iter = activePermits.entries.iterator()
            while (iter.hasNext()) {
                val permit = iter.next().value
                permit.taskAuth.markRevoked(reasonCode)
                val hook = permit.markCancelledLocked(reasonCode)
                if (hook != null) hooks.add(hook)
                iter.remove()
            }
        }
        for (h in hooks) {
            runCatching { h() }
        }
        listeners.forEach { listener -> runCatching { listener(next) } }
        return next
    }

    /** Cancels all active permits immediately (e.g., on credential persistence failure). */
    fun cancelAllActivePermits(reasonCode: String) {
        val hooks = mutableListOf<() -> Unit>()
        synchronized(stateLock) {
            val iter = activePermits.entries.iterator()
            while (iter.hasNext()) {
                val permit = iter.next().value
                permit.taskAuth.markRevoked(reasonCode)
                val hook = permit.markCancelledLocked(reasonCode)
                if (hook != null) hooks.add(hook)
                iter.remove()
            }
        }
        for (h in hooks) {
            runCatching { h() }
        }
    }

    private fun effectiveSnapshotLocked(): ModelAuthorizationSnapshot {
        val base = _snapshot.value
        val liveCredRev = liveCredentialRevisionProvider?.invoke()
        val liveCredState = liveCredentialStateProvider?.invoke()
        var effective = base
        if (liveCredRev != null && liveCredRev != effective.credentialRevision) {
            effective = effective.copy(credentialRevision = liveCredRev)
        }
        if (liveCredState != null && liveCredState != effective.credentialState) {
            effective = effective.copy(credentialState = liveCredState)
        }
        return effective
    }

    override fun currentSnapshot(): ModelAuthorizationSnapshot = synchronized(stateLock) {
        effectiveSnapshotLocked()
    }

    override fun currentCredentialRevision(): Long = synchronized(stateLock) {
        effectiveSnapshotLocked().credentialRevision
    }

    private val _snapshot = MutableStateFlow(
        ModelAuthorizationSnapshot(
            revision = 1L,
            routingMode = initialRoutingMode,
            allowCloudFallbackInLocalFirst = initialAllowCloudFallbackInLocalFirst,
            privacyRequiresLocalOnly = initialPrivacyRequiresLocalOnly,
            cloudProviderFingerprint = initialCloudProviderFingerprint,
            credentialRevision = initialCredentialRevision
        )
    )
    override val snapshot: StateFlow<ModelAuthorizationSnapshot> = _snapshot.asStateFlow()

    fun update(
        routingMode: ModelRoutingMode? = null,
        allowCloudFallbackInLocalFirst: Boolean? = null,
        privacyRequiresLocalOnly: Boolean? = null,
        cloudProviderFingerprint: String? = null,
        updateProviderFingerprint: Boolean = false,
        credentialRevision: Long? = null,
        credentialState: CredentialStoreState? = null
    ): ModelAuthorizationSnapshot {
        val cancelActionsToRun = mutableListOf<() -> Unit>()
        val updated: ModelAuthorizationSnapshot? = synchronized(stateLock) {
            val cur = _snapshot.value
            val nextMode = routingMode ?: cur.routingMode
            val nextFallback = allowCloudFallbackInLocalFirst ?: cur.allowCloudFallbackInLocalFirst
            val nextPrivacy = privacyRequiresLocalOnly ?: cur.privacyRequiresLocalOnly
            val nextFp = if (updateProviderFingerprint) cloudProviderFingerprint else cur.cloudProviderFingerprint
            val nextCredRev = credentialRevision ?: cur.credentialRevision
            val nextCredState = credentialState ?: cur.credentialState

            if (nextMode == cur.routingMode &&
                nextFallback == cur.allowCloudFallbackInLocalFirst &&
                nextPrivacy == cur.privacyRequiresLocalOnly &&
                nextFp == cur.cloudProviderFingerprint &&
                nextCredRev == cur.credentialRevision &&
                nextCredState == cur.credentialState
            ) {
                null
            } else {
                val next = ModelAuthorizationSnapshot(
                    revision = cur.revision + 1L,
                    routingMode = nextMode,
                    allowCloudFallbackInLocalFirst = nextFallback,
                    privacyRequiresLocalOnly = nextPrivacy,
                    cloudProviderFingerprint = nextFp,
                    credentialRevision = nextCredRev,
                    credentialState = nextCredState
                )
                _snapshot.value = next

                // Linearized revocation: invalidate & detach any active permit whose authorization
                // is no longer satisfied by `next`, collecting cancel hooks to run OUTSIDE stateLock!
                val iter = activePermits.entries.iterator()
                while (iter.hasNext()) {
                    val permit = iter.next().value
                    val check = permit.taskAuth.evaluateAgainst(
                        liveSnapshot = next,
                        requestOrigin = permit.origin,
                        expectedProviderFingerprint = permit.providerFingerprint
                    )
                    if (!check.allowed) {
                        val hook = permit.markCancelledLocked(check.reasonCode)
                        if (hook != null) {
                            cancelActionsToRun.add(hook)
                        }
                        iter.remove()
                    }
                }
                next
            }
        }

        // Execute socket/transport cancellations strictly OUTSIDE stateLock so revocation never blocks!
        for (action in cancelActionsToRun) {
            runCatching { action() }
        }

        if (updated != null) {
            for (listener in listeners) {
                runCatching { listener(updated) }
            }
            return updated
        }
        return _snapshot.value
    }

    override fun createTaskAuthorization(
        taskRunId: String,
        origin: ModelRequestOrigin,
        providerFingerprintOverride: String?
    ): TaskAuthorizationHandle = synchronized(stateLock) {
        val snap = effectiveSnapshotLocked()
        val boundFp = providerFingerprintOverride ?: snap.cloudProviderFingerprint
        val cloudAllowed = snap.isCloudAllowedFor(origin, expectedProviderFingerprint = boundFp).allowed
        val fallbackAllowed = origin != ModelRequestOrigin.BACKGROUND_PROACTIVE_AI &&
            origin != ModelRequestOrigin.CONNECTION_TEST &&
            !snap.privacyRequiresLocalOnly &&
            (snap.routingMode == ModelRoutingMode.AUTO ||
                (snap.routingMode == ModelRoutingMode.LOCAL_FIRST && snap.allowCloudFallbackInLocalFirst))
        TaskAuthorizationHandle(
            TaskAuthorizationContext(
                taskRunId = taskRunId,
                origin = origin,
                createdRoutingMode = snap.routingMode,
                cloudAllowedAtCreation = cloudAllowed,
                cloudFallbackAllowedAtCreation = fallbackAllowed,
                createdPolicyRevision = snap.revision,
                boundProviderFingerprint = boundFp,
                boundCredentialRevision = snap.credentialRevision
            )
        )
    }

    override fun acquireRequestPermit(
        taskAuth: TaskAuthorizationHandle,
        requestOrigin: ModelRequestOrigin,
        expectedProviderFingerprint: String?,
        requestId: String
    ): CloudRequestPermitResult = synchronized(stateLock) {
        val live = effectiveSnapshotLocked()
        val decision = taskAuth.evaluateAgainst(
            liveSnapshot = live,
            requestOrigin = requestOrigin,
            expectedProviderFingerprint = expectedProviderFingerprint
        )
        if (!decision.allowed) {
            return@synchronized CloudRequestPermitResult.Denied(decision)
        }
        val permit = ManagedCloudRequestPermit(
            requestId = requestId,
            taskAuth = taskAuth,
            origin = requestOrigin,
            policyRevision = live.revision,
            providerFingerprint = expectedProviderFingerprint ?: taskAuth.context.boundProviderFingerprint,
            credentialRevision = live.credentialRevision
        )
        activePermits[requestId] = permit
        CloudRequestPermitResult.Granted(permit)
    }

    override fun cancelPermitsForTask(taskRunId: String, reasonCode: String) {
        val hooks = mutableListOf<() -> Unit>()
        synchronized(stateLock) {
            val iter = activePermits.entries.iterator()
            while (iter.hasNext()) {
                val permit = iter.next().value
                if (permit.taskRunId == taskRunId) {
                    val hook = permit.markCancelledLocked(reasonCode)
                    if (hook != null) hooks.add(hook)
                    iter.remove()
                }
            }
        }
        for (h in hooks) {
            runCatching { h() }
        }
    }

    override fun activePermitCount(): Int = synchronized(stateLock) { activePermits.size }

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

    private inner class ManagedCloudRequestPermit(
        override val requestId: String,
        val taskAuth: TaskAuthorizationHandle,
        override val origin: ModelRequestOrigin,
        override val policyRevision: Long,
        override val providerFingerprint: String?,
        override val credentialRevision: Long
    ) : CloudRequestPermit {

        override val taskRunId: String get() = taskAuth.context.taskRunId

        @Volatile
        private var currentState: CloudRequestPermitState = CloudRequestPermitState.REGISTERED

        @Volatile
        private var cancelReason: String? = null

        private var cancelHook: (() -> Unit)? = null
        private var cancelHookInvoked: Boolean = false

        override val state: CloudRequestPermitState get() = currentState
        override val denialOrCancelReason: String? get() = cancelReason

        fun markCancelledLocked(reasonCode: String): (() -> Unit)? {
            if (currentState == CloudRequestPermitState.COMPLETED) return null
            currentState = CloudRequestPermitState.CANCELLED
            if (cancelReason == null) cancelReason = reasonCode
            val hook = cancelHook
            return if (hook != null && !cancelHookInvoked) {
                cancelHookInvoked = true
                hook
            } else {
                null
            }
        }

        override fun attachCancelAction(action: () -> Unit) {
            val invokeImmediately = synchronized(stateLock) {
                cancelHook = action
                if (currentState == CloudRequestPermitState.CANCELLED && !cancelHookInvoked) {
                    cancelHookInvoked = true
                    true
                } else {
                    false
                }
            }
            if (invokeImmediately) {
                runCatching { action() }
            }
        }

        override fun tryEnterNetworkSend(): Boolean {
            val hookToCancel: (() -> Unit)? = synchronized(stateLock) {
                if (currentState != CloudRequestPermitState.REGISTERED) {
                    return@synchronized null
                }
                val live = effectiveSnapshotLocked()
                val check = taskAuth.evaluateAgainst(
                    liveSnapshot = live,
                    requestOrigin = origin,
                    expectedProviderFingerprint = providerFingerprint
                )
                if (!check.allowed || live.revision != policyRevision || live.credentialRevision != credentialRevision) {
                    val reason = when {
                        !check.allowed -> check.reasonCode
                        live.credentialRevision != credentialRevision -> "CLOUD_CREDENTIAL_CHANGED"
                        else -> "CLOUD_AUTH_REVOKED_OR_CHANGED"
                    }
                    taskAuth.markRevoked(reason)
                    val h = markCancelledLocked(reason)
                    activePermits.remove(requestId)
                    return@synchronized h ?: NOOP_CANCEL_SENTINEL
                }
                currentState = CloudRequestPermitState.IN_FLIGHT
                return true
            }
            if (hookToCancel != null && hookToCancel !== NOOP_CANCEL_SENTINEL) {
                runCatching { hookToCancel() }
            }
            return false
        }

        override fun isStillValid(): Boolean = synchronized(stateLock) {
            if (currentState != CloudRequestPermitState.REGISTERED && currentState != CloudRequestPermitState.IN_FLIGHT) {
                return@synchronized false
            }
            val live = effectiveSnapshotLocked()
            val check = taskAuth.evaluateAgainst(
                liveSnapshot = live,
                requestOrigin = origin,
                expectedProviderFingerprint = providerFingerprint
            )
            check.allowed && live.revision == policyRevision && live.credentialRevision == credentialRevision
        }

        override fun cancel(reasonCode: String) {
            val hook = synchronized(stateLock) {
                val h = markCancelledLocked(reasonCode)
                activePermits.remove(requestId)
                h
            }
            if (hook != null) {
                runCatching { hook() }
            }
        }

        override fun completeOrRelease() {
            synchronized(stateLock) {
                if (currentState == CloudRequestPermitState.REGISTERED || currentState == CloudRequestPermitState.IN_FLIGHT) {
                    currentState = CloudRequestPermitState.COMPLETED
                }
                activePermits.remove(requestId)
                cancelHook = null
            }
        }
    }

    companion object {
        private val NOOP_CANCEL_SENTINEL: () -> Unit = {}
    }
}

/**
 * Mandatory unified cloud-egress wrapper around ANY cloud [ModelProvider] (Phase 3.7.1 & Phase 3.7.2).
 *
 * Guarantees:
 * - Binds every request to an immutable [TaskAuthorizationHandle] (preventing retroactive permission
 *   expansion and post-revocation resurrection).
 * - When wrapping a delegate that does NOT natively acquire [CloudRequestPermit]s (e.g. a Fake/Test provider),
 *   acquires, linearizes (`tryEnterNetworkSend`), cancels on revocation, and releases a request permit around
 *   every `complete`, `completeStream`, and `testConnection` invocation!
 * - When wrapping a permit-aware transport (such as `OpenAiCompatibleModelProvider`), delegates per-HTTP-request
 *   permit acquisition (including Stage 1, Stage 3, and non-streaming fallback!) directly to the transport so
 *   the linearization point sits immediately before socket transmission!
 */
interface PermitAwareCloudModelProvider : ModelProvider {
    suspend fun completeWithPermit(
        request: ModelRequest,
        taskAuth: TaskAuthorizationHandle,
        requestOrigin: ModelRequestOrigin,
        policy: ModelRoutingPolicy? = null,
        testHooks: CloudDispatchTestHooks? = null
    ): ModelResult
    suspend fun completeStreamWithPermit(
        request: ModelRequest,
        taskAuth: TaskAuthorizationHandle,
        requestOrigin: ModelRequestOrigin,
        onTextDelta: (String) -> Unit,
        policy: ModelRoutingPolicy? = null,
        testHooks: CloudDispatchTestHooks? = null
    ): ModelResult
    suspend fun testConnectionWithPermit(
        taskAuth: TaskAuthorizationHandle,
        policy: ModelRoutingPolicy? = null,
        testHooks: CloudDispatchTestHooks? = null
    ): ConnectionTestReport
}

class PolicyEnforcingCloudModelProvider(
    private val delegate: ModelProvider,
    private val policy: ModelRoutingPolicy,
    private val origin: ModelRequestOrigin,
    private val boundRevision: Long? = null,
    taskAuthorization: TaskAuthorizationHandle? = null,
    private val testHooks: CloudDispatchTestHooks? = null
) : ModelProvider {

    val taskAuth: TaskAuthorizationHandle = taskAuthorization ?: policy.createTaskAuthorization(
        origin = origin,
        providerFingerprintOverride = delegate.providerFingerprint
    ).let { created ->
        if (boundRevision != null && created.context.createdPolicyRevision != boundRevision) {
            TaskAuthorizationHandle(created.context.copy(createdPolicyRevision = boundRevision))
        } else {
            created
        }
    }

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

    fun evaluateLive(): ModelPolicyDecision = taskAuth.evaluateAgainst(
        liveSnapshot = policy.currentSnapshot(),
        requestOrigin = origin,
        expectedProviderFingerprint = delegate.providerFingerprint
    )

    override suspend fun complete(request: ModelRequest): ModelResult {
        if (delegate is PermitAwareCloudModelProvider) {
            return delegate.completeWithPermit(request, taskAuth, origin, policy, testHooks)
        }
        return runWithDelegatePermit { permit ->
            delegate.complete(request)
        }
    }

    override suspend fun completeStream(
        request: ModelRequest,
        onTextDelta: (String) -> Unit
    ): ModelResult {
        if (delegate is PermitAwareCloudModelProvider) {
            return delegate.completeStreamWithPermit(request, taskAuth, origin, onTextDelta, policy, testHooks)
        }
        return runWithDelegatePermit { permit ->
            delegate.completeStream(request) { delta ->
                if (!permit.isStillValid()) {
                    permit.cancel("CLOUD_AUTH_REVOKED_MID_STREAM")
                } else {
                    onTextDelta(delta)
                }
            }
        }
    }

    override suspend fun testConnection(): ConnectionTestReport {
        if (delegate is PermitAwareCloudModelProvider) {
            return delegate.testConnectionWithPermit(taskAuth, policy, testHooks)
        }
        val testTaskAuth = if (taskAuth.context.origin == ModelRequestOrigin.CONNECTION_TEST) {
            taskAuth
        } else {
            policy.createTaskAuthorization(
                taskRunId = taskAuth.context.taskRunId,
                origin = ModelRequestOrigin.CONNECTION_TEST,
                providerFingerprintOverride = delegate.providerFingerprint
            )
        }
        val preCheck = testTaskAuth.evaluateAgainst(
            liveSnapshot = policy.currentSnapshot(),
            requestOrigin = ModelRequestOrigin.CONNECTION_TEST,
            expectedProviderFingerprint = delegate.providerFingerprint
        )
        if (!preCheck.allowed) {
            return ConnectionTestReport(
                networkReachable = false,
                authValid = false,
                toolCallingSupported = false,
                summary = "Blocked by model routing policy (${preCheck.reasonCode}).",
                error = ModelError(
                    type = if (preCheck.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                    message = "Cloud connection test blocked: ${preCheck.reasonCode}"
                )
            )
        }
        testHooks?.onAfterInitialCheckBeforeRegister?.invoke()
        val permitRes = policy.acquireRequestPermit(
            taskAuth = testTaskAuth,
            requestOrigin = ModelRequestOrigin.CONNECTION_TEST,
            expectedProviderFingerprint = delegate.providerFingerprint
        )
        if (permitRes is CloudRequestPermitResult.Denied) {
            return ConnectionTestReport(
                networkReachable = false,
                authValid = false,
                toolCallingSupported = false,
                summary = "Blocked by model routing policy (${permitRes.decision.reasonCode}).",
                error = ModelError(
                    type = if (permitRes.decision.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                    message = "Cloud connection test blocked: ${permitRes.decision.reasonCode}"
                )
            )
        }
        val permit = (permitRes as CloudRequestPermitResult.Granted).permit
        return try {
            permit.attachCancelAction { delegate.cancelActiveRequest() }
            testHooks?.onAfterPermitRegisteredBeforeSend?.invoke(permit)
            testHooks?.onBeforeEnterNetworkSend?.invoke(permit)
            if (!permit.tryEnterNetworkSend()) {
                val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_OR_CHANGED"
                return ConnectionTestReport(
                    networkReachable = false,
                    authValid = false,
                    toolCallingSupported = false,
                    summary = "Cloud connection test aborted before send ($reason).",
                    error = ModelError(
                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                        message = "Cloud connection test aborted: $reason"
                    )
                )
            }
            testHooks?.onAfterEnterNetworkSend?.invoke(permit)
            val report = delegate.testConnection()
            if (permit.state == CloudRequestPermitState.CANCELLED || !permit.isStillValid()) {
                val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_OR_CHANGED"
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
            permit.completeOrRelease()
        }
    }

    override fun cancelActiveRequest() {
        policy.cancelPermitsForTask(taskAuth.context.taskRunId, "REQUEST_CANCELLED_BY_CALLER")
        delegate.cancelActiveRequest()
    }

    override fun releaseResources() {
        policy.cancelPermitsForTask(taskAuth.context.taskRunId, "PROVIDER_RELEASED")
        delegate.releaseResources()
    }

    private suspend fun runWithDelegatePermit(block: suspend (CloudRequestPermit) -> ModelResult): ModelResult {
        val preCheck = evaluateLive()
        if (!preCheck.allowed) {
            return ModelResult.Failure(
                ModelError(
                    type = if (preCheck.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                    message = "Cloud model request blocked by policy: ${preCheck.reasonCode}",
                    retryable = false
                )
            )
        }
        testHooks?.onAfterInitialCheckBeforeRegister?.invoke()
        val permitRes = policy.acquireRequestPermit(
            taskAuth = taskAuth,
            requestOrigin = origin,
            expectedProviderFingerprint = delegate.providerFingerprint
        )
        if (permitRes is CloudRequestPermitResult.Denied) {
            val dec = permitRes.decision
            return ModelResult.Failure(
                ModelError(
                    type = if (dec.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                    message = "Cloud model request blocked by policy: ${dec.reasonCode}",
                    retryable = false
                )
            )
        }
        val permit = (permitRes as CloudRequestPermitResult.Granted).permit
        return try {
            permit.attachCancelAction { delegate.cancelActiveRequest() }
            testHooks?.onAfterPermitRegisteredBeforeSend?.invoke(permit)
            testHooks?.onBeforeEnterNetworkSend?.invoke(permit)
            if (!permit.tryEnterNetworkSend()) {
                val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_OR_CHANGED"
                return ModelResult.Failure(
                    ModelError(
                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                        message = "Cloud model request blocked before send: $reason",
                        retryable = false
                    )
                )
            }
            testHooks?.onAfterEnterNetworkSend?.invoke(permit)
            val result = block(permit)
            if (permit.state == CloudRequestPermitState.CANCELLED || !permit.isStillValid()) {
                val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_OR_CHANGED"
                return ModelResult.Failure(
                    ModelError(
                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                        message = "Cloud model request aborted because authorization changed: $reason",
                        retryable = false
                    )
                )
            }
            result
        } finally {
            permit.completeOrRelease()
        }
    }
}
