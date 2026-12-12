package com.paos.phoneagent.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressStore
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.CallHistoryEntry
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.RejectedEndpoint
import com.paos.gateway.TrustedAppIdentity
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.R
import com.paos.phoneagent.security.ModelConfigState
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val schemaPrettyJson = Json { prettyPrint = true }

@Composable
private fun DynamicAppIcon(packageName: String, modifier: Modifier = Modifier.size(36.dp)) {
    val context = LocalContext.current
    val bitmap = remember(packageName) {
        runCatching {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            drawableToBitmap(drawable, 96)
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = modifier
        )
    } else {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = modifier
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Default.Apps,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
    if (drawable is BitmapDrawable && drawable.bitmap != null) {
        return drawable.bitmap
    }
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, canvas.width, canvas.height)
    drawable.draw(canvas)
    return bmp
}

/**
 * Extensible APP Center (Phase 3.8 Section 6).
 * Dynamically renders ALL discovered AAP apps without hardcoding a fixed 3-app list,
 * while preserving inline permission switches for backward E2E test compatibility and
 * providing a dedicated APP Detail view.
 */
@Composable
fun AppsCenterTab(
    apps: List<DiscoveredApp>,
    rejected: List<RejectedEndpoint>,
    grants: Map<String, Set<String>>,
    egressGrants: Set<String>,
    callHistory: List<CallHistoryEntry>,
    modelState: ModelConfigState,
    cloudEgressStore: CloudEgressStore,
    onRescan: () -> Unit,
    onToggleLocalPerm: (identity: TrustedAppIdentity, permission: String, enabled: Boolean) -> Unit,
    onRevokeAllLocalPerms: (identity: TrustedAppIdentity) -> Unit,
    onOpenAppDetail: (appId: String) -> Unit
) {
    val context = LocalContext.current
    val simpleMode = LocalSimpleMode.current
    val providerCfg = modelState.config
    val providerFp = providerCfg?.computeFingerprint()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen_apps"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        // Summary Header Card
        item {
            val connectedCount = apps.count { it.status == AppConnectionStatus.CONNECTED }
            val totalTools = apps.filter { it.status == AppConnectionStatus.CONNECTED }.sumOf { it.tools.size }
            Card(
                modifier = Modifier.fillMaxWidth().testTag("card_apps_overview"),
                colors = CardDefaults.cardColors(containerColor = paosInfoContainerColor())
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (simpleMode) {
                                stringResource(R.string.apps_simple_overview_title, connectedCount)
                            } else {
                                stringResource(R.string.apps_center_overview_title, connectedCount, totalTools)
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = paosInfoContentColor()
                        )
                        Text(
                            text = stringResource(
                                if (simpleMode) R.string.apps_simple_overview_hint else R.string.apps_center_overview_hint
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = paosInfoContentColor().copy(alpha = 0.85f)
                        )
                    }
                    TextButton(onClick = onRescan) {
                        Text(stringResource(R.string.apps_btn_rescan))
                    }
                }
            }
        }

        if (apps.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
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
                AppConnectionStatus.CONNECTED -> paosSuccessContentColor()
                AppConnectionStatus.DISCONNECTED -> paosWarningContentColor()
                else -> paosDangerContentColor()
            }
            val readCount = app.tools.count { it.sideEffect == SideEffect.READ_ONLY }
            val writeCount = app.tools.size - readCount
            val authSummaryRes = when {
                app.allRequiredPermissions.isEmpty() -> R.string.apps_auth_none_needed
                appGrants.size >= app.allRequiredPermissions.size -> R.string.apps_auth_full
                appGrants.isNotEmpty() -> R.string.apps_auth_partial
                else -> R.string.apps_auth_none
            }
            val recentAppCalls = remember(callHistory, app.appId) {
                callHistory.count { it.appId == app.appId }
            }
            var expanded by rememberSaveable(app.identity.grantScopeKey) { mutableStateOf(false) }

            Card(
                modifier = Modifier.fillMaxWidth().testTag("card_app_${app.appId}"),
                colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expanded = !expanded }
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                            .testTag("header_app_${app.appId}"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            DynamicAppIcon(app.packageName)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.appName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                if (!simpleMode) {
                                    Text(
                                        "${app.appId} • v${app.appVersion} • ${app.identity.deviceId}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    text = if (simpleMode) {
                                        stringResource(
                                            R.string.apps_simple_card_summary,
                                            stringResource(authSummaryRes),
                                            appGrants.size,
                                            app.allRequiredPermissions.size
                                        )
                                    } else {
                                        stringResource(
                                            R.string.apps_card_meta_summary,
                                            readCount,
                                            writeCount,
                                            stringResource(authSummaryRes),
                                            recentAppCalls
                                        )
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .background(statusColor.copy(alpha = 0.14f), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    LocalizedStatusFormatter.appStatusLabel(app.status),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = statusColor
                                )
                            }
                            Icon(
                                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = stringResource(
                                    if (expanded) R.string.cd_collapse_section else R.string.cd_expand_section
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (expanded) {
                        HorizontalDivider()
                        Column(modifier = Modifier.padding(16.dp)) {
                            // Action row: Open APP + APP Details
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { onOpenAppDetail(app.appId) },
                                    modifier = Modifier.weight(1f).testTag("btn_app_detail_${app.appId}")
                                ) {
                                    Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.apps_btn_details))
                                }
                                OutlinedButton(
                                    onClick = {
                                        val launchIntent = context.packageManager.getLaunchIntentForPackage(app.packageName)
                                        if (launchIntent != null) {
                                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(launchIntent)
                                        }
                                    },
                                    modifier = Modifier.weight(1f).testTag("btn_open_app_${app.appId}")
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.apps_btn_open_app))
                                }
                            }

                            if (app.status == AppConnectionStatus.IDENTITY_CONFLICT) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.apps_blocked_prefix, app.statusDetail),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = paosDangerContentColor()
                                )
                            } else if (app.status == AppConnectionStatus.CONNECTED) {
                                if (!simpleMode) {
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
                                }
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
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = FriendlyLabels.permissionLabel(perm, simpleMode),
                                                fontFamily = if (simpleMode) FontFamily.Default else FontFamily.Monospace,
                                                fontWeight = FontWeight.Medium
                                            )
                                            Text(
                                                text = stringResource(if (checked) R.string.apps_perm_granted else R.string.apps_perm_denied),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (checked) paosSuccessContentColor() else paosDangerContentColor()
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
                                    text = when {
                                        simpleMode -> stringResource(R.string.apps_simple_cloud_title)
                                        providerCfg != null -> stringResource(
                                            R.string.apps_cloud_egress_title,
                                            providerCfg.providerName,
                                            providerCfg.hostLabel()
                                        )
                                        else -> stringResource(R.string.apps_cloud_egress_unconfigured)
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = stringResource(
                                        if (simpleMode) R.string.apps_simple_cloud_hint else R.string.apps_cloud_egress_hint
                                    ),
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
                                                val paosApp = context.applicationContext as? PhoneAgentApplication
                                                if (paosApp != null) {
                                                    paosApp.userSetCloudEgress(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.APP_SUMMARY, enabled)
                                                } else if (enabled) {
                                                    cloudEgressStore.grant(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.APP_SUMMARY)
                                                } else {
                                                    cloudEgressStore.revoke(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.APP_SUMMARY)
                                                }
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
                                                val paosApp = context.applicationContext as? PhoneAgentApplication
                                                if (paosApp != null) {
                                                    paosApp.userSetCloudEgress(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT, enabled)
                                                } else if (enabled) {
                                                    cloudEgressStore.grant(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                                } else {
                                                    cloudEgressStore.revoke(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                                }
                                            },
                                            modifier = Modifier.testTag("switch_egress_${app.appId}_content")
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (rejected.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = paosDangerContainerColor())
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            stringResource(R.string.apps_untrusted_title, rejected.size),
                            fontWeight = FontWeight.SemiBold,
                            color = paosDangerContentColor()
                        )
                        rejected.forEach { rej ->
                            Text(
                                "• ${rej.packageName}: ${rej.reason}",
                                style = MaterialTheme.typography.bodySmall,
                                color = paosDangerContentColor()
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

/**
 * Dedicated APP Detail Screen (Phase 3.8 Section 6.2):
 * Overview, Open APP, Read-Only vs Write capabilities with expandable raw JSON Schema,
 * permission controls, cloud egress, per-APP recent call history, and connection diagnostics.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppDetailScreen(
    app: DiscoveredApp,
    appGrants: Set<String>,
    egressGrants: Set<String>,
    recentCalls: List<CallHistoryEntry>,
    modelState: ModelConfigState,
    cloudEgressStore: CloudEgressStore,
    onRescan: () -> Unit,
    onToggleLocalPerm: (identity: TrustedAppIdentity, permission: String, enabled: Boolean) -> Unit,
    onRevokeAllLocalPerms: (identity: TrustedAppIdentity) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val simpleMode = LocalSimpleMode.current
    val readTools = remember(app.tools) { app.tools.filter { it.sideEffect == SideEffect.READ_ONLY } }
    val writeTools = remember(app.tools) { app.tools.filter { it.sideEffect != SideEffect.READ_ONLY } }
    val providerCfg = modelState.config
    val providerFp = providerCfg?.computeFingerprint()

    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("screen_app_detail"),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_app_detail_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_close))
                    }
                },
                title = { Text(app.appName, fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = onRescan, modifier = Modifier.testTag("btn_app_detail_rescan")) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.cd_rescan_apps))
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .testTag("list_app_detail"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(Modifier.height(4.dp)) }

            // 1. Overview & Open APP
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            DynamicAppIcon(app.packageName, modifier = Modifier.size(44.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.appName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                if (!simpleMode) {
                                    Text(
                                        "${app.appId} • v${app.appVersion}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        app.packageName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        if (!simpleMode) {
                            Text(
                                text = stringResource(
                                    R.string.app_detail_diagnostics_line,
                                    LocalizedStatusFormatter.appStatusLabel(app.status),
                                    app.identity.deviceId,
                                    app.instanceGeneration?.take(12) ?: "—"
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(
                            onClick = {
                                val launchIntent = context.packageManager.getLaunchIntentForPackage(app.packageName)
                                if (launchIntent != null) {
                                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    context.startActivity(launchIntent)
                                }
                            },
                            modifier = Modifier.fillMaxWidth().testTag("btn_detail_open_app")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.apps_btn_open_app))
                        }
                    }
                }
            }

            // 2. Read-Only Capabilities
            item {
                CapabilityGroupCard(
                    title = stringResource(R.string.app_detail_read_tools_title, readTools.size),
                    tools = readTools,
                    headerTestTag = "header_detail_read_tools"
                )
            }

            // 3. Write / Destructive Capabilities
            item {
                CapabilityGroupCard(
                    title = stringResource(R.string.app_detail_write_tools_title, writeTools.size),
                    tools = writeTools,
                    headerTestTag = "header_detail_write_tools"
                )
            }

            // 4. Local Permissions & Cloud Egress
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.apps_local_perms_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            if (appGrants.isNotEmpty()) {
                                TextButton(onClick = { onRevokeAllLocalPerms(app.identity) }) {
                                    Text(stringResource(R.string.apps_btn_revoke_all))
                                }
                            }
                        }
                        app.allRequiredPermissions.forEach { perm ->
                            val checked = perm in appGrants
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = FriendlyLabels.permissionLabel(perm, simpleMode),
                                    fontFamily = if (simpleMode) FontFamily.Default else FontFamily.Monospace,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = checked,
                                    onCheckedChange = { onToggleLocalPerm(app.identity, perm, it) }
                                )
                            }
                        }
                        if (providerFp != null) {
                            HorizontalDivider()
                            val summaryKey = "${app.identity.grantScopeKey}|$providerFp|${CloudEgressDataScope.APP_SUMMARY.id}"
                            val contentKey = "${app.identity.grantScopeKey}|$providerFp|${CloudEgressDataScope.PRIVATE_CONTENT.id}"
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(stringResource(R.string.apps_cloud_allow_summary), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                Switch(
                                    checked = summaryKey in egressGrants,
                                    onCheckedChange = { enabled ->
                                        val paosApp = context.applicationContext as? PhoneAgentApplication
                                        if (paosApp != null) {
                                            paosApp.userSetCloudEgress(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.APP_SUMMARY, enabled)
                                        } else if (enabled) {
                                            cloudEgressStore.grant(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.APP_SUMMARY)
                                        } else {
                                            cloudEgressStore.revoke(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.APP_SUMMARY)
                                        }
                                    }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(stringResource(R.string.apps_cloud_allow_private), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                Switch(
                                    checked = contentKey in egressGrants,
                                    onCheckedChange = { enabled ->
                                        val paosApp = context.applicationContext as? PhoneAgentApplication
                                        if (paosApp != null) {
                                            paosApp.userSetCloudEgress(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT, enabled)
                                        } else if (enabled) {
                                            cloudEgressStore.grant(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                        } else {
                                            cloudEgressStore.revoke(app.identity.grantScopeKey, providerFp, CloudEgressDataScope.PRIVATE_CONTENT)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // 5. Recent Call History (Privacy-Safe)
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("card_app_detail_history"),
                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.app_detail_recent_calls_title, recentCalls.size),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        if (recentCalls.isEmpty()) {
                            Text(
                                stringResource(R.string.app_detail_recent_calls_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            recentCalls.take(10).forEach { entry ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = FriendlyLabels.toolLabel(entry.toolName, simpleMode),
                                            fontFamily = if (simpleMode) FontFamily.Default else FontFamily.Monospace,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            if (simpleMode) {
                                                com.paos.locale.AppLocaleManager.formatIsoTimestamp(entry.timestampIso, context)
                                            } else {
                                                "${com.paos.locale.AppLocaleManager.formatIsoTimestamp(entry.timestampIso, context)} · ${entry.durationMs}ms"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = if (entry.success) stringResource(R.string.state_pass) else (entry.errorType ?: stringResource(R.string.state_fail)),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (entry.success) paosSuccessContentColor() else paosDangerContentColor()
                                    )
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
private fun CapabilityGroupCard(
    title: String,
    tools: List<ToolDescriptor>,
    headerTestTag: String? = null
) {
    val simpleMode = LocalSimpleMode.current
    CollapsibleSectionCard(title = title, defaultExpanded = false, headerTestTag = headerTestTag) {
        if (tools.isEmpty()) {
            Text(
                stringResource(R.string.app_detail_tools_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            tools.forEach { tool ->
                var showSchema by remember(tool.name) { mutableStateOf(false) }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = FriendlyLabels.toolLabel(tool.name, simpleMode),
                                fontFamily = if (simpleMode) FontFamily.Default else FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (!simpleMode) {
                                Text(
                                    tool.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "${LocalizedStatusFormatter.sideEffectLabel(tool.sideEffect)} · ${LocalizedStatusFormatter.dataClassificationLabel(tool.outputDataClassification ?: DataClassification.PRIVATE_CONTENT)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else {
                                Text(
                                    text = LocalizedStatusFormatter.sideEffectLabel(tool.sideEffect),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        if (!simpleMode) {
                            IconButton(
                                onClick = { showSchema = !showSchema },
                                modifier = Modifier.testTag("btn_toggle_schema_${tool.name}")
                            ) {
                                Icon(
                                    imageVector = if (showSchema) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = stringResource(R.string.app_detail_toggle_schema)
                                )
                            }
                        }
                    }
                    if (!simpleMode && showSchema) {
                        val prettyIn = remember(tool.inputSchema) {
                            schemaPrettyJson.encodeToString(JsonObject.serializer(), tool.inputSchema)
                        }
                        Surface(
                            color = paosSubtleContainerColor(),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = prettyIn,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }
                }
                HorizontalDivider()
            }
        }
    }
}
