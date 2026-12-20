package com.paos.phoneagent

import android.os.Build
import androidx.test.core.app.ActivityScenario
import com.paos.phoneagent.ui.MainActivity
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.*
import com.paos.gateway.*
import com.paos.phoneagent.session.handoffMessage
import com.paos.phoneagent.session.pendingHandoff
import com.paos.protocol.AapErrorType
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CameraHandoffTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val grants = InMemoryPermissionStore()
    private val gateway = PhoneGateway(
        AndroidPackageEndpointDiscovery(app, BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }),
        grants, InMemoryCallHistoryStore(), gatewayCallerId = "android:pkg=" + app.packageName
    )
    private val camera = "paos.camera"
    private val intent = buildJsonObject { put("intent", "夜景降噪，保留灯光细节") }
    private val runtime = AgentRuntime(GatewayAgentToolExecutor(gateway), object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest) =
            if (request.arguments == intent || (emulatorCapture && request.aapToolName == "notes.create"))
                request.approve() else request.reject()
    }, InMemoryCloudEgressStore())

    private val emulatorCapture get() = Build.HARDWARE == "ranchu" &&
        InstrumentationRegistry.getArguments().getString("cameraEmulatorCapture") == "yes"

    private fun key() = UUID.randomUUID().toString()
    private suspend fun call(name: String, args: JsonObject = buildJsonObject {}, key: String? = null): JsonObject {
        val response = gateway.callTool(if (name.startsWith("notes.")) "paos.notes" else camera, name, args, key).envelope
        assertTrue("$name: " + response.error?.data?.errorType, response.isSuccess)
        return response.result!!.getValue("output").jsonObject
    }

    // Deterministic tool selection, real runtime, approval gate, gateway, Binder and app storage.
    private suspend fun plan(prompt: String, step: (Int, ModelRequest) -> Pair<String, JsonObject>?): List<ToolExecutionRecord> {
        val result = runtime.executeRun(prompt, emptyList(), object : ModelProvider {
            override val providerName = "fixture"
            override val modelId = "fixture"
            override val providerFingerprint = "fixture"
            override val endpointHost = "offline"
            override val capabilities = ModelCapabilities(ModelProviderKind.LOCAL, false, ToolCallingSupport.NATIVE, 32768, 1024, true)
            override suspend fun testConnection(): ConnectionTestReport = error("offline")
            var turn = 0
            override suspend fun complete(request: ModelRequest): ModelResult {
                val (alias, args) = step(turn++, request) ?: return ModelResult.Success("已完成", emptyList())
                check(request.tools.any { it.name == alias }) { "Missing $alias: " + request.tools.map { it.name } }
                return ModelResult.Success(null, listOf(ToolCallSpec(key(), alias, args.toString())))
            }
        })
        assertEquals(result.errorMessage, RunState.COMPLETED, result.finalState)
        return result.toolRecords
    }

    @Test fun prepareAndHandoff(): Unit = runBlocking {
        val apps = gateway.rescanApps()
        val target = apps.single { it.appId == camera }
        assertEquals(target.statusDetail, AppConnectionStatus.CONNECTED, target.status)
        assertEquals(10, target.tools.size)
        val denied = gateway.callTool(camera, "camera.prepare", intent, key())
        assertEquals(AapErrorType.PERMISSION_DENIED.name, denied.envelope.error?.data?.errorType)
        grants.grant(target.identity, "camera.read")
        assertTrue(call("camera.get_capabilities").containsKey("manualIso"))
        assertFalse(call("camera.get_status").containsKey("taskId"))
        assertTrue(gateway.callTool(camera, "camera.prepare", intent, key()).envelope.isError)
        grants.grant(target.identity, "camera.write")
        assertTrue(gateway.callTool(camera, "camera.prepare", intent).envelope.isError)
        val invalid = buildJsonObject { put("intent", "night"); put("autoCapture", true) }
        assertTrue(gateway.callTool(camera, "camera.prepare", invalid, key()).envelope.isError)
        val records = plan("帮我准备夜景拍摄") { i, _ -> if (i == 0) "camera__prepare" to intent else null }
        val record = records.single()
        val id = requireNotNull(record.businessObjectId) { record.status }
        val args = buildJsonObject { put("taskId", id) }
        suspend fun status() = call("camera.get_task_result", args).getValue("status").jsonPrimitive.content
        try {
            assertTrue(records.pendingHandoff()?.handoffMessage(true)?.contains("尚未完成") == true)
            assertEquals(target.identity.grantScopeKey, record.targetGrantScopeKey)
            assertEquals("PENDING_HANDOFF", status())
            assertEquals(id, call("camera.prepare", intent, record.idempotencyKey)["taskId"]!!.jsonPrimitive.content)
            val conflict = gateway.callTool(camera, "camera.prepare", buildJsonObject { put("intent", "other") }, record.idempotencyKey)
            assertEquals(AapErrorType.IDEMPOTENCY_CONFLICT.name, conflict.envelope.error?.data?.errorType)
            val launch = app.packageManager.getLaunchIntentForPackage(target.packageName)!!
            ActivityScenario.launch(MainActivity::class.java).use { host ->
                launch.flags = 0
                launch.putExtra("com.paos.taskId", id)
                if (emulatorCapture) {
                    // A valid ID alone must not authenticate a launch without an Android result caller.
                    host.onActivity { it.startActivity(launch) }
                    withTimeout(10000) {
                        while (ui.rootInActiveWindow?.packageName != target.packageName ||
                            call("camera.get_status")["preview"] != JsonPrimitive("PREVIEWING")) delay(150)
                    }
                    assertEquals("PENDING_HANDOFF", status())
                    ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    withTimeout(10000) {
                        while (ui.rootInActiveWindow?.packageName != app.packageName) delay(150)
                    }
                }
                host.onActivity { it.startActivityForResult(launch, 4106) }
                withTimeout(12000) { while (status() != "WAITING_ANALYSIS") delay(200) }
                if (emulatorCapture) captureAndRecord(args)
            }
        } finally {
            val cancelKey = key()
            val cancelled = call("camera.cancel_task", args, cancelKey)
            assertEquals(cancelled, call("camera.cancel_task", args, cancelKey))
            assertEquals(if (emulatorCapture && cancelled["status"] == JsonPrimitive("COMPLETED")) "COMPLETED" else "CANCELLED", status())
        }
    }

    private suspend fun captureAndRecord(args: JsonObject) {
        check(emulatorCapture)
        fun shutter(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node?.packageName != "com.paos.camera") return null
            if (node.isEnabled && node.contentDescription?.toString() in listOf("拍照", "Capture photo")) return node
            return (0 until node.childCount).firstNotNullOfOrNull { shutter(node.getChild(it)) }
        }
        withTimeout(15000) {
            while (shutter(ui.rootInActiveWindow)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) delay(300)
        }
        withTimeout(15000) {
            while (call("camera.get_task_result", args)["status"] != JsonPrimitive("COMPLETED")) delay(250)
        }
        val saved = call("camera.get_task_result", args)
        assertEquals("IDLE", saved.getValue("aiStatus").jsonPrimitive.content)
        assertEquals("SAVED", saved.getValue("saveStatus").jsonPrimitive.content)
        assertTrue(saved.getValue("stillVerification").jsonPrimitive.content !in setOf("", "UNVERIFIED"))
        assertEquals("MATCHED_EXACT", saved.getValue("metadataStatus").jsonPrimitive.content)
        assertTrue(saved.containsKey("capturedAt") && saved.containsKey("photoId"))
        val notes = gateway.apps.value.single { it.appId == "paos.notes" }
        grants.grant(notes.identity, "notes.write")
        grants.grant(notes.identity, "notes.read")
        val text = "ISO " + saved.getValue("iso") + ", ns " + saved.getValue("shutterNs")
        val records = plan("读取已保存照片参数并记录到笔记") { i, request ->
            when (i) {
                0 -> "camera__get_task_result" to args
                1 -> {
                    val result = request.messages.last().content.orEmpty()
                    check(result.contains("COMPLETED") && result.contains(saved.getValue("shutterNs").toString()))
                    "notes__create" to buildJsonObject { put("title", "PAOS test"); put("content", text) }
                }
                else -> null
            }
        }
        assertEquals(listOf("camera.get_task_result", "notes.create"), records.map { it.aapToolName })
        val note = call("notes.get", buildJsonObject { put("noteId", records.last().businessObjectId!!) })
        assertEquals(text, note.getValue("content").jsonPrimitive.content)
    }
}
