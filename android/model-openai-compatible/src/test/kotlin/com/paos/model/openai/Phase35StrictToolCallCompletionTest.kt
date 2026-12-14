package com.paos.model.openai

import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class Phase35StrictToolCallCompletionTest {
    private val call = """{"index":0,"id":"tc-1","type":"function","function":{"name":"notes__list","arguments":"{}"}}"""
    private fun delta(calls: String, finish: String = "null") =
        """data: {"choices":[{"index":0,"delta":{"tool_calls":$calls},"finish_reason":$finish}]}"""

    private suspend fun reject(body: String, stream: Boolean = true) {
        withServer({ _, ex ->
            if (stream) ex.respond("$body\n\ndata: [DONE]\n\n") else ex.respond(body, "application/json")
        }) { url ->
            val provider = providerFor(url, streamingEnabled = stream)
            val result = if (stream) provider.completeStream(simpleRequest()) {} else provider.complete(simpleRequest())
            assertEquals(body, ModelErrorType.INVALID_RESPONSE, (result as? ModelResult.Failure)?.error?.type)
        }
    }

    @Test fun rejectsAbnormalStreamFinishReasons() = runBlocking {
        for (reason in listOf("length", "content_filter", "stop", "unknown_xyz")) {
            reject(delta("[$call]") + "\n\n" + delta("[]", "\"$reason\""))
        }
        reject(delta("[$call]"))
    }

    @Test fun rejectsInvalidJsonCompletions() = runBlocking {
        fun response(calls: String, reason: String = "tool_calls") =
            """{"choices":[{"finish_reason":"$reason","message":{"role":"assistant","tool_calls":[$calls]}}]}"""
        reject(response(call, "length"), false)
        reject(response(call.replace(""","arguments":"{}"""", "")), false)
        reject(response(""), false)
        val choice = """{"index":0,"finish_reason":"tool_calls","message":{"tool_calls":[$call]}}"""
        reject("""{"choices":[$choice,$choice]}""", false)
        reject("""{"choices":[${choice.replaceFirst("0", "1")}]}""", false)
        reject("""{"error":"failed","choices":[$choice]}""", false)
    }

    @Test fun rejectsMalformedToolDeltas() = runBlocking {
        for (bad in listOf(call.replace(""","arguments":"{}"""", ""), call.replace("index\":0", "index\":-1"))) {
            reject(delta("[$bad]", "\"tool_calls\""))
        }
        val split = delta("[${call.replace("{}", "{")}]") + "\n\n"
        reject(split + delta("""[{"index":0,"id":"tc-b","function":{"arguments":"}"}}]""", "\"tool_calls\""))
        val first = delta("[$call]") + "\n\n"
        for (tail in listOf("""{"index":0,"id":"tc-b"}""", """{"index":0,"function":{"name":"late"}}""")) {
            reject(first + delta("[$tail]", "\"tool_calls\""))
        }
    }

    @Test fun rejectsCorruptionAfterValidToolCall() = runBlocking {
        val first = delta("[$call]") + "\n\n"
        reject(first + """data: {"choices":[{"index":1,"delta":{},"finish_reason":"tool_calls"}]}""")
        reject(first + delta("{}", "\"tool_calls\""))
        reject(first + delta("""[{"index":0,"id":42}]""", "\"tool_calls\""))
        reject(first + delta("""[{"index":0,"function":{"name":false}}]""", "\"tool_calls\""))
        reject(delta("[$call]", "\"length\"") + "\n\n" + delta("[]", "\"tool_calls\""))
    }
}
