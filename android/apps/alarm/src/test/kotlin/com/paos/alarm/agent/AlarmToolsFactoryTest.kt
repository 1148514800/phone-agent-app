package com.paos.alarm.agent

import com.paos.alarm.data.AlarmFailure
import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.data.AlarmTimes
import com.paos.alarm.data.WriteRequest
import com.paos.alarm.data.checkRevision
import com.paos.protocol.AapCodec
import com.paos.protocol.AapConstants
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.CallerContext
import com.paos.protocol.DataClassification
import com.paos.protocol.JsonSchemaValidator
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

class AlarmToolsFactoryTest {
    private var clock = Clock.fixed(Instant.parse("2026-01-04T15:50:12Z"), ZoneId.of("Asia/Shanghai"))
    private val store = TestStore()
    private val dispatcher = AlarmToolsFactory.createDispatcher(store) { clock }
        .withInstanceGenerationProvider { store.instanceGeneration }
    private val permissions = setOf("alarm.read", "alarm.write", "alarm.delete")
    private val caller = CallerContext("binder-user", permissions)

    private suspend fun call(
        tool: String, args: String, key: String? = null, asCaller: CallerContext = caller, generation: String? = null
    ): AapResponseEnvelope {
        val raw = AapCodec.buildRequestJson("test", AapConstants.METHOD_TOOLS_CALL, buildJsonObject {
            put("protocolVersion", AapConstants.PROTOCOL_VERSION)
            put("name", "alarm.$tool")
            put("arguments", AapCodec.json.parseToJsonElement(args))
            if (key != null) put("idempotencyKey", key)
            if (generation != null) put("expectedAppInstanceGeneration", generation)
        })
        return AapCodec.parseResponse(dispatcher.handleRaw(raw, asCaller))
    }

    private fun AapResponseEnvelope.output(): JsonObject {
        assertTrue(error?.message, isSuccess)
        return result!!.getValue("output").jsonObject
    }

