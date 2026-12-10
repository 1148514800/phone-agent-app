package com.paos.phoneagent.security

import android.content.Context
import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CloudEgressStore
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
    val credentialRevision: Long = 0L
) {
    val isReady: Boolean
        get() = config != null && config.validateEndpointSecurity() == null &&
            config.modelId.isNotBlank() && hasBoundApiKey
}

/**
 * Persists non-secret ModelProviderConfig alongside Keystore-protected API key binding and opaque
 * [ModelConfigState.credentialRevision].
 *
 * Security properties (Phase 3.7.2 Section 5):
 * - Switching baseUrl (case-preserving path) or providerName clears & bumps credentialRevision.
 * - Rotating, saving, or clearing ONLY the API key bumps credentialRevision and immediately
 *   invalidates all prior cloud authorizations & active request permits via [routingPolicy].
 */
class ModelConfigStore(
    context: Context?,
    private val secretStore: KeystoreSecretStore,
    private val routingPolicy: DefaultModelRoutingPolicy? = null
) {
    private val prefs = context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutationLock = Any()

    /** Deterministic test hook fired right after API key persistence commits, BEFORE policy.update runs. */
    @Volatile
    internal var onAfterKeySavedBeforePolicyUpdateForTests: (() -> Unit)? = null

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<ModelConfigState> = _state.asStateFlow()

    init {
        routingPolicy?.bindLiveCredentialRevisionProvider { secretStore.credentialRevision() }
        val cur = _state.value
        routingPolicy?.update(
            cloudProviderFingerprint = cur.config?.computeFingerprint(),
            updateProviderFingerprint = true,
            credentialRevision = cur.credentialRevision
        )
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

        val trimmedKey = newApiKey?.trim().orEmpty()
        if (trimmedKey.isNotEmpty()) {
            val saved = runCatching {
                secretStore.saveApiKey(trimmedKey, canonicalConfig.normalizedBaseUrl())
            }.getOrDefault(false)
            if (!saved) {
                // Fail closed: immediately cancel any in-flight/registered cloud permits on persistence failure!
                routingPolicy?.cancelAllActivePermits("CREDENTIAL_PERSISTENCE_FAILED")
                return Result.failure(IllegalStateException("Failed to persist encrypted API Key securely."))
            }
            onAfterKeySavedBeforePolicyUpdateForTests?.invoke()
        } else if (endpointChanged) {
            // Security requirement: never carry an old API key to a different provider or Base URL;
            // also immediately notify routingPolicy so active requests using the cleared key abort!
            val cleared = runCatching { secretStore.clearApiKey() }.getOrDefault(false)
            if (!cleared) {
                routingPolicy?.cancelAllActivePermits("CREDENTIAL_CLEAR_FAILED")
            }
            val clearedState = loadState()
            _state.value = clearedState
            routingPolicy?.update(
                cloudProviderFingerprint = null,
                updateProviderFingerprint = true,
                credentialRevision = clearedState.credentialRevision
            )
            return Result.failure(
                IllegalArgumentException(
                    "Provider or API Base URL changed. Please re-enter the API Key to confirm credential binding for the new endpoint."
                )
            )
        }

        val configSaved = prefs?.edit()?.putString(KEY_CONFIG, json.encodeToString(canonicalConfig))?.commit() ?: true
        if (!configSaved) {
            routingPolicy?.cancelAllActivePermits("CONFIG_PERSISTENCE_FAILED")
            return Result.failure(IllegalStateException("Failed to persist model provider configuration."))
        }
        val updated = if (prefs != null) {
            loadState()
        } else {
            ModelConfigState(
                config = canonicalConfig,
                hasBoundApiKey = secretStore.hasApiKeyBoundTo(canonicalConfig.normalizedBaseUrl()),
                credentialRevision = secretStore.credentialRevision()
            )
        }
        _state.value = updated
        routingPolicy?.update(
            cloudProviderFingerprint = updated.config?.computeFingerprint(),
            updateProviderFingerprint = true,
            credentialRevision = updated.credentialRevision
        )
        return Result.success(updated)
    }

    /** Clears only the stored API key while bumping credentialRevision and invalidating active cloud permits. */
    fun clearApiKey(): Boolean = synchronized(mutationLock) {
        val cleared = runCatching { secretStore.clearApiKey() }.getOrDefault(false)
        if (!cleared) {
            routingPolicy?.cancelAllActivePermits("CREDENTIAL_CLEAR_FAILED")
            return false
        }
        val updated = _state.value.copy(
            hasBoundApiKey = false,
            credentialRevision = secretStore.credentialRevision()
        )
        _state.value = updated
        routingPolicy?.update(
            credentialRevision = updated.credentialRevision
        )
        true
    }

    fun clearAll() = synchronized(mutationLock) {
        val cleared = runCatching { secretStore.clearApiKey() }.getOrDefault(false)
        if (!cleared) {
            routingPolicy?.cancelAllActivePermits("CREDENTIAL_CLEAR_FAILED")
        }
        prefs?.edit()?.remove(KEY_CONFIG)?.commit()
        val nextCredRev = secretStore.credentialRevision()
        _state.value = ModelConfigState(credentialRevision = nextCredRev)
        routingPolicy?.update(
            cloudProviderFingerprint = null,
            updateProviderFingerprint = true,
            credentialRevision = nextCredRev
        )
    }

    /**
     * Builds a cloud [ModelProvider] governed by [ModelRoutingPolicy], immutable [TaskAuthorizationHandle],
     * linearized per-request [com.paos.agent.core.CloudRequestPermit]s, and atomic [BoundCredentialSnapshot] binding.
     *
     * Every caller (foreground chat, fallback, background proactive AI task, connection test)
     * goes through this unified guarded builder so no external model request can bypass policy or read a rotated key.
     */
    fun buildProvider(
        origin: ModelRequestOrigin = ModelRequestOrigin.FOREGROUND_CHAT,
        expectedRevision: Long? = null,
        policyOverride: ModelRoutingPolicy? = routingPolicy,
        taskAuthorization: TaskAuthorizationHandle? = null,
        dispatchTestHooks: CloudDispatchTestHooks? = null
    ): ModelProvider? {
        val cur = _state.value
        val cfg = cur.config ?: return null
        if (!cur.hasBoundApiKey) return null
        val activePolicy = policyOverride
        val boundCredRev = taskAuthorization?.context?.boundCredentialRevision ?: cur.credentialRevision
        val normUrl = cfg.normalizedBaseUrl()

        // Atomic credential snapshot reader bound to exact credentialRevision (Phase 3.8 Section 3.1):
        // an older revision can NEVER read a newly rotated API key!
        val atomicSnapshotProvider: (Long?) -> BoundCredentialSnapshot? = { expectedRev ->
            val targetRev = expectedRev ?: boundCredRev
            secretStore.readCredentialSnapshotForRevision(normUrl, targetRev)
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
        val raw = prefs?.getString(KEY_CONFIG, null) ?: return ModelConfigState(credentialRevision = credRev)
        val cfg = runCatching { json.decodeFromString<ModelProviderConfig>(raw) }.getOrNull()
            ?: return ModelConfigState(credentialRevision = credRev)
        val hasKey = secretStore.hasApiKeyBoundTo(cfg.normalizedBaseUrl())
        return ModelConfigState(config = cfg, hasBoundApiKey = hasKey, credentialRevision = credRev)
    }

    companion object {
        private const val PREFS_NAME = "paos_model_config_v1"
        private const val KEY_CONFIG = "provider_config"
    }
}

/**
 * Persisted default-DENY Cloud Egress policy store bound to (appGrantScopeKey, providerFingerprint, dataScope).
 * Strictly independent from local APP read/write permissions.
 * SENSITIVE_ONE_TIME_ONLY is never persisted or auto-allowed.
 */
class SharedPrefsCloudEgressStore(context: Context) : CloudEgressStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _grants = MutableStateFlow(load())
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
        prefs.edit().putStringSet(KEY_GRANTS, updated).commit()
        _grants.value = updated
    }

    override fun revoke(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope) {
        val updated = _grants.value - CloudEgressGrantKey(appGrantScopeKey, providerFingerprint, scope).storageKey
        prefs.edit().putStringSet(KEY_GRANTS, updated).commit()
        _grants.value = updated
    }

    override fun revokeAllForApp(appGrantScopeKey: String) {
        val updated = _grants.value.filterNot { it.startsWith("$appGrantScopeKey|") }.toSet()
        prefs.edit().putStringSet(KEY_GRANTS, updated).commit()
        _grants.value = updated
    }

    override fun revokeAll() {
        prefs.edit().remove(KEY_GRANTS).commit()
        _grants.value = emptySet()
    }

    private fun load(): Set<String> = prefs.getStringSet(KEY_GRANTS, emptySet()).orEmpty().toSet()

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

    override fun clear() {
        prefs.edit().remove(KEY_SUMMARY).commit()
    }

    companion object {
        private const val PREFS_NAME = "paos_pending_write_journal_v1"
        private const val KEY_SUMMARY = "pending_write_summary"
    }
}
