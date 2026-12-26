package com.paos.alarm.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.alarm.R
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.ring.AlarmTones
import com.paos.locale.PaosMotion
import com.paos.locale.paosChange
import com.paos.locale.paosPress
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.TextStyle

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AlarmEditor(
    draft: AlarmSpec,
    existing: Boolean,
    busy: Boolean,
    onChange: (AlarmSpec) -> Unit,
    onChooseTone: () -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    scroll: ScrollState = rememberScrollState()
) {
    val context = LocalContext.current
    var timePicker by rememberSaveable { mutableStateOf(false) }
    var datePicker by rememberSaveable { mutableStateOf(false) }
    var tone by remember(context, draft.ringtone) { mutableStateOf<String?>(null) }
    LaunchedEffect(context, draft.ringtone) { tone = AlarmTones.title(context, draft.ringtone) }
    Scaffold(topBar = {
        AlarmHeader(stringResource(if (existing) R.string.alarm_edit else R.string.alarm_add), onBack) {
            Button(
                onClick = onSave,
                enabled = !busy,
                modifier = Modifier.paosPress(!busy).testTag("alarm_save")
            ) { Text(stringResource(R.string.alarm_save)) }
        }
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
            contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth()
                    .verticalScroll(scroll).padding(16.dp).testTag("alarm_editor"),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth().paosPress(!busy)
                        .clickable(enabled = !busy) { timePicker = true }.testTag("alarm_time"),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = MaterialTheme.shapes.extraLarge
                ) {
                    Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                        AlarmTime(
                            LocalTime.of(draft.hour, draft.minute),
                            modifier = Modifier.weight(1f).paosChange(draft.hour * 60 + draft.minute),
                            size = 58
                        )
                        Icon(Icons.Default.Schedule, stringResource(R.string.alarm_set_time))
                    }
                }
                OutlinedTextField(
                    value = draft.label,
                    onValueChange = { if (it.length <= 120) onChange(draft.copy(label = it)) },
                    label = { Text(stringResource(R.string.alarm_label)) },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("alarm_label")
                )
                AlarmSection {
                    RepeatOptions(draft, onChange, !busy)
                    if (draft.days == 0) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AlarmAction(
                                Icons.Default.CalendarToday,
                                title = if (draft.date == null) stringResource(R.string.alarm_set_date) else repeatLabel(draft),
                                onClick = { datePicker = true },
                                modifier = Modifier.weight(1f).testTag("alarm_date"),
                                enabled = !busy
                            )
                            if (draft.date != null) {
                                IconButton(
                                    onClick = { onChange(draft.copy(date = null)) },
                                    modifier = Modifier.paosPress(!busy).testTag("alarm_clear_date"),
                                    enabled = !busy
                                ) { Icon(Icons.Default.Clear, stringResource(R.string.alarm_clear_date)) }
                            }
                        }
                    }
                }
                AlarmSection {
                    AlarmAction(
                        Icons.Default.MusicNote,
                        stringResource(R.string.alarm_tone),
                        onClick = onChooseTone,
                        value = tone,
                        modifier = Modifier.testTag("alarm_tone"),
                        enabled = !busy
                    )
                    ToggleLine(R.string.alarm_vibrate, "alarm_vibrate", draft.vibrate, !busy) {
                        onChange(draft.copy(vibrate = it))
                    }
                    ToggleLine(R.string.alarm_gradual, "alarm_gradual", draft.gradual, !busy) {
                        onChange(draft.copy(gradual = it))
                    }
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text(stringResource(R.string.alarm_snooze), fontWeight = FontWeight.Medium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(5, 10, 15).forEach { minutes ->
                                FilterChip(
                                    selected = minutes == draft.snoozeMinutes,
                                    onClick = { onChange(draft.copy(snoozeMinutes = minutes)) },
                                    enabled = !busy,
                                    label = { Text(stringResource(R.string.alarm_minutes, minutes)) },
                                    modifier = Modifier.paosPress(!busy).testTag("alarm_snooze_$minutes")
                                )
                            }
                        }
                    }
                    ToggleLine(R.string.alarm_enabled, "alarm_enabled", draft.enabled, !busy) {
                        onChange(draft.copy(enabled = it))
                    }
                }
                if (existing) {
                    TextButton(
                        onClick = onDelete, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().paosPress(!busy).testTag("alarm_remove")
                    ) {
                        Icon(Icons.Default.DeleteOutline, null, tint = MaterialTheme.colorScheme.error)
                        Text(stringResource(R.string.alarm_delete), Modifier.padding(start = 6.dp),
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    if (timePicker) {
        DisposableEffect(context) {
            val dialog = TimePickerDialog(
                context,
                { _, hour, minute -> onChange(draft.copy(hour = hour, minute = minute)) },
                draft.hour, draft.minute, DateFormat.is24HourFormat(context)
            )
            dialog.setOnDismissListener { timePicker = false }
            dialog.show()
            onDispose {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
    if (datePicker) {
        DisposableEffect(context) {
            val date = draft.date?.let { LocalDate.parse(it) } ?: LocalDate.now()
            val dialog = DatePickerDialog(
                context,
                { _, y, m, d -> onChange(draft.copy(days = 0, date = LocalDate.of(y, m + 1, d).toString())) },
                date.year, date.monthValue - 1, date.dayOfMonth
            )
            dialog.setOnDismissListener { datePicker = false }
            dialog.show()
            onDispose {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RepeatOptions(draft: AlarmSpec, onChange: (AlarmSpec) -> Unit, enabled: Boolean) {
    val locale = LocalConfiguration.current.locales[0]
    val options = listOf(
        0 to R.string.alarm_once, 127 to R.string.alarm_daily,
        31 to R.string.alarm_weekdays, 96 to R.string.alarm_weekend
    )
    fun setDays(days: Int) {
        onChange(draft.copy(days = days, date = if (days == 0) draft.date else null))
    }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Text(stringResource(R.string.alarm_repeat), Modifier.padding(start = 4.dp), fontWeight = FontWeight.Medium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { (mask, label) ->
                FilterChip(
                    selected = draft.days == mask,
                    onClick = { setDays(mask) },
                    enabled = enabled,
                    label = { Text(stringResource(label)) },
                    modifier = Modifier.paosPress(enabled).testTag("alarm_repeat_$mask")
                )
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Avoid an orphaned Sunday on narrow screens. Large text wraps into 4 + 3.
            val oneLine = maxWidth >= 304.dp && LocalDensity.current.fontScale <= 1.05f
            val daySize = if (oneLine) ((maxWidth - 24.dp) / 7f).coerceAtMost(48.dp) else 48.dp
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                maxItemsInEachRow = if (oneLine) 7 else 4,
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DayOfWeek.values().forEach { day ->
                    val bit = 1 shl day.ordinal
                    val active = draft.days and bit != 0
                    val colors = MaterialTheme.colorScheme
                    val full = day.getDisplayName(TextStyle.FULL, locale)
                    Surface(
                        shape = CircleShape,
                        color = PaosMotion.color(if (active) colors.primary else colors.surfaceContainerLow).value,
                        contentColor = if (active) colors.onPrimary else colors.onSurface,
                        modifier = Modifier.sizeIn(minWidth = daySize, minHeight = daySize)
                            .paosPress(enabled)
                            .toggleable(active, enabled = enabled, role = Role.Checkbox) { setDays(draft.days xor bit) }
                            .semantics { contentDescription = full }
                            .testTag("alarm_day_${day.value}")
                    ) {
                        Box(Modifier.padding(6.dp), contentAlignment = Alignment.Center) {
                            Text(day.getDisplayName(if (locale.language == "zh") TextStyle.NARROW else TextStyle.SHORT, locale),
                                style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleLine(title: Int, tag: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, onChange)
            .heightIn(min = 56.dp).padding(horizontal = 16.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
