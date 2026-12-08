package com.paos.phoneagent

import com.paos.phoneagent.voice.SpeechRecognitionEngine
import com.paos.phoneagent.voice.VoiceInputController
import com.paos.phoneagent.voice.VoiceInputPhase
import com.paos.phoneagent.voice.VoiceNoticeCode
import com.paos.phoneagent.voice.VoiceRecognitionBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3.5 Section 2.3 VoiceInputController security unit tests:
 * - Session generation drops late callbacks after cancel / background.
 * - Runtime on-device unavailability NEVER silently switches to online recognition.
 */
class Phase35VoiceSecurityUnitTest {

    private class CapturingEngine(
        var currentBackend: VoiceRecognitionBackend
    ) : SpeechRecognitionEngine {
        var lastPreferOnDevice: Boolean? = null
        var startCount = 0
        var cancelCount = 0
        var onPartialCb: ((String) -> Unit)? = null
        var onFinalCb: ((String) -> Unit)? = null
        var onErrorCb: ((VoiceNoticeCode) -> Unit)? = null

        override fun detectBackend(): VoiceRecognitionBackend = currentBackend
        override fun startListening(
            languageTag: String,
            preferOnDevice: Boolean,
            onReady: () -> Unit,
            onPartial: (String) -> Unit,
            onFinalResult: (String) -> Unit,
            onError: (VoiceNoticeCode) -> Unit
        ) {
            startCount += 1
            lastPreferOnDevice = preferOnDevice
            onPartialCb = onPartial
            onFinalCb = onFinalResult
            onErrorCb = onError
            onReady()
        }
        override fun stopListening() = Unit
        override fun cancel() { cancelCount += 1 }
        override fun release() = Unit
    }

    @Test
    fun `cancel invalidates generation so late partial and final callbacks never mutate composer`() {
        val engine = CapturingEngine(VoiceRecognitionBackend.ON_DEVICE)
        val received = mutableListOf<String>()
        val controller = VoiceInputController(engine) { received.add(it) }

        controller.onMicrophoneClickedWithPermission("zh-CN")
        assertEquals(VoiceInputPhase.LISTENING, controller.state.value.phase)
        val stalePartial = engine.onPartialCb!!
        val staleFinal = engine.onFinalCb!!

        // User cancels or Activity enters background
        controller.cancel()
        assertEquals(VoiceInputPhase.IDLE, controller.state.value.phase)
        assertEquals(1, engine.cancelCount)

        // Late asynchronous callbacks from old SpeechRecognizer session arrive
        stalePartial("迟到的识别草稿")
        staleFinal("迟到的最终识别结果")

        assertTrue("Stale final callback MUST NOT populate composer after cancel", received.isEmpty())
        assertEquals("", controller.state.value.partialTranscript)
        assertEquals(VoiceInputPhase.IDLE, controller.state.value.phase)
    }

    @Test
    fun `on-device unavailable at runtime never silently switches to online recognition`() {
        val engine = CapturingEngine(VoiceRecognitionBackend.ON_DEVICE)
        val controller = VoiceInputController(engine) {}

        controller.onMicrophoneClickedWithPermission("en-US")
        assertEquals(true, engine.lastPreferOnDevice)
        assertEquals(1, engine.startCount)

        // Simulate runtime failure of on-device recognizer while online service exists
        engine.currentBackend = VoiceRecognitionBackend.ONLINE_SERVICE
        engine.onErrorCb!!.invoke(VoiceNoticeCode.SERVICE_UNAVAILABLE)

        assertEquals("Must NOT auto-start online engine", 1, engine.startCount)
        assertEquals(VoiceInputPhase.IDLE, controller.state.value.phase)
        assertEquals(VoiceNoticeCode.SERVICE_UNAVAILABLE, controller.state.value.noticeCode)
        assertFalse(controller.state.value.pendingOnlineConsent)

        // Next user tap must explicitly ask for online consent before starting
        controller.onMicrophoneClickedWithPermission("en-US")
        assertEquals("Must wait for explicit online consent", 1, engine.startCount)
        assertTrue(controller.state.value.pendingOnlineConsent)
    }
}
