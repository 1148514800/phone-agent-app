package com.paos.agent.core

import com.paos.agent.core.autonomous.AutonomousTaskOrchestrator
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Compare eagerly offered and task-scoped tools in the same JVM. No Android IPC or model inference. */
class DemandPayloadTest {
    private val apps = listOf("notes", "todo", "calendar", "camera", "gallery", "alarm")
    private val ids = apps.map { "paos.$it" }.toSet()
    private val schema = buildJsonObject { put("type", "object"); put("properties", buildJsonObject {}) }
    private val catalog = apps.flatMap { app ->
        listOf("list", if (app == "alarm") "next" else "get").map { verb ->
            AgentCallableTool(
                trustRef = AgentAppTrustRef("local", "android-binder", "fixture-$app", "paos.$app", app),
                aapToolName = "$app.$verb", description = "Synthetic $verb operation for $app",
                inputSchema = schema, outputSchema = schema, requiredPermissions = listOf("$app.read"),
                sideEffect = SideEffect.READ_ONLY, idempotencyRequired = false,
                outputDataClassification = DataClassification.PUBLIC
            )
        }
    }

    private data class Case(val name: String, val goal: String, val reads: List<String> = emptyList())
    private val cases = listOf(
        Case("chat", "你好"),
        Case("translate", "翻译：Good morning!"),
        Case("summarize", "Summarize: Jane bought coffee. Sam ordered tea."),
        Case("single", "List my notes", listOf("notes.list")),
        Case("alarm", "What is my next alarm?", listOf("alarm.next")),
        Case("three", "List my notes, todos and calendar events", listOf("notes.list", "todo.list", "calendar.list"))
    )

