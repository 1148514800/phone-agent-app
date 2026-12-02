package com.paos.phoneagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressStore
import com.paos.gateway.AndroidDeviceIdentityStore
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PhoneNetworkServer
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceTrustStore
import com.paos.network.PairingBundle
import com.paos.network.ToolDefinitionDigest
import com.paos.network.TrustedPeerDevice
import com.paos.phoneagent.security.ModelConfigState
import com.paos.phoneagent.service.PhoneNetworkForegroundService
import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import com.paos.transport.https.CompositeDeviceToolExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DevicesTabScreen(
    identityStore: AndroidDeviceIdentityStore,
    trustStore: DeviceTrustStore,
    permissionStore: DevicePermissionStore,
    networkServer: PhoneNetworkServer,
    compositeToolExecutor: CompositeDeviceToolExecutor,
    localApps: List<DiscoveredApp>,
    cloudEgressStore: CloudEgressStore,
    modelState: ModelConfigState
) {
    val keyMaterial = remember { identityStore.loadOrCreateKeyMaterial() }
    val peers by trustStore.peers.collectAsState()
    val peerTelemetry by trustStore.telemetry.collectAsState()
    val permSnapshot by permissionStore.snapshot.collectAsState()
    val serverRunning by networkServer.isRunning.collectAsState()
    val listenEndpoint by networkServer.listenEndpoint.collectAsState()
    val serverError by networkServer.lastError.collectAsState()
    val remoteSnapshots by compositeToolExecutor.remoteSnapshots.collectAsState()
    val cloudGrants by cloudEgressStore.grants.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    var bindHost by remember { mutableStateOf(PhoneNetworkServer.detectPreferredBindHost()) }
    var portText by remember { mutableStateOf(PhoneNetworkServer.DEFAULT_PORT.toString()) }
    var showLocalBundleDialog by remember { mutableStateOf(false) }
    var showPairDialog by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    val connectedLocalApps = remember(localApps) {
        localApps.filter { it.status == AppConnectionStatus.CONNECTED }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .testTag("screen_devices"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        // 1. Local Device Identity & Phone Network Server Control
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Devices, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(keyMaterial.identity.deviceName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text(
                                    text = "ID: ${keyMaterial.identity.deviceId}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .background(
                                    if (serverRunning) Color(0xFFDCFCE7) else Color(0xFFF1F5F9),
                                    RoundedCornerShape(8.dp)
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = if (serverRunning) "SERVER ON" else "SERVER OFF",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (serverRunning) Color(0xFF15803D) else Color(0xFF475569)
                            )
                        }
                    }

                    Text(
                        text = "SHA-256: ${DeviceCertificateGenerator.formatFingerprint(keyMaterial.identity.certSha256)}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    HorizontalDivider()

                    // Foreground LAN mTLS Server Toggle (Default OFF)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Phone Gateway LAN Service (mTLS)", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = if (serverRunning) {
                                    "Listening on ${listenEndpoint ?: ""} • ${peers.size} trusted device(s)"
                                } else {
                                    "Off by default. Enable only during active foreground LAN pairing/use."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = serverRunning,
                            onCheckedChange = { enable ->
                                scope.launch {
                                    if (enable) {
                                        val p = portText.toIntOrNull() ?: PhoneNetworkServer.DEFAULT_PORT
                                        val startedFgs = PhoneNetworkForegroundService.start(context, bindHost.trim(), p)
                                        if (!startedFgs) {
                                            withContext(Dispatchers.IO) { networkServer.start(bindHost.trim(), p) }
                                        }
                                    } else {
                                        PhoneNetworkForegroundService.stop(context)
                                        withContext(Dispatchers.IO) { networkServer.stop() }
                                    }
                                }
                            },
                            modifier = Modifier.testTag("switch_network_server")
                        )
                    }

                    if (!serverRunning) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = bindHost,
                                onValueChange = { bindHost = it },
                                label = { Text("Bind IP") },
                                singleLine = true,
                                modifier = Modifier.weight(2f)
                            )
                            OutlinedTextField(
                                value = portText,
                                onValueChange = { portText = it },
                                label = { Text("Port") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (serverError != null) {
                        Text(serverError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { showLocalBundleDialog = true },
                            modifier = Modifier.weight(1f).testTag("btn_show_pairing_bundle")
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Pairing Info")
                        }
                        Button(
                            onClick = { showPairDialog = true },
                            modifier = Modifier.weight(1f).testTag("btn_add_device")
                        ) {
                            Icon(Icons.Default.AddLink, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Pair Device")
                        }
                    }
                }
            }
        }

        if (statusBanner != null) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFEFF6FF))
                ) {
                    Text(
                        text = statusBanner!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF1E40AF),
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        // 2. Paired Devices List
        if (peers.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White)
                ) {
                    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("No Paired Devices", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "Tap 'Pair Device' to paste your Mac Desktop Gateway's Pairing Bundle JSON and verify its SHA-256 certificate fingerprint out-of-band.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        items(peers, key = { it.deviceId }) { peer ->
            val snap = remoteSnapshots[peer.deviceId]
            val connStatus = peerTelemetry[peer.deviceId]?.lastConnectionStatus
                ?: trustStore.connectionStatusOf(peer.deviceId)
            PairedDeviceCard(
                peer = peer,
                connectionStatus = connStatus,
                remoteSnapshot = snap,
                connectedLocalApps = connectedLocalApps,
                permissionStore = permissionStore,
                permSnapshot = permSnapshot,
                cloudEgressStore = cloudEgressStore,
                cloudGrants = cloudGrants,
                modelState = modelState,
                onRefresh = {
                    scope.launch {
                        statusBanner = "Connecting via mTLS to ${peer.deviceName}..."
                        val refreshed = withContext(Dispatchers.IO) { compositeToolExecutor.refreshPeer(peer) }
                        statusBanner = "${peer.deviceName}: ${refreshed.statusMessage}"
                    }
                },
                onToggleOutboundTools = { enabled ->
                    trustStore.setOutboundToolsEnabled(peer.deviceId, enabled)
                },
                onUnpair = {
                    trustStore.revoke(peer.deviceId)
                    permissionStore.revokeAllForDevice(peer.deviceId)
                    compositeToolExecutor.removePeerSnapshot(peer.deviceId)
                    statusBanner = "Unpaired '${peer.deviceName}' and revoked all cross-device permissions."
                }
            )
        }

        item { Spacer(Modifier.height(16.dp)) }
    }

    // Local Pairing Bundle Dialog (Public cert + fingerprint only — NEVER private key)
    if (showLocalBundleDialog) {
        val effectiveEndpoint = listenEndpoint ?: "https://${bindHost.trim()}:${portText.toIntOrNull() ?: PhoneNetworkServer.DEFAULT_PORT}"
        val bundle = remember(effectiveEndpoint) { keyMaterial.toPairingBundle(effectiveEndpoint) }
        val bundleJson = remember(bundle) { AapCodec.json.encodeToString(PairingBundle.serializer(), bundle) }
        AlertDialog(
            onDismissRequest = { showLocalBundleDialog = false },
            title = { Text("Phone Pairing Info (Public Only)", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Device ID: ${bundle.deviceId}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    Text("Endpoint: ${bundle.endpointUrl}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    Text(
                        "Verify SHA-256 on Mac:\n${DeviceCertificateGenerator.formatFingerprint(bundle.certSha256)}",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF0F172A), RoundedCornerShape(6.dp))
                            .horizontalScroll(rememberScrollState())
                            .padding(8.dp)
                    ) {
                        Text(
                            bundleJson,
                            color = Color(0xFFE2E8F0),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    Text(
                        "Private keys remain hardware-bound in Android Keystore and are NEVER exported.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    clipboard.setText(AnnotatedString(bundleJson))
                    statusBanner = "Copied Phone Pairing Bundle JSON to clipboard."
                    showLocalBundleDialog = false
                }) {
                    Text("Copy JSON")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLocalBundleDialog = false }) { Text("Close") }
            }
        )
    }

    // Add / Pair Remote Device Dialog with Out-of-Band Fingerprint Verification
    if (showPairDialog) {
        var rawJson by remember { mutableStateOf("") }
        var parseErr by remember { mutableStateOf<String?>(null) }
        var verifiedBundle by remember { mutableStateOf<PairingBundle?>(null) }

        AlertDialog(
            onDismissRequest = { showPairDialog = false },
            title = { Text("Pair Remote Device (mTLS)", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (verifiedBundle == null) {
                        Text(
                            "Paste the remote device's Pairing Bundle JSON (from './scripts/desktop.sh cli identity show').",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            value = rawJson,
                            onValueChange = { rawJson = it; parseErr = null },
                            label = { Text("Pairing Bundle JSON") },
                            minLines = 4,
                            maxLines = 8,
                            modifier = Modifier.fillMaxWidth().testTag("input_pairing_bundle_json")
                        )
                        if (parseErr != null) {
                            Text(parseErr!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        val b = verifiedBundle!!
                        Text("Confirm Out-of-Band Fingerprint:", fontWeight = FontWeight.Bold)
                        Text("Name: ${b.deviceName} (${b.deviceType.displayLabel})", style = MaterialTheme.typography.bodySmall)
                        Text("ID: ${b.deviceId}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Text("Endpoint: ${b.endpointUrl}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7))) {
                            Text(
                                text = "SHA-256:\n${DeviceCertificateGenerator.formatFingerprint(b.certSha256)}",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF92400E),
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                        Text(
                            "Pairing pins this exact certificate. Zero local app permissions are granted automatically.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                if (verifiedBundle == null) {
                    Button(
                        onClick = {
                            val parsed = runCatching {
                                AapCodec.json.decodeFromString(PairingBundle.serializer(), rawJson.trim())
                            }.getOrElse {
                                parseErr = "Invalid JSON: ${it.message}"
                                return@Button
                            }
                            parsed.verifyIntegrity().getOrElse {
                                parseErr = "Integrity check failed: ${it.message}"
                                return@Button
                            }
                            verifiedBundle = parsed
                        },
                        modifier = Modifier.testTag("btn_verify_and_pair")
                    ) {
                        Text("Verify Bundle")
                    }
                } else {
                    Button(
                        onClick = {
                            val b = verifiedBundle!!
                            try {
                                trustStore.pairPeer(b.toTrustedPeer())
                                statusBanner = "Paired '${b.deviceName}'. Grant tool permissions below if needed."
                                showPairDialog = false
                            } catch (e: Exception) {
                                parseErr = e.message ?: "Failed to pair device."
                                verifiedBundle = null
                            }
                        },
                        modifier = Modifier.testTag("btn_confirm_pair_fingerprint")
                    ) {
                        Text("Confirm & Pair")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showPairDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun PairedDeviceCard(
    peer: TrustedPeerDevice,
    connectionStatus: String,
    remoteSnapshot: com.paos.transport.https.DiscoveredRemoteDeviceSnapshot?,
    connectedLocalApps: List<DiscoveredApp>,
    permissionStore: DevicePermissionStore,
    permSnapshot: com.paos.network.DevicePermissionSnapshot,
    cloudEgressStore: CloudEgressStore,
    cloudGrants: Set<String>,
    modelState: ModelConfigState,
    onRefresh: () -> Unit,
    onToggleOutboundTools: (Boolean) -> Unit,
    onUnpair: () -> Unit
) {
    val providerFp = modelState.config?.computeFingerprint()
    val statusColor = when {
        remoteSnapshot?.reachable == true || connectionStatus == "ONLINE" -> Color(0xFF15803D)
        connectionStatus == "OFFLINE" -> Color(0xFFB45309)
        else -> Color(0xFF1D4ED8)
    }

    Card(
        modifier = Modifier.fillMaxWidth().testTag("card_peer_${peer.deviceId}"),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(peer.deviceName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "${peer.deviceType.displayLabel} • ${peer.deviceId}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "${peer.endpointUrl} • fp:${peer.certSha256.take(12)}...",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .background(statusColor.copy(alpha = 0.12f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            connectionStatus,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = statusColor
                        )
                    }
                    IconButton(onClick = onRefresh, modifier = Modifier.testTag("btn_refresh_peer_${peer.deviceId}")) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh Remote Tools")
                    }
                }
            }

            // Outbound Toggle: Allow Phone Agent to discover & call remote tools on this device
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Use Remote Tools in Phone Agent", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                Switch(
                    checked = peer.outboundToolsEnabled,
                    onCheckedChange = onToggleOutboundTools
                )
            }

            // Discovered Remote Apps & Tools
            if (remoteSnapshot != null) {
                Text(
                    remoteSnapshot.statusMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                remoteSnapshot.apps.forEach { remoteApp ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFFF8FAFC), RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("${remoteApp.appName} (${remoteApp.appId})", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                        val toolNames = remoteApp.tools.joinToString(", ") { it.aapToolName }
                        Text(
                            if (toolNames.isNotBlank()) "Authorized tools: $toolNames" else "No authorized tools on remote peer",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace
                        )
                        // Cloud Egress toggle for remote app data when Phone Agent sends it to Cloud LLM!
                        val firstToolRef = remoteApp.tools.firstOrNull()?.trustRef
                        if (firstToolRef != null && providerFp != null) {
                            val privKey = "${firstToolRef.grantScopeKey}|$providerFp|${CloudEgressDataScope.PRIVATE_CONTENT.id}"
                            val privGranted = privKey in cloudGrants
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Allow Cloud Upload (Private Content -> ${modelState.config?.providerName})",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = privGranted,
                                    onCheckedChange = { enable ->
                                        if (enable) cloudEgressStore.grant(firstToolRef.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                        else cloudEgressStore.revoke(firstToolRef.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            // Incoming Layer 2 & Layer 3 Permissions: What this paired Mac may access on THIS Phone
            Text(
                "Incoming Phone Access for ${peer.deviceName}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                "Separate from local Phone Agent grants. Writes ALWAYS require on-phone confirmation. Sensitive data is never auto-exported. Revoking stops future calls but cannot recall already-sent data.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            connectedLocalApps.forEach { localApp ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFF8FAFC), RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("${localApp.appName} (${localApp.appId})", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    localApp.tools.forEach { tool ->
                        val toolHash = remember(tool) { ToolDefinitionDigest.compute(tool) }
                        // Reference permSnapshot so Compose recomposes on permission updates
                        val allowed = remember(permSnapshot, peer.certSha256, localApp.identity.grantScopeKey, toolHash) {
                            permissionStore.isToolAllowed(
                                peerDeviceId = peer.deviceId,
                                appId = localApp.appId,
                                toolName = tool.name,
                                peerCertSha256 = peer.certSha256,
                                targetAppScopeKey = localApp.identity.grantScopeKey,
                                toolDefinitionHash = toolHash
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${tool.name} (${tool.sideEffect.name.lowercase()})",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace
                            )
                            Switch(
                                checked = allowed,
                                onCheckedChange = { enable ->
                                    if (enable) {
                                        permissionStore.grantTool(
                                            peerDeviceId = peer.deviceId,
                                            appId = localApp.appId,
                                            toolName = tool.name,
                                            peerCertSha256 = peer.certSha256,
                                            targetAppScopeKey = localApp.identity.grantScopeKey,
                                            toolDefinitionHash = toolHash
                                        )
                                    } else {
                                        permissionStore.revokeTool(peer.deviceId, localApp.appId, tool.name)
                                    }
                                }
                            )
                        }
                    }
                    // Cross-Device Data Egress switches for this app (bound to peer cert + target app identity)
                    val metaAllowed = remember(permSnapshot, peer.certSha256, localApp.identity.grantScopeKey) {
                        permissionStore.isDataEgressAllowed(
                            peerDeviceId = peer.deviceId,
                            appId = localApp.appId,
                            classification = DataClassification.METADATA,
                            peerCertSha256 = peer.certSha256,
                            targetAppScopeKey = localApp.identity.grantScopeKey
                        )
                    }
                    val privAllowed = remember(permSnapshot, peer.certSha256, localApp.identity.grantScopeKey) {
                        permissionStore.isDataEgressAllowed(
                            peerDeviceId = peer.deviceId,
                            appId = localApp.appId,
                            classification = DataClassification.PRIVATE_CONTENT,
                            peerCertSha256 = peer.certSha256,
                            targetAppScopeKey = localApp.identity.grantScopeKey
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Export Metadata to ${peer.deviceName}", style = MaterialTheme.typography.labelSmall)
                        Switch(
                            checked = metaAllowed,
                            onCheckedChange = { enable ->
                                if (enable) {
                                    permissionStore.grantDataEgress(
                                        peerDeviceId = peer.deviceId,
                                        appId = localApp.appId,
                                        classification = DataClassification.METADATA,
                                        peerCertSha256 = peer.certSha256,
                                        targetAppScopeKey = localApp.identity.grantScopeKey
                                    )
                                } else {
                                    permissionStore.revokeDataEgress(peer.deviceId, localApp.appId, DataClassification.METADATA)
                                }
                            }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Export Private Content to ${peer.deviceName}", style = MaterialTheme.typography.labelSmall)
                        Switch(
                            checked = privAllowed,
                            onCheckedChange = { enable ->
                                if (enable) {
                                    permissionStore.grantDataEgress(
                                        peerDeviceId = peer.deviceId,
                                        appId = localApp.appId,
                                        classification = DataClassification.PRIVATE_CONTENT,
                                        peerCertSha256 = peer.certSha256,
                                        targetAppScopeKey = localApp.identity.grantScopeKey
                                    )
                                } else {
                                    permissionStore.revokeDataEgress(peer.deviceId, localApp.appId, DataClassification.PRIVATE_CONTENT)
                                }
                            }
                        )
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OutlinedButton(
                    onClick = onUnpair,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFB91C1C)),
                    modifier = Modifier.testTag("btn_unpair_${peer.deviceId}")
                ) {
                    Icon(Icons.Default.DeleteForever, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Unpair & Revoke")
                }
            }
        }
    }
}
