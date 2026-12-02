package com.paos.phoneagent.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.AndroidDeviceIdentityStore
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PhoneGateway
import com.paos.gateway.PhoneNetworkServer
import com.paos.gateway.RejectedEndpoint
import com.paos.gateway.TrustedAppIdentity
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceTrustStore
import com.paos.transport.https.CompositeDeviceToolExecutor
import com.paos.model.openai.EndpointUrlNormalizer
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.BuildConfig
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.security.ModelConfigState
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.ChatUiMessage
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

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as PhoneAgentApplication
        setContent {
            MaterialTheme(colorScheme = AgentColorScheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    PhoneAgentAppRoot(
                        gateway = app.gateway,
                        modelConfigStore = app.modelConfigStore,
                        cloudEgressStore = app.cloudEgressStore,
                        sessionController = app.sessionController,
                        identityStore = app.deviceIdentityStore,
                        trustStore = app.deviceTrustStore,
                        devicePermissionStore = app.devicePermissionStore,
                        networkServer = app.phoneNetworkServer,
                        compositeToolExecutor = app.compositeToolExecutor
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhoneAgentAppRoot(
    gateway: PhoneGateway,
    modelConfigStore: ModelConfigStore,
    cloudEgressStore: CloudEgressStore,
    sessionController: AgentSessionController,
    identityStore: AndroidDeviceIdentityStore,
    trustStore: DeviceTrustStore,
    devicePermissionStore: DevicePermissionStore,
    networkServer: PhoneNetworkServer,
    compositeToolExecutor: CompositeDeviceToolExecutor
) {
    val apps by gateway.apps.collectAsState()
    val rejected by gateway.rejectedEndpoints.collectAsState()
    val grants by gateway.permissionStore.grants.collectAsState()
    val egressGrants by cloudEgressStore.grants.collectAsState()
    val modelState by modelConfigStore.state.collectAsState()
    val peers by trustStore.peers.collectAsState()
    val serverRunning by networkServer.isRunning.collectAsState()
    val pendingApproval by sessionController.pendingApproval.collectAsState()
    val pendingCrossDeviceEgress by sessionController.pendingCrossDeviceEgress.collectAsState()
    val scope = rememberCoroutineScope()

    // Phase 1 default home screen is Chat (tab 0)
    var selectedTab by remember { mutableIntStateOf(0) }
    var isScanning by remember { mutableStateOf(false) }
    var showDebugConsole by remember { mutableStateOf(false) }

    fun triggerRescan() {
        if (isScanning) return
        isScanning = true
        scope.launch {
            withContext(Dispatchers.IO) { gateway.rescanApps() }
            isScanning = false
        }
    }

    LaunchedEffect(Unit) {
        triggerRescan()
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
    } else {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = when (selectedTab) {
                                    0 -> "PAOS Agent"
                                    1 -> "Apps & Permissions"
                                    2 -> "Devices (LAN mTLS)"
                                    else -> "Settings"
                                },
                                fontWeight = FontWeight.SemiBold
                            )
                            val subtitle = when (selectedTab) {
                                0 -> modelState.config?.let { "${it.providerName} • ${it.modelId}" } ?: "Model not configured"
                                1 -> "${apps.count { it.status == AppConnectionStatus.CONNECTED }} connected app(s)"
                                2 -> "${peers.size} paired device(s) • Server ${if (serverRunning) "ON" else "OFF"}"
                                else -> "Model API, Privacy & Diagnostics"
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
                                    Icon(Icons.Default.AddComment, contentDescription = "New Chat")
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
                                        modifier = Modifier.testTag("btn_rescan")
                                    ) {
                                        Icon(Icons.Default.Refresh, contentDescription = "Rescan Apps")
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
                        label = { Text("Chat") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        modifier = Modifier.testTag("tab_apps"),
                        icon = { Icon(Icons.Default.Apps, contentDescription = null) },
                        label = { Text("Apps") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        modifier = Modifier.testTag("tab_devices"),
                        icon = { Icon(Icons.Default.Devices, contentDescription = null) },
                        label = { Text("Devices") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        modifier = Modifier.testTag("tab_settings"),
                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        label = { Text("Settings") }
                    )
                }
            }
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                when (selectedTab) {
                    0 -> ChatHomeTab(
                        sessionController = sessionController,
                        modelState = modelState,
                        onOpenSettings = { selectedTab = 3 }
                    )
                    1 -> AppsManagementTab(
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
                    2 -> DevicesTabScreen(
                        identityStore = identityStore,
                        trustStore = trustStore,
                        permissionStore = devicePermissionStore,
                        networkServer = networkServer,
                        compositeToolExecutor = compositeToolExecutor,
                        localApps = apps,
                        cloudEgressStore = cloudEgressStore,
                        modelState = modelState
                    )
                    3 -> SettingsTab(
                        modelConfigStore = modelConfigStore,
                        modelState = modelState,
                        cloudEgressStore = cloudEgressStore,
                        onOpenDebugConsole = { showDebugConsole = true }
                    )
                }
            }
        }
    }

    // Shared Write Approval Modal (visible across ALL tabs and Debug Console for Local Agent, Debug, and Remote Mac writes!)
    val approval = pendingApproval
    if (approval != null) {
        val req = approval.request
        val argsPretty = remember(req.approvalId) {
            approvalPrettyJson.encodeToString(JsonObject.serializer(), req.arguments)
        }
        AlertDialog(
            onDismissRequest = { sessionController.resolveApproval(false) },
            modifier = Modifier.testTag("dialog_approval"),
            title = { Text("Confirm ${req.sideEffect.name} Action", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Caller: ${req.callerSummary}", fontWeight = FontWeight.SemiBold, color = Color(0xFF1E3A8A))
                    Text("Target: ${req.trustRef.displayOrigin(req.aapToolName)}", fontWeight = FontWeight.Medium)
                    Text("Operation: ${req.aapToolName} (${req.trustRef.appId})", fontFamily = FontFamily.Monospace)
                    Text(req.impactSummary, style = MaterialTheme.typography.bodySmall)
                    Text("Parameters:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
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
                    Text("Approve")
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { sessionController.resolveApproval(false) },
                    modifier = Modifier.testTag("btn_deny_action")
                ) {
                    Text("Deny")
                }
            }
        )
    }

    // Shared One-Time Cross-Device Data Egress Modal (e.g., for sensitive or ungranted cross-device read)
    val crossEgress = pendingCrossDeviceEgress
    if (crossEgress != null) {
        val req = crossEgress.request
        AlertDialog(
            onDismissRequest = { sessionController.resolveCrossDeviceEgress(false) },
            modifier = Modifier.testTag("dialog_cross_device_egress"),
            title = { Text("Send Data to ${req.peer.deviceName}?", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Destination Device: ${req.peer.deviceName} (${req.peer.deviceId})", fontWeight = FontWeight.Medium)
                    Text("Source App & Tool: ${req.appName} / ${req.toolName}", fontFamily = FontFamily.Monospace)
                    Text("Classification: ${req.classification.name.lowercase()}", fontWeight = FontWeight.SemiBold)
                    Text("Fields: ${req.outputFieldKeys.joinToString()}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "Allows sending this response once over mTLS LAN. Once transmitted, data cannot be recalled from the remote device.",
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
                    Text("Allow Once")
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { sessionController.resolveCrossDeviceEgress(false) },
                    modifier = Modifier.testTag("btn_cross_egress_deny")
                ) {
                    Text("Deny")
                }
            }
        )
    }
}

@Composable
private fun ChatHomeTab(
    sessionController: AgentSessionController,
    modelState: ModelConfigState,
    onOpenSettings: () -> Unit
) {
    val messages by sessionController.messages.collectAsState()
    val runStatus by sessionController.runStatus.collectAsState()
    val pendingEgress by sessionController.pendingEgress.collectAsState()
    val pendingWriteRetry by sessionController.pendingWriteRetry.collectAsState()
    val restoredPendingWrite by sessionController.restoredPendingWrite.collectAsState()
    val lastError by sessionController.lastError.collectAsState()

    var inputText by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size)
        }
    }
    val isRunning = runStatus.state == RunState.THINKING ||
        runStatus.state == RunState.WAITING_APPROVAL ||
        runStatus.state == RunState.EXECUTING_TOOL

    Column(modifier = Modifier.fillMaxSize().testTag("screen_chat")) {
        // Explicit cloud provider notice
        if (!modelState.isReady) {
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
                        text = "Configure a cloud Model API in Settings to start chatting.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF92400E),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onOpenSettings, modifier = Modifier.testTag("btn_chat_go_settings")) {
                        Text("Settings")
                    }
                }
            }
        } else {
            val cfg = modelState.config!!
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFEFF6FF))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "Chat messages are sent to ${cfg.providerName} (${cfg.hostLabel()}). Local app data upload is disabled by default.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF1E40AF)
                )
            }
        }

        // Messages area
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
                            Text("PAOS Personal Agent", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                text = "Ask a general question or ask me to work with your connected PAOS apps (such as Notes and Todo). Write actions always ask for your confirmation first.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            items(messages, key = { it.id }) { msg ->
                ChatBubbleItem(msg)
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
                        text = "Write OUTCOME_UNKNOWN (${retry.aapToolName} • key=${retry.idempotencyKey}). New writes are paused until resolved.",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF9A3412)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { sessionController.retryPendingWriteWithSameKey() },
                            modifier = Modifier.testTag("btn_retry_same_key")
                        ) {
                            Text("Retry Safe")
                        }
                        OutlinedButton(
                            onClick = { sessionController.dismissPendingWrite() },
                            modifier = Modifier.testTag("btn_dismiss_pending_write")
                        ) {
                            Text("Mark Resolved")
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
                        text = "Previous write had OUTCOME_UNKNOWN before exit (${restored.aapToolName}, key=${restored.idempotencyKey}). Not auto-retried — verify ${restored.appName} first.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF9A3412),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { sessionController.dismissPendingWrite() },
                        modifier = Modifier.testTag("btn_dismiss_restored_write")
                    ) {
                        Text("Dismiss")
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
                        text = runStatus.statusMessage ?: runStatus.state.name,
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
                    Text("Stop", color = Color(0xFFB91C1C))
                }
            }
        } else if (lastError != null) {
            Text(
                text = lastError!!,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        // Chat composer bar
        Surface(tonalElevation = 2.dp, color = Color.White) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("Ask PAOS Agent...") },
                    maxLines = 4,
                    enabled = !isRunning,
                    modifier = Modifier.weight(1f).testTag("input_chat_message")
                )
                FilledIconButton(
                    onClick = {
                        val toSend = inputText
                        inputText = ""
                        sessionController.sendMessage(toSend)
                    },
                    enabled = !isRunning && inputText.isNotBlank(),
                    modifier = Modifier.testTag("btn_send_chat")
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                }
            }
        }
    }

    // One-Time Cloud Egress Approval Modal
    val egress = pendingEgress
    if (egress != null) {
        val req = egress.request
        AlertDialog(
            onDismissRequest = { sessionController.resolveCloudEgress(false) },
            modifier = Modifier.testTag("dialog_egress"),
            title = { Text("Allow Cloud Data Upload?", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Source: ${req.trustRef.displayOrigin(req.aapToolName)}")
                    Text("Cloud Provider: ${req.providerName} (${req.endpointHost})")
                    Text("Data Scope: ${req.dataScope.displayLabel}", fontWeight = FontWeight.Medium)
                    Text(req.outputPreviewSummary, style = MaterialTheme.typography.bodySmall)
                    Text(
                        text = "Allowing sends this tool output to the cloud provider once. Denied data is never transmitted.",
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
                    Text("Allow Once")
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { sessionController.resolveCloudEgress(false) },
                    modifier = Modifier.testTag("btn_egress_deny")
                ) {
                    Text("Deny")
                }
            }
        )
    }
}

