package com.paos.phoneagent

import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.paos.transport.binder.ExpenseDraftContract as Draft
import com.paos.gateway.AppConnectionStatus

/** Read-only recheck for deferred local writes. The caller cannot select another app's grants. */
class GrantCheckProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val app = context!!.applicationContext as PhoneAgentApplication
        val pkg = callingPackage ?: return Bundle.EMPTY
        if (method == Draft.TAKE || method == Draft.CHECK) {
            if (pkg != Draft.PACKAGE || extras != null) return Bundle.EMPTY
            val caller = Draft.verified(app,pkg,BuildConfig.PAOS_CERT_SHA256) ?: return Bundle.EMPTY
            if (caller.identity.uid != Binder.getCallingUid()) return Bundle.EMPTY
            return app.manualDrafts.access(method,arg,caller)
        }
        if (method != "check" || app.packageManager.checkSignatures(android.os.Process.myUid(),
                Binder.getCallingUid()) != PackageManager.SIGNATURE_MATCH) return Bundle.EMPTY
        val route = app.gateway.apps.value.singleOrNull {
            it.packageName == pkg && it.status == AppConnectionStatus.CONNECTED &&
                it.instanceGeneration != null && it.instanceGeneration == extras?.getString("instance")
        } ?: return Bundle.EMPTY
        val grants = app.gateway.effectiveGrantsFor(route.identity)
        if (arg !in grants || extras?.getString("base") !in grants) return Bundle.EMPTY
        val prefs = app.getSharedPreferences("grant_revocations", 0)
        val scope = route.identity.grantScopeKey
        val revoked = listOf("*", arg, extras?.getString("base")).maxOf { prefs.getLong("$scope/$it", 0) }
        return Bundle().apply { putBoolean("allowed", revoked < (extras?.getLong("issued") ?: 0)) }
    }
    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(u: Uri) = null
    override fun insert(u: Uri, v: ContentValues?) = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
