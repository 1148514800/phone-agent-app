package com.paos.transport.binder

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.paos.protocol.lowerHex
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class VerifiedPackageIdentity(
    val packageName: String,
    val uid: Int,
    val certSha256: String
) {
    val canonicalCallerId: String
        get() = "android:pkg=$packageName;uid=$uid;cert=${certSha256.take(16)}"
}

sealed class IdentityVerificationResult {
    data class Verified(
        val identity: VerifiedPackageIdentity,
        val installVersion: Long? = null,
        val stopped: Boolean = false
    ) : IdentityVerificationResult()
    data class Rejected(val reason: String) : IdentityVerificationResult()
}

/**
 * Cryptographic package, UID, and signing-certificate verifier backed by Android PackageManager.
 * Enforces both signature matching AND explicit package allowlisting so arbitrary same-signed apps
 * cannot impersonate the trusted Gateway.
 */
object PackageIdentityVerifier {

    fun verifyCallingGateway(
        context: Context,
        callingUid: Int,
        trustedGatewayPackage: String = BinderConstants.TRUSTED_GATEWAY_PACKAGE,
        pinnedCertSha256: String? = null
    ): IdentityVerificationResult {
        val pm = context.packageManager
        val packagesForUid = pm.getPackagesForUid(callingUid)
            ?: return IdentityVerificationResult.Rejected("No packages resolved for calling UID $callingUid")

        if (packagesForUid.isEmpty()) {
            return IdentityVerificationResult.Rejected("Empty package list for calling UID $callingUid")
        }

        // Strict boundary: calling UID must belong exclusively to the trusted gateway package
        if (packagesForUid.size != 1 || packagesForUid[0] != trustedGatewayPackage) {
            return IdentityVerificationResult.Rejected(
                "Calling UID $callingUid (${packagesForUid.joinToString()}) is not trusted gateway '$trustedGatewayPackage'"
            )
        }

        val selfCerts = getSigningCertSha256Set(pm, context.packageName)
        if (selfCerts.isEmpty()) {
            return IdentityVerificationResult.Rejected("Unable to read local signing certificate")
        }

        val callerCerts = getSigningCertSha256Set(pm, trustedGatewayPackage)
        if (callerCerts.isEmpty()) {
            return IdentityVerificationResult.Rejected("Unable to read signing certificate for $trustedGatewayPackage")
        }

        val expectedCert = pinnedCertSha256?.lowercase()?.takeIf { it.isNotBlank() }
        val matchedCert = callerCerts.firstOrNull { cert ->
            cert in selfCerts && (expectedCert == null || cert == expectedCert)
        } ?: return IdentityVerificationResult.Rejected(
            "Signing certificate mismatch for $trustedGatewayPackage"
        )

        return IdentityVerificationResult.Verified(
            VerifiedPackageIdentity(
                packageName = trustedGatewayPackage,
                uid = callingUid,
                certSha256 = matchedCert
            )
        )
    }

    fun verifyTargetApp(
        context: Context,
        targetPackageName: String,
        pinnedCertSha256: String? = null
    ): IdentityVerificationResult {
        val pm = context.packageManager
        return verifyTarget(pm, targetPackageName, pinnedCertSha256, getSigningCertSha256Set(pm, context.packageName))
    }

    /** One observation per package in this inventory only. No cross-scan identity cache. */
    suspend fun verifyTargets(
        context: Context, targets: Set<String>, pinnedCertSha256: String?
    ): Map<String, IdentityVerificationResult> {
        if (targets.isEmpty()) return emptyMap()
        val pm = context.packageManager
        val self = getSigningCertSha256Set(pm, context.packageName)
        return targets.associateWith {
            currentCoroutineContext().ensureActive()
            verifyTarget(pm, it, pinnedCertSha256, self)
        }
    }

    private fun verifyTarget(
        pm: PackageManager, targetPackageName: String, pinnedCertSha256: String?, selfCerts: Set<String>
    ): IdentityVerificationResult {
        val pkg = signedPackage(pm, targetPackageName)
        val appInfo = pkg?.applicationInfo
        if (pkg == null || appInfo == null || pkg.packageName != targetPackageName ||
            appInfo.packageName != targetPackageName) {
            return IdentityVerificationResult.Rejected("Package '$targetPackageName' is not installed")
        }
        if (selfCerts.isEmpty()) {
            return IdentityVerificationResult.Rejected("Unable to read gateway signing certificate")
        }

        val targetCerts = certificates(pkg)
        if (targetCerts.isEmpty()) {
            return IdentityVerificationResult.Rejected("Unable to read target signing certificate for $targetPackageName")
        }

        val expectedCert = pinnedCertSha256?.lowercase()?.takeIf { it.isNotBlank() }
        val matchedCert = targetCerts.firstOrNull { cert ->
            cert in selfCerts && (expectedCert == null || cert == expectedCert)
        } ?: return IdentityVerificationResult.Rejected(
            "Target package '$targetPackageName' is not signed with trusted first-party certificate"
        )

        return IdentityVerificationResult.Verified(
            VerifiedPackageIdentity(
                packageName = targetPackageName,
                uid = appInfo.uid,
                certSha256 = matchedCert
            ),
            installVersion = pkg.lastUpdateTime,
            stopped = appInfo.flags and android.content.pm.ApplicationInfo.FLAG_STOPPED != 0
        )
    }

    fun getSigningCertSha256Set(pm: PackageManager, packageName: String): Set<String> =
        signedPackage(pm, packageName)?.let(::certificates).orEmpty()

    @Suppress("DEPRECATION")
    private fun signedPackage(pm: PackageManager, packageName: String): PackageInfo? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }

    @Suppress("DEPRECATION")
    private fun certificates(pkgInfo: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            pkgInfo.signatures
        } ?: return emptySet()

        return signatures.map { sig ->
            val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
            digest.lowerHex()
        }.toSet()
    }
}
