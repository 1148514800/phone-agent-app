package com.paos.camera.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.paos.camera.R
import com.paos.camera.ai.CancelSignal
import com.paos.camera.ai.CloudModelConfig
import com.paos.camera.ai.ConnectionTestResult
import com.paos.locale.PaosSwap
import com.paos.locale.paosEnter
import com.paos.locale.paosPress
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiModelSettingsScreen(
    config: CloudModelConfig,
    onBack: () -> Unit,
    onSaveConfig: (baseUrl: String, modelName: String, timeoutSeconds: Int, newApiKey: String?) -> Result<CloudModelConfig>,
    onClearApiKey: () -> Result<CloudModelConfig>,
    onTestConnection: (
        baseUrl: String,
        modelName: String,
        timeoutSeconds: Int,
        apiKeyOverride: String?,
        onResult: (ConnectionTestResult) -> Unit
    ) -> CancelSignal
) {
    var baseUrl by remember(config.baseUrl) { mutableStateOf(config.baseUrl) }
    var modelName by remember(config.modelName) { mutableStateOf(config.modelName) }
    var apiKeyInput by remember { mutableStateOf("") }
    var timeoutSeconds by remember(config.timeoutSeconds) { mutableFloatStateOf(config.timeoutSeconds.toFloat()) }

    var saveFeedback by remember { mutableStateOf<String?>(null) }
    var saveIsError by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ConnectionTestResult?>(null) }
    var activeTestSignal by remember { mutableStateOf<CancelSignal?>(null) }

    val savedText = stringResource(R.string.ai_settings_saved)
    val clearedText = stringResource(R.string.ai_settings_key_cleared)
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    DisposableEffect(Unit) {
        onDispose {
            activeTestSignal?.cancel()
            activeTestSignal = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.ai_settings_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.paosPress().testTag("btn_ai_settings_back")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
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
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("screen_ai_model_settings"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Security & Privacy guarantee card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = Color(0xFF81D4FA),
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.ai_settings_privacy_notice),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            OutlinedTextField(
                value = baseUrl,
                onValueChange = {
                    baseUrl = it
                    saveFeedback = null
                },
                label = { Text(stringResource(R.string.ai_settings_base_url)) },
                placeholder = { Text(CloudModelConfig.DEFAULT_BASE_URL) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_ai_base_url")
            )

            OutlinedTextField(
                value = modelName,
                onValueChange = {
                    modelName = it
                    saveFeedback = null
                },
                label = { Text(stringResource(R.string.ai_settings_model_name)) },
                placeholder = { Text(stringResource(R.string.ai_settings_model_hint)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_ai_model_name")
            )

            OutlinedTextField(
                value = apiKeyInput,
                onValueChange = {
                    apiKeyInput = it
                    saveFeedback = null
                },
                label = { Text(stringResource(R.string.ai_settings_api_key)) },
                placeholder = {
                    Text(
                        if (config.hasApiKey) {
                            stringResource(R.string.ai_settings_api_key_saved_placeholder)
                        } else {
                            stringResource(R.string.ai_settings_api_key_placeholder)
                        }
                    )
                },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_ai_api_key")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PaosSwap(config.hasApiKey) { stored ->
                        Icon(
                            imageVector = if (stored) Icons.Default.CheckCircle else Icons.Default.Cloud,
                            contentDescription = null,
                            tint = if (stored) Color(0xFF81C784) else Color.Gray,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (config.hasApiKey) {
                            stringResource(R.string.ai_settings_key_status_stored)
                        } else {
                            stringResource(R.string.ai_settings_key_status_empty)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.testTag("text_ai_key_status")
                    )
                }
                if (config.hasApiKey) {
                    TextButton(
                        onClick = {
                            onClearApiKey().fold(
                                onSuccess = {
                                    apiKeyInput = ""
                                    saveIsError = false
                                    saveFeedback = clearedText
                                },
                                onFailure = { err ->
                                    saveIsError = true
                                    saveFeedback = err.message ?: "Failed to clear key"
                                }
                            )
                        },
                        modifier = Modifier.paosPress().testTag("btn_ai_clear_key")
                    ) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.ai_settings_clear_key))
                    }
                }
            }

            // Timeout slider
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.ai_settings_timeout_label, timeoutSeconds.roundToInt()),
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = timeoutSeconds,
                    onValueChange = { timeoutSeconds = it },
                    valueRange = CloudModelConfig.MIN_TIMEOUT_SECONDS.toFloat()..CloudModelConfig.MAX_TIMEOUT_SECONDS.toFloat(),
                    modifier = Modifier.testTag("slider_ai_timeout")
                )
            }

            // Action buttons: Test Connection + Save
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        activeTestSignal?.cancel()
                        testing = true
                        testResult = null
                        activeTestSignal = onTestConnection(
                            baseUrl,
                            modelName,
                            timeoutSeconds.roundToInt(),
                            apiKeyInput.takeIf { it.isNotBlank() }
                        ) { res ->
                            testing = false
                            testResult = res
                        }
                    },
                    enabled = !testing,
                    modifier = Modifier
                        .weight(1f)
                        .paosPress(enabled = !testing)
                        .testTag("btn_ai_test_connection")
                ) {
                    if (testing) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(stringResource(R.string.ai_settings_test_connection))
                }

                Button(
                    onClick = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        val res = onSaveConfig(
                            baseUrl,
                            modelName,
                            timeoutSeconds.roundToInt(),
                            apiKeyInput.takeIf { it.isNotBlank() }
                        )
                        res.fold(
                            onSuccess = {
                                apiKeyInput = ""
                                saveIsError = false
                                saveFeedback = savedText
                            },
                            onFailure = { err ->
                                saveIsError = true
                                saveFeedback = err.message ?: "Failed to save"
                            }
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .paosPress()
                        .testTag("btn_ai_save_config")
                ) {
                    Text(stringResource(R.string.ai_settings_save))
                }
            }

            saveFeedback?.let { msg ->
                Text(
                    text = msg,
                    color = if (saveIsError) Color(0xFFEF9A9A) else Color(0xFFA5D6A7),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.paosEnter().testTag("text_ai_save_feedback")
                )
            }

            testResult?.let { res ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (res.success) Color(0x332E7D32) else Color(0x33C62828)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosEnter()
                        .testTag("card_ai_connection_result")
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (res.success) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = if (res.success) Color(0xFF81C784) else Color(0xFFEF9A9A),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                text = if (res.success) {
                                    stringResource(R.string.ai_settings_test_success, res.latencyMs)
                                } else {
                                    stringResource(R.string.ai_settings_test_failed)
                                },
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = res.message,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.testTag("text_ai_connection_result")
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}
