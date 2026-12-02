package com.paos.gateway

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceIdentity
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DeviceType
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.util.UUID

/**
 * Hardware/TEE-backed Android device identity store (Phase 3 Section 8).
 *
 * - Generates an EC P-256 keypair inside `AndroidKeyStore` (private key NEVER leaves Keystore and cannot be exported).
 * - Self-signs an X.509 v3 certificate with the Keystore private key via [DeviceCertificateGenerator].
 * - Persists ONLY public metadata (`deviceId`, `deviceName`, `certPem`, `certSha256`) in private SharedPreferences.
 */
class AndroidDeviceIdentityStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var cached: DeviceKeyMaterial? = null

    @Synchronized
    fun loadOrCreateKeyMaterial(): DeviceKeyMaterial {
        cached?.let { return it }

        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingId = prefs.getString(KEY_DEVICE_ID, null)
        val existingName = prefs.getString(KEY_DEVICE_NAME, null)
        val existingCertPem = prefs.getString(KEY_CERT_PEM, null)

        if (existingId != null && existingCertPem != null && ks.containsAlias(KEY_ALIAS)) {
            val privateKey = ks.getKey(KEY_ALIAS, null) as? PrivateKey
            val cert = runCatching { DeviceCertificateGenerator.parsePem(existingCertPem) }.getOrNull()
            if (privateKey != null && cert != null) {
                val fp = DeviceCertificateGenerator.sha256Fingerprint(cert)
                val identity = DeviceIdentity(
                    deviceId = existingId,
                    deviceName = existingName ?: defaultDeviceName(),
                    deviceType = DeviceType.ANDROID_PHONE,
                    certSha256 = fp
                )
                return DeviceKeyMaterial(identity, privateKey, cert).also { cached = it }
            }
        }

        val deviceId = existingId ?: "android-${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val deviceName = existingName ?: defaultDeviceName()

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512
            )
            .build()
        kpg.initialize(spec)
        val kp = kpg.generateKeyPair()

        val cert = DeviceCertificateGenerator.buildSelfSignedCertificate(
            deviceId = deviceId,
            deviceName = deviceName,
            publicKey = kp.public,
            privateKey = kp.private
        )
        val fp = DeviceCertificateGenerator.sha256Fingerprint(cert)
        val pem = DeviceCertificateGenerator.toPem(cert)

        prefs.edit()
            .putString(KEY_DEVICE_ID, deviceId)
            .putString(KEY_DEVICE_NAME, deviceName)
            .putString(KEY_CERT_PEM, pem)
            .putString(KEY_CERT_SHA256, fp)
            .apply()

        val identity = DeviceIdentity(
            deviceId = deviceId,
            deviceName = deviceName,
            deviceType = DeviceType.ANDROID_PHONE,
            certSha256 = fp
        )
        return DeviceKeyMaterial(identity, kp.private, cert).also { cached = it }
    }

    private fun defaultDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotBlank()) "Android ($model)" else "Android Phone"
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "paos_device_mtls_ec_key_v2"
        private const val PREFS_NAME = "paos_device_identity"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_CERT_PEM = "cert_pem"
        private const val KEY_CERT_SHA256 = "cert_sha256"
    }
}
