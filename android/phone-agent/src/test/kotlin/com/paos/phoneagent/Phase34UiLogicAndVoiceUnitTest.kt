package com.paos.phoneagent

import com.paos.agent.core.ToolExecutionRecord
import com.paos.phoneagent.ui.LocalizedStatusFormatter
import com.paos.phoneagent.ui.MarkdownBlock
import com.paos.phoneagent.ui.SafeMarkdownParser
import com.paos.protocol.SideEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for Phase 3.4 UI logic:
 * - SafeMarkdownParser (headings, lists, code blocks, tables, zero HTML/script execution)
 * - LocalizedStatusFormatter BUSINESS_REJECTED priority
 */
class Phase34UiLogicAndVoiceUnitTest {

    @Test
    fun `SafeMarkdownParser parses headings lists code blocks tables and keeps HTML as literal text`() {
        val md = """
            # Daily Plan
            - Review notes
            1. Sync calendar
            | Task | Priority |
            | --- | --- |
            | Ship v0.4.4 | High |
            ```kotlin
            val ok = true
            ```
            <script>alert('xss')</script>
        """.trimIndent()

        val blocks = SafeMarkdownParser.parse(md)
        assertTrue(blocks[0] is MarkdownBlock.Heading)
        assertEquals(1, (blocks[0] as MarkdownBlock.Heading).level)
        assertTrue(blocks[1] is MarkdownBlock.BulletItem)
        assertTrue(blocks[2] is MarkdownBlock.BulletItem)
        assertTrue(blocks[3] is MarkdownBlock.TableBlock)
        val tbl = blocks[3] as MarkdownBlock.TableBlock
        assertEquals(listOf("Task", "Priority"), tbl.headers)
        assertEquals(listOf(listOf("Ship v0.4.4", "High")), tbl.rows)
        assertTrue(blocks[4] is MarkdownBlock.CodeBlock)
        assertEquals("kotlin", (blocks[4] as MarkdownBlock.CodeBlock).language)
        assertTrue(blocks[5] is MarkdownBlock.Paragraph)
        assertEquals("<script>alert('xss')</script>", (blocks[5] as MarkdownBlock.Paragraph).text)
    }

    @Test
    fun `LocalizedStatusFormatter maps BUSINESS_REJECTED cleanly even when cloudEgressBlocked is true`() {
        val rec = ToolExecutionRecord(
            toolCallId = "tc-biz",
            appId = "paos.calendar",
            appName = "PAOS Calendar",
            aapToolName = "calendar.create",
            modelAlias = "calendar__create",
            sideEffect = SideEffect.WRITE,
            argumentKeys = listOf("title", "startAt", "endAt", "timeZone"),
            status = "BUSINESS_REJECTED",
            cloudEgressBlocked = true,
            outcomeUncertain = false
        )
        assertEquals(
            R.string.tool_status_business_rejected,
            LocalizedStatusFormatter.resolveToolStatusResId(rec)
        )
    }
}