    @Test
    fun discoveryEnforcesStrictBilingualSchemasAndPermissionBoundaries() = runBlocking {
        val request = AapCodec.buildRequestJson("test", AapConstants.METHOD_TOOLS_LIST)
        val raw = dispatcher.handleRaw(request, caller)
        assertTrue(raw.toByteArray().size < AapConstants.MAX_PAYLOAD_BYTES)
        val names = AapCodec.parseResponse(raw).result!!.getValue("tools").jsonArray
            .map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(listOf("create", "delete", "get", "list", "next", "set_enabled", "update").map { "alarm.$it" }, names)
        for (tool in AlarmSchemas.tools) {
            val effect = when (tool.name) {
                "alarm.list", "alarm.next", "alarm.get" -> SideEffect.READ_ONLY
                "alarm.delete" -> SideEffect.DESTRUCTIVE
                else -> SideEffect.WRITE
            }
            assertEquals(effect, tool.sideEffect)
            assertEquals(effect != SideEffect.READ_ONLY, tool.idempotency.required)
            assertEquals(DataClassification.PRIVATE_CONTENT, tool.outputDataClassification)
            for (schema in listOf(tool.inputSchema, tool.outputSchema)) {
                assertTrue(JsonSchemaValidator.validateSchemaDefinition(schema).isEmpty())
                assertEquals(JsonPrimitive(false), schema["additionalProperties"])
                schema.getValue("properties").jsonObject.values.forEach {
                    val label = it.jsonObject.getValue("description").jsonPrimitive.content
                    assertTrue(label.any { char -> char in '一'..'龥' } && label.any { char -> char in 'a'..'z' })
                }
            }
            val permission = when (effect) {
                SideEffect.READ_ONLY -> "alarm.read"
                SideEffect.WRITE -> "alarm.write"
                SideEffect.DESTRUCTIVE -> "alarm.delete"
            }
            assertEquals(listOf(permission), tool.requiredPermissions)
            val denied = call(tool.name.substringAfter('.'), "{}", asCaller = caller.copy(grantedPermissions = permissions - permission))
            assertEquals("PERMISSION_DENIED", denied.error?.data?.errorType)
            if (effect != SideEffect.READ_ONLY) {
                assertEquals("INVALID_ARGUMENTS", call(tool.name.substringAfter('.'), "{}").error?.data?.errorType)
            }
        }
        assertEquals("TOOL_NOT_FOUND", call("dismiss", "{}").error?.data?.errorType)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun rejectsInvalidDateTimeRepeatAndUntrustedFieldsBeforeMutation() = runBlocking {
        val args = """{"hour":7,"minute":0}"""
        for (other in listOf(
            """{"hour":7}""", """{"hour":24,"minute":0}""", """{"hour":"7","minute":0}""",
            """{"hour":7,"minute":60}""", """{"hour":7.0,"minute":0}""", """{"inMinutes":0}""",
            """{"hour":7,"minute":0,"date":"2026-02-29"}""", """{"hour":7,"minute":0,"date":"0000-03-05"}""",
            """{"hour":7,"minute":0,"weekdays":[1,1]}""", """{"hour":7,"minute":0,"weekdays":[8]}""",
            """{"hour":7,"minute":0,"weekdays":[5],"date":"2026-02-01"}""",
            """{"hour":7,"minute":0,"ringtone":"content://private"}""", """{"hour":7,"minute":0,"snoozeMinutes":6}""",
            """{"hour":7,"minute":0,"inMinutes":20}""", """{"inMinutes":20,"callerId":"forged"}""",
            """{"inMinutes":20,"label":"${"x".repeat(121)}"}"""
        )) {
            assertEquals("INVALID_ARGUMENTS", call("create", other, "invalid-key").error?.data?.errorType)
        }
        assertEquals("INVALID_ARGUMENTS", call("list", """{"limit":21}""").error?.data?.errorType)
        assertEquals("INVALID_ARGUMENTS", call("list", """{"offset":-1}""").error?.data?.errorType)
        assertEquals("INVALID_ARGUMENTS", call("list", """{"label":"   "}""").error?.data?.errorType)
        assertEquals("APP_INSTANCE_CHANGED", call("create", args, "stale-key", generation = "old").error?.data?.errorType)
        assertEquals("PAST_TIME", call("create", """{"hour":7,"minute":0,"date":"2026-01-04"}""", "past-time")
            .error?.data?.details?.get("reason")?.jsonPrimitive?.content)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun replayPrecedesRelativeTimeResolutionAndScopeIncludesCallerAndTool() = runBlocking {
        val args = """{"inMinutes":20,"label":"private"}"""
        val key = "relative-key"
        val first = call("create", args, key).output()
        assertEquals(first.getValue("alarmId"), first.getValue("id"))
        assertFalse("private" in first.toString())
        assertFalse("nextAt" in first)
        assertEquals("2026-01-05", store.rows.getValue("a1").spec.date)
        assertEquals(0, store.rows.getValue("a1").spec.hour)
        assertEquals(11, store.rows.getValue("a1").spec.minute)
        clock = Clock.offset(clock, Duration.ofDays(1))
        val replay = call("create", """{"label":"private","inMinutes":20}""", key)
        assertTrue(replay.result!!.getValue("replayed").jsonPrimitive.boolean)
        assertTrue(first.getValue("matchesRequest").jsonPrimitive.boolean)
        assertEquals(first["id"], replay.output()["id"])
        assertFalse(replay.output().getValue("registered").jsonPrimitive.boolean)
        assertEquals(JsonPrimitive("SCHEDULE_EXPIRED"), replay.output()["issue"])
        assertEquals("IDEMPOTENCY_CONFLICT", call("create", """{"inMinutes":21}""", key).error?.data?.errorType)
        call("create", args, key, caller.copy(callerId = "other")).output()
        assertEquals(2, store.rows.size)
        val delete = """{"alarmId":"a1","expectedRevision":1}"""
        assertTrue(call("delete", delete, key).output().getValue("deleted").jsonPrimitive.boolean)
        assertTrue(call("delete", delete, key).result!!.getValue("replayed").jsonPrimitive.boolean)
        assertEquals(1, store.rows.size)
    }

    @Test
    fun paginatesDateAndLabelMatchesAndPreservesCustomToneOnPatch() = runBlocking {
        call("create", """{"hour":6,"minute":30,"weekdays":[1,2,3,4,5],"label":"Gym"}""", "weekday-1").output()
        call("create", """{"hour":7,"minute":0,"date":"2026-01-05","label":"Gym 2"}""", "one-shot").output()
        call("create", """{"hour":8,"minute":0,"label":"Gym 3","enabled":false}""", "disabled").output()
        val page = call("list", """{"date":"2026-01-05","label":"gym","limit":1}""").output()
        assertEquals(2, page.getValue("totalCount").jsonPrimitive.int)
        assertEquals(1, page.getValue("nextOffset").jsonPrimitive.int)
        assertTrue(page.getValue("hasMore").jsonPrimitive.boolean)
        val second = call("list", """{"date":"2026-01-05","label":"gym","offset":1}""").output()
        assertEquals(1, second.getValue("items").jsonArray.size)
        assertFalse(second.getValue("hasMore").jsonPrimitive.boolean)
        assertEquals(1, call("list", """{"date":"2026-01-06"}""").output().getValue("totalCount").jsonPrimitive.int)
        val previous = store.rows.getValue("a1")
        store.rows["a1"] = previous.copy(spec = previous.spec.copy(ringtone = "content://private"), event = "private-token")
        val updated = call("update", """{"alarmId":"a1","expectedRevision":1,"snoozeMinutes":10}""", "patch-one").output()
        assertFalse("private" in updated.toString())
        assertEquals("content://private", store.rows.getValue("a1").spec.ringtone)
        val result = call("get", """{"alarmId":"a1"}""").output()
        assertEquals(10, result.getValue("snoozeMinutes").jsonPrimitive.int)
        assertEquals("custom", result.getValue("ringtone").jsonPrimitive.content)
        assertFalse("private" in result.toString())
        val conflict = call("set_enabled", """{"alarmId":"a1","expectedRevision":1,"enabled":false}""", "revision")
        assertEquals(JsonPrimitive("REVISION_CONFLICT"), conflict.error?.data?.details?.get("reason"))
    }

    @Test
    fun scheduleFailureIsDistinctFromStorageAndRingingIsProtected() = runBlocking {
        store.blocked = true
        val receipt = call("create", """{"hour":7,"minute":0}""", "blocked-1").output()
        assertTrue(receipt.getValue("saved").jsonPrimitive.boolean)
        assertFalse(receipt.getValue("registered").jsonPrimitive.boolean)
        assertEquals(JsonPrimitive("EXACT_DENIED"), receipt["issue"])
        assertEquals(JsonPrimitive("ERROR"), receipt["state"])
        assertEquals("""{"alarm":null}""", call("next", "{}").output().toString())
        store.rows["a1"] = store.rows.getValue("a1").copy(state = "RINGING", active = "session", startedAt = clock.millis())
        assertTrue(call("get", """{"alarmId":"a1"}""").output().getValue("playbackStarted").jsonPrimitive.boolean)
        for ((tool, args) in mapOf(
            "set_enabled" to """{"alarmId":"a1","expectedRevision":1,"enabled":false}""",
            "update" to """{"alarmId":"a1","expectedRevision":1,"minute":34}""",
            "delete" to """{"alarmId":"a1","expectedRevision":1}"""
        )) {
            assertEquals(JsonPrimitive("RINGING"), call(tool, args, "ringing-$tool").error?.data?.details?.get("reason"))
        }
    }

    @Test
    fun storageReadFailureOrWrongTimeAfterCommitNeverInvitesAnotherCreate() = runBlocking {
        val args = """{"hour":7,"minute":10,"date":"2026-01-05"}"""
        store.readBack = { throw IllegalStateException("Unavailable") }
        val unverified = call("create", args, "readback").output()
        assertTrue(unverified.getValue("saved").jsonPrimitive.boolean)
        assertFalse(unverified.getValue("matchesRequest").jsonPrimitive.boolean)
        assertFalse(unverified.getValue("registered").jsonPrimitive.boolean)
        assertEquals(JsonPrimitive("RECEIPT_UNVERIFIED"), unverified["issue"])
        store.readBack = { it.copy(spec = it.spec.copy(hour = 6, minute = 0, date = "2026-01-06")) }
        val mismatch = call("create", args, "readback").output()
        assertFalse(mismatch.getValue("matchesRequest").jsonPrimitive.boolean)
        store.readBack = { it }
        val verified = call("create", args, "readback").output()
        assertEquals(unverified["id"], verified["id"])
        assertTrue(verified.getValue("matchesRequest").jsonPrimitive.boolean)
        assertTrue(verified.getValue("registered").jsonPrimitive.boolean)
        assertEquals(1, store.rows.size)
    }

    @Test
    fun verifiesSameRevisionWithoutExposingFieldsOrTreatingStaleReceiptsAsFresh() = runBlocking {
        val args = """{"hour":6,"minute":30,"weekdays":[1,2],"label":"private"}"""
        val receipt = call("create", args, "verify-1", caller.copy(grantedPermissions = setOf("alarm.write"))).output()
        assertTrue(receipt.getValue("matchesRequest").jsonPrimitive.boolean)
        assertTrue(receipt.getValue("registered").jsonPrimitive.boolean)
        assertFalse("private" in receipt.toString() || "hour" in receipt || "weekdays" in receipt)
        val original = store.rows.getValue("a1")
        store.rows["a1"] = original.copy(spec = original.spec.copy(days = 7))
        assertFalse(call("create", args, "verify-1").output().getValue("matchesRequest").jsonPrimitive.boolean)
        store.rows["a1"] = original.copy(issue = "CHANNEL_BLOCKED")
        val degraded = call("create", args, "verify-1").output()
        assertTrue(degraded.getValue("registered").jsonPrimitive.boolean)
        assertEquals(JsonPrimitive("CHANNEL_BLOCKED"), degraded["issue"])
        store.rows["a1"] = original.copy(revision = 2)
        val stale = call("create", args, "verify-1").output()
        assertTrue(stale.getValue("saved").jsonPrimitive.boolean)
        assertFalse(stale.getValue("matchesRequest").jsonPrimitive.boolean)
        assertFalse(stale.getValue("registered").jsonPrimitive.boolean)
        assertEquals(1, store.rows.size)
    }

    /** A deterministic store boundary. Scheduling and disk durability are exercised on Android. */
    private inner class TestStore : AlarmStore {
        override val instanceGeneration = "instance"
        val rows = linkedMapOf<String, AlarmRecord>()
        var blocked = false
        private val receipts = mutableMapOf<String, Pair<String, AlarmRecord>>()
        var readBack: (AlarmRecord) -> AlarmRecord = { it }
        override suspend fun get(id: String) = rows[id]?.let(readBack)
        override suspend fun list(limit: Int, offset: Int) = rows.values.drop(offset).take(limit)
        override suspend fun next() = rows.values.filter { it.state == "SCHEDULED" }.minByOrNull { it.nextAt!! }
        override suspend fun replay(request: WriteRequest): AlarmRecord? {
            val (hash, result) = receipts[request.key] ?: return null
            if (hash != request.hash) throw AlarmFailure("IDEMPOTENCY_CONFLICT")
            return result
        }

        override suspend fun create(spec: AlarmSpec, request: WriteRequest?) =
            save("a" + (rows.size + 1), 1, spec, request)

        override suspend fun update(id: String, revision: Long, spec: AlarmSpec, request: WriteRequest?): AlarmRecord {
            checkRevision(rows[id], revision)
            return save(id, revision + 1, spec, request)
        }

        override suspend fun setEnabled(id: String, revision: Long, enabled: Boolean, request: WriteRequest?) =
            update(id, revision, checkRevision(rows[id], revision).spec.copy(enabled = enabled), request)

        override suspend fun delete(id: String, revision: Long, request: WriteRequest?) =
            setEnabled(id, revision, false, request).also { rows.remove(id) }

        private fun save(id: String, revision: Long, spec: AlarmSpec, request: WriteRequest?): AlarmRecord {
            val row = AlarmRecord(id, AlarmTimes.normalize(spec, clock), revision, 0, 0, null, "PENDING")
            val initial = AlarmTimes.initial(row, clock)
            val result = when {
                !spec.enabled -> initial
                blocked -> initial.copy(state = "ERROR", issue = "EXACT_DENIED")
                else -> initial.copy(state = "SCHEDULED")
            }
            rows[id] = result
            if (request != null) receipts[request.key] = request.hash to result
            return result
        }
    }
}
