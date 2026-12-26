package com.paos.phoneagent.ui

import com.paos.locale.PaosMotion
import com.paos.locale.paosChange
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.agent.core.ModelRoutingMode
import com.paos.phoneagent.R
import com.paos.phoneagent.localmodel.LocalInferenceBackend
import com.paos.phoneagent.localmodel.LocalModelConfig
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.localmodel.LocalModelStatusSnapshot
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun HybridRoutingModeCard(
    currentMode: ModelRoutingMode,
    onSelectMode: (ModelRoutingMode) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag("card_routing_mode"),
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.routing_mode_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.routing_mode_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val options = listOf(
                Triple(ModelRoutingMode.CLOUD, R.string.routing_mode_cloud, R.string.routing_mode_cloud_desc),
                Triple(ModelRoutingMode.LOCAL, R.string.routing_mode_local, R.string.routing_mode_local_desc)
            )
            options.forEach { (mode, titleRes, descRes) ->
                val tag = when (mode) {
                    ModelRoutingMode.CLOUD -> "mode_cloud"
                    ModelRoutingMode.LOCAL -> "mode_local"
                }
                Row(
                    modifier = Modifier.fillMaxWidth().testTag(tag),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RadioButton(
                        selected = currentMode == mode,
                        onClick = { onSelectMode(mode) }
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(titleRes),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(descRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.routing_mode_local_readonly_note),
                style = MaterialTheme.typography.labelSmall,
                color = paosInfoContentColor()
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalModelSettingsCard(
    localModelManager: LocalModelManager,
    status: LocalModelStatusSnapshot
) {
    val scope = rememberCoroutineScope()
    val simpleMode = LocalSimpleMode.current
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    val cfgKey = "${status.config.backend}|${status.config.maxOutputTokens}|${status.config.maxContextTokens}"
    var maxOutputText by rememberSaveable(cfgKey) { mutableStateOf(status.config.maxOutputTokens.toString()) }
    var maxContextText by rememberSaveable(cfgKey) { mutableStateOf(status.config.maxContextTokens.toString()) }
    var selectedBackend by rememberSaveable(cfgKey) { mutableStateOf(status.config.backend) }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val res = localModelManager.importFromUri(uri)
                feedback = res.message
                feedbackIsError = !res.success
            }
        }
    }

    val isBusy = status.state == LocalModelState.IMPORTING ||
        status.state == LocalModelState.LOADING ||
        status.state == LocalModelState.GENERATING

    val stateColor = when (status.state) {
        LocalModelState.READY -> paosSuccessContentColor()
        LocalModelState.GENERATING, LocalModelState.LOADING, LocalModelState.IMPORTING -> paosInfoContentColor()
        LocalModelState.INCOMPATIBLE, LocalModelState.FAILED -> paosDangerContentColor()
        LocalModelState.INSTALLED -> paosSuccessContentColor()
        LocalModelState.NOT_INSTALLED -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = Modifier.fillMaxWidth().testTag("card_local_model"),
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.local_model_card_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.local_model_card_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val meta = status.metadata
            Text(
                text = if (meta != null) {
                    stringResource(R.string.local_model_label_name, meta.displayName)
                } else {
                    stringResource(R.string.local_model_label_none)
                },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("txt_local_model_name")
            )
            if (meta != null) {
                Text(
                    text = stringResource(R.string.local_model_label_size, formatBytesHuman(meta.sizeBytes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!simpleMode) {
                Text(
                    text = stringResource(
                        R.string.local_model_label_backend,
                        status.backendName,
                        status.config.backend.name
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = stringResource(
                    R.string.local_model_label_state,
                    LocalizedStatusFormatter.localModelStateLabel(status.state)
                ),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = stateColor,
                modifier = Modifier.paosChange(status.state).testTag("txt_local_model_state")
            )

            if (status.state == LocalModelState.IMPORTING) {
                val pct = status.importProgressPercent ?: 0
                val progress = PaosMotion.progress(pct / 100f)
                LinearProgressIndicator(
                    progress = { progress.value },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = stringResource(R.string.local_model_importing_progress, pct),
                    style = MaterialTheme.typography.labelSmall,
                    color = paosInfoContentColor()
                )
            } else if (status.state == LocalModelState.LOADING || status.state == LocalModelState.GENERATING) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            val m = status.metrics
            if (!simpleMode && (m.lastLoadDurationMs != null || m.lastTtftMs != null || m.lastMemoryPssMb != null)) {
                val loadStr = m.lastLoadDurationMs?.let { "${it} ms" } ?: "-"
                val ttftStr = m.lastTtftMs?.let { "${it} ms" } ?: "-"
                val speedStr = when {
                    m.lastActualDecodeTokensPerSec != null ->
                        String.format(Locale.US, "%.1f tok/s", m.lastActualDecodeTokensPerSec)
                    m.lastDecodeChunksPerSec != null ->
                        String.format(Locale.US, "%.1f chunks/s", m.lastDecodeChunksPerSec)
                    else -> "-"
                }
                val pssStr = m.lastMemoryPssMb?.let { "${it} MB" } ?: "-"
                Text(
                    text = stringResource(R.string.local_model_metrics_summary, loadStr, ttftStr, speedStr, pssStr),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("txt_local_model_metrics")
                )
            }

            if (status.requiresReload) {
                Text(
                    text = stringResource(
                        R.string.local_model_reload_required,
                        status.loadedBackend?.name ?: "-",
                        status.loadedMaxContextTokens ?: 0,
                        status.config.backend.name,
                        status.config.maxContextTokens
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = paosWarningContentColor(),
                    modifier = Modifier.testTag("txt_local_model_reload_required")
                )
            } else if (status.state == LocalModelState.FAILED) {
                Text(
                    text = stringResource(R.string.local_model_load_failed_retry),
                    style = MaterialTheme.typography.bodySmall,
                    color = paosDangerContentColor(),
                    modifier = Modifier.testTag("txt_local_model_retry_hint")
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                    enabled = !isBusy,
                    modifier = Modifier.testTag("btn_local_import")
                ) {
                    Text(stringResource(R.string.local_model_btn_import))
                }
                if (meta != null && status.state != LocalModelState.READY) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val res = localModelManager.loadModel()
                                feedback = res.message
                                feedbackIsError = !res.success
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier.testTag("btn_local_load")
                    ) {
                        Text(stringResource(R.string.local_model_btn_load))
                    }
                }
                if (status.requiresReload) {
                    Button(
                        onClick = {
                            scope.launch {
                                val res = localModelManager.reloadModel()
                                feedback = res.message
                                feedbackIsError = !res.success
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier.testTag("btn_local_reload")
                    ) {
                        Text(stringResource(R.string.local_model_btn_reload))
                    }
                }
                if (status.state == LocalModelState.READY) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val res = localModelManager.unloadModel()
                                feedback = res.message
                                feedbackIsError = !res.success
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier.testTag("btn_local_unload")
                    ) {
                        Text(stringResource(R.string.local_model_btn_unload))
                    }
                }
                if (meta != null) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val res = localModelManager.testModel()
                                feedback = res.message
                                feedbackIsError = !res.success
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier.testTag("btn_local_test")
                    ) {
                        Text(stringResource(R.string.local_model_btn_test))
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val res = localModelManager.deleteModel()
                                feedback = res.message
                                feedbackIsError = !res.success
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier.testTag("btn_local_delete")
                    ) {
                        Text(stringResource(R.string.local_model_btn_delete))
                    }
                }
            }

            val errToShow = feedback ?: status.errorMessage
            if (!errToShow.isNullOrBlank()) {
                val isErr = feedbackIsError || (feedback == null && status.errorMessage != null)
                Text(
                    text = errToShow,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isErr) paosDangerContentColor() else paosSuccessContentColor(),
                    modifier = Modifier.testTag("txt_local_model_feedback")
                )
            }

            // Collapsible Advanced Local Settings
            if (!simpleMode) {
                TextButton(
                    onClick = { showAdvanced = !showAdvanced },
                    modifier = Modifier.testTag("btn_local_advanced_toggle")
                ) {
                    Text(stringResource(R.string.local_model_advanced_title))
                }
            }

            if (!simpleMode && showAdvanced) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.local_model_backend_label),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = selectedBackend == LocalInferenceBackend.CPU,
                            onClick = { selectedBackend = LocalInferenceBackend.CPU },
                            label = { Text(stringResource(R.string.local_model_backend_cpu)) }
                        )
                        FilterChip(
                            selected = selectedBackend == LocalInferenceBackend.GPU,
                            onClick = { selectedBackend = LocalInferenceBackend.GPU },
                            label = { Text(stringResource(R.string.local_model_backend_gpu)) }
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = maxOutputText,
                            onValueChange = { maxOutputText = it },
                            label = { Text(stringResource(R.string.local_model_field_max_output)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f).testTag("input_local_max_output")
                        )
                        OutlinedTextField(
                            value = maxContextText,
                            onValueChange = { maxContextText = it },
                            label = { Text(stringResource(R.string.local_model_field_max_context)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f).testTag("input_local_max_context")
                        )
                    }
                    val savedMsg = stringResource(R.string.local_model_advanced_saved)
                    OutlinedButton(
                        onClick = {
                            val outTok = maxOutputText.toIntOrNull() ?: LocalModelConfig.DEFAULT_MAX_OUTPUT_TOKENS
                            val ctxTok = maxContextText.toIntOrNull() ?: LocalModelConfig.DEFAULT_MAX_CONTEXT_TOKENS
                            localModelManager.updateConfig { cfg ->
                                cfg.copy(
                                    backend = selectedBackend,
                                    maxOutputTokens = outTok,
                                    maxContextTokens = ctxTok
                                )
                            }
                            feedback = savedMsg
                            feedbackIsError = false
                        },
                        modifier = Modifier.testTag("btn_apply_local_advanced")
                    ) {
                        Text(stringResource(R.string.local_model_btn_apply_advanced))
                    }
                }
            }
            Text(
                text = stringResource(R.string.routing_mode_local_readonly_note),
                style = MaterialTheme.typography.labelSmall,
                color = paosInfoContentColor()
            )
        }
    }
}

private fun formatBytesHuman(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MB", mb)
    }
}
