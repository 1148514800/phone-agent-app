package com.paos.phoneagent.ui

import com.paos.locale.paosPage
import com.paos.locale.paosPress
import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import androidx.compose.runtime.key
import com.paos.locale.PaosMotion
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.runtime.snapshotFlow
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.CredentialStoreState
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.gateway.AndroidDeviceIdentityStore
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PhoneGateway
import com.paos.gateway.PhoneNetworkServer
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguageSelectorRadioGroup
import com.paos.memory.MemoryLifecycleManager
import com.paos.model.openai.EndpointUrlNormalizer
import com.paos.model.openai.ModelProviderConfig
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceTrustStore
import com.paos.phoneagent.BuildConfig
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.receipt.ReceiptSource
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import com.paos.phoneagent.R
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelStatusSnapshot
import com.paos.phoneagent.memory.MemorySettingsStore
import com.paos.phoneagent.memory.RoomMemoryRepository
import com.paos.phoneagent.proactive.CoordinatedRunKind
import com.paos.phoneagent.proactive.ProactiveTaskEngine
import com.paos.phoneagent.proactive.TaskAuthorizationConfig
import com.paos.phoneagent.proactive.TaskNotificationManager
import com.paos.phoneagent.security.ModelConfigState
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.security.TransientApiKeyDraftStore
import com.paos.phoneagent.service.PhoneNetworkForegroundService
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.ChatUiMessage
import com.paos.phoneagent.session.pendingHandoff
import com.paos.phoneagent.session.LiveToolStepUi
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import com.paos.transport.https.CompositeDeviceToolExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val approvalPrettyJson = Json { prettyPrint = true }

