package com.paos.calendar.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import com.paos.locale.PaosDesign
import com.paos.locale.PaosMotion
import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import com.paos.locale.paosPress
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.calendar.CalendarApplication
import com.paos.calendar.R
import com.paos.calendar.data.CalendarDstException
import com.paos.calendar.data.CalendarEventEntity
import com.paos.calendar.data.CalendarRepository
import com.paos.calendar.data.CalendarTimeUtils
import com.paos.calendar.data.DstErrorKind
import com.paos.calendar.data.ManualWriteOutcome
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguagePickerDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as CalendarApplication
        setContent {
            PaosDesign {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    CalendarHomeScreen(repository = app.repository)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarHomeScreen(repository: CalendarRepository) {
    val eventCount = remember(repository) { repository.observeCount() }.collectAsState(initial = null).value
    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current
    val locale: Locale = remember(configuration) {
        configuration.locales[0] ?: Locale.getDefault()
    }
    var deviceZone by remember { mutableStateOf(ZoneId.systemDefault()) }
    var today by remember { mutableStateOf(LocalDate.now(deviceZone)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val liveZone = ZoneId.systemDefault()
                deviceZone = liveZone
                today = LocalDate.now(liveZone)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var selectedDateIso by rememberSaveable { mutableStateOf(today.toString()) }
    var displayedMonthIso by rememberSaveable { mutableStateOf(YearMonth.from(today).toString()) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var detailEventId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteEvent by remember { mutableStateOf<CalendarEventEntity?>(null) }
    var editorMode by remember { mutableStateOf<EventEditorState?>(null) }

    // Let each lazy item observe the same live date and month as the query keys.
    val selectedDate by remember { derivedStateOf { LocalDate.parse(selectedDateIso) } }
    val displayedMonth by remember { derivedStateOf { YearMonth.parse(displayedMonthIso) } }
    var monthDirection by remember { mutableIntStateOf(0) }

    // Arrows, adjacent dates, Today and saved events all navigate the same grid.
    fun showMonth(target: YearMonth) {
        val current = displayedMonth
        if (target == current) return
        monthDirection = target.compareTo(current).coerceIn(-1, 1)
        displayedMonthIso = target.toString()
    }

    val weeks by remember { derivedStateOf { buildMonthGridWeeks(displayedMonth) } }
    val markedDates = key(displayedMonth, deviceZone) {
        remember(repository) {
            repository.observeMarkedDates(weeks.first().first(), weeks.last().last(), deviceZone)
        }.collectAsState(initial = emptySet()).value
    }
    val selectedDayEvents = key(selectedDate, deviceZone) {
        remember(repository) { repository.observeDay(selectedDate, deviceZone) }
            .collectAsState(initial = null).value
    }
    val activeDetailEvent = detailEventId?.let { id ->
        key(id) {
            remember(repository) { repository.observeEvent(id) }.collectAsState(initial = null).value
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.calendar_topbar_title),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.testTag("txt_calendar_title")
                        )
                        Text(
                            text = if (eventCount == null) "" else
                                pluralStringResource(R.plurals.calendar_subtitle_count, eventCount, eventCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.paosChange(eventCount).testTag("txt_calendar_subtitle")
                        )
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            val now = LocalDate.now(deviceZone)
                            selectedDateIso = now.toString()
                            showMonth(YearMonth.from(now))
                        },
                        modifier = Modifier.paosPress().testTag("btn_calendar_today")
                    ) {
                        Text(stringResource(R.string.calendar_btn_today))
                    }
                    IconButton(
                        onClick = { showLanguageDialog = true },
                        modifier = Modifier.paosPress().testTag("btn_language_menu")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Language,
                            contentDescription = stringResource(R.string.calendar_cd_language)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    editorMode = EventEditorState.forNewEvent(selectedDate, deviceZone)
                },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.paosPress().testTag("fab_new_event"),
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.calendar_cd_new_event)) }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .padding(horizontal = 16.dp)
                .testTag("screen_calendar"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                MonthCalendarCard(
                    displayedMonth = displayedMonth,
                    monthDirection = monthDirection,
                    selectedDate = selectedDate,
                    today = today,
                    weeks = weeks,
                    markedDates = markedDates,
                    locale = locale,
                    onPrevMonth = { showMonth(displayedMonth.minusMonths(1)) },
                    onNextMonth = { showMonth(displayedMonth.plusMonths(1)) },
                    onSelectDate = { picked ->
                        selectedDateIso = picked.toString()
                        showMonth(YearMonth.from(picked))
                    }
                )
            }

            item {
                val dateLabel = formatLocalizedFullDate(selectedDate, locale)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.calendar_selected_day_header, dateLabel),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f).paosChange(selectedDate).testTag("txt_selected_day_header")
                    )
                    val count = selectedDayEvents?.size
                    Text(
                        text = if (count == null) "" else pluralStringResource(R.plurals.calendar_day_event_count, count, count),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.paosChange(count).testTag("txt_selected_day_count")
                    )
                }
            }

            if (selectedDayEvents == null) {
                item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
            } else if (selectedDayEvents.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth().testTag("card_empty_day"),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest)
                    ) {
                        Text(
                            text = stringResource(R.string.calendar_selected_day_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(18.dp)
                        )
                    }
                }
            } else {
                items(selectedDayEvents, key = { it.eventId }) { event ->
                    CalendarEventCard(
                        event = event,
                        modifier = Modifier.animateItem(
                            fadeInSpec = null, placementSpec = PaosMotion.placement, fadeOutSpec = null
                        ),
                        deviceZone = deviceZone,
                        locale = locale,
                        onClick = { detailEventId = event.eventId },
                        onRequestDelete = { pendingDeleteEvent = event }
                    )
                }
            }

            item { Spacer(Modifier.height(72.dp)) }
        }
    }

    if (showLanguageDialog) {
        LanguagePickerDialog(
            selected = AppLocaleManager.currentOption(),
            onSelect = { option ->
                showLanguageDialog = false
                AppLocaleManager.applyOption(option)
            },
            onDismiss = { showLanguageDialog = false }
        )
    }

    if (activeDetailEvent != null) {
        EventDetailDialog(
            event = activeDetailEvent,
            deviceZone = deviceZone,
            locale = locale,
            onDismiss = { detailEventId = null },
            onEdit = {
                val target = activeDetailEvent
                detailEventId = null
                editorMode = EventEditorState.forEditEvent(target, deviceZone)
            },
            onRequestDelete = { pendingDeleteEvent = activeDetailEvent }
        )
    }

    pendingDeleteEvent?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteEvent = null },
            modifier = Modifier.testTag("dialog_delete_event_confirm"),
            title = { Text(stringResource(R.string.calendar_delete_confirm_title), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.calendar_delete_confirm_body, target.title)) },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                repository.deleteEventManual(target.eventId)
                            }
                            if (detailEventId == target.eventId) {
                                detailEventId = null
                            }
                            pendingDeleteEvent = null
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.paosPress().testTag("btn_confirm_delete_event")
                ) {
                    Text(stringResource(R.string.calendar_btn_delete))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteEvent = null },
                    modifier = Modifier.paosPress().testTag("btn_cancel_delete_event")
                ) {
                    Text(stringResource(R.string.calendar_btn_cancel))
                }
            }
        )
    }

    val currentEditor = editorMode
    if (currentEditor != null) {
        EventEditorDialog(
            initialState = currentEditor,
            locale = locale,
            onDismiss = { editorMode = null },
            onSave = { draft, allowOverlap, onResult ->
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        saveEventDraft(repository, draft, allowOverlap)
                    }
                    onResult(outcome)
                    if (outcome is EditorSaveResult.Success) {
                        val savedDate = Instant.ofEpochMilli(outcome.event.startEpochMs)
                            .atZone(deviceZone)
                            .toLocalDate()
                        selectedDateIso = savedDate.toString()
                        showMonth(YearMonth.from(savedDate))
                        editorMode = null
                    }
                }
            }
        )
    }
}

