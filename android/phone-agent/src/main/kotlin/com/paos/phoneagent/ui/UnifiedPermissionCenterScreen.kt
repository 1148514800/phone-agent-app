package com.paos.phoneagent.ui

import com.paos.locale.paosEnter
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
import androidx.compose.material.icons.filled.Security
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryGrantScope
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceTrustStore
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
 * Revocations of local, cloud and foreground memory grants go through the application
 * coordinator. Keep an unverified backing record visible for revocation, not as a grant.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UnifiedPermissionCenterScreen(
    memoryEntries: List<MemoryEntry>,
    gateway: PhoneGateway,
    apps: List<DiscoveredApp>,
    cloudEgressStore: CloudEgressStore,
    memoryRepository: RoomMemoryRepository,
    proactiveTaskEngine: ProactiveTaskEngine,
    trustStore: DeviceTrustStore,
    devicePermissionStore: DevicePermissionStore,
    localModelManager: LocalModelManager,
    localModelStatus: LocalModelStatusSnapshot,
    modelRoutingPolicy: DefaultModelRoutingPolicy,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val permissions = LocalPermissions.current
    val ledgerState = permissions.state
    val localGrants by gateway.permissionStore.grants.collectAsState()
    val egressGrants by cloudEgressStore.grants.collectAsState()
    val memoryGrants by remember(memoryRepository) { memoryRepository.observeAllGrants() }
        .collectAsState(initial = emptyList())
    val scheduledTasks by proactiveTaskEngine.tasks.collectAsState(initial = emptyList())
    val peers by trustStore.peers.collectAsState()
    val remotePermState by devicePermissionStore.snapshot.collectAsState()
    val policySnapshot by modelRoutingPolicy.snapshot.collectAsState()

    val legacyInvalidGrantCount = devicePermissionStore.countInvalidatedLegacyGrants()
    val emptyLabel = if (permissions.ready) R.string.perm_center_none_granted else R.string.perm_unverified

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

            if (ledgerState.legacyMigrationNoticePending || ledgerState.explicitOnly) {
                item {
                    Text(
                        if (ledgerState.explicitOnly) stringResource(R.string.authority_recovery_banner)
                        else stringResource(R.string.authority_legacy_migration_banner, ledgerState.legacyUnverifiedCount),
                        color = paosWarningContentColor(), style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("banner_perm_center_legacy")
                    )
                }
            }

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
                                stringResource(emptyLabel),
                                modifier = Modifier.paosEnter(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            grantedEntries.forEach { (app, perms) ->
                                val simpleMode = LocalSimpleMode.current
                                Text(app.appName, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                perms.forEach { perm ->
                                    val origin = ledgerState.appPermOrigins[
                                        AutonomousGrantLedger.appPermKey(app.identity.grantScopeKey, perm)
                                    ]
                                    val originTag = grantLabel(origin, permissions.localAllowed(app.identity, perm))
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
                                            enabled = permissions.idle,
                                            onClick = {
                                                permissions.actions.change(false) {
                                                    userSetLocalAppPermission(app.identity, perm, false)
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
                            Text(stringResource(R.string.perm_center_section_cloud_egress), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            TextButton(
                                enabled = permissions.idle,
                                onClick = { permissions.actions.change(false) { userRevokeAllCloudEgress() } },
                                modifier = Modifier.testTag("btn_perm_center_revoke_all_egress")
                            ) {
                                Text(stringResource(R.string.apps_btn_revoke_all), color = paosDangerContentColor())
                            }
                        }
                        if (egressGrants.isEmpty()) {
                            Text(
                                stringResource(emptyLabel),
                                modifier = Modifier.paosEnter(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            val keys = egressGrants.sorted().mapNotNull { AutonomousGrantLedger.parseCloudEgressKey(it) }
                            if (keys.size != egressGrants.size) Text(stringResource(R.string.perm_unverified))
                            keys.groupBy { it.appGrantScopeKey }.forEach { (scopeKey, grants) ->
                                val identity = AutonomousGrantLedger.parseIdentity(scopeKey)
                                val appName = apps.firstOrNull { it.identity.grantScopeKey == scopeKey }?.appName
                                    ?: identity?.let { "${it.appId} · ${it.deviceId}" } ?: stringResource(R.string.perm_unverified)
                                Text(appName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                grants.forEach { key ->
                                    val active = permissions.cloudAllowed(egressGrants, scopeKey, key.providerFingerprint, key.dataScope)
                                    val origin = grantLabel(ledgerState.cloudEgressOrigins[key.storageKey], active)
                                    Text(
                                        "${LocalizedStatusFormatter.cloudScopeLabel(key.dataScope)} · ${key.providerFingerprint.take(10)} · $origin",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                if (identity != null) {
                                    TextButton(
                                        enabled = permissions.idle,
                                        onClick = { permissions.actions.change(false) { userRevokeCloudEgressForApp(scopeKey) } },
                                        modifier = Modifier.testTag("btn_perm_center_revoke_egress_${identity.appId}")
                                    ) { Text(stringResource(R.string.perm_revoke_app_cloud)) }
                                }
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
                        val foreground = memoryGrants.filter { it.enabled && it.scope == MemoryGrantScope.FOREGROUND_CLOUD }
                        if (foreground.isEmpty()) {
                            Text(
                                stringResource(emptyLabel),
                                modifier = Modifier.paosEnter(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            foreground.forEach { grant ->
                                val entry = memoryEntries.firstOrNull { it.memoryId == grant.memoryId }
                                val active = entry != null && entry.isActiveAt(System.currentTimeMillis()) &&
                                    entry.revision == grant.memoryRevision && permissions.memoryAllowed(grant)
                                val key = AutonomousGrantLedger.memoryCloudKey(grant.memoryId, grant.providerFingerprint)
                                val origin = grantLabel(ledgerState.memoryCloudOrigins[key], active)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(entry?.subject ?: grant.memoryId, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${stringResource(R.string.memory_detail_revision, grant.memoryRevision)} · ${grant.providerFingerprint.take(10)} · $origin",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(
                                        enabled = permissions.idle,
                                        onClick = {
                                            permissions.actions.change(false) {
                                                userSetMemoryCloudAccess(grant.memoryId, grant.providerFingerprint, false)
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
                                modifier = Modifier.paosEnter(),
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

@Composable
private fun grantLabel(origin: GrantOrigin?, active: Boolean) = stringResource(
    when {
        origin == GrantOrigin.LEGACY_UNVERIFIED -> R.string.authority_origin_legacy
        !active || origin == null -> R.string.perm_unverified
        origin == GrantOrigin.AUTONOMOUS_GRANTED -> R.string.authority_origin_autonomous
        else -> R.string.authority_origin_user
    }
)
