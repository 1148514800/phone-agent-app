package com.paos.phoneagent

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentRunLimits
import com.paos.protocol.AapConstants
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.ChatRole
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolCallSpec
import com.paos.agent.core.ToolCallingSupport
import com.paos.agent.core.ToolRegistry
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.GatewayAgentToolExecutor
import com.paos.gateway.InMemoryAppIdentityRegistryStore
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PhoneGateway
import com.paos.protocol.AapCodec
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/** Requires separately installed, same-signed APKs. Grants are confined to this test gateway.
 * Run with -e alarmExpected SCHEDULED on a provisioned device and again with the denial code
 * (e.g. EXACT_DENIED) on a restricted device. The test never changes Android permissions.
 */
@RunWith(AndroidJUnit4::class)
class AlarmBinderE2eTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val gateway = PhoneGateway(
        discovery = AndroidPackageEndpointDiscovery(context, pinnedCertSha256 = BuildConfig.PAOS_CERT_SHA256.ifBlank { null }),
        permissionStore = InMemoryPermissionStore(),
        historyStore = InMemoryCallHistoryStore(),
        identityRegistryStore = InMemoryAppIdentityRegistryStore(),
        gatewayCallerId = "android:pkg=${context.packageName}"
    )
    private val adapter = GatewayAgentToolExecutor(gateway)
    private val approvals = mutableListOf<String>()
    private var decide: (ApprovalRequest) -> ApprovalReceipt = { it.approve() }
    private val secure = SecureToolExecutor(adapter, object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            approvals += request.aapToolName
            return decide(request)
        }
    })
    private val tag = "alarm-test-${UUID.randomUUID()}"
    private val tomorrow = LocalDate.now().plusDays(1)
    private val byLabel = buildJsonObject { put("label", tag) }

    private fun app(name: String) = gateway.apps.value.singleOrNull {
        it.appId == "paos.$name" && it.status == AppConnectionStatus.CONNECTED
    } ?: error("Missing $name. Discovered " + gateway.apps.value.map { Triple(it.appId, it.status, it.statusDetail) })

    // The optional emulator override only affects metadata preparation.
    private fun coldStartMs() = InstrumentationRegistry.getArguments().getString("alarmColdStartMs")
        ?.toLongOrNull()?.coerceIn(5_000, 120_000) ?: com.paos.protocol.AapConstants.DEFAULT_TIMEOUT_MS

    private suspend fun discover() {
        gateway.rescanApps(timeoutMs = coldStartMs())
    }

    private fun grant(name: String, vararg permissions: String) {
        permissions.forEach { gateway.permissionStore.grant(app(name).identity, "$name.$it") }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean
    private fun AapResponseEnvelope.output(): JsonObject {
        assertTrue(error?.data?.errorType, isSuccess)
        return result!!.getValue("output").jsonObject
    }

    private suspend fun call(tool: String, args: JsonObject, key: String? = null) =
        gateway.callTool("paos." + tool.substringBefore('.'), tool, args, key).envelope

    // Keep the original direct executor trial as the default. A separately labelled probe
    // can use the same fresh local-task deadlines as AgentRuntime instead.
    private val useRuntimeBudget = InstrumentationRegistry.getArguments()
        .getString("alarmCallerBudget") == "runtime"

    private suspend fun approved(tool: String, args: JsonObject) = secure.execute(
        SecureToolExecutionRequest(
            caller = TrustedCallerPrincipal.localAgent(),
            runId = UUID.randomUUID().toString(),
            trustRef = adapter.listAuthorizedTools().single { it.aapToolName == tool }.trustRef,
            aapToolName = tool,
            arguments = args,
            timeoutMs = if (useRuntimeBudget) AgentRunLimits().toolTimeoutMs else AapConstants.DEFAULT_TIMEOUT_MS,
            verificationBudgetMs = if (useRuntimeBudget) AapConstants.DEFAULT_TIMEOUT_MS else 0L,
            allowDestructive = tool == "alarm.delete"
        )
    )

    private fun target(row: JsonObject) = buildJsonObject {
        put("alarmId", row.getValue("alarmId"))
        put("expectedRevision", row.getValue("revision"))
    }

    private suspend fun alarms() = call("alarm.list", byLabel).output().getValue("items").jsonArray.map { it.jsonObject }

    private suspend fun cleanupAlarms() {
        grant("alarm", "read", "delete")
        alarms().filter { it.text("label") == tag }.forEach {
            call("alarm.delete", target(it), UUID.randomUUID().toString()).output()
        }
    }

    @Test
    fun discoveryApprovalReplayAndCrud(): Unit = runBlocking {
        try {
            discover()
            val app = app("alarm")
            assertEquals("com.paos.alarm", app.packageName)
            assertEquals("0.1.2", app.appVersion)
            assertEquals(listOf("0.1"), app.supportedProtocolVersions)
            assertEquals(setOf("alarm.create", "alarm.update", "alarm.set_enabled", "alarm.delete",
                "alarm.get", "alarm.list", "alarm.next"), app.tools.map { it.name }.toSet())
            assertTrue(adapter.listAuthorizedTools().none { it.trustRef.appId == app.appId })
            val args = buildJsonObject {
                put("label", tag)
                put("date", tomorrow.toString())
                put("hour", 7)
                put("minute", 0)
                put("enabled", false)
            }
            assertEquals("PERMISSION_DENIED", call("alarm.list", byLabel).error?.data?.errorType)
            assertEquals("PERMISSION_DENIED", call("alarm.create", args, tag).error?.data?.errorType)
            grant("alarm", "read", "write")
            val registry = ToolRegistry.fromAuthorizedTools(adapter.listAuthorizedTools())
            assertEquals(app.tools.filter { it.sideEffect != SideEffect.DESTRUCTIVE }.map { it.name }.toSet(),
                registry.registeredTools.filter { it.tool.trustRef.appId == app.appId }.map { it.tool.aapToolName }.toSet())
            val generation = checkNotNull(gateway.queryLiveAppInstanceGeneration(app.appId))
            assertEquals(app.instanceGeneration, generation)
            val stale = gateway.callTool(app.appId, "alarm.create", args, tag, expectedAppInstanceGeneration = "stale")
            assertEquals("APP_INSTANCE_CHANGED", stale.envelope.error?.data?.errorType)
            // A rejected generation retires the whole route. The next independent
            // approval must see a new handshake, never the previous callable tools.
            assertTrue(adapter.listAuthorizedTools().none { it.trustRef.appId == app.appId })
            val recheck = gateway.ensureApps(setOf(app.appId), timeoutMs = coldStartMs())
            assertEquals(app, recheck.single { it.appId == app.appId && it.status == AppConnectionStatus.CONNECTED })

            decide = { it.reject() }
            assertEquals("USER_REJECTED", approved("alarm.create", args).blockedStatus)
            decide = {
                gateway.permissionStore.revoke(app.identity, "alarm.write")
                it.approve()
            }
            assertEquals("DENIED_PERMISSION", approved("alarm.create", args).blockedStatus)
            assertTrue(alarms().isEmpty())

            grant("alarm", "write")
            decide = { it.approve() }
            val created = approved("alarm.create", args)
            assertTrue("Create returned " + created.toolResult.status.name, created.isSuccess)
            val receipt = checkNotNull(created.toolResult.output)
            assertFalse(receipt.flag("registered"))
            assertTrue(receipt.flag("saved"))
            assertFalse(receipt.containsKey("label"))
            val replay = call("alarm.create", args, created.idempotencyKey)
            assertEquals(receipt, replay.output())
            assertTrue(replay.result!!.flag("replayed"))
            val conflict = call("alarm.create", JsonObject(args - "enabled"), created.idempotencyKey)
            assertEquals("IDEMPOTENCY_CONFLICT", conflict.error?.data?.errorType)
            val id = receipt.text("alarmId")
            assertEquals(id, alarms().single().text("alarmId"))
            val get = buildJsonObject { put("alarmId", id) }

            val patch = buildJsonObject {
                target(receipt).forEach { (key, value) -> put(key, value) }
                put("snoozeMinutes", 10)
            }
            val updated = checkNotNull(approved("alarm.update", patch).toolResult.output)
            assertEquals(10, call("alarm.get", get).output().getValue("snoozeMinutes").jsonPrimitive.int)
            val stalePatch = call("alarm.update", patch, UUID.randomUUID().toString())
            assertEquals("REVISION_CONFLICT", stalePatch.error?.data?.details?.text("reason"))
            val enable = buildJsonObject {
                target(updated).forEach { (key, value) -> put(key, value) }
                put("enabled", true)
            }
            val manager = checkNotNull(context.getSystemService(AlarmManager::class.java))
            val earlier = manager.nextAlarmClock?.triggerTime
            val enabled = checkNotNull(approved("alarm.set_enabled", enable).toolResult.output)
            val persisted = call("alarm.get", get).output()
            for (field in listOf("enabled", "revision", "state", "issue", "registered")) {
                assertEquals(enabled.getValue(field), persisted.getValue(field))
            }
            assertFalse(persisted.flag("playbackStarted"))
            val expected = InstrumentationRegistry.getArguments().getString("alarmExpected")
            val next = call("alarm.next", buildJsonObject {}).output().getValue("alarm")
            if (enabled.flag("registered")) {
                assertEquals("SCHEDULED", enabled.text("state"))
                assertEquals(JsonNull, enabled["issue"])
                if (expected != null) assertEquals(expected, enabled.text("state"))
                val due = tomorrow.atTime(7, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                assertEquals(due, OffsetDateTime.parse(persisted.text("nextAt")).toInstant().toEpochMilli())
                assertTrue(OffsetDateTime.parse(next.jsonObject.text("nextAt")).toInstant().toEpochMilli() <= due)
                if (earlier == null || earlier > due) {
                    assertEquals(due, manager.nextAlarmClock?.triggerTime)
                    assertEquals(app.packageName, manager.nextAlarmClock?.showIntent?.creatorPackage)
                }
            } else {
                assertTrue(enabled.flag("saved"))
                assertEquals("ERROR", enabled.text("state"))
                assertTrue(enabled.text("issue") in setOf("EXACT_DENIED", "NOTIFICATIONS_DISABLED", "CHANNEL_BLOCKED"))
                if (expected != null) assertEquals(expected, enabled.text("issue"))
                assertTrue(next == JsonNull || next.jsonObject.text("alarmId") != id)
            }
            val delete = target(persisted)
            assertEquals("PERMISSION_DENIED", call("alarm.delete", delete, tag).error?.data?.errorType)
            grant("alarm", "delete")
            val deleted = approved("alarm.delete", delete)
            assertTrue(deleted.toolResult.output!!.flag("deleted"))
            assertTrue(call("alarm.delete", delete, deleted.idempotencyKey).result!!.flag("replayed"))
            assertEquals("NOT_FOUND", call("alarm.get", get).error?.data?.details?.text("reason"))
            assertTrue(alarms().isEmpty())
            assertEquals(listOf("alarm.create", "alarm.create", "alarm.create", "alarm.update", "alarm.set_enabled", "alarm.delete"), approvals)
        } finally {
            try {
                if (gateway.apps.value.any { it.appId == "paos.alarm" && it.status == AppConnectionStatus.CONNECTED }) cleanupAlarms()
            } finally {
                gateway.shutdown()
            }
        }
    }

    /** Only the provider is scripted. Each next turn consumes real tool outputs from AgentRuntime. */
    private class LocalScript(vararg steps: (ModelRequest) -> ModelResult) : ModelProvider {
        private val queue = ArrayDeque(steps.toList())
        override val providerName = "Alarm Binder test"
        override val modelId = "test"
        override val providerFingerprint = "alarm-binder-local"
        override val endpointHost = "local"
        override val capabilities = ModelCapabilities(ModelProviderKind.LOCAL, false, ToolCallingSupport.NATIVE, 65536, 2048, true)
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "Local")
        override suspend fun complete(request: ModelRequest) = queue.removeFirst()(request)
    }

    private fun ModelRequest.invoke(id: String, name: String, args: JsonObject): ToolCallSpec {
        val alias = tools.single { it.description.contains(" / $name]") }.name
        return ToolCallSpec(id, alias, args.toString())
    }

    private fun ModelRequest.data(id: String): JsonObject {
        val result = AapCodec.json.parseToJsonElement(messages.last { it.toolCallId == id }.content!!).jsonObject
        assertEquals("SUCCESS", result.text("status"))
        return result.getValue("data").jsonObject
    }

    @Test
    fun calendarTodoAndFollowupThroughAgentRuntime(): Unit = runBlocking {
        var eventId: String? = null
        var todoId: String? = null
        try {
            discover()
            grant("calendar", "read", "write", "delete")
            grant("todo", "read", "write", "delete")
            grant("alarm", "read", "write")
            val runtime = AgentRuntime(secure, InMemoryCloudEgressStore())
            val start = tomorrow.atTime(8, 0).atZone(ZoneId.systemDefault())
            val event = buildJsonObject {
                put("title", "$tag 会议")
                put("startAt", start.toOffsetDateTime().toString())
                put("endAt", start.plusMinutes(30).toOffsetDateTime().toString())
                put("timeZone", start.zone.id)
                put("allowOverlap", true)
            }
            eventId = call("calendar.create", event, tag).output().text("eventId")
            val range = buildJsonObject {
                put("rangeStart", tomorrow.atStartOfDay(start.zone).toOffsetDateTime().toString())
                put("rangeEnd", tomorrow.plusDays(1).atStartOfDay(start.zone).toOffsetDateTime().toString())
            }
            val prompt = "查明天标题为「$tag 会议」的会议，提前一小时叫醒我，再加一条晨跑待办。"
            val first = runtime.executeRun(prompt, emptyList(), LocalScript(
                { req -> ModelResult.Success("", listOf(
                    req.invoke("meetings", "calendar.list", range),
                    req.invoke("existing", "alarm.list", buildJsonObject { put("date", tomorrow.toString()) })
                )) },
                { req ->
                    val meeting = req.data("meetings").getValue("items").jsonArray.single { it.jsonObject.text("eventId") == eventId }
                    val wake = OffsetDateTime.parse(meeting.jsonObject.text("startAt"))
                        .atZoneSameInstant(start.zone).minusHours(1)
                    val alarm = buildJsonObject {
                        put("label", tag)
                        put("date", wake.toLocalDate().toString())
                        put("hour", wake.hour)
                        put("minute", wake.minute)
                    }
                    val todo = buildJsonObject { put("title", "晨跑 $tag"); put("dueDate", wake.toLocalDate().toString()) }
                    ModelResult.Success("", listOf(req.invoke("wake", "alarm.create", alarm), req.invoke("run", "todo.create", todo)))
                },
                { req ->
                    todoId = req.data("run").text("todoId")
                    assertTrue(req.data("wake").flag("saved"))
                    ModelResult.Success("保证准时响铃，所有操作均已成功！", emptyList())
                }
            ))
            val alarm = alarms().single()
            val expectedState = if (alarm.flag("registered")) RunState.COMPLETED else RunState.FAILED
            assertEquals(expectedState, first.finalState)
            assertFalse(first.assistantMessage.orEmpty().contains("保证准时响铃"))
            assertEquals(7, alarm.getValue("hour").jsonPrimitive.int)
            assertEquals(tomorrow.toString(), alarm.text("date"))
            assertEquals(alarm.text("alarmId"), first.toolRecords.single { it.aapToolName == "alarm.create" }.businessObjectId)
            if (!alarm.flag("registered")) {
                assertEquals("PARTIALLY_COMPLETED", first.verificationStatus)
                assertTrue(first.assistantMessage!!.contains("未"))
            }
            val task = call("todo.get", buildJsonObject { put("todoId", todoId) }).output()
            assertEquals("晨跑 $tag", task.text("title"))
            assertEquals(tomorrow.toString(), task.text("dueDate"))

            val history = listOf(ModelMessage(ChatRole.USER, prompt), ModelMessage(ChatRole.ASSISTANT, first.assistantMessage))
            val followup = runtime.executeRun("把刚才那个闹钟的贪睡改成十分钟。", history, LocalScript(
                { req ->
                    val id = first.toolRecords.single { it.aapToolName == "alarm.create" }.businessObjectId
                    ModelResult.Success("", listOf(req.invoke("lookup", "alarm.get", buildJsonObject { put("alarmId", id) })))
                },
                { req ->
                    val match = req.data("lookup")
                    val patch = buildJsonObject {
                        target(match).forEach { (k, v) -> put(k, v) }
                        put("snoozeMinutes", 10)
                    }
                    ModelResult.Success("", listOf(req.invoke("patch", "alarm.update", patch)))
                },
                { req ->
                    assertTrue(req.data("patch").flag("saved"))
                    ModelResult.Success("贪睡已改为十分钟。", emptyList())
                }
            ))
            assertEquals(expectedState, followup.finalState)
            val after = alarms().single()
            assertEquals(alarm.text("alarmId"), after.text("alarmId"))
            assertEquals(10, after.getValue("snoozeMinutes").jsonPrimitive.int)
            val suggestion = runtime.executeRun("结合日程、待办、闹钟给我建议，不要修改。", emptyList(), LocalScript(
                { req ->
                    assertFalse(req.tools.any { it.description.contains(".create]") })
                    ModelResult.Success("", listOf(
                        req.invoke("read-event", "calendar.list", range),
                        req.invoke("read-task", "todo.get", buildJsonObject { put("todoId", todoId) }),
                        req.invoke("read-alarm", "alarm.list", byLabel)
                    ))
                },
                { req ->
                    assertTrue(req.data("read-event").getValue("items").jsonArray.isNotEmpty())
                    assertEquals(task.text("title"), req.data("read-task").text("title"))
                    assertEquals(1, req.data("read-alarm").getValue("totalCount").jsonPrimitive.int)
                    ModelResult.Success("建议在会前安排晨跑，预留准备时间。", emptyList())
                }
            ), AgentRunExecutionPolicy(readOnlyOnly = true))
            assertEquals(RunState.COMPLETED, suggestion.finalState)
            assertFalse(suggestion.hadSideEffects)
            assertEquals(listOf("alarm.create", "todo.create", "alarm.update"), approvals)
            assertEquals(after, alarms().single())
        } finally {
            try {
                if (eventId != null) cleanupAlarms()
            } finally {
                try {
                    todoId?.let { call("todo.delete", buildJsonObject { put("todoId", it) }, tag).output() }
                } finally {
                    try {
                        eventId?.let { call("calendar.delete", buildJsonObject { put("eventId", it) }, tag).output() }
                    } finally {
                        gateway.shutdown()
                    }
                }
            }
        }
    }
}
