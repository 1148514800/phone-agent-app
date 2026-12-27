package com.paos.alarm

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.alarm.ui.MainActivity
import com.paos.transport.binder.BinderConstants
import com.paos.transport.binder.IdentityVerificationResult
import com.paos.transport.binder.PackageIdentityVerifier
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Installed, matching signed APKs, unlocked dedicated emulator. Never sends the draft. */
@RunWith(AndroidJUnit4::class)
class AlarmDraftE2eTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui get() = instrumentation.uiAutomation
    private val assistant = BinderConstants.TRUSTED_GATEWAY_PACKAGE
    private val timeout = if (InstrumentationRegistry.getArguments().getString("slowEmulator") == "true")
        90_000L else 20_000L

    private fun editable(node: AccessibilityNodeInfo?, expected: Set<String>): AccessibilityNodeInfo? {
        if (node == null || node.packageName != assistant) return null
        if (node.isEditable && node.isEnabled && node.text?.toString() in expected) return node
        return (0 until node.childCount).firstNotNullOfOrNull { editable(node.getChild(it), expected) }
    }

    private fun waitForDraft(vararg expected: String) = runBlocking {
        val values = expected.toSet()
        withTimeout(timeout) {
            var draft = editable(ui.rootInActiveWindow, values)
            while (draft == null) {
                delay(200)
                draft = editable(ui.rootInActiveWindow, values)
            }
            checkNotNull(draft)
        }
    }

    @Test fun signedAssistantOpensEditableDraftAndCancelReturnsToAlarmWithoutWrites() {
        val app = instrumentation.targetContext.applicationContext as AlarmApplication
        assertTrue(PackageIdentityVerifier.verifyTargetApp(app, assistant, BuildConfig.PAOS_CERT_SHA256)
            is IdentityVerificationResult.Verified)
        fun revisions() = runBlocking { app.repository.observe().first().associate { it.id to it.revision } }
        val before = revisions()
        compose.onNodeWithTag("alarm_assistant").assertIsDisplayed().performClick()
        try {
            val draft = waitForDraft("Help me set an alarm.", "请帮我设置一个闹钟。")
            val edit = "PAOS draft 07:45"
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, edit)
            }
            assertTrue(draft.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            waitForDraft(edit)
            assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            runBlocking {
                withTimeout(timeout) {
                    while (ui.rootInActiveWindow?.packageName != app.packageName) delay(200)
                }
            }
            compose.onNodeWithTag("alarm_assistant").assertIsDisplayed()
            assertTrue("Draft cancellation changed an alarm", before == revisions())
        } finally {
            if (ui.rootInActiveWindow?.packageName == assistant) {
                ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }
        }
    }
}
