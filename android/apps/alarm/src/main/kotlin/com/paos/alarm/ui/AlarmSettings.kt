package com.paos.alarm.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.alarm.R
import com.paos.alarm.ring.AccessPage
import com.paos.alarm.ring.AccessState
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguagePickerDialog

internal fun AccessState.primaryIssue(): Int? = when {
    !exact -> R.string.alarm_exact_missing
    !notifications -> R.string.alarm_notifications_missing
    !channelEnabled -> R.string.alarm_channel_blocked
    !channel -> R.string.alarm_channel_low
    alarmMuted -> R.string.alarm_muted
    backgroundRestricted -> R.string.alarm_restricted
    !fullScreen -> R.string.alarm_no_fullscreen
    else -> null
}

@Composable
internal fun AlarmSettings(
    access: AccessState,
    onBack: () -> Unit,
    onOpen: (AccessPage) -> Unit
) {
    var languages by remember { mutableStateOf(false) }
    Scaffold(topBar = { AlarmHeader(stringResource(R.string.alarm_settings), onBack) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(16.dp)
                    .testTag("alarm_settings_screen"),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    stringResource(R.string.alarm_check),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                AlarmSection {
                    if (Build.VERSION.SDK_INT >= 31) {
                        AccessCheck(AccessPage.EXACT, R.string.alarm_exact, access.exact,
                            R.string.alarm_exact_missing, onOpen)
                    }
                    AccessCheck(AccessPage.NOTIFICATIONS, R.string.alarm_notifications, access.notifications,
                        R.string.alarm_notifications_missing, onOpen)
                    AccessCheck(AccessPage.CHANNEL, R.string.alarm_channel, access.channel,
                        if (access.channelEnabled) R.string.alarm_channel_low else R.string.alarm_channel_blocked, onOpen)
                    if (Build.VERSION.SDK_INT >= 34) {
                        AccessCheck(AccessPage.FULL_SCREEN, R.string.alarm_fullscreen, access.fullScreen,
                            R.string.alarm_no_fullscreen, onOpen)
                    }
                    AccessCheck(AccessPage.SOUND, R.string.alarm_system_volume, !access.alarmMuted,
                        R.string.alarm_muted, onOpen)
                    AccessCheck(AccessPage.DND, R.string.alarm_dnd, !access.dnd,
                        R.string.alarm_check_dnd, onOpen)
                }
                AlarmSection {
                    if (Build.VERSION.SDK_INT >= 28) {
                        AccessCheck(AccessPage.APP, R.string.alarm_background, !access.backgroundRestricted,
                            R.string.alarm_restricted, onOpen)
                    }
                    AccessCheck(AccessPage.BATTERY, R.string.alarm_battery, access.batteryExempt,
                        R.string.alarm_battery_managed, onOpen)
                }
                AlarmSection {
                    AlarmAction(
                        Icons.Default.Language, stringResource(R.string.alarm_language),
                        onClick = { languages = true },
                        modifier = Modifier.testTag("alarm_language"),
                        value = stringResource(AppLocaleManager.currentOption().labelRes)
                    )
                }
            }
        }
    }
    if (languages) {
        LanguagePickerDialog(
            selected = AppLocaleManager.currentOption(),
            onSelect = { AppLocaleManager.applyOption(it) },
            onDismiss = { languages = false }
        )
    }
}

@Composable
private fun AccessCheck(
    page: AccessPage,
    title: Int,
    ok: Boolean,
    warning: Int,
    onOpen: (AccessPage) -> Unit
) {
    val name = stringResource(title)
    val status = stringResource(if (ok) R.string.alarm_check_ok else warning)
    AlarmAction(
        icon = if (ok) Icons.Default.CheckCircle else Icons.Default.WarningAmber,
        title = name,
        modifier = Modifier.testTag("alarm_check_${page.name}").semantics {
            if (ok) stateDescription = status
        },
        value = status.takeUnless { ok },
        tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
        onClick = { onOpen(page) }
    )
}
