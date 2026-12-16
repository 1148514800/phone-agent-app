package com.paos.camera.ai

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Standalone configuration store for PAOS AI Camera's cloud multimodal model settings.
 * Keeps plaintext API keys strictly out of [configFlow] and SharedPreferences.
 */
interface AiCameraModelConfigRepository {
    val configFlow: StateFlow<CloudModelConfig>

    fun currentConfig(): CloudModelConfig = configFlow.value

    fun saveConfig(
        baseUrl: String,
        modelName: String,
        timeoutSeconds: Int,
        newApiKey: String? = null
    ): Result<CloudModelConfig>

    fun clearApiKey(): Result<CloudModelConfig>

    /**
     * Reads complete credentials strictly in memory for one user-initiated request.
     * Returns null if Base URL, model name, or bound API key is missing.
     */
    fun readCredentialsForRequest(): CloudModelCredentials?
}

class AiCameraModelConfigStore(
    context: Context,
    private val secretStore: CameraSecretStorage = AndroidKeystoreCameraSecretStore(context)
) : AiCameraModelConfigRepository {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val _configFlow = MutableStateFlow(loadSnapshot())
    override val configFlow: StateFlow<CloudModelConfig> = _configFlow.asStateFlow()

    override fun saveConfig(
        baseUrl: String,
        modelName: String,
        timeoutSeconds: Int,
        newApiKey: String?
    ): Result<CloudModelConfig> = synchronized(lock) {
        val normalizedUrl = OpenAiMultimodalPhotographyProvider.normalizeBaseUrl(baseUrl)
            ?: return Result.failure(IllegalArgumentException("Base URL cannot be blank."))
        val cleanModel = modelName.trim()
        val boundedTimeout = timeoutSeconds.coerceIn(
            CloudModelConfig.MIN_TIMEOUT_SECONDS,
            CloudModelConfig.MAX_TIMEOUT_SECONDS
        )
        val previousUrl = prefs.getString(KEY_BASE_URL, CloudModelConfig.DEFAULT_BASE_URL)
            ?.trim()?.trimEnd('/')

        // If user entered a new API key, encrypt and bind it to normalizedUrl first (fail-closed if Keystore fails)
        val cleanNewKey = newApiKey?.trim()
        if (!cleanNewKey.isNullOrEmpty()) {
            secretStore.saveApiKey(normalizedUrl, cleanNewKey).getOrElse { return Result.failure(it) }
        } else if (previousUrl != null && previousUrl != normalizedUrl) {
            // Host/endpoint changed without supplying a new API key -> clear old bound key so it cannot leak!
            secretStore.clearApiKey()
        }

        val ok = prefs.edit()
            .putString(KEY_BASE_URL, normalizedUrl)
            .putString(KEY_MODEL_NAME, cleanModel)
            .putInt(KEY_TIMEOUT_SECONDS, boundedTimeout)
            .commit()
        if (!ok) {
            return Result.failure(IllegalStateException("Failed to save cloud model configuration."))
        }
        val updated = loadSnapshot()
        _configFlow.value = updated
        Result.success(updated)
    }

    override fun clearApiKey(): Result<CloudModelConfig> = synchronized(lock) {
        secretStore.clearApiKey().getOrElse { return Result.failure(it) }
        val updated = loadSnapshot()
        _configFlow.value = updated
        Result.success(updated)
    }

    override fun readCredentialsForRequest(): CloudModelCredentials? = synchronized(lock) {
        val cfg = loadSnapshot()
        val normalizedUrl = OpenAiMultimodalPhotographyProvider.normalizeBaseUrl(cfg.baseUrl) ?: return null
        if (cfg.modelName.isBlank()) return null
        val key = secretStore.readApiKey(normalizedUrl) ?: return null
        CloudModelCredentials(
            baseUrl = normalizedUrl,
            modelName = cfg.modelName,
            apiKey = key,
            timeoutSeconds = cfg.timeoutSeconds
        )
    }

    private fun loadSnapshot(): CloudModelConfig {
        val baseUrl = prefs.getString(KEY_BASE_URL, CloudModelConfig.DEFAULT_BASE_URL)
            ?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() }
            ?: CloudModelConfig.DEFAULT_BASE_URL
        val modelName = prefs.getString(KEY_MODEL_NAME, "").orEmpty().trim()
        val timeoutSec = prefs.getInt(KEY_TIMEOUT_SECONDS, CloudModelConfig.DEFAULT_TIMEOUT_SECONDS)
            .coerceIn(CloudModelConfig.MIN_TIMEOUT_SECONDS, CloudModelConfig.MAX_TIMEOUT_SECONDS)
        val hasKey = secretStore.hasApiKeyFor(baseUrl)
        return CloudModelConfig(
            baseUrl = baseUrl,
            modelName = modelName,
            timeoutSeconds = timeoutSec,
            hasApiKey = hasKey
        )
    }

    companion object {
        private const val PREFS_NAME = "paos_camera_cloud_config_v1"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_MODEL_NAME = "model_name"
        private const val KEY_TIMEOUT_SECONDS = "timeout_seconds"
    }
}

