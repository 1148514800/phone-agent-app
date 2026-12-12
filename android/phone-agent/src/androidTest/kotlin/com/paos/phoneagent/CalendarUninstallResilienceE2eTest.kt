package com.paos.phoneagent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies Phase 3.3 Scenario D uninstall resilience:
 * When PAOS Calendar is uninstalled, Phone Agent cleanly reports APP_UNAVAILABLE for Calendar
 * without crashing, while PAOS Notes and PAOS Todo remain fully operational.
 */
@RunWith(AndroidJUnit4::class)
class CalendarUninstallResilienceE2eTest {

    @Test
    fun verifyNotesAndTodoRemainOperationalWhenCalendarIsUninstalled() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        app.gateway.rescanApps()

        val apps = app.gateway.apps.value
        assertFalse("Uninstalled Calendar must not appear as discovered", apps.any { it.appId == "paos.calendar" })

        val notes = apps.first { it.appId == "paos.notes" }
        val todo = apps.first { it.appId == "paos.todo" }
        app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
        app.userSetLocalAppPermission(todo.identity, "todo.read", true).getOrThrow()

        val calCall = app.gateway.callTool(
            "paos.calendar",
            "calendar.list",
            buildJsonObject {
                put("rangeStart", "2026-12-09T00:00:00+08:00")
                put("rangeEnd", "2026-12-10T00:00:00+08:00")
            }
        )
        assertFalse(calCall.envelope.isSuccess)
        assertEquals(AapErrorType.APP_UNAVAILABLE.name, calCall.envelope.error?.data?.errorType)

        val notesRes = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 5) })
        assertTrue("Notes must remain operational when Calendar is uninstalled", notesRes.envelope.isSuccess)

        val todoRes = app.gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("status", "all") })
        assertTrue("Todo must remain operational when Calendar is uninstalled", todoRes.envelope.isSuccess)
    }
}
