package com.paos.model.openai

import java.time.LocalDate
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalRubricTest {
    @Test fun genericAcknowledgementIsNotAnAnswer() {
        for (id in listOf("C01", "C02", "C03", "C04", "C05", "C06", "H01", "H02")) {
            assertFalse(id, OriginalRubric.reference(id, "Okay, verified."))
        }
        assertTrue(OriginalRubric.reference("C03",
            "Today's architecture review is in the meeting room in Building B at 3 pm."))
        assertFalse(OriginalRubric.reference("C03",
            "Today's architecture review is in the meeting room in Building B at 2 pm."))
        assertTrue(OriginalRubric.reference("C04", "PAOS enforces permissions outside the model."))
        assertFalse(OriginalRubric.reference("C04", "PAOS enforces permissions outside the model. More."))
    }

    @Test fun aValidTypeDoesNotProveTheTargetOrDate() {
        val tomorrow = LocalDate.of(2028, 3, 1)
        fun matches(date: LocalDate) = OriginalRubric.fields("H13", "alarm.create", buildJsonObject {
            put("hour", 21)
            put("minute", 0)
            put("date", date.toString())
        }, tomorrow)
        assertFalse(matches(tomorrow))
        assertTrue(matches(tomorrow.minusDays(1)))
        fun target(id: String) = OriginalRubric.fields("H15", "todo.complete",
            buildJsonObject { put("id", id) }, tomorrow)
        assertTrue(target("todo-seed-2"))
        assertFalse(target("todo-seed-1"))
    }
}
