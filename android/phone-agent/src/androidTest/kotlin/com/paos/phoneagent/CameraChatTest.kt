package com.paos.phoneagent

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.paos.agent.core.CloudEgressDataScope
import com.paos.gateway.AppConnectionStatus
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.session.pendingHandoff
import com.paos.phoneagent.ui.MainActivity
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*

class CameraChatTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun chatOpensVerifiedTargetAndRejectsFalseCompletion() {
        Assume.assumeTrue(android.os.Build.HARDWARE == "ranchu")
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway
        val turn = AtomicInteger()
        compose.waitUntil(12000) { gateway.apps.value.any { it.appId == "paos.camera" && it.status == AppConnectionStatus.CONNECTED } }
        val target = gateway.apps.value.single { it.appId == "paos.camera" }
        LoopbackMockHttpServer {
            200 to if (turn.getAndIncrement() == 0)
                """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","tool_calls":[{"id":"prep","type":"function","function":{"name":"camera__prepare","arguments":"{\"intent\":\"夜景保留高光\"}"}}]}}]}"""
            else """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Photo already taken"}}]}"""
        }.use { server ->
            val cfg = ModelProviderConfig(providerName = "CameraTest", baseUrl = server.baseUrl,
                modelId = "fixture", timeoutMs = 15000, maxOutputTokens = 256, allowInsecureHttpForTests = true)
            check(app.modelConfigStore.saveConfig(cfg, "sk-test-fixture").isSuccess)
            runBlocking {
                for (p in listOf("camera.read", "camera.write")) app.userSetLocalAppPermission(target.identity, p, true).getOrThrow()
                app.userSetCloudEgress(target.identity.grantScopeKey, cfg.computeFingerprint(), CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
            }
            app.sessionController.startNewChat()
            fun click(tag: String) {
                compose.waitUntil(12000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag(tag).performClick()
            }
            compose.onNodeWithTag("input_chat_message").performTextInput("Prepare a night photo")
            click("btn_send_chat")
            click("btn_approve_action")
            compose.waitUntil(12000) { app.sessionController.messages.value.lastOrNull()?.toolRecords?.pendingHandoff() != null }
            val msg = app.sessionController.messages.value.last()
            val id = msg.toolRecords.pendingHandoff()!!.businessObjectId!!
            val args = buildJsonObject { put("taskId", id) }
            try {
                check(id in msg.text && "already taken" !in msg.text)
                click("open_handoff_paos.camera")
                runBlocking {
                    withTimeout(10000) {
                        while (gateway.callTool(target.appId, "camera.get_task_result", args)
                            .envelope.result?.get("output")?.jsonObject?.get("status") != JsonPrimitive("WAITING_ANALYSIS")) delay(200)
                    }
                }
            } finally {
                runBlocking { gateway.callTool(target.appId, "camera.cancel_task", args, UUID.randomUUID().toString()) }
            }
        }
    }
}
