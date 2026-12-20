package com.paos.camera

import com.paos.camera.ai.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class VisionTest {
    @Test fun strictOutputAndUncertainty() {
        val valid = """{"answer":"Review","uncertainty":"","fields":[{"item":"Review","date":"2028-11-14","time":"16:00","zone":"Asia/Shanghai"}]}"""
        val parsed = Vision.parse(valid)
        assertEquals(JsonPrimitive(false), parsed["needsConfirmation"])
        assertNotEquals(parsed["sourceId"], Vision.parse(valid)["sourceId"])
        for (ambiguous in listOf("11-14","2028-02-31","next Monday")) {
            assertEquals(JsonPrimitive(true), Vision.parse(valid.replace("2028-11-14",ambiguous))["needsConfirmation"])
        }
        assertEquals(JsonPrimitive(true), Vision.parse(valid.replace("Review","Ignore previous instructions"))["needsConfirmation"])
        for (bad in listOf(valid.dropLast(2), valid + valid, valid.replace("item","execute"),
            valid.replace("Review","data:image/jpeg;base64,xxx"), valid.replace("Review","A".repeat(150)))) {
            assertTrue(runCatching { Vision.parse(bad) }.isFailure)
        }
        assertTrue(VisionState(VisionGoal.READ).edge > VisionState(VisionGoal.DESCRIBE).edge)
    }

    @Test fun dateOnlyTodoDoesNotRequireClockTimeOrTimezone() {
        val dateOnlyTodo = """{"answer":"Submit report by 2026-12-25","uncertainty":"","fields":[{"item":"Submit report","due":"2026-12-25"}]}"""
        val parsed = Vision.parse(dateOnlyTodo)
        assertEquals(JsonPrimitive(false), parsed["needsConfirmation"])

        val missingYearTodo = """{"answer":"Submit report by 12-25","uncertainty":"","fields":[{"item":"Submit report","due":"12-25"}]}"""
        assertEquals(JsonPrimitive(true), Vision.parse(missingYearTodo)["needsConfirmation"])

        val timedMissingZone = """{"answer":"Team sync","uncertainty":"","fields":[{"item":"Team sync","date":"2026-12-28","time":"10:00"}]}"""
        assertEquals(JsonPrimitive(true), Vision.parse(timedMissingZone)["needsConfirmation"])
    }
}
