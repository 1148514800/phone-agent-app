package com.paos.model.openai

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelToolDefinition
import com.paos.agent.core.ToolCallSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import kotlin.random.Random
import kotlin.system.measureNanoTime

/** Run benchmarkAgentHotPaths --args=payload. Includes UTF-8 encoding, excludes network and inference. */
internal object ChatPayloadBenchmark {
    private val config = ModelProviderConfig("Test", "https://example.org/v1", "test")
    private val provider = OpenAiCompatibleModelProvider(config, { error("No credentials in benchmark") })
    private val modelId = provider.modelId
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val memory = (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
        ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
    @Volatile private var sink = ByteArray(0)

    fun run() {
        val schema = json.parseToJsonElement(
            """{"type":"object","properties":{"title":{"type":"string"},"priority":{"type":"string","enum":["high","low"]}},"required":["title"]}"""
        ).jsonObject
        val tools = List(12) { ModelToolDefinition("tool_$it", "Description $it", schema) }
        verifyPayloads(tools)
        fun history(length: Int) = ModelRequest(
            List(24) { i ->
                val role = ChatRole.entries[i % 4]
                ModelMessage(
                    role, "你好，输入消息 $i".repeat(length),
                    toolCalls = if (role == ChatRole.ASSISTANT) listOf(ToolCallSpec("id$i", "tool_$i", "{}")) else emptyList(),
                    toolCallId = "id$i", toolName = "tool_$i"
                )
            },
            tools
        )
        compare("single", 20000, ModelRequest(listOf(ModelMessage(ChatRole.USER, "Hello")), emptyList()))
        compare("tools-24", 1500, history(1))
        compare("tools-24-long", 300, history(100))
        compare("short-64", 1000, ModelRequest(
            List(64) { ModelMessage(ChatRole.entries[it % 4], "Hello world n. $it") }, emptyList()
        ))
    }

    private fun verifyPayloads(tools: List<ModelToolDefinition>) {
        val random = Random(1283)
        val values = listOf("", "tag水🌈", "x\nȁ𝟙\r\t", "abc\u0007\u0000", "foo\\e/\\\\'\"", "\uD800", "\uDFFF", "null", "{\"nested\":true}")
        val nullable = values + listOf(null)
        fun call() = ToolCallSpec(values.random(random), values.random(random), values.random(random))
        repeat(8000) { case ->
            val messages = List(random.nextInt(16)) {
                ModelMessage(
                    ChatRole.entries.random(random), nullable.random(random),
                    List(random.nextInt(3)) { call() }, nullable.random(random), nullable.random(random)
                )
            }
            val request = ModelRequest(messages, tools.take(random.nextInt(6)), random.nextInt())
            val stream = random.nextBoolean()
            check(reference(request, stream) == provider.buildChatCompletionsPayload(request, stream)) {
                "Payload mismatch at case $case"
            }
        }
        println("payload: 8000 generated inputs matched fac1283")
    }

    private fun compare(name: String, count: Int, request: ModelRequest) {
        val old = { reference(request, stream = true).toByteArray() }
        val new = { provider.buildChatCompletionsPayload(request, stream = true).toByteArray() }
        check(old().contentEquals(new())) { "$name payload changed" }
        val before = Samples()
        val after = Samples()
        repeat(18) { round ->
            val warm = round < 9
            if (round % 2 == 0) {
                before.batch(count, warm, old)
                after.batch(count, warm, new)
            } else {
                after.batch(count, warm, new)
                before.batch(count, warm, old)
            }
        }
        println("$name payload_bytes=${sink.size} old=[$before] new=[$after]")
    }

    private class Samples {
        private val times = mutableListOf<Long>()
        private val sizes = mutableListOf<Long>()

        fun batch(count: Int, warm: Boolean, encode: () -> ByteArray) {
            val tid = Thread.currentThread().id
            val start = memory?.getThreadAllocatedBytes(tid)
            val elapsed = measureNanoTime { repeat(count) { sink = encode() } }
            val end = memory?.getThreadAllocatedBytes(tid)
            if (!warm) {
                times.add(elapsed / count)
                if (start != null && start >= 0 && end != null && end >= start) sizes.add((end - start) / count)
            }
        }

        override fun toString() = "median_ns=${times.sorted()[times.size / 2]} median_allocated_B=" +
            (sizes.sorted().getOrNull(sizes.size / 2) ?: "n/a")
    }

    // Frozen fac1283 reference. Keep it out of production builds.
    private fun reference(request: ModelRequest, stream: Boolean = false): String {
        val messagesArr = JsonArray(request.messages.map { msg ->
            buildJsonObject {
                put("role", msg.role.name.lowercase())
                if (msg.content != null) {
                    put("content", msg.content)
                } else if (msg.toolCalls.isNotEmpty()) {
                    put("content", JsonNull)
                } else {
                    put("content", "")
                }
                if (msg.role == ChatRole.ASSISTANT && msg.toolCalls.isNotEmpty()) {
                    put("tool_calls", JsonArray(msg.toolCalls.map { tc ->
                        buildJsonObject {
                            put("id", tc.id)
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tc.name)
                                put("arguments", tc.argumentsJson)
                            })
                        }
                    }))
                }
                if (msg.role == ChatRole.TOOL) {
                    msg.toolCallId?.let { put("tool_call_id", it) }
                    msg.toolName?.let { put("name", it) }
                }
            }
        })

        val root = buildJsonObject {
            put("model", modelId)
            put("messages", messagesArr)
            put("max_tokens", request.maxOutputTokens.coerceAtMost(config.maxOutputTokens).coerceAtLeast(1))
            if (stream) {
                put("stream", true)
            }
            if (request.tools.isNotEmpty()) {
                put("tools", JsonArray(request.tools.map { tool ->
                    buildJsonObject {
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parameters", tool.parametersSchema)
                        })
                    }
                }))
                put("tool_choice", "auto")
            }
        }
        return json.encodeToString(JsonObject.serializer(), root)
    }
}
