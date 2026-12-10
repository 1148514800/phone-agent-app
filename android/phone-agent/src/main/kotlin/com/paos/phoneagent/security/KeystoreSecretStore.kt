package com.paos.phoneagent.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.CredentialStoreState
import com.paos.model.openai.EndpointUrlNormalizer
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore-backed AES-256-GCM secret storage for cloud model API Keys.
 *
 * Security properties (Phase 3.7.2, 3.8 & 3.8.1 P1-02):
 * - Encryption key lives inside AndroidKeyStore and is never exported.
 * - API Key is cryptographically bound to a normalized `boundBaseUrl`; changing API Base URL
 *   or provider invalidates automatic reuse of the previous key.
 * - Maintains an opaque, monotonic [credentialRevision] AND explicit [CredentialStoreState]
 *   (`READY` / `MUTATING` / `UNAVAILABLE` / `PERSISTENCE_UNCERTAIN`).
 * - Even if `SharedPreferences.commit()` mutates in-memory map before returning `false`:
 *   1. `cachedRevision` STILL advances so NO pre-existing task can match the revision.
 *   2. `credentialState` transitions to `PERSISTENCE_UNCERTAIN` (blocking ALL reads & cloud requests).
 *   3. No unverified in-memory `SharedPreferences` value is ever returned while state != `READY`.
 * - API Key is never written to plaintext SharedPreferences, logs, or exceptions.
 */