@Composable
private fun MonthCalendarCard(
    displayedMonth: YearMonth,
    monthDirection: Int,
    selectedDate: LocalDate,
    today: LocalDate,
    weeks: List<List<LocalDate>>,
    markedDates: Set<LocalDate>,
    locale: Locale,
    onPrevMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectDate: (LocalDate) -> Unit
) {
    val weekdays = remember {
        listOf(
            DayOfWeek.MONDAY,
            DayOfWeek.TUESDAY,
            DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY,
            DayOfWeek.FRIDAY,
            DayOfWeek.SATURDAY,
            DayOfWeek.SUNDAY
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth().testTag("card_month_grid"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onPrevMonth,
                    modifier = Modifier.paosPress().testTag("btn_prev_month")
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = stringResource(R.string.calendar_cd_prev_month)
                    )
                }
                Text(
                    text = formatLocalizedYearMonth(displayedMonth, locale),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.paosChange(displayedMonth, monthDirection).testTag("txt_month_label")
                )
                IconButton(
                    onClick = onNextMonth,
                    modifier = Modifier.paosPress().testTag("btn_next_month")
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.calendar_cd_next_month)
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth()) {
                weekdays.forEach { dow ->
                    Text(
                        text = dow.getDisplayName(TextStyle.SHORT, locale),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Keep a single interactive grid. Only the day rows move, not the navigation buttons.
            Column(
                modifier = Modifier.paosChange(displayedMonth, monthDirection),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                weeks.forEach { week ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        week.forEach { date ->
                            val inCurrentMonth = YearMonth.from(date) == displayedMonth
                            val isToday = date == today
                            val isSelected = date == selectedDate
                            val hasEvents = date in markedDates

                            val bgColor = when {
                                isSelected -> MaterialTheme.colorScheme.primary
                                isToday -> MaterialTheme.colorScheme.primaryContainer
                                else -> Color.Transparent
                            }
                            val textColor = when {
                                isSelected -> MaterialTheme.colorScheme.onPrimary
                                isToday -> MaterialTheme.colorScheme.onPrimaryContainer
                                inCurrentMonth -> MaterialTheme.colorScheme.onSurface
                                else -> MaterialTheme.colorScheme.outline
                            }

                            val dateDescription = remember(date, locale) { formatLocalizedFullDate(date, locale) }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics {
                                        selected = isSelected
                                        contentDescription = dateDescription
                                    }
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSelectDate(date) }
                                    .padding(vertical = 4.dp)
                                    .testTag("cell_date_$date"),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .paosChange(isSelected)
                                        .background(bgColor, RoundedCornerShape(11.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = date.dayOfMonth.toString(),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Normal,
                                        color = textColor
                                    )
                                }
                                Spacer(Modifier.height(2.dp))
                                val dotColor = when {
                                    !hasEvents -> Color.Transparent
                                    isSelected -> MaterialTheme.colorScheme.secondary
                                    else -> MaterialTheme.colorScheme.primary
                                }
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .background(dotColor, CircleShape)
                                        .then(
                                            if (hasEvents) Modifier.testTag("dot_date_$date") else Modifier
                                        )
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarEventCard(
    event: CalendarEventEntity,
    modifier: Modifier,
    deviceZone: ZoneId,
    locale: Locale,
    onClick: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val isCrossDay = remember(event, deviceZone) {
        CalendarTimeUtils.isCrossDay(event.startEpochMs, event.endEpochMs, deviceZone)
    }
    val startZoned = remember(event, deviceZone) {
        Instant.ofEpochMilli(event.startEpochMs).atZone(deviceZone)
    }
    val endZoned = remember(event, deviceZone) {
        Instant.ofEpochMilli(event.endEpochMs).atZone(deviceZone)
    }
    val timeText = if (isCrossDay) {
        stringResource(
            R.string.calendar_cross_day_time_range,
            formatLocalizedShortDateTime(startZoned.toLocalDateTime(), locale),
            formatLocalizedShortDateTime(endZoned.toLocalDateTime(), locale)
        )
    } else {
        stringResource(
            R.string.calendar_time_range,
            formatLocalizedTime(startZoned.toLocalTime(), locale),
            formatLocalizedTime(endZoned.toLocalTime(), locale)
        )
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .paosPress()
            .clickable(onClick = onClick)
            .testTag("card_event_${event.eventId}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = event.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).paosChange(event.revision)
                )
                if (isCrossDay) {
                    Spacer(Modifier.width(6.dp))
                    BadgeChip(
                        text = stringResource(R.string.calendar_badge_cross_day),
                        bg = MaterialTheme.colorScheme.tertiaryContainer,
                        fg = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
                IconButton(
                    onClick = onRequestDelete,
                    modifier = Modifier.size(48.dp).testTag("btn_delete_event_${event.eventId}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.calendar_cd_delete_event),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
                if (event.timeZone != deviceZone.id) {
                    BadgeChip(
                        text = stringResource(R.string.calendar_badge_timezone, event.timeZone),
                        bg = MaterialTheme.colorScheme.primaryContainer,
                        fg = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            if (event.description.isNotBlank()) {
                Text(
                    text = event.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun BadgeChip(text: String, bg: Color, fg: Color) {
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = fg
        )
    }
}

@Composable
private fun EventDetailDialog(
    event: CalendarEventEntity,
    deviceZone: ZoneId,
    locale: Locale,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val eventZone = remember(event.timeZone) {
        runCatching { ZoneId.of(event.timeZone) }.getOrDefault(deviceZone)
    }
    val startZoned = remember(event, eventZone) { Instant.ofEpochMilli(event.startEpochMs).atZone(eventZone) }
    val endZoned = remember(event, eventZone) { Instant.ofEpochMilli(event.endEpochMs).atZone(eventZone) }
    val timeSummary = stringResource(
        R.string.calendar_cross_day_time_range,
        formatLocalizedDateTime(startZoned.toLocalDateTime(), locale),
        formatLocalizedDateTime(endZoned.toLocalDateTime(), locale)
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_event_detail"),
        title = {
            Text(
                text = event.title,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.testTag("txt_detail_title")
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.calendar_detail_time_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = timeSummary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.calendar_detail_timezone_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = event.timeZone,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                CalendarAlarmShortcut(event.eventId)
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.calendar_detail_description_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = event.description.ifBlank { stringResource(R.string.calendar_detail_no_description) },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("txt_detail_description")
                    )
                }
                Text(
                    text = stringResource(R.string.calendar_detail_revision, event.revision),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("txt_detail_revision")
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = onRequestDelete,
                    modifier = Modifier.paosPress().testTag("btn_detail_delete_event")
                ) {
                    Text(stringResource(R.string.calendar_btn_delete), color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = onEdit,
                    modifier = Modifier.paosPress().testTag("btn_detail_edit")
                ) {
                    Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.calendar_btn_edit))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.paosPress().testTag("btn_detail_close")
            ) {
                Text(stringResource(R.string.calendar_btn_close))
            }
        }
    )
}

private data class EventEditorState(
    val editingEventId: String?,
    val expectedRevision: Long?,
    val title: String,
    val description: String,
    val startDate: LocalDate,
    val startTime: LocalTime,
    val endDate: LocalDate,
    val endTime: LocalTime,
    val zoneId: ZoneId,
    // Phase 3.4 Section 8.2: Preserve exact original start/end instants when user only edits title/description
    val originalStartEpochMs: Long? = null,
    val originalEndEpochMs: Long? = null,
    val startModified: Boolean = false,
    val endModified: Boolean = false
) {
    companion object {
        fun forNewEvent(selectedDate: LocalDate, zoneId: ZoneId): EventEditorState {
            val nowZoned = Instant.now().atZone(zoneId)
            val (defaultStart, defaultEnd) = if (selectedDate == nowZoned.toLocalDate()) {
                val nextHour = (nowZoned.hour + 1).coerceAtMost(23)
                val endTime = if (nextHour < 23) LocalTime.of(nextHour + 1, 0) else LocalTime.of(23, 59)
                LocalTime.of(nextHour, 0) to endTime
            } else {
                LocalTime.of(9, 0) to LocalTime.of(10, 0)
            }
            return EventEditorState(
                editingEventId = null,
                expectedRevision = null,
                title = "",
                description = "",
                startDate = selectedDate,
                startTime = defaultStart,
                endDate = selectedDate,
                endTime = defaultEnd,
                zoneId = zoneId,
                startModified = true,
                endModified = true
            )
        }

        fun forEditEvent(event: CalendarEventEntity, fallbackZone: ZoneId): EventEditorState {
            val zone = runCatching { ZoneId.of(event.timeZone) }.getOrDefault(fallbackZone)
            val start = Instant.ofEpochMilli(event.startEpochMs).atZone(zone)
            val end = Instant.ofEpochMilli(event.endEpochMs).atZone(zone)
            return EventEditorState(
                editingEventId = event.eventId,
                expectedRevision = event.revision,
                title = event.title,
                description = event.description,
                startDate = start.toLocalDate(),
                startTime = start.toLocalTime().withSecond(0).withNano(0),
                endDate = end.toLocalDate(),
                endTime = end.toLocalTime().withSecond(0).withNano(0),
                zoneId = zone,
                originalStartEpochMs = event.startEpochMs,
                originalEndEpochMs = event.endEpochMs,
                startModified = false,
                endModified = false
            )
        }
    }
}

private sealed class EditorSaveResult {
    data class Success(val event: CalendarEventEntity) : EditorSaveResult()
    data class Conflict(val conflicts: List<CalendarEventEntity>) : EditorSaveResult()
    data class Error(val errorResId: Int, val detail: String? = null) : EditorSaveResult()
}

private suspend fun saveEventDraft(
    repository: CalendarRepository,
    draft: EventEditorState,
    allowOverlap: Boolean
): EditorSaveResult {
    if (draft.title.isBlank()) {
        return EditorSaveResult.Error(R.string.calendar_error_title_blank)
    }
    val startInstant: Instant = if (!draft.startModified && draft.originalStartEpochMs != null) {
        Instant.ofEpochMilli(draft.originalStartEpochMs)
    } else {
        try {
            CalendarTimeUtils.resolveLocalDateTimeStrict(
                LocalDateTime.of(draft.startDate, draft.startTime),
                draft.zoneId,
                "startAt"
            ).toInstant()
        } catch (e: CalendarDstException) {
            return EditorSaveResult.Error(
                if (e.kind == DstErrorKind.GAP) R.string.calendar_error_dst_gap else R.string.calendar_error_dst_overlap
            )
        }
    }
    val endInstant: Instant = if (!draft.endModified && draft.originalEndEpochMs != null) {
        Instant.ofEpochMilli(draft.originalEndEpochMs)
    } else {
        try {
            CalendarTimeUtils.resolveLocalDateTimeStrict(
                LocalDateTime.of(draft.endDate, draft.endTime),
                draft.zoneId,
                "endAt"
            ).toInstant()
        } catch (e: CalendarDstException) {
            return EditorSaveResult.Error(
                if (e.kind == DstErrorKind.GAP) R.string.calendar_error_dst_gap else R.string.calendar_error_dst_overlap
            )
        }
    }
    if (!startInstant.isBefore(endInstant)) {
        return EditorSaveResult.Error(R.string.calendar_error_end_before_start)
    }

    return try {
        val outcome = if (draft.editingEventId == null) {
            repository.createEventManual(
                title = draft.title,
                description = draft.description,
                startInstant = startInstant,
                endInstant = endInstant,
                zoneId = draft.zoneId,
                allowOverlap = allowOverlap
            )
        } else {
            repository.updateEventManual(
                eventId = draft.editingEventId,
                expectedRevision = draft.expectedRevision ?: 1L,
                title = draft.title,
                description = draft.description,
                startInstant = startInstant,
                endInstant = endInstant,
                zoneId = draft.zoneId,
                allowOverlap = allowOverlap
            )
        }
        when (outcome) {
            is ManualWriteOutcome.Saved -> EditorSaveResult.Success(outcome.event)
            is ManualWriteOutcome.ConflictDetected -> EditorSaveResult.Conflict(outcome.conflicts)
            is ManualWriteOutcome.RevisionMismatch -> EditorSaveResult.Error(R.string.calendar_error_revision_mismatch)
        }
    } catch (e: Exception) {
        EditorSaveResult.Error(R.string.calendar_error_generic, e.message ?: e.javaClass.simpleName)
    }
}

@Composable
private fun EventEditorDialog(
    initialState: EventEditorState,
    locale: Locale,
    onDismiss: () -> Unit,
    onSave: (draft: EventEditorState, allowOverlap: Boolean, onResult: (EditorSaveResult) -> Unit) -> Unit
) {
    val context = LocalContext.current
    var title by remember(initialState) { mutableStateOf(initialState.title) }
    var description by remember(initialState) { mutableStateOf(initialState.description) }
    var startDate by remember(initialState) { mutableStateOf(initialState.startDate) }
    var startTime by remember(initialState) { mutableStateOf(initialState.startTime) }
    var endDate by remember(initialState) { mutableStateOf(initialState.endDate) }
    var endTime by remember(initialState) { mutableStateOf(initialState.endTime) }
    var startModified by remember(initialState) { mutableStateOf(initialState.startModified) }
    var endModified by remember(initialState) { mutableStateOf(initialState.endModified) }

    var errorText by remember { mutableStateOf<String?>(null) }
    var detectedConflicts by remember { mutableStateOf<List<CalendarEventEntity>>(emptyList()) }
    var saving by remember { mutableStateOf(false) }

    fun clearFeedback() {
        errorText = null
        detectedConflicts = emptyList()
    }

    fun buildDraft(): EventEditorState = initialState.copy(
        title = title,
        description = description,
        startDate = startDate,
        startTime = startTime,
        endDate = endDate,
        endTime = endTime,
        startModified = startModified,
        endModified = endModified
    )

    fun submit(allowOverlap: Boolean) {
        if (saving) return
        saving = true
        errorText = null
        onSave(buildDraft(), allowOverlap) { result ->
            saving = false
            when (result) {
                is EditorSaveResult.Success -> Unit
                is EditorSaveResult.Conflict -> {
                    detectedConflicts = result.conflicts
                }
                is EditorSaveResult.Error -> {
                    detectedConflicts = emptyList()
                    errorText = if (result.detail != null) {
                        context.getString(result.errorResId, result.detail)
                    } else {
                        context.getString(result.errorResId)
                    }
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_event_editor"),
        title = {
            Text(
                text = stringResource(
                    if (initialState.editingEventId == null) R.string.calendar_dialog_new_title
                    else R.string.calendar_dialog_edit_title
                ),
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; clearFeedback() },
                    label = { Text(stringResource(R.string.calendar_field_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_event_title")
                )

                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it; clearFeedback() },
                    label = { Text(stringResource(R.string.calendar_field_description)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth().testTag("input_event_description")
                )

                DateTimePickerRow(
                    label = stringResource(R.string.calendar_field_start),
                    date = startDate,
                    time = startTime,
                    locale = locale,
                    dateButtonTag = "btn_pick_start_date",
                    timeButtonTag = "btn_pick_start_time",
                    onPickDate = {
                        DatePickerDialog(
                            context,
                            { _, y, m, d ->
                                val picked = LocalDate.of(y, m + 1, d)
                                startDate = picked
                                startModified = true
                                if (endDate.isBefore(picked)) {
                                    endDate = picked
                                    endModified = true
                                }
                                clearFeedback()
                            },
                            startDate.year,
                            startDate.monthValue - 1,
                            startDate.dayOfMonth
                        ).show()
                    },
                    onPickTime = {
                        TimePickerDialog(
                            context,
                            { _, hour, minute ->
                                startTime = LocalTime.of(hour, minute)
                                startModified = true
                                clearFeedback()
                            },
                            startTime.hour,
                            startTime.minute,
                            true
                        ).show()
                    }
                )

                DateTimePickerRow(
                    label = stringResource(R.string.calendar_field_end),
                    date = endDate,
                    time = endTime,
                    locale = locale,
                    dateButtonTag = "btn_pick_end_date",
                    timeButtonTag = "btn_pick_end_time",
                    onPickDate = {
                        DatePickerDialog(
                            context,
                            { _, y, m, d ->
                                endDate = LocalDate.of(y, m + 1, d)
                                endModified = true
                                clearFeedback()
                            },
                            endDate.year,
                            endDate.monthValue - 1,
                            endDate.dayOfMonth
                        ).show()
                    },
                    onPickTime = {
                        TimePickerDialog(
                            context,
                            { _, hour, minute ->
                                endTime = LocalTime.of(hour, minute)
                                endModified = true
                                clearFeedback()
                            },
                            endTime.hour,
                            endTime.minute,
                            true
                        ).show()
                    }
                )

                Text(
                    text = stringResource(R.string.calendar_field_timezone, initialState.zoneId.id),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (errorText != null) {
                    Text(
                        text = errorText!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.paosEnter().testTag("txt_editor_error")
                    )
                }

                if (detectedConflicts.isNotEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth().paosEnter().testTag("card_conflict_warning"),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary)
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    Icons.Default.WarningAmber,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.calendar_conflict_warning_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                            }
                            Text(
                                text = stringResource(R.string.calendar_conflict_warning_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            detectedConflicts.take(3).forEach { conflict ->
                                val cStart = Instant.ofEpochMilli(conflict.startEpochMs).atZone(initialState.zoneId)
                                val cEnd = Instant.ofEpochMilli(conflict.endEpochMs).atZone(initialState.zoneId)
                                val rangeStr = stringResource(
                                    R.string.calendar_time_range,
                                    formatLocalizedTime(cStart.toLocalTime(), locale),
                                    formatLocalizedTime(cEnd.toLocalTime(), locale)
                                )
                                Text(
                                    text = stringResource(R.string.calendar_conflict_item_format, conflict.title, rangeStr),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (detectedConflicts.isNotEmpty()) {
                Button(
                    onClick = { submit(allowOverlap = true) },
                    enabled = !saving,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary),
                    modifier = Modifier.paosPress(enabled = !saving).testTag("btn_allow_overlap_save")
                ) {
                    Text(stringResource(R.string.calendar_btn_save_allow_overlap))
                }
            } else {
                Button(
                    onClick = { submit(allowOverlap = false) },
                    enabled = !saving,
                    modifier = Modifier.paosPress(enabled = !saving).testTag("btn_save_event")
                ) {
                    Text(stringResource(R.string.calendar_btn_save))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.paosPress().testTag("btn_cancel_event")
            ) {
                Text(stringResource(R.string.calendar_btn_cancel))
            }
        }
    )
}

@Composable
private fun DateTimePickerRow(
    label: String,
    date: LocalDate,
    time: LocalTime,
    locale: Locale,
    dateButtonTag: String,
    timeButtonTag: String,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onPickDate,
                modifier = Modifier.weight(1.3f).paosPress().testTag(dateButtonTag)
            ) {
                Icon(Icons.Default.CalendarMonth, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = formatLocalizedShortDate(date, locale),
                    modifier = Modifier.paosChange(date),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(
                onClick = onPickTime,
                modifier = Modifier.weight(1f).paosPress().testTag(timeButtonTag)
            ) {
                Icon(Icons.Default.Schedule, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = formatLocalizedTime(time, locale),
                    modifier = Modifier.paosChange(time),
                    maxLines = 1
                )
            }
        }
    }
}

private fun buildMonthGridWeeks(month: YearMonth): List<List<LocalDate>> {
    val firstOfMonth = month.atDay(1)
    val leadingDays = firstOfMonth.dayOfWeek.value - DayOfWeek.MONDAY.value
    val gridStart = firstOfMonth.minusDays(leadingDays.toLong())
    val lastOfMonth = month.atEndOfMonth()
    val trailingDays = DayOfWeek.SUNDAY.value - lastOfMonth.dayOfWeek.value
    val gridEnd = lastOfMonth.plusDays(trailingDays.toLong())

    val weeks = mutableListOf<List<LocalDate>>()
    var cursor = gridStart
    while (!cursor.isAfter(gridEnd)) {
        val week = (0..6).map { cursor.plusDays(it.toLong()) }
        weeks += week
        cursor = cursor.plusDays(7)
    }
    return weeks
}

private fun formatLocalizedYearMonth(month: YearMonth, locale: Locale): String {
    val pattern = if (locale.language == Locale.CHINESE.language) "yyyy年M月" else "MMMM yyyy"
    return month.format(DateTimeFormatter.ofPattern(pattern, locale))
}

private fun formatLocalizedFullDate(date: LocalDate, locale: Locale): String =
    date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))

private fun formatLocalizedShortDate(date: LocalDate, locale: Locale): String {
    val pattern = if (locale.language == Locale.CHINESE.language) "M月d日" else "MMM d"
    return date.format(DateTimeFormatter.ofPattern(pattern, locale))
}

private fun formatLocalizedTime(time: LocalTime, locale: Locale): String =
    time.format(DateTimeFormatter.ofPattern("HH:mm", locale))

private fun formatLocalizedShortDateTime(dt: LocalDateTime, locale: Locale): String {
    val pattern = if (locale.language == Locale.CHINESE.language) "M月d日 HH:mm" else "MMM d HH:mm"
    return dt.format(DateTimeFormatter.ofPattern(pattern, locale))
}

private fun formatLocalizedDateTime(dt: LocalDateTime, locale: Locale): String {
    val pattern = if (locale.language == Locale.CHINESE.language) "yyyy年M月d日 HH:mm" else "MMM d, yyyy HH:mm"
    return dt.format(DateTimeFormatter.ofPattern(pattern, locale))
}
