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

    @Test fun resumeUsesOriginalRequestAndRejectsPendingResult() {
        Assume.assumeTrue(android.os.Build.HARDWARE == "ranchu")
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val session = app.sessionController
        val gateway = app.gateway
        compose.waitUntil(12000) { gateway.apps.value.any { it.appId == "paos.camera" && it.status == AppConnectionStatus.CONNECTED } }
        val target = gateway.apps.value.single { it.appId == "paos.camera" }
        var id = ""
        val question = "Read my test chart"
        LoopbackMockHttpServer {
            val name = if (id.isEmpty()) "camera__prepare_vision" else "camera__get_vision_result"
            val args = if (id.isEmpty()) """{"intent":"Read chart","goal":"READ"}""" else """{"taskId":"$id"}"""
            200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","tool_calls":[{"id":"$name","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(args)}}}]}}]}"""
        }.use { server ->
            val cfg = ModelProviderConfig("VisionTest", server.baseUrl, "fixture", allowInsecureHttpForTests = true)
            check(app.modelConfigStore.saveConfig(cfg, "sk-test-fixture").isSuccess)
            runBlocking {
                for (p in listOf("camera.read","camera.write","camera.vision"))
                    app.userSetLocalAppPermission(target.identity,p,true).getOrThrow()
                app.userSetCloudEgress(target.identity.grantScopeKey,cfg.computeFingerprint(),CloudEgressDataScope.APP_SUMMARY,true).getOrThrow()
            }
            session.startNewChat()
            fun click(tag: String) {
                compose.waitUntil(12000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag(tag).performClick()
            }
            compose.onNodeWithTag("input_chat_message").performTextInput(question)
            click("btn_send_chat")
            click("btn_approve_action")
            compose.waitUntil(12000) { session.messages.value.lastOrNull()?.toolRecords?.pendingHandoff() != null }
            id = session.messages.value.last().toolRecords.pendingHandoff()!!.businessObjectId!!
            try {
                click("resume_handoff_paos.camera")
                click("btn_egress_deny")
                compose.waitUntil(12000) { session.messages.value.last().isError }
                check(server.capturedRequests.size == 2)
                check(server.capturedRequests.last().body.let { id in it && question in it })
            } finally {
                runBlocking { gateway.callTool(target.appId,"camera.cancel_task",buildJsonObject { put("taskId",id) },UUID.randomUUID().toString()) }
            }
        }
    }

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
                for (p in listOf("camera.read", "camera.write", "camera.control", "camera.analyze")) app.userSetLocalAppPermission(target.identity, p, true).getOrThrow()
                app.userSetCloudEgress(target.identity.grantScopeKey, cfg.computeFingerprint(), CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
            }
            val earlier = runBlocking {
                gateway.callTool(target.appId, "camera.prepare", buildJsonObject { put("intent", "earlier") }, UUID.randomUUID().toString())
                    .envelope.result!!.getValue("output").jsonObject.getValue("taskId")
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
                val command = JsonObject(args + ("iso" to JsonPrimitive(200)))
                runBlocking {
                    suspend fun enqueue(tool: String, body: JsonObject) =
                        gateway.callTool(target.appId, "camera.$tool", body, UUID.randomUUID().toString()).envelope
                    check(enqueue("set_parameters", JsonObject(command + ("autoIso" to JsonPrimitive(true)))).isError)
                    check(enqueue("set_parameters", JsonObject(args + ("iso" to JsonPrimitive(-1)))).isError)
                    check(enqueue("apply_policy", JsonObject(args + ("goal" to JsonPrimitive("NATURAL_COLOR")))).isSuccess)
                    app.userSetLocalAppPermission(target.identity, "camera.control", false).getOrThrow()
                    check(enqueue("set_parameters", command).isError)
                    app.userSetLocalAppPermission(target.identity, "camera.control", true).getOrThrow()
                    val key = UUID.randomUUID().toString()
                    repeat(2) {
                        val receipt = gateway.callTool(target.appId, "camera.set_parameters", command, key).envelope
                        check(receipt.result?.get("output")?.jsonObject?.get("status") == JsonPrimitive("WAITING_FOREGROUND")) { receipt.error.toString() }
                    }
                }
                click("open_handoff_paos.camera")
                runBlocking {
                    withTimeout(15000) {
                        while (gateway.callTool(target.appId, "camera.get_task_result", args)
                            .envelope.result?.get("output")?.jsonObject?.get("status") !in
                            listOf(JsonPrimitive("WAITING_ANALYSIS"), JsonPrimitive("WAITING_CAPTURE"))) delay(200)
                        while (true) {
                            val output = gateway.callTool(target.appId, "camera.get_task_result", args).envelope.result!!.getValue("output").jsonObject
                            val rows = output.getValue("commands").jsonArray
                            check(rows.size == 2)
                            val row = rows.last().jsonObject
                            val phase = row.getValue("commandStatus").jsonPrimitive.content
                            if (phase == "APPLIED") {
                                check(rows.first().jsonObject["commandStatus"] == JsonPrimitive("CANCELLED"))
                                check(row["detail"]!!.jsonPrimitive.content.contains("200"))
                                break
                            }
                            check(phase !in listOf("FAILED","CANCELLED","PARTIAL")) { row.toString() }
                            delay(200)
                        }
                    }
                }
            } finally {
                runBlocking { gateway.callTool(target.appId, "camera.cancel_task", buildJsonObject { put("taskId", earlier) }, UUID.randomUUID().toString()) }
                runBlocking { gateway.callTool(target.appId, "camera.cancel_task", args, UUID.randomUUID().toString()) }
            }
        }
    }
}
