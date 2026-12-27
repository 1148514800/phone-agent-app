package com.paos.phoneagent

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.AppConnectionStatus
import com.paos.locale.PaosDesign
import com.paos.phoneagent.ui.AlarmResultLink
import com.paos.protocol.SideEffect
import com.paos.transport.binder.AssistantDraftContract
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real discovery, result button, signature check and launcher. A synthetic receipt avoids a write or model request. */
@RunWith(AndroidJUnit4::class)
class AlarmResultLinkE2eTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui get() = instrumentation.uiAutomation
    private val alarm = AssistantDraftContract.ALARM_PACKAGE
    private val slow = InstrumentationRegistry.getArguments().getString("slowEmulator") == "true"

    private fun alarmHome(node: AccessibilityNodeInfo?): Boolean {
        if (node == null || node.packageName != alarm) return false
        if (node.contentDescription?.toString() in setOf("Set an alarm with Phone Agent", "交给手机助手设闹钟") ||
            node.text?.toString() in setOf("Ask AI", "AI 助手")) return true
        return (0 until node.childCount).any { alarmHome(node.getChild(it)) }
    }

    @Test fun savedResultOpensInstalledAlarmAndBackReturnsToAssistant() {
        val app = instrumentation.targetContext.applicationContext as PhoneAgentApplication
        val discovered = runBlocking {
            if (slow) app.gateway.rescanApps(timeoutMs = 120_000L) else app.gateway.rescanApps()
        }
        val target = discovered.single {
            it.appId == "paos.alarm" && it.packageName == alarm && it.status == AppConnectionStatus.CONNECTED
        }
        val receipt = ToolExecutionRecord(
            toolCallId = "alarm-link-test", appId = target.appId, appName = target.appName,
            aapToolName = "alarm.create", modelAlias = "alarm_create", sideEffect = SideEffect.WRITE,
            argumentKeys = emptyList(), status = "SUCCESS", targetGrantScopeKey = target.identity.grantScopeKey
        )
        compose.setContent { PaosDesign { AlarmResultLink(listOf(receipt)) } }
        compose.onNodeWithTag("open_alarm_result").assertIsDisplayed().performClick()
        val timeout = if (slow) 90_000L else 20_000L
        try {
            runBlocking {
                withTimeout(timeout) {
                    while (!alarmHome(ui.rootInActiveWindow)) delay(200)
                }
            }
            assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            runBlocking {
                withTimeout(timeout) {
                    while (ui.rootInActiveWindow?.packageName != app.packageName) delay(200)
                }
            }
            compose.onNodeWithTag("open_alarm_result").assertIsDisplayed()
        } finally {
            if (ui.rootInActiveWindow?.packageName == alarm) {
                ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }
        }
    }
}
