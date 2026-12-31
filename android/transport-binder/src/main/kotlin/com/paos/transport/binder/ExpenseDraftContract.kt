package com.paos.transport.binder

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process

/** A display request, never a write. Only the random handle crosses the Activity boundary. */
object ExpenseDraftContract {
    const val PACKAGE = "com.paos.expense"
    const val TAKE = "takeManualDraft"
    const val CHECK = "checkManualDraft"
    const val LIFETIME_MS = 300_000L
    private const val ACTION = "com.paos.action.REVIEW_MANUAL_EXPENSE"
    private const val HANDLE = "com.paos.review"
    private const val AUTHORITY = "com.paos.phoneagent.grants"
    private val format = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")

    fun verified(context: Context, name: String, pin: String): IdentityVerificationResult.Verified? {
        if (pin.isBlank()) return null
        val target = PackageIdentityVerifier.verifyTargetApp(context, name, pin)
            as? IdentityVerificationResult.Verified ?: return null
        return target.takeIf { context.packageManager.getPackagesForUid(it.identity.uid)?.singleOrNull() == name }
    }

    fun target(context: Context, handle: String): Intent? =
        if (format.matches(handle)) resolve(context)?.putExtra(HANDLE,handle) else null

    fun available(context: Context, pin: String): Boolean = runCatching {
        verified(context,PACKAGE,pin) != null && resolve(context) != null
    }.getOrDefault(false)

    private fun resolve(context: Context): Intent? {
        if (context.packageName != BinderConstants.TRUSTED_GATEWAY_PACKAGE) return null
        val intent = Intent(ACTION).setPackage(PACKAGE)
        val activity = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.takeIf { it.packageName == PACKAGE && it.exported &&
                it.permission == "com.paos.permission.BIND_AGENT_APP" } ?: return null
        return intent.setClassName(PACKAGE, activity.name)
    }

    fun incoming(host: Activity): String? = runCatching {
        val intent = host.intent
        if (host.packageName != PACKAGE || host.callingPackage != BinderConstants.TRUSTED_GATEWAY_PACKAGE ||
            intent.action != ACTION || intent.data != null || intent.clipData != null ||
            intent.extras?.keySet() != setOf(HANDLE)) return null
        intent.getStringExtra(HANDLE)?.takeIf(format::matches)
    }.getOrNull()

    /** Resolve the signed owner, even if another app tried to reserve the provider authority. */
    fun request(context: Context, pin: String, handle: String, method: String): Bundle? = runCatching {
        if (!format.matches(handle) || context.packageName != PACKAGE || method !in setOf(TAKE, CHECK)) return null
        val owner = context.packageManager.resolveContentProvider(AUTHORITY, 0) ?: return null
        val agent = BinderConstants.TRUSTED_GATEWAY_PACKAGE
        if (owner.packageName != agent || owner.applicationInfo.uid == Process.myUid() ||
            verified(context, agent, pin)?.identity?.uid != owner.applicationInfo.uid) return null
        context.contentResolver.call(Uri.parse("content://$AUTHORITY"), method, handle, null)
    }.getOrNull()
}