@Composable
private fun ChatBubbleItem(msg: ChatUiMessage) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (msg.isUser) Alignment.End else Alignment.Start
    ) {
        if (!msg.isUser && msg.toolRecords.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .padding(bottom = 4.dp)
                    .background(Color(0xFFEEF2FF), RoundedCornerShape(10.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Verified Tool Execution (Local Gateway)",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF1E3A8A)
                )
                msg.toolRecords.forEach { rec ->
                    ToolRecordPill(rec)
                }
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth(if (msg.isUser) 0.82f else 0.92f),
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
            Text(
                text = msg.text,
                color = when {
                    msg.isUser -> Color.White
                    msg.isError -> Color(0xFF991B1B)
                    else -> Color(0xFF0F172A)
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(12.dp)
            )
        }
    }
}

@Composable
private fun ToolRecordPill(rec: ToolExecutionRecord) {
    val badgeColor = when {
        rec.outcomeUncertain -> Color(0xFFC2410C)
        rec.cloudEgressBlocked -> Color(0xFFB45309)
        rec.status == "SUCCESS" || rec.status == "REPLAYED" -> Color(0xFF15803D)
        else -> Color(0xFFB91C1C)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFFF1F5F9), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = rec.displayOrigin(),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = "${rec.status} • ${rec.durationMs}ms",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = badgeColor
        )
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
                        Text("No Agent-native APPs discovered", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Button(onClick = onRescan) { Text("Rescan Installed Apps") }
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
                            Text(app.status.name, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = statusColor)
                        }
                    }

                    if (app.status == AppConnectionStatus.IDENTITY_CONFLICT) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Blocked: ${app.statusDetail}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFB91C1C)
                        )
                    } else if (app.status == AppConnectionStatus.CONNECTED) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Available Tools (${app.tools.size}): ${app.tools.joinToString(", ") { "${it.name} [${it.sideEffect.name.lowercase()}]" }}",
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
                            Text("Local APP Permissions", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            if (appGrants.isNotEmpty()) {
                                TextButton(
                                    onClick = { onRevokeAllLocalPerms(app.identity) },
                                    modifier = Modifier.testTag("btn_revoke_all_${app.appId}")
                                ) {
                                    Text("Revoke All")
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
                                        text = if (checked) "Granted locally" else "Denied (default)",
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
                                "Cloud Data Egress to ${providerCfg.providerName} (${providerCfg.hostLabel()})"
                            } else {
                                "Cloud Data Egress (configure a model provider first)"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Independent from local read/write permissions. Default is OFF. Revoking stops future uploads and clears affected local model context, but cannot recall data already sent to the provider.",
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
                                Text("Allow sending summaries/titles", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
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
                                Text("Allow sending full private content", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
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
                        Text("Blocked Untrusted Services (${rejected.size})", fontWeight = FontWeight.SemiBold, color = Color(0xFF991B1B))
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
    modelState: ModelConfigState,
    cloudEgressStore: CloudEgressStore,
    onOpenDebugConsole: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val existing = modelState.config

    var providerName by remember(existing) { mutableStateOf(existing?.providerName ?: "OpenAI-Compatible") }
    var baseUrl by remember(existing) { mutableStateOf(existing?.baseUrl ?: "https://api.openai.com/v1") }
    var apiKeyInput by remember { mutableStateOf("") }
    var modelId by remember(existing) { mutableStateOf(existing?.modelId ?: "") }
    var timeoutSec by remember(existing) { mutableStateOf(((existing?.timeoutMs ?: 30_000L) / 1000L).toString()) }
    var maxTokens by remember(existing) { mutableStateOf((existing?.maxOutputTokens ?: 1024).toString()) }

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
        // Model API Configuration Card
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Cloud Model API (OpenAI-Compatible)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    text = "API Keys are encrypted using Android Keystore (AES-256-GCM) and bound to the API Base URL.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = providerName,
                    onValueChange = { providerName = it; saveFeedback = null },
                    label = { Text("Provider Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_provider_name")
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it; saveFeedback = null },
                    label = { Text("API Base URL (https://...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_base_url")
                )
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it; saveFeedback = null },
                    label = {
                        Text(
                            if (modelState.hasBoundApiKey && !endpointChanged) {
                                "API Key (stored encrypted; leave blank to keep)"
                            } else {
                                "API Key (required)"
                            }
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_api_key")
                )
                if (endpointChanged) {
                    Text(
                        text = "Provider or Base URL changed — re-enter API Key to confirm credential binding.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB45309)
                    )
                }
                OutlinedTextField(
                    value = modelId,
                    onValueChange = { modelId = it; saveFeedback = null },
                    label = { Text("Model ID (must support Native Tool Calling)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_model_id")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = timeoutSec,
                        onValueChange = { timeoutSec = it },
                        label = { Text("Timeout (s)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("input_timeout_sec")
                    )
                    OutlinedTextField(
                        value = maxTokens,
                        onValueChange = { maxTokens = it },
                        label = { Text("Max Tokens") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("input_max_tokens")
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
                                    )
                            )
                            val saved = modelConfigStore.saveConfig(cfg, apiKeyInput.takeIf { it.isNotBlank() })
                            if (saved.isSuccess) {
                                apiKeyInput = ""
                                saveIsError = false
                                saveFeedback = "Model configuration saved securely."
                            } else {
                                saveIsError = true
                                saveFeedback = saved.exceptionOrNull()?.message ?: "Failed to save configuration."
                            }
                        },
                        modifier = Modifier.weight(1f).testTag("btn_save_model_config")
                    ) {
                        Text("Save")
                    }

                    OutlinedButton(
                        onClick = {
                            val provider = modelConfigStore.buildProvider()
                            if (provider == null) {
                                saveIsError = true
                                saveFeedback = "Save a valid configuration and API Key first."
                                return@OutlinedButton
                            }
                            testing = true
                            testReport = null
                            scope.launch {
                                val report = withContext(Dispatchers.IO) { provider.testConnection() }
                                testReport = report
                                testing = false
                            }
                        },
                        enabled = !testing,
                        modifier = Modifier.weight(1f).testTag("btn_test_connection")
                    ) {
                        if (testing) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("Testing...")
                        } else {
                            Text("Test Connection")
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
                            CapabilityStatusRow("1. Network Reachable", report.networkReachable)
                            CapabilityStatusRow("2. Authentication Valid", report.authValid)
                            CapabilityStatusRow("3. Native Tool Calling Supported", report.toolCallingSupported)
                            Spacer(Modifier.height(4.dp))
                            Text(report.summary, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // Data Privacy Card
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Data Privacy & Cloud Egress", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    text = "Local app read/write permissions do NOT automatically grant cloud upload. Manage per-app cloud egress in the Apps tab or revoke all grants below. Note: Revoking authorization stops future uploads and clears affected local model context, but cannot recall data already transmitted to the cloud provider.",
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
                    Text("Revoke All Cloud Data Egress Grants")
                }
            }
        }

        // Advanced Diagnostics Entry
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Advanced Diagnostics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    text = "Inspect AAP v0.1 schemas, manually invoke tools over Binder, and view metadata-only Gateway call history.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onOpenDebugConsole,
                    modifier = Modifier.fillMaxWidth().testTag("btn_open_debug_console")
                ) {
                    Icon(Icons.Default.Build, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Open Manual Tool & Schema Console")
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
            text = "$label: ${if (ok) "PASS" else "FAIL"}",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = if (ok) Color(0xFF166534) else Color(0xFF991B1B)
        )
    }
}
