package com.paos.transport.binder

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** Foreground shortcut for one selected image. No upload or tool authority crosses this boundary. */
object ReceiptImageContract {
    private const val ACTION = "com.paos.action.REVIEW_RECEIPT"
    private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val senders = setOf("com.paos.camera", "com.paos.gallery")

    private fun verified(context: Context, name: String, pin: String) =
        if (pin.isBlank()) null else PackageIdentityVerifier.verifyTargetApp(
            context, name, pin
        ) as? IdentityVerificationResult.Verified

    /** Resolve first to reject older versions. No chooser, filename, OCR text or permanent grants. */
    fun open(context: Context, pin: String, uri: Uri): Boolean = runCatching {
        var host = context
        while (host is ContextWrapper && host !is Activity) host = host.baseContext
        val activity = host as? Activity ?: return false
        if (activity.packageName !in senders || !validUri(uri)) return false
        val agent = BinderConstants.TRUSTED_GATEWAY_PACKAGE
        verified(activity, agent, pin) ?: return false
        val intent = Intent(ACTION).setPackage(agent)
        val receiver = activity.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.takeIf { it.packageName == agent && it.exported } ?: return false
        intent.setClassName(agent, receiver.name)
        intent.clipData = ClipData.newRawUri(null, uri)
        activity.startActivityForResult(intent.addFlags(READ), 4108)
        true
    }.getOrDefault(false)

    class Selection internal constructor(
        val uri: Uri, val sender: IdentityVerificationResult.Verified
    ) {
        fun current(context: Context, pin: String): Boolean =
            verified(context, sender.identity.packageName, pin) == sender
    }

    /** As with AssistantDraftContract, callingPackage authenticates only the original launch. */
    fun readLaunch(activity: Activity, pin: String): Selection? = runCatching {
        val intent = activity.intent ?: return null
        if (intent.action != ACTION || activity.packageName != BinderConstants.TRUSTED_GATEWAY_PACKAGE ||
            intent.data != null || intent.flags and READ == 0 ||
            intent.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION) != 0
        ) return null
        val caller = activity.callingPackage?.takeIf { it in senders } ?: return null
        val identity = verified(activity, caller, pin) ?: return null
        val clip = intent.clipData?.takeIf { it.itemCount == 1 } ?: return null
        val item = clip.getItemAt(0)
        if (item.intent != null || item.text != null || item.htmlText != null) return null
        Selection(item.uri?.takeIf(::validUri) ?: return null, identity)
    }.getOrNull()

    private fun validUri(uri: Uri) = uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
        uri.toString().length <= 2048
}
