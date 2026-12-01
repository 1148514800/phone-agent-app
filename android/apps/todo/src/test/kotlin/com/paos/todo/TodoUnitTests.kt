package com.paos.todo

import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.todo.agent.TodoToolsFactory
import com.paos.todo.data.TodoValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoUnitTests {

    @Test
    fun appMetadataIsStableAndPlatformIndependent() {
        assertEquals("paos.todo", TodoToolsFactory.APP_ID)
        assertEquals("PAOS Todo", TodoToolsFactory.APP_NAME)
        assertEquals("todo.read", TodoToolsFactory.PERM_READ)
        assertEquals("todo.write", TodoToolsFactory.PERM_WRITE)
    }

    @Test
    fun validatesDueDatePriorityAndStatusStrictly() {
        assertNull(TodoValues.validateOptionalDueDate(null))
        assertNull(TodoValues.validateOptionalDueDate("   "))
        assertEquals("2026-12-01", TodoValues.validateOptionalDueDate("2026-12-01"))
        assertEquals("2028-02-29", TodoValues.validateOptionalDueDate("2028-02-29")) // leap year

        // Reject invalid calendar dates and non-ISO strings
        for (bad in listOf("2026-02-30", "2026-13-01", "2026-12-1", "today", "12/01/2026")) {
            var rejected = false
            try {
                TodoValues.validateOptionalDueDate(bad)
            } catch (e: AapException) {
                rejected = (e.errorType == AapErrorType.INVALID_ARGUMENTS)
            }
            assertTrue("Expected invalid dueDate '$bad' to be rejected", rejected)
        }

        assertEquals("normal", TodoValues.validatePriority(null))
        assertEquals("high", TodoValues.validatePriority("HIGH"))
        assertEquals("low", TodoValues.validatePriority("low"))

        var badPriority = false
        try {
            TodoValues.validatePriority("urgent")
        } catch (e: AapException) {
            badPriority = (e.errorType == AapErrorType.INVALID_ARGUMENTS)
        }
        assertTrue(badPriority)

        assertEquals("all", TodoValues.validateFilterStatus(null))
        assertEquals("pending", TodoValues.validateFilterStatus("pending"))
        assertEquals("completed", TodoValues.validateFilterStatus("completed"))
    }
}
