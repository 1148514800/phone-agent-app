package com.paos.camera.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Standalone AndroidKeyStore AES-256-GCM secret store for PAOS AI Camera's cloud API key.
 *
 * Security invariants:
 * - Zero dependency on Phone Agent or external apps.
 * - API key is encrypted at rest using hardware-backed AndroidKeyStore AES-GCM key.
 * - Stored key is cryptographically bound (via GCM AAD + stored binding) to the normalized Base URL
 *   so switching the endpoint URL never silently forwards an old API key to a different server!
 * - Plaintext API key is NEVER written to SharedPreferences, logs, or exported reports.
 */
interface CameraSecretStorage {
    fun saveApiKey(normalizedBaseUrl: String, apiKey: String): Result<Unit>
    fun readApiKey(normalizedBaseUrl: String): String?
    fun hasApiKeyFor(normalizedBaseUrl: String): Boolean
    fun clearApiKey(): Result<Unit>
}

class AndroidKeystoreCameraSecretStore(
    context: Context
) : CameraSecretStorage {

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
            if (!ok) {
                throw IllegalStateException("Failed to persist encrypted API key.")
            }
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
            val plaintext = cipher.doFinal(ciphertext)
            String(plaintext, StandardCharsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    override fun hasApiKeyFor(normalizedBaseUrl: String): Boolean = synchronized(lock) {
        val cleanUrl = normalizedBaseUrl.trim().trimEnd('/')
        val boundUrl = prefs.getString(KEY_BOUND_BASE_URL, null)
        boundUrl == cleanUrl &&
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
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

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
        private const val KEY_ALIAS = "paos_camera_cloud_api_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFS_NAME = "paos_camera_cloud_secrets_v1"
        private const val KEY_CIPHERTEXT = "api_key_ct"
        private const val KEY_IV = "api_key_iv"
        private const val KEY_BOUND_BASE_URL = "api_key_bound_url"
    }
}

/**
 * Pure in-memory secret storage for JVM & Android instrumented tests.
 */
class InMemoryCameraSecretStore : CameraSecretStorage {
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
