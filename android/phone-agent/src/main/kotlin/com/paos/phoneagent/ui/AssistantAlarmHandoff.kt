package com.paos.phoneagent.ui

import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.TrustedAppIdentity
import com.paos.locale.paosPress
import com.paos.phoneagent.BuildConfig
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.R
import com.paos.transport.binder.AssistantDraftContract
import com.paos.transport.binder.AssistantDraftContract.Draft
import com.paos.transport.binder.IdentityVerificationResult
import com.paos.transport.binder.PackageIdentityVerifier

internal fun Activity.readAssistantDraft(): String =
    when (val draft = AssistantDraftContract.readLaunch(this, BuildConfig.PAOS_CERT_SHA256)) {
        Draft.NewAlarm -> getString(R.string.draft_new_alarm)
        is Draft.EventAlarm -> if (draft.leadMinutes == null) {
            getString(R.string.draft_event_wake, draft.eventId)
        } else {
            getString(R.string.draft_event_alarm, draft.eventId, draft.leadMinutes)
        }
        null -> ""
    }

private val alarmWrites = setOf("alarm.create", "alarm.update", "alarm.set_enabled")
private val committed = setOf("SUCCESS", "REPLAYED", "SUCCESS_EGRESS_DENIED")

// Saved but unscheduled is also worth opening. Never infer a write from model prose.
internal fun ToolExecutionRecord.savedAlarmScope(): String? = targetGrantScopeKey?.takeIf {
    it.isNotBlank() && appId == "paos.alarm" && aapToolName in alarmWrites &&
        status in committed && !outcomeUncertain
}

internal fun List<DiscoveredApp>.localAlarm(scope: String): DiscoveredApp? = singleOrNull {
    it.status == AppConnectionStatus.CONNECTED && it.packageName == AssistantDraftContract.ALARM_PACKAGE &&
        it.appId == "paos.alarm" && it.identity.transportKind == TrustedAppIdentity.TRANSPORT_ANDROID_BINDER &&
        it.identity.deviceId == TrustedAppIdentity.LOCAL_DEVICE_ID && it.identity.grantScopeKey == scope
}

/** A disconnected identity can offer a navigation action, never authorize a launch. */
internal fun DiscoveredApp.isCandidateFor(id: String, scope: String?): Boolean =
    (status == AppConnectionStatus.CONNECTED || status == AppConnectionStatus.DISCONNECTED) &&
        appId == id && identity.grantScopeKey == scope &&
        identity.deviceId == TrustedAppIdentity.LOCAL_DEVICE_ID &&
        identity.transportKind == TrustedAppIdentity.TRANSPORT_ANDROID_BINDER

@Composable
internal fun rememberHandoffLauncher(): (String, String, String) -> Unit {
    val context = LocalContext.current
    val gateway = (context.applicationContext as PhoneAgentApplication).gateway
    val coroutine = rememberCoroutineScope()
    val launchJob = remember { androidx.compose.runtime.mutableStateOf<Job?>(null) }
    return launch@{ id, scope, task ->
        if (task.isBlank() || context !is Activity || launchJob.value?.isActive == true) return@launch
        launchJob.value = coroutine.launch {
            val current = withContext(Dispatchers.IO) {
                runCatching { gateway.ensureApps(setOf(id)) }.getOrNull()?.singleOrNull {
                    it.status == AppConnectionStatus.CONNECTED && it.isCandidateFor(id, scope)
                }
            }
            val intent = current?.let { context.packageManager.getLaunchIntentForPackage(it.packageName) }
            if (current == null || intent == null || intent.component?.packageName != current.packageName ||
                current !in gateway.apps.value || runCatching {
                    intent.flags = 0
                    intent.putExtra("com.paos.taskId", task)
                    context.startActivityForResult(intent, 4106)
                    (context.applicationContext as PhoneAgentApplication).handoffLaunched(id)
                }.isFailure
            ) Toast.makeText(context, R.string.home_card_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
internal fun AlarmResultLink(records: List<ToolExecutionRecord>) {
    val scope = records.firstNotNullOfOrNull { it.savedAlarmScope() } ?: return
    val context = LocalContext.current
    val gateway = (context.applicationContext as PhoneAgentApplication).gateway
    val apps by gateway.apps.collectAsState()
    val coroutine = rememberCoroutineScope()
    val launchJob = remember { androidx.compose.runtime.mutableStateOf<Job?>(null) }
    if (apps.none { it.isCandidateFor("paos.alarm", scope) && it.packageName == AssistantDraftContract.ALARM_PACKAGE }) return
    OutlinedButton(
        modifier = Modifier.paosPress().testTag("open_alarm_result"),
        onClick = {
            if (launchJob.value?.isActive != true) launchJob.value = coroutine.launch {
                val current = withContext(Dispatchers.IO) {
                    runCatching { gateway.ensureApps(setOf("paos.alarm")).localAlarm(scope) }.getOrNull()
                }
                if (current == null || current !in gateway.apps.value || !context.openAlarm(current.packageName)) {
                    Toast.makeText(context, R.string.open_alarm_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        }
    ) { Text(stringResource(R.string.open_alarm_result)) }
}

/** Use the ordinary launcher entry, with no extras or implicit authority to edit an alarm. */
private fun Context.openAlarm(target: String): Boolean = runCatching {
    val pin = BuildConfig.PAOS_CERT_SHA256
    if (pin.isBlank() || PackageIdentityVerifier.verifyTargetApp(this, target, pin)
        !is IdentityVerificationResult.Verified) return false
    val launch = packageManager.getLaunchIntentForPackage(target) ?: return false
    if (launch.component?.packageName != target) return false
    // NEW_TASK could simply bring this same Alarm → Agent task forward, leaving Agent on top.
    launch.flags = 0
    startActivity(launch)
    true
}.getOrDefault(false)
