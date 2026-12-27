package com.paos.calendar.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.paos.calendar.BuildConfig
import com.paos.calendar.R
import com.paos.locale.paosPress
import com.paos.transport.binder.AssistantDraftContract

@Composable
internal fun CalendarAlarmShortcut(eventId: String) {
    var selecting by rememberSaveable(eventId) { mutableStateOf(false) }
    val context = LocalContext.current
    TextButton(
        onClick = { selecting = true },
        modifier = Modifier.paosPress().testTag("event_alarm")
    ) {
        Icon(Icons.Default.Alarm, null)
        Text(stringResource(R.string.event_alarm), Modifier.padding(start = 8.dp))
    }
    if (selecting) {
        CalendarAlarmDialog(onCancel = { selecting = false }) { minutes ->
            val draft = AssistantDraftContract.Draft.EventAlarm(eventId, minutes)
            if (AssistantDraftContract.open(context, BuildConfig.PAOS_CERT_SHA256, draft)) {
                selecting = false
            } else {
                Toast.makeText(context, R.string.event_alarm_missing, Toast.LENGTH_LONG).show()
            }
        }
    }
}

private enum class Lead(val minutes: Int?) {
    QUARTER(15), HALF(30), HOUR(60), CUSTOM(null), WAKE(null)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CalendarAlarmDialog(onCancel: () -> Unit, onConfirm: (Int?) -> Unit) {
    var choice by rememberSaveable { mutableStateOf(Lead.HALF) }
    var custom by rememberSaveable { mutableStateOf("") }
    val minutes = if (choice == Lead.CUSTOM) {
        custom.toIntOrNull()?.takeIf { it in AssistantDraftContract.leadMinutesRange }
    } else choice.minutes
    val valid = minutes != null || choice == Lead.WAKE

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.event_alarm)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Lead.entries.forEach { lead ->
                        val label = when (lead) {
                            Lead.HOUR -> stringResource(R.string.event_alarm_hour)
                            Lead.CUSTOM -> stringResource(R.string.event_alarm_custom)
                            Lead.WAKE -> stringResource(R.string.event_alarm_wake)
                            else -> stringResource(R.string.event_alarm_minutes, requireNotNull(lead.minutes))
                        }
                        FilterChip(
                            selected = choice == lead,
                            onClick = { choice = lead },
                            label = { Text(label) },
                            modifier = Modifier.paosPress().testTag("event_alarm_" + lead.name)
                        )
                    }
                }
                if (choice == Lead.CUSTOM) {
                    OutlinedTextField(
                        value = custom,
                        onValueChange = { value ->
                            if (value.length <= 5 && value.all { it in '0'..'9' }) custom = value
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        label = { Text(stringResource(R.string.event_alarm_input)) },
                        isError = custom.isNotEmpty() && !valid,
                        supportingText = { if (!valid) Text(stringResource(R.string.event_alarm_range)) },
                        modifier = Modifier.fillMaxWidth().testTag("event_alarm_custom_minutes")
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (valid) onConfirm(minutes) },
                enabled = valid,
                modifier = Modifier.paosPress(valid).testTag("event_alarm_continue")
            ) { Text(stringResource(R.string.event_alarm_continue)) }
        },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.paosPress()) {
                Text(stringResource(R.string.calendar_btn_cancel))
            }
        }
    )
}
