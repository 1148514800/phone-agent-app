package com.paos.phoneagent

import android.app.Application
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.HybridModelRouter
import com.paos.agent.core.SecureToolExecutor
import com.paos.phoneagent.localmodel.LiteRtLocalModelProvider
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelSettingsStore
import com.paos.phoneagent.localmodel.NetworkConnectivityChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
import com.paos.locale.AppLocaleManager
import com.paos.memory.MemoryLifecycleManager
import com.paos.phoneagent.memory.MemoryDatabase
import com.paos.phoneagent.memory.MemorySettingsStore
import com.paos.phoneagent.memory.RoomMemoryRepository
import com.paos.phoneagent.proactive.ProactiveDatabase
import com.paos.phoneagent.proactive.ProactiveSettingsStore
import com.paos.phoneagent.proactive.ProactiveTaskEngine
import com.paos.phoneagent.proactive.RunCoordinator
import com.paos.phoneagent.proactive.ScheduleRepository
import com.paos.phoneagent.proactive.ScheduledTaskPolicy
import com.paos.phoneagent.proactive.TaskNotificationManager
import com.paos.phoneagent.proactive.TaskScheduler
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
import com.paos.phoneagent.ui.OnboardingStore
import com.paos.phoneagent.ui.ThemeSettingsStore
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
    val themeSettingsStore: ThemeSettingsStore by lazy { ThemeSettingsStore(this) }
    val onboardingStore: OnboardingStore by lazy { OnboardingStore(this) }
    val localModelSettingsStore: LocalModelSettingsStore by lazy { LocalModelSettingsStore(this) }
    val modelRoutingPolicy: DefaultModelRoutingPolicy by lazy {
        val initialCfg = localModelSettingsStore.loadConfig()
        DefaultModelRoutingPolicy(
            initialRoutingMode = initialCfg.routingMode,
            initialAllowCloudFallbackInLocalFirst = initialCfg.allowCloudFallbackInLocalFirst,
            initialPrivacyRequiresLocalOnly = false,
            initialCloudProviderFingerprint = null
        )
    }
    val modelConfigStore: ModelConfigStore by lazy { ModelConfigStore(this, secretStore, modelRoutingPolicy) }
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

    // Phase 3.6 Independent Encrypted Long-Term Memory Engine (`paos_memory.db`)
    val memoryDatabase: MemoryDatabase by lazy { MemoryDatabase.create(this) }
    val memoryCipher: AndroidKeystoreChatCipher by lazy { AndroidKeystoreChatCipher(RoomMemoryRepository.MEMORY_KEY_ALIAS) }
    val memoryRepository: RoomMemoryRepository by lazy { RoomMemoryRepository(memoryDatabase, memoryCipher) }
    val memorySettingsStore: MemorySettingsStore by lazy { MemorySettingsStore(this) }
    val memoryLifecycleManager: MemoryLifecycleManager by lazy { MemoryLifecycleManager(memoryRepository) }

    // Phase 3.7 On-Device LLM (LiteRT-LM) & Hybrid Model Router
    private val appLifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var localModelManagerInitialized = false
    val localModelManager: LocalModelManager by lazy {
        localModelManagerInitialized = true
        LocalModelManager(this, localModelSettingsStore, routingPolicy = modelRoutingPolicy)
    }
    val localModelProvider: LiteRtLocalModelProvider by lazy { LiteRtLocalModelProvider(localModelManager) }
    val networkConnectivityChecker: NetworkConnectivityChecker by lazy { NetworkConnectivityChecker(this) }
    val hybridModelRouter: HybridModelRouter by lazy { HybridModelRouter() }

    /** Single unified RunCoordinator governing Manual Chat, Proactive AI Tasks, and Local Rule Tasks. */
    val runCoordinator: RunCoordinator by lazy { RunCoordinator() }

    /** Optional test-only hooks for deterministic voice & notification instrumentation tests (null in production). */
    @Volatile
    var testSpeechEngineOverride: SpeechRecognitionEngine? = null

    @Volatile
    var testVoicePermissionOverride: Boolean? = null

    @Volatile
    var testNotificationPermissionOverride: Boolean? = null

    /**
     * Single shared AgentSessionController (holds ONLY [secureToolExecutor], never PhoneGateway/PermissionStore).
     * Its [AgentRuntime] instance is shared with [proactiveTaskEngine] — never creating a second Agent Loop!
     */
    val sessionController: AgentSessionController by lazy {
        AgentSessionController(
            secureToolExecutor = secureToolExecutor,
            interactionCoordinator = interactionCoordinator,
            modelConfigStore = modelConfigStore,
            cloudEgressStore = cloudEgressStore,
            sessionRepository = sessionRepository,
            runCoordinator = runCoordinator,
            memoryManager = memoryLifecycleManager,
            memorySettingsStore = memorySettingsStore,
            localModelManager = localModelManager,
            localModelProvider = localModelProvider,
            networkConnectivityChecker = networkConnectivityChecker,
            hybridModelRouter = hybridModelRouter,
            isZhLocaleProvider = {
                AppLocaleManager.createLocalizedContext(this).resources.configuration.locales[0]?.language == "zh"
            },
            modelRoutingPolicy = modelRoutingPolicy
        )
    }

    val proactiveDatabase: ProactiveDatabase by lazy { ProactiveDatabase.create(this) }
    val scheduleRepository: ScheduleRepository by lazy { ScheduleRepository(proactiveDatabase, chatContentCipher) }
    val proactiveSettingsStore: ProactiveSettingsStore by lazy { ProactiveSettingsStore(this) }
    val scheduledTaskPolicy: ScheduledTaskPolicy by lazy { ScheduledTaskPolicy(secureToolExecutor, modelConfigStore) }
    val taskScheduler: TaskScheduler by lazy { TaskScheduler(this) }
    val taskNotificationManager: TaskNotificationManager by lazy {
        TaskNotificationManager(this) { testNotificationPermissionOverride }
    }

    val proactiveTaskEngine: ProactiveTaskEngine by lazy {
        ProactiveTaskEngine(
            context = this,
            repository = scheduleRepository,
            settingsStore = proactiveSettingsStore,
            policy = scheduledTaskPolicy,
            scheduler = taskScheduler,
            runCoordinator = runCoordinator,
            notificationManager = taskNotificationManager,
            agentRuntime = sessionController.sharedAgentRuntime,
            secureToolExecutor = secureToolExecutor,
            gateway = gateway,
            modelConfigStore = modelConfigStore,
            memoryManager = memoryLifecycleManager,
            memorySettingsStore = memorySettingsStore,
            localModelManager = localModelManager,
            modelRoutingPolicy = modelRoutingPolicy
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (localModelManagerInitialized) {
            appLifecycleScope.launch {
                runCatching { localModelManager.onTrimMemory(level) }
            }
        }
    }
}
