package com.paos.gateway

import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.ChatRole
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolCallSpec
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.protocol.AapCodec
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapToolHandler
import com.paos.protocol.AapTransport
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.InMemoryAapTransport
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** In-process AAP costs. A first use of a synthetic transport counts as one open, never an Android bind. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING) // Run comparisons before unrelated cases warm up the JVM.
class GatewayScaleTest {
    private class Counters {
        val opens = AtomicInteger()
        val active = AtomicInteger()
        val describe = AtomicInteger()
        val manifests = AtomicInteger()
        val calls = AtomicInteger()
        val metadataBytes = AtomicInteger()
        val scans = AtomicInteger()
    }

    private class Peer(
        val index: Int,
        val appId: String = "paos.fixture$index",
        val version: Long = 1L,
        val hinted: Boolean = true
    ) {
        val pkg = "test.paos.fixture$index"
        val permission = "fixture$index.read"
        val identity = TrustedAppIdentity(
            transportKind = TrustedAppIdentity.TRANSPORT_IN_MEMORY,
            principalId = "pkg=$pkg;cert=signed", appId = appId
        )
        val reads = AtomicInteger()
        private val handlers = List(4) { op ->
            object : AapToolHandler {
                override val descriptor = ToolDescriptor(
                    name = "fixture$index.read$op", description = "Read synthetic record $op",
                    inputSchema = buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {})
                        put("additionalProperties", false)
                    },
                    outputSchema = buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("id", buildJsonObject { put("type", "string") })
                        })
                        put("required", JsonArray(listOf(JsonPrimitive("id"))))
                        put("additionalProperties", false)
                    },
                    requiredPermissions = listOf(permission), sideEffect = SideEffect.READ_ONLY,
                    idempotency = IdempotencySpec(required = false),
                    outputDataClassification = if (hinted) null else DataClassification.PUBLIC
                )

                override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                    reads.incrementAndGet()
                    return ToolExecutionOutcome(buildJsonObject { put("id", "$appId/$op") })
                }
            }
        }
        private val dispatcher = AapDispatcher(
            AppDescribeResult(
                appId = appId, appName = appId, appVersion = version.toString(),
                instanceGeneration = if (version == 1L) "generation-$index" else "generation-$index-$version"
            ),
            handlers
        )

        fun endpoint(count: Counters, degraded: Boolean): DiscoveredEndpoint {
            val opened = AtomicBoolean(false)
            val delegate = InMemoryAapTransport(
                dispatcher, simulatedDelayMs = if (degraded && index == 1) 10L else 0L,
                available = !degraded || index < 2
            )
            val transport = object : AapTransport {
                override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                    if (opened.compareAndSet(false, true)) {
                        count.opens.incrementAndGet()
                        count.active.incrementAndGet()
                    }
                    val method = AapCodec.parseRequest(requestJson).getOrThrow().method
                    when (method) {
                        "app/describe" -> count.describe.incrementAndGet()
                        "tools/list" -> count.manifests.incrementAndGet()
                        "tools/call" -> count.calls.incrementAndGet()
                    }
                    val reply = delegate.sendRaw(requestJson, caller, timeoutMs)
                    if (method != "tools/call") count.metadataBytes.addAndGet(reply.toByteArray().size)
                    return reply
                }
            }
            return DiscoveredEndpoint(
                endpointKey = "$pkg/.Service", packageName = pkg, serviceName = "$pkg.Service",
                verifiedUid = 10100 + index, certSha256 = "signed", transport = transport,
                transportKind = identity.transportKind, stillTrustedForDiscovery = { true },
                expectedAppId = appId.takeIf { hinted }, installVersion = version,
                isConnected = { opened.get() },
                disconnect = { if (opened.compareAndSet(true, false)) count.active.decrementAndGet() }
            )
        }
    }

    private class Network(size: Int, val degraded: Boolean = false) : EndpointDiscovery {
        val peers = MutableList(size) { Peer(it) }
        val count = Counters()
        val gateway = PhoneGateway(this, InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val adapter = GatewayAgentToolExecutor(gateway)

        override suspend fun discover(): DiscoveryResult {
            count.scans.incrementAndGet()
            return DiscoveryResult(peers.map { it.endpoint(count, degraded) }, emptyList())
        }

        suspend fun prepare(targets: List<Peer>, full: Boolean) {
            if (full) gateway.ensureAllApps()
            else gateway.ensureApps(targets.map { it.appId }.toSet())
        }
    }

    @Test fun compareColdWarmAndUnrelatedFaults() = runBlocking {
        // One unreported warm-up per case; each measured round starts with an empty gateway.
        for (size in listOf(6, 20, 50)) {
            for (round in 0..10) {
                for (mode in listOf("single", "three", "full", "degraded")) {
                    val net = Network(size, mode == "degraded")
                    net.peers.forEach { net.gateway.permissionStore.grant(it.identity, it.permission) }
                    val targets = net.peers.take(when (mode) {
                        "three" -> 3
                        "full" -> 0
                        else -> 1
                    })
                    try {
                        measure(net, mode, targets, round)
                        if (mode == "single") measure(net, "warm", targets, round)
                    } finally {
                        net.gateway.shutdown()
                    }
                    assertEquals(0, net.count.active.get())
                }
            }
        }
    }

    private suspend fun measure(net: Network, mode: String, targets: List<Peer>, round: Int) {
        val c = net.count
        val opens = c.opens.get()
        val describes = c.describe.get()
        val manifests = c.manifests.get()
        val calls = c.calls.get()
        val bytes = c.metadataBytes.get()
        val scans = c.scans.get()
        val started = System.nanoTime()
        net.prepare(targets, mode == "full")
        val tools = net.adapter.listAuthorizedTools()
        val ready = System.nanoTime()
        if (mode == "full") assertEquals(net.peers.size * 4, tools.size)
        for (peer in targets) {
            val tool = tools.single { it.trustRef.appId == peer.appId && it.aapToolName == "fixture${peer.index}.read0" }
            val before = peer.reads.get()
            val receipt = net.adapter.executeTool(AgentToolCallRequest(
                trustRef = tool.trustRef, aapToolName = tool.aapToolName, arguments = buildJsonObject {},
                expectedAppInstanceGeneration = tool.appInstanceGeneration
            ))
            assertTrue(receipt.errorType, receipt.isSuccess)
            assertEquals(JsonPrimitive("${peer.appId}/0"), receipt.output?.get("id"))
            assertEquals(before + 1, peer.reads.get())
        }
        val end = System.nanoTime()
        assertEquals(targets.size, c.calls.get() - calls)
        val expectedOpen = when (mode) {
            "warm" -> 0
            "full" -> net.peers.size
            else -> targets.size
        }
        assertEquals("unrelated transport used in $mode", expectedOpen, c.opens.get() - opens)
        if (round != 0) println("PAOS_SCALE " + buildJsonObject {
            put("size", net.peers.size)
            put("round", round)
            put("mode", mode)
            put("scans", c.scans.get() - scans)
            put("opens", c.opens.get() - opens)
            put("describe", c.describe.get() - describes)
            put("manifests", c.manifests.get() - manifests)
            put("metadataBytes", c.metadataBytes.get() - bytes)
            put("tools", tools.size)
            put("calls", c.calls.get() - calls)
            put("active", c.active.get())
            put("readyUs", (ready - started) / 1000)
            put("callUs", (end - ready) / 1000)
            put("totalUs", (end - started) / 1000)
        })
    }

    @Test fun unhintedNewAppUsesStandardLiveAuthorizationAndValidation() = runBlocking {
        val net = Network(6)
        val peer = Peer(60, hinted = false)
        net.peers.add(peer)
        val secure = SecureToolExecutor(net.adapter, object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = error("Unexpected write")
        })
        try {
            net.gateway.ensureAllApps()
            assertTrue(secure.listAuthorizedTools().isEmpty())
            val app = net.gateway.apps.value.single { it.appId == peer.appId }
            assertEquals(peer.identity, app.identity)
            net.gateway.permissionStore.grant(app.identity, peer.permission)
            val live = secure.listAuthorizedTools().single { it.aapToolName == "fixture60.read1" }
            val request = SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.localAgent(), runId = "new-app", trustRef = live.trustRef,
                aapToolName = live.aapToolName, expectedToolDefinition = live, arguments = buildJsonObject {}
            )
            val descriptions = net.count.describe.get()
            val manifests = net.count.manifests.get()
            val script = object : ModelProvider {
                override val providerName = "Script"
                override val modelId = "fixture"
                override val providerFingerprint = "synthetic"
                override val endpointHost = "fixture.invalid"
                override suspend fun testConnection() = ConnectionTestReport(true, true, true, "fixture")
                var turns = 0
                override suspend fun complete(request: ModelRequest): ModelResult {
                    if (++turns == 1) {
                        val alias = request.tools.single { live.aapToolName in it.description }.name
                        return ModelResult.Success(null, listOf(ToolCallSpec("one-read", alias, "{}")))
                    }
                    val reply = request.messages.single { it.role == ChatRole.TOOL }
                    assertTrue("${peer.appId}/1" in reply.content.orEmpty())
                    return ModelResult.Success("Received fixture 1", emptyList())
                }
            }
            val result = AgentRuntime(secure, InMemoryCloudEgressStore()).executeRun(
                "Read fixture60.read1 in paos.fixture60", emptyList(), script
            )
            assertEquals(RunState.COMPLETED, result.finalState)
            assertEquals(peer.appId, result.toolRecords.single().appId)
            assertEquals(live.aapToolName, result.toolRecords.single().aapToolName)
            assertEquals(2, script.turns)
            println("PAOS_SECURE_READ describe=${net.count.describe.get() - descriptions} " +
                "manifests=${net.count.manifests.get() - manifests} calls=${net.count.calls.get()}")
            assertTrue("Approved tool was not live-checked", net.count.manifests.get() > manifests)
            net.gateway.permissionStore.revoke(app.identity, peer.permission)
            assertEquals(ToolExecutionStatus.DENIED_PERMISSION, secure.execute(request).toolResult.status)
            assertEquals(1, peer.reads.get())
            assertEquals(1, net.count.calls.get())
        } finally {
            net.gateway.shutdown()
        }
    }

    @Test fun conflictsDoNotObstructAnIndependentTarget() = runBlocking {
        val net = Network(50)
        val disputed = net.peers[0].appId
        net.peers[49] = Peer(49, appId = disputed)
        try {
            val peer = net.peers[1]
            net.gateway.permissionStore.grant(peer.identity, peer.permission)
            net.gateway.ensureApps(setOf(disputed, peer.appId))
            val apps = net.gateway.apps.value
            assertTrue(apps.any { it.appId == disputed && it.status == AppConnectionStatus.IDENTITY_CONFLICT })
            assertTrue(apps.none { it.appId == disputed && it.status == AppConnectionStatus.CONNECTED })
            assertEquals(4, net.adapter.listAuthorizedTools().size)
            val denied = net.gateway.callTool(disputed, "fixture0.read0", buildJsonObject {})
            assertTrue(denied.envelope.isError)
            assertEquals(0, net.count.calls.get())
            measure(net, "warm", listOf(peer), 0)
        } finally {
            net.gateway.shutdown()
        }
    }

    @Test fun concurrentWaitersShareOneSlowTargetAndVersionChangeDropsTheOldRoute() = runBlocking {
        val net = Network(50, degraded = true)
        val peer = net.peers[1]
        try {
            net.gateway.discoverApps()
            assertEquals(0, net.count.opens.get())
            val target = setOf(peer.appId)
            List(16) {
                async(Dispatchers.Default) {
                    net.gateway.ensureApps(target)
                    assertTrue(net.gateway.apps.value.any {
                        it.appId == peer.appId && it.status == AppConnectionStatus.CONNECTED
                    })
                }
            }.awaitAll()
            assertEquals(1, net.count.opens.get())
            assertEquals(1, net.count.describe.get())
            assertEquals(1, net.count.manifests.get())
            val prior = net.gateway.apps.value.single { it.appId == peer.appId }
            net.gateway.permissionStore.grant(prior.identity, peer.permission)
            net.peers[1] = Peer(1, version = 2)
            net.gateway.ensureApps(target)
            val latest = net.gateway.apps.value.single { it.appId == peer.appId }
            assertEquals("2", latest.appVersion)
            assertTrue(prior.instanceGeneration != latest.instanceGeneration)
            assertEquals(2, net.count.opens.get())
            assertEquals(1, net.count.active.get())
            val obsolete = net.gateway.callTool(
                peer.appId, "fixture1.read0", buildJsonObject {}, expectedApp = prior
            )
            assertTrue(obsolete.envelope.isError)
            assertEquals(0, net.count.calls.get())
            net.peers.removeAt(1)
            net.gateway.discoverApps()
            assertTrue(net.gateway.apps.value.none { it.appId == peer.appId })
            assertEquals(0, net.count.active.get())
        } finally {
            net.gateway.shutdown()
        }
    }

    @Test fun idleReleaseKeepsTheCatalogBoundedAcrossReconnections() = runBlocking {
        val net = Network(50)
        val targets = net.peers.take(3).map { it.appId }.toSet()
        try {
            for (cycle in 1..50) {
                net.gateway.ensureApps(targets)
                assertEquals(3, net.count.active.get())
                net.gateway.releaseIdleConnections()
                assertEquals(0, net.count.active.get())
                assertEquals(50, net.gateway.apps.value.size)
                assertTrue(net.gateway.apps.value.none { it.status == AppConnectionStatus.CONNECTED })
                if (cycle in listOf(1, 25, 50)) {
                    // Host JVM trend only. The deterministic assertions cover live resources, not GC timing.
                    val runtime = Runtime.getRuntime()
                    runtime.gc()
                    val heap = runtime.totalMemory() - runtime.freeMemory()
                    println("PAOS_IDLE cycles=$cycle opens=${net.count.opens.get()} live=${net.count.active.get()} " +
                        "heapBytes=$heap")
                }
            }
            assertEquals(150, net.count.opens.get())
        } finally {
            net.gateway.shutdown()
        }
    }
}
