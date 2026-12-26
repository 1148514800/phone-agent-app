package com.paos.model.openai

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelToolDefinition
import com.paos.agent.core.ToolCallSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatPayloadTest {
    private val provider = OpenAiCompatibleModelProvider(
        ModelProviderConfig("Offline", "https://example.org", " sample ", maxOutputTokens = 256),
        { error("Encoding must not look up credentials") }
    )

    @Test
    fun omitsUnusedOptionsAndPreservesEmptyContentAndEscaping() {
        val request = ModelRequest(
            messages = listOf(
                ModelMessage(ChatRole.SYSTEM, toolCallId = "ignored", toolName = "ignored"),
                ModelMessage(ChatRole.USER, "我说 \"hi\"\n\\🌱", providerFingerprint = "private"),
                ModelMessage(ChatRole.ASSISTANT, ""),
                ModelMessage(ChatRole.TOOL, toolCallId = "a")
            ),
            tools = emptyList(),
            maxOutputTokens = -1
        )
        assertEquals(
            """{"model":"sample","messages":[{"role":"system","content":""},""" +
                """{"role":"user","content":"我说 \"hi\"\n\\🌱"},{"role":"assistant","content":""},""" +
                """{"role":"tool","content":"","tool_call_id":"a"}],"max_tokens":1}""",
            provider.buildChatCompletionsPayload(request)
        )
    }

    @Test
    fun preservesNullToolContentStringArgumentsAndNestedSchemas() {
        val schema = Json.parseToJsonElement("""{"type":"object","additionalProperties":false}""").jsonObject
        val request = ModelRequest(
            messages = listOf(
                ModelMessage(ChatRole.ASSISTANT, toolCalls = listOf(
                    ToolCallSpec("a", "list", """{"n":2}"""),
                    ToolCallSpec("b", "get", "{}")
                )),
                ModelMessage(ChatRole.TOOL, "ok", toolCallId = "a", toolName = "list")
            ),
            tools = listOf(ModelToolDefinition("list", "List notes", schema))
        )
        assertEquals(
            """{"model":"sample","messages":[{"role":"assistant","content":null,"tool_calls":[""" +
                """{"id":"a","type":"function","function":{"name":"list","arguments":"{\"n\":2}"}},""" +
                """{"id":"b","type":"function","function":{"name":"get","arguments":"{}"}}]},""" +
                """{"role":"tool","content":"ok","tool_call_id":"a","name":"list"}],"max_tokens":256,"stream":true,""" +
                """"tools":[{"type":"function","function":{"name":"list","description":"List notes",""" +
                """"parameters":{"type":"object","additionalProperties":false}}}],"tool_choice":"auto"}""",
            provider.buildChatCompletionsPayload(request, stream = true)
        )
    }
}
