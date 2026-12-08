package com.paos.phoneagent

import android.app.Application
import com.paos.agent.core.SecureToolExecutor
import com.paos.gateway.AndroidDeviceIdentityStore
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.GatewayAgentToolExecutor
import com.paos.gateway.PhoneGateway
import com.paos.gateway.PhoneNetworkServer
import com.paos.gateway.SharedPrefsAppIdentityRegistryStore
import com.paos.gateway.SharedPrefsCallHistoryStore
import com.paos.gateway.SharedPrefsDevicePermissionStore
import com.paos.gateway.SharedPrefsDeviceTrustStore
import com.paos.gateway.SharedPrefsPermissionStore
import com.paos.gateway.SharedPrefsRemoteOperationLedger
import com.paos.phoneagent.security.KeystoreSecretStore
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.security.SharedPrefsCloudEgressStore
import com.paos.phoneagent.security.SharedPrefsPendingWriteJournal
import com.paos.phoneagent.security.TransientApiKeyDraftStore
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.session.storage.AndroidKeystoreChatCipher
import com.paos.phoneagent.session.storage.SessionDatabase
import com.paos.phoneagent.session.storage.SessionRepository
import com.paos.phoneagent.voice.SpeechRecognitionEngine
import com.paos.transport.https.CompositeDeviceToolExecutor
import com.paos.transport.https.HttpsDeviceClient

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
    val transientApiKeyDraftStore: TransientApiKeyDraftStore by lazy { TransientApiKeyDraftStore() }
    val cloudEgressStore: SharedPrefsCloudEgressStore by lazy { SharedPrefsCloudEgressStore(this) }
    val pendingWriteJournal: SharedPrefsPendingWriteJournal by lazy { SharedPrefsPendingWriteJournal(this) }

    // Phase 3 Cross-Device Identity, Trust, Permissions & mTLS Transport
    val deviceIdentityStore: AndroidDeviceIdentityStore by lazy { AndroidDeviceIdentityStore(this) }
    val deviceTrustStore: SharedPrefsDeviceTrustStore by lazy { SharedPrefsDeviceTrustStore(this) }
    val devicePermissionStore: SharedPrefsDevicePermissionStore by lazy { SharedPrefsDevicePermissionStore(this) }
    val remoteOperationLedger: SharedPrefsRemoteOperationLedger by lazy { SharedPrefsRemoteOperationLedger(this) }
    val httpsDeviceClient: HttpsDeviceClient by lazy {
        HttpsDeviceClient(localKeyMaterialProvider = { deviceIdentityStore.loadOrCreateKeyMaterial() })
    }

    val interactionCoordinator: SharedUiInteractionCoordinator by lazy { SharedUiInteractionCoordinator() }

    /**
     * Unified local Binder + paired remote HTTPS tool executor exposed to [secureToolExecutor].
     */
    val compositeToolExecutor: CompositeDeviceToolExecutor by lazy {
        CompositeDeviceToolExecutor(
            localExecutor = GatewayAgentToolExecutor(gateway),
            trustStore = deviceTrustStore,
            remoteClient = httpsDeviceClient,
            localDeviceIdProvider = { "local-android" }
        )
    }

    /**
     * Single unified Secure Tool Execution Layer shared by:
     * 1. Phone Agent LLM ([sessionController] -> AgentRuntime)
     * 2. Manual Debug Console (AdvancedDebugConsole)
     * 3. Paired Mac Remote Requests ([phoneNetworkServer])
     */
    val secureToolExecutor: SecureToolExecutor by lazy {
        SecureToolExecutor(
            toolExecutor = compositeToolExecutor,
            approvalGate = interactionCoordinator,
            pendingWriteJournal = pendingWriteJournal,
            remoteOperationLedger = remoteOperationLedger
        )
    }

    /**
     * Foreground Phone Gateway mTLS HTTPS Server (DEFAULT OFF; enabled explicitly in Devices UI).
     */
    val phoneNetworkServer: PhoneNetworkServer by lazy {
        PhoneNetworkServer(
            keyMaterialProvider = { deviceIdentityStore.loadOrCreateKeyMaterial() },
            trustStore = deviceTrustStore,
            permissionStore = devicePermissionStore,
            gateway = gateway,
            secureToolExecutor = secureToolExecutor,
            crossDeviceEgressPrompt = interactionCoordinator
        )
    }

    val sessionDatabase: SessionDatabase by lazy { SessionDatabase.create(this) }
    val chatContentCipher: AndroidKeystoreChatCipher by lazy { AndroidKeystoreChatCipher() }
    val sessionRepository: SessionRepository by lazy { SessionRepository(sessionDatabase, chatContentCipher) }

    /** Optional test-only hooks for deterministic voice input UI instrumentation tests (null in production). */
    @Volatile
    var testSpeechEngineOverride: SpeechRecognitionEngine? = null

    @Volatile
    var testVoicePermissionOverride: Boolean? = null

    /**
     * AgentSessionController holds ONLY [secureToolExecutor] (never PhoneGateway or PermissionStore).
     */
    val sessionController: AgentSessionController by lazy {
        AgentSessionController(
            secureToolExecutor = secureToolExecutor,
            interactionCoordinator = interactionCoordinator,
            modelConfigStore = modelConfigStore,
            cloudEgressStore = cloudEgressStore,
            sessionRepository = sessionRepository
        )
    }
}
