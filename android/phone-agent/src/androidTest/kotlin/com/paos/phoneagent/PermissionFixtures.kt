package com.paos.phoneagent

import com.paos.agent.core.CloudEgressDataScope
import com.paos.gateway.AppConnectionStatus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME

/** Establish real user provenance for the three business apps, never delete permissions. */
internal suspend fun PhoneAgentApplication.grantFirstPartyReadWriteForTest() {
    val apps = gateway.rescanApps()
    for (name in listOf("notes", "todo", "calendar")) {
        val app = apps.single { it.appId == "paos.$name" && it.status == AppConnectionStatus.CONNECTED }
        userSetLocalAppPermission(app.identity, "$name.read", true).getOrThrow()
        userSetLocalAppPermission(app.identity, "$name.write", true).getOrThrow()
    }
}

internal suspend fun PhoneAgentApplication.grantFirstPartyEgressForTest(fingerprint: String) {
    for (id in listOf("paos.notes", "paos.todo", "paos.calendar")) {
        val key = gateway.apps.value.single { it.appId == id }.identity.grantScopeKey
        userSetCloudEgress(key, fingerprint, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
        userSetCloudEgress(key, fingerprint, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
    }
}

// Keep previous runs' events intact and find a day with no pre-existing conflicts.
internal suspend fun PhoneAgentApplication.emptyCalendarDay(zone: ZoneId, daysAhead: Long): LocalDate {
    val first = LocalDate.now(zone).plusDays(daysAhead)
    for (offset in 0L..30L) {
        val date = first.plusDays(offset)
        val result = gateway.callTool("paos.calendar", "calendar.list", buildJsonObject {
            put("rangeStart", date.atStartOfDay(zone).format(ISO_OFFSET_DATE_TIME))
            put("rangeEnd", date.plusDays(1).atStartOfDay(zone).format(ISO_OFFSET_DATE_TIME))
        }).envelope
        check(result.isSuccess) { "Could not query calendar for $date" }
        if (result.result!!["output"]!!.jsonObject["items"]!!.jsonArray.isEmpty()) return date
    }
    error("No empty test day within 31 days of $first")
}

internal suspend fun PhoneAgentApplication.countTodosWithTitle(title: String): Int {
    var count = 0
    var offset = 0
    while (true) {
        val page = gateway.callTool("paos.todo", "todo.list", buildJsonObject {
            put("status", "all")
            put("limit", 50)
            put("offset", offset)
        }).envelope.result!!["output"]!!.jsonObject
        count += page.getValue("items").jsonArray.count { it.jsonObject.getValue("title").jsonPrimitive.content == title }
        val next = page["nextOffset"]?.jsonPrimitive?.intOrNull ?: return count
        check(next > offset)
        offset = next
    }
}
