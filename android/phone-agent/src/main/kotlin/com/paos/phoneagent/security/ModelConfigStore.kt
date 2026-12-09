package com.paos.phoneagent.security

import android.content.Context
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
import com.paos.model.openai.ModelProviderConfig
import com.paos.model.openai.OpenAiCompatibleModelProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class ModelConfigState(
    val config: ModelProviderConfig? = null,
    val hasBoundApiKey: Boolean = false
) {
    val isReady: Boolean
        get() = config != null && config.validateEndpointSecurity() == null &&
            config.modelId.isNotBlank() && hasBoundApiKey
}

/**
 * Persists non-secret ModelProviderConfig alongside Keystore-protected API key binding.
 * Switching baseUrl (case-preserving path) or providerName invalidates old API key binding until re-confirmed.
 */
class ModelConfigStore(
    context: Context,
    private val secretStore: KeystoreSecretStore,
    private val routingPolicy: DefaultModelRoutingPolicy? = null
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<ModelConfigState> = _state.asStateFlow()

    init {
        routingPolicy?.update(
            cloudProviderFingerprint = _state.value.config?.computeFingerprint(),
            updateProviderFingerprint = true
        )
    }

    fun saveConfig(newConfig: ModelProviderConfig, newApiKey: String?): Result<ModelConfigState> {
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
            secretStore.saveApiKey(trimmedKey, canonicalConfig.normalizedBaseUrl())
        } else if (endpointChanged) {
            // Security requirement: never carry an old API key to a different provider or Base URL
            secretStore.clearApiKey()
            return Result.failure(
                IllegalArgumentException(
                    "Provider or API Base URL changed. Please re-enter the API Key to confirm credential binding for the new endpoint."
                )
            )
        }

        prefs.edit().putString(KEY_CONFIG, json.encodeToString(canonicalConfig)).commit()
        val updated = loadState()
        _state.value = updated
        routingPolicy?.update(
            cloudProviderFingerprint = updated.config?.computeFingerprint(),
            updateProviderFingerprint = true
        )
        return Result.success(updated)
    }

    fun clearAll() {
        secretStore.clearApiKey()
        prefs.edit().remove(KEY_CONFIG).commit()
        _state.value = ModelConfigState()
        routingPolicy?.update(
            cloudProviderFingerprint = null,
            updateProviderFingerprint = true
        )
    }

    /**
     * Builds a cloud [ModelProvider] guarded by [ModelRoutingPolicy] at both the wrapper layer
     * AND the raw HTTP transport pre-flight gate.
     *
     * Every caller (foreground chat, fallback, background proactive AI task, connection test)
     * goes through this unified guarded builder so no external model request can bypass policy.
     */
    fun buildProvider(
        origin: ModelRequestOrigin = ModelRequestOrigin.FOREGROUND_CHAT,
        expectedRevision: Long? = null,
        policyOverride: ModelRoutingPolicy? = routingPolicy
    ): ModelProvider? {
        val cur = _state.value
        val cfg = cur.config ?: return null
        if (!cur.hasBoundApiKey) return null
        val fp = cfg.computeFingerprint()
        val activePolicy = policyOverride
        val preGate: (() -> String?)? = if (activePolicy != null) {
            {
                val dec = activePolicy.evaluateCloudRequest(
                    origin = origin,
                    expectedProviderFingerprint = fp,
                    expectedRevision = expectedRevision
                )
                if (dec.allowed) null else dec.reasonCode
            }
        } else {
            null
        }
        val raw = OpenAiCompatibleModelProvider(
            config = cfg,
            apiKeyProvider = { secretStore.getApiKeyForBaseUrl(cfg.normalizedBaseUrl()).orEmpty() },
            preRequestAuthorizationGate = preGate
        )
        return if (activePolicy != null) {
            PolicyEnforcingCloudModelProvider(
                delegate = raw,
                policy = activePolicy,
                origin = origin,
                boundRevision = expectedRevision
            )
        } else {
            raw
        }
    }

    private fun loadState(): ModelConfigState {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return ModelConfigState()
        val cfg = runCatching { json.decodeFromString<ModelProviderConfig>(raw) }.getOrNull()
            ?: return ModelConfigState()
        val hasKey = secretStore.hasApiKeyBoundTo(cfg.normalizedBaseUrl())
        return ModelConfigState(config = cfg, hasBoundApiKey = hasKey)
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