    private inner class Source(override val supportsTargetedDiscovery: Boolean) : AgentToolExecutor {
        val ready = if (supportsTargetedDiscovery) mutableSetOf() else ids.toMutableSet()
        val calls = mutableListOf<String>()
        var prepares = 0

        override suspend fun prepareLocalApps(appIds: Set<String>?) {
            prepares++
            ready.addAll(appIds ?: ids)
        }

        override suspend fun listAuthorizedTools() = catalog.filter { it.trustRef.appId in ready }

        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            val tool = listAuthorizedTools().single {
                it.trustRef == request.trustRef && it.aapToolName == request.aapToolName
            }
            assertEquals(SideEffect.READ_ONLY, tool.sideEffect)
            calls += tool.aapToolName
            return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                put("count", 1)
                put("id", "${tool.trustRef.appId}-row")
            })
        }
    }

    private class Script(private val task: Case) : ModelProvider {
        override val providerName = "Script"
        override val modelId = "payload"
        override val providerFingerprint = "synthetic"
        override val endpointHost = "fixture.invalid"
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "fixture")
        val requests = mutableListOf<ModelRequest>()

        override suspend fun complete(request: ModelRequest): ModelResult {
            check(request.cloudSendRecheck?.invoke() == null)
            requests += request
            val sys = request.messages.first().content.orEmpty()
            if ("PAOS Autonomous Planning Engine" in sys) return ModelResult.Success(
                """{"goal":"List notes, todos and calendar events","steps":[
                    {"stepId":"s1","stepGoal":"List notes","dependencies":[],"suggestedTools":["notes__list"]},
                    {"stepId":"s2","stepGoal":"List todos","dependencies":["s1"],"suggestedTools":["todo__list"]},
                    {"stepId":"s3","stepGoal":"List calendar events","dependencies":["s2"],"suggestedTools":["calendar__list"]}
                ]}""", emptyList()
            )
            if ("strict goal verifier" in sys) return ModelResult.Success(
                """{"goalSatisfied":true,"reason":"Three reads reported."}""", emptyList()
            )
            if (task.reads.isEmpty() || request.messages.any { it.role == ChatRole.TOOL }) {
                return ModelResult.Success("Done.", emptyList())
            }
            val user = request.messages.last().content.orEmpty()
            val name = if (task.reads.size == 1) task.reads.single() else {
                task.reads[task.reads.indices.single { "Execute step s${it + 1}" in user }]
            }
            val alias = name.replace(".", "__")
            assertTrue(request.tools.any { it.name == alias })
            return ModelResult.Success(null, listOf(ToolCallSpec("read-$alias", alias, "{}")))
        }
    }

    // A compact, provider-neutral UTF-8 JSON projection. Excludes network headers, secrets and callbacks.
    private fun payloadBytes(request: ModelRequest) = buildJsonObject {
        put("messages", Json.encodeToJsonElement(request.messages))
        put("tools", buildJsonArray {
            for (tool in request.tools) add(buildJsonObject {
                put("name", tool.name)
                put("description", tool.description)
                put("parameters", tool.parametersSchema)
            })
        })
        put("maxOutputTokens", request.maxOutputTokens)
        put("timeoutMs", request.timeoutMs)
    }.toString().toByteArray(Charsets.UTF_8).size

    @Test fun unrelatedToolHistoryDoesNotReopenAReleasedProvider() = runBlocking {
        val key = CloudEgressGrantKey(catalog.first().trustRef.grantScopeKey, "synthetic", CloudEgressDataScope.APP_SUMMARY)
        val grants = InMemoryCloudEgressStore().apply { grant(key.appGrantScopeKey, key.providerFingerprint, key.dataScope) }
        for (task in cases.filter { it.name == "chat" || it.name == "alarm" }) {
            val source = Source(true)
            val model = Script(task)
            val runtime = AgentRuntime(source, object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = error("No writes")
            }, grants)
            val prior = listOf(ModelMessage(ChatRole.ASSISTANT, "notes-derived", egressProvenance = setOf(key)))
            val result = runtime.executeRun(task.goal, prior, model)
            assertEquals(RunState.COMPLETED, result.finalState)
            assertTrue("paos.notes" !in source.ready)
            assertTrue(key !in result.egressProvenanceUsed)
            assertTrue(model.requests.all { r -> r.messages.none { it.content == "notes-derived" } })
        }
    }

    @Test fun explicitInlineDataAndFollowups() {
        assertEquals(emptySet<String>(), CapabilityDemand.select("翻译：明天会议推迟到十点"))
        assertEquals(emptySet<String>(), CapabilityDemand.select("Summarize: my photo album is ready."))
        assertEquals(emptySet<String>(), CapabilityDemand.select("翻译：“明早七点设置闹钟”"))
        assertEquals(emptySet<String>(), CapabilityDemand.select("Translate: \"set an alarm for 7\""))
        assertEquals(setOf("paos.notes"), CapabilityDemand.select("翻译：“Hello”，并保存到笔记"))
        assertEquals(setOf("paos.notes"), CapabilityDemand.select("Read my notes"))
        assertEquals(setOf("paos.alarm"), CapabilityDemand.select("把刚才那个改成七点", setOf("paos.alarm")))
        assertEquals(setOf("paos.alarm", "paos.calendar", "paos.todo"),
            CapabilityDemand.select("根据明天第一个会议提前一小时叫我起床，并创建晨跑待办"))
        assertEquals(setOf("paos.next"), CapabilityDemand.select("Open paos.next"))
        assertEquals(null, CapabilityDemand.select("Track my expenses"))
    }

    private suspend fun runCase(case: Case, targeted: Boolean, round: Int): Int {
        val source = Source(targeted)
        val provider = Script(case)
        val runtime = AgentRuntime(source, object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = error("No writes")
        }, InMemoryCloudEgressStore())
        val orchestrator = AutonomousTaskOrchestrator(runtime)
        val started = System.nanoTime()
        val result = orchestrator.execute(case.goal, emptyList(), provider)
        val elapsed = (System.nanoTime() - started) / 1000
        assertEquals(case.name, GoalVerificationStatus.COMPLETED, result.verification.status)
        assertEquals(if (case.reads.size > 1) TaskExecutionPath.SLOW else TaskExecutionPath.FAST, result.executionPath)
        assertEquals(case.reads, source.calls)
        val expected = case.reads.map { "paos." + it.substringBefore('.') }.toSet()
        assertEquals(if (targeted) expected else ids, source.ready)
        if (case.reads.size < 2) assertEquals(1 + case.reads.size, provider.requests.size)
        val bytes = provider.requests.sumOf(::payloadBytes)
        if (round > 0) println("PAOS_DEMAND " + buildJsonObject {
            put("case", case.name)
            put("round", round)
            put("targeted", targeted)
            put("apps", source.ready.sorted().joinToString(","))
            put("prepares", source.prepares)
            put("reads", source.calls.size)
            put("models", provider.requests.size)
            put("tools", provider.requests.sumOf { it.tools.size })
            put("bytes", bytes)
            put("totalUs", elapsed)
        })
        return provider.requests.size
    }

    @Test fun alternatingScopedAndEagerRequestsPreserveTheSameBusinessCalls() = runBlocking {
        for (round in -2..10) for (case in cases) {
            val scopedFirst = round % 2 == 0
            val a = runCase(case, scopedFirst, round)
            val b = runCase(case, !scopedFirst, round)
            assertEquals(case.name, a, b)
        }
    }
}
