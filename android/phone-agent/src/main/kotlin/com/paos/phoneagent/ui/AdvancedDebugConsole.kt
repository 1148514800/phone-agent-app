package com.paos.phoneagent.ui

import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.PersistedPendingWriteSummary
import com.paos.agent.core.SecureToolExecutionOutcome
import com.paos.gateway.CallHistoryEntry
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PhoneGateway
import com.paos.locale.AppLocaleManager
import com.paos.phoneagent.R
import com.paos.phoneagent.session.AgentSessionController
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

private val debugPrettyJson = Json { prettyPrint = true; encodeDefaults = true }

/**
 * Advanced Protocol & Manual Tool Diagnostics Console.
 * All invocations route strictly through unified [com.paos.agent.core.SecureToolExecutor].
 * Technical identifiers (appId, toolName, idempotencyKey, protocol error codes, raw JSON) remain untranslated.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AdvancedDebugConsoleScreen(
    gateway: PhoneGateway,
    sessionController: AgentSessionController,
    unresolvedWriteSummary: PersistedPendingWriteSummary? = null,
    onRescan: () -> Unit,
    onBack: () -> Unit
) {
    val apps by gateway.apps.collectAsState()
    val storedGrants by gateway.permissionStore.grants.collectAsState()
    val grants = LocalPermissions.current.effectiveLocalGrants(apps, storedGrants)
    val history by gateway.historyStore.history.collectAsState()

    var subTab by rememberSaveable { mutableIntStateOf(0) }
    var invokeTarget by remember { mutableStateOf<Pair<DiscoveredApp, ToolDescriptor>?>(null) }

    val currentInvoke = invokeTarget
    if (currentInvoke != null) {
        ManualToolInvocationScreen(
            sessionController = sessionController,
            app = currentInvoke.first,
            tool = currentInvoke.second,
            grantedPermissions = grants[currentInvoke.first.identity.grantScopeKey].orEmpty(),
            unresolvedWriteSummary = unresolvedWriteSummary,
            onBack = { invokeTarget = null }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.diag_title), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_debug_back")) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onRescan, modifier = Modifier.testTag("btn_debug_rescan")) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.cd_rescan_apps)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            TabRow(selectedTabIndex = subTab) {
                Tab(
                    selected = subTab == 0,
                    onClick = { subTab = 0 },
                    text = { Text(stringResource(R.string.diag_tab_tools)) }
                )
                Tab(
                    selected = subTab == 1,
                    onClick = { subTab = 1 },
                    text = { Text(stringResource(R.string.diag_tab_history, history.size), Modifier.paosChange(history.size)) }
                )
            }

            if (subTab == 0) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(16.dp).testTag("list_debug_tools"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(apps, key = { it.identity.grantScopeKey + ":" + it.serviceName }) { app ->
                        val appGrants = grants[app.identity.grantScopeKey].orEmpty()
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = Color.White)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text("${app.appName} (${app.appId})", fontWeight = FontWeight.Bold)
                                Text(
                                    text = "${app.packageName} • v${app.appVersion} • ${LocalizedStatusFormatter.appStatusLabel(app.status)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (app.tools.isNotEmpty()) {
                                    Spacer(Modifier.height(10.dp))
                                    HorizontalDivider()
                                    Spacer(Modifier.height(8.dp))
                                    app.tools.forEach { tool ->
                                        var showSchema by remember(tool.name) { mutableStateOf(false) }
                                        Card(
                                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                            colors = CardDefaults.cardColors(containerColor = Color(0xFFF8FAFC))
                                        ) {
                                            Column(modifier = Modifier.padding(10.dp)) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        tool.name,
                                                        fontFamily = FontFamily.Monospace,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                    Button(
                                                        onClick = { invokeTarget = app to tool },
                                                        modifier = Modifier.testTag("btn_invoke_${tool.name}")
                                                    ) {
                                                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                                                        Spacer(Modifier.width(4.dp))
                                                        Text(stringResource(R.string.diag_btn_invoke))
                                                    }
                                                }
                                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    AssistChip(
                                                        onClick = {},
                                                        label = { Text(LocalizedStatusFormatter.sideEffectLabel(tool.sideEffect)) }
                                                    )
                                                    tool.requiredPermissions.forEach { perm ->
                                                        val ok = perm in appGrants
                                                        AssistChip(onClick = {}, label = { Text(if (ok) "$perm ✓" else "$perm ✗") })
                                                    }
                                                }
                                                TextButton(onClick = { showSchema = !showSchema }) {
                                                    Text(
                                                        if (showSchema) stringResource(R.string.diag_btn_hide_schema)
                                                        else stringResource(R.string.diag_btn_view_schema)
                                                    )
                                                }
                                                if (showSchema) {
                                                    val schemaText = remember(tool.inputSchema) {
                                                        debugPrettyJson.encodeToString(JsonObject.serializer(), tool.inputSchema)
                                                    }
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .background(Color(0xFF0F172A), RoundedCornerShape(6.dp))
                                                            .horizontalScroll(rememberScrollState())
                                                            .padding(10.dp)
                                                    ) {
                                                        Text(
                                                            schemaText,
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
                }
            } else {
                GatewayHistoryList(
                    history = history,
                    onClear = { gateway.historyStore.clear() }
                )
            }
        }
    }
}

@Composable
private fun GatewayHistoryList(history: List<CallHistoryEntry>, onClear: () -> Unit) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.diag_history_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (history.isNotEmpty()) {
                IconButton(onClick = onClear) {
                    Icon(
                        Icons.Default.DeleteOutline,
                        contentDescription = stringResource(R.string.cd_clear_history)
                    )
                }
            }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(history, key = { it.id }) { entry ->
                val ts = remember(entry.timestampIso, context.resources.configuration.locales) {
                    AppLocaleManager.formatIsoTimestamp(entry.timestampIso, context)
                }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "${entry.appId} / ${entry.toolName}",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (entry.success) {
                                    stringResource(R.string.diag_history_ok, entry.durationMs)
                                } else {
                                    "${entry.errorType} [${entry.errorCode ?: ""}]"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (entry.success) Color(0xFF15803D) else Color(0xFFB91C1C)
                            )
                        }
                        Text(
                            text = if (entry.argumentKeys.isEmpty()) {
                                stringResource(R.string.diag_history_keys_none)
                            } else {
                                stringResource(R.string.diag_history_keys_format, entry.argumentKeys.joinToString())
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(ts, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManualToolInvocationScreen(
    sessionController: AgentSessionController,
    app: DiscoveredApp,
    tool: ToolDescriptor,
    grantedPermissions: Set<String>,
    unresolvedWriteSummary: PersistedPendingWriteSummary?,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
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
    var running by remember { mutableStateOf(false) }
    var lastOutcome by remember { mutableStateOf<SecureToolExecutionOutcome?>(null) }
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
                    else put(key, JsonPrimitive(raw))
                }
                "boolean" -> put(key, JsonPrimitive(raw.equals("true", ignoreCase = true)))
                else -> put(key, JsonPrimitive(raw))
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tool.name, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_back")) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val missing = tool.requiredPermissions.filterNot { it in grantedPermissions }
            if (missing.isNotEmpty()) {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7))) {
                    Text(
                        text = stringResource(R.string.diag_missing_perms, missing.joinToString()),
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
                Text(stringResource(R.string.diag_raw_json_mode))
                Switch(
                    checked = useRawJsonMode,
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            rawArgsText = debugPrettyJson.encodeToString(JsonObject.serializer(), buildArgumentsFromFields())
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
                    label = { Text(stringResource(R.string.diag_args_json_label)) },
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
                        label = { Text("idempotencyKey") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = { idempotencyKey = "idem-${UUID.randomUUID().toString().take(12)}" }) {
                        Text(stringResource(R.string.action_new))
                    }
                }
            }

            if (localParseError != null) {
                Text(localParseError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            val blockedByUnresolvedWrite = unresolvedWriteSummary != null && tool.sideEffect != SideEffect.READ_ONLY
            if (blockedByUnresolvedWrite) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF7ED)),
                    modifier = Modifier.fillMaxWidth().testTag("card_debug_write_blocked")
                ) {
                    Text(
                        text = stringResource(
                            R.string.diag_write_blocked_warning,
                            unresolvedWriteSummary!!.state,
                            unresolvedWriteSummary.aapToolName,
                            unresolvedWriteSummary.idempotencyKey
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF9A3412),
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Button(
                onClick = {
                    val args = if (useRawJsonMode) {
                        try {
                            Json.parseToJsonElement(rawArgsText).jsonObject
                        } catch (e: Exception) {
                            localParseError = context.getString(R.string.diag_error_invalid_json, e.message ?: "syntax error")
                            return@Button
                        }
                    } else {
                        buildArgumentsFromFields()
                    }
                    running = true
                    localParseError = null
                    scope.launch {
                        val trustRef = AgentAppTrustRef(
                            deviceId = app.identity.deviceId,
                            transportKind = app.identity.transportKind,
                            principalId = app.identity.principalId,
                            appId = app.appId,
                            appName = app.appName,
                            deviceName = if (app.identity.deviceId == "local-android") "Android" else app.identity.deviceId
                        )
                        val outcome = withContext(Dispatchers.IO) {
                            sessionController.executeManualDebugTool(
                                trustRef = trustRef,
                                toolName = tool.name,
                                arguments = args,
                                clientOperationId = idempotencyKey.takeIf { it.isNotBlank() }
                            )
                        }
                        lastOutcome = outcome
                        running = false
                    }
                },
                enabled = !running && !blockedByUnresolvedWrite,
                modifier = Modifier.fillMaxWidth().testTag("btn_execute_tool")
            ) {
                if (running) {
                    CircularProgressIndicator(modifier = Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.diag_btn_executing))
                } else {
                    Text(stringResource(R.string.diag_btn_execute_tool, tool.name))
                }
            }

            val outcome = lastOutcome
            if (outcome != null) {
                val isErr = !outcome.isSuccess
                Card(
                    modifier = Modifier.fillMaxWidth().paosEnter().testTag("card_tool_result"),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isErr) paosDangerContainerColor() else paosSuccessContainerColor()
                    )
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = if (isErr) {
                                stringResource(
                                    R.string.diag_result_error_header,
                                    outcome.blockedStatus ?: outcome.toolResult.errorType ?: outcome.toolResult.status.name,
                                    outcome.executionDurationMs
                                )
                            } else {
                                stringResource(
                                    R.string.diag_result_ok_header,
                                    outcome.toolResult.status.name,
                                    outcome.executionDurationMs
                                )
                            },
                            fontWeight = FontWeight.Bold,
                            color = if (isErr) Color(0xFF991B1B) else Color(0xFF166534),
                            modifier = Modifier.paosChange(isErr).testTag("txt_tool_result_header")
                        )
                        Spacer(Modifier.height(8.dp))
                        val displayBody = remember(outcome) {
                            outcome.toolResult.output?.let {
                                debugPrettyJson.encodeToString(JsonObject.serializer(), it)
                            } ?: outcome.toolResult.safeErrorMessage ?: outcome.toolResult.status.name
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF0F172A), RoundedCornerShape(6.dp))
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp)
                        ) {
                            Text(
                                displayBody,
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
