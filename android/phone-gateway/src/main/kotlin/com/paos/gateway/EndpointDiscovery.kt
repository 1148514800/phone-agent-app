package com.paos.gateway

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.paos.transport.binder.BinderAapTransport
import com.paos.transport.binder.BinderConstants
import com.paos.transport.binder.IdentityVerificationResult
import com.paos.transport.binder.PackageIdentityVerifier

data class DiscoveryResult(
    val trustedEndpoints: List<DiscoveredEndpoint>,
    val rejectedEndpoints: List<RejectedEndpoint>
)

interface EndpointDiscovery {
    suspend fun discover(): DiscoveryResult
}

/**
 * Discovers first-party PAOS Agent Services via PackageManager using scoped `<queries>`
 * (never QUERY_ALL_PACKAGES) and verifies package UID + signing certificate BEFORE trusting.
 */
class AndroidPackageEndpointDiscovery(
    private val context: Context,
    private val pinnedCertSha256: String? = null,
    private val wakePackageStarter: ((Intent) -> Boolean)? = null
) : EndpointDiscovery {

    private val appContext = context.applicationContext

    override suspend fun discover(): DiscoveryResult {
        val intent = Intent(BinderConstants.ACTION_AAP_SERVICE).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        val pm = appContext.packageManager
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, 0)
        }

        val trusted = mutableListOf<DiscoveredEndpoint>()
        val rejected = mutableListOf<RejectedEndpoint>()

        for (info in resolved) {
            val svc = info.serviceInfo ?: continue
            val pkg = svc.packageName
            val cls = svc.name

            // Verify signing certificate and package identity BEFORE trusting or binding
            when (val check = PackageIdentityVerifier.verifyTargetApp(appContext, pkg, pinnedCertSha256)) {
                is IdentityVerificationResult.Rejected -> {
                    rejected.add(RejectedEndpoint(pkg, cls, check.reason))
                }
                is IdentityVerificationResult.Verified -> {
                    val component = ComponentName(pkg, cls)
                    val transport = BinderAapTransport(
                        context = appContext,
                        componentName = component,
                        pinnedCertSha256 = pinnedCertSha256,
                        wakePackageStarter = wakePackageStarter
                    )
                    trusted.add(
                        DiscoveredEndpoint(
                            endpointKey = component.flattenToShortString(),
                            packageName = pkg,
                            serviceName = cls,
                            verifiedUid = check.identity.uid,
                            certSha256 = check.identity.certSha256,
                            transport = transport,
                            stillTrustedForDiscovery = {
                                val current = PackageIdentityVerifier.verifyTargetApp(appContext, pkg, pinnedCertSha256)
                                current is IdentityVerificationResult.Verified && current.identity == check.identity
                            },
                            disconnect = { transport.disconnect() }
                        )
                    )
                }
            }
        }

        return DiscoveryResult(
            trustedEndpoints = trusted.sortedBy { it.endpointKey },
            rejectedEndpoints = rejected.sortedBy { it.packageName }
        )
    }
}