class MainActivity : AppCompatActivity() {
    private val deepLinkTaskState = mutableStateOf<Pair<String, String?>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        handleNotificationDeepLink(intent)
        val draft = if (savedInstanceState == null) readAssistantDraft() else ""
        val receipt = if (savedInstanceState == null) ReceiptSource.fromLaunch(this) else null
        val app = application as PhoneAgentApplication
        if (app.phoneNetworkServer.isRunning.value) {
            PhoneNetworkForegroundService.refreshNotificationIfRunning(this)
        }
        setContent {
            val themePref by app.themeSettingsStore.preference.collectAsState()
            val simpleMode by app.themeSettingsStore.simpleMode.collectAsState()
            PaosTheme(preference = themePref, simpleMode = simpleMode) {
                PermissionHost(app) {
                    PhoneAgentAppRoot(
                        initialDraft = draft,
                        initialReceipt = receipt,
                        gateway = app.gateway,
                        modelConfigStore = app.modelConfigStore,
                        transientApiKeyDraftStore = app.transientApiKeyDraftStore,
                        cloudEgressStore = app.cloudEgressStore,
                        sessionController = app.sessionController,
                        proactiveTaskEngine = app.proactiveTaskEngine,
                        identityStore = app.deviceIdentityStore,
                        trustStore = app.deviceTrustStore,
                        devicePermissionStore = app.devicePermissionStore,
                        networkServer = app.phoneNetworkServer,
                        compositeToolExecutor = app.compositeToolExecutor,
                        memoryRepository = app.memoryRepository,
                        memoryManager = app.memoryLifecycleManager,
                        memorySettingsStore = app.memorySettingsStore,
                        localModelManager = app.localModelManager,
                        modelRoutingPolicy = app.modelRoutingPolicy,
                        themeSettingsStore = app.themeSettingsStore,
                        onboardingStore = app.onboardingStore,
                        deepLinkTarget = deepLinkTaskState.value,
                        onDeepLinkConsumed = { deepLinkTaskState.value = null }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNotificationDeepLink(intent)
    }

    private fun handleNotificationDeepLink(intent: Intent?) {
        if (intent?.action == TaskNotificationManager.ACTION_OPEN_PROACTIVE_RUN) {
            val taskId = intent.getStringExtra(TaskNotificationManager.EXTRA_TASK_ID)
            val occId = intent.getStringExtra(TaskNotificationManager.EXTRA_OCCURRENCE_ID)
            if (!taskId.isNullOrBlank()) {
                deepLinkTaskState.value = taskId to occId
            }
        } else if (intent?.action == ACTION_OPEN_MEMORY_SCREEN) {
            deepLinkTaskState.value = MEMORY_DEEP_LINK_SENTINEL to null
        } else if (intent?.action == ACTION_OPEN_SETTINGS_SCREEN) {
            deepLinkTaskState.value = SETTINGS_DEEP_LINK_SENTINEL to null
        }
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            (application as? PhoneAgentApplication)?.transientApiKeyDraftStore?.clear()
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_OPEN_MEMORY_SCREEN = "com.paos.phoneagent.action.OPEN_MEMORY_SCREEN"
        const val MEMORY_DEEP_LINK_SENTINEL = "__open_memory_screen__"
        const val ACTION_OPEN_SETTINGS_SCREEN = "com.paos.phoneagent.action.OPEN_SETTINGS_SCREEN"
        const val SETTINGS_DEEP_LINK_SENTINEL = "__open_settings_screen__"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhoneAgentAppRoot(
    initialReceipt: ReceiptSource?,
    initialDraft: String,
    gateway: PhoneGateway,
    modelConfigStore: ModelConfigStore,
    transientApiKeyDraftStore: TransientApiKeyDraftStore,
    cloudEgressStore: CloudEgressStore,
    sessionController: AgentSessionController,
    proactiveTaskEngine: ProactiveTaskEngine,
    identityStore: AndroidDeviceIdentityStore,
    trustStore: DeviceTrustStore,
    devicePermissionStore: DevicePermissionStore,
    networkServer: PhoneNetworkServer,
    compositeToolExecutor: CompositeDeviceToolExecutor,
    memoryRepository: RoomMemoryRepository,
    memoryManager: MemoryLifecycleManager,
    memorySettingsStore: MemorySettingsStore,
    localModelManager: LocalModelManager,
    modelRoutingPolicy: DefaultModelRoutingPolicy,
    themeSettingsStore: ThemeSettingsStore,
    onboardingStore: OnboardingStore,
    deepLinkTarget: Pair<String, String?>?,
    onDeepLinkConsumed: () -> Unit
) {
    var selectedReceipt by remember { mutableStateOf(initialReceipt) }
    val caller = LocalContext.current as? MainActivity
    var returnToPhoto by rememberSaveable { mutableStateOf(false) }
    val manualExpense = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        // A separate Camera/Gallery launch returns to the original image. Never infer a save from a result.
        if (returnToPhoto) caller?.finish()
        returnToPhoto = false
    }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null && selectedReceipt == null) selectedReceipt = ReceiptSource.fromPicker(uri)
    }
    val apps by gateway.apps.collectAsState()
    val rejected by gateway.rejectedEndpoints.collectAsState()
    val storedGrants by gateway.permissionStore.grants.collectAsState()
    val grants = LocalPermissions.current.effectiveLocalGrants(apps, storedGrants)
    val callHistory by gateway.historyStore.history.collectAsState()
    val egressGrants by cloudEgressStore.grants.collectAsState()
    val modelState by modelConfigStore.state.collectAsState()
    val localModelStatus by localModelManager.status.collectAsState()
    val peers by trustStore.peers.collectAsState()
    val serverRunning by networkServer.isRunning.collectAsState()
    val pendingApproval by sessionController.pendingApproval.collectAsState()
    val pendingCrossDeviceEgress by sessionController.pendingCrossDeviceEgress.collectAsState()
    val pendingMemoryCandidate by sessionController.pendingMemoryCandidate.collectAsState()
    val pendingMemoryEgress by sessionController.pendingMemoryEgress.collectAsState()
    val conversations by sessionController.conversations.collectAsState()
    val activeConversationId by sessionController.activeConversationId.collectAsState()
    val activeConversationTitle by sessionController.activeConversationTitle.collectAsState()
    val proactiveTasks by proactiveTaskEngine.tasks.collectAsState(initial = emptyList())
    val proactiveGlobalPaused by proactiveTaskEngine.globalPaused.collectAsState()
    val onboardingCompleted by onboardingStore.completed.collectAsState()
    val scope = rememberCoroutineScope()

    // 5 Official 1st-Level Tabs (Phase 3.8 Section 4): 0=Chat, 1=Apps, 2=Tasks, 3=Memory, 4=Settings
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    // Keep edits when visiting permissions or settings. Only the normal Send button submits.
    val composer = rememberSaveable { mutableStateOf(initialDraft) }
    var isScanning by remember { mutableStateOf(false) }
    val connecting by gateway.connectingAppIds.collectAsState()
    var scanFailed by remember { mutableStateOf(false) }
    var forceShowOnboarding by rememberSaveable { mutableStateOf(false) }
    var showDebugConsole by rememberSaveable { mutableStateOf(false) }
    var showPermissionCenter by rememberSaveable { mutableStateOf(false) }
    var showDevicesScreen by rememberSaveable { mutableStateOf(false) }
    var detailAppScope by rememberSaveable { mutableStateOf<String?>(null) }
    var showHistoryDialog by rememberSaveable { mutableStateOf(false) }
    var openTaskEditorTrigger by remember { mutableIntStateOf(0) }
    var openMemoryCreateTrigger by remember { mutableIntStateOf(0) }

    // Upgrade detection (Phase 3.8 Section 10): never force upgraded users through onboarding
    val hasOtherUserState = modelState.config != null ||
        localModelStatus.isInstalled ||
        storedGrants.values.any { it.isNotEmpty() } ||
        callHistory.isNotEmpty() ||
        peers.isNotEmpty() ||
        egressGrants.isNotEmpty() ||
        proactiveTasks.isNotEmpty() ||
        conversations.isNotEmpty()
    // The chat and apps tabs only need memories to detect an existing user during onboarding.
    val needsMemories = selectedTab in 2..4 || showPermissionCenter || (!onboardingCompleted && !hasOtherUserState)
    val memoryEntries = if (needsMemories) {
        remember(memoryRepository) { memoryRepository.observeAllEntries() }
            .collectAsState(initial = emptyList()).value
    } else {
        emptyList()
    }
    val hasExistingUserState = hasOtherUserState || memoryEntries.isNotEmpty()
    LaunchedEffect(onboardingStore, onboardingCompleted, hasExistingUserState) {
        if (!onboardingCompleted && hasExistingUserState) {
            withContext(Dispatchers.IO) { onboardingStore.autoCompleteIfUpgradedUser(true) }
        }
    }

    LaunchedEffect(deepLinkTarget) {
        if (deepLinkTarget != null) {
            showDebugConsole = false
            showPermissionCenter = false
            showDevicesScreen = false
            detailAppScope = null
            if (deepLinkTarget.first == MainActivity.MEMORY_DEEP_LINK_SENTINEL) {
                selectedTab = 3
                onDeepLinkConsumed()
            } else if (deepLinkTarget.first == MainActivity.SETTINGS_DEEP_LINK_SENTINEL) {
                selectedTab = 4
                onDeepLinkConsumed()
            } else {
                selectedTab = 2
            }
        }
    }

    // Startup and return from another app only reconcile package identities. No service binds.
    fun triggerRescan(all: Boolean = true) {
        if (isScanning) return
        isScanning = true
        scope.launch {
            try {
                scanFailed = false
                withContext(Dispatchers.IO) {
                    if (all) gateway.rescanApps() else gateway.discoverApps()
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                scanFailed = true
            } finally {
                isScanning = false
            }
        }
    }

    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle, gateway) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) triggerRescan(all = false)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(showDebugConsole, forceShowOnboarding, showDevicesScreen) {
        if (showDebugConsole || forceShowOnboarding || showDevicesScreen) {
            withContext(Dispatchers.IO) { if (runCatching { gateway.ensureAllApps() }.isFailure) scanFailed = true }
        }
    }

    val selectedDetailApp = detailAppScope?.let { scopeKey ->
        apps.singleOrNull { it.status == AppConnectionStatus.CONNECTED && it.identity.grantScopeKey == scopeKey }
    }

    BackHandler(
        enabled = forceShowOnboarding || showDebugConsole || showPermissionCenter ||
            showDevicesScreen || selectedDetailApp != null || selectedTab != 0
    ) {
        when {
            forceShowOnboarding -> forceShowOnboarding = false
            showDebugConsole -> showDebugConsole = false
            showPermissionCenter -> showPermissionCenter = false
            showDevicesScreen -> showDevicesScreen = false
            selectedDetailApp != null -> detailAppScope = null
            else -> selectedTab = 0
        }
    }

    val detailVisible = forceShowOnboarding || showDebugConsole || showPermissionCenter ||
        showDevicesScreen || selectedDetailApp != null
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .clipToBounds().paosPage(if (detailVisible) 1 else 0)
    ) {
        if (forceShowOnboarding) {
            OnboardingScreen(
                apps = apps,
                isScanning = isScanning,
                modelState = modelState,
                localModelManager = localModelManager,
                localModelStatus = localModelStatus,
                onRescanApps = { triggerRescan() },
                onFinishToChat = {
                    forceShowOnboarding = false
                    onboardingStore.markCompleted()
                    selectedTab = 0
                },
                onFinishToModelSettings = {
                    forceShowOnboarding = false
                    onboardingStore.markCompleted()
                    selectedTab = 4
                }
            )
        } else if (showDebugConsole) {
            val unresolvedSummary by sessionController.restoredPendingWrite.collectAsState()
            AdvancedDebugConsoleScreen(
                gateway = gateway,
                sessionController = sessionController,
                unresolvedWriteSummary = unresolvedSummary,
                onRescan = { triggerRescan() },
                onBack = { showDebugConsole = false }
            )
        } else if (showPermissionCenter) {
            UnifiedPermissionCenterScreen(
                memoryEntries = memoryEntries,
                gateway = gateway,
                apps = apps,
                cloudEgressStore = cloudEgressStore,
                memoryRepository = memoryRepository,
                proactiveTaskEngine = proactiveTaskEngine,
                trustStore = trustStore,
                devicePermissionStore = devicePermissionStore,
                localModelManager = localModelManager,
                localModelStatus = localModelStatus,
                modelRoutingPolicy = modelRoutingPolicy,
                onBack = { showPermissionCenter = false }
            )
        } else if (showDevicesScreen) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        navigationIcon = {
                            IconButton(
                                onClick = { showDevicesScreen = false },
                                modifier = Modifier.testTag("btn_devices_back")
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(R.string.action_close)
                                )
                            }
                        },
                        title = {
                            Column {
                                Text(
                                    text = stringResource(R.string.topbar_title_devices),
                                    fontWeight = FontWeight.SemiBold
                                )
                                val pairedText = pluralStringResource(
                                    R.plurals.topbar_subtitle_paired_devices,
                                    peers.size,
                                    peers.size
                                )
                                val srvState = stringResource(if (serverRunning) R.string.state_on else R.string.state_off)
                                Text(
                                    text = stringResource(R.string.topbar_subtitle_devices_format, pairedText, srvState),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    )
                }
            ) { innerPad ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPad)
                        .consumeWindowInsets(innerPad)
                        .imePadding()
                ) {
                    DevicesTabScreen(
                        identityStore = identityStore,
                        trustStore = trustStore,
                        permissionStore = devicePermissionStore,
                        networkServer = networkServer,
                        compositeToolExecutor = compositeToolExecutor,
                        localApps = apps,
                        cloudEgressStore = cloudEgressStore,
                        modelState = modelState
                    )
                }
            }
        } else if (selectedDetailApp != null) {
            AppDetailScreen(
                app = selectedDetailApp,
                appGrants = grants[selectedDetailApp.identity.grantScopeKey].orEmpty(),
                egressGrants = egressGrants,
                recentCalls = remember(callHistory, selectedDetailApp.appId) {
                    callHistory.filter { it.appId == selectedDetailApp.appId }
                },
                modelState = modelState,
                onRescan = { triggerRescan() },
                onBack = { detailAppScope = null }
            )
        } else {
            Scaffold(
                topBar = {
                    TopAppBar(
                        navigationIcon = {
                            if (selectedTab == 0) {
                                IconButton(
                                    onClick = { showHistoryDialog = true },
                                    modifier = Modifier.paosPress().testTag("btn_chat_history")
                                ) {
                                    Icon(
                                        Icons.Default.History,
                                        contentDescription = stringResource(R.string.cd_chat_history)
                                    )
                                }
                            }
                        },
                        title = {
                            Column {
                                Text(
                                    text = when (selectedTab) {
                                        0 -> activeConversationTitle?.takeIf { it.isNotBlank() }
                                            ?: stringResource(R.string.topbar_title_chat)
                                        1 -> stringResource(R.string.topbar_title_apps)
                                        2 -> stringResource(R.string.topbar_title_tasks)
                                        3 -> stringResource(R.string.memory_screen_title)
                                        else -> stringResource(R.string.topbar_title_settings)
                                    },
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.paosChange(if (selectedTab == 0) activeConversationId else selectedTab).testTag("txt_topbar_title")
                                )
                                val subtitle = when (selectedTab) {
                                    0 -> modelState.config?.let {
                                        stringResource(R.string.topbar_subtitle_model_active, it.providerName, it.modelId)
                                    } ?: stringResource(R.string.topbar_subtitle_model_unconfigured)
                                    1 -> {
                                        val count = apps.count { it.status == AppConnectionStatus.CONNECTED }
                                        pluralStringResource(R.plurals.topbar_subtitle_connected_apps, count, count)
                                    }
                                    2 -> if (proactiveGlobalPaused) {
                                        stringResource(R.string.topbar_subtitle_tasks_paused)
                                    } else {
                                        val enabledCount = proactiveTasks.count { it.enabled }
                                        stringResource(
                                            R.string.topbar_subtitle_tasks_count,
                                            enabledCount,
                                            TaskAuthorizationConfig.MAX_ENABLED_TASKS
                                        )
                                    }
                                    3 -> {
                                        val activeMem = memoryEntries.count { it.isActiveAt(System.currentTimeMillis()) }
                                        stringResource(R.string.memory_stats_active, activeMem, memoryEntries.size)
                                    }
                                    else -> stringResource(R.string.topbar_subtitle_settings)
                                }
                                val hideChatSubtitle = LocalSimpleMode.current && selectedTab == 0 &&
                                    (modelState.isReady || (localModelStatus.config.routingMode == ModelRoutingMode.LOCAL && localModelStatus.isInstalled))
                                if (!hideChatSubtitle) {
                                    Text(
                                        text = subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.paosChange(subtitle).testTag("txt_topbar_subtitle")
                                    )
                                }
                            }
                        },
                        actions = {
                            when (selectedTab) {
                                0 -> {
                                    IconButton(
                                        onClick = { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) },
                                        modifier = Modifier.paosPress().testTag("pick_receipt")
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.ReceiptLong, if (LocalConfiguration.current.locales[0].language == "zh")
                                            "选择一张票据" else "Choose a receipt")
                                    }
                                    IconButton(
                                        onClick = { sessionController.startNewChat() },
                                        modifier = Modifier.paosPress().testTag("btn_new_chat")
                                    ) {
                                        Icon(
                                            Icons.Default.AddComment,
                                            contentDescription = stringResource(R.string.cd_new_chat)
                                        )
                                    }
                                }
                                1 -> {
                                    if (isScanning) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.padding(end = 14.dp).size(20.dp),
                                            strokeWidth = 2.dp
                                        )
                                    } else {
                                        IconButton(
                                            onClick = { triggerRescan() },
                                            modifier = Modifier.paosPress().testTag("btn_rescan")
                                        ) {
                                            Icon(
                                                Icons.Default.Refresh,
                                                contentDescription = stringResource(R.string.cd_rescan_apps)
                                            )
                                        }
                                    }
                                }
                                2 -> {
                                    IconButton(
                                        onClick = { openTaskEditorTrigger += 1 },
                                        modifier = Modifier.paosPress().testTag("btn_new_task")
                                    ) {
                                        Icon(
                                            Icons.Default.Add,
                                            contentDescription = stringResource(R.string.cd_new_task)
                                        )
                                    }
                                }
                                3 -> {
                                    IconButton(
                                        onClick = { openMemoryCreateTrigger += 1 },
                                        modifier = Modifier.paosPress().testTag("btn_new_memory")
                                    ) {
                                        Icon(
                                            Icons.Default.Add,
                                            contentDescription = stringResource(R.string.memory_btn_new)
                                        )
                                    }
                                }
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
                    )
                },
                bottomBar = {
                    NavigationBar(containerColor = paosCardContainerColor(), tonalElevation = 0.dp) {
                        NavigationBarItem(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            modifier = Modifier.testTag("tab_chat"),
                            icon = { Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_chat)) }
                        )
                        NavigationBarItem(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            modifier = Modifier.testTag("tab_apps"),
                            icon = { Icon(Icons.Default.Apps, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_apps)) }
                        )
                        NavigationBarItem(
                            selected = selectedTab == 2,
                            onClick = { selectedTab = 2 },
                            modifier = Modifier.testTag("tab_tasks"),
                            icon = { Icon(Icons.Default.Schedule, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_tasks)) }
                        )
                        NavigationBarItem(
                            selected = selectedTab == 3,
                            onClick = { selectedTab = 3 },
                            modifier = Modifier.testTag("tab_memory"),
                            icon = { Icon(Icons.Default.Bookmark, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_memory)) }
                        )
                        NavigationBarItem(
                            selected = selectedTab == 4,
                            onClick = { selectedTab = 4 },
                            modifier = Modifier.testTag("tab_settings"),
                            icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_settings)) }
                        )
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                        .imePadding()
                        .clipToBounds()
                        .paosPage(selectedTab)
                ) {
                    when (selectedTab) {
                        0 -> ChatHomeTab(
                            composer = composer,
                            conversationId = activeConversationId,
                            gateway = gateway,
                            apps = apps,
                            grants = grants,
                            sessionController = sessionController,
                            modelState = modelState,
                            localModelStatus = localModelStatus,
                            showFirstLaunchOnboardingCard = !onboardingCompleted && !hasExistingUserState,
                            onStartOnboarding = { forceShowOnboarding = true },
                            onSkipOnboarding = { onboardingStore.markCompleted() },
                            onOpenApps = { selectedTab = 1 },
                            onOpenSettings = { selectedTab = 4 },
                            onOpenPermissions = { showPermissionCenter = true }
                        )
                        1 -> {
                            AppsCenterTab(
                                apps = apps,
                                rejected = rejected,
                                grants = grants,
                                egressGrants = egressGrants,
                                callHistory = callHistory,
                                modelState = modelState,
                                onRescan = { triggerRescan() },
                                connecting = connecting,
                                scanFailed = scanFailed,
                                onConnect = { id ->
                                    scope.launch {
                                        val loaded = runCatching { withContext(Dispatchers.IO) { gateway.ensureApps(setOf(id)) } }
                                        if (loaded.isFailure) scanFailed = true
                                    }
                                },
                                onOpenAppDetail = { id ->
                                    detailAppScope = apps.singleOrNull {
                                        it.appId == id && it.status == AppConnectionStatus.CONNECTED
                                    }?.identity?.grantScopeKey
                                }
                            )
                        }
                        2 -> TasksTabScreen(
                            engine = proactiveTaskEngine,
                            modelState = modelState,
                            sessionController = sessionController,
                            activeMemories = memoryEntries.filter { it.isActiveAt(System.currentTimeMillis()) },
                            openEditorTrigger = openTaskEditorTrigger,
                            deepLinkTaskId = deepLinkTarget?.first,
                            deepLinkOccurrenceId = deepLinkTarget?.second,
                            onDeepLinkConsumed = onDeepLinkConsumed
                        )
                        3 -> MemoryManagementScreen(
                            entries = memoryEntries,
                            memoryRepository = memoryRepository,
                            memoryManager = memoryManager,
                            memorySettingsStore = memorySettingsStore,
                            modelState = modelState,
                            onBack = { selectedTab = 0 },
                            embeddedInTab = true,
                            openCreateTrigger = openMemoryCreateTrigger
                        )
                        4 -> SettingsTab(
                            modelConfigStore = modelConfigStore,
                            transientApiKeyDraftStore = transientApiKeyDraftStore,
                            modelState = modelState,
                            localModelManager = localModelManager,
                            localModelStatus = localModelStatus,
                            themeSettingsStore = themeSettingsStore,
                            pairedDeviceCount = peers.size,
                            serverRunning = serverRunning,
                            activeMemoryCount = memoryEntries.count { it.isActiveAt(System.currentTimeMillis()) },
                            onOpenPermissionCenter = { showPermissionCenter = true },
                            onOpenDevices = { showDevicesScreen = true },
                            onOpenMemoryManager = { selectedTab = 3 },
                            onOpenOnboardingGuide = { forceShowOnboarding = true },
                            onOpenDebugConsole = { showDebugConsole = true }
                        )
                    }
                }
            }
        }

    }

    if (showHistoryDialog) {
        ChatHistoryDialog(
            conversations = conversations,
            activeConversationId = activeConversationId,
            onSelectConversation = { id -> sessionController.openConversation(id) },
            onNewChat = { sessionController.startNewChat() },
            onRenameConversation = { id, newTitle -> sessionController.renameConversation(id, newTitle) },
            onDeleteConversation = { id -> sessionController.deleteConversation(id) },
            onClearAll = { sessionController.clearAllConversations() },
            onDismiss = { showHistoryDialog = false }
        )
    }

    val memCandidate = pendingMemoryCandidate
    if (memCandidate != null) {
        MemoryCandidateConfirmDialog(
            pending = memCandidate,
            onConfirm = { cat, subj, content, tags, res, conflictTarget ->
                sessionController.confirmPendingMemoryCandidate(
                    editedCategory = cat,
                    editedSubject = subj,
                    editedContent = content,
                    editedTags = tags,
                    resolution = res,
                    conflictingMemory = conflictTarget
                )
            },
            onDismiss = { sessionController.dismissPendingMemoryCandidate() }
        )
    }

    val memEgress = pendingMemoryEgress
    if (memEgress != null) {
        MemoryCloudEgressDialog(
            pending = memEgress,
            onResolve = { decision -> sessionController.resolveMemoryEgress(decision, memEgress) }
        )
    }

    // Shared Write Approval Modal (survives Activity recreation via Application-scoped SharedUiInteractionCoordinator!)
    selectedReceipt?.let { source ->
        val host = LocalContext.current as? MainActivity
        key(source.ref) {
            ReceiptFlow(source, handOff = { intent ->
                returnToPhoto = source.packageName != null
                try {
                    manualExpense.launch(intent)
                } catch (error: Exception) {
                    returnToPhoto = false
                    throw error
                }
                selectedReceipt = null
            }) {
                if (selectedReceipt === source) {
                    selectedReceipt = null
                    if (source.packageName != null) host?.finish()
                }
            }
        }
    }
    EntryEditorDialog(sessionController.entryEditor)
    val approval = pendingApproval
    if (approval != null) {
        val req = approval.request
        val argsPretty = remember(req.approvalId) {
            approvalPrettyJson.encodeToString(JsonObject.serializer(), req.arguments)
        }
        val isRemote = req.callerNamespace.startsWith("remote:")
        val isDestructive = req.sideEffect == SideEffect.DESTRUCTIVE
        val callerDisplay = when {
            isRemote -> stringResource(
                R.string.approval_caller_remote,
                req.callerSummary.removePrefix("Remote Device: ").ifBlank { req.callerSummary }
            )
            req.callerNamespace.startsWith("local:debug:") -> stringResource(R.string.approval_caller_manual_debug)
            else -> stringResource(R.string.approval_caller_local_agent)
        }
        val titleText = when {
            isRemote && isDestructive -> stringResource(R.string.approval_title_remote_destructive)
            isRemote -> stringResource(R.string.approval_title_remote_write)
            isDestructive -> stringResource(R.string.approval_title_destructive)
            else -> stringResource(R.string.approval_title_write)
        }
        AlertDialog(
            onDismissRequest = { sessionController.resolveApproval(false,req.approvalId) },
            modifier = Modifier.testTag("dialog_approval"),
            properties = androidx.compose.ui.window.DialogProperties(
                securePolicy = if (req.aapToolName == "expense.create") androidx.compose.ui.window.SecureFlagPolicy.SecureOn
                    else androidx.compose.ui.window.SecureFlagPolicy.Inherit),
            title = {
                Text(
                    titleText,
                    fontWeight = FontWeight.Bold,
                    color = if (isDestructive) paosDangerContentColor() else MaterialTheme.colorScheme.onSurface
                )
            },
            text = {
                val simpleMode = LocalSimpleMode.current
                var showRawParams by remember(req.approvalId) { mutableStateOf(!simpleMode) }
                val friendlyTool = FriendlyLabels.toolLabel(req.aapToolName, true)
                Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (req.aapToolName == "expense.create") {
                        val zh = LocalConfiguration.current.locales[0].language == "zh"
                        fun arg(key: String) = (req.arguments[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.ifBlank { "—" } ?: "—"
                        val origin = if (arg("timeSource") == "default") (if (zh) "默认时间" else "default time") else ""
                        Text(if (zh) "新增一笔支出 · 本机 PAOS 记账" else "Record one expense · local PAOS Expense",fontWeight = FontWeight.Bold)
                        val photo = arg("originalRequest").startsWith("photo1|")
                        if (photo) Text(if (zh) "来自已核对的票据" else "From a reviewed receipt")
                        val dayOrigin = if (photo || arg("originalRequest").startsWith("ui1|") ||
                            !com.paos.expense.EntryIntent.defaultDate(arg("originalRequest"))) ""
                            else if (zh) "默认今天 " else "default today "
                        Text(arg("currency")+" "+arg("amount")+" · "+com.paos.expense.EntryIntent.label(arg("category"),zh))
                        Text(dayOrigin+arg("date")+" "+arg("time")+" "+arg("timeZone")+" "+origin)
                        Text((if (zh) "标题 · " else "Title · ")+arg("title"))
                        Text((if (zh) "备注 · " else "Note · ")+arg("note"))
                        Text((if (zh) "账本版本 " else "Ledger version ")+arg("ledgerVersion"))
                        if (arg("originalRequest").startsWith("ui1|")) {
                            val changes = arg("originalRequest").split('|')[2]
                            if (changes.isNotEmpty()) Text((if (zh) "已修改 · " else "Edited · ") +
                                changes.split(',').joinToString { entryLabel(it,zh) })
                        }
                        if (com.paos.expense.EntryIntent.separate(arg("originalRequest")))
                            Text(if (zh) "本次将另记一笔消费" else "A separate purchase")
                        Text(if (zh) "确认后将写入本机账本。" else "Approval saves to this device.")
                    }
                    if (simpleMode) {
                        Text(
                            text = stringResource(R.string.approval_simple_action_desc, req.trustRef.appName, friendlyTool),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    } else {
                        Text(
                            stringResource(R.string.approval_caller_label, callerDisplay),
                            fontWeight = FontWeight.SemiBold,
                            color = paosInfoContentColor()
                        )
                        Text(
                            stringResource(R.string.approval_target_label, req.trustRef.displayOrigin(req.aapToolName)),
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            stringResource(R.string.approval_operation_label, req.aapToolName, req.trustRef.appId),
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Text(
                        text = if (isDestructive) {
                            stringResource(R.string.approval_risk_destructive, req.trustRef.appName)
                        } else {
                            stringResource(R.string.approval_risk_write, req.trustRef.appName)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isDestructive) paosDangerContentColor() else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isRemote) {
                        Text(
                            text = stringResource(R.string.approval_remote_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = paosWarningContentColor()
                        )
                    }
                    if (req.aapToolName != "expense.create" && simpleMode) {
                        TextButton(onClick = { showRawParams = !showRawParams }) {
                            Text(stringResource(R.string.approval_toggle_raw_params))
                        }
                    } else if (req.aapToolName != "expense.create") {
                        Text(
                            stringResource(R.string.approval_parameters_label),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (showRawParams && req.aapToolName != "expense.create") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(paosSubtleContainerColor(), RoundedCornerShape(6.dp))
                                .padding(8.dp)
                        ) {
                            Text(argsPretty, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { sessionController.resolveApproval(true,req.approvalId) },
                    modifier = Modifier.testTag("btn_approve_action")
                ) {
                    Text(stringResource(R.string.action_approve))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { sessionController.resolveApproval(false,req.approvalId) },
                    modifier = Modifier.testTag("btn_deny_action")
                ) {
                    Text(stringResource(R.string.action_deny))
                }
            }
        )
    }

    // Shared One-Time Cross-Device Data Egress Modal
    val crossEgress = pendingCrossDeviceEgress
    if (crossEgress != null) {
        val req = crossEgress.request
        AlertDialog(
            onDismissRequest = { sessionController.resolveCrossDeviceEgress(false) },
            modifier = Modifier.testTag("dialog_cross_device_egress"),
            title = {
                Text(
                    stringResource(R.string.cross_egress_title, req.peer.deviceName),
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.cross_egress_dest_label, req.peer.deviceName, req.peer.deviceId),
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        stringResource(R.string.cross_egress_source_label, req.appName, req.toolName),
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        stringResource(
                            R.string.cross_egress_class_label,
                            LocalizedStatusFormatter.dataClassificationLabel(req.classification)
                        ),
                        fontWeight = FontWeight.SemiBold,
                        color = if (req.classification == DataClassification.SENSITIVE) paosDangerContentColor() else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        stringResource(R.string.cross_egress_fields_label, req.outputFieldKeys.joinToString()),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (req.classification == DataClassification.SENSITIVE) {
                        Text(
                            stringResource(R.string.cross_egress_sensitive_warning),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = paosDangerContentColor()
                        )
                    }
                    Text(
                        stringResource(R.string.cross_egress_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { sessionController.resolveCrossDeviceEgress(true) },
                    modifier = Modifier.testTag("btn_cross_egress_allow")
                ) {
                    Text(stringResource(R.string.action_allow_once))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { sessionController.resolveCrossDeviceEgress(false) },
                    modifier = Modifier.testTag("btn_cross_egress_deny")
                ) {
                    Text(stringResource(R.string.action_deny))
                }
            }
        )
    }
}

private data class ChatTail(
    val count: Int,
    val viewportHeight: Int,
    val textLength: Int?,
    val toolCount: Int,
    val completedSteps: Int?
)

@Composable
private fun ChatHomeTab(
    composer: MutableState<String>,
    conversationId: String?,
    gateway: PhoneGateway,
    apps: List<DiscoveredApp>,
    grants: Map<String, Set<String>>,
    sessionController: AgentSessionController,
    modelState: ModelConfigState,
    localModelStatus: LocalModelStatusSnapshot,
    showFirstLaunchOnboardingCard: Boolean,
    onStartOnboarding: () -> Unit,
    onSkipOnboarding: () -> Unit,
    onOpenApps: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPermissions: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext as PhoneAgentApplication
    val configuration = LocalConfiguration.current
    val activeLocaleTag = remember(configuration) {
        val loc = configuration.locales[0]
        if (loc?.language == "zh") "zh-CN" else "en-US"
    }

    val messages by sessionController.messages.collectAsState()
    val runStatus by sessionController.runStatus.collectAsState()
    val liveToolSteps by sessionController.liveToolSteps.collectAsState()
    val activePlanUi by sessionController.activePlanUi.collectAsState()
    val recoverableCheckpoint by sessionController.recoverableCheckpoint.collectAsState()
    val viewingReadOnlyHistory by sessionController.viewingReadOnlyHistory.collectAsState()
    val pendingEgress by sessionController.pendingEgress.collectAsState()
    val pendingWriteRetry by sessionController.pendingWriteRetry.collectAsState()
    val restoredPendingWrite by sessionController.restoredPendingWrite.collectAsState()
    val lastError by sessionController.lastError.collectAsState()
    val lastErrorNotice by sessionController.lastErrorNotice.collectAsState()
    val activeCoordinatedRun by sessionController.activeCoordinatedRun.collectAsState()
    val authorityLevel by app.themeSettingsStore.authorityLevel.collectAsState()
    val needsFullReconfirm by app.themeSettingsStore.needsFullAutonomousReconfirmation.collectAsState()
    val permissions = LocalPermissions.current
    val ledgerState = permissions.state
    val pendingAutoMigrationNotice by app.localModelSettingsStore.pendingAutoModeMigrationNotice.collectAsState()

    var inputText by composer
    val listState = rememberLazyListState()

    // Read the tail only after layout. Expanding a tool card is not a new message.
    // Ignore intermediate drag/fling positions, including keyboard and accessibility scrolls.
    var autoScrollEnabled by remember(conversationId) { mutableStateOf(true) }
    LaunchedEffect(listState, conversationId, messages.isEmpty()) {
        autoScrollEnabled = true
        if (messages.isEmpty()) return@LaunchedEffect
        var previous: ChatTail? = null
        snapshotFlow {
            if (listState.isScrollInProgress) null else listState.layoutInfo
        }.collect { layout ->
            if (layout == null) {
                autoScrollEnabled = false
                return@collect
            }
            val tail = ChatTail(
                layout.totalItemsCount, layout.viewportSize.height, messages.lastOrNull()?.text?.length,
                liveToolSteps.size, activePlanUi?.completedCount
            )
            if (!listState.canScrollForward) autoScrollEnabled = true
            else if (autoScrollEnabled && tail != previous && tail.count > 0 && !listState.isScrollInProgress) {
                listState.requestScrollToItem(tail.count - 1)
            }
            previous = tail
        }
    }

    val waitingForApp = activeCoordinatedRun?.kind == CoordinatedRunKind.MANUAL_CHAT &&
        gateway.connectingAppIds.collectAsState().value.isNotEmpty()
    val isRunning = waitingForApp || runStatus.state == RunState.THINKING ||
        runStatus.state == RunState.WAITING_APPROVAL ||
        runStatus.state == RunState.EXECUTING_TOOL

    Column(modifier = Modifier.fillMaxSize().testTag("screen_chat")) {
        val simpleMode = LocalSimpleMode.current
        val activeMode = localModelStatus.config.routingMode
        when {
            activeMode == ModelRoutingMode.LOCAL -> {
                if (localModelStatus.isInstalled) {
                    if (!simpleMode) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(paosSuccessContainerColor())
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                                .testTag("banner_chat_local_mode")
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.chat_banner_local_ready,
                                    localModelStatus.metadata?.displayName ?: "Local"
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = paosSuccessContentColor()
                            )
                        }
                    }
                } else {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                        colors = CardDefaults.cardColors(containerColor = paosWarningContainerColor())
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.chat_banner_local_missing),
                                style = MaterialTheme.typography.bodySmall,
                                color = paosWarningContentColor(),
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onOpenSettings, modifier = Modifier.testTag("btn_chat_go_settings")) {
                                Text(stringResource(R.string.nav_settings))
                            }
                        }
                    }
                }
            }
            !modelState.isReady && !simpleMode && messages.isEmpty() && !localModelStatus.isInstalled -> {
                // The home header includes the setup action when no model is available.
            }
            !modelState.isReady -> {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = paosWarningContainerColor())
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.chat_banner_configure_model),
                            style = MaterialTheme.typography.bodySmall,
                            color = paosWarningContentColor(),
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenSettings, modifier = Modifier.testTag("btn_chat_go_settings")) {
                            Text(stringResource(R.string.nav_settings))
                        }
                    }
                }
            }
            else -> {
                if (!simpleMode) {
                    val cfg = modelState.config!!
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(paosInfoContainerColor())
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.chat_banner_cloud_notice, cfg.providerName, cfg.hostLabel()),
                            style = MaterialTheme.typography.labelSmall,
                            color = paosInfoContentColor()
                        )
                    }
                }
            }
        }

        // Phase 3.8.2 Section 6: Simple Mode hides technical details, NEVER safety/authority risk warnings!
        // - FULL_AUTONOMOUS warning ALWAYS shown (even in Simple Mode).
        // - AUTO_APPROVE_WRITES shows a simplified status indicator in Simple Mode and full banner otherwise.
        // - STANDARD needs no extra warning.
        if (authorityLevel != ExecutionAuthorityLevel.STANDARD) {
            val isFull = authorityLevel == ExecutionAuthorityLevel.FULL_AUTONOMOUS
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (isFull) paosWarningContainerColor()
                        else paosInfoContainerColor()
                    )
                    .clickable { onOpenSettings() }
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("banner_chat_authority_mode"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = when {
                        isFull -> stringResource(R.string.chat_banner_authority_full)
                        simpleMode -> stringResource(R.string.chat_banner_authority_auto_writes_simple)
                        else -> stringResource(R.string.chat_banner_authority_auto_writes)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isFull) paosWarningContentColor() else paosInfoContentColor()
                )
            }
        }

        if (needsFullReconfirm) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(paosWarningContainerColor())
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("banner_authority_reconfirm"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.authority_reconfirm_banner),
                    style = MaterialTheme.typography.labelSmall,
                    color = paosWarningContentColor(),
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.testTag("btn_authority_reconfirm_open")
                ) {
                    Text(stringResource(R.string.authority_reconfirm_btn_open))
                }
                TextButton(
                    enabled = permissions.idle,
                    onClick = {
                        permissions.actions.submit(PermissionOperation.DISMISS) { userDismissFullAutonomousReconfirmation() }
                    },
                    modifier = Modifier.testTag("btn_authority_reconfirm_dismiss")
                ) {
                    Text(stringResource(R.string.action_dismiss))
                }
            }
        }

        if (ledgerState.legacyMigrationNoticePending) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(paosWarningContainerColor())
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("banner_legacy_grant_migration"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (ledgerState.explicitOnly) stringResource(R.string.authority_recovery_banner)
                        else stringResource(R.string.authority_legacy_migration_banner, ledgerState.legacyUnverifiedCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = paosWarningContentColor(),
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onOpenPermissions,
                    modifier = Modifier.testTag("btn_legacy_migration_review")
                ) {
                    Text(stringResource(R.string.authority_legacy_migration_btn_review))
                }
                TextButton(
                    enabled = permissions.canGrant,
                    onClick = {
                        permissions.actions.submit(PermissionOperation.DISMISS) { userDismissLegacyMigrationNotice() }
                    },
                    modifier = Modifier.testTag("btn_legacy_migration_dismiss")
                ) {
                    Text(stringResource(R.string.action_dismiss))
                }
            }
        }

        if (pendingAutoMigrationNotice) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(paosInfoContainerColor())
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("banner_model_auto_migration"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.model_auto_migration_banner),
                    style = MaterialTheme.typography.labelSmall,
                    color = paosInfoContentColor(),
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        app.localModelSettingsStore.dismissAutoModeMigrationNotice()
                        app.localModelManager.updateRoutingMode(ModelRoutingMode.CLOUD)
                    },
                    modifier = Modifier.testTag("btn_auto_migration_cloud")
                ) {
                    Text(stringResource(R.string.model_auto_migration_btn_cloud))
                }
                TextButton(
                    onClick = { app.localModelSettingsStore.dismissAutoModeMigrationNotice() },
                    modifier = Modifier.testTag("btn_auto_migration_dismiss")
                ) {
                    Text(stringResource(R.string.action_dismiss))
                }
            }
        }

        val activeBg = activeCoordinatedRun
        if (activeBg != null && activeBg.kind != CoordinatedRunKind.MANUAL_CHAT) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(paosInfoContainerColor())
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("banner_chat_bg_task"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.chat_banner_bg_task_running, activeBg.label),
                    style = MaterialTheme.typography.labelSmall,
                    color = paosInfoContentColor(),
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { sessionController.cancelActiveBackgroundTaskForChat() },
                    modifier = Modifier.testTag("btn_chat_cancel_bg_task")
                ) {
                    Text(stringResource(R.string.chat_btn_cancel_bg_task))
                }
            }
        }

        if (viewingReadOnlyHistory) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(paosSubtleContainerColor())
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("banner_readonly_history"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.history_readonly_banner),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { sessionController.startNewChat() },
                    modifier = Modifier.testTag("btn_readonly_new_chat")
                ) {
                    Text(stringResource(R.string.history_readonly_btn_new))
                }
            }
        }

        val checkpoint = recoverableCheckpoint
        if (checkpoint != null && !isRunning && pendingWriteRetry == null && restoredPendingWrite == null) {
            RecoverableCheckpointCard(
                checkpoint = checkpoint,
                onResume = { sessionController.resumeRecoverableCheckpoint(checkpoint) },
                onDismiss = { sessionController.dismissRecoverableCheckpoint(checkpoint.taskId) },
                onOpenHandoffApp = rememberHandoffLauncher(),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().paosChange(messages.isEmpty())) {
            if (messages.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    ChatHomeDashboard(
                        gateway = gateway,
                        apps = apps,
                        grants = grants,
                        modelState = modelState,
                        localModelStatus = localModelStatus,
                        runState = runStatus.state,
                        showFirstLaunchOnboardingCard = showFirstLaunchOnboardingCard,
                        onStartOnboarding = onStartOnboarding,
                        onSkipOnboarding = onSkipOnboarding,
                        onSelectPrompt = { prompt ->
                            if (!isRunning) {
                                inputText = prompt
                            }
                        },
                        onOpenApps = onOpenApps,
                        onOpenSettings = onOpenSettings,
                        onOpenPermissions = onOpenPermissions
                    )
                    Spacer(Modifier.height(10.dp))
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item(key = "chat_top_spacer") { Spacer(Modifier.height(6.dp)) }

                    items(messages, key = { it.id }) { msg ->
                        ChatBubbleItem(
                            msg = msg,
                            liveToolSteps = if (msg.isStreaming) liveToolSteps else emptyList(),
                            onSaveAsMemory = { content ->
                                sessionController.proposeMemoryFromMessage(
                                    messageText = content,
                                    sourceReference = "msg:${msg.id}"
                                )
                            }
                        )
                    }

                    activePlanUi?.let { planUi ->
                        item(key = "autonomous_plan_${planUi.planId}") {
                            AutonomousPlanCard(
                                planUi = planUi,
                                onStop = { sessionController.stopActiveRun() }
                            )
                        }
                    }

                    item(key = "chat_bottom_spacer") { Spacer(Modifier.height(8.dp)) }
                }
            }
        }

        // Safe same-key write retry & resolution banner when a write has OUTCOME_UNKNOWN
        val retry = pendingWriteRetry
        val restored = restoredPendingWrite
        // For Expense both the live and restored paths only allow checking the original record.
        if (!isRunning && (retry?.aapToolName == "expense.create" || restored?.aapToolName == "expense.create")) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)
                    .testTag(if (retry != null) "card_pending_write" else "card_restored_write"),
                colors = CardDefaults.cardColors(containerColor = paosWarningContainerColor())
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text(stringResource(R.string.expense_pending), color = paosWarningContentColor())
                    TextButton(onClick = { restored?.let(sessionController::checkEntry) },
                        enabled = restored?.aapToolName == "expense.create",
                        modifier = Modifier.testTag(if (retry != null) "btn_dismiss_pending_write" else "btn_dismiss_restored_write")) {
                        Text(stringResource(R.string.expense_check_entry))
                    }
                }
            }
        } else if (retry != null && !isRunning) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("card_pending_write"),
                colors = CardDefaults.cardColors(containerColor = paosWarningContainerColor())
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (LocalSimpleMode.current) stringResource(R.string.pending_simple, retry.trustRef.appName)
                            else stringResource(R.string.chat_pending_write_warning, retry.aapToolName, retry.idempotencyKey),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = paosWarningContentColor()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { sessionController.retryPendingWriteWithSameKey() },
                            modifier = Modifier.testTag("btn_retry_same_key")
                        ) {
                            Text(stringResource(R.string.chat_btn_safe_retry))
                        }
                        OutlinedButton(
                            onClick = {
                                sessionController.dismissPendingWrite()
                            },
                            modifier = Modifier.testTag("btn_dismiss_pending_write")
                        ) {
                            Text(stringResource(R.string.chat_btn_mark_resolved))
                        }
                    }
                }
            }
        } else if (restored != null && !isRunning) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("card_restored_write"),
                colors = CardDefaults.cardColors(containerColor = paosWarningContainerColor())
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (LocalSimpleMode.current) stringResource(R.string.pending_simple,restored.appName)
                        else stringResource(
                            R.string.chat_restored_write_warning,
                            restored.aapToolName,
                            restored.idempotencyKey,
                            restored.appName
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = paosWarningContentColor(),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                                sessionController.dismissPendingWrite()
                            },
                        modifier = Modifier.testTag("btn_dismiss_restored_write")
                    ) {
                        Text(stringResource(R.string.chat_btn_mark_resolved))
                    }
                }
            }
        }

        // Live run state banner
        if (isRunning) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .paosEnter()
                    .background(paosInfoContainerColor())
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .testTag("bar_run_status"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = if (waitingForApp) stringResource(R.string.app_connect_progress) else LocalizedStatusFormatter.runStateLabel(runStatus.state),
                        modifier = Modifier.paosChange(runStatus.state),
                        style = MaterialTheme.typography.bodySmall,
                        color = paosInfoContentColor()
                    )
                }
                TextButton(
                    onClick = { sessionController.stopActiveRun() },
                    modifier = Modifier.testTag("btn_stop_run")
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, tint = paosDangerContentColor())
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.chat_btn_stop_generation), color = paosDangerContentColor())
                }
            }
        } else if (lastErrorNotice != null || lastError != null) {
            val localizedErr = lastErrorNotice?.let {
                LocalizedStatusFormatter.formatSessionNotice(context, it.code, it.detail)
            } ?: lastError!!
            val lastUserMsg = messages.lastOrNull { it.isUser }?.text
            val lastAssistantMsg = messages.lastOrNull { !it.isUser }
            val hadWriteOrUncertain = pendingWriteRetry != null ||
                restoredPendingWrite != null ||
                (lastAssistantMsg?.hasUncertainWrite == true) ||
                (lastAssistantMsg?.toolRecords?.any { it.sideEffect != SideEffect.READ_ONLY } == true)
            ChatFailureRecoveryCard(
                errorText = localizedErr,
                canSafeRetry = !hadWriteOrUncertain && !lastUserMsg.isNullOrBlank(),
                onSafeRetry = {
                    if (!lastUserMsg.isNullOrBlank() && !hadWriteOrUncertain) {
                        sessionController.sendMessage(lastUserMsg)
                    }
                },
                onOpenSettings = onOpenSettings,
                onOpenPermissions = onOpenPermissions
            )
        }

        // Chat composer bar
        Surface(tonalElevation = 2.dp, color = paosCardContainerColor()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = {
                        Text(
                            if (recoverableCheckpoint?.pendingClarification != null && !viewingReadOnlyHistory) {
                                stringResource(R.string.chat_input_clarification_placeholder)
                            } else {
                                stringResource(R.string.chat_input_placeholder)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    shape = MaterialTheme.shapes.large,
                    maxLines = 4,
                    enabled = !isRunning,
                    modifier = Modifier.weight(1f).testTag("input_chat_message")
                )
                ChatActionButton(isRunning, isRunning || inputText.isNotBlank()) {
                    if (isRunning) {
                        sessionController.stopActiveRun()
                    } else {
                        autoScrollEnabled = true
                        val toSend = inputText
                        inputText = ""
                        sessionController.sendMessage(toSend)
                    }
                }
            }
        }
    }

    // Cloud Egress Approval Modal
    val egress = pendingEgress
    if (egress != null) {
        val req = egress.request
        val canRemember = req.dataScope != CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY
        AlertDialog(
            onDismissRequest = { sessionController.resolveCloudEgress(CloudEgressPromptDecision.DENY, egress) },
            modifier = Modifier.testTag("dialog_egress"),
            title = { Text(stringResource(R.string.cloud_egress_title), fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(stringResource(R.string.cloud_egress_source_label, req.trustRef.displayOrigin(req.aapToolName)))
                    Text(stringResource(R.string.cloud_egress_provider_label, req.providerName, req.endpointHost))
                    Text(
                        stringResource(
                            R.string.cloud_egress_scope_label,
                            LocalizedStatusFormatter.cloudScopeLabel(req.dataScope)
                        ),
                        fontWeight = FontWeight.Medium
                    )
                    if (!canRemember) {
                        Text(
                            stringResource(R.string.cloud_egress_sensitive_warning),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = paosDangerContentColor()
                        )
                    }
                    Text(req.outputPreviewSummary, style = MaterialTheme.typography.bodySmall)
                    Text(
                        text = stringResource(R.string.cloud_egress_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (canRemember) {
                        OutlinedButton(
                            onClick = { sessionController.resolveCloudEgress(CloudEgressPromptDecision.ALLOW_ONCE, egress) },
                            modifier = Modifier.fillMaxWidth().testTag("btn_egress_allow_once")
                        ) {
                            Text(stringResource(R.string.action_allow_once))
                        }
                    }
                }
            },
            confirmButton = {
                if (canRemember) {
                    Button(
                        onClick = { sessionController.resolveCloudEgress(CloudEgressPromptDecision.ALLOW_ALWAYS, egress) },
                        enabled = permissions.canGrant,
                        modifier = Modifier.testTag("btn_egress_allow_always")
                    ) {
                        Text(stringResource(R.string.action_allow_always_keep_context))
                    }
                } else {
                    Button(
                        onClick = { sessionController.resolveCloudEgress(CloudEgressPromptDecision.ALLOW_ONCE, egress) },
                        modifier = Modifier.testTag("btn_egress_allow_once")
                    ) {
                        Text(stringResource(R.string.action_allow_once))
                    }
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { sessionController.resolveCloudEgress(CloudEgressPromptDecision.DENY, egress) },
                    modifier = Modifier.testTag("btn_egress_deny")
                ) {
                    Text(stringResource(R.string.action_deny))
                }
            }
        )
    }
}

@Composable
internal fun ChatActionButton(isRunning: Boolean, enabled: Boolean, onClick: () -> Unit) {
    // Keep the visual position and tint, but cancel any press that began on the other action.
    val actionTint = PaosMotion.color(
        if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    )
    key(isRunning) {
        FilledIconButton(
            onClick = onClick,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = actionTint.value,
                contentColor = if (isRunning) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary
            ),
            enabled = enabled,
            modifier = Modifier.size(48.dp).paosPress(enabled)
                .testTag(if (isRunning) "btn_stop_composer" else "btn_send_chat")
        ) {
            Icon(
                if (isRunning) Icons.Default.Stop else Icons.AutoMirrored.Filled.Send,
                contentDescription = stringResource(
                    if (isRunning) R.string.chat_btn_stop_generation else R.string.cd_send
                ),
                modifier = if (isRunning) Modifier.paosEnter() else Modifier
            )
        }
    }
}

