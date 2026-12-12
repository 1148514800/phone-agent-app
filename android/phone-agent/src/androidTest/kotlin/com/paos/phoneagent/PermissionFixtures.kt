package com.paos.phoneagent

import com.paos.gateway.AppConnectionStatus

/** Establish real user provenance for the three business apps, never delete permissions. */
internal suspend fun PhoneAgentApplication.grantFirstPartyReadWriteForTest() {
    val apps = gateway.rescanApps()
    for (name in listOf("notes", "todo", "calendar")) {
        val app = apps.single { it.appId == "paos.$name" && it.status == AppConnectionStatus.CONNECTED }
        userSetLocalAppPermission(app.identity, "$name.read", true).getOrThrow()
        userSetLocalAppPermission(app.identity, "$name.write", true).getOrThrow()
    }
}
