package com.paos.phoneagent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.ModelRoutingMode
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PhoneGateway
import com.paos.memory.MemoryLifecycleManager
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceTrustStore
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.R
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelStatusSnapshot
import com.paos.phoneagent.memory.RoomMemoryRepository
import com.paos.phoneagent.proactive.ProactiveTaskEngine
import com.paos.phoneagent.security.AutonomousGrantLedger
import com.paos.phoneagent.security.GrantOrigin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Unified Permission Center (Phase 3.8 Section 9.2).
 *
 * Strictly aggregates viewing and real revocation across all 6 independent security domains:
 * 1. Model Routing & Cloud Access Policy
 * 2. APP Local Tool Permissions (PhoneGateway.permissionStore)
 * 3. APP Cloud Data Egress Permissions (CloudEgressStore)
 * 4. Long-Term Memory Cloud Grants (MemoryLifecycleManager / RoomMemoryRepository)
 * 5. Proactive Scheduled Task Authorizations (ProactiveTaskEngine)
 * 6. Remote Device Permissions & Invalidated Legacy Grant Cleanup (DeviceTrustStore / DevicePermissionStore)
 *
 * NEVER merges separate permissions into a single broad switch; every revocation mutates
 * the real underlying security store immediately.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UnifiedPermissionCenterScreen(
    gateway: PhoneGateway,
    apps: List<DiscoveredApp>,
    cloudEgressStore: CloudEgressStore,
    memoryRepository: RoomMemoryRepository,
    memoryManager: MemoryLifecycleManager,
    proactiveTaskEngine: ProactiveTaskEngine,
    trustStore: DeviceTrustStore,
    devicePermissionStore: DevicePermissionStore,
    localModelManager: LocalModelManager,
    localModelStatus: LocalModelStatusSnapshot,
    modelRoutingPolicy: DefaultModelRoutingPolicy,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val paosApp = context.applicationContext as? PhoneAgentApplication
    val scope = rememberCoroutineScope()
    val ledgerState = paosApp?.autonomousGrantLedger?.state?.collectAsState()?.value
    val localGrants by gateway.permissionStore.grants.collectAsState()
    val egressGrants by cloudEgressStore.grants.collectAsState()
    val memoryGrants by memoryRepository.observeAllGrants().collectAsState(initial = emptyList())
    val memoryEntries by memoryRepository.observeAllEntries().collectAsState(initial = emptyList())
    val scheduledTasks by proactiveTaskEngine.tasks.collectAsState(initial = emptyList())
    val peers by trustStore.peers.collectAsState()
    val remotePermState by devicePermissionStore.snapshot.collectAsState()
    val policySnapshot by modelRoutingPolicy.snapshot.collectAsState()

    val legacyInvalidGrantCount = devicePermissionStore.countInvalidatedLegacyGrants()

    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("screen_permission_center"),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_perm_center_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_close))
                    }
                },
                title = {
                    Text(
                        stringResource(R.string.perm_center_title),
                        fontWeight = FontWeight.Bold
                    )
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .testTag("list_permission_center"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(Modifier.height(4.dp)) }

            item {
                Surface(
                    color = paosInfoContainerColor(),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Security, contentDescription = null, tint = paosInfoContentColor())
                        Text(
                            text = stringResource(R.string.perm_center_isolation_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = paosInfoContentColor()
                        )
                    }
                }
            }

            // 1. Model Routing & Cloud Policy
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("card_perm_model_policy"),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.perm_center_section_model), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            text = stringResource(
                                R.string.perm_center_model_status,
                                LocalizedStatusFormatter.routingModeLabel(localModelStatus.config.routingMode),
                                stringResource(if (localModelStatus.config.allowCloudFallbackInLocalFirst) R.string.state_on else R.string.state_off),
                                policySnapshot.revision,
                                policySnapshot.credentialRevision
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (localModelStatus.config.routingMode != ModelRoutingMode.LOCAL) {
                            OutlinedButton(
                                onClick = { localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL) },
                                modifier = Modifier.testTag("btn_perm_center_force_local")
                            ) {
                                Text(stringResource(R.string.perm_center_btn_switch_strict_local))
                            }
                        }
                    }
                }
            }

            // 2. APP Local Tool Permissions
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("card_perm_local_tools"),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.perm_center_section_app_tools), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        val grantedEntries = apps.mapNotNull { app ->
                            val perms = localGrants[app.identity.grantScopeKey].orEmpty().sorted()
                            if (perms.isEmpty()) null else app to perms
                        }
                        if (grantedEntries.isEmpty()) {
                            Text(
                                stringResource(R.string.perm_center_none_granted),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            grantedEntries.forEach { (app, perms) ->
                                val simpleMode = LocalSimpleMode.current
                                Text(app.appName, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                perms.forEach { perm ->
                                    val origin = ledgerState?.appPermOrigins?.get(
                                        AutonomousGrantLedger.appPermKey(app.identity.grantScopeKey, perm)
                                    )
                                    val originTag = when (origin) {
                                        GrantOrigin.AUTONOMOUS_GRANTED -> stringResource(R.string.authority_origin_autonomous)
                                        GrantOrigin.LEGACY_UNVERIFIED -> stringResource(R.string.authority_origin_legacy)
                                        else -> stringResource(R.string.authority_origin_user)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "${FriendlyLabels.permissionLabel(perm, simpleMode)} · $originTag",
                                            fontFamily = if (simpleMode) FontFamily.Default else FontFamily.Monospace,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.weight(1f)
                                        )
                                        TextButton(
                                            onClick = {
                                                if (paosApp != null) {
                                                    paosApp.userSetLocalAppPermission(app.identity, perm, false)
                                                } else {
                                                    gateway.permissionStore.revoke(app.identity, perm)
                                                }
                                            },
                                            modifier = Modifier.testTag("btn_perm_center_revoke_local_${app.appId}_$perm")
                                        ) {
                                            Text(stringResource(R.string.perm_center_btn_revoke), color = paosDangerContentColor())
                                        }
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }

            // 3. APP Cloud Data Egress Permissions
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("card_perm_cloud_egress"),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(stringResource(R.string.perm_center_section_cloud_egress), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            if (egressGrants.isNotEmpty()) {
                                TextButton(
                                    onClick = {
                                        if (paosApp != null) paosApp.userRevokeAllCloudEgress()
                                        else cloudEgressStore.revokeAll()
                                    },
                                    modifier = Modifier.testTag("btn_perm_center_revoke_all_egress")
                                ) {
                                    Text(stringResource(R.string.apps_btn_revoke_all), color = paosDangerContentColor())
                                }
                            }
                        }
                        if (egressGrants.isEmpty()) {
                            Text(
                                stringResource(R.string.perm_center_none_granted),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            egressGrants.sorted().forEach { rawKey ->
                                val parts = rawKey.split("|")
                                val appDisplay = parts.getOrNull(3) ?: rawKey
                                val scopeDisplay = parts.lastOrNull() ?: ""
                                Text(
                                    text = "• $appDisplay → $scopeDisplay",
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }

            // 4. Memory Cloud Permissions
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("card_perm_memory_cloud"),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.perm_center_section_memory_cloud), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        val activeGrants = memoryGrants.filter { it.enabled }
                        if (activeGrants.isEmpty()) {
                            Text(
                                stringResource(R.string.perm_center_none_granted),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            activeGrants.forEach { grant ->
                                val entrySubject = memoryEntries.firstOrNull { it.memoryId == grant.memoryId }?.subject ?: grant.memoryId
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(entrySubject, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${grant.scope.name} · rev=${grant.memoryRevision}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                if (paosApp != null) {
                                                    paosApp.userSetMemoryCloudAccess(grant.memoryId, grant.providerFingerprint, false)
                                                } else {
                                                    memoryManager.revokeForegroundGrant(grant.memoryId, grant.providerFingerprint)
                                                }
                                            }
                                        },
                                        modifier = Modifier.testTag("btn_perm_center_revoke_memory_${grant.memoryId}")
                                    ) {
                                        Text(stringResource(R.string.perm_center_btn_revoke), color = paosDangerContentColor())
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. Proactive Task Authorizations
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("card_perm_proactive"),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.perm_center_section_proactive), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        val enabledTasks = scheduledTasks.filter { it.enabled }
                        if (enabledTasks.isEmpty()) {
                            Text(
                                stringResource(R.string.perm_center_no_active_tasks),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            enabledTasks.forEach { task ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(task.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                        Text(
                                            text = "${task.taskType.name} · ${task.authConfig.allowedTools.size} tools · cloudScopes=${task.authConfig.allowedCloudScopes.size}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                proactiveTaskEngine.setTaskEnabled(task.taskId, false)
                                            }
                                        },
                                        modifier = Modifier.testTag("btn_perm_center_pause_task_${task.taskId}")
                                    ) {
                                        Text(stringResource(R.string.perm_center_btn_pause))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 6. Remote Device Permissions & Legacy Grant Cleanup
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("card_perm_remote_devices"),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.perm_center_section_remote), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        if (legacyInvalidGrantCount > 0) {
                            Surface(
                                color = paosWarningContainerColor(),
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = stringResource(R.string.perm_center_legacy_grants_warning, legacyInvalidGrantCount),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = paosWarningContentColor()
                                    )
                                    OutlinedButton(
                                        onClick = { devicePermissionStore.purgeInvalidatedLegacyGrants() },
                                        modifier = Modifier.testTag("btn_purge_legacy_grants")
                                    ) {
                                        Text(stringResource(R.string.perm_center_btn_purge_legacy))
                                    }
                                }
                            }
                        }
                        if (peers.isEmpty()) {
                            Text(
                                stringResource(R.string.perm_center_no_paired_devices),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            peers.forEach { peer ->
                                val v2ToolCount = remotePermState.boundToolGrants.count {
                                    it.peerDeviceId == peer.deviceId && it.grantSchemaVersion >= 2
                                }
                                val v2EgressCount = remotePermState.boundEgressGrants.count {
                                    it.peerDeviceId == peer.deviceId && it.grantSchemaVersion >= 2
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(peer.deviceName, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            stringResource(R.string.perm_center_remote_counts, v2ToolCount, v2EgressCount),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(
                                        onClick = { devicePermissionStore.revokeAllForDevice(peer.deviceId) },
                                        modifier = Modifier.testTag("btn_perm_center_revoke_remote_${peer.deviceId}")
                                    ) {
                                        Text(stringResource(R.string.perm_center_btn_revoke), color = paosDangerContentColor())
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}
