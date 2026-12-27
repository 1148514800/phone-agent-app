package com.paos.gateway

import com.paos.agent.core.*
import com.paos.agent.core.autonomous.AutonomousTaskOrchestrator
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.protocol.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Paired host task measurements. Only the endpoints, signer identities, operator and model are
 * synthetic. A new runtime is used in both arms. Only the second arm reuses the gateway.
 * scripts/task_comparison.py deploys this source to isolated v0.5.5 and v0.6.0 checkouts.
 */
class TaskComparisonTest {
    private data class Job(val name: String, val goal: String, val tools: List<String> = emptyList())
    private val jobs = listOf(
        Job("chat", "Hello"),
        Job("translate", "翻译：Good morning!"),
        Job("summarize", "Summarize: Jane bought coffee. Sam ordered tea."),
        Job("write", "Create a note", listOf("notes.create")),
        Job("todo", "List my todos", listOf("todo.list")),
        Job("calendar", "List my calendar events", listOf("calendar.list")),
        Job("alarm", "What is my next alarm?", listOf("alarm.next")),
        Job("three", "List my notes, todos and calendar events", listOf("notes.list", "todo.list", "calendar.list")),
        Job("wide", "Create a note", listOf("notes.create"))
    )

    private class Script(private val task: Job) : ModelProvider {
        override val providerName = "Script"
        override val modelId = "compare"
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
            if (task.tools.isEmpty() || request.messages.any { it.role == ChatRole.TOOL }) {
                return ModelResult.Success("Done.", emptyList())
            }
            val user = request.messages.last().content.orEmpty()
            val name = if (task.tools.size == 1) task.tools.single() else {
                task.tools[task.tools.indices.single { "Execute step s${it + 1}" in user }]
            }
            val alias = name.replace(".", "__")
            check(request.tools.any { it.name == alias })
            val input = if (name == "notes.create") """{"title":"fixture"}""" else "{}"
            return ModelResult.Success(null, listOf(ToolCallSpec("op-$alias", alias, input)))
        }
    }

    // Synthetic strings only. Decode measurement metadata outside the timed operation.
    private data class Exchange(val request: String, val reply: String, val ns: Long)

    private class Fixture(wide: Boolean) : EndpointDiscovery, ApprovalGate {
        val gateway = PhoneGateway(this, InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val adapter = GatewayAgentToolExecutor(gateway)
        val rows = mutableMapOf<String, String>()
        val calls = mutableListOf<String>()
        val wire = ConcurrentLinkedQueue<Exchange>()
        val opens = AtomicInteger()
        val active = AtomicInteger()
        var scans = 0
        var approvals = 0
        private val empty = buildJsonObject { put("type", "object") }
        private val title = Json.parseToJsonElement(
            """{"type":"object","properties":{"title":{"type":"string"}},"required":["title"]}"""
        ).jsonObject
        private val resultSchema = Json.parseToJsonElement(
            """{"type":"object","properties":{"id":{"type":"string"},"revision":{"type":"integer"}},"required":["id"]}"""
        ).jsonObject

        private fun handler(name: String) = object : AapToolHandler {
            val write = name == "notes.create"
            override val descriptor = ToolDescriptor(
                name, "Fixture operation $name", if (write) title else empty, resultSchema,
                listOf(name.substringBefore('.') + if (write) ".write" else ".read"),
                if (write) SideEffect.WRITE else SideEffect.READ_ONLY, IdempotencySpec(write), DataClassification.PUBLIC
            )

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                calls += name
                val replayed = if (write) {
                    val key = requireNotNull(context.idempotencyKey)
                    val value = context.arguments.getValue("title").jsonPrimitive.content
                    rows.putIfAbsent(key, value) != null
                } else false
                return ToolExecutionOutcome(buildJsonObject {
                    put("id", "$name-row")
                    put("revision", 1)
                    if (write) put("noteId", "$name-row")
                }, replayed)
            }
        }

        private val peers = listOf("notes", "todo", "calendar", "camera", "gallery", "alarm").mapIndexed { index, app ->
            val id = "paos.$app"
            val pkg = "fixture.$app"
            val trust = TrustedAppIdentity(
                transportKind = TrustedAppIdentity.TRANSPORT_ANDROID_BINDER, principalId = "pkg=$pkg;cert=same", appId = id
            )
            val operations = mutableListOf("$app.list")
            if (app == "notes") operations += "notes.create"
            if (app == "alarm") operations += "alarm.next"
            val width = if (wide && app == "notes") 48 else 6
            while (operations.size < width) operations += "$app.lookup${operations.size}"
            val handlers = operations.map(::handler)
            handlers.flatMap { it.descriptor.requiredPermissions }.distinct().forEach { gateway.permissionStore.grant(trust, it) }
            val info = AppDescribeResult(appId = id, appName = app, appVersion = "1", instanceGeneration = "gen-$app")
            val api = InMemoryAapTransport(AapDispatcher(info, handlers))
            val opened = AtomicBoolean(false)
            val transport = object : AapTransport {
                override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                    if (opened.compareAndSet(false, true)) {
                        opens.incrementAndGet()
                        active.incrementAndGet()
                    }
                    val start = System.nanoTime()
                    val result = api.sendRaw(requestJson, caller, timeoutMs)
                    val time = System.nanoTime() - start
                    wire.add(Exchange(requestJson, result, time))
                    return result
                }
            }
            DiscoveredEndpoint(
                endpointKey = "$pkg/.Service", packageName = pkg, serviceName = "$pkg.Service",
                verifiedUid = 10_000 + index, certSha256 = "same", transport = transport,
                stillTrustedForDiscovery = { true },
                expectedAppId = id, isConnected = opened::get, // since 0.6.0
                disconnect = { if (opened.compareAndSet(true, false)) active.decrementAndGet() }
            )
        }

        override suspend fun discover(): DiscoveryResult {
            scans++
            return DiscoveryResult(peers, emptyList())
        }

        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            approvals++
            return request.approve()
        }
    }

    private fun bytes(r: ModelRequest) = buildJsonObject {
        put("messages", Json.encodeToJsonElement(r.messages))
        put("tools", buildJsonArray {
            for (t in r.tools) add(buildJsonObject {
                put("name", t.name)
                put("description", t.description)
                put("parameters", t.parametersSchema)
            })
        })
        put("maxOutputTokens", r.maxOutputTokens)
        put("timeoutMs", r.timeoutMs)
    }.toString().toByteArray().size

    private suspend fun measure(task: Job, endpoint: Fixture, warm: Boolean, round: Int): Boolean {
        val script = Script(task)
        val runner = AutonomousTaskOrchestrator(AgentRuntime(endpoint.adapter, endpoint, InMemoryCloudEgressStore()))
        val before = endpoint.rows.size
        endpoint.calls.clear()
        endpoint.wire.clear()
        endpoint.opens.set(0)
        endpoint.approvals = 0
        endpoint.scans = 0
        val start = System.nanoTime()
        var elapsed = 0L
        var path = "NONE"
        val failure = try {
            // 0.5.5 entry point: eager catalog on the first task only
            val result = runner.execute(task.goal, emptyList(), script)
            elapsed = System.nanoTime() - start
            path = result.executionPath.name
            val writes = task.tools.count { it == "notes.create" }
            when {
                result.verification.status != GoalVerificationStatus.COMPLETED -> result.verification.status.name
                result.executionPath != (if (task.name == "three") TaskExecutionPath.SLOW else TaskExecutionPath.FAST) -> "ROUTE"
                endpoint.calls != task.tools -> "CALLS"
                endpoint.approvals != writes -> "APPROVALS"
                endpoint.rows.size != before + writes || endpoint.rows.values.any { it != "fixture" } -> "STORAGE"
                else -> "OK"
            }
        } catch (e: Exception) {
            elapsed = System.nanoTime() - start
            e.javaClass.simpleName
        }
        val traffic = endpoint.wire.groupBy { AapCodec.parseRequest(it.request).getOrThrow().method }
        val lists = traffic["tools/list"].orEmpty()
        println("PAOS_TASK " + buildJsonObject {
            put("case", task.name)
            put("warm", warm)
            put("round", round)
            put("status", failure)
            put("route", path)
            put("us", elapsed / 1000)
            put("scans", endpoint.scans)
            put("opened", endpoint.opens.get())
            put("active", endpoint.active.get())
            put("describes", traffic["app/describe"].orEmpty().size)
            put("manifests", lists.size)
            put("calls", traffic["tools/call"].orEmpty().size)
            put("inBytes", endpoint.wire.sumOf { it.request.toByteArray().size })
            put("outBytes", endpoint.wire.sumOf { it.reply.toByteArray().size })
            put("listBytes", lists.sumOf { it.reply.toByteArray().size })
            put("listUs", lists.sumOf { it.ns } / 1000)
            put("apiUs", endpoint.wire.sumOf { it.ns } / 1000)
            put("approvals", endpoint.approvals)
            put("models", script.requests.size)
            put("modelBytes", script.requests.sumOf(::bytes))
            put("tools", script.requests.sumOf { it.tools.size })
        })
        return failure == "OK"
    }

    @Test fun pairedTaskCosts() = runBlocking {
        val iterations = System.getenv("PAOS_TASK_ROUNDS")?.toInt()?.coerceIn(1, 100) ?: 1
        runPairs(iterations)
    }

    internal suspend fun runPairs(
        iterations: Int,
        observe: suspend (String, Boolean, Int, suspend () -> Boolean) -> Boolean = { _, _, _, run -> run() }
    ) {
        val warmup = if (iterations == 1) 0 else 5
        var failed = 0
        for (round in (1 - warmup)..iterations) {
            for (task in if (round % 2 == 0) jobs.asReversed() else jobs) {
                val fixture = Fixture(task.name == "wide")
                try {
                    for (warm in listOf(false, true)) {
                        if (!observe(task.name, warm, round) { measure(task, fixture, warm, round) }) failed++
                    }
                } finally {
                    fixture.gateway.shutdown()
                    check(fixture.active.get() == 0)
                }
            }
        }
        check(failed == 0) { "$failed failed task checks" }
    }
}
