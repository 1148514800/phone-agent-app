package com.paos.gallery.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.paos.gallery.model.GalleryModelConfig
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Independent secret storage for PAOS AI Gallery's cloud multimodal API key.
 * NEVER reads API keys from Phone Agent, AI Camera, or any other APP.
 */
interface GallerySecretStorage {
    fun saveApiKey(normalizedBaseUrl: String, apiKey: String): Result<Unit>
    fun readApiKey(normalizedBaseUrl: String): String?
    fun hasApiKeyFor(normalizedBaseUrl: String): Boolean
    fun clearApiKey(): Result<Unit>
}

class AndroidKeystoreGallerySecretStore(
    context: Context
) : GallerySecretStorage {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    override fun saveApiKey(normalizedBaseUrl: String, apiKey: String): Result<Unit> = synchronized(lock) {
        val cleanUrl = normalizedBaseUrl.trim().trimEnd('/')
        val cleanKey = apiKey.trim()
        if (cleanUrl.isEmpty() || cleanKey.isEmpty()) {
            return Result.failure(IllegalArgumentException("Base URL and API key must be non-empty."))
        }
        return runCatching {
            val secretKey = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            cipher.updateAAD(cleanUrl.toByteArray(StandardCharsets.UTF_8))
            val ciphertext = cipher.doFinal(cleanKey.toByteArray(StandardCharsets.UTF_8))
            val iv = cipher.iv
            val ok = prefs.edit()
                .putString(KEY_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .putString(KEY_BOUND_BASE_URL, cleanUrl)
                .commit()
            if (!ok) throw IllegalStateException("Failed to persist encrypted API key.")
        }
    }

    override fun readApiKey(normalizedBaseUrl: String): String? = synchronized(lock) {
        val cleanUrl = normalizedBaseUrl.trim().trimEnd('/')
        val boundUrl = prefs.getString(KEY_BOUND_BASE_URL, null) ?: return null
        if (boundUrl != cleanUrl) return null
        val ctB64 = prefs.getString(KEY_CIPHERTEXT, null) ?: return null
        val ivB64 = prefs.getString(KEY_IV, null) ?: return null
        return runCatching {
            val secretKey = getOrCreateSecretKey()
            val ciphertext = Base64.decode(ctB64, Base64.NO_WRAP)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(cleanUrl.toByteArray(StandardCharsets.UTF_8))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    override fun hasApiKeyFor(normalizedBaseUrl: String): Boolean = synchronized(lock) {
        val cleanUrl = normalizedBaseUrl.trim().trimEnd('/')
        prefs.getString(KEY_BOUND_BASE_URL, null) == cleanUrl &&
            !prefs.getString(KEY_CIPHERTEXT, null).isNullOrBlank() &&
            !prefs.getString(KEY_IV, null).isNullOrBlank()
    }

    override fun clearApiKey(): Result<Unit> = synchronized(lock) {
        runCatching {
            val ok = prefs.edit()
                .remove(KEY_CIPHERTEXT)
                .remove(KEY_IV)
                .remove(KEY_BOUND_BASE_URL)
                .commit()
            if (!ok) throw IllegalStateException("Failed to clear API key.")
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "paos_gallery_cloud_api_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFS_NAME = "paos_gallery_cloud_secrets_v1"
        private const val KEY_CIPHERTEXT = "api_key_ct"
        private const val KEY_IV = "api_key_iv"
        private const val KEY_BOUND_BASE_URL = "api_key_bound_url"
    }
}

class InMemoryGallerySecretStore : GallerySecretStorage {
    private val lock = Any()
    private var boundUrl: String? = null
    private var storedKey: String? = null

    override fun saveApiKey(normalizedBaseUrl: String, apiKey: String): Result<Unit> = synchronized(lock) {
        val url = normalizedBaseUrl.trim().trimEnd('/')
        val key = apiKey.trim()
        if (url.isEmpty() || key.isEmpty()) {
            return Result.failure(IllegalArgumentException("Base URL and API key must be non-empty."))
        }
        boundUrl = url
        storedKey = key
        Result.success(Unit)
    }

    override fun readApiKey(normalizedBaseUrl: String): String? = synchronized(lock) {
        val url = normalizedBaseUrl.trim().trimEnd('/')
        if (boundUrl == url) storedKey else null
    }

    override fun hasApiKeyFor(normalizedBaseUrl: String): Boolean = synchronized(lock) {
        val url = normalizedBaseUrl.trim().trimEnd('/')
        boundUrl == url && !storedKey.isNullOrBlank()
    }

    override fun clearApiKey(): Result<Unit> = synchronized(lock) {
        boundUrl = null
        storedKey = null
        Result.success(Unit)
    }
}

class GalleryModelConfigStore(
    context: Context,
    private val secretStorage: GallerySecretStorage
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun load(): GalleryModelConfig = synchronized(lock) {
        val baseUrl = prefs.getString(KEY_BASE_URL, "").orEmpty().trim()
        val modelName = prefs.getString(KEY_MODEL_NAME, "").orEmpty().trim()
        val timeout = prefs.getInt(KEY_TIMEOUT_SEC, GalleryModelConfig.DEFAULT_TIMEOUT_SECONDS)
            .coerceIn(GalleryModelConfig.MIN_TIMEOUT_SECONDS, GalleryModelConfig.MAX_TIMEOUT_SECONDS)
        GalleryModelConfig(
            baseUrl = baseUrl,
            modelName = modelName,
            timeoutSeconds = timeout,
            hasApiKey = baseUrl.isNotBlank() && secretStorage.hasApiKeyFor(baseUrl)
        )
    }

    fun save(
        baseUrl: String,
        modelName: String,
        timeoutSeconds: Int,
        apiKey: String?
    ): Result<GalleryModelConfig> = synchronized(lock) {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        val cleanModel = modelName.trim()
        val cleanTimeout = timeoutSeconds.coerceIn(
            GalleryModelConfig.MIN_TIMEOUT_SECONDS,
            GalleryModelConfig.MAX_TIMEOUT_SECONDS
        )
        if (cleanUrl.isBlank() || cleanModel.isBlank()) {
            return Result.failure(IllegalArgumentException("Base URL and Model ID are required."))
        }
        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isNotEmpty()) {
            val savedKey = secretStorage.saveApiKey(cleanUrl, cleanKey)
            if (savedKey.isFailure) return Result.failure(savedKey.exceptionOrNull()!!)
        }
        val ok = prefs.edit()
            .putString(KEY_BASE_URL, cleanUrl)
            .putString(KEY_MODEL_NAME, cleanModel)
            .putInt(KEY_TIMEOUT_SEC, cleanTimeout)
            .commit()
        if (!ok) return Result.failure(IllegalStateException("Failed to persist model configuration."))
        Result.success(load())
    }

    fun readApiKeyForCurrentConfig(): String? = synchronized(lock) {
        val cfg = load()
        if (cfg.baseUrl.isBlank()) null else secretStorage.readApiKey(cfg.baseUrl)
    }

    fun clearApiKey(): Result<GalleryModelConfig> = synchronized(lock) {
        secretStorage.clearApiKey().map { load() }
    }

    companion object {
        private const val PREFS_NAME = "paos_gallery_model_config_v1"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_MODEL_NAME = "model_name"
        private const val KEY_TIMEOUT_SEC = "timeout_sec"
    }
}
