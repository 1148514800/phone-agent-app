package com.paos.transport.binder

import com.paos.transport.binder.AssistantDraftContract.ALARM_PACKAGE
import com.paos.transport.binder.AssistantDraftContract.CALENDAR_PACKAGE
import com.paos.transport.binder.AssistantDraftContract.Draft
import com.paos.transport.binder.AssistantDraftContract.decode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AssistantDraftContractTest {
    private val eventId = "e05a7fca-1176-47c9-975b-cdf768981724"

    @Test fun sourceCannotClaimAnotherAppsDraft() {
        assertEquals(Draft.NewAlarm, decode(ALARM_PACKAGE, null, null))
        assertNull(decode(ALARM_PACKAGE, eventId, 15))
        assertNull(decode(CALENDAR_PACKAGE, null, null))
        assertNull(decode(null, eventId, 15))
        assertNull(decode("com.paos.notes", eventId, 15))
    }

    @Test fun calendarRequiresAnOpaqueIdAndExplicitOffsetOrWakeChoice() {
        assertEquals(Draft.EventAlarm(eventId, null), decode(CALENDAR_PACKAGE, eventId, 0))
        for (minutes in listOf(1, 15, 30, 60, 10_080)) {
            assertEquals(Draft.EventAlarm(eventId, minutes), decode(CALENDAR_PACKAGE, eventId, minutes))
        }
        for (minutes in listOf(null, -1, 10_081, Int.MAX_VALUE)) {
            assertNull(decode(CALENDAR_PACKAGE, eventId, minutes))
        }
        for (id in listOf(null, "", "meeting", "1-1-1-1-1", eventId + " send", "$eventId\n")) {
            assertNull(decode(CALENDAR_PACKAGE, id, 15))
        }
    }
}
