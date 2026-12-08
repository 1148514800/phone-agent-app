package com.paos.phoneagent

import com.paos.agent.core.ToolExecutionRecord
import com.paos.phoneagent.ui.LocalizedStatusFormatter
import com.paos.phoneagent.ui.MarkdownBlock
import com.paos.phoneagent.ui.SafeMarkdownParser
import com.paos.phoneagent.voice.SpeechRecognitionEngine
import com.paos.phoneagent.voice.VoiceInputController
import com.paos.phoneagent.voice.VoiceInputPhase
import com.paos.phoneagent.voice.VoiceNoticeCode
import com.paos.phoneagent.voice.VoiceRecognitionBackend
import com.paos.protocol.SideEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for Phase 3.4 UI logic:
 * - SafeMarkdownParser (headings, lists, code blocks, tables, zero HTML/script execution)
 * - VoiceInputController (on-device priority, online consent gate, permission denied, unavailable fallback,
 *   transcript fills input only & never auto-sends, cancel)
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
    fun `VoiceInputController handles on-device recognition, online consent, denial, cancel and unavailable fallback`() {
        val delivered = mutableListOf<String>()
        var fakeBackend = VoiceRecognitionBackend.ON_DEVICE
        var lastOnFinal: ((String) -> Unit)? = null
        var cancelledCount = 0

        val fakeEngine = object : SpeechRecognitionEngine {
            override fun detectBackend() = fakeBackend
            override fun startListening(
                languageTag: String,
                preferOnDevice: Boolean,
                onReady: () -> Unit,
                onPartial: (String) -> Unit,
                onFinalResult: (String) -> Unit,
                onError: (VoiceNoticeCode) -> Unit
            ) {
                lastOnFinal = onFinalResult
                onReady()
                onPartial("Partial speech")
            }
            override fun stopListening() = Unit
            override fun cancel() { cancelledCount += 1 }
            override fun release() = Unit
        }

        val controller = VoiceInputController(fakeEngine) { delivered += it }

        // 1. Permission denied -> clean notice
        controller.onPermissionDenied()
        assertEquals(VoiceNoticeCode.PERMISSION_DENIED, controller.state.value.noticeCode)
        assertFalse(controller.state.value.isActive)

        // 2. On-device recognition -> listens, receives partial, delivers transcript only on final
        controller.onMicrophoneClickedWithPermission("zh-CN")
        assertEquals(VoiceInputPhase.LISTENING, controller.state.value.phase)
        assertEquals("Partial speech", controller.state.value.partialTranscript)
        lastOnFinal!!.invoke("帮我安排明天会议")
        assertEquals(VoiceInputPhase.IDLE, controller.state.value.phase)
        assertEquals(listOf("帮我安排明天会议"), delivered)

        // 3. Cancel mid-listening -> resets cleanly without delivering transcript
        controller.onMicrophoneClickedWithPermission("en-US")
        assertTrue(controller.state.value.isActive)
        controller.cancel()
        assertFalse(controller.state.value.isActive)
        assertTrue(cancelledCount >= 1)
        assertEquals(1, delivered.size)

        // 4. Online-only device -> MUST ask consent first before starting
        fakeBackend = VoiceRecognitionBackend.ONLINE_SERVICE
        controller.onMicrophoneClickedWithPermission("zh-CN")
        assertTrue(controller.state.value.pendingOnlineConsent)
        assertFalse(controller.state.value.isActive)
        controller.resolveOnlineConsent(false)
        assertFalse(controller.state.value.pendingOnlineConsent)
        assertFalse(controller.state.value.isActive)

        // Agreeing starts listening
        controller.onMicrophoneClickedWithPermission("zh-CN")
        controller.resolveOnlineConsent(true)
        assertTrue(controller.state.value.isActive)
        controller.cancel()

        // 5. Unavailable service -> graceful fallback notice
        fakeBackend = VoiceRecognitionBackend.UNAVAILABLE
        controller.onMicrophoneClickedWithPermission("zh-CN")
        assertEquals(VoiceNoticeCode.SERVICE_UNAVAILABLE, controller.state.value.noticeCode)
        assertNull(controller.state.value.partialTranscript.ifBlank { null })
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
