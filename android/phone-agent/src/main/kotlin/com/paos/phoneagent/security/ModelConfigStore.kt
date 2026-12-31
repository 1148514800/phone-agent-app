package com.paos.phoneagent.security

import android.content.Context
import android.content.SharedPreferences
import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.CredentialStoreState
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelRoutingPolicy
import com.paos.agent.core.PendingWriteJournal
import com.paos.agent.core.PersistedPendingWriteSummary
import com.paos.agent.core.PolicyEnforcingCloudModelProvider
import com.paos.agent.core.TaskAuthorizationHandle
import com.paos.model.openai.ModelProviderConfig
import com.paos.model.openai.OpenAiCompatibleModelProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class ModelConfigState(
    val config: ModelProviderConfig? = null,
    val hasBoundApiKey: Boolean = false,
    val credentialRevision: Long = 0L,
    val credentialState: CredentialStoreState = CredentialStoreState.UNAVAILABLE
) {
    val isReady: Boolean
        get() = credentialState == CredentialStoreState.READY &&
            config != null && config.validateEndpointSecurity() == null &&
            config.modelId.isNotBlank() && hasBoundApiKey
}

/**
 * Persists non-secret ModelProviderConfig alongside Keystore-protected API key binding, opaque
 * [ModelConfigState.credentialRevision], and fail-closed [CredentialStoreState] (Phase 3.8.1 P1-02).
 *
 * Security properties:
 * - Switching baseUrl (case-preserving path) or providerName clears & bumps credentialRevision.
 * - Rotating, saving, or clearing ONLY the API key bumps credentialRevision and immediately
 *   invalidates all prior cloud authorizations & active request permits via [routingPolicy].
 * - On ANY credential or provider config persistence failure (`commit() == false` or exception),
 *   globally invalidates ALL pre-existing tasks (registered or unregistered) via
 *   [DefaultModelRoutingPolicy.invalidateCredentialsForPersistenceFailure] and enters
 *   [CredentialStoreState.PERSISTENCE_UNCERTAIN] until a full verified re-save succeeds.
 */
