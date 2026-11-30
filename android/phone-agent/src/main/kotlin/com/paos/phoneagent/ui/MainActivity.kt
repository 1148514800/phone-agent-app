package com.paos.phoneagent.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.unit.dp
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.CallHistoryEntry
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.GatewayCallResult
import com.paos.gateway.PhoneGateway
import com.paos.gateway.RejectedEndpoint
import com.paos.gateway.TrustedAppIdentity
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.protocol.AapConstants
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

private val AgentColorScheme = lightColorScheme(
    primary = Color(0xFF1D4ED8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = Color(0xFF0F766E),
    surface = Color(0xFFF6F8FC),
    surfaceVariant = Color(0xFFE7ECF5)
)

private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val gateway = (application as PhoneAgentApplication).gateway
        setContent {
            MaterialTheme(colorScheme = AgentColorScheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    PhoneAgentRoot(gateway = gateway)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhoneAgentRoot(gateway: PhoneGateway) {
    val apps by gateway.apps.collectAsState()
    val rejected by gateway.rejectedEndpoints.collectAsState()
    val grants by gateway.permissionStore.grants.collectAsState()
    val history by gateway.historyStore.history.collectAsState()
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableIntStateOf(0) }
    var isScanning by remember { mutableStateOf(false) }
    var invokeTarget by remember { mutableStateOf<Pair<DiscoveredApp, ToolDescriptor>?>(null) }

    fun triggerRescan() {
        if (isScanning) return
        isScanning = true
        scope.launch {
            withContext(Dispatchers.IO) {
                gateway.rescanApps()
            }
            isScanning = false
        }
    }

    LaunchedEffect(Unit) {
        triggerRescan()
    }

    val currentInvoke = invokeTarget
    if (currentInvoke != null) {
        ToolInvocationScreen(
            gateway = gateway,
            app = currentInvoke.first,
            tool = currentInvoke.second,
            grantedPermissions = grants[currentInvoke.first.identity.grantScopeKey].orEmpty(),
            onBack = { invokeTarget = null }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("PAOS Phone Agent", fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "Gateway & Tool Console • AAP v${AapConstants.PROTOCOL_VERSION}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    if (isScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.padding(end = 14.dp).height(20.dp).width(20.dp),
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
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    modifier = Modifier.testTag("tab_apps"),
                    icon = { Icon(Icons.Default.Apps, contentDescription = null) },
                    label = { Text("Apps (${apps.size})") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    modifier = Modifier.testTag("tab_permissions"),
                    icon = { Icon(Icons.Default.Security, contentDescription = null) },
                    label = { Text("Permissions") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    modifier = Modifier.testTag("tab_history"),
                    icon = { Icon(Icons.Default.History, contentDescription = null) },
                    label = { Text("History (${history.size})") }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> AppsAndToolsTab(
                    apps = apps,
                    rejected = rejected,
                    grants = grants,
                    onRescan = { triggerRescan() },
                    onInvokeTool = { app, tool -> invokeTarget = app to tool }
                )
                1 -> PermissionsTab(
                    apps = apps,
                    grants = grants,
                    onToggle = { identity, perm, enabled ->
                        if (enabled) gateway.permissionStore.grant(identity, perm)
                        else gateway.permissionStore.revoke(identity, perm)
                    },
                    onRevokeAll = { identity -> gateway.permissionStore.revokeAll(identity) }
                )
                2 -> HistoryTab(
                    history = history,
                    onClear = { gateway.historyStore.clear() }
                )
            }
        }
    }
}

@Composable
private fun AppsAndToolsTab(
    apps: List<DiscoveredApp>,
    rejected: List<RejectedEndpoint>,
    grants: Map<String, Set<String>>,
    onRescan: () -> Unit,
    onInvokeTool: (DiscoveredApp, ToolDescriptor) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        if (apps.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White)
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text("No Agent-native APPs discovered", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Install PAOS Notes signed with the same development key, then tap Rescan.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = onRescan) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Rescan Installed Apps")
                        }
                    }
                }
            }
        }

        items(apps, key = { it.identity.grantScopeKey + ":" + it.serviceName }) { app ->
            AppCard(
                app = app,
                grantedPermissions = grants[app.identity.grantScopeKey].orEmpty(),
                onInvokeTool = { tool -> onInvokeTool(app, tool) }
            )
        }

        if (rejected.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF2F2))
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = "Blocked Untrusted Services (${rejected.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color(0xFF991B1B),
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(6.dp))
                        rejected.forEach { rej ->
                            Text(
                                text = "• ${rej.packageName}: ${rej.reason}",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF7F1D1D)
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(20.dp)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppCard(
    app: DiscoveredApp,
    grantedPermissions: Set<String>,
    onInvokeTool: (ToolDescriptor) -> Unit
) {
    val statusColor = when (app.status) {
        AppConnectionStatus.CONNECTED -> Color(0xFF15803D)
        AppConnectionStatus.DISCONNECTED -> Color(0xFFB45309)
        AppConnectionStatus.UNAVAILABLE,
        AppConnectionStatus.INCOMPATIBLE_PROTOCOL,
        AppConnectionStatus.IDENTITY_CONFLICT,
        AppConnectionStatus.INVALID_MANIFEST -> Color(0xFFB91C1C)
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
                        text = "${app.appId} • v${app.appVersion}",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Box(
                    modifier = Modifier
                        .background(statusColor.copy(alpha = 0.12f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = app.status.name,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = statusColor
                    )
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = "Package: ${app.packageName} • Protocols: ${app.supportedProtocolVersions.joinToString().ifBlank { "none" }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = app.statusDetail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (app.tools.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                Text("Tools (${app.tools.size})", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))

                app.tools.forEach { tool ->
                    var showSchema by remember(tool.name) { mutableStateOf(false) }
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFF8FAFC))
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = tool.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold
                                )
                                Button(
                                    onClick = { onInvokeTool(tool) },
                                    modifier = Modifier.testTag("btn_invoke_${tool.name}")
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Invoke")
                                }
                            }
                            Text(
                                text = tool.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(6.dp))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AssistChip(onClick = {}, label = { Text(tool.sideEffect.name.lowercase()) })
                                if (tool.idempotency.required) {
                                    AssistChip(onClick = {}, label = { Text("idempotent") })
                                }
                                tool.requiredPermissions.forEach { perm ->
                                    val ok = perm in grantedPermissions
                                    AssistChip(
                                        onClick = {},
                                        label = { Text(if (ok) "$perm ✓" else "$perm ✗") }
                                    )
                                }
                            }
                            TextButton(onClick = { showSchema = !showSchema }) {
                                Text(if (showSchema) "Hide Input Schema" else "View Input Schema")
                            }
                            if (showSchema) {
                                val schemaText = remember(tool.inputSchema) {
                                    prettyJson.encodeToString(JsonObject.serializer(), tool.inputSchema)
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color(0xFF0F172A), RoundedCornerShape(6.dp))
                                        .horizontalScroll(rememberScrollState())
                                        .padding(10.dp)
                                ) {
                                    Text(
                                        text = schemaText,
                                        color = Color(0xFFE2E8F0),
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall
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
private fun PermissionsTab(
    apps: List<DiscoveredApp>,
    grants: Map<String, Set<String>>,
    onToggle: (identity: TrustedAppIdentity, permission: String, granted: Boolean) -> Unit,
    onRevokeAll: (identity: TrustedAppIdentity) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Default policy is DENY. Permissions are cryptographically bound to verified app identity (package + cert + appId).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        items(apps.filter { it.status == AppConnectionStatus.CONNECTED }, key = { it.identity.grantScopeKey }) { app ->
            val appGrants = grants[app.identity.grantScopeKey].orEmpty()
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(app.appName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "${app.appId} (${app.packageName})",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        if (appGrants.isNotEmpty()) {
                            TextButton(
                                onClick = { onRevokeAll(app.identity) },
                                modifier = Modifier.testTag("btn_revoke_all_${app.appId}")
                            ) {
                                Text("Revoke All")
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val perms = app.allRequiredPermissions
                    if (perms.isEmpty()) {
                        Text("No permissions declared.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        perms.forEach { perm ->
                            val checked = perm in appGrants
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(perm, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = if (checked) "Granted" else "Denied (default)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (checked) Color(0xFF15803D) else Color(0xFFB91C1C)
                                    )
                                }
                                Switch(
                                    checked = checked,
                                    onCheckedChange = { onToggle(app.identity, perm, it) },
                                    modifier = Modifier.testTag("switch_perm_${app.appId}_$perm")
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryTab(
    history: List<CallHistoryEntry>,
    onClear: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Local Call History (metadata only; argument values & raw errors omitted)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (history.isNotEmpty()) {
                IconButton(onClick = onClear) {
                    Icon(Icons.Default.DeleteOutline, contentDescription = "Clear History")
                }
            }
        }
        if (history.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No tool invocations recorded yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(history, key = { it.id }) { entry ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color.White)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${entry.appId} / ${entry.toolName}",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    text = when {
                                        entry.success && entry.replayed -> "REPLAYED (${entry.durationMs}ms)"
                                        entry.success -> "OK (${entry.durationMs}ms)"
                                        else -> "${entry.errorType} [${entry.errorCode ?: ""}] (${entry.durationMs}ms)"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (entry.success) Color(0xFF15803D) else Color(0xFFB91C1C)
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = if (entry.argumentKeys.isEmpty()) "keys: (none)" else "keys: ${entry.argumentKeys.joinToString(", ")}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = entry.timestampIso,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolInvocationScreen(
    gateway: PhoneGateway,
    app: DiscoveredApp,
    tool: ToolDescriptor,
    grantedPermissions: Set<String>,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val propsObj = tool.inputSchema["properties"] as? JsonObject ?: JsonObject(emptyMap())
    val fieldValues = remember(tool.name) {
        mutableStateMapOf<String, String>().apply {
            propsObj.keys.forEach { key ->
                this[key] = when (key) {
                    "limit" -> "20"
                    "offset" -> "0"
                    else -> ""
                }
            }
        }
    }
    var useRawJsonMode by remember { mutableStateOf(false) }
    var rawArgsText by remember(tool.name) { mutableStateOf("{}") }
    var idempotencyKey by remember(tool.name) {
        mutableStateOf(if (tool.idempotency.required) "idem-${UUID.randomUUID().toString().take(12)}" else "")
    }
    var protocolVersion by remember { mutableStateOf(AapConstants.PROTOCOL_VERSION) }
    var running by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<GatewayCallResult?>(null) }
    var localParseError by remember { mutableStateOf<String?>(null) }

    fun buildArgumentsFromFields(): JsonObject = buildJsonObject {
        for ((key, propElem) in propsObj) {
            val raw = fieldValues[key].orEmpty()
            val propSchema = propElem as? JsonObject
            val expectedType = propSchema?.get("type")?.jsonPrimitive?.content
            if (raw.isEmpty() && expectedType != "string") continue
            when (expectedType) {
                "integer" -> {
                    val parsedInt = raw.toLongOrNull()
                    if (parsedInt != null) put(key, JsonPrimitive(parsedInt))
                    else put(key, JsonPrimitive(raw)) // deliberately preserve to let schema validator reject
                }
                "boolean" -> put(key, JsonPrimitive(raw.equals("true", ignoreCase = true)))
                else -> put(key, JsonPrimitive(raw))
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(tool.name, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        Text(app.appId, style = MaterialTheme.typography.labelSmall)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(tool.description, style = MaterialTheme.typography.bodyMedium)

            val missing = tool.requiredPermissions.filterNot { it in grantedPermissions }
            if (missing.isNotEmpty()) {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7))) {
                    Text(
                        text = "Missing permission(s): ${missing.joinToString()}. Calling now will verify real PERMISSION_DENIED enforcement.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF92400E),
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Raw JSON Arguments Mode", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = useRawJsonMode,
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            rawArgsText = prettyJson.encodeToString(JsonObject.serializer(), buildArgumentsFromFields())
                        }
                        useRawJsonMode = enabled
                        localParseError = null
                    }
                )
            }

            if (useRawJsonMode) {
                OutlinedTextField(
                    value = rawArgsText,
                    onValueChange = { rawArgsText = it; localParseError = null },
                    label = { Text("Arguments JSON") },
                    minLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                propsObj.entries.forEach { (key, propElem) ->
                    val propSchema = propElem as? JsonObject
                    val typeName = propSchema?.get("type")?.jsonPrimitive?.content ?: "any"
                    OutlinedTextField(
                        value = fieldValues[key].orEmpty(),
                        onValueChange = { fieldValues[key] = it },
                        label = { Text("$key ($typeName)") },
                        minLines = if (key == "content") 3 else 1,
                        modifier = Modifier.fillMaxWidth().testTag("input_arg_$key")
                    )
                }
            }

            if (tool.idempotency.required || tool.sideEffect != SideEffect.READ_ONLY) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = idempotencyKey,
                        onValueChange = { idempotencyKey = it },
                        label = { Text("idempotencyKey (keep same to test replay)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        idempotencyKey = "idem-${UUID.randomUUID().toString().take(12)}"
                    }) {
                        Text("New")
                    }
                }
            }

            OutlinedTextField(
                value = protocolVersion,
                onValueChange = { protocolVersion = it },
                label = { Text("protocolVersion") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (localParseError != null) {
                Text(localParseError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Button(
                onClick = {
                    val args = if (useRawJsonMode) {
                        try {
                            Json.parseToJsonElement(rawArgsText).jsonObject
                        } catch (e: Exception) {
                            localParseError = "Invalid JSON object: ${e.message}"
                            return@Button
                        }
                    } else {
                        buildArgumentsFromFields()
                    }
                    running = true
                    localParseError = null
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            gateway.callTool(
                                appId = app.appId,
                                toolName = tool.name,
                                arguments = args,
                                idempotencyKey = idempotencyKey.takeIf { it.isNotBlank() },
                                protocolVersion = protocolVersion.trim()
                            )
                        }
                        lastResult = res
                        running = false
                    }
                },
                enabled = !running,
                modifier = Modifier.fillMaxWidth().testTag("btn_execute_tool")
            ) {
                if (running) {
                    CircularProgressIndicator(modifier = Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Executing via Binder IPC...")
                } else {
                    Text("Execute ${tool.name}")
                }
            }

            val result = lastResult
            if (result != null) {
                val isErr = result.envelope.isError
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("card_tool_result"),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isErr) Color(0xFFFEF2F2) else Color(0xFFF0FDF4)
                    )
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = if (isErr) {
                                "ERROR: ${result.envelope.error?.data?.errorType} (${result.envelope.error?.code}) • ${result.durationMs}ms"
                            } else {
                                "SUCCESS • ${result.durationMs}ms"
                            },
                            fontWeight = FontWeight.Bold,
                            color = if (isErr) Color(0xFF991B1B) else Color(0xFF166534),
                            modifier = Modifier.testTag("txt_tool_result_header")
                        )
                        Spacer(Modifier.height(8.dp))
                        val formatted = remember(result.rawResponseJson) {
                            runCatching {
                                val elem = Json.parseToJsonElement(result.rawResponseJson)
                                prettyJson.encodeToString(JsonElement.serializer(), elem)
                            }.getOrDefault(result.rawResponseJson)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF0F172A), RoundedCornerShape(6.dp))
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp)
                        ) {
                            Text(
                                text = formatted,
                                color = Color(0xFFE2E8F0),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }
}
