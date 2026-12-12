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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.R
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

    var bindHost by rememberSaveable { mutableStateOf(PhoneNetworkServer.detectPreferredBindHost()) }
    var portText by rememberSaveable { mutableStateOf(PhoneNetworkServer.DEFAULT_PORT.toString()) }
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
                colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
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
                                    text = stringResource(R.string.devices_local_id_format, keyMaterial.identity.deviceId),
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
                                text = stringResource(if (serverRunning) R.string.devices_server_on else R.string.devices_server_off),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (serverRunning) Color(0xFF15803D) else Color(0xFF475569)
                            )
                        }
                    }

                    Text(
                        text = stringResource(
                            R.string.devices_sha256_format,
                            DeviceCertificateGenerator.formatFingerprint(keyMaterial.identity.certSha256)
                        ),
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
                            Text(
                                stringResource(R.string.devices_lan_service_title),
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            val trustedCountText = pluralStringResource(R.plurals.devices_trusted_count, peers.size, peers.size)
                            Text(
                                text = if (serverRunning) {
                                    stringResource(R.string.devices_lan_service_listening, listenEndpoint ?: "", trustedCountText)
                                } else {
                                    stringResource(R.string.devices_lan_service_off_hint)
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
                                label = { Text(stringResource(R.string.devices_field_bind_ip)) },
                                singleLine = true,
                                modifier = Modifier.weight(2f)
                            )
                            OutlinedTextField(
                                value = portText,
                                onValueChange = { portText = it },
                                label = { Text(stringResource(R.string.devices_field_port)) },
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
                            Text(stringResource(R.string.devices_btn_pairing_info))
                        }
                        Button(
                            onClick = { showPairDialog = true },
                            modifier = Modifier.weight(1f).testTag("btn_add_device")
                        ) {
                            Icon(Icons.Default.AddLink, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.devices_btn_pair_device))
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
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.devices_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.devices_empty_hint),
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
                localDeviceId = keyMaterial.identity.deviceId,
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
                        statusBanner = context.getString(R.string.devices_status_connecting, peer.deviceName)
                        val refreshed = withContext(Dispatchers.IO) { compositeToolExecutor.refreshPeer(peer) }
                        statusBanner = context.getString(
                            R.string.devices_status_refresh_result,
                            peer.deviceName,
                            refreshed.statusMessage
                        )
                    }
                },
                onToggleOutboundTools = { enabled ->
                    trustStore.setOutboundToolsEnabled(peer.deviceId, enabled)
                },
                onUnpair = {
                    trustStore.revoke(peer.deviceId)
                    permissionStore.revokeAllForDevice(peer.deviceId)
                    compositeToolExecutor.removePeerSnapshot(peer.deviceId)
                    statusBanner = context.getString(R.string.devices_status_unpaired, peer.deviceName)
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
            title = { Text(stringResource(R.string.devices_bundle_dialog_title), fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        stringResource(R.string.devices_bundle_device_id, bundle.deviceId),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        stringResource(R.string.devices_bundle_endpoint, bundle.endpointUrl),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        stringResource(
                            R.string.devices_bundle_verify_fp,
                            DeviceCertificateGenerator.formatFingerprint(bundle.certSha256)
                        ),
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
                        stringResource(R.string.devices_bundle_private_key_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    clipboard.setText(AnnotatedString(bundleJson))
                    statusBanner = context.getString(R.string.devices_status_copied_bundle)
                    showLocalBundleDialog = false
                }) {
                    Text(stringResource(R.string.devices_btn_copy_json))
                }
            },
            dismissButton = {
                TextButton(onClick = { showLocalBundleDialog = false }) {
                    Text(stringResource(R.string.action_close))
                }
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
            title = { Text(stringResource(R.string.devices_pair_dialog_title), fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (verifiedBundle == null) {
                        Text(
                            stringResource(R.string.devices_pair_paste_hint),
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            value = rawJson,
                            onValueChange = { rawJson = it; parseErr = null },
                            label = { Text(stringResource(R.string.devices_pair_input_label)) },
                            minLines = 4,
                            maxLines = 8,
                            modifier = Modifier.fillMaxWidth().testTag("input_pairing_bundle_json")
                        )
                        if (parseErr != null) {
                            Text(parseErr!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        val b = verifiedBundle!!
                        Text(stringResource(R.string.devices_pair_confirm_fp_title), fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(
                                R.string.devices_pair_name_format,
                                b.deviceName,
                                LocalizedStatusFormatter.deviceTypeLabel(b.deviceType)
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            stringResource(R.string.devices_bundle_device_id, b.deviceId),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            stringResource(R.string.devices_bundle_endpoint, b.endpointUrl),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7))) {
                            Text(
                                text = stringResource(
                                    R.string.devices_pair_sha256_box,
                                    DeviceCertificateGenerator.formatFingerprint(b.certSha256)
                                ),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF92400E),
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                        Text(
                            stringResource(R.string.devices_pair_pin_note),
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
                                parseErr = context.getString(R.string.devices_error_invalid_json, it.message ?: "")
                                return@Button
                            }
                            parsed.verifyIntegrity().getOrElse {
                                parseErr = context.getString(R.string.devices_error_integrity, it.message ?: "")
                                return@Button
                            }
                            verifiedBundle = parsed
                        },
                        modifier = Modifier.testTag("btn_verify_and_pair")
                    ) {
                        Text(stringResource(R.string.devices_btn_verify_bundle))
                    }
                } else {
                    Button(
                        onClick = {
                            val b = verifiedBundle!!
                            try {
                                trustStore.pairPeer(b.toTrustedPeer())
                                statusBanner = context.getString(R.string.devices_status_paired_ok, b.deviceName)
                                showPairDialog = false
                            } catch (e: Exception) {
                                parseErr = context.getString(R.string.devices_error_pair_failed, e.message ?: "")
                                verifiedBundle = null
                            }
                        },
                        modifier = Modifier.testTag("btn_confirm_pair_fingerprint")
                    ) {
                        Text(stringResource(R.string.devices_btn_confirm_pair))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showPairDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun PairedDeviceCard(
    localDeviceId: String,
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
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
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
                        "${LocalizedStatusFormatter.deviceTypeLabel(peer.deviceType)} • ${peer.deviceId}",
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
                            LocalizedStatusFormatter.deviceConnectionStatusLabel(connectionStatus),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = statusColor
                        )
                    }
                    IconButton(onClick = onRefresh, modifier = Modifier.testTag("btn_refresh_peer_${peer.deviceId}")) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.cd_refresh_remote_tools)
                        )
                    }
                }
            }

            // Outbound Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.devices_toggle_outbound_tools),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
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
                            if (toolNames.isNotBlank()) {
                                stringResource(R.string.devices_remote_tools_authorized, toolNames)
                            } else {
                                stringResource(R.string.devices_remote_tools_none)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace
                        )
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
                                    stringResource(
                                        R.string.devices_remote_cloud_upload,
                                        modelState.config?.providerName ?: ""
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                val devContext = LocalContext.current
                                val paosApp = devContext.applicationContext as? PhoneAgentApplication
                                Switch(
                                    checked = privGranted,
                                    onCheckedChange = { enable ->
                                        if (paosApp != null) {
                                            paosApp.userSetCloudEgress(firstToolRef.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT, enable)
                                        } else if (enable) {
                                            cloudEgressStore.grant(firstToolRef.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                        } else {
                                            cloudEgressStore.revoke(firstToolRef.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            // Incoming Layer 2 & Layer 3 Permissions
            Text(
                stringResource(R.string.devices_incoming_access_title, peer.deviceName),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                stringResource(R.string.devices_incoming_access_hint),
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
                        val allowed = remember(permSnapshot, peer.certSha256, localApp.identity.grantScopeKey, toolHash) {
                            permissionStore.isToolAllowed(
                                peerDeviceId = peer.deviceId,
                                appId = localApp.appId,
                                toolName = tool.name,
                                peerCertSha256 = peer.certSha256,
                                targetAppScopeKey = localApp.identity.grantScopeKey,
                                toolDefinitionHash = toolHash,
                                targetDeviceId = localDeviceId
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${tool.name} (${LocalizedStatusFormatter.sideEffectLabel(tool.sideEffect)})",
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
                                            toolDefinitionHash = toolHash,
                                            targetDeviceId = localDeviceId
                                        )
                                    } else {
                                        permissionStore.revokeTool(peer.deviceId, localApp.appId, tool.name)
                                    }
                                }
                            )
                        }
                    }
                    val metaAllowed = remember(permSnapshot, peer.certSha256, localApp.identity.grantScopeKey, localDeviceId) {
                        permissionStore.isDataEgressAllowed(
                            peerDeviceId = peer.deviceId,
                            appId = localApp.appId,
                            classification = DataClassification.METADATA,
                            peerCertSha256 = peer.certSha256,
                            targetAppScopeKey = localApp.identity.grantScopeKey,
                            targetDeviceId = localDeviceId
                        )
                    }
                    val privAllowed = remember(permSnapshot, peer.certSha256, localApp.identity.grantScopeKey, localDeviceId) {
                        permissionStore.isDataEgressAllowed(
                            peerDeviceId = peer.deviceId,
                            appId = localApp.appId,
                            classification = DataClassification.PRIVATE_CONTENT,
                            peerCertSha256 = peer.certSha256,
                            targetAppScopeKey = localApp.identity.grantScopeKey,
                            targetDeviceId = localDeviceId
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.devices_export_metadata, peer.deviceName),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = metaAllowed,
                            onCheckedChange = { enable ->
                                if (enable) {
                                    permissionStore.grantDataEgress(
                                        peerDeviceId = peer.deviceId,
                                        appId = localApp.appId,
                                        classification = DataClassification.METADATA,
                                        peerCertSha256 = peer.certSha256,
                                        targetAppScopeKey = localApp.identity.grantScopeKey,
                                        targetDeviceId = localDeviceId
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
                        Text(
                            stringResource(R.string.devices_export_private, peer.deviceName),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = privAllowed,
                            onCheckedChange = { enable ->
                                if (enable) {
                                    permissionStore.grantDataEgress(
                                        peerDeviceId = peer.deviceId,
                                        appId = localApp.appId,
                                        classification = DataClassification.PRIVATE_CONTENT,
                                        peerCertSha256 = peer.certSha256,
                                        targetAppScopeKey = localApp.identity.grantScopeKey,
                                        targetDeviceId = localDeviceId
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
                    Text(stringResource(R.string.devices_btn_unpair))
                }
            }
        }
    }
}
