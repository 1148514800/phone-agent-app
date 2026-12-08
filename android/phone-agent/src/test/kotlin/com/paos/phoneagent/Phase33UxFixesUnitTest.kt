package com.paos.phoneagent

import com.paos.agent.core.AgentSystemPrompt
import com.paos.agent.core.ToolExecutionRecord
import com.paos.phoneagent.security.TransientApiKeyDraftStore
import com.paos.phoneagent.ui.LocalizedStatusFormatter
import com.paos.protocol.SideEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Unit tests covering Phase 3.3 Section 10 UX fixes and Section 8 generic device time context.
 */
class Phase33UxFixesUnitTest {

    @Test
    fun `Fix 10_1 SUCCESS_EGRESS_DENIED takes priority over cloudEgressBlocked in tool status formatting`() {
        val rec = ToolExecutionRecord(
            toolCallId = "tc-1",
            appId = "paos.calendar",
            appName = "PAOS Calendar",
            aapToolName = "calendar.create",
            modelAlias = "calendar__create",
            sideEffect = SideEffect.WRITE,
            argumentKeys = listOf("title", "startAt", "endAt", "timeZone"),
            status = "SUCCESS_EGRESS_DENIED",
            durationMs = 42L,
            cloudEgressBlocked = true,
            outcomeUncertain = false
        )
        assertEquals(
            R.string.tool_status_success_egress_denied,
            LocalizedStatusFormatter.resolveToolStatusResId(rec)
        )

        // Pure read-egress block (not SUCCESS_EGRESS_DENIED) still resolves to tool_status_egress_blocked
        val blockedRead = rec.copy(
            aapToolName = "calendar.list",
            modelAlias = "calendar__list",
            sideEffect = SideEffect.READ_ONLY,
            status = "SUCCESS",
            cloudEgressBlocked = true
        )
        assertEquals(
            R.string.tool_status_egress_blocked,
            LocalizedStatusFormatter.resolveToolStatusResId(blockedRead)
        )

        // Outcome uncertain takes highest priority
        val uncertain = rec.copy(outcomeUncertain = true)
        assertEquals(
            R.string.tool_status_outcome_unknown,
            LocalizedStatusFormatter.resolveToolStatusResId(uncertain)
        )
    }

    @Test
    fun `Fix 10_2 TransientApiKeyDraftStore keeps unsaved API key in RAM only and zeroes on clear`() {
        val store = TransientApiKeyDraftStore()
        assertEquals("", store.peek())

        store.update("sk-live-ephemeral-draft-12345")
        assertEquals("sk-live-ephemeral-draft-12345", store.peek())

        store.clear()
        assertEquals("", store.peek())
    }

    @Test
    fun `Section 8 AgentSystemPrompt provides minimal generic device date time and IANA timezone without Calendar hardcoding`() {
        val fixed = ZonedDateTime.parse("2026-12-09T09:30:00+08:00[Asia/Shanghai]")
        val prompt = AgentSystemPrompt.build(
            providerName = "TestCloud",
            modelId = "test-model",
            availableTools = emptyList(),
            localDateIso = "2026-12-09",
            nowZoned = fixed,
            timeZoneId = ZoneId.of("Asia/Shanghai").id
        )
        assertTrue("Prompt should include device ISO-8601 offset datetime", prompt.contains("2026-12-09T09:30:00+08:00"))
        assertTrue("Prompt should include device IANA timezone", prompt.contains("Asia/Shanghai"))
        assertFalse(
            "AgentSystemPrompt MUST NOT hardcode Calendar-specific app or tool names",
            prompt.contains("paos.calendar") || prompt.contains("calendar.create")
        )
    }
}
