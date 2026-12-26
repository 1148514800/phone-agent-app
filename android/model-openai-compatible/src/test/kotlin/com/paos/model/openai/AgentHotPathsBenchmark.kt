package com.paos.model.openai

import com.paos.agent.core.*
import com.paos.agent.core.autonomous.CapabilityCatalog
import com.paos.agent.core.autonomous.TaskRouter
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.system.measureNanoTime

/** Local, synthetic workloads. No network, credentials, device or private data. */
object AgentHotPathsBenchmark {
    @Volatile private var sink = 0

    @JvmStatic fun main(args: Array<String>) {
        if (args.singleOrNull() == "payload") return ChatPayloadBenchmark.run()
        val configs = List(16) { ModelProviderConfig("Cloud $it", "https://EXAMPLE.org:443/V1/", "model-$it") }
        val schema = Json.parseToJsonElement("""{"type":"object","properties":{"title":{"type":"string"},"priority":{"type":"string","enum":["high","low"]}},"required":["title"]}""").jsonObject
        val tools = listOf("notes", "todo", "calendar").flatMap { app ->
            val ref = AgentAppTrustRef("local", "android-binder", "pkg=com.paos.$app;cert=test", "paos.$app", app)
            listOf("list", "get", "create", "delete").map { op ->
                val effect = when (op) {
                    "list", "get" -> SideEffect.READ_ONLY
                    "create" -> SideEffect.WRITE
                    else -> SideEffect.DESTRUCTIVE
                }
                AgentCallableTool(ref, "$app.$op", "$op $app", schema, schema, listOf("$app.$op"), effect, effect != SideEffect.READ_ONLY)
            }
        }
        val caps = ModelCapabilities(ModelProviderKind.CLOUD, true, ToolCallingSupport.NATIVE, 8192, 1024)
        val router = TaskRouter()
        fun catalog() = CapabilityCatalog.build(tools, AgentRunExecutionPolicy.INTERACTIVE_DEFAULT, caps)
        val catalogs = List(tools.size) { CapabilityCatalog.build(tools.take(it + 1), AgentRunExecutionPolicy.INTERACTIVE_DEFAULT, caps) }
        val answers = List(16) { "今天有 $it 个待办，已按优先级排序。".repeat(10) }
        sample("local-text-parse", 10000) { LocalStructuredToolCallParser.parse(answers[it and 15], emptyList()).hashCode() }
        sample("config-validate-repeat", 20000) { configs[it and 15].validateEndpointSecurity()?.hashCode() ?: 1 }
        sample("catalog-planner-prompt-repeat", 20000) { catalogs[it % catalogs.size].toPromptSummary().length }
        sample("config-repeat", 20000) { configs[it and 15].computeFingerprint().hashCode() }
        sample("config-new", 10000) { configs[it and 15].copy(modelId = "model-$it").computeFingerprint().hashCode() }
        sample("catalog-build", 3000) { catalog().allTools.size }
        sample("catalog-route", 3000) { router.routeInitial("List my notes", catalog()).reasonCode.hashCode() }
        sample("catalog-planner-prompt", 3000) { catalog().toPromptSummary().hashCode() }
    }

    private inline fun sample(name: String, iterations: Int, block: (Int) -> Int) {
        // Keep the warm-up long enough for the JVM to compile even the cached paths.
        val started = System.nanoTime()
        val times = ArrayList<Double>(7)
        do {
            val warmingUp = System.nanoTime() - started < 250_000_000L
            val elapsed = measureNanoTime {
                var sum = 0
                repeat(iterations) { sum = 31 * sum + block(it) }
                sink = sum
            }
            if (!warmingUp) times.add(elapsed.toDouble() / iterations)
        } while (times.size < 7)
        println("$name median_ns=${times.sorted()[3]} checksum=$sink ns_per_op=$times")
    }
}
