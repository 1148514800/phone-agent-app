package com.paos.agent.core

import com.paos.protocol.IdempotencySpec
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.DataClassification
import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicDemandTest {
    private val alarm = "paos.alarm"
    private val notes = "paos.notes"
    private val courier = "sample.courier"
    private val library = "sample.library"
    private val policy = AgentRunExecutionPolicy.INTERACTIVE_DEFAULT
    private val schema = buildJsonObject { put("type", "object") }
    private fun read(app: String, tool: String, description: String) = AgentCallableTool(
        AgentAppTrustRef("local", "android-binder", "subject-$app", app, app.substringAfter('.')),
        tool, description, schema, schema, listOf("$app.read"), SideEffect.READ_ONLY, false, DataClassification.PUBLIC
    )
    private val tools = listOf(
        read(alarm, "alarm.next", "Next alarm"),
        read(notes, "notes.list", "Show notes"),
        read(courier, "shipping.lookup", "Track parcels, 查询运单"),
        read(library, "books.list", "借阅记录")
    )

    private fun hint(tool: AgentCallableTool, appId: String = tool.trustRef.appId, connected: Boolean = false): LocalCapabilityHint? =
        LocalCapabilityHint.from(appId, tool.trustRef.appName, listOf(ToolDescriptor(
            tool.aapToolName, tool.description, schema, schema, tool.requiredPermissions,
            tool.sideEffect, IdempotencySpec(false), DataClassification.PUBLIC
        )), connected)

    private inner class Source : AgentToolExecutor {
        override val supportsTargetedDiscovery = true
        val requests = mutableListOf<Set<String>?>()
        val ready = mutableSetOf<String>()
        val revoked = mutableSetOf<String>()
        val calls = mutableListOf<String>()
        var hints = tools.mapNotNull { hint(it) }
        var onPrepare: () -> Unit = {}
        override fun localCapabilityHints() = hints
        override suspend fun prepareLocalApps(appIds: Set<String>?) {
            requests += appIds
            onPrepare()
            ready.addAll(appIds ?: tools.map { it.trustRef.appId })
        }

        override suspend fun listAuthorizedTools() = tools.filter { it.trustRef.appId in ready && it.trustRef.appId !in revoked }
        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            assertTrue(listAuthorizedTools().any { it.trustRef == request.trustRef && it.aapToolName == request.aapToolName })
            calls += request.aapToolName
            return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("count", 1) })
        }
    }

    private suspend fun offered(src: Source, goal: String): Set<String> {
        val scoped = CapabilityDemand.prepare(src, policy, goal)
        return CapabilityDemand.authorized(src, scoped).mapTo(mutableSetOf()) { it.trustRef.appId }
    }

    @Test fun connectedButUnrelatedExtensionsAreNotInAlarmTurn() = runBlocking {
        val src = Source()
        src.ready.addAll(listOf(courier, library))
        assertEquals(setOf(alarm), offered(src, "What is my next alarm?"))
        assertEquals(listOf(setOf(alarm)), src.requests)
    }

    @Test fun mixedTaskCanReachAnExtensionWithoutNamingItsApp() = runBlocking {
        val src = Source()
        assertEquals(setOf(courier, notes), offered(src, "查询运单并查看笔记"))
    }

    @Test fun dynamicOnlyTaskTargetsOnePeerInsteadOfAll() = runBlocking {
        val src = Source()
        assertEquals(setOf(courier), offered(src, "Track my parcels"))
        assertEquals(listOf(setOf(courier)), src.requests)
    }

    @Test fun dynamicDescriptionsDistinguishPersonalQuestionsFromGeneralText() = runBlocking {
        val src = Source()
        assertTrue(offered(src, "What is my name?").isEmpty())
        assertTrue(offered(src, "What is a parcel?").isEmpty())
        assertTrue(src.requests.isEmpty())
        assertEquals(setOf(courier), offered(src, "What is my latest parcel?"))
        assertEquals(setOf(courier), offered(src, "Open sample.courier"))
        assertEquals(setOf(courier, notes), offered(src, "把运单写到笔记里"))
        assertEquals(setOf(courier, notes), offered(src, "Copy my parcels into notes"))
        assertEquals(setOf("paos.todo", "paos.calendar", alarm), CapabilityDemand.select("二十分钟后提醒我"))
    }

    @Test fun localHintsDoNotHideOrAuthorizePairedDeviceCapabilities() = runBlocking {
        val remote = tools[3].copy(trustRef = tools[3].trustRef.copy(deviceId = "peer", transportKind = "https-mtls"))
        val executor = object : AgentToolExecutor by Source() {
            override suspend fun listAuthorizedTools() = tools + remote
        }
        val local = policy.copy(allowRemoteDevices = false, candidateAppIds = setOf(alarm))
        assertEquals(listOf(tools[0]), CapabilityDemand.authorized(executor, local))
        assertEquals(listOf(tools[0], remote), CapabilityDemand.authorized(executor, local.copy(allowRemoteDevices = true)))
    }

    @Test fun broadFirstDiscoveryNarrowsTheOfferedToolsAndSkipsRedundantProbes() = runBlocking {
        val src = Source()
        src.hints = emptyList()
        src.onPrepare = { src.hints = tools.mapNotNull { hint(it, connected = true) } }
        assertEquals(setOf(courier), offered(src, "Track my parcels"))
        assertEquals(listOf(null), src.requests)
        src.hints = emptyList()
        assertEquals(setOf(courier, notes), offered(src, "查询运单并查看笔记"))
        assertEquals(listOf(null, setOf(notes)), src.requests)
    }

    @Test fun explicitAlarmIgnoresUnindexedPeersAndUnrelatedToolDefinitionsAtScale() = runBlocking {
        val src = Source()
        val definitions = List(100) {
            ToolDescriptor("books.lookup_$it", "Show available books", schema, schema, listOf("books.read"),
                SideEffect.READ_ONLY, IdempotencySpec(false), DataClassification.PUBLIC)
        }
        src.hints = List(49) { i ->
            checkNotNull(LocalCapabilityHint.from("sample.library$i", "Library", if (i == 0) emptyList() else definitions, false))
        } + checkNotNull(hint(tools[2]))
        assertEquals(setOf(alarm), offered(src, "明天，七点叫我"))
        assertEquals(setOf(courier), offered(src, "Track my parcels"))
        assertEquals(listOf(setOf(alarm), setOf(courier)), src.requests)
    }

    @Test fun chatInlineAlarmAndRecentFollowupsDoNotOpenOtherApps() = runBlocking {
        val src = Source()
        assertTrue(offered(src, "你好").isEmpty())
        assertTrue(offered(src, "Translate: \"please track parcels\"").isEmpty())
        assertTrue(offered(src, "总结：快递运单已经送达").isEmpty())
        assertTrue(src.requests.isEmpty())
        assertEquals(setOf(alarm), offered(src, "明早叫醒我"))
        val followup = CapabilityDemand.prepare(src, policy, "把刚才那个改成十分钟", setOf(courier))
        assertEquals(setOf(courier), followup.candidateAppIds)
        assertEquals(2, src.requests.size)
    }

    @Test fun hintsAreBoundedAndDoNotAuthorizeOrSurviveARevocation() = runBlocking {
        val src = Source()
        val large = read(courier, "shipping.lookup", "运单".repeat(300) + "irrelevant")
        val indexed = checkNotNull(hint(large))
        assertTrue(indexed.terms.size <= 64 && "irrelevant" !in indexed.terms)
        val scoped = CapabilityDemand.prepare(src, policy, "查询运单")
        assertEquals(setOf(courier), scoped.candidateAppIds)
        src.revoked += courier
        assertTrue(CapabilityDemand.authorized(src, scoped).isEmpty())
        assertTrue(src.calls.isEmpty())
    }

    @Test fun firstSnapshotMayBeWrongAndCanBeCorrectedBeforeFastDispatch() = runBlocking {
        val src = Source()
        val current = src.hints
        src.hints = listOf(checkNotNull(hint(tools[2], library)))
        src.onPrepare = { src.hints = current }
        var calls = 0
        val model = object : ModelProvider {
            override val providerName = "Script"
            override val modelId = "correction"
            override val providerFingerprint = "synthetic"
            override val endpointHost = "fixture.invalid"
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "fixture")
            override suspend fun complete(request: ModelRequest): ModelResult {
                assertEquals(listOf("shipping__lookup"), request.tools.map { it.name })
                return if (++calls == 1) ModelResult.Success(null, listOf(ToolCallSpec("read", "shipping__lookup", "{}")))
                    else ModelResult.Success("Done.", emptyList())
            }
        }
        val runtime = AgentRuntime(src, object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = error("Read only")
        }, InMemoryCloudEgressStore())
        val trace = TaskTrace()
        val result = withContext(trace) { runtime.executeRun("Track my parcels", emptyList(), model) }
        assertEquals(RunState.COMPLETED, result.finalState)
        assertEquals(2, calls)
        assertEquals(listOf(setOf(library), setOf(courier)), src.requests)
        assertEquals(listOf("shipping.lookup"), src.calls)
        assertTrue(trace.snapshot().any { it.stage == TraceStage.CANDIDATES })
        assertTrue(trace.snapshot().any { it.stage == TraceStage.EXPANSION })
    }

    @Test fun missingIndexCanBeExpandedOnlyBeforeFirstToolOrModel() = runBlocking {
        val src = Source()
        val fresh = src.hints
        src.hints = emptyList()
        src.onPrepare = { src.hints = fresh }
        var granted = 0
        val scoped = CapabilityDemand.prepare(src, policy.copy(afterLocalDiscovery = { granted++ }), "查询运单并查看笔记")
        assertEquals(listOf(setOf(notes), setOf(courier)), src.requests)
        assertEquals(setOf(courier, notes), scoped.candidateAppIds)
        assertTrue(scoped.discoveryExpanded)
        assertEquals(1, granted)
        assertEquals(scoped, CapabilityDemand.prepare(src, scoped, "查询运单并查看笔记"))
        assertEquals(2, src.requests.size)
    }

    @Test fun correctionCannotOutrunRevocationAndCancellation() = runBlocking {
        val src = Source()
        val fresh = src.hints
        src.hints = emptyList()
        src.onPrepare = { src.hints = fresh }
        val blockedPolicy = policy.copy(
            afterLocalDiscovery = { error("Cannot grant") },
            livePolicyRecheck = { if (src.requests.isEmpty()) null else "policy revoked" }
        )
        val blocked = CapabilityDemand.prepare(src, blockedPolicy, "查询运单并查看笔记")
        assertTrue(CapabilityDemand.authorized(src, blocked).isEmpty())
        assertEquals(listOf(setOf(notes)), src.requests)
        src.onPrepare = { throw CancellationException("cancelled") }
        val error = runCatching { CapabilityDemand.prepare(src, policy, "查询运单") }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }

    @Test fun uncertainWritesAndExplicitBindingsCannotTriggerCorrection() = runBlocking {
        val src = Source()
        val goal = "查询运单并查看笔记"
        val narrow = CapabilityDemand.prepare(src, policy, goal, pendingWrite = true)
        assertEquals(setOf(notes), narrow.candidateAppIds)
        val pinned = policy.copy(allowedToolBindings = emptySet())
        assertEquals(pinned, CapabilityDemand.prepare(src, pinned, goal))
        assertEquals(listOf(setOf(notes)), src.requests)
    }
}
