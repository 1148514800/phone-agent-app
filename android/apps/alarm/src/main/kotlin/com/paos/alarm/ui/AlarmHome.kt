package com.paos.alarm.ui

import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.paos.alarm.BuildConfig
import com.paos.alarm.R
import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.data.registered
import com.paos.alarm.ring.AccessState
import com.paos.locale.EmptySheet
import com.paos.locale.PaosMotion
import com.paos.locale.paosChange
import com.paos.locale.paosPress
import com.paos.transport.binder.AssistantDraftContract
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle

private val playbackFailures = setOf(
    "PLAYBACK_FAILED", "FOCUS_DENIED", "FOCUS_TIMEOUT", "FOCUS_LOST", "AUDIO_MUTED", "FALLBACK_FAILED", "OUTPUT_FAILED"
)

/** Only the visible clock reads this state. There is no timer when the activity is paused. */
@Composable
internal fun currentMinute(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                now = System.currentTimeMillis()
                delay(60_000L - now % 60_000L)
            }
        }
    }
    return now
}

@Composable
internal fun AlarmHome(
    records: List<AlarmRecord>?,
    access: AccessState,
    busy: Boolean,
    onEdit: (AlarmRecord?) -> Unit,
    onToggle: (AlarmRecord, Boolean) -> Unit,
    onDelete: (AlarmRecord) -> Unit,
    onSettings: () -> Unit,
    onOpenRinging: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val add = stringResource(R.string.alarm_add)
    val issue = access.primaryIssue()
    val now = if (records.isNullOrEmpty()) 0L else currentMinute()
    val next = remember(records, now, access.exact) {
        if (!access.exact) null else records?.asSequence()?.filter {
            it.registered && it.nextAt != null && it.nextAt >= now
        }?.minWithOrNull(compareBy<AlarmRecord> { it.nextAt }.thenBy { it.id })
    }
    Scaffold(
        topBar = {
            Column {
                AlarmHeader(stringResource(R.string.app_name)) {
                    TextButton(
                        onClick = {
                            val opened = AssistantDraftContract.open(
                                context, BuildConfig.PAOS_CERT_SHA256, AssistantDraftContract.Draft.NewAlarm
                            )
                            if (!opened) Toast.makeText(context, R.string.alarm_assistant_missing, Toast.LENGTH_LONG).show()
                        },
                        modifier = Modifier.paosPress(!busy).testTag("alarm_assistant"),
                        enabled = !busy
                    ) {
                        Icon(Icons.Default.AutoAwesome, stringResource(R.string.alarm_assistant), Modifier.size(20.dp))
                        Text(stringResource(R.string.alarm_assistant_short), Modifier.padding(start = 4.dp))
                    }
                    IconButton(onSettings, Modifier.paosPress(!busy).testTag("alarm_settings"), enabled = !busy) {
                        Icon(Icons.Default.Settings, stringResource(R.string.alarm_settings))
                    }
                }
                if (onOpenRinging != null) {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                        AlarmAction(
                            Icons.Default.Alarm, stringResource(R.string.alarm_open_ring), onOpenRinging,
                            modifier = Modifier.testTag("alarm_open_ring")
                        )
                    }
                }
            }
        },
        floatingActionButton = {
            if (!records.isNullOrEmpty()) {
                FloatingActionButton(
                    onClick = { onEdit(null) },
                    modifier = Modifier.paosPress(!busy).testTag("alarm_add"),
                    containerColor = MaterialTheme.colorScheme.primary
                ) { Icon(Icons.Default.Add, add) }
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                // Reserve the button's hit area so it never intercepts a delete tap.
                Modifier.widthIn(max = 640.dp).fillMaxSize()
                    .padding(bottom = if (records.isNullOrEmpty()) 0.dp else 80.dp)
                    .testTag("alarm_home"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (next != null) {
                    item(key = "next") {
                        Upcoming(next, now, onClick = { onEdit(next) })
                    }
                }
                if (issue != null) {
                    item(key = "access") {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                        ) {
                            AlarmAction(
                                icon = Icons.Default.WarningAmber,
                                title = stringResource(issue),
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                onClick = onSettings,
                                modifier = Modifier.testTag("alarm_access_warning"),
                                enabled = !busy
                            )
                        }
                    }
                }
                when {
                    records == null -> item { CircularProgressIndicator(Modifier.padding(32.dp)) }
                    records.isEmpty() -> item {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 40.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            EmptySheet(Icons.Default.Alarm)
                            Button(
                                onClick = { onEdit(null) },
                                enabled = !busy,
                                modifier = Modifier.paosPress(!busy).testTag("alarm_add")
                            ) {
                                Icon(Icons.Default.Add, null)
                                Text(add, Modifier.padding(start = 6.dp))
                            }
                        }
                    }
                    else -> items(records, key = { "alarm_${it.id}" }) { record ->
                        AlarmRow(
                            record, !busy, access.exact,
                            onEdit = { onEdit(record) },
                            onToggle = { onToggle(record, it) },
                            onDelete = { onDelete(record) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Upcoming(record: AlarmRecord, now: Long, onClick: () -> Unit) {
    val next = record.nextAt ?: return
    val zone = ZoneId.systemDefault()
    val occurrence = Instant.ofEpochMilli(next).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val locale = LocalConfiguration.current.locales[0]
    val date = when (occurrence.toLocalDate()) {
        today -> stringResource(R.string.alarm_today)
        today.plusDays(1) -> stringResource(R.string.alarm_tomorrow)
        else -> occurrence.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
    }
    val minutes = ((next - now + 59_999L) / 60_000L).coerceAtLeast(0L)
    val remaining = when {
        minutes == 0L -> stringResource(R.string.alarm_now)
        minutes < 60L -> stringResource(R.string.alarm_in_minutes, minutes)
        minutes < 1440L -> stringResource(R.string.alarm_in_hours, minutes / 60, minutes % 60)
        else -> stringResource(R.string.alarm_in_days, minutes / 1440, minutes / 60 % 24, minutes % 60)
    }
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().paosPress().clickable(onClick = onClick).testTag("alarm_next"),
        shape = MaterialTheme.shapes.extraLarge,
        color = scheme.primaryContainer,
        contentColor = scheme.onPrimaryContainer
    ) {
        BoxWithConstraints(Modifier.padding(20.dp)) {
            val showClock = maxWidth >= 270.dp
            if (showClock) {
                ClockDial(occurrence.toLocalTime(), Modifier.size(84.dp).align(Alignment.CenterEnd))
            }
            Column(
                modifier = Modifier.fillMaxWidth().padding(end = if (showClock) 96.dp else 0.dp).paosChange(next),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(stringResource(R.string.alarm_up_next, date), style = MaterialTheme.typography.titleMedium)
                AlarmTime(occurrence.toLocalTime(), size = 54)
                Text(remaining, Modifier.testTag("alarm_remaining"), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun ClockDial(time: LocalTime, modifier: Modifier) {
    val face = MaterialTheme.colorScheme.surfaceContainerLowest
    val ink = MaterialTheme.colorScheme.primary
    val accent = MaterialTheme.colorScheme.secondary
    Canvas(modifier) {
        val r = size.minDimension / 2f
        drawCircle(face, radius = r)
        drawCircle(ink.copy(alpha = .14f), radius = r * .97f, style = Stroke(r * .06f))
        repeat(12) { i ->
            rotate(i * 30f) {
                drawCircle(ink.copy(alpha = if (i % 3 == 0) 1f else .5f),
                    radius = if (i % 3 == 0) r * .046f else r * .024f, center = Offset(r, r * .20f))
            }
        }
        rotate((time.hour % 12) * 30f + time.minute / 2f) {
            drawLine(ink, center, Offset(r, r * .58f), strokeWidth = r * .12f, cap = StrokeCap.Round)
        }
        rotate(time.minute * 6f) {
            drawLine(accent, center, Offset(r, r * .35f), strokeWidth = r * .08f, cap = StrokeCap.Round)
        }
        drawCircle(ink, radius = r * .08f)
    }
}

@Composable
private fun AlarmRow(
    record: AlarmRecord,
    interactive: Boolean,
    exact: Boolean,
    onEdit: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    val spec = record.spec
    val colors = MaterialTheme.colorScheme
    val textColor by PaosMotion.color(if (spec.enabled) colors.onSurface else colors.onSurfaceVariant)
    val time = LocalTime.of(spec.hour, spec.minute)
    val name = if (spec.label.isBlank()) alarmTimeText(time) else spec.label
    val scheduled = exact && record.registered
    val notificationWarning = record.issue == "NOTIFICATIONS_DISABLED" || record.issue == "CHANNEL_BLOCKED"
    val issue = when {
        record.state == "ERROR" || (!exact && spec.enabled && record.active == null) -> R.string.alarm_saved_unscheduled
        scheduled && notificationWarning && record.state == "SNOOZED" -> R.string.alarm_snoozed_no_notification
        scheduled && notificationWarning -> R.string.alarm_scheduled_no_notification
        record.issue == "PLAYBACK_FAILED" || record.lastOutcome in playbackFailures -> R.string.alarm_playback_failed
        record.lastOutcome == "VIBRATION_ONLY" -> R.string.ring_vibration_only
        record.lastOutcome == "MISSED" -> R.string.alarm_missed
        else -> null
    }
    val status = issue ?: when (record.state) {
        "RINGING" -> R.string.alarm_ringing
        "SNOOZED" -> R.string.alarm_snoozed
        "PENDING" -> R.string.alarm_saved_pending
        "MISSED" -> R.string.alarm_missed
        "COMPLETED" -> R.string.alarm_completed
        else -> null
    }
    val rule = repeatLabel(spec)
    val summary = if (scheduled && !notificationWarning && record.state == "SCHEDULED") {
        stringResource(R.string.alarm_registered, rule)
    } else rule
    Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLowest) {
        Row(
            Modifier.fillMaxWidth().padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                Modifier.weight(1f).paosPress(interactive).clickable(enabled = interactive, onClick = onEdit)
                    .padding(start = 16.dp, end = 6.dp, top = 14.dp, bottom = 14.dp)
                    .testTag("alarm_edit_${record.id}"),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (spec.label.isNotBlank()) {
                    Text(spec.label, color = textColor, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                AlarmTime(time, size = 38, color = textColor)
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                if (status != null) {
                    Text(
                        stringResource(status),
                        modifier = Modifier.paosChange(status),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (issue != null || record.state == "MISSED") colors.error else colors.primary
                    )
                }
            }
            Switch(
                checked = spec.enabled,
                enabled = interactive,
                onCheckedChange = onToggle,
                modifier = Modifier.semantics { contentDescription = name }.testTag("alarm_toggle_${record.id}")
            )
            IconButton(onDelete, Modifier.paosPress(interactive).testTag("alarm_delete_${record.id}"), enabled = interactive) {
                Icon(Icons.Default.DeleteOutline, stringResource(R.string.alarm_delete_named, name), tint = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun repeatLabel(spec: AlarmSpec): String {
    val locale = LocalConfiguration.current.locales[0]
    return when (spec.days) {
        0 -> spec.date?.let {
            LocalDate.parse(it).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
        } ?: stringResource(R.string.alarm_once)
        127 -> stringResource(R.string.alarm_daily)
        31 -> stringResource(R.string.alarm_weekdays)
        96 -> stringResource(R.string.alarm_weekend)
        else -> DayOfWeek.values().filter { spec.days and (1 shl it.ordinal) != 0 }
            .joinToString(" · ") { it.getDisplayName(TextStyle.SHORT, locale) }
    }
}
