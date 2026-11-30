package com.paos.phoneagent

import android.app.Application
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.PhoneGateway
import com.paos.gateway.SharedPrefsAppIdentityRegistryStore
import com.paos.gateway.SharedPrefsCallHistoryStore
import com.paos.gateway.SharedPrefsPermissionStore

class PhoneAgentApplication : Application() {
    val gateway: PhoneGateway by lazy {
        val pinnedCert = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
        PhoneGateway(
            discovery = AndroidPackageEndpointDiscovery(this, pinnedCertSha256 = pinnedCert),
            permissionStore = SharedPrefsPermissionStore(this),
            historyStore = SharedPrefsCallHistoryStore(this),
            identityRegistryStore = SharedPrefsAppIdentityRegistryStore(this),
            gatewayCallerId = "android:pkg=$packageName"
        )
    }
}
