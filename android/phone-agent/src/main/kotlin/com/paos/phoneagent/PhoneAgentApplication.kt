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
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import com.paos.gateway.AppConnectionStatus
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
import com.paos.phoneagent.security.PermissionCoordinator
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
    @Volatile private var idleRelease: Job? = null
    @Volatile private var activeHandoff: Pair<String, Long>? = null

    // GrantCheckProvider needs the live route while the user works in the foreground peer.
    // Keep only a successfully launched peer, at most for the existing deferred-task lifetime.
    internal fun handoffLaunched(appId: String) {
        activeHandoff = appId to (android.os.SystemClock.elapsedRealtime() + 30 * 60_000L)
    }

    // One debounce per background transition. No polling and no long-lived binder service.
    @Synchronized internal fun releaseBackgroundApps() {
        idleRelease?.cancel()
        idleRelease = appLifecycleScope.launch {
            delay(15_000L)
            if (startedActivityRef?.get() != null || phoneNetworkServer.isRunning.value) return@launch
            gateway.connectingAppIds.first { it.isEmpty() }
            runCoordinator.activeRun.first { it == null }
            if (startedActivityRef?.get() != null || phoneNetworkServer.isRunning.value) return@launch
            val handoff = activeHandoff
            if (handoff != null) {
                gateway.releaseIdleConnections(setOf(handoff.first))
                delay((handoff.second - android.os.SystemClock.elapsedRealtime()).coerceIn(0L, 30 * 60_000L))
                runCoordinator.activeRun.first { it == null }
                if (startedActivityRef?.get() != null || phoneNetworkServer.isRunning.value ||
                    activeHandoff !== handoff) return@launch
            }
            gateway.releaseIdleConnections()
        }
    }

    private var serverDiscovery: Job? = null
    internal fun prepareNetworkApps() {
        serverDiscovery?.cancel()
        serverDiscovery = appLifecycleScope.launch {
            if (phoneNetworkServer.isRunning.value) {
                runCatching { gateway.ensureAllApps() }
            }
        }
    }

    internal fun stopNetworkSession() {
        serverDiscovery?.cancel()
        phoneNetworkServer.stop()
        releaseBackgroundApps()
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                if (idleRelease != null) {
                    idleRelease?.cancel()
                    idleRelease = null
                    if (runCoordinator.activeRun.value == null && !phoneNetworkServer.isRunning.value) {
                        appLifecycleScope.launch {
                            runCatching { gateway.refreshConnectedApp("paos.expense") }
                        }
                    }
                }
                startedActivityRef = WeakReference(activity)
            }
            override fun onActivityResumed(activity: Activity) {
                activeHandoff = null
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
                    releaseBackgroundApps()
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
            runCatching { reconcileAuthorityOnStartup() }.onFailure {
                autonomousGrantLedger.uncertain()
                themeSettingsStore.forceConvergeToStandardOnError("PERMISSION_RECHECK_REQUIRED")
            }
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
            permissionAllowed = { identity, permission ->
                autonomousGrantLedger.allowsLocal(identity, permission, effectiveAuthority() == ExecutionAuthorityLevel.FULL_AUTONOMOUS)
            },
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
            authorityLevelProvider = ::effectiveAuthority, entryGateway = gateway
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
    internal val manualDrafts by lazy {
        com.paos.phoneagent.receipt.ManualDrafts(appLifecycleScope,
            { secureToolExecutor.hasUnresolvedWrite() }, { autonomousGrantLedger.epoch })
    }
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

    private fun effectiveAuthority() = if (autonomousGrantLedger.isReady()) themeSettingsStore.authorityLevel.value
        else ExecutionAuthorityLevel.STANDARD

    internal val permissionCoordinator: PermissionCoordinator by lazy {
        PermissionCoordinator(autonomousGrantLedger, gateway.permissionStore, cloudEgressStore, memoryRepository,
            themeSettingsStore, stopRun = {
                sessionController.stopActiveRun()
            }, memoryManager = memoryLifecycleManager)
    }

    suspend fun reconcileAuthorityOnStartup() = permissionCoordinator.startup()

    private suspend fun discoveredApps() = gateway.ensureAllApps().filter { it.status == AppConnectionStatus.CONNECTED }

    suspend fun changeExecutionAuthorityLevel(targetLevel: ExecutionAuthorityLevel): Result<ExecutionAuthorityLevel> {
        val apps = if (targetLevel == ExecutionAuthorityLevel.FULL_AUTONOMOUS) {
            runCatching { discoveredApps() }.getOrElse { return Result.failure(it) }
        } else emptyList()
        return permissionCoordinator.changeAuthority(targetLevel, apps)
    }

    suspend fun grantAllLocalPermissionsForAutonomousMode() = permissionCoordinator.autoGrant(discoveredApps())

    private fun recordRevocation(identity: TrustedAppIdentity, permission: String) {
        getSharedPreferences("grant_revocations", 0).edit()
            .putLong("${identity.grantScopeKey}/$permission", System.currentTimeMillis()).apply()
        contentResolver.notifyChange(android.net.Uri.parse("content://com.paos.phoneagent.grants"), null)
    }

    suspend fun userSetLocalAppPermission(identity: TrustedAppIdentity, permission: String, granted: Boolean): Result<Unit> {
        if (!granted) recordRevocation(identity, permission)
        return permissionCoordinator.setLocal(identity, permission, granted)
    }

    suspend fun userRevokeAllLocalAppPermissions(identity: TrustedAppIdentity): Result<Unit> {
        recordRevocation(identity, "*")
        return permissionCoordinator.revokeLocalApp(identity)
    }

    suspend fun userSetCloudEgress(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope, granted: Boolean) =
        permissionCoordinator.setCloud(appGrantScopeKey, providerFingerprint, scope, granted)

    suspend fun userRevokeCloudEgressForApp(appGrantScopeKey: String) = permissionCoordinator.revokeCloud(appGrantScopeKey)
    suspend fun userRevokeAllCloudEgress() = permissionCoordinator.revokeCloud()

    suspend fun userSetMemoryCloudAccess(memoryId: String, providerFingerprint: String, granted: Boolean, expectedRevision: Int? = null) =
        permissionCoordinator.setMemory(memoryId, providerFingerprint, granted, expectedRevision)

    suspend fun userRevokeAllMemoryCloudAccess(memoryId: String) = permissionCoordinator.revokeMemory(memoryId)
    suspend fun userDismissLegacyMigrationNotice() = permissionCoordinator.dismissMigrationNotice()
    suspend fun userDismissFullAutonomousReconfirmation() = permissionCoordinator.dismissReconfirmation()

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
            authorityLevelProvider = ::effectiveAuthority,
            autoGrantLocalPermissionsForAutonomous = {
                permissionCoordinator.autoGrant(gateway.apps.value.filter { it.status == AppConnectionStatus.CONNECTED })
            },
            autonomousGrantLedger = autonomousGrantLedger,
            permissionCoordinator = permissionCoordinator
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
            modelRoutingPolicy = modelRoutingPolicy,
            permissionLedger = autonomousGrantLedger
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