open class KeystoreSecretStore(
    context: Context?,
    private val prefsOverride: SharedPreferences? = null
) {
    private val prefs: SharedPreferences? =
        prefsOverride ?: context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val revLock = Any()
    private val cachedRevision = AtomicLong(0L)
    private val _credentialState = AtomicReference(CredentialStoreState.UNAVAILABLE)

    init {
        val (initialRev, initialState) = loadOrMigrateInitialState()
        cachedRevision.set(initialRev)
        _credentialState.set(initialState)
    }

    private fun loadOrMigrateInitialState(): Pair<Long, CredentialStoreState> = synchronized(revLock) {
        val p = prefs ?: return 0L to CredentialStoreState.UNAVAILABLE
        val rev = if (p.contains(KEY_CREDENTIAL_REVISION)) {
            p.getLong(KEY_CREDENTIAL_REVISION, 0L)
        } else {
            val migrated = if (!p.getString(KEY_CIPHERTEXT, null).isNullOrBlank()) 1L else 0L
            val ok = p.edit().putLong(KEY_CREDENTIAL_REVISION, migrated).commit()
            if (!ok) {
                return (migrated + 1L) to CredentialStoreState.PERSISTENCE_UNCERTAIN
            }
            migrated
        }
        val persistedUncertain = p.getBoolean(KEY_PERSISTENCE_UNCERTAIN, false)
        if (persistedUncertain) {
            return rev to CredentialStoreState.PERSISTENCE_UNCERTAIN
        }
        val hasCipher = !p.getString(KEY_CIPHERTEXT, null).isNullOrBlank()
        val hasUrl = !p.getString(KEY_BOUND_URL, null).isNullOrBlank()
        val state = when {
            hasCipher && hasUrl -> CredentialStoreState.READY
            !hasCipher && !hasUrl -> CredentialStoreState.UNAVAILABLE
            else -> CredentialStoreState.PERSISTENCE_UNCERTAIN
        }
        rev to state
    }

    /** Fast, lock-free read of the current opaque monotonic credential revision. */
    open fun credentialRevision(): Long = cachedRevision.get()

    /** Fast, lock-free read of the current credential store health state. */
    open fun credentialState(): CredentialStoreState = _credentialState.get()

    /**
     * Marks credential state as [CredentialStoreState.PERSISTENCE_UNCERTAIN] and advances revision
     * (e.g., when companion provider config persistence fails) so no pre-existing task can reuse old auth.
     */
    open fun markPersistenceUncertain(): Long = synchronized(revLock) {
        val nextRev = cachedRevision.get() + 1L
        cachedRevision.set(nextRev)
        _credentialState.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
        runCatching {
            prefs?.edit()
                ?.putLong(KEY_CREDENTIAL_REVISION, nextRev)
                ?.putBoolean(KEY_PERSISTENCE_UNCERTAIN, true)
                ?.commit()
        }
        nextRev
    }

    /**
     * Atomically encrypts & commits API Key + boundBaseUrl + incremented [credentialRevision].
     *
     * On persistence failure (`commit() == false` or exception):
     * - STILL advances [cachedRevision] so no pre-existing task can match the old revision.
     * - Transitions [credentialState] to [CredentialStoreState.PERSISTENCE_UNCERTAIN] so unverified
     *   in-memory SharedPreferences values are NEVER readable until a fresh verified save succeeds.
     */
    open fun saveApiKey(apiKey: String, boundBaseUrl: String): Boolean {
        val cleanKey = apiKey.trim()
        val normUrl = normalizeUrl(boundBaseUrl)
        require(cleanKey.isNotEmpty()) { "API key must not be empty" }
        require(normUrl.isNotEmpty()) { "Bound base URL must not be empty" }

        val encodedCiphertext = runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(cleanKey.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrElse {
            markPersistenceUncertain()
            return false
        }

        return synchronized(revLock) {
            val nextRev = cachedRevision.get() + 1L
            _credentialState.set(CredentialStoreState.MUTATING)
            val committed = runCatching {
                prefs?.edit()
                    ?.putString(KEY_CIPHERTEXT, encodedCiphertext)
                    ?.putString(KEY_BOUND_URL, normUrl)
                    ?.putLong(KEY_CREDENTIAL_REVISION, nextRev)
                    ?.putBoolean(KEY_PERSISTENCE_UNCERTAIN, false)
                    ?.commit() ?: true
            }.getOrDefault(false)

            // Always advance cachedRevision so old tasks can NEVER reuse an older revision after an attempted write.
            cachedRevision.set(nextRev)
            if (committed) {
                val p = prefs
                val verifiedConsistent = p == null || (
                    p.getString(KEY_BOUND_URL, null) == normUrl &&
                        !p.getString(KEY_CIPHERTEXT, null).isNullOrBlank() &&
                        p.getLong(KEY_CREDENTIAL_REVISION, -1L) == nextRev &&
                        !p.getBoolean(KEY_PERSISTENCE_UNCERTAIN, false)
                    )
                if (verifiedConsistent) {
                    _credentialState.set(CredentialStoreState.READY)
                    true
                } else {
                    _credentialState.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
                    false
                }
            } else {
                _credentialState.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
                runCatching {
                    prefs?.edit()
                        ?.putLong(KEY_CREDENTIAL_REVISION, nextRev)
                        ?.putBoolean(KEY_PERSISTENCE_UNCERTAIN, true)
                        ?.commit()
                }
                false
            }
        }
    }

    /**
     * Atomically reads `(apiKey, boundBaseUrl, credentialRevision)` under [revLock].
     * Strictly returns `null` whenever [credentialState] != [CredentialStoreState.READY].
     */
    open fun readCredentialSnapshot(baseUrl: String): BoundCredentialSnapshot? = synchronized(revLock) {
        if (_credentialState.get() != CredentialStoreState.READY) return null
        val p = prefs ?: return null
        if (p.getBoolean(KEY_PERSISTENCE_UNCERTAIN, false)) {
            _credentialState.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
            return null
        }
        val boundUrl = p.getString(KEY_BOUND_URL, null) ?: return null
        if (boundUrl != normalizeUrl(baseUrl)) return null
        val encoded = p.getString(KEY_CIPHERTEXT, null) ?: return null
        val rev = cachedRevision.get()
        if (p.getLong(KEY_CREDENTIAL_REVISION, -1L) != rev) {
            _credentialState.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
            return null
        }

        val plaintext = runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= GCM_IV_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val ciphertext = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull() ?: return null

        BoundCredentialSnapshot(
            apiKey = plaintext,
            boundBaseUrl = boundUrl,
            credentialRevision = rev
        )
    }

    /**
     * Atomically reads the credential snapshot ONLY IF:
     * 1. [credentialState] == [CredentialStoreState.READY], AND
     * 2. Persisted & cached revision BOTH exactly equal [expectedRevision].
     */
    open fun readCredentialSnapshotForRevision(
        baseUrl: String,
        expectedRevision: Long
    ): BoundCredentialSnapshot? = synchronized(revLock) {
        if (_credentialState.get() != CredentialStoreState.READY) return null
        if (cachedRevision.get() != expectedRevision) return null
        val snap = readCredentialSnapshot(baseUrl) ?: return null
        if (snap.credentialRevision != expectedRevision) null else snap
    }

    open fun getApiKeyForBaseUrl(baseUrl: String): String? = readCredentialSnapshot(baseUrl)?.apiKey

    open fun hasApiKeyBoundTo(baseUrl: String): Boolean = synchronized(revLock) {
        if (_credentialState.get() != CredentialStoreState.READY) return false
        val p = prefs ?: return false
        if (p.getBoolean(KEY_PERSISTENCE_UNCERTAIN, false)) return false
        val boundUrl = p.getString(KEY_BOUND_URL, null) ?: return false
        val encoded = p.getString(KEY_CIPHERTEXT, null) ?: return false
        boundUrl == normalizeUrl(baseUrl) && encoded.isNotBlank()
    }

    open fun boundBaseUrl(): String? = synchronized(revLock) {
        if (_credentialState.get() != CredentialStoreState.READY) return null
        prefs?.getString(KEY_BOUND_URL, null)
    }

    open fun clearApiKey(): Boolean = synchronized(revLock) {
        val nextRev = cachedRevision.get() + 1L
        _credentialState.set(CredentialStoreState.MUTATING)
        val committed = runCatching {
            prefs?.edit()
                ?.remove(KEY_CIPHERTEXT)
                ?.remove(KEY_BOUND_URL)
                ?.putLong(KEY_CREDENTIAL_REVISION, nextRev)
                ?.putBoolean(KEY_PERSISTENCE_UNCERTAIN, false)
                ?.commit() ?: true
        }.getOrDefault(false)

        cachedRevision.set(nextRev)
        if (committed) {
            _credentialState.set(CredentialStoreState.UNAVAILABLE)
            true
        } else {
            _credentialState.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
            runCatching {
                prefs?.edit()
                    ?.putLong(KEY_CREDENTIAL_REVISION, nextRev)
                    ?.putBoolean(KEY_PERSISTENCE_UNCERTAIN, true)
                    ?.commit()
            }
            false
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
        private const val KEY_PERSISTENCE_UNCERTAIN = "api_key_persistence_uncertain_v1"
    }
}
