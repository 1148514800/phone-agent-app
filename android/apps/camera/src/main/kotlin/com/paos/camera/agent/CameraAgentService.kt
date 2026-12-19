package com.paos.camera.agent

import android.Manifest
import android.content.pm.PackageManager
import com.paos.camera.BuildConfig
import com.paos.camera.CameraApplication
import com.paos.camera.scanner.AndroidCameraCharacteristicsProvider
import com.paos.camera.scanner.CameraCapabilityScanner
import com.paos.protocol.*
import com.paos.sdk.AgentAapService
import com.paos.sdk.AgentAppRegistry
import kotlinx.serialization.json.*

class CameraAgentService : AgentAapService() {
    override fun createDispatcher() = CameraToolsFactory.createDispatcher(application as CameraApplication)
    override fun pinnedCertSha256() = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
}

object CameraToolsFactory {
    private fun field(type: String, extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("type", type)
        extra()
    }

    private fun schema(required: Map<String, JsonObject> = emptyMap(), optional: Map<String, JsonObject> = emptyMap()) =
        field("object") {
            put("properties", JsonObject(required + optional))
            if (required.isNotEmpty()) put("required", JsonArray(required.keys.map(::JsonPrimitive)))
            put("additionalProperties", false)
        }

    private val text = field("string")
    private val flag = field("boolean")
    private val int = field("integer")
    private val id = mapOf("taskId" to field("string") {
        put("pattern", "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    })
    private val receipt = id + mapOf("status" to field("string") {
        put("enum", JsonArray(Phase.entries.map { JsonPrimitive(it.name) }))
    }, "expiresAtMs" to int)
    private val measurements = mapOf(
        "photoId" to text, "capturedAt" to text, "aiStatus" to text, "metadataStatus" to text,
        "shutterNs" to int, "iso" to int, "focusDiopters" to field("number"), "whiteBalance" to text,
        "evSteps" to int, "manuallyEdited" to flag
    )

    private fun tool(name: String, description: String, output: JsonObject, input: JsonObject = schema(),
                     write: Boolean = false, privateOutput: Boolean = false) = ToolDescriptor(
        name = "camera.$name", description = description, inputSchema = input, outputSchema = output,
        requiredPermissions = listOf(if (write) "camera.write" else "camera.read"),
        sideEffect = if (write) SideEffect.WRITE else SideEffect.READ_ONLY,
        idempotency = IdempotencySpec(required = write, scope = if (write) "caller_and_tool" else "none"),
        outputDataClassification = if (privateOutput) DataClassification.PRIVATE_CONTENT else DataClassification.METADATA
    )

    fun createDispatcher(app: CameraApplication): AapDispatcher {
        val tasks = app.tasks
        val capabilities = tool("get_capabilities", "查询相机模式和手动控制能力 / List photo modes and available manual controls",
            schema(mapOf("modes" to text, "jpeg" to flag, "manualIso" to flag, "manualShutter" to flag,
                "manualFocus" to flag, "manualWhiteBalance" to flag, "userTriggeredAnalysis" to flag)))
        val status = tool("get_status", "查询相机可用性、模型配置状态和当前任务 / Check availability, model setup and current task",
            schema(mapOf("cameraPermission" to flag, "preview" to text, "available" to flag, "modelConfigured" to flag), receipt))
        val prepare = tool("prepare", "准备摄影任务，须用户打开相机手动拍摄 / Queue a photo intent. User must open Camera and press shutter. No photo taken.",
            schema(receipt), schema(mapOf("intent" to field("string") { put("minLength", 1); put("maxLength", 200) })), write = true)
        val result = tool("get_task_result", "查询摄影任务，只有 COMPLETED 表示照片已保存 / Check photo task by ID. Only COMPLETED means saved. Check aiStatus separately.",
            schema(receipt, measurements), schema(id), privateOutput = true)
        val cancel = tool("cancel_task", "取消未完成摄影任务，保留照片 / Cancel a pending photo task without deleting photos",
            schema(receipt), schema(id), write = true)

        fun cameras() = CameraCapabilityScanner(AndroidCameraCharacteristicsProvider(app)).scan().cameras
            .filter { it.isDirectlyOpenable && it.queryError == null }
        return AgentAppRegistry.builder("paos.camera", "PAOS AI Camera", BuildConfig.VERSION_NAME)
            .registerTool(capabilities) {
                val units = cameras()
                ToolExecutionOutcome(buildJsonObject {
                    put("modes", "AUTO,PRO")
                    put("jpeg", units.any { it.outputs?.previewAndJpegCompatible == true })
                    put("manualIso", units.any { it.exposure?.supportsManualIso == true })
                    put("manualShutter", units.any { it.exposure?.supportsManualShutter == true })
                    put("manualFocus", units.any { it.focus?.supportsManualFocus == true })
                    put("manualWhiteBalance", units.any { it.whiteBalance?.supportsManualWhiteBalanceParameters == true })
                    put("userTriggeredAnalysis", true)
                })
            }
            .registerTool(status) { ctx ->
                val state = app.cameraController.uiState.value
                val granted = app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val task = tasks.next()?.takeIf { it.owner == ctx.caller.callerId }
                ToolExecutionOutcome(buildJsonObject {
                    put("cameraPermission", granted)
                    put("preview", state.previewState.name)
                    put("available", granted && !state.isCapturing && cameras().any { it.outputs?.previewAndJpegCompatible == true })
                    put("modelConfigured", state.cloudModelConfig.isConfigured)
                    task?.receipt()?.forEach { (k, v) -> put(k, v) }
                })
            }
            .registerTool(prepare) { tasks.write(it) }
            .registerTool(result) { ToolExecutionOutcome(tasks.result(it.arguments.getValue("taskId").jsonPrimitive.content, it.caller.callerId)) }
            .registerTool(cancel) { tasks.write(it) }
            .build().toDispatcher()
    }
}
