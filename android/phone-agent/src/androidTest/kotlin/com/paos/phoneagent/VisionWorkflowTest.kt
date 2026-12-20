package com.paos.phoneagent

import android.os.Build
import com.paos.model.openai.ModelProviderConfig
import com.paos.model.openai.OpenAiCompatibleModelProvider
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.*
import com.paos.gateway.*
import com.paos.phoneagent.session.pendingHandoff
import com.paos.phoneagent.ui.MainActivity
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class VisionWorkflowTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val gateway = app.gateway
    private fun key() = UUID.randomUUID().toString()
    private fun args(id: String) = buildJsonObject { put("taskId", id) }
    private suspend fun camera(name: String, id: String) = gateway.callTool("paos.camera", "camera.$name",
        args(id), if (name.startsWith("get")) null else key()).envelope.result?.get("output")?.jsonObject

    private suspend fun click(vararg labels: String) {
        check(Build.HARDWARE == "ranchu")
        fun find(n: AccessibilityNodeInfo?): Boolean {
            if (n?.packageName != "com.paos.camera") return false
            if (n.text?.toString() in labels) {
                var p: AccessibilityNodeInfo? = n
                while (p != null && !p.isClickable) p = p.parent
                return p?.isEnabled == true && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            return (0 until n.childCount).any { find(n.getChild(it)) }
        }
        withTimeout(30000) {
            while (!find(ui.rootInActiveWindow)) {
                if (Build.VERSION.SDK_INT >= 33) ui.clearCache()
                delay(150)
            }
        }
    }

    @Test fun workflow(): Unit = runBlocking {
        val mode = InstrumentationRegistry.getArguments().getString("visionWorkflow")
        val live = mode == "live"
        assumeTrue(live || mode in setOf("fixture", "combined") && Build.HARDWARE == "ranchu")
        val cloud = if (mode == "combined") {
            val pipe = java.io.File(app.cacheDir, "vision-test.fifo")
            check(android.system.OsConstants.S_ISFIFO(android.system.Os.lstat(pipe.path).st_mode))
            val config = pipe.bufferedReader().useLines { it.take(3).toList() }
            OpenAiCompatibleModelProvider(ModelProviderConfig("Test", config[0], config[1], streamingEnabled = false), { config[2] })
        } else null
        val inst = InstrumentationRegistry.getInstrumentation()
        val scenario = if (live) null else ActivityScenario.launch(MainActivity::class.java)
        scenario.use {
            if (live) {
                val fd = ui.executeShellCommand("am start -f 0x24000000 -n com.paos.phoneagent/.ui.MainActivity")
                android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
            }
            val host = withTimeout(15000) {
                var activity: MainActivity? = null
                while (activity == null) {
                    inst.runOnMainSync {
                        activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                            .filterIsInstance<MainActivity>().firstOrNull()
                    }
                    delay(150)
                }
                requireNotNull(activity)
            }
            val route = withTimeout(30000) { gateway.apps.first { a -> a.any { it.appId == "paos.camera" && it.status == AppConnectionStatus.CONNECTED } }
                .single { it.appId == "paos.camera" && it.status == AppConnectionStatus.CONNECTED } }
            val temporary = setOf("camera.read","camera.write","camera.vision") - gateway.effectiveGrantsFor(route.identity)
            val created = mutableSetOf<String>()
            try {
                temporary.forEach { app.userSetLocalAppPermission(route.identity, it, true).getOrThrow() }
                if (!live) for (target in gateway.apps.value.filter { it.appId in setOf("paos.todo","paos.notes","paos.calendar") })
                    target.allRequiredPermissions.forEach { app.userSetLocalAppPermission(target.identity, it, true).getOrThrow() }
                if (!live) {
                    val nonce = key()
                    suspend fun prepare() = gateway.callTool(route.appId, "camera.prepare_vision", buildJsonObject {
                        put("goal", "READ"); put("intent", "Test revocation")
                    }, nonce).envelope.result?.get("output")?.jsonObject?.get("taskId")?.jsonPrimitive?.content
                    val revoked = checkNotNull(prepare())
                    check(revoked == prepare())
                    app.userSetLocalAppPermission(route.identity, "camera.vision", false).getOrThrow()
                    check(camera("get_vision_result", revoked) == null)
                    app.userSetLocalAppPermission(route.identity, "camera.vision", true).getOrThrow()
                    check(camera("get_vision_result", revoked)?.get("status") == JsonPrimitive("CANCELLED"))
                }
                val base = GatewayAgentToolExecutor(gateway)
                val executor = object : AgentToolExecutor by base {
                    override suspend fun listAuthorizedTools() = base.listAuthorizedTools().filter {
                        if (cloud != null) it.aapToolName in setOf("camera.prepare", "camera.prepare_vision", "camera.get_vision_result",
                            "notes.create", "calendar.create", "todo.create")
                        else !live || it.trustRef.appId == route.appId && it.aapToolName in
                            setOf("camera.prepare","camera.prepare_vision","camera.get_capabilities")
                    }
                    override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                        check(!live || request.aapToolName in setOf("camera.prepare_vision","camera.get_capabilities"))
                        return base.executeTool(request).also { result ->
                            if (request.aapToolName == "camera.prepare_vision") result.output?.get("taskId")?.let { created.add(it.jsonPrimitive.content) }
                        }
                    }
                }
                var expectedWrite: String? = null
                val agent = AgentRuntime(executor, object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                        if (request.aapToolName == "camera.prepare_vision") return request.approve()
                        check(!live && request.requireExplicitApproval && request.aapToolName == expectedWrite)
                        expectedWrite = null
                        return request.approve()
                    }
                }, InMemoryCloudEgressStore(), object : CloudEgressPrompt {
                    override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) =
                        if (cloud != null || request.dataScope == CloudEgressDataScope.APP_SUMMARY) CloudEgressPromptDecision.ALLOW_ONCE else CloudEgressPromptDecision.DENY
                })
                val prompts = if (cloud != null) listOf(
                    "Use the camera to transcribe the three lines on the whiteboard verbatim and save them as a note.",
                    "Use the camera to read the meeting notice and add the event with its printed date, start, end, timezone and room to Calendar.",
                    "Use the camera to read the paper task list and add the item to Todo, preserving the due date, time and timezone.",
                    "Use the camera to read this document. How many valves are there?"
                ) else listOf("用相机识别白板内容，之后整理成笔记","用相机读取会议通知中的日期、时间、时区和地点并添加日程","用相机读取纸质清单创建待办，保留截止日期、时间和时区","用相机看一下文档上写着多少个阀门？")
                for ((index, prompt) in prompts.withIndex()) {
                    expectedWrite = listOf("notes.create","calendar.create","todo.create").getOrNull(index)
                    val provider = cloud ?: if (live) checkNotNull(app.modelConfigStore.buildProvider()) else fixture { _, _ ->
                        "camera__prepare_vision" to buildJsonObject { put("goal", "EXTRACT"); put("intent", prompt) }
                    }
                    if (live) println("vision live connected")
                    val run = agent.executeRun(prompt, emptyList(), provider)
                    println("vision index=$index calls=" + run.toolRecords.map { it.aapToolName + "/" + it.status })
                    val receipt = checkNotNull(run.toolRecords.pendingHandoff())
                    val id = checkNotNull(receipt.businessObjectId)
                    check(id in created && receipt.verifiedBusinessFields["resultTool"] == "camera.get_vision_result")
                    check(camera("get_vision_result", id)?.get("status") == JsonPrimitive("PENDING_HANDOFF"))
                    check(camera("get_task_result", id) == null)
                    val launch = app.packageManager.getLaunchIntentForPackage(route.packageName)!!
                    launch.flags = 0
                    inst.runOnMainSync { host.startActivityForResult(launch.putExtra("com.paos.taskId", id), 4106) }
                    withTimeout(10000) {
                        while (camera("get_vision_result", id)?.get("status") != JsonPrimitive("WAITING_ANALYSIS")) delay(200)
                    }
                    if (live) {
                        suspend fun awaitWindow(pkg: String) = withTimeout(10000) {
                            while (ui.rootInActiveWindow?.packageName != pkg) delay(150)
                        }
                        awaitWindow(route.packageName)
                        check(ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                        awaitWindow(app.packageName)
                    } else {
                        click("采集并上传一帧", "Capture and upload one frame")
                        delay(350)
                        check(camera("get_vision_result", id)?.get("status") == JsonPrimitive("WAITING_ANALYSIS"))
                        click("采集并上传一帧", "Capture and upload one frame")
                        if (cloud != null) {
                            withTimeout(28000) {
                                do {
                                    delay(500)
                                    val stage = camera("get_vision_result", id)?.get("status")
                                    check(stage == JsonPrimitive("COMPLETED") || stage == JsonPrimitive("ANALYZING")) { "Unexpected stage $stage" }
                                } while (stage != JsonPrimitive("COMPLETED"))
                            }
                            println("combined saved=$index")
                        }
                        click("返回助手继续","Return to assistant")
                        val saved = checkNotNull(camera("get_vision_result", id))
                        check(saved["status"] == JsonPrimitive("COMPLETED") && "sourceId" in saved && "photoId" !in saved)
                        if (cloud != null) check(listOf("ORBIT-572", "706", "MANGO-83","47")[index] in saved.toString())
                        val next = cloud ?: fixture { turn, request ->
                            if (turn == 0) "camera__get_vision_result" to args(id)
                            else if (turn > 1) null
                            else {
                                val answer = saved.getValue("answer").jsonPrimitive.content
                                check(request.messages.last().content.orEmpty().contains(answer))
                                val fields = saved.getValue("fields").jsonArray.firstOrNull()?.jsonObject
                                when (index) {
                                    0 -> "notes__create" to buildJsonObject { put("title","Board"); put("content",answer) }
                                    1 -> "calendar__create" to buildJsonObject {
                                        val row = fields!!
                                        fun time(k: String) = row.getValue("date").jsonPrimitive.content + "T" + row.getValue(k).jsonPrimitive.content + ":00+08:00"
                                        put("title", answer); put("startAt", time("time")); put("endAt",time("end"))
                                        put("timeZone",row.getValue("zone")); put("description",row.getValue("location")); put("allowOverlap",true)
                                    }
                                    2 -> "todo__create" to buildJsonObject {
                                        put("title",answer); put("dueDate",fields!!.getValue("date"))
                                        put("description",fields.getValue("time").jsonPrimitive.content + " " + fields.getValue("zone").jsonPrimitive.content)
                                    }
                                    else -> null
                                }
                            }
                        }
                        val result = agent.executeRun(prompt, emptyList(), next, executionPolicy = AgentRunExecutionPolicy(deferredReceipt = receipt))
                        println("continued index=$index calls=" + result.toolRecords.map { it.aapToolName + "/" + it.status })
                        check(result.finalState == RunState.COMPLETED && result.toolRecords.all { it.status == "SUCCESS" })
                        if (index < 3) check(result.toolRecords.size == 2 && result.toolRecords.last().businessObjectId != null)
                        else check(result.toolRecords.size == 1 && result.assistantMessage.orEmpty().contains("47"))
                    }
                    check(camera("cancel_task",id)?.get("status") == JsonPrimitive("CANCELLED"))
                    check(camera("get_vision_result",id)?.get("answer") == null)
                    created.remove(id)
                    delay(500)
                    if (live) break
                }
            } finally {
                created.forEach { camera("cancel_task", it) }
                temporary.forEach { app.userSetLocalAppPermission(route.identity,it,false).getOrThrow() }
            }
        }
    }

    private fun fixture(step: (Int, ModelRequest) -> Pair<String,JsonObject>?) = object : ModelProvider {
        override val providerName = "fixture"
        override val modelId = "fixture"
        override val endpointHost = "offline"
        override val providerFingerprint = "fixture"
        override val capabilities = ModelCapabilities(ModelProviderKind.LOCAL,false,ToolCallingSupport.NATIVE,32768,1024,true)
        override suspend fun testConnection(): ConnectionTestReport = error("offline")
        var turn = 0
        override suspend fun complete(request: ModelRequest): ModelResult {
            val (name, args) = step(turn++,request) ?: return ModelResult.Success("47", emptyList())
            return ModelResult.Success(null, listOf(ToolCallSpec(key(),name,args.toString())))
        }
    }
}
