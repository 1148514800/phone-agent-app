package com.paos.phoneagent

import android.app.Application
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.GatewayAgentToolExecutor
import com.paos.gateway.PhoneGateway
import com.paos.gateway.SharedPrefsAppIdentityRegistryStore
import com.paos.gateway.SharedPrefsCallHistoryStore
import com.paos.gateway.SharedPrefsPermissionStore
import com.paos.phoneagent.security.KeystoreSecretStore
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.security.SharedPrefsCloudEgressStore
import com.paos.phoneagent.security.SharedPrefsPendingWriteJournal
import com.paos.phoneagent.session.AgentSessionController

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

    val secretStore: KeystoreSecretStore by lazy { KeystoreSecretStore(this) }
    val modelConfigStore: ModelConfigStore by lazy { ModelConfigStore(this, secretStore) }
    val cloudEgressStore: SharedPrefsCloudEgressStore by lazy { SharedPrefsCloudEgressStore(this) }
    val pendingWriteJournal: SharedPrefsPendingWriteJournal by lazy { SharedPrefsPendingWriteJournal(this) }

    /**
     * AgentSessionController receives ONLY the restricted GatewayAgentToolExecutor
     * (never PhoneGateway, PermissionStore, or AppIdentityRegistryStore).
     */
    val sessionController: AgentSessionController by lazy {
        AgentSessionController(
            toolExecutor = GatewayAgentToolExecutor(gateway),
            modelConfigStore = modelConfigStore,
            cloudEgressStore = cloudEgressStore,
            pendingWriteJournal = pendingWriteJournal
        )
    }
}
