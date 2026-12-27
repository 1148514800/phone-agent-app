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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DiscoveryResult(
    val trustedEndpoints: List<DiscoveredEndpoint>,
    val rejectedEndpoints: List<RejectedEndpoint>
)

interface EndpointDiscovery {
    suspend fun discover(): DiscoveryResult
}

/**
 * Scoped PackageManager inventory only. Constructing a transport never binds its service.
 * A component claiming an appId through metadata is restricted to that id, including on a full scan.
 * AAP v0.1 components without a declaration continue to work through app/describe.
 */
class AndroidPackageEndpointDiscovery(
    context: Context,
    private val pinnedCertSha256: String? = null,
    private val wakePackageStarter: ((Intent) -> Boolean)? = null
) : EndpointDiscovery {

    private val appContext = context.applicationContext
    private val pm get() = appContext.packageManager

    // The six deployed manifests predate the optional component constraint. These are
    // exact, signed components only. Package prefixes or arbitrary appIds are never inferred.
    private val legacyComponents = listOf("alarm", "calendar", "camera", "gallery", "notes", "todo")
        .associate { id ->
            "com.paos.$id/.agent.${id.replaceFirstChar { it.uppercaseChar() }}AgentService" to "paos.$id"
        }

    @Suppress("DEPRECATION")
    private fun components(pkg: String? = null) = Intent(BinderConstants.ACTION_AAP_SERVICE).setPackage(pkg)
        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES).let { intent ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
            } else {
                pm.queryIntentServices(intent, PackageManager.GET_META_DATA)
            }
        }.mapNotNull { it.serviceInfo }

    private fun installedVersion(pkg: String): Long? = try {
        pm.getPackageInfo(pkg, 0).lastUpdateTime
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    override suspend fun discover(): DiscoveryResult = withContext(Dispatchers.IO) {
        val trusted = mutableListOf<DiscoveredEndpoint>()
        val rejected = mutableListOf<RejectedEndpoint>()
        val resolved = components()
        val byPackage = resolved.groupBy { it.packageName }
        val identities = PackageIdentityVerifier.verifyTargets(appContext, byPackage.keys, pinnedCertSha256)
        for (svc in resolved) {
            val pkg = svc.packageName
            val cls = svc.name
            val check = identities.getValue(pkg)
            if (check is IdentityVerificationResult.Rejected) {
                rejected.add(RejectedEndpoint(pkg, cls, check.reason))
                continue
            }
            val identity = (check as IdentityVerificationResult.Verified).identity
            val version = check.installVersion
            if (version == null || svc.applicationInfo.uid != identity.uid) {
                rejected.add(RejectedEndpoint(pkg, cls, "Package changed during discovery"))
                continue
            }
            val component = ComponentName(pkg, cls)
            val key = component.flattenToShortString()
            val services = byPackage.getValue(pkg).map { it.name }.toSet()
            val constraint = legacyComponents[key] ?: svc.metaData?.getString("com.paos.aap.APP_ID")?.takeIf {
                it.isNotBlank() && it.length <= 128 && '|' !in it
            }
            val transport = BinderAapTransport(
                context = appContext, componentName = component, pinnedCertSha256 = pinnedCertSha256,
                wakePackageStarter = wakePackageStarter
            )
            trusted.add(
                DiscoveredEndpoint(
                    endpointKey = key, packageName = pkg, serviceName = cls,
                    verifiedUid = identity.uid, certSha256 = identity.certSha256, transport = transport,
                    expectedAppId = constraint, installVersion = version,
                    stillTrustedForDiscovery = {
                        val current = PackageIdentityVerifier.verifyTargetApp(appContext, pkg, pinnedCertSha256)
                        current is IdentityVerificationResult.Verified && current.identity == identity &&
                            current.installVersion == version
                    },
                    // New services of this principal cannot bypass duplicate-appId checks.
                    // Other packages cannot supersede this pinned owner.
                    installMatches = {
                        withContext(Dispatchers.IO) {
                            installedVersion(pkg) == version &&
                                components(pkg).filter { it.applicationInfo.uid == identity.uid }
                                    .map { it.name }.toSet() == services
                        }
                    },
                    isConnected = transport::isConnected,
                    connectionState = transport.connectionState,
                    disconnect = transport::disconnect
                )
            )
        }
        DiscoveryResult(
            trustedEndpoints = trusted.sortedBy { it.endpointKey },
            rejectedEndpoints = rejected.sortedBy { it.packageName }
        )
    }
}