class ModelConfigStore(
    context: Context?,
    private val secretStore: KeystoreSecretStore,
    private val routingPolicy: DefaultModelRoutingPolicy? = null,
    private val prefsOverride: SharedPreferences? = null
) {
    private val prefs: SharedPreferences? =
        prefsOverride ?: context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutationLock = Any()

    /** Deterministic test hook fired right after API key persistence commits, BEFORE policy.update runs. */
    @Volatile
    internal var onAfterKeySavedBeforePolicyUpdateForTests: (() -> Unit)? = null

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<ModelConfigState> = _state.asStateFlow()

    init {
        routingPolicy?.bindLiveCredentialRevisionProvider { secretStore.credentialRevision() }
        routingPolicy?.bindLiveCredentialStateProvider { effectiveCredentialState() }
        val cur = _state.value
        routingPolicy?.update(
            cloudProviderFingerprint = if (cur.isReady) cur.config?.computeFingerprint() else null,
            updateProviderFingerprint = true,
            credentialRevision = cur.credentialRevision,
            credentialState = cur.credentialState
        )
    }

    private fun effectiveCredentialState(): CredentialStoreState {
        val secretState = secretStore.credentialState()
        val storeState = _state.value.credentialState
        return when {
            secretState == CredentialStoreState.PERSISTENCE_UNCERTAIN ||
                storeState == CredentialStoreState.PERSISTENCE_UNCERTAIN -> CredentialStoreState.PERSISTENCE_UNCERTAIN
            secretState == CredentialStoreState.MUTATING ||
                storeState == CredentialStoreState.MUTATING -> CredentialStoreState.MUTATING
            secretState != CredentialStoreState.READY -> secretState
            else -> storeState
        }
    }

    fun saveConfig(newConfig: ModelProviderConfig, newApiKey: String?): Result<ModelConfigState> = synchronized(mutationLock) {
        val secError = newConfig.validateEndpointSecurity()
        if (secError != null) return Result.failure(IllegalArgumentException(secError))
        if (newConfig.modelId.isBlank()) return Result.failure(IllegalArgumentException("Model ID must not be blank."))

        val canonicalConfig = newConfig.copy(
            providerName = newConfig.providerName.trim(),
            baseUrl = newConfig.normalizedBaseUrl(),
            modelId = newConfig.modelId.trim()
        )
        val previous = _state.value.config
        val endpointChanged = previous != null && (
            previous.normalizedBaseUrl() != canonicalConfig.normalizedBaseUrl() ||
                previous.providerName.trim() != canonicalConfig.providerName.trim()
            )
        val wasUncertain = _state.value.credentialState == CredentialStoreState.PERSISTENCE_UNCERTAIN ||
            secretStore.credentialState() == CredentialStoreState.PERSISTENCE_UNCERTAIN

        val trimmedKey = newApiKey?.trim().orEmpty()
        if (wasUncertain && trimmedKey.isEmpty()) {
            return Result.failure(
                IllegalStateException(
                    "Credential persistence state is uncertain. Please re-enter the API Key and save again to restore cloud access."
                )
            )
        }

        if (trimmedKey.isNotEmpty()) {
            val saved = runCatching {
                secretStore.saveApiKey(trimmedKey, canonicalConfig.normalizedBaseUrl())
            }.getOrDefault(false)
            if (!saved) {
                val bumpedRev = if (secretStore.credentialState() == CredentialStoreState.PERSISTENCE_UNCERTAIN) {
                    secretStore.credentialRevision()
                } else {
                    secretStore.markPersistenceUncertain()
                }
                _state.value = _state.value.copy(
                    hasBoundApiKey = false,
                    credentialRevision = bumpedRev,
                    credentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN
                )
                routingPolicy?.invalidateCredentialsForPersistenceFailure(
                    reasonCode = "CREDENTIAL_PERSISTENCE_FAILED",
                    newCredentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN,
                    newCredentialRevision = bumpedRev
                )
                return Result.failure(IllegalStateException("Failed to persist encrypted API Key securely. Cloud access disabled until re-configured."))
            }
            onAfterKeySavedBeforePolicyUpdateForTests?.invoke()
        } else if (endpointChanged) {
            val cleared = runCatching { secretStore.clearApiKey() }.getOrDefault(false)
            if (!cleared) {
                val bumpedRev = if (secretStore.credentialState() == CredentialStoreState.PERSISTENCE_UNCERTAIN) {
                    secretStore.credentialRevision()
                } else {
                    secretStore.markPersistenceUncertain()
                }
                _state.value = _state.value.copy(
                    hasBoundApiKey = false,
                    credentialRevision = bumpedRev,
                    credentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN
                )
                routingPolicy?.invalidateCredentialsForPersistenceFailure(
                    reasonCode = "CREDENTIAL_CLEAR_FAILED",
                    newCredentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN,
                    newCredentialRevision = bumpedRev
                )
            } else {
                val clearedState = loadState().copy(
                    hasBoundApiKey = false,
                    credentialState = CredentialStoreState.UNAVAILABLE
                )
                _state.value = clearedState
                routingPolicy?.update(
                    cloudProviderFingerprint = null,
                    updateProviderFingerprint = true,
                    credentialRevision = clearedState.credentialRevision,
                    credentialState = CredentialStoreState.UNAVAILABLE
                )
            }
            return Result.failure(
                IllegalArgumentException(
                    "Provider or API Base URL changed. Please re-enter the API Key to confirm credential binding for the new endpoint."
                )
            )
        }

        val configSaved = runCatching {
            prefs?.edit()
                ?.putString(KEY_CONFIG, json.encodeToString(canonicalConfig))
                ?.putBoolean(KEY_CONFIG_UNCERTAIN, false)
                ?.commit() ?: true
        }.getOrDefault(false)
        if (!configSaved) {
            val bumpedRev = secretStore.markPersistenceUncertain()
            runCatching { prefs?.edit()?.putBoolean(KEY_CONFIG_UNCERTAIN, true)?.commit() }
            _state.value = _state.value.copy(
                hasBoundApiKey = false,
                credentialRevision = bumpedRev,
                credentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN
            )
            routingPolicy?.invalidateCredentialsForPersistenceFailure(
                reasonCode = "CONFIG_PERSISTENCE_FAILED",
                newCredentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN,
                newCredentialRevision = bumpedRev
            )
            return Result.failure(IllegalStateException("Failed to persist model provider configuration. Cloud access disabled until re-configured."))
        }

        val hasKey = secretStore.hasApiKeyBoundTo(canonicalConfig.normalizedBaseUrl())
        val secretHealthy = secretStore.credentialState() == CredentialStoreState.READY
        val finalCredState = when {
            !secretHealthy -> secretStore.credentialState()
            hasKey -> CredentialStoreState.READY
            else -> CredentialStoreState.UNAVAILABLE
        }
        val updated = ModelConfigState(
            config = canonicalConfig,
            hasBoundApiKey = hasKey && secretHealthy,
            credentialRevision = secretStore.credentialRevision(),
            credentialState = finalCredState
        )
        _state.value = updated
        routingPolicy?.update(
            cloudProviderFingerprint = if (updated.isReady) updated.config?.computeFingerprint() else null,
            updateProviderFingerprint = true,
            credentialRevision = updated.credentialRevision,
            credentialState = updated.credentialState
        )
        return Result.success(updated)
    }

    /** Clears only the stored API key while bumping credentialRevision and invalidating active cloud permits. */
    fun clearApiKey(): Boolean = synchronized(mutationLock) {
        val cleared = runCatching { secretStore.clearApiKey() }.getOrDefault(false)
        if (!cleared) {
            val bumpedRev = if (secretStore.credentialState() == CredentialStoreState.PERSISTENCE_UNCERTAIN) {
                secretStore.credentialRevision()
            } else {
                secretStore.markPersistenceUncertain()
            }
            _state.value = _state.value.copy(
                hasBoundApiKey = false,
                credentialRevision = bumpedRev,
                credentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN
            )
            routingPolicy?.invalidateCredentialsForPersistenceFailure(
                reasonCode = "CREDENTIAL_CLEAR_FAILED",
                newCredentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN,
                newCredentialRevision = bumpedRev
            )
            return false
        }
        val updated = _state.value.copy(
            hasBoundApiKey = false,
            credentialRevision = secretStore.credentialRevision(),
            credentialState = CredentialStoreState.UNAVAILABLE
        )
        _state.value = updated
        routingPolicy?.update(
            cloudProviderFingerprint = null,
            updateProviderFingerprint = true,
            credentialRevision = updated.credentialRevision,
            credentialState = CredentialStoreState.UNAVAILABLE
        )
        true
    }

    fun clearAll(): Unit = synchronized(mutationLock) {
        val cleared = runCatching { secretStore.clearApiKey() }.getOrDefault(false)
        val cfgRemoved = runCatching {
            prefs?.edit()?.remove(KEY_CONFIG)?.putBoolean(KEY_CONFIG_UNCERTAIN, false)?.commit() ?: true
        }.getOrDefault(false)
        if (!cleared || !cfgRemoved) {
            val bumpedRev = if (secretStore.credentialState() == CredentialStoreState.PERSISTENCE_UNCERTAIN) {
                secretStore.credentialRevision()
            } else {
                secretStore.markPersistenceUncertain()
            }
            _state.value = ModelConfigState(
                credentialRevision = bumpedRev,
                credentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN
            )
            routingPolicy?.invalidateCredentialsForPersistenceFailure(
                reasonCode = "CREDENTIAL_CLEAR_FAILED",
                newCredentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN,
                newCredentialRevision = bumpedRev
            )
            return@synchronized
        }
        val nextCredRev = secretStore.credentialRevision()
        _state.value = ModelConfigState(
            credentialRevision = nextCredRev,
            credentialState = CredentialStoreState.UNAVAILABLE
        )
        routingPolicy?.update(
            cloudProviderFingerprint = null,
            updateProviderFingerprint = true,
            credentialRevision = nextCredRev,
            credentialState = CredentialStoreState.UNAVAILABLE
        )
    }

    /**
     * Builds a cloud [ModelProvider] governed by [ModelRoutingPolicy], immutable [TaskAuthorizationHandle],
     * linearized per-request [com.paos.agent.core.CloudRequestPermit]s, and atomic [BoundCredentialSnapshot] binding.
     */
    fun buildProvider(
        origin: ModelRequestOrigin = ModelRequestOrigin.FOREGROUND_CHAT,
        expectedRevision: Long? = null,
        policyOverride: ModelRoutingPolicy? = routingPolicy,
        taskAuthorization: TaskAuthorizationHandle? = null,
        dispatchTestHooks: CloudDispatchTestHooks? = null
    ): ModelProvider? {
        val cur = _state.value
        if (cur.credentialState != CredentialStoreState.READY ||
            secretStore.credentialState() != CredentialStoreState.READY
        ) {
            return null
        }
        val cfg = cur.config ?: return null
        if (!cur.hasBoundApiKey) return null
        val activePolicy = policyOverride
        val boundCredRev = taskAuthorization?.context?.boundCredentialRevision ?: cur.credentialRevision
        val normUrl = cfg.normalizedBaseUrl()

        val atomicSnapshotProvider: (Long?) -> BoundCredentialSnapshot? = { expectedRev ->
            if (effectiveCredentialState() != CredentialStoreState.READY) {
                null
            } else {
                val targetRev = expectedRev ?: boundCredRev
                secretStore.readCredentialSnapshotForRevision(normUrl, targetRev)
            }
        }
        val scopedApiKeyProvider: () -> String = {
            atomicSnapshotProvider(boundCredRev)?.apiKey.orEmpty()
        }

        val raw = OpenAiCompatibleModelProvider(
            config = cfg,
            apiKeyProvider = scopedApiKeyProvider,
            routingPolicy = activePolicy,
            dispatchTestHooks = dispatchTestHooks,
            credentialSnapshotProvider = atomicSnapshotProvider
        )
        return if (activePolicy != null) {
            PolicyEnforcingCloudModelProvider(
                delegate = raw,
                policy = activePolicy,
                origin = origin,
                boundRevision = expectedRevision,
                taskAuthorization = taskAuthorization,
                testHooks = dispatchTestHooks
            )
        } else {
            raw
        }
    }

    private fun loadState(): ModelConfigState {
        val credRev = secretStore.credentialRevision()
        val secretState = secretStore.credentialState()
        val configUncertain = prefs?.getBoolean(KEY_CONFIG_UNCERTAIN, false) == true
        if (secretState == CredentialStoreState.PERSISTENCE_UNCERTAIN || configUncertain) {
            return ModelConfigState(
                config = prefs?.getString(KEY_CONFIG, null)?.let { runCatching { json.decodeFromString<ModelProviderConfig>(it) }.getOrNull() },
                hasBoundApiKey = false,
                credentialRevision = credRev,
                credentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN
            )
        }
        val raw = prefs?.getString(KEY_CONFIG, null)
            ?: return ModelConfigState(credentialRevision = credRev, credentialState = CredentialStoreState.UNAVAILABLE)
        val cfg = runCatching { json.decodeFromString<ModelProviderConfig>(raw) }.getOrNull()
            ?: return ModelConfigState(credentialRevision = credRev, credentialState = CredentialStoreState.PERSISTENCE_UNCERTAIN)
        val hasKey = secretState == CredentialStoreState.READY && secretStore.hasApiKeyBoundTo(cfg.normalizedBaseUrl())
        val finalState = if (hasKey) CredentialStoreState.READY else CredentialStoreState.UNAVAILABLE
        return ModelConfigState(
            config = cfg,
            hasBoundApiKey = hasKey,
            credentialRevision = credRev,
            credentialState = finalState
        )
    }

    companion object {
        private const val PREFS_NAME = "paos_model_config_v1"
        private const val KEY_CONFIG = "provider_config"
        private const val KEY_CONFIG_UNCERTAIN = "provider_config_uncertain_v1"
    }
}

