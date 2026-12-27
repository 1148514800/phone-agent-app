package com.paos.gateway

import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapTransport
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.InMemoryAapTransport
import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointPriorityTest {
    @Test fun targetStartsAheadOfUnclassifiedPeersButStillAwaitsOwnershipChecks() = runTest {
        val gate = CompletableDeferred<Unit>()
        val unclassifiedStarted = CompletableDeferred<Unit>()
        val started = mutableSetOf<String>()
        val target = "app.target"
        fun peer(name: String, id: String? = null): DiscoveredEndpoint {
            val transport = InMemoryAapTransport(AapDispatcher(
                AppDescribeResult(appId = name, appName = name, appVersion = "1", instanceGeneration = "g1"),
                emptyList()
            ))
            return DiscoveredEndpoint(name, name, "Service", 123, "cert", object : AapTransport {
                override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                    started.add(name)
                    if (id == null) {
                        unclassifiedStarted.complete(Unit)
                        gate.await()
                    }
                    return transport.sendRaw(requestJson, caller, timeoutMs)
                }
            }, expectedAppId = id)
        }
        val gateway = PhoneGateway(object : EndpointDiscovery {
            override suspend fun discover() = DiscoveryResult(listOf(
                peer("app.a"), peer("app.b"), peer(target, target), peer("app.other", "app.other")
            ), emptyList())
        }, InMemoryPermissionStore(), InMemoryCallHistoryStore())
        val trace = TaskTrace()
        try {
            withContext(trace) {
                val first = async { gateway.ensureApps(setOf(target)) }
                unclassifiedStarted.await()
                assertEquals(target, started.first())
                assertFalse(first.isCompleted)
                gate.complete(Unit)
                assertEquals(AppConnectionStatus.CONNECTED, first.await().single { it.appId == target }.status)
                gateway.ensureApps(setOf(target))
            }
            assertEquals(setOf(target, "app.a", "app.b"), started)
            val traceCounts = trace.snapshot().groupingBy { it.stage }.eachCount()
            assertEquals(3, traceCounts[TraceStage.CONNECTION_MISS])
            assertEquals(1, traceCounts[TraceStage.CONNECTION_HIT])
            assertEquals(2, traceCounts[TraceStage.INVENTORY])
            assertTrue(gateway.connectingAppIds.value.isEmpty())
        } finally {
            gateway.shutdown()
        }
    }
}
