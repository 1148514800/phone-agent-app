package com.paos.phoneagent.ui

import com.paos.locale.paosPage
import com.paos.locale.paosPress
import com.paos.locale.PaosMotion
import androidx.compose.ui.draw.clipToBounds
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.agent.core.ModelRoutingMode
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguageSelectorRadioGroup
import com.paos.phoneagent.R
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelStatusSnapshot
import com.paos.phoneagent.security.ModelConfigState
import com.paos.phoneagent.service.PhoneNetworkForegroundService

/**
 * Concise, skippable 5-step first-launch onboarding wizard (Phase 3.8 Section 10).
 *
 * Security invariants:
 * - Never forces local model download or cloud API key entry.
 * - Never expands default APP, cloud egress, memory, or remote device permissions.
 * - Always skippable from any step directly into Chat Home.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    apps: List<DiscoveredApp>,
    isScanning: Boolean,
    modelState: ModelConfigState,
    localModelManager: LocalModelManager,
    localModelStatus: LocalModelStatusSnapshot,
    onRescanApps: () -> Unit,
    onFinishToChat: () -> Unit,
    onFinishToModelSettings: () -> Unit
) {
    val context = LocalContext.current
    var step by rememberSaveable { mutableIntStateOf(0) }
    var currentLanguage by remember { mutableStateOf(AppLocaleManager.currentOption()) }
    var selectedModeChoice by rememberSaveable { mutableStateOf("SKIP") }
    val totalSteps = 5
    BackHandler(enabled = step > 0) { step-- }

    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("screen_onboarding"),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.onboarding_title, step + 1, totalSteps),
                        fontWeight = FontWeight.SemiBold
                    )
                },
                actions = {
                    TextButton(
                        onClick = onFinishToChat,
                        modifier = Modifier.testTag("btn_onboarding_skip")
                    ) {
                        Text(stringResource(R.string.onboarding_btn_skip))
                    }
                }
            )
        }
    ) { innerPadding ->
        val stepScroll = key(step) { rememberScrollState() }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            val progress = PaosMotion.progress((step + 1).toFloat() / totalSteps)
            LinearProgressIndicator(progress = { progress.value }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(14.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clipToBounds()
                    .paosPage(step)
                    .verticalScroll(stepScroll),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                when (step) {
                    0 -> {
                        OnboardingStepHeader(
                            icon = { Icon(Icons.Default.Language, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                            title = stringResource(R.string.onboarding_step1_title),
                            subtitle = stringResource(R.string.onboarding_step1_desc)
                        )
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                LanguageSelectorRadioGroup(
                                    selected = currentLanguage,
                                    onSelect = { opt ->
                                        currentLanguage = opt
                                        AppLocaleManager.applyOption(opt)
                                        PhoneNetworkForegroundService.refreshNotificationIfRunning(context)
                                    }
                                )
                            }
                        }
                    }

                    1 -> {
                        OnboardingStepHeader(
                            icon = { Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                            title = stringResource(R.string.onboarding_step2_title),
                            subtitle = stringResource(R.string.onboarding_step2_desc)
                        )
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                        ) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    stringResource(R.string.onboarding_feature_apps),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    stringResource(R.string.onboarding_feature_hybrid),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    stringResource(R.string.onboarding_feature_security),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                        Surface(
                            color = paosInfoContainerColor(),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.onboarding_default_deny_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = paosInfoContentColor(),
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    2 -> {
                        OnboardingStepHeader(
                            icon = { Icon(Icons.Default.Apps, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                            title = stringResource(R.string.onboarding_step3_title),
                            subtitle = stringResource(R.string.onboarding_step3_desc)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            OutlinedButton(
                                onClick = onRescanApps,
                                enabled = !isScanning,
                                modifier = Modifier.testTag("btn_onboarding_rescan")
                            ) {
                                if (isScanning) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.size(6.dp))
                                Text(stringResource(R.string.apps_btn_rescan))
                            }
                        }
                        if (apps.isEmpty()) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                            ) {
                                Text(
                                    text = stringResource(R.string.onboarding_apps_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        } else {
                            apps.forEach { discovered ->
                                Card(
                                    modifier = Modifier.fillMaxWidth().testTag("onboarding_app_${discovered.appId}"),
                                    colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(discovered.appName, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                "${discovered.appId} · v${discovered.appVersion} · ${discovered.tools.size} tools",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(
                                            text = LocalizedStatusFormatter.appStatusLabel(discovered.status),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (discovered.status == AppConnectionStatus.CONNECTED) {
                                                paosSuccessContentColor()
                                            } else {
                                                paosWarningContentColor()
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    3 -> {
                        OnboardingStepHeader(
                            icon = { Icon(Icons.Default.Tune, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                            title = stringResource(R.string.onboarding_step4_title),
                            subtitle = stringResource(R.string.onboarding_step4_desc)
                        )
                        val choices = listOf(
                            Triple("SKIP", R.string.onboarding_mode_skip_title, R.string.onboarding_mode_skip_desc),
                            Triple("CLOUD", R.string.routing_mode_cloud, R.string.routing_mode_cloud_desc),
                            Triple("LOCAL", R.string.routing_mode_local, R.string.routing_mode_local_desc)
                        )
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                choices.forEach { (key, titleRes, descRes) ->
                                    val selectChoice = {
                                        selectedModeChoice = key
                                        when (key) {
                                            "CLOUD" -> localModelManager.updateRoutingMode(ModelRoutingMode.CLOUD)
                                            "LOCAL" -> localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .paosPress().clickable { selectChoice() }
                                            .testTag("onboarding_mode_$key"),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        RadioButton(
                                            selected = selectedModeChoice == key,
                                            onClick = selectChoice
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(stringResource(titleRes), fontWeight = FontWeight.SemiBold)
                                            Text(
                                                stringResource(descRes),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        OnboardingStepHeader(
                            icon = { Icon(Icons.Default.CheckCircle, contentDescription = null, tint = paosSuccessContentColor()) },
                            title = stringResource(R.string.onboarding_step5_title),
                            subtitle = stringResource(R.string.onboarding_step5_desc)
                        )
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
                        ) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                val connectedCount = apps.count { it.status == AppConnectionStatus.CONNECTED }
                                Text(
                                    stringResource(R.string.onboarding_summary_apps, connectedCount),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    stringResource(
                                        R.string.onboarding_summary_mode,
                                        LocalizedStatusFormatter.routingModeLabel(localModelStatus.config.routingMode)
                                    ),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    text = when {
                                        localModelStatus.isInstalled && modelState.isReady ->
                                            stringResource(R.string.onboarding_summary_models_both)
                                        localModelStatus.isInstalled ->
                                            stringResource(R.string.onboarding_summary_model_local)
                                        modelState.isReady ->
                                            stringResource(R.string.onboarding_summary_model_cloud)
                                        else ->
                                            stringResource(R.string.onboarding_summary_model_later)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (selectedModeChoice != "SKIP") {
                            OutlinedButton(
                                onClick = onFinishToModelSettings,
                                modifier = Modifier.fillMaxWidth().testTag("btn_onboarding_open_model_settings")
                            ) {
                                Text(stringResource(R.string.onboarding_btn_configure_model_now))
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (step > 0) {
                    OutlinedButton(
                        onClick = { step -= 1 },
                        modifier = Modifier.paosPress().testTag("btn_onboarding_back")
                    ) {
                        Text(stringResource(R.string.onboarding_btn_back))
                    }
                } else {
                    Spacer(Modifier.size(1.dp))
                }

                if (step < totalSteps - 1) {
                    Button(
                        onClick = { step += 1 },
                        modifier = Modifier.weight(1f).padding(start = 12.dp).paosPress().testTag("btn_onboarding_next")
                    ) {
                        Text(stringResource(R.string.onboarding_btn_next))
                    }
                } else {
                    Button(
                        onClick = onFinishToChat,
                        modifier = Modifier.weight(1f).padding(start = 12.dp).paosPress().testTag("btn_onboarding_finish")
                    ) {
                        Text(stringResource(R.string.onboarding_btn_enter_chat))
                    }
                }
            }
        }
    }
}

@Composable
private fun OnboardingStepHeader(
    icon: @Composable () -> Unit,
    title: String,
    subtitle: String
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
            Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) { icon() }
        }
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
