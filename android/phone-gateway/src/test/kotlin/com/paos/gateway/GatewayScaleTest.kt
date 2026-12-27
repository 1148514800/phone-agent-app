package com.paos.gateway

import com.paos.agent.core.AgentToolCallRequest
import com.paos.protocol.AapCodec
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapToolHandler
import com.paos.protocol.AapTransport
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.InMemoryAapTransport
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** In-process AAP costs. A first use of a synthetic transport counts as one open, never an Android bind. */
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

    private class Peer(val index: Int) {
        val appId = "paos.fixture$index"
        val pkg = "test.$appId"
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
                    idempotency = IdempotencySpec(required = false)
                )

                override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                    reads.incrementAndGet()
                    return ToolExecutionOutcome(buildJsonObject { put("id", "$appId/$op") })
                }
            }
        }
        private val dispatcher = AapDispatcher(
            AppDescribeResult(appId = appId, appName = appId, appVersion = "1", instanceGeneration = "generation-$index"),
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
                disconnect = { if (opened.compareAndSet(true, false)) count.active.decrementAndGet() }
            )
        }
    }

    private class Network(size: Int, val degraded: Boolean = false) : EndpointDiscovery {
        val peers = List(size) { Peer(it) }
        val count = Counters()
        val gateway = PhoneGateway(this, InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val adapter = GatewayAgentToolExecutor(gateway)

        override suspend fun discover(): DiscoveryResult {
            count.scans.incrementAndGet()
            return DiscoveryResult(peers.map { it.endpoint(count, degraded) }, emptyList())
        }

        suspend fun prepare(targets: List<Peer>, full: Boolean) {
            // v0.5.5 eagerly discovers every endpoint when entering an empty catalog.
            if (full || gateway.apps.value.isEmpty()) gateway.rescanApps()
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
}