@Composable
private fun ChatBubbleItem(
    msg: ChatUiMessage,
    liveToolSteps: List<LiveToolStepUi> = emptyList(),
    onSaveAsMemory: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val renderedText = LocalizedStatusFormatter.formatChatMessageText(context, msg)
    var copied by remember(msg.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (msg.isUser) Alignment.End else Alignment.Start
    ) {
        if (!msg.isUser && msg.usedMemories.isNotEmpty()) {
            UsedMemoriesInlineCard(usedMemories = msg.usedMemories)
        }
        if (!msg.isUser && msg.isStreaming && liveToolSteps.isNotEmpty()) {
            CollapsibleToolStepsCard(
                toolRecords = emptyList(),
                liveSteps = liveToolSteps,
                isLive = true
            )
        } else if (!msg.isUser && msg.toolRecords.isNotEmpty()) {
            CollapsibleToolStepsCard(
                toolRecords = msg.toolRecords,
                isLive = false
            )
        }

        if (!msg.isUser && !msg.isStreaming) AlarmResultLink(msg.toolRecords)
        if (!msg.isUser && !msg.isStreaming) msg.toolRecords.pendingHandoff()?.let { handoff ->
            val apps by (context.applicationContext as PhoneAgentApplication).gateway.apps.collectAsState()
            val open = rememberHandoffLauncher()
            val target = apps.singleOrNull {
                it.isCandidateFor(handoff.appId, handoff.targetGrantScopeKey)
            }
            if (target != null) {
                OutlinedButton(
                    modifier = Modifier.testTag("open_handoff_" + target.appId),
                    onClick = { open(target.appId, target.identity.grantScopeKey, handoff.businessObjectId.orEmpty()) }
                ) { Text(stringResource(R.string.apps_btn_open_app) + " · " + target.appName) }
                if ("resultTool" in handoff.verifiedBusinessFields && !handoff.cloudEgressBlocked) {
                    val session = (context.applicationContext as PhoneAgentApplication).sessionController
                    val liveCheckpoint by session.recoverableCheckpoint.collectAsState()
                    val liveRunStatus by session.runStatus.collectAsState()
                    val busy = liveRunStatus.state == RunState.THINKING ||
                        liveRunStatus.state == RunState.EXECUTING_TOOL ||
                        liveRunStatus.state == RunState.WAITING_APPROVAL
                    val matchesActiveHandoff = liveCheckpoint?.let { cp ->
                        cp.isResumable && cp.pendingHandoff?.handoffTaskId == handoff.businessObjectId
                    } ?: true
                    if (matchesActiveHandoff) {
                        OutlinedButton(
                            onClick = { session.resumeHandoff(msg.id) },
                            enabled = !busy,
                            modifier = Modifier.testTag("resume_handoff_" + target.appId)
                        ) {
                            Text(stringResource(R.string.checkpoint_handoff_btn_resume))
                        }
                    }
                }
            }
        }

        // Hide empty streaming placeholder bubble while waiting for first text chunk if live tools are already shown
        if (msg.isStreaming && renderedText.isBlank() && liveToolSteps.isNotEmpty()) {
            return
        }

        val textColor = when {
            msg.isUser -> MaterialTheme.colorScheme.onPrimary
            msg.isError -> paosDangerContentColor()
            else -> MaterialTheme.colorScheme.onSurface
        }

        Card(
            modifier = Modifier
                .fillMaxWidth(if (msg.isUser) 0.82f else 0.96f)
                .then(if (msg.isStreaming) Modifier.testTag("bubble_streaming_assistant") else Modifier),
            shape = if (msg.isUser) RoundedCornerShape(20.dp, 20.dp, 5.dp, 20.dp)
                else RoundedCornerShape(20.dp, 20.dp, 20.dp, 5.dp),
            colors = CardDefaults.cardColors(
                containerColor = when {
                    msg.isUser -> MaterialTheme.colorScheme.primary
                    msg.isError -> paosDangerContainerColor()
                    msg.hasUncertainWrite -> paosWarningContainerColor()
                    else -> paosCardContainerColor()
                }
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val simpleMode = LocalSimpleMode.current
                if (!msg.isUser && msg.modelSourceTarget != null &&
                    (!simpleMode || msg.modelSourceTarget == ExecutionRouteTarget.BLOCKED)
                ) {
                    val srcTarget = msg.modelSourceTarget
                    val srcBg = when (srcTarget) {
                        ExecutionRouteTarget.LOCAL_RULE -> paosSubtleContainerColor()
                        ExecutionRouteTarget.LOCAL_LLM -> paosSuccessContainerColor()
                        ExecutionRouteTarget.CLOUD_LLM -> paosInfoContainerColor()
                        ExecutionRouteTarget.BLOCKED -> paosDangerContainerColor()
                    }
                    val srcFg = when (srcTarget) {
                        ExecutionRouteTarget.LOCAL_RULE -> MaterialTheme.colorScheme.onSurface
                        ExecutionRouteTarget.LOCAL_LLM -> paosSuccessContentColor()
                        ExecutionRouteTarget.CLOUD_LLM -> paosInfoContentColor()
                        ExecutionRouteTarget.BLOCKED -> paosDangerContentColor()
                    }
                    val srcLabel = buildString {
                        append(LocalizedStatusFormatter.routingTargetLabel(srcTarget))
                        if (!msg.modelSourceName.isNullOrBlank() && srcTarget != ExecutionRouteTarget.LOCAL_RULE) {
                            append(" · ")
                            append(msg.modelSourceName.take(28))
                        }
                        if (!msg.routingFallbackReason.isNullOrBlank()) {
                            append(" · ")
                            append(stringResource(R.string.chat_source_fallback_tag))
                        }
                    }
                    Surface(
                        color = srcBg,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.testTag("badge_model_source")
                    ) {
                        Text(
                            text = srcLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = srcFg,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (msg.isUser) {
                    Text(
                        text = renderedText,
                        color = textColor,
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else if (renderedText.isBlank() && msg.isStreaming) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text(
                            text = stringResource(R.string.chat_streaming_badge),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    SafeMarkdownText(
                        markdown = renderedText,
                        textColor = textColor
                    )
                }

                if (!msg.isUser && (msg.isStreaming || msg.isCancelled || msg.isInterrupted || renderedText.isNotBlank())) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val badgeRes = when {
                            msg.isStreaming -> R.string.chat_streaming_badge
                            msg.isCancelled -> R.string.chat_cancelled_badge
                            msg.isInterrupted -> R.string.chat_interrupted_badge
                            else -> null
                        }
                        if (badgeRes != null) {
                            Text(
                                text = stringResource(badgeRes),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (msg.isCancelled || msg.isInterrupted) paosWarningContentColor() else MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium
                            )
                        } else {
                            Spacer(Modifier.width(1.dp))
                        }

                        if (!msg.isStreaming && renderedText.isNotBlank()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (!msg.isError && msg.noticeCode == null) {
                                    TextButton(
                                        onClick = { onSaveAsMemory(renderedText) },
                                        modifier = Modifier.testTag("btn_save_as_memory")
                                    ) {
                                        Icon(
                                            Icons.Default.Bookmark,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            text = stringResource(R.string.chat_btn_save_memory),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        clipboard.setText(AnnotatedString(renderedText))
                                        copied = true
                                    },
                                    modifier = Modifier.testTag("btn_copy_message")
                                ) {
                                    Icon(
                                        Icons.Default.ContentCopy,
                                        contentDescription = stringResource(R.string.cd_copy_message),
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(if (copied) R.string.chat_copied_feedback else R.string.chat_btn_copy),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 6.dp, start = 2.dp)
    )
}

@Composable
private fun SettingsTab(
    modelConfigStore: ModelConfigStore,
    transientApiKeyDraftStore: TransientApiKeyDraftStore,
    modelState: ModelConfigState,
    localModelManager: LocalModelManager,
    localModelStatus: LocalModelStatusSnapshot,
    themeSettingsStore: ThemeSettingsStore,
    pairedDeviceCount: Int,
    serverRunning: Boolean,
    activeMemoryCount: Int,
    onOpenPermissionCenter: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenMemoryManager: () -> Unit,
    onOpenOnboardingGuide: () -> Unit,
    onOpenDebugConsole: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val existing = modelState.config
    val savedConfigKey = existing?.let {
        "${it.providerName}|${it.baseUrl}|${it.modelId}|${it.timeoutMs}|${it.maxOutputTokens}|${it.streamingEnabled}"
    }

    var currentLanguage by remember { mutableStateOf(AppLocaleManager.currentOption()) }
    val currentTheme by themeSettingsStore.preference.collectAsState()
    val simpleMode by themeSettingsStore.simpleMode.collectAsState()
    val permissions = LocalPermissions.current
    val authorityLevel by themeSettingsStore.authorityLevel.collectAsState()
    var showFullAuthorityConfirmDialog by remember { mutableStateOf(false) }
    var showCloudAdvanced by rememberSaveable { mutableStateOf(false) }
    var showUserGuideDialog by rememberSaveable { mutableStateOf(false) }
    var showSecurityGuideDialog by rememberSaveable { mutableStateOf(false) }

    var providerName by rememberSaveable(savedConfigKey) { mutableStateOf(existing?.providerName ?: "OpenAI-Compatible") }
    var baseUrl by rememberSaveable(savedConfigKey) { mutableStateOf(existing?.baseUrl ?: "https://api.openai.com/v1") }
    // Unsaved API key draft lives ONLY in RAM (TransientApiKeyDraftStore), never in SavedState / Bundle / disk.
    var apiKeyInput by remember { mutableStateOf(transientApiKeyDraftStore.peek()) }
    var modelId by rememberSaveable(savedConfigKey) { mutableStateOf(existing?.modelId ?: "") }
    var timeoutSec by rememberSaveable(savedConfigKey) { mutableStateOf(((existing?.timeoutMs ?: 30_000L) / 1000L).toString()) }
    var maxTokens by rememberSaveable(savedConfigKey) { mutableStateOf((existing?.maxOutputTokens ?: 1024).toString()) }
    var streamingEnabled by rememberSaveable(savedConfigKey) { mutableStateOf(existing?.streamingEnabled ?: true) }

    var saveFeedback by remember { mutableStateOf<String?>(null) }
    var saveIsError by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testReport by remember { mutableStateOf<ConnectionTestReport?>(null) }

    val endpointChanged = existing != null && (
        existing.normalizedBaseUrl() != EndpointUrlNormalizer.normalize(baseUrl) ||
            existing.providerName.trim() != providerName.trim()
        )

    val modelSummary = when (localModelStatus.config.routingMode) {
        ModelRoutingMode.CLOUD -> if (modelState.isReady) {
            stringResource(R.string.settings_summary_model_cloud_ready, modelState.config?.providerName ?: "")
        } else {
            stringResource(R.string.settings_summary_model_cloud_unset)
        }
        ModelRoutingMode.LOCAL -> if (localModelStatus.isInstalled) {
            stringResource(R.string.settings_summary_model_local_ready, localModelStatus.metadata?.displayName ?: "")
        } else {
            stringResource(R.string.settings_summary_model_local_unset)
        }
    }
    val pairedText = pluralStringResource(
        R.plurals.topbar_subtitle_paired_devices,
        pairedDeviceCount,
        pairedDeviceCount
    )
    val srvState = stringResource(if (serverRunning) R.string.state_on else R.string.state_off)
    val devicesSummary = stringResource(R.string.topbar_subtitle_devices_format, pairedText, srvState)
    val themeLabel = stringResource(
        when (currentTheme) {
            ThemePreference.SYSTEM -> R.string.settings_theme_system
            ThemePreference.LIGHT -> R.string.settings_theme_light
            ThemePreference.DARK -> R.string.settings_theme_dark
        }
    )
    val appearanceSummary = stringResource(
        R.string.settings_summary_appearance,
        stringResource(currentLanguage.labelRes),
        themeLabel
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .testTag("screen_settings"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Security alert stays visible outside collapsed categories
        if (modelState.credentialState == CredentialStoreState.PERSISTENCE_UNCERTAIN) {
            Surface(
                color = paosDangerContainerColor(),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().testTag("banner_credential_uncertain")
            ) {
                Text(
                    text = stringResource(R.string.settings_credential_uncertain_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = paosDangerContentColor(),
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        // Quick 1-row toggle: Simple Mode (简洁模式)
        Card(
            modifier = Modifier.fillMaxWidth().testTag("card_simple_mode"),
            colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_simple_mode_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.settings_simple_mode_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = simpleMode,
                    onCheckedChange = { themeSettingsStore.setSimpleMode(it) },
                    modifier = Modifier.testTag("switch_simple_mode")
                )
            }
        }

        // Execution Authority Mode (Collapsed by default, clear active level in subtitle)
        val authoritySummary = when (authorityLevel) {
            ExecutionAuthorityLevel.STANDARD -> stringResource(R.string.settings_authority_summary_standard)
            ExecutionAuthorityLevel.AUTO_APPROVE_WRITES -> stringResource(R.string.settings_authority_summary_auto_writes)
            ExecutionAuthorityLevel.FULL_AUTONOMOUS -> stringResource(R.string.settings_authority_summary_full)
        }
        CollapsibleSectionCard(
            title = stringResource(R.string.settings_authority_title),
            subtitle = authoritySummary,
            icon = Icons.Default.Security,
            defaultExpanded = false,
            headerTestTag = "header_settings_authority"
        ) {
            Text(
                text = stringResource(R.string.settings_authority_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val options = listOf(
                Triple(
                    ExecutionAuthorityLevel.STANDARD,
                    R.string.authority_standard_title,
                    R.string.authority_standard_desc
                ),
                Triple(
                    ExecutionAuthorityLevel.AUTO_APPROVE_WRITES,
                    R.string.authority_auto_writes_title,
                    R.string.authority_auto_writes_desc
                ),
                Triple(
                    ExecutionAuthorityLevel.FULL_AUTONOMOUS,
                    R.string.authority_full_title,
                    R.string.authority_full_desc
                )
            )
            options.forEach { (level, titleRes, descRes) ->
                val selected = authorityLevel == level
                val enabled = permissions.idle && (permissions.ready || level == ExecutionAuthorityLevel.STANDARD)
                val choose: () -> Unit = {
                    if (!selected && level == ExecutionAuthorityLevel.FULL_AUTONOMOUS) {
                        showFullAuthorityConfirmDialog = true
                    } else if (!selected) {
                        permissions.actions.submit(PermissionOperation.AUTHORITY) { changeExecutionAuthorityLevel(level) }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosPress(enabled).clickable(enabled = enabled, onClick = choose)
                        .padding(vertical = 4.dp)
                        .testTag("opt_authority_${level.storageId}"),
                    verticalAlignment = Alignment.Top
                ) {
                    RadioButton(
                        selected = selected,
                        enabled = enabled,
                        onClick = choose
                    )
                    Column(modifier = Modifier.weight(1f).padding(top = 8.dp)) {
                        Text(
                            text = stringResource(titleRes),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = if (level == ExecutionAuthorityLevel.FULL_AUTONOMOUS && selected) {
                                paosDangerContentColor()
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                        Text(
                            text = stringResource(descRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (showFullAuthorityConfirmDialog) {
                AlertDialog(
                    onDismissRequest = { showFullAuthorityConfirmDialog = false },
                    modifier = Modifier.testTag("dialog_confirm_full_authority"),
                    title = {
                        Text(
                            text = stringResource(R.string.authority_full_confirm_title),
                            fontWeight = FontWeight.Bold
                        )
                    },
                    text = {
                        Text(
                            text = stringResource(R.string.authority_full_confirm_body_v2),
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                showFullAuthorityConfirmDialog = false
                                permissions.actions.submit(PermissionOperation.AUTHORITY) {
                                    changeExecutionAuthorityLevel(ExecutionAuthorityLevel.FULL_AUTONOMOUS)
                                }
                            },
                            enabled = permissions.canGrant,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier.testTag("btn_confirm_full_authority")
                        ) {
                            Text(stringResource(R.string.authority_full_confirm_btn))
                        }
                    },
                    dismissButton = {
                        OutlinedButton(onClick = { showFullAuthorityConfirmDialog = false }) {
                            Text(stringResource(R.string.action_cancel))
                        }
                    }
                )
            }
        }

        // Category 1 (Collapsed by default): AI Models & Mode
        CollapsibleSectionCard(
            title = stringResource(R.string.settings_cat_models_title),
            subtitle = modelSummary,
            icon = Icons.Default.Tune,
            defaultExpanded = false,
            headerTestTag = "header_settings_models"
        ) {
            // Model Running Mode Card (Cloud / Local)
            HybridRoutingModeCard(
                currentMode = localModelStatus.config.routingMode,
                onSelectMode = { mode -> localModelManager.updateRoutingMode(mode) }
            )

            // Cloud Model API Configuration Card
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = paosSubtleContainerColor())) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        stringResource(R.string.settings_model_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (!simpleMode) {
                        Text(
                            text = stringResource(R.string.settings_model_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    OutlinedTextField(
                        value = providerName,
                        onValueChange = { providerName = it; saveFeedback = null },
                        label = { Text(stringResource(R.string.settings_field_provider_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_provider_name")
                    )
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it; saveFeedback = null },
                        label = { Text(stringResource(R.string.settings_field_base_url)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_base_url")
                    )
                    OutlinedTextField(
                        value = apiKeyInput,
                        onValueChange = {
                            apiKeyInput = it
                            transientApiKeyDraftStore.update(it)
                            saveFeedback = null
                        },
                        label = {
                            Text(
                                if (modelState.hasBoundApiKey && !endpointChanged) {
                                    stringResource(R.string.settings_field_api_key_stored)
                                } else {
                                    stringResource(R.string.settings_field_api_key_required)
                                }
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_api_key")
                    )
                    if (endpointChanged) {
                        Text(
                            text = stringResource(R.string.settings_endpoint_changed_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = paosWarningContentColor()
                        )
                    }
                    OutlinedTextField(
                        value = modelId,
                        onValueChange = { modelId = it; saveFeedback = null },
                        label = { Text(stringResource(R.string.settings_field_model_id)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_model_id")
                    )

                    if (simpleMode) {
                        TextButton(onClick = { showCloudAdvanced = !showCloudAdvanced }) {
                            Text(stringResource(R.string.settings_cloud_advanced_toggle))
                        }
                    }

                    if (!simpleMode || showCloudAdvanced) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = timeoutSec,
                                onValueChange = { timeoutSec = it },
                                label = { Text(stringResource(R.string.settings_field_timeout_sec)) },
                                singleLine = true,
                                modifier = Modifier.weight(1f).testTag("input_timeout_sec")
                            )
                            OutlinedTextField(
                                value = maxTokens,
                                onValueChange = { maxTokens = it },
                                label = { Text(stringResource(R.string.settings_field_max_tokens)) },
                                singleLine = true,
                                modifier = Modifier.weight(1f).testTag("input_max_tokens")
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.settings_streaming_label),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = stringResource(R.string.settings_streaming_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = streamingEnabled,
                                onCheckedChange = { streamingEnabled = it; saveFeedback = null },
                                modifier = Modifier.testTag("switch_streaming_enabled")
                            )
                        }
                    }

                    if (saveFeedback != null) {
                        Text(
                            text = saveFeedback!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (saveIsError) MaterialTheme.colorScheme.error else paosSuccessContentColor(),
                            modifier = Modifier.paosEnter().testTag("txt_save_feedback")
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = {
                                val sec = timeoutSec.toLongOrNull()?.coerceIn(5L, 120L) ?: 30L
                                val tok = maxTokens.toIntOrNull()?.coerceIn(64, 8192) ?: 1024
                                val cfg = ModelProviderConfig(
                                    providerName = providerName.trim(),
                                    baseUrl = baseUrl.trim(),
                                    modelId = modelId.trim(),
                                    timeoutMs = sec * 1000L,
                                    maxOutputTokens = tok,
                                    allowInsecureHttpForTests = BuildConfig.DEBUG && (
                                        baseUrl.trim().startsWith("http://127.0.0.1") ||
                                            baseUrl.trim().startsWith("http://localhost")
                                        ),
                                    streamingEnabled = streamingEnabled
                                )
                                val saved = modelConfigStore.saveConfig(cfg, apiKeyInput.takeIf { it.isNotBlank() })
                                if (saved.isSuccess) {
                                    apiKeyInput = ""
                                    transientApiKeyDraftStore.clear()
                                    saveIsError = false
                                    saveFeedback = context.getString(R.string.settings_feedback_saved)
                                } else {
                                    saveIsError = true
                                    saveFeedback = context.getString(
                                        R.string.settings_feedback_save_failed,
                                        saved.exceptionOrNull()?.message ?: ""
                                    )
                                }
                            },
                            modifier = Modifier.weight(1f).paosPress().testTag("btn_save_model_config")
                        ) {
                            Text(stringResource(R.string.settings_btn_save_config))
                        }

                        OutlinedButton(
                            onClick = {
                                val provider = modelConfigStore.buildProvider(origin = ModelRequestOrigin.CONNECTION_TEST)
                                if (provider == null) {
                                    saveIsError = true
                                    saveFeedback = context.getString(R.string.settings_feedback_save_first)
                                    return@OutlinedButton
                                }
                                testing = true
                                testReport = null
                                scope.launch {
                                    val report = withContext(Dispatchers.IO) { provider.testConnection() }
                                    testReport = if (report.error?.type == ModelErrorType.POLICY_BLOCKED ||
                                        report.error?.type == ModelErrorType.AUTHORIZATION_REVOKED
                                    ) {
                                        report.copy(
                                            summary = context.getString(
                                                R.string.session_notice_cloud_blocked_by_mode,
                                                report.error?.message ?: ""
                                            )
                                        )
                                    } else {
                                        report
                                    }
                                    testing = false
                                }
                            },
                            enabled = !testing,
                            modifier = Modifier.weight(1f).paosPress(!testing).testTag("btn_test_connection")
                        ) {
                            if (testing) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.settings_btn_testing))
                            } else {
                                Text(stringResource(R.string.settings_btn_test_connection))
                            }
                        }
                    }

                    val report = testReport
                    if (report != null) {
                        Card(
                            modifier = Modifier.fillMaxWidth().paosEnter().testTag("card_connection_report"),
                            colors = CardDefaults.cardColors(
                                containerColor = if (report.fullyReady) paosSuccessContainerColor() else paosDangerContainerColor()
                            )
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                CapabilityStatusRow(stringResource(R.string.settings_check_network), report.networkReachable)
                                CapabilityStatusRow(stringResource(R.string.settings_check_auth), report.authValid)
                                CapabilityStatusRow(stringResource(R.string.settings_check_tools), report.toolCallingSupported)
                                Spacer(Modifier.height(4.dp))
                                Text(report.summary, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }

            // On-Device Local Model Management Card
            LocalModelSettingsCard(
                localModelManager = localModelManager,
                status = localModelStatus
            )
        }

        // Category 2 (Collapsed by default): Privacy, Permissions & Memory
        CollapsibleSectionCard(
            title = stringResource(R.string.settings_cat_privacy_title),
            subtitle = stringResource(R.string.settings_summary_privacy, activeMemoryCount),
            icon = Icons.Default.Security,
            defaultExpanded = false,
            headerTestTag = "header_settings_privacy"
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("card_settings_permission_center"),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.settings_privacy_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = onOpenPermissionCenter,
                    modifier = Modifier.fillMaxWidth().paosPress().testTag("btn_open_permission_center")
                ) {
                    Icon(Icons.Default.Security, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_btn_open_permission_center))
                }
                OutlinedButton(
                    enabled = permissions.idle,
                    onClick = { permissions.actions.change(false) { userRevokeAllCloudEgress() } },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = paosDangerContentColor()),
                    modifier = Modifier.fillMaxWidth().testTag("btn_revoke_all_egress")
                ) {
                    Icon(Icons.Default.CloudOff, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.settings_btn_revoke_all_egress))
                }
            }

            HorizontalDivider()

            Column(
                modifier = Modifier.fillMaxWidth().testTag("card_settings_memory"),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.settings_memory_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.settings_memory_summary_count, activeMemoryCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = stringResource(R.string.settings_memory_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onOpenMemoryManager,
                    modifier = Modifier.fillMaxWidth().paosPress().testTag("btn_open_memory_manager")
                ) {
                    Icon(Icons.Default.Bookmark, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_memory_btn_open))
                }
            }
        }

        // Category 3 (Collapsed by default): Device Interconnect
        CollapsibleSectionCard(
            title = stringResource(R.string.settings_cat_devices_title),
            subtitle = devicesSummary,
            icon = Icons.Default.Devices,
            defaultExpanded = false,
            headerTestTag = "header_settings_devices"
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("card_settings_devices"),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = devicesSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onOpenDevices,
                    modifier = Modifier.fillMaxWidth().paosPress().testTag("btn_open_devices")
                ) {
                    Icon(Icons.Default.Devices, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_btn_open_devices))
                }
            }
        }

        // Category 4 (Collapsed by default): Language & Appearance
        CollapsibleSectionCard(
            title = stringResource(R.string.settings_cat_appearance_title),
            subtitle = appearanceSummary,
            icon = Icons.Default.Palette,
            defaultExpanded = false,
            headerTestTag = "header_settings_appearance"
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("card_app_language"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.settings_language_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(
                            R.string.settings_language_current,
                            stringResource(currentLanguage.labelRes)
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("txt_current_language")
                    )
                }
                Text(
                    text = stringResource(R.string.settings_language_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LanguageSelectorRadioGroup(
                    selected = currentLanguage,
                    onSelect = { option ->
                        currentLanguage = option
                        AppLocaleManager.applyOption(option)
                        PhoneNetworkForegroundService.refreshNotificationIfRunning(context)
                    }
                )
            }

            HorizontalDivider()

            Column(
                modifier = Modifier.fillMaxWidth().testTag("card_app_theme"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    stringResource(R.string.settings_theme_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                val themeChoices = listOf(
                    Triple(ThemePreference.SYSTEM, R.string.settings_theme_system, "theme_system"),
                    Triple(ThemePreference.LIGHT, R.string.settings_theme_light, "theme_light"),
                    Triple(ThemePreference.DARK, R.string.settings_theme_dark, "theme_dark")
                )
                themeChoices.forEach { (pref, labelRes, tag) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .paosPress().clickable { themeSettingsStore.setPreference(pref) }
                            .testTag(tag),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        RadioButton(
                            selected = currentTheme == pref,
                            onClick = { themeSettingsStore.setPreference(pref) }
                        )
                        Text(stringResource(labelRes), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }

        // Category 5 (Collapsed by default): About, Guides & (Non-Simple Mode) Diagnostics
        CollapsibleSectionCard(
            title = stringResource(R.string.settings_cat_about_title),
            subtitle = "v${BuildConfig.VERSION_NAME}",
            icon = Icons.Default.Info,
            defaultExpanded = false,
            headerTestTag = "header_settings_about"
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("card_settings_about"),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.settings_about_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("txt_app_version")
                    )
                }
                OutlinedButton(
                    onClick = onOpenOnboardingGuide,
                    modifier = Modifier.fillMaxWidth().paosPress().testTag("btn_open_onboarding_guide")
                ) {
                    Text(stringResource(R.string.settings_btn_open_onboarding))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { showUserGuideDialog = true },
                        modifier = Modifier.weight(1f).testTag("btn_open_user_guide")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.HelpOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.settings_btn_user_guide))
                    }
                    OutlinedButton(
                        onClick = { showSecurityGuideDialog = true },
                        modifier = Modifier.weight(1f).testTag("btn_open_security_guide")
                    ) {
                        Icon(Icons.Default.Security, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.settings_btn_security_guide))
                    }
                }
            }

            if (!simpleMode) {
                HorizontalDivider()
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        stringResource(R.string.settings_diagnostics_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.settings_diagnostics_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = onOpenDebugConsole,
                        modifier = Modifier.fillMaxWidth().testTag("btn_open_debug_console")
                    ) {
                        Icon(Icons.Default.Build, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.settings_btn_open_diagnostics))
                    }
                }
            }
        }
    }

    if (showUserGuideDialog) {
        AlertDialog(
            onDismissRequest = { showUserGuideDialog = false },
            title = { Text(stringResource(R.string.settings_btn_user_guide), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.settings_user_guide_body), style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                TextButton(onClick = { showUserGuideDialog = false }) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }

    if (showSecurityGuideDialog) {
        AlertDialog(
            onDismissRequest = { showSecurityGuideDialog = false },
            title = { Text(stringResource(R.string.settings_btn_security_guide), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.settings_security_guide_body), style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                TextButton(onClick = { showSecurityGuideDialog = false }) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }
}

@Composable
private fun CapabilityStatusRow(label: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(
            imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
            contentDescription = null,
            tint = if (ok) paosSuccessContentColor() else paosDangerContentColor(),
            modifier = Modifier.size(16.dp)
        )
        Text(
            text = stringResource(
                R.string.settings_check_row_format,
                label,
                stringResource(if (ok) R.string.state_pass else R.string.state_fail)
            ),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = if (ok) paosSuccessContentColor() else paosDangerContentColor()
        )
    }
}