/**
 * Persisted default-DENY Cloud Egress policy store bound to (appGrantScopeKey, providerFingerprint, dataScope).
 * Strictly independent from local APP read/write permissions.
 * SENSITIVE_ONE_TIME_ONLY is never persisted or auto-allowed.
 */
class SharedPrefsCloudEgressStore internal constructor(private val prefs: SharedPreferences) : CloudEgressStore {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    private val loaded = runCatching { prefs.getStringSet(KEY_GRANTS, emptySet()).orEmpty().toSet() }
    val loadFailed = loaded.isFailure
    private val _grants = MutableStateFlow(loaded.getOrDefault(emptySet()))
    override val grants: StateFlow<Set<String>> = _grants.asStateFlow()

    override fun isAllowed(
        appGrantScopeKey: String,
        providerFingerprint: String,
        scope: CloudEgressDataScope
    ): Boolean {
        if (scope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY) return false
        return CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey in _grants.value
    }

    override fun grant(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope) {
        if (scope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY) return
        val updated = _grants.value + CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
        publish(updated)
    }

    override fun revoke(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope) {
        val updated = _grants.value - CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
        publish(updated)
    }

    override fun revokeAllForApp(appGrantScopeKey: String) {
        val updated = _grants.value.filterNot { it.startsWith("$appGrantScopeKey|") }.toSet()
        publish(updated)
    }

