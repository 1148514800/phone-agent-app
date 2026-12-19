package com.paos.phoneagent

import android.util.Log
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.*
import com.paos.gateway.*
import com.paos.phoneagent.ui.MainActivity
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in, no shutter, no images and no Notes access. Only synthetic text tasks created here. */
class CameraLiveTest {
    @Test fun foreground(): Unit = runBlocking {
        val mode = InstrumentationRegistry.getArguments().getString("cameraAcceptance")
        assumeTrue(mode == "live" || mode == "hardware")
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val g = app.gateway
        val name = "paos.camera"
        val created = mutableSetOf<String>()
        val gateway = GatewayAgentToolExecutor(g)
        val executor = object : AgentToolExecutor by gateway {
            override suspend fun listAuthorizedTools() = gateway.listAuthorizedTools().filter {
                it.trustRef.appId == name && it.aapToolName in setOf("camera.prepare", "camera.set_parameters",
                    "camera.apply_policy", "camera.analyze_scene", "camera.get_capabilities")
            }
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                check(request.trustRef.appId == name)
                check(request.aapToolName in setOf("camera.prepare", "camera.get_capabilities") ||
                    request.arguments["taskId"]?.jsonPrimitive?.content in created)
                return gateway.executeTool(request).also { result ->
                    if (request.aapToolName == "camera.prepare") result.output?.get("taskId")?.let {
                        created.add(it.jsonPrimitive.content)
                    }
                }
            }
        }
        fun args(id: String) = buildJsonObject { put("taskId", id) }
        suspend fun call(tool: String, data: JsonObject) = g.callTool(name, "camera.$tool", data,
            if (tool.startsWith("get")) null else UUID.randomUUID().toString()).envelope.result?.get("output")?.jsonObject
        val inst = InstrumentationRegistry.getInstrumentation()
        fun showAssistant() {
            val fd = inst.uiAutomation.executeShellCommand("am start -f 0x24000000 -n com.paos.phoneagent/.ui.MainActivity")
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        }
        showAssistant()
        Log.i("CameraAcceptance", "foreground started")
        val host = withTimeout(15000) {
            var activity: MainActivity? = null
            while (activity == null) {
                inst.runOnMainSync {
                    activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().firstOrNull()
                }
                delay(200)
            }
            requireNotNull(activity)
        }
        run {
            val route = withTimeout(30000) {
                g.apps.first { list -> list.any { it.appId == name && it.status == AppConnectionStatus.CONNECTED } }
                    .single { it.appId == name }
            }
            Log.i("CameraAcceptance", "connected")
            val temporary = route.allRequiredPermissions - g.effectiveGrantsFor(route.identity)
            try {
                temporary.forEach { app.userSetLocalAppPermission(route.identity, it, true).getOrThrow() }
                check(call("get_status", buildJsonObject {})?.containsKey("taskId") == false)
                val provider = if (mode == "live") app.modelConfigStore.buildProvider() else null
                if (mode == "live") {
                    Log.i("CameraAcceptance", "model ready=" + (provider != null))
                    checkNotNull(provider) { "Live model unavailable" }
                }
                val egress = InMemoryCloudEgressStore()
                val agent = AgentRuntime(executor, object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) =
                        if (request.trustRef.appId == name && (request.aapToolName == "camera.prepare" ||
                                request.arguments["taskId"]?.jsonPrimitive?.content in created))
                            request.approve() else request.reject()
                }, egress, object : CloudEgressPrompt {
                    override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) =
                        if (request.dataScope == CloudEgressDataScope.APP_SUMMARY) CloudEgressPromptDecision.ALLOW_ONCE
                        else CloudEgressPromptDecision.DENY
                })
                val prompts = listOf("帮我把 ISO 调到 200。", "快门设置成 1/250 秒，其他参数自动。",
                    "帮我拍摄运动中的人物。", "准备拍夜景，尽量保护灯光细节。", "分析一下当前场景，帮我优化拍摄参数。")
                val failures = mutableListOf<Int>()
                val launch = app.packageManager.getLaunchIntentForPackage(route.packageName)!!
                launch.flags = 0
                for ((index, prompt) in prompts.withIndex()) {
                    if (InstrumentationRegistry.getArguments().getString("goalsOnly") == "yes" && index !in 2..3) continue
                    val id = if (provider != null) {
                        val result = agent.executeRun(prompt, emptyList(), provider)
                        val error = ModelErrorType.entries.find { result.errorMessage?.startsWith(it.name + ":") == true }
                        val http = Regex("HTTP [0-9]{3}").find(result.errorMessage.orEmpty())?.value
                        Log.i("CameraAcceptance", "prompt $index " + result.finalState + " error=$error $http " +
                            result.toolRecords.map { it.aapToolName + "/" + it.status })
                        if (result.finalState != RunState.COMPLETED || created.size != 1) failures.add(index)
                        if (created.isEmpty()) {
                            check(error == null) { "Model failed before tool execution: $error" }
                            continue
                        }
                        created.last()
                    } else {
                        val task = call("prepare", buildJsonObject { put("intent", prompt) })!!.getValue("taskId").jsonPrimitive.content
                        created.add(task)
                        val params = buildJsonObject {
                            put("taskId", task)
                            when (index) {
                                0 -> put("iso", 200)
                                1 -> { put("shutterNs", 4000000); put("autoIso", true) }
                                2 -> put("goal", "FREEZE_MOTION")
                                3 -> put("goal", "PROTECT_HIGHLIGHTS")
                            }
                        }
                        check(call(if (index < 2) "set_parameters" else if (index < 4) "apply_policy" else "analyze_scene", params) != null)
                        task
                    }
                    inst.runOnMainSync { host.startActivityForResult(launch.putExtra("com.paos.taskId", id), 4106) }
                    val result = withTimeoutOrNull(14000) {
                        var rows: JsonArray
                        do {
                            delay(400)
                            rows = call("get_task_result", args(id))?.get("commands")?.jsonArray ?: JsonArray(emptyList())
                        } while (rows.any { it.jsonObject["commandStatus"]?.jsonPrimitive?.content in
                            listOf("WAITING_FOREGROUND", "EXECUTING", "VERIFYING") })
                        rows.map { it.jsonObject["commandStatus"].toString() + "/" + it.jsonObject["detail"] }
                    }
                    Log.i("CameraAcceptance", "result $index $result")
                    if (provider != null) {
                        val expected = when (index) {
                            0 -> "iso=200"
                            1 -> "1/250"
                            4 -> "WAITING_AUTHORIZATION"
                            else -> "APPLIED"
                        }
                        if (result.isNullOrEmpty() || result.none { expected in it || index in 2..3 && "PARTIAL" in it })
                            failures.add(index)
                    } else {
                        val row = checkNotNull(result).single()
                        check(when (index) {
                            0 -> "APPLIED" in row && "iso=200" in row
                            1 -> "APPLIED" in row && "1/250" in row
                            4 -> "WAITING_AUTHORIZATION" in row
                            else -> "APPLIED" in row || "PARTIAL" in row
                        }) { "Unexpected preview result $row" }
                    }
                    if (index == 4 && mode == "hardware" && android.os.Build.HARDWARE == "ranchu") {
                        showAssistant()
                        withTimeout(8000) {
                            while (call("get_task_result", args(id))?.get("commands")?.jsonArray?.single()
                                    ?.jsonObject?.get("commandStatus") != JsonPrimitive("CANCELLED")) delay(200)
                        }
                    }
                    check(call("cancel_task", args(id)) != null)
                    created.remove(id)
                    showAssistant()
                    delay(900)
                }
                check(failures.isEmpty()) { "Unverified assistant prompts $failures" }
            } finally {
                withContext(NonCancellable) {
                    created.forEach { call("cancel_task", args(it)) }
                    temporary.forEach { app.userSetLocalAppPermission(route.identity, it, false).getOrThrow() }
                }
            }
        }
    }
}