/**
 * Pure in-memory config repository for JVM & Android instrumented tests.
 */
class InMemoryAiCameraModelConfigStore(
    initialConfig: CloudModelConfig = CloudModelConfig(),
    initialApiKey: String? = null
) : AiCameraModelConfigRepository {
    private val secretStore = InMemoryCameraSecretStore()
    private val lock = Any()
    private val _configFlow: MutableStateFlow<CloudModelConfig>

    init {
        val normUrl = OpenAiMultimodalPhotographyProvider.normalizeBaseUrl(initialConfig.baseUrl)
            ?: CloudModelConfig.DEFAULT_BASE_URL
        if (!initialApiKey.isNullOrBlank()) {
            secretStore.saveApiKey(normUrl, initialApiKey)
        }
        _configFlow = MutableStateFlow(
            initialConfig.copy(
                baseUrl = normUrl,
                hasApiKey = secretStore.hasApiKeyFor(normUrl)
            )
        )
    }

    override val configFlow: StateFlow<CloudModelConfig> = _configFlow.asStateFlow()

    override fun saveConfig(
        baseUrl: String,
        modelName: String,
        timeoutSeconds: Int,
        newApiKey: String?
    ): Result<CloudModelConfig> = synchronized(lock) {
        val normUrl = OpenAiMultimodalPhotographyProvider.normalizeBaseUrl(baseUrl)
            ?: return Result.failure(IllegalArgumentException("Base URL cannot be blank."))
        val prevUrl = _configFlow.value.baseUrl
        val cleanKey = newApiKey?.trim()
        if (!cleanKey.isNullOrEmpty()) {
            secretStore.saveApiKey(normUrl, cleanKey).getOrElse { return Result.failure(it) }
        } else if (prevUrl != normUrl) {
            secretStore.clearApiKey()
        }
        val next = CloudModelConfig(
            baseUrl = normUrl,
            modelName = modelName.trim(),
            timeoutSeconds = timeoutSeconds.coerceIn(
                CloudModelConfig.MIN_TIMEOUT_SECONDS,
                CloudModelConfig.MAX_TIMEOUT_SECONDS
            ),
            hasApiKey = secretStore.hasApiKeyFor(normUrl)
        )
        _configFlow.value = next
        Result.success(next)
    }

    override fun clearApiKey(): Result<CloudModelConfig> = synchronized(lock) {
        secretStore.clearApiKey()
        val next = _configFlow.value.copy(hasApiKey = false)
        _configFlow.value = next
        Result.success(next)
    }

    override fun readCredentialsForRequest(): CloudModelCredentials? = synchronized(lock) {
        val cfg = _configFlow.value
        if (cfg.modelName.isBlank()) return null
        val key = secretStore.readApiKey(cfg.baseUrl) ?: return null
        CloudModelCredentials(cfg.baseUrl, cfg.modelName, key, cfg.timeoutSeconds)
    }
}
