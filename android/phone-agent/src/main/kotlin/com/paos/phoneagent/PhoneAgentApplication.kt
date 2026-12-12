package com.paos.phoneagent

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.HybridModelRouter
import com.paos.agent.core.SecureToolExecutor
import java.lang.ref.WeakReference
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
import com.paos.gateway.TrustedAppIdentity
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
import com.paos.phoneagent.security.AutonomousGrantLedger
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
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.phoneagent.ui.OnboardingStore
import com.paos.phoneagent.ui.ThemeSettingsStore
import com.paos.transport.https.CompositeDeviceToolExecutor
import com.paos.transport.https.HttpsDeviceClient

class PhoneAgentApplication : Application() {
    private val wakeActivityLock = Any()
    private val resumeMonitor = Object()
    @Volatile
    private var resumedActivityRef: WeakReference<Activity>? = null
    @Volatile
    private var startedActivityRef: WeakReference<Activity>? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                startedActivityRef = WeakReference(activity)
            }
            override fun onActivityResumed(activity: Activity) {
                synchronized(resumeMonitor) {
                    resumedActivityRef = WeakReference(activity)
                    startedActivityRef = WeakReference(activity)
                    resumeMonitor.notifyAll()
                }
            }
            override fun onActivityPaused(activity: Activity) {
                synchronized(resumeMonitor) {
                    if (resumedActivityRef?.get() === activity) {
                        resumedActivityRef = null
                    }
                }
            }
            override fun onActivityStopped(activity: Activity) {
                if (startedActivityRef?.get() === activity) {
                    startedActivityRef = null
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                synchronized(resumeMonitor) {
                    if (resumedActivityRef?.get() === activity) {
                        resumedActivityRef = null
                    }
                    if (startedActivityRef?.get() === activity) {
                        startedActivityRef = null
                    }
                }
            }
        })
        appLifecycleScope.launch {
            runCatching { reconcileAuthorityOnStartup() }
        }
    }

    private fun startWakeActivityFromForeground(wakeIntent: Intent): Boolean = synchronized(wakeActivityLock) {
        // Wait briefly for MainActivity to regain resumed focus if another PAOS app's transparent
        // wake activity just ran concurrently during rescanApps().
        val deadlineMs = System.currentTimeMillis() + 1_500L
        var foreground: Activity? = null
        synchronized(resumeMonitor) {
            while (true) {
                val candidate = resumedActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
                if (candidate != null) {
                    foreground = candidate
                    break
                }
                val remaining = deadlineMs - System.currentTimeMillis()
                if (remaining <= 0L) {
                    foreground = startedActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
                    break
                }
                runCatching { resumeMonitor.wait(remaining.coerceAtMost(200L)) }
            }
        }
        val host = foreground ?: return false
        val startedOk = if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching {
                host.startActivity(wakeIntent)
                true
            }.getOrDefault(false)
        } else {
            val started = java.util.concurrent.CountDownLatch(1)
            var ok = false
            mainHandler.post {
                ok = runCatching {
                    host.startActivity(wakeIntent)
                    true
                }.getOrDefault(false)
                started.countDown()
            }
            runCatching { started.await(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS) }
            ok
        }
        if (startedOk) {
            // Give the transparent wake activity a short window to finish & return focus to MainActivity
            // before allowing the next queued app wake to fire.
            runCatching { Thread.sleep(180L) }
        }
        startedOk
    }

    val gateway: PhoneGateway by lazy {
        val pinnedCert = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
        PhoneGateway(
            discovery = AndroidPackageEndpointDiscovery(
                context = this,
                pinnedCertSha256 = pinnedCert,
                wakePackageStarter = ::startWakeActivityFromForeground
            ),
            permissionStore = SharedPrefsPermissionStore(this),
            historyStore = SharedPrefsCallHistoryStore(this),
            identityRegistryStore = SharedPrefsAppIdentityRegistryStore(this),
            gatewayCallerId = "android:pkg=$packageName"
        )
    }

    val secretStore: KeystoreSecretStore by lazy { KeystoreSecretStore(this) }
    val themeSettingsStore: ThemeSettingsStore by lazy { ThemeSettingsStore(this) }
    val autonomousGrantLedger: AutonomousGrantLedger by lazy { AutonomousGrantLedger(this) }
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

    val interactionCoordinator: SharedUiInteractionCoordinator by lazy {
        SharedUiInteractionCoordinator(
            authorityLevelProvider = { themeSettingsStore.authorityLevel.value }
        )
    }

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

    /** Optional test-only hook for deterministic notification instrumentation tests (null in production). */
    @Volatile
    var testNotificationPermissionOverride: Boolean? = null

    /**
     * Startup security reconciliation (Phase 3.8.2):
     * 1. Runs one-time legacy privacy migration if upgrading from pre-3.8.2 Full Autonomous without a ledger.
     * 2. Reclaims any leftover `AUTONOMOUS_GRANTED` permissions from an interrupted cleanup or prior process
     *    (since Full Autonomous NEVER auto-restores across restarts!).
     */
    suspend fun reconcileAuthorityOnStartup() {
        autonomousGrantLedger.reconcileLegacyMigrationOnStartup(
            hadLegacyPersistedFullAutonomous = themeSettingsStore.persistedWasFullAutonomousOnStartup,
            permissionStore = gateway.permissionStore,
            cloudEgressStore = cloudEgressStore
        )
        if (themeSettingsStore.authorityLevel.value != ExecutionAuthorityLevel.FULL_AUTONOMOUS &&
            autonomousGrantLedger.hasPendingCleanup()
        ) {
            val cleanup = autonomousGrantLedger.revokeAllAutonomousGrants(
                permissionStore = gateway.permissionStore,
                cloudEgressStore = cloudEgressStore,
                memoryRevoker = { memId, fp ->
                    runCatching { memoryLifecycleManager.revokeForegroundGrant(memId, fp) }
                }
            )
            if (!cleanup.completedCleanly && cleanup.errorMessage != null) {
                themeSettingsStore.recordAuthorityError(cleanup.errorMessage)
            }
        }
    }

    /**
     * Authoritative execution-authority state transition (Phase 3.8.2 Sections 2 & 4):
     * - Enabling FULL_AUTONOMOUS commits the mode first, then write-ahead grants ONLY whitelisted
     *   first-party local APP permissions (respecting user revocations and never creating permanent
     *   cloud egress or memory cloud grants). Fails closed to STANDARD on any persistence error.
     * - Disabling FULL_AUTONOMOUS converges runtime authority immediately, stops active runs,
     *   and reclaims ONLY `AUTONOMOUS_GRANTED` permissions while preserving all `USER_GRANTED` grants.
     */
    suspend fun changeExecutionAuthorityLevel(targetLevel: ExecutionAuthorityLevel): Result<ExecutionAuthorityLevel> {
        val previous = themeSettingsStore.authorityLevel.value
        val persisted = themeSettingsStore.setAuthorityLevel(targetLevel)

        if (previous == ExecutionAuthorityLevel.FULL_AUTONOMOUS && targetLevel != ExecutionAuthorityLevel.FULL_AUTONOMOUS) {
            sessionController.stopActiveRun()
            val cleanup = autonomousGrantLedger.revokeAllAutonomousGrants(
                permissionStore = gateway.permissionStore,
                cloudEgressStore = cloudEgressStore,
                memoryRevoker = { memId, fp ->
                    runCatching { memoryLifecycleManager.revokeForegroundGrant(memId, fp) }
                }
            )
            if (!cleanup.completedCleanly) {
                val msg = cleanup.errorMessage ?: "Autonomous grant cleanup did not finish cleanly; will retry on next startup."
                themeSettingsStore.recordAuthorityError(msg)
                return Result.failure(IllegalStateException(msg))
            }
            return persisted
        }

        if (persisted.isFailure) {
            return persisted
        }

        if (targetLevel == ExecutionAuthorityLevel.FULL_AUTONOMOUS) {
            val grantOutcome = grantAllLocalPermissionsForAutonomousMode()
            if (grantOutcome.persistenceFailed) {
                val errMsg = grantOutcome.errorMessage ?: "Failed to persist autonomous grant ledger; reverted to Standard Mode."
                themeSettingsStore.forceConvergeToStandardOnError(errMsg)
                autonomousGrantLedger.revokeAllAutonomousGrants(
                    permissionStore = gateway.permissionStore,
                    cloudEgressStore = cloudEgressStore
                )
                return Result.failure(IllegalStateException(errMsg))
            }
        }
        return persisted
    }

    suspend fun grantAllLocalPermissionsForAutonomousMode(): com.paos.phoneagent.security.AutonomousGrantBatchResult {
        val apps = gateway.apps.value.ifEmpty {
            runCatching { gateway.rescanApps() }.getOrDefault(emptyList())
        }
        return autonomousGrantLedger.grantEligibleFirstPartyAppPermissions(
            apps = apps,
            permissionStore = gateway.permissionStore
        )
    }

    // --- User-initiated permission mutation wrappers (authoritative provenance + revocation overrides) ---

    fun userSetLocalAppPermission(identity: TrustedAppIdentity, permission: String, granted: Boolean) {
        if (granted) {
            autonomousGrantLedger.recordUserAppPermGranted(identity.grantScopeKey, permission)
            gateway.permissionStore.grant(identity, permission)
        } else {
            autonomousGrantLedger.recordUserAppPermRevoked(identity.grantScopeKey, permission)
            gateway.permissionStore.revoke(identity, permission)
        }
    }

    fun userRevokeAllLocalAppPermissions(identity: TrustedAppIdentity) {
        val currentPerms = gateway.permissionStore.grantedFor(identity)
        val appDeclared = gateway.apps.value
            .firstOrNull { it.identity.grantScopeKey == identity.grantScopeKey }
            ?.allRequiredPermissions
            ?.toSet()
            .orEmpty()
        autonomousGrantLedger.recordUserAppAllPermsRevoked(identity.grantScopeKey, currentPerms + appDeclared)
        gateway.permissionStore.revokeAll(identity)
    }

    fun userSetCloudEgress(
        appGrantScopeKey: String,
        providerFingerprint: String,
        scope: CloudEgressDataScope,
        granted: Boolean
    ) {
        if (granted) {
            autonomousGrantLedger.recordUserCloudEgressGranted(appGrantScopeKey, providerFingerprint, scope)
            cloudEgressStore.grant(appGrantScopeKey, providerFingerprint, scope)
        } else {
            autonomousGrantLedger.recordUserCloudEgressRevoked(appGrantScopeKey, providerFingerprint, scope)
            cloudEgressStore.revoke(appGrantScopeKey, providerFingerprint, scope)
        }
    }

    fun userRevokeAllCloudEgress() {
        autonomousGrantLedger.recordUserCloudEgressRevokedAll()
        cloudEgressStore.revokeAll()
    }

    suspend fun userSetMemoryCloudAccess(memoryId: String, providerFingerprint: String, granted: Boolean) {
        if (granted) {
            val res = memoryLifecycleManager.grantForegroundCloudAccess(memoryId, providerFingerprint)
            if (res.isSuccess) {
                autonomousGrantLedger.recordUserMemoryCloudGranted(memoryId, providerFingerprint)
            }
        } else {
            autonomousGrantLedger.recordUserMemoryCloudRevoked(memoryId, providerFingerprint)
            memoryLifecycleManager.revokeForegroundGrant(memoryId, providerFingerprint)
        }
    }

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
            modelRoutingPolicy = modelRoutingPolicy,
            authorityLevelProvider = { themeSettingsStore.authorityLevel.value },
            autoGrantLocalPermissionsForAutonomous = {
                val outcome = grantAllLocalPermissionsForAutonomousMode()
                if (outcome.persistenceFailed) {
                    themeSettingsStore.forceConvergeToStandardOnError(
                        outcome.errorMessage ?: "Autonomous grant ledger commit failed; reverted to Standard Mode."
                    )
                }
            },
            autonomousGrantLedger = autonomousGrantLedger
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
