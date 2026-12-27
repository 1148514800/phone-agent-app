package com.paos.transport.binder

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager

/**
 * A foreground, user-initiated shortcut. The recipient renders an editable draft locally.
 * No free-form text, alarm data, calendar content or authority to send/execute crosses this boundary.
 */
object AssistantDraftContract {
    const val ALARM_PACKAGE = "com.paos.alarm"
    const val CALENDAR_PACKAGE = "com.paos.calendar"
    val leadMinutesRange = 1..10_080

    private const val ACTION = "com.paos.action.COMPOSE_ASSISTANT_DRAFT"
    private const val EVENT = "com.paos.eventId"
    private const val MINUTES = "com.paos.leadMinutes"
    private const val ASK_WAKE_TIME = 0
    private val eventFormat = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")

    sealed interface Draft {
        data object NewAlarm : Draft

        /** A null lead asks the user to confirm a wake time instead of assuming an offset. */
        data class EventAlarm(val eventId: String, val leadMinutes: Int?) : Draft
    }

    internal fun decode(caller: String?, eventId: String?, minutes: Int?): Draft? = when {
        caller == ALARM_PACKAGE && eventId == null && minutes == null -> Draft.NewAlarm
        caller != CALENDAR_PACKAGE || eventId == null || !eventFormat.matches(eventId) -> null
        minutes == ASK_WAKE_TIME -> Draft.EventAlarm(eventId, null)
        minutes != null && minutes in leadMinutesRange -> Draft.EventAlarm(eventId, minutes)
        else -> null
    }

    private fun trusted(context: Context, name: String, pin: String): Boolean =
        pin.isNotBlank() && PackageIdentityVerifier.verifyTargetApp(context, name, pin) is IdentityVerificationResult.Verified

    /** Resolve the action first so older, incompatible Agent versions fail visibly in the source app. */
    fun open(context: Context, pin: String, draft: Draft): Boolean = runCatching {
        var host = context
        while (host is ContextWrapper && host !is Activity) host = host.baseContext
        val activity = host as? Activity ?: return false
        val target = BinderConstants.TRUSTED_GATEWAY_PACKAGE
        if (!trusted(activity, target, pin)) return false
        val intent = Intent(ACTION).setPackage(target)
        val handler = activity.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.takeIf { it.packageName == target && it.exported } ?: return false
        intent.setClassName(handler.packageName, handler.name)
        if (draft is Draft.EventAlarm) {
            val minutes = draft.leadMinutes ?: ASK_WAKE_TIME
            if (decode(activity.packageName, draft.eventId, minutes) != draft) return false
            intent.putExtra(EVENT, draft.eventId).putExtra(MINUTES, minutes)
        } else if (activity.packageName != ALARM_PACKAGE) return false
        // A normal startActivity() does not establish an OS-authenticated callingPackage.
        activity.startActivityForResult(intent, 4107)
        true
    }.getOrDefault(false)

    /** Only consume the original launch. An onNewIntent sender may differ from callingPackage. */
    fun readLaunch(activity: Activity, pin: String): Draft? = runCatching {
        val intent = activity.intent ?: return null
        if (intent.action != ACTION || activity.packageName != BinderConstants.TRUSTED_GATEWAY_PACKAGE) return null
        val caller = activity.callingPackage ?: return null
        if (caller != ALARM_PACKAGE && caller != CALENDAR_PACKAGE) return null
        if (!trusted(activity, caller, pin)) return null
        decode(
            caller,
            intent.getStringExtra(EVENT),
            if (intent.hasExtra(MINUTES)) intent.getIntExtra(MINUTES, -1) else null
        )
    }.getOrNull()
}
