package com.paos.phoneagent.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.paos.model.openai.EndpointUrlNormalizer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore-backed AES-256-GCM secret storage for cloud model API Keys.
 *
 * Security properties:
 * - Encryption key lives inside AndroidKeyStore and is never exported.
 * - API Key is cryptographically bound to a normalized `boundBaseUrl`; changing API Base URL
 *   or provider invalidates automatic reuse of the previous key.
 * - Maintains an opaque, monotonic [credentialRevision] incremented on every save, replace,
 *   re-bind, or clear (NEVER exposing key plaintext or a reversible digest!).
 * - API Key is never written to plaintext SharedPreferences, logs, or exceptions.
 */
open class KeystoreSecretStore(context: Context?) {
    private val prefs = context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val revLock = Any()

    open fun credentialRevision(): Long = synchronized(revLock) {
        val p = prefs ?: return 0L
        if (p.contains(KEY_CREDENTIAL_REVISION)) {
            p.getLong(KEY_CREDENTIAL_REVISION, 0L)
        } else {
            // Safe upgrade migration from pre-v0.4.7.2 installs:
            // assign revision 1 if a bound ciphertext already exists, else 0.
            val migrated = if (!p.getString(KEY_CIPHERTEXT, null).isNullOrBlank()) 1L else 0L
            p.edit().putLong(KEY_CREDENTIAL_REVISION, migrated).commit()
            migrated
        }
    }

    open fun saveApiKey(apiKey: String, boundBaseUrl: String) {
        val cleanKey = apiKey.trim()
        val normUrl = normalizeUrl(boundBaseUrl)
        require(cleanKey.isNotEmpty()) { "API key must not be empty" }
        require(normUrl.isNotEmpty()) { "Bound base URL must not be empty" }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(cleanKey.toByteArray(Charsets.UTF_8))

        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)

        synchronized(revLock) {
            val nextRev = credentialRevision() + 1L
            prefs?.edit()
                ?.putString(KEY_CIPHERTEXT, Base64.encodeToString(combined, Base64.NO_WRAP))
                ?.putString(KEY_BOUND_URL, normUrl)
                ?.putLong(KEY_CREDENTIAL_REVISION, nextRev)
                ?.commit()
        }
    }

    open fun getApiKeyForBaseUrl(baseUrl: String): String? {
        val p = prefs ?: return null
        val boundUrl = p.getString(KEY_BOUND_URL, null) ?: return null
        if (boundUrl != normalizeUrl(baseUrl)) return null
        val encoded = p.getString(KEY_CIPHERTEXT, null) ?: return null

        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= GCM_IV_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val ciphertext = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull()
    }

    open fun hasApiKeyBoundTo(baseUrl: String): Boolean {
        val p = prefs ?: return false
        val boundUrl = p.getString(KEY_BOUND_URL, null) ?: return false
        val encoded = p.getString(KEY_CIPHERTEXT, null) ?: return false
        return boundUrl == normalizeUrl(baseUrl) && encoded.isNotBlank()
    }

    open fun boundBaseUrl(): String? = prefs?.getString(KEY_BOUND_URL, null)

    open fun clearApiKey() {
        synchronized(revLock) {
            val nextRev = credentialRevision() + 1L
            prefs?.edit()
                ?.remove(KEY_CIPHERTEXT)
                ?.remove(KEY_BOUND_URL)
                ?.putLong(KEY_CREDENTIAL_REVISION, nextRev)
                ?.commit()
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

    private fun normalizeUrl(url: String): String = EndpointUrlNormalizer.normalize(url)

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "paos_model_api_key_aes_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val PREFS_NAME = "paos_secure_model_secrets_v1"
        private const val KEY_CIPHERTEXT = "api_key_gcm"
        private const val KEY_BOUND_URL = "api_key_bound_url"
        private const val KEY_CREDENTIAL_REVISION = "api_key_credential_revision_v1"
    }
}
