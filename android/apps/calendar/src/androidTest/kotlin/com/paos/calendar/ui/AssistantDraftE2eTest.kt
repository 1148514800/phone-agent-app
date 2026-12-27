package com.paos.calendar.ui

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.calendar.BuildConfig
import com.paos.transport.binder.AssistantDraftContract
import com.paos.transport.binder.BinderConstants
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires the matching signed Phone Agent APK, unlocked screen and no pending system dialogs. */
@RunWith(AndroidJUnit4::class)
class AssistantDraftE2eTest {
    private val ui = InstrumentationRegistry.getInstrumentation().uiAutomation

    private fun editableHasEvent(node: AccessibilityNodeInfo?, eventId: String): Boolean {
        if (node == null || node.packageName != BinderConstants.TRUSTED_GATEWAY_PACKAGE) return false
        if (node.isEditable && node.isEnabled && node.text?.contains(eventId) == true &&
            node.text?.contains("47") == true) return true
        return (0 until node.childCount).any { editableHasEvent(node.getChild(it), eventId) }
    }

    @Test fun signedCalendarLaunchLeavesAnEditableUnsentDraft() = runBlocking {
        val id = UUID.randomUUID().toString()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertTrue(AssistantDraftContract.open(
                    it, BuildConfig.PAOS_CERT_SHA256, AssistantDraftContract.Draft.EventAlarm(id, 47)
                ))
            }
            try {
                // Opt in only for emulators without hardware virtualization. No Binder or tool deadline changes.
                val slow = InstrumentationRegistry.getArguments().getString("slowEmulator") == "true"
                withTimeout(if (slow) 90_000L else 20_000L) {
                    while (!editableHasEvent(ui.rootInActiveWindow, id)) delay(200)
                }
                delay(500)
                assertTrue(editableHasEvent(ui.rootInActiveWindow, id))
            } finally {
                if (ui.rootInActiveWindow?.packageName == BinderConstants.TRUSTED_GATEWAY_PACKAGE) {
                    ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                }
            }
        }
    }
}
