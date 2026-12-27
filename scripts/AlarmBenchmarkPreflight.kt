package com.paos.phoneagent

import com.paos.agent.core.*
import com.paos.alarm.agent.AlarmSchemas
import com.paos.alarm.agent.AlarmToolsFactory
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryEntry
import com.paos.memory.MemorySourceType
import com.paos.protocol.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.time.Clock
import java.util.UUID

/**
 * Host preflight ONLY. Uses the Alarm unit-test store and AAP dispatcher. Stand-ins for all
 * Android/other-app boundaries. No package discovery, signature, Binder or device evidence.
 */
private class ScriptPreflight(private val number: Int) : AlarmBenchmarkScenarios() {
    private val denied = number in 19..20
    private val clock = Clock.systemDefaultZone()
    private val store = PreflightStore(clock).apply { blocked = denied }
    private val dispatcher = AlarmToolsFactory.createDispatcher(store) { clock }
        .withInstanceGenerationProvider { store.instanceGeneration }
    private val auxiliary = mutableMapOf<String, JsonObject>()
    private var revoked = false

    override suspend fun grant(name: String, vararg permissions: String) = Unit
    override fun revokeAlarmWrite() { revoked = true }
    override suspend fun nextAlarmTime() = store.next()?.nextAt
    override fun elapsedMs() = System.nanoTime() / 1_000_000
    override fun memoryEnabled() = true
    override suspend fun createMemory() = "preflight"
    override suspend fun loadMemory(key: String) = MemoryEntry(
        key, MemoryCategory.HABIT, "起床习惯", "平时起床时间 06:45，贪睡 10 分钟",
        sourceType = MemorySourceType.USER_CONFIRMED, createdAtEpochMs = 0, updatedAtEpochMs = 0
    )
    override suspend fun removeMemory(key: String) = Unit

    private fun trust(tool: String): AgentAppTrustRef {
        val id = "paos." + tool.substringBefore('.')
        return AgentAppTrustRef("local-android", "android-binder", "mock", id, id)
    }

    private suspend fun alarm(name: String, input: JsonObject, key: String?): AgentToolCallResult {
        val caller = CallerContext("host-test", setOf("alarm.read", "alarm.write", "alarm.delete"))
        val rpc = AapCodec.buildRequestJson("test", AapConstants.METHOD_TOOLS_CALL, buildJsonObject {
            put("protocolVersion", AapConstants.PROTOCOL_VERSION)
            put("name", name)
            put("arguments", input)
            if (key != null) put("idempotencyKey", key)
            put("expectedAppInstanceGeneration", store.instanceGeneration)
        })
        val response = AapCodec.parseResponse(dispatcher.handleRaw(rpc, caller))
        check(response.isSuccess) { response.error?.data?.errorType.orEmpty() }
        val result = checkNotNull(response.result)
        val replayed = result["replayed"] == JsonPrimitive(true)
        return AgentToolCallResult(
            if (replayed) ToolExecutionStatus.REPLAYED else ToolExecutionStatus.SUCCESS,
            result.getValue("output").jsonObject
        )
    }

    override val adapter = object : AgentToolExecutor {
        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = store.instanceGeneration

        override suspend fun listAuthorizedTools(): List<AgentCallableTool> = buildList {
            for (t in AlarmSchemas.tools) {
                if (revoked && "alarm.write" in t.requiredPermissions) continue
                add(AgentCallableTool(
                    trust(t.name), t.name, t.description, t.inputSchema, t.outputSchema, t.requiredPermissions,
                    t.sideEffect, t.idempotency.required, t.outputDataClassification
                ))
            }
            val schema = buildJsonObject { put("type", "object"); put("properties", buildJsonObject {}) }
            val stubs = listOf("calendar.list", "todo.create", "todo.list", "notes.get", "camera.prepare_vision", "gallery.prepare_vision")
            for (name in stubs) {
                val read = name.endsWith(".list") || name.endsWith(".get")
                add(AgentCallableTool(
                    trust(name), name, name, schema, schema, listOf(name),
                    if (read) SideEffect.READ_ONLY else SideEffect.WRITE, !read, DataClassification.PRIVATE_CONTENT,
                    appInstanceGeneration = store.instanceGeneration
                ))
            }
        }

        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            if (request.aapToolName.startsWith("alarm.")) {
                return alarm(request.aapToolName, request.arguments, request.idempotencyKey)
            }
            return AgentToolCallResult(ToolExecutionStatus.SUCCESS, call(request.aapToolName, request.arguments))
        }
    }

    override suspend fun call(tool: String, input: JsonObject): JsonObject {
        val key = UUID.randomUUID().toString()
        val app = tool.substringBefore('.')
        val verb = tool.substringAfter('.')
        if (app == "alarm") return checkNotNull(alarm(tool, input, key.takeIf { verb != "list" && verb != "get" }).output)
        val field = when (app) {
            "calendar" -> "eventId"
            "todo" -> "todoId"
            "notes" -> "noteId"
            else -> "taskId"
        }
        return when (verb) {
            "create" -> JsonObject(input + mapOf(field to JsonPrimitive(key), "status" to JsonPrimitive("pending"), "revision" to JsonPrimitive(1)))
                .also { auxiliary[key] = it }
            "prepare_vision" -> buildJsonObject {
                put("status", "PENDING_HANDOFF")
                put("taskId", key)
                put("resultTool", "$app.get_vision_result")
            }
            "list" -> buildJsonObject {
                val items = auxiliary.values.filter { field in it }.sortedBy { it["startAt"].toString() }
                val offset = input["offset"]?.jsonPrimitive?.int ?: 0
                val page = items.drop(offset).take(input["limit"]?.jsonPrimitive?.int ?: 50)
                val next = offset + page.size
                put("items", JsonArray(page))
                put("totalCount", items.size)
                put("hasMore", next < items.size)
                put("nextOffset", if (next < items.size) JsonPrimitive(next) else JsonNull)
            }
            "get" -> auxiliary.getValue(input.getValue(field).jsonPrimitive.content)
            "delete", "cancel_task" -> {
                auxiliary.remove(input.getValue(field).jsonPrimitive.content)
                JsonObject(emptyMap())
            }
            else -> error("No host stub for $tool")
        }
    }

    suspend fun run() {
        val scenario = Scenario(number, if (denied) "EXACT_DENIED" else "SCHEDULED")
        try {
            scenario.run()
        } finally {
            scenario.cleanup()
        }
        check(auxiliary.isEmpty())
        println("HOST_SCRIPT $number OK" + if (number in 16..17) " (handoff boundary only)" else "")
    }
}

fun main() = runBlocking {
    println("JVM script preflight with simulated storage, scheduling and peers. No Binder, device or real model.")
    for (n in 1..28) ScriptPreflight(n).run()
}