    override fun revokeAll() {
        publish(emptySet())
    }

    private fun publish(updated: Set<String>) {
        check(!loadFailed)
        check(prefs.edit().putStringSet(KEY_GRANTS, updated)
            .putString("commit_id", java.util.UUID.randomUUID().toString()).commit())
        _grants.value = updated
    }

    companion object {
        private const val PREFS_NAME = "paos_cloud_egress_v1"
        private const val KEY_GRANTS = "egress_grants"
    }
}

/**
 * Privacy-safe journal persisting metadata-only summary of unresolved OUTCOME_UNKNOWN writes
 * across process exit. NEVER persists plaintext private arguments and NEVER auto-re-executes on startup.
 */
class SharedPrefsPendingWriteJournal(context: Context) : PendingWriteJournal {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override fun load(): PersistedPendingWriteSummary? {
        val raw = prefs.getString(KEY_SUMMARY, null) ?: return null
        return runCatching { json.decodeFromString<PersistedPendingWriteSummary>(raw) }.getOrNull()
    }

    override fun save(summary: PersistedPendingWriteSummary): Boolean {
        return runCatching {
            prefs.edit().putString(KEY_SUMMARY, json.encodeToString(summary)).commit()
        }.getOrDefault(false)
    }

    override fun clearConfirmed(summary: PersistedPendingWriteSummary): Boolean {
        if (load() != summary) return false
        if (prefs.edit().remove(KEY_SUMMARY).commit()) return true
        // Failed commit can still mutate SharedPreferences' in-memory copy.
        save(summary)
        return false
    }

    override fun clear() {
        prefs.edit().remove(KEY_SUMMARY).commit()
    }

    companion object {
        private const val PREFS_NAME = "paos_pending_write_journal_v1"
        private const val KEY_SUMMARY = "pending_write_summary"
    }
}
