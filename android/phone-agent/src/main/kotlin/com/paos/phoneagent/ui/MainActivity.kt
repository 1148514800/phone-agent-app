package com.paos.phoneagent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.automirrored.filled.Chat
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
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.AndroidDeviceIdentityStore
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PhoneGateway
import com.paos.gateway.PhoneNetworkServer
import com.paos.gateway.RejectedEndpoint
import com.paos.gateway.TrustedAppIdentity
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguageSelectorRadioGroup
import com.paos.memory.MemoryLifecycleManager
import com.paos.model.openai.EndpointUrlNormalizer
import com.paos.model.openai.ModelProviderConfig
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceTrustStore
import com.paos.phoneagent.BuildConfig
import com.paos.phoneagent.PhoneAgentApplication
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
import com.paos.phoneagent.session.LiveToolStepUi
import com.paos.phoneagent.voice.AndroidSpeechRecognitionEngine
import com.paos.phoneagent.voice.VoiceInputController
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import com.paos.transport.https.CompositeDeviceToolExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val AgentColorScheme = lightColorScheme(
    primary = Color(0xFF1D4ED8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = Color(0xFF0F766E),
    surface = Color(0xFFF6F8FC),
    surfaceVariant = Color(0xFFE7ECF5)
)

private val approvalPrettyJson = Json { prettyPrint = true }

class MainActivity : AppCompatActivity() {
    private val deepLinkTaskState = mutableStateOf<Pair<String, String?>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleNotificationDeepLink(intent)
        val app = application as PhoneAgentApplication
        if (app.phoneNetworkServer.isRunning.value) {
            PhoneNetworkForegroundService.refreshNotificationIfRunning(this)
        }
        setContent {
            MaterialTheme(colorScheme = AgentColorScheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    PhoneAgentAppRoot(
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
    deepLinkTarget: Pair<String, String?>?,
    onDeepLinkConsumed: () -> Unit
) {
    val apps by gateway.apps.collectAsState()
    val rejected by gateway.rejectedEndpoints.collectAsState()
    val grants by gateway.permissionStore.grants.collectAsState()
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
    val memoryEntries by memoryRepository.observeAllEntries().collectAsState(initial = emptyList())
    val proactiveTasks by proactiveTaskEngine.tasks.collectAsState(initial = emptyList())
    val proactiveGlobalPaused by proactiveTaskEngine.globalPaused.collectAsState()
    val scope = rememberCoroutineScope()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var isScanning by remember { mutableStateOf(false) }
    var showDebugConsole by rememberSaveable { mutableStateOf(false) }
    var showMemoryScreen by rememberSaveable { mutableStateOf(false) }
    var showHistoryDialog by rememberSaveable { mutableStateOf(false) }
    var openTaskEditorTrigger by remember { mutableIntStateOf(0) }

    LaunchedEffect(deepLinkTarget) {
        if (deepLinkTarget != null) {
            showDebugConsole = false
            if (deepLinkTarget.first == MainActivity.MEMORY_DEEP_LINK_SENTINEL) {
                showMemoryScreen = true
                onDeepLinkConsumed()
            } else if (deepLinkTarget.first == MainActivity.SETTINGS_DEEP_LINK_SENTINEL) {
                showMemoryScreen = false
                selectedTab = 4
                onDeepLinkConsumed()
            } else {
                showMemoryScreen = false
                selectedTab = 1
            }
        }
    }

    fun triggerRescan() {
        if (isScanning) return
        isScanning = true
        scope.launch {
            withContext(Dispatchers.IO) { gateway.rescanApps() }
            isScanning = false
        }
    }

    LaunchedEffect(Unit) {
        // Avoid redundant rescans on Activity recreation (e.g., language switch) when apps are already populated
        if (apps.isEmpty()) {
            triggerRescan()
        }
    }

    if (showDebugConsole) {
        val unresolvedSummary by sessionController.restoredPendingWrite.collectAsState()
        AdvancedDebugConsoleScreen(
            gateway = gateway,
            sessionController = sessionController,
            unresolvedWriteSummary = unresolvedSummary,
            onRescan = { triggerRescan() },
            onBack = { showDebugConsole = false }
        )
    } else if (showMemoryScreen) {
        MemoryManagementScreen(
            memoryRepository = memoryRepository,
            memoryManager = memoryManager,
            memorySettingsStore = memorySettingsStore,
            modelState = modelState,
            onBack = { showMemoryScreen = false }
        )
    } else {
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        if (selectedTab == 0) {
                            IconButton(
                                onClick = { showHistoryDialog = true },
                                modifier = Modifier.testTag("btn_chat_history")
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
                                    1 -> stringResource(R.string.topbar_title_tasks)
                                    2 -> stringResource(R.string.topbar_title_apps)
                                    3 -> stringResource(R.string.topbar_title_devices)
                                    else -> stringResource(R.string.topbar_title_settings)
                                },
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("txt_topbar_title")
                            )
                            val subtitle = when (selectedTab) {
                                0 -> modelState.config?.let {
                                    stringResource(R.string.topbar_subtitle_model_active, it.providerName, it.modelId)
                                } ?: stringResource(R.string.topbar_subtitle_model_unconfigured)
                                1 -> if (proactiveGlobalPaused) {
                                    stringResource(R.string.topbar_subtitle_tasks_paused)
                                } else {
                                    val enabledCount = proactiveTasks.count { it.enabled }
                                    stringResource(
                                        R.string.topbar_subtitle_tasks_count,
                                        enabledCount,
                                        TaskAuthorizationConfig.MAX_ENABLED_TASKS
                                    )
                                }
                                2 -> {
                                    val count = apps.count { it.status == AppConnectionStatus.CONNECTED }
                                    pluralStringResource(R.plurals.topbar_subtitle_connected_apps, count, count)
                                }
                                3 -> {
                                    val pairedText = pluralStringResource(
                                        R.plurals.topbar_subtitle_paired_devices,
                                        peers.size,
                                        peers.size
                                    )
                                    val srvState = stringResource(if (serverRunning) R.string.state_on else R.string.state_off)
                                    stringResource(R.string.topbar_subtitle_devices_format, pairedText, srvState)
                                }
                                else -> stringResource(R.string.topbar_subtitle_settings)
                            }
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("txt_topbar_subtitle")
                            )
                        }
                    },
                    actions = {
                        when (selectedTab) {
                            0 -> {
                                IconButton(
                                    onClick = { sessionController.startNewChat() },
                                    modifier = Modifier.testTag("btn_new_chat")
                                ) {
                                    Icon(
                                        Icons.Default.AddComment,
                                        contentDescription = stringResource(R.string.cd_new_chat)
                                    )
                                }
                            }
                            1 -> {
                                IconButton(
                                    onClick = { openTaskEditorTrigger += 1 },
                                    modifier = Modifier.testTag("btn_new_task")
                                ) {
                                    Icon(
                                        Icons.Default.Add,
                                        contentDescription = stringResource(R.string.cd_new_task)
                                    )
                                }
                            }
                            2 -> {
                                if (isScanning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.padding(end = 14.dp).size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    IconButton(
                                        onClick = { triggerRescan() },
                                        modifier = Modifier.testTag("btn_rescan")
                                    ) {
                                        Icon(
                                            Icons.Default.Refresh,
                                            contentDescription = stringResource(R.string.cd_rescan_apps)
                                        )
                                    }
                                }
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
                )
            },
            bottomBar = {
                NavigationBar {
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
                        modifier = Modifier.testTag("tab_tasks"),
                        icon = { Icon(Icons.Default.Schedule, contentDescription = null) },
                        label = { Text(stringResource(R.string.nav_tasks)) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        modifier = Modifier.testTag("tab_apps"),
                        icon = { Icon(Icons.Default.Apps, contentDescription = null) },
                        label = { Text(stringResource(R.string.nav_apps)) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        modifier = Modifier.testTag("tab_devices"),
                        icon = { Icon(Icons.Default.Devices, contentDescription = null) },
                        label = { Text(stringResource(R.string.nav_devices)) }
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
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                when (selectedTab) {
                    0 -> ChatHomeTab(
                        sessionController = sessionController,
                        modelState = modelState,
                        localModelStatus = localModelStatus,
                        onOpenSettings = { selectedTab = 4 }
                    )
                    1 -> TasksTabScreen(
                        engine = proactiveTaskEngine,
                        modelState = modelState,
                        activeMemories = memoryEntries.filter { it.isActiveAt(System.currentTimeMillis()) },
                        openEditorTrigger = openTaskEditorTrigger,
                        deepLinkTaskId = deepLinkTarget?.first,
                        deepLinkOccurrenceId = deepLinkTarget?.second,
                        onDeepLinkConsumed = onDeepLinkConsumed
                    )
                    2 -> AppsManagementTab(
                        apps = apps,
                        rejected = rejected,
                        grants = grants,
                        egressGrants = egressGrants,
                        modelState = modelState,
                        cloudEgressStore = cloudEgressStore,
                        onRescan = { triggerRescan() },
                        onToggleLocalPerm = { identity, perm, enabled ->
                            if (enabled) gateway.permissionStore.grant(identity, perm)
                            else gateway.permissionStore.revoke(identity, perm)
                        },
                        onRevokeAllLocalPerms = { identity -> gateway.permissionStore.revokeAll(identity) }
                    )
                    3 -> DevicesTabScreen(
                        identityStore = identityStore,
                        trustStore = trustStore,
                        permissionStore = devicePermissionStore,
                        networkServer = networkServer,
                        compositeToolExecutor = compositeToolExecutor,
                        localApps = apps,
                        cloudEgressStore = cloudEgressStore,
                        modelState = modelState
                    )
                    4 -> SettingsTab(
                        modelConfigStore = modelConfigStore,
                        transientApiKeyDraftStore = transientApiKeyDraftStore,
                        modelState = modelState,
                        localModelManager = localModelManager,
                        localModelStatus = localModelStatus,
                        cloudEgressStore = cloudEgressStore,
                        activeMemoryCount = memoryEntries.count { it.isActiveAt(System.currentTimeMillis()) },
                        onOpenMemoryManager = { showMemoryScreen = true },
                        onOpenDebugConsole = { showDebugConsole = true }
                    )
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
            onResolve = { decision -> sessionController.resolveMemoryEgress(decision) }
        )
    }

    // Shared Write Approval Modal (survives Activity recreation via Application-scoped SharedUiInteractionCoordinator!)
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
            onDismissRequest = { sessionController.resolveApproval(false) },
            modifier = Modifier.testTag("dialog_approval"),
            title = {
                Text(
                    titleText,
                    fontWeight = FontWeight.Bold,
                    color = if (isDestructive) Color(0xFFB91C1C) else MaterialTheme.colorScheme.onSurface
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.approval_caller_label, callerDisplay),
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF1E3A8A)
                    )
                    Text(
                        stringResource(R.string.approval_target_label, req.trustRef.displayOrigin(req.aapToolName)),
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        stringResource(R.string.approval_operation_label, req.aapToolName, req.trustRef.appId),
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = if (isDestructive) {
                            stringResource(R.string.approval_risk_destructive, req.trustRef.appName)
                        } else {
                            stringResource(R.string.approval_risk_write, req.trustRef.appName)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isDestructive) Color(0xFFB91C1C) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isRemote) {
                        Text(
                            text = stringResource(R.string.approval_remote_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF92400E)
                        )
                    }
                    Text(
                        stringResource(R.string.approval_parameters_label),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFFF1F5F9), RoundedCornerShape(6.dp))
                            .padding(8.dp)
                    ) {
                        Text(argsPretty, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { sessionController.resolveApproval(true) },
                    modifier = Modifier.testTag("btn_approve_action")
                ) {
                    Text(stringResource(R.string.action_approve))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { sessionController.resolveApproval(false) },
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
                        color = if (req.classification == DataClassification.SENSITIVE) Color(0xFFB91C1C) else MaterialTheme.colorScheme.onSurface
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
                            color = Color(0xFFB91C1C)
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

@Composable
private fun ChatHomeTab(
    sessionController: AgentSessionController,
    modelState: ModelConfigState,
    localModelStatus: LocalModelStatusSnapshot,
    onOpenSettings: () -> Unit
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
    val viewingReadOnlyHistory by sessionController.viewingReadOnlyHistory.collectAsState()
    val pendingEgress by sessionController.pendingEgress.collectAsState()
    val pendingWriteRetry by sessionController.pendingWriteRetry.collectAsState()
    val restoredPendingWrite by sessionController.restoredPendingWrite.collectAsState()
    val lastError by sessionController.lastError.collectAsState()
    val lastErrorNotice by sessionController.lastErrorNotice.collectAsState()
    val activeCoordinatedRun by sessionController.activeCoordinatedRun.collectAsState()

    var inputText by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()

    // Smart scroll (Phase 3.4 Section 3.1): follows new messages & streaming deltas automatically
    // ONLY while the user hasn't manually scrolled upward to read earlier messages.
    var autoScrollEnabled by remember { mutableStateOf(true) }
    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress) {
            autoScrollEnabled = !listState.canScrollForward
        }
    }
    val lastMessageTextLength = messages.lastOrNull()?.text?.length ?: 0
    LaunchedEffect(messages.size, lastMessageTextLength, liveToolSteps.size) {
        if (messages.isNotEmpty() && autoScrollEnabled) {
            val targetIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
            listState.scrollToItem(targetIdx)
        }
    }

    val isRunning = runStatus.state == RunState.THINKING ||
        runStatus.state == RunState.WAITING_APPROVAL ||
        runStatus.state == RunState.EXECUTING_TOOL

    // Lightweight Voice Input Controller (strictly on user tap; never auto-sends; never listens in background)
    val voiceController = remember(app.testSpeechEngineOverride) {
        val engine = app.testSpeechEngineOverride ?: AndroidSpeechRecognitionEngine(context)
        VoiceInputController(
            engine = engine,
            onTranscriptReady = { transcript ->
                val clean = transcript.trim()
                if (clean.isNotEmpty()) {
                    inputText = if (inputText.isBlank()) clean else "${inputText.trimEnd()} $clean"
                }
            }
        )
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, voiceController) {
        val observer = LifecycleEventObserver { _, event ->
            // Phase 3.5 Section 2.3: immediately cancel recording & speech recognition when Activity leaves foreground
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                voiceController.cancel()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            voiceController.release()
        }
    }
    val voiceState by voiceController.state.collectAsState()
    val audioPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceController.onMicrophoneClickedWithPermission(activeLocaleTag)
        } else {
            voiceController.onPermissionDenied()
        }
    }

    Column(modifier = Modifier.fillMaxSize().testTag("screen_chat")) {
        val activeMode = localModelStatus.config.routingMode
        when {
            activeMode == ModelRoutingMode.LOCAL -> {
                if (localModelStatus.isInstalled) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFFECFDF5))
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                            .testTag("banner_chat_local_mode")
                    ) {
                        Text(
                            text = stringResource(
                                R.string.chat_banner_local_ready,
                                localModelStatus.metadata?.displayName ?: "Local"
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF065F46)
                        )
                    }
                } else {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.chat_banner_local_missing),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF92400E),
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onOpenSettings, modifier = Modifier.testTag("btn_chat_go_settings")) {
                                Text(stringResource(R.string.nav_settings))
                            }
                        }
                    }
                }
            }
            activeMode == ModelRoutingMode.AUTO || activeMode == ModelRoutingMode.LOCAL_FIRST -> {
                val localLabel = if (localModelStatus.isInstalled) {
                    localModelStatus.metadata?.displayName ?: stringResource(R.string.chat_banner_status_ready)
                } else {
                    stringResource(R.string.chat_banner_status_not_set)
                }
                val cloudLabel = if (modelState.isReady) {
                    modelState.config?.modelId ?: stringResource(R.string.chat_banner_status_ready)
                } else {
                    stringResource(R.string.chat_banner_status_not_set)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFF0F9FF))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                        .testTag("banner_chat_hybrid_mode")
                ) {
                    Text(
                        text = stringResource(
                            R.string.chat_banner_hybrid_mode,
                            LocalizedStatusFormatter.routingModeLabel(activeMode),
                            localLabel,
                            cloudLabel
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF0C4A6E)
                    )
                }
            }
            !modelState.isReady -> {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7))
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.chat_banner_configure_model),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF92400E),
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenSettings, modifier = Modifier.testTag("btn_chat_go_settings")) {
                            Text(stringResource(R.string.nav_settings))
                        }
                    }
                }
            }
            else -> {
                val cfg = modelState.config!!
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFEFF6FF))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = stringResource(R.string.chat_banner_cloud_notice, cfg.providerName, cfg.hostLabel()),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF1E40AF)
                    )
                }
            }
        }

        val activeBg = activeCoordinatedRun
        if (activeBg != null && activeBg.kind != CoordinatedRunKind.MANUAL_CHAT) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFDBEAFE))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("banner_chat_bg_task"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.chat_banner_bg_task_running, activeBg.label),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF1E3A8A),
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
                    .background(Color(0xFFF1F5F9))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("banner_readonly_history"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.history_readonly_banner),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF334155),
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

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item { Spacer(Modifier.height(6.dp)) }

            if (messages.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White)
                    ) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                stringResource(R.string.chat_welcome_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = stringResource(R.string.chat_welcome_body),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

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

            item { Spacer(Modifier.height(8.dp)) }
        }

        // Safe same-key write retry & resolution banner when a write has OUTCOME_UNKNOWN
        val retry = pendingWriteRetry
        val restored = restoredPendingWrite
        if (retry != null && !isRunning) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("card_pending_write"),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF7ED))
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.chat_pending_write_warning, retry.aapToolName, retry.idempotencyKey),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF9A3412)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { sessionController.retryPendingWriteWithSameKey() },
                            modifier = Modifier.testTag("btn_retry_same_key")
                        ) {
                            Text(stringResource(R.string.chat_btn_safe_retry))
                        }
                        OutlinedButton(
                            onClick = { sessionController.dismissPendingWrite() },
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
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF7ED))
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(
                            R.string.chat_restored_write_warning,
                            restored.aapToolName,
                            restored.idempotencyKey,
                            restored.appName
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF9A3412),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { sessionController.dismissPendingWrite() },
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
                    .background(Color(0xFFE0E7FF))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .testTag("bar_run_status"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = LocalizedStatusFormatter.runStateLabel(runStatus.state),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF1E3A8A)
                    )
                }
                TextButton(
                    onClick = { sessionController.stopActiveRun() },
                    modifier = Modifier.testTag("btn_stop_run")
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, tint = Color(0xFFB91C1C))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.chat_btn_stop_generation), color = Color(0xFFB91C1C))
                }
            }
        } else if (lastErrorNotice != null || lastError != null) {
            val localizedErr = lastErrorNotice?.let {
                LocalizedStatusFormatter.formatSessionNotice(context, it.code, it.detail)
            } ?: lastError!!
            Text(
                text = localizedErr,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        VoiceInputStatusBar(
            voiceState = voiceState,
            onDone = { voiceController.stopAndFinish() },
            onCancel = { voiceController.cancel() },
            onDismissNotice = { voiceController.clearNotice() }
        )

        // Chat composer bar
        Surface(tonalElevation = 2.dp, color = Color.White) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                IconButton(
                    onClick = {
                        val permOverride = app.testVoicePermissionOverride
                        val hasAudioPerm = permOverride ?: (
                            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                PackageManager.PERMISSION_GRANTED
                            )
                        if (hasAudioPerm) {
                            voiceController.onMicrophoneClickedWithPermission(activeLocaleTag)
                        } else if (permOverride == false) {
                            voiceController.onPermissionDenied()
                        } else {
                            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    enabled = !isRunning,
                    modifier = Modifier.testTag("btn_voice_input")
                ) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = stringResource(R.string.cd_voice_input),
                        tint = if (voiceState.isActive) Color(0xFFB45309) else MaterialTheme.colorScheme.primary
                    )
                }
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text(stringResource(R.string.chat_input_placeholder)) },
                    maxLines = 4,
                    enabled = !isRunning,
                    modifier = Modifier.weight(1f).testTag("input_chat_message")
                )
                if (isRunning) {
                    FilledIconButton(
                        onClick = { sessionController.stopActiveRun() },
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = Color(0xFFDC2626),
                            contentColor = Color.White
                        ),
                        modifier = Modifier.testTag("btn_stop_composer")
                    ) {
                        Icon(
                            Icons.Default.Stop,
                            contentDescription = stringResource(R.string.chat_btn_stop_generation)
                        )
                    }
                } else {
                    FilledIconButton(
                        onClick = {
                            if (voiceState.isActive) voiceController.cancel()
                            autoScrollEnabled = true
                            val toSend = inputText
                            inputText = ""
                            sessionController.sendMessage(toSend)
                        },
                        enabled = inputText.isNotBlank(),
                        modifier = Modifier.testTag("btn_send_chat")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = stringResource(R.string.cd_send)
                        )
                    }
                }
            }
        }
    }

    if (voiceState.pendingOnlineConsent) {
        VoiceOnlineConsentDialog(
            onAgree = { voiceController.resolveOnlineConsent(true) },
            onDecline = { voiceController.resolveOnlineConsent(false) }
        )
    }

    // One-Time Cloud Egress Approval Modal
    val egress = pendingEgress
    if (egress != null) {
        val req = egress.request
        AlertDialog(
            onDismissRequest = { sessionController.resolveCloudEgress(false) },
            modifier = Modifier.testTag("dialog_egress"),
            title = { Text(stringResource(R.string.cloud_egress_title), fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.cloud_egress_source_label, req.trustRef.displayOrigin(req.aapToolName)))
                    Text(stringResource(R.string.cloud_egress_provider_label, req.providerName, req.endpointHost))
                    Text(
                        stringResource(
                            R.string.cloud_egress_scope_label,
                            LocalizedStatusFormatter.cloudScopeLabel(req.dataScope)
                        ),
                        fontWeight = FontWeight.Medium
                    )
                    if (req.dataScope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY) {
                        Text(
                            stringResource(R.string.cloud_egress_sensitive_warning),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFB91C1C)
                        )
                    }
                    Text(req.outputPreviewSummary, style = MaterialTheme.typography.bodySmall)
                    Text(
                        text = stringResource(R.string.cloud_egress_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { sessionController.resolveCloudEgress(true) },
                    modifier = Modifier.testTag("btn_egress_allow_once")
                ) {
                    Text(stringResource(R.string.action_allow_once))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { sessionController.resolveCloudEgress(false) },
                    modifier = Modifier.testTag("btn_egress_deny")
                ) {
                    Text(stringResource(R.string.action_deny))
                }
            }
        )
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

        // Hide empty streaming placeholder bubble while waiting for first text chunk if live tools are already shown
        if (msg.isStreaming && renderedText.isBlank() && liveToolSteps.isNotEmpty()) {
            return
        }

        val textColor = when {
            msg.isUser -> Color.White
            msg.isError -> Color(0xFF991B1B)
            else -> Color(0xFF0F172A)
        }

        Card(
            modifier = Modifier
                .fillMaxWidth(if (msg.isUser) 0.82f else 0.92f)
                .then(if (msg.isStreaming) Modifier.testTag("bubble_streaming_assistant") else Modifier),
            colors = CardDefaults.cardColors(
                containerColor = when {
                    msg.isUser -> MaterialTheme.colorScheme.primary
                    msg.isError -> Color(0xFFFEF2F2)
                    msg.hasUncertainWrite -> Color(0xFFFFF7ED)
                    else -> Color.White
                }
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!msg.isUser && msg.modelSourceTarget != null) {
                    val srcTarget = msg.modelSourceTarget
                    val srcBg = when (srcTarget) {
                        ExecutionRouteTarget.LOCAL_RULE -> Color(0xFFF1F5F9)
                        ExecutionRouteTarget.LOCAL_LLM -> Color(0xFFECFDF5)
                        ExecutionRouteTarget.CLOUD_LLM -> Color(0xFFEFF6FF)
                        ExecutionRouteTarget.BLOCKED -> Color(0xFFFEF2F2)
                    }
                    val srcFg = when (srcTarget) {
                        ExecutionRouteTarget.LOCAL_RULE -> Color(0xFF334155)
                        ExecutionRouteTarget.LOCAL_LLM -> Color(0xFF047857)
                        ExecutionRouteTarget.CLOUD_LLM -> Color(0xFF1D4ED8)
                        ExecutionRouteTarget.BLOCKED -> Color(0xFFB91C1C)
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
                                color = if (msg.isCancelled || msg.isInterrupted) Color(0xFFB45309) else MaterialTheme.colorScheme.primary,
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
private fun AppsManagementTab(
    apps: List<DiscoveredApp>,
    rejected: List<RejectedEndpoint>,
    grants: Map<String, Set<String>>,
    egressGrants: Set<String>,
    modelState: ModelConfigState,
    cloudEgressStore: CloudEgressStore,
    onRescan: () -> Unit,
    onToggleLocalPerm: (identity: TrustedAppIdentity, permission: String, enabled: Boolean) -> Unit,
    onRevokeAllLocalPerms: (identity: TrustedAppIdentity) -> Unit
) {
    val providerCfg = modelState.config
    val providerFp = providerCfg?.computeFingerprint()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen_apps"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        if (apps.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(stringResource(R.string.apps_empty_title), style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Button(onClick = onRescan) { Text(stringResource(R.string.apps_btn_rescan)) }
                    }
                }
            }
        }

        items(apps, key = { it.identity.grantScopeKey + ":" + it.serviceName }) { app ->
            val appGrants = grants[app.identity.grantScopeKey].orEmpty()
            val statusColor = when (app.status) {
                AppConnectionStatus.CONNECTED -> Color(0xFF15803D)
                AppConnectionStatus.DISCONNECTED -> Color(0xFFB45309)
                else -> Color(0xFFB91C1C)
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.appName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "${app.appId} • v${app.appVersion} • ${app.packageName}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Box(
                            modifier = Modifier
                                .background(statusColor.copy(alpha = 0.12f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                LocalizedStatusFormatter.appStatusLabel(app.status),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = statusColor
                            )
                        }
                    }

                    if (app.status == AppConnectionStatus.IDENTITY_CONFLICT) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.apps_blocked_prefix, app.statusDetail ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFB91C1C)
                        )
                    } else if (app.status == AppConnectionStatus.CONNECTED) {
                        Spacer(Modifier.height(8.dp))
                        val toolsSummary = app.tools.map { tool ->
                            "${tool.name} [${LocalizedStatusFormatter.sideEffectLabel(tool.sideEffect)}]"
                        }.joinToString(", ")
                        Text(
                            text = stringResource(R.string.apps_available_tools_format, app.tools.size, toolsSummary),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("txt_tools_${app.appId}")
                        )
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.apps_local_perms_title),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (appGrants.isNotEmpty()) {
                                TextButton(
                                    onClick = { onRevokeAllLocalPerms(app.identity) },
                                    modifier = Modifier.testTag("btn_revoke_all_${app.appId}")
                                ) {
                                    Text(stringResource(R.string.apps_btn_revoke_all))
                                }
                            }
                        }

                        app.allRequiredPermissions.forEach { perm ->
                            val checked = perm in appGrants
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(perm, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = stringResource(if (checked) R.string.apps_perm_granted else R.string.apps_perm_denied),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (checked) Color(0xFF15803D) else Color(0xFFB91C1C)
                                    )
                                }
                                Switch(
                                    checked = checked,
                                    onCheckedChange = { onToggleLocalPerm(app.identity, perm, it) },
                                    modifier = Modifier.testTag("switch_perm_${app.appId}_$perm")
                                )
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))

                        Text(
                            text = if (providerCfg != null) {
                                stringResource(R.string.apps_cloud_egress_title, providerCfg.providerName, providerCfg.hostLabel())
                            } else {
                                stringResource(R.string.apps_cloud_egress_unconfigured)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.apps_cloud_egress_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (providerFp != null) {
                            val summaryKey = "${app.identity.grantScopeKey}|$providerFp|${CloudEgressDataScope.APP_SUMMARY.id}"
                            val contentKey = "${app.identity.grantScopeKey}|$providerFp|${CloudEgressDataScope.PRIVATE_CONTENT.id}"
                            val summaryAllowed = summaryKey in egressGrants
                            val contentAllowed = contentKey in egressGrants

                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    stringResource(R.string.apps_cloud_allow_summary),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = summaryAllowed,
                                    onCheckedChange = { enabled ->
                                        if (enabled) cloudEgressStore.grant(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.APP_SUMMARY)
                                        else cloudEgressStore.revoke(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.APP_SUMMARY)
                                    },
                                    modifier = Modifier.testTag("switch_egress_${app.appId}_summary")
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    stringResource(R.string.apps_cloud_allow_private),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = contentAllowed,
                                    onCheckedChange = { enabled ->
                                        if (enabled) cloudEgressStore.grant(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                        else cloudEgressStore.revoke(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                    },
                                    modifier = Modifier.testTag("switch_egress_${app.appId}_content")
                                )
                            }
                        }
                    }
                }
            }
        }

        if (rejected.isNotEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF2F2))) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            stringResource(R.string.apps_untrusted_title, rejected.size),
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF991B1B)
                        )
                        rejected.forEach { rej ->
                            Text("• ${rej.packageName}: ${rej.reason}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF7F1D1D))
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SettingsTab(
    modelConfigStore: ModelConfigStore,
    transientApiKeyDraftStore: TransientApiKeyDraftStore,
    modelState: ModelConfigState,
    localModelManager: LocalModelManager,
    localModelStatus: LocalModelStatusSnapshot,
    cloudEgressStore: CloudEgressStore,
    activeMemoryCount: Int,
    onOpenMemoryManager: () -> Unit,
    onOpenDebugConsole: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val existing = modelState.config
    val savedConfigKey = existing?.let {
        "${it.providerName}|${it.baseUrl}|${it.modelId}|${it.timeoutMs}|${it.maxOutputTokens}|${it.streamingEnabled}"
    }

    var currentLanguage by remember { mutableStateOf(AppLocaleManager.currentOption()) }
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .testTag("screen_settings"),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // App Language Card (Phase 3.2)
        Card(
            modifier = Modifier.fillMaxWidth().testTag("card_app_language"),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.settings_language_title),
                        style = MaterialTheme.typography.titleMedium,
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
        }

        // Phase 3.7: Hybrid Model Running Mode Card
        HybridRoutingModeCard(
            currentMode = localModelStatus.config.routingMode,
            onSelectMode = { mode -> localModelManager.updateRoutingMode(mode) }
        )

        // Phase 3.7: On-Device Local Model Management Card
        LocalModelSettingsCard(
            localModelManager = localModelManager,
            status = localModelStatus
        )

        // Model API Configuration Card
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    stringResource(R.string.settings_model_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.settings_model_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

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
                        color = Color(0xFFB45309)
                    )
                }
                OutlinedTextField(
                    value = modelId,
                    onValueChange = { modelId = it; saveFeedback = null },
                    label = { Text(stringResource(R.string.settings_field_model_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_model_id")
                )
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

                if (saveFeedback != null) {
                    Text(
                        text = saveFeedback!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (saveIsError) MaterialTheme.colorScheme.error else Color(0xFF15803D),
                        modifier = Modifier.testTag("txt_save_feedback")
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
                        modifier = Modifier.weight(1f).testTag("btn_save_model_config")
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
                        modifier = Modifier.weight(1f).testTag("btn_test_connection")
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
                        modifier = Modifier.fillMaxWidth().testTag("card_connection_report"),
                        colors = CardDefaults.cardColors(
                            containerColor = if (report.fullyReady) Color(0xFFF0FDF4) else Color(0xFFFEF2F2)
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

        // Long-Term Memory Entry Card (Phase 3.6 Section 12 — under Settings, NO extra bottom nav tab!)
        Card(
            modifier = Modifier.fillMaxWidth().testTag("card_settings_memory"),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.settings_memory_title),
                        style = MaterialTheme.typography.titleMedium,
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
                    modifier = Modifier.fillMaxWidth().testTag("btn_open_memory_manager")
                ) {
                    Icon(Icons.Default.Bookmark, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_memory_btn_open))
                }
            }
        }

        // Data Privacy Card
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.settings_privacy_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.settings_privacy_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = { cloudEgressStore.revokeAll() },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFB91C1C)),
                    modifier = Modifier.testTag("btn_revoke_all_egress")
                ) {
                    Icon(Icons.Default.CloudOff, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.settings_btn_revoke_all_egress))
                }
            }
        }

        // Advanced Diagnostics Entry
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.settings_diagnostics_title),
                    style = MaterialTheme.typography.titleMedium,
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

@Composable
private fun CapabilityStatusRow(label: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(
            imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
            contentDescription = null,
            tint = if (ok) Color(0xFF15803D) else Color(0xFFB91C1C),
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
            color = if (ok) Color(0xFF166534) else Color(0xFF991B1B)
        )
    }
}
