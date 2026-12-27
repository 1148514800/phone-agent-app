package com.paos.alarm.agent

import com.paos.alarm.BuildConfig
import com.paos.alarm.data.AlarmFailure
import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.data.AlarmTimes
import com.paos.alarm.data.WriteRequest
import com.paos.alarm.data.registered
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.CanonicalJson
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome
import com.paos.sdk.AgentAppRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

object AlarmToolsFactory {
    const val APP_ID = "paos.alarm"
    const val APP_NAME = "PAOS Alarm"
    const val APP_VERSION = BuildConfig.VERSION_NAME
    const val PERM_READ = "alarm.read"
    const val PERM_WRITE = "alarm.write"
    const val PERM_DELETE = "alarm.delete"

    fun createDispatcher(store: AlarmStore, clock: () -> Clock = Clock::systemDefaultZone): AapDispatcher {
        val registry = AgentAppRegistry.builder(APP_ID, APP_NAME, APP_VERSION)
        for (descriptor in AlarmSchemas.tools) {
            registry.registerTool(descriptor) { context ->
                try {
                    execute(store, context, clock())
                } catch (failure: AlarmFailure) {
                    throw failure.toAap()
                }
            }
        }
        return registry.build().toDispatcher()
    }

    private suspend fun execute(store: AlarmStore, ctx: ToolExecutionContext, clock: Clock): ToolExecutionOutcome {
        val args = ctx.arguments
        val id = args["alarmId"]?.jsonPrimitive?.content
        val revision = args["expectedRevision"]?.jsonPrimitive?.long
        when (ctx.toolName) {
            "alarm.list" -> return ToolExecutionOutcome(list(store, args, clock.zone))
            "alarm.get" -> return ToolExecutionOutcome(store.requireAlarm(id!!).details(clock.zone))
            "alarm.next" -> return ToolExecutionOutcome(buildJsonObject {
                put("alarm", store.next()?.details(clock.zone) ?: JsonNull)
            })
        }

        val key = JsonArray(listOf(ctx.caller.callerId, ctx.toolName, ctx.idempotencyKey!!).map(::JsonPrimitive))
        val request = WriteRequest(CanonicalJson.sha256Hex(key), ctx.canonicalArgsHash)
        // Lookup before reading the record or deriving relative times. The store also checks inside
        // the write transaction so concurrent requests cannot schedule twice.
        val replay = store.replay(request)
        var requested: AlarmSpec? = null
        val row = replay ?: when (ctx.toolName) {
            "alarm.create" -> store.create(args.spec(clock).also { requested = it }, request)
            "alarm.update" -> {
                if (args.size == 2) invalid()
                val prior = store.requireAlarm(id!!)
                store.update(prior.id, revision!!, args.spec(clock, prior.spec).also { requested = it }, request)
            }
            "alarm.set_enabled" -> store.setEnabled(id!!, revision!!, args.getValue("enabled").jsonPrimitive.boolean, request)
            "alarm.delete" -> store.delete(id!!, revision!!, request)
            else -> throw AapException(AapErrorType.TOOL_NOT_FOUND, "Unknown alarm tool")
        }
        val deleted = ctx.toolName == "alarm.delete"
        // A receipt is durable proof of a past mutation, not a fresh read. Check in the app
        // so write-only callers never receive private schedule fields or a label. Never turn
        // a read-back failure into a failed write that could be retried with a new key.
        val replayed = replay != null || row.replayed
        val checked = try {
            val current = store.get(row.id)
            when {
                deleted && current == null -> row
                current == null || current.id != row.id || current.revision != row.revision -> null
                deleted || current.spec.enabled != row.spec.enabled -> null
                !args.matches(current.spec, if (replayed) null else requested, clock) -> null
                else -> current
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val observed = when {
            checked == null -> row.copy(state = "ERROR", issue = "RECEIPT_UNVERIFIED", nextAt = null)
            checked.nextAt != null && checked.nextAt < clock.millis() && checked.state == "SCHEDULED" ->
                checked.copy(state = "ERROR", issue = "SCHEDULE_EXPIRED", nextAt = null)
            else -> checked
        }
        return ToolExecutionOutcome(buildJsonObject {
            status(observed)
            put("matchesRequest", checked != null)
            // Standard business receipt ID for cross-turn references in the generic agent ledger.
            put("id", row.id)
            put("saved", !deleted)
            put("deleted", deleted)
        }, replayed = replayed)
    }

    private fun JsonObject.matches(actual: AlarmSpec, requested: AlarmSpec?, clock: Clock): Boolean {
        // The original argument hash and revision bind replays. A relative time must never
        // be recomputed at retry time. A missing date is the original resolved local date.
        val expected = requested ?: JsonObject(this - "inMinutes").spec(clock, actual)
        return expected.copy(date = expected.date ?: actual.date) == actual
    }

    private suspend fun AlarmStore.requireAlarm(id: String) = get(id) ?: throw AlarmFailure("NOT_FOUND")

    private suspend fun list(store: AlarmStore, args: JsonObject, zone: ZoneId): JsonObject {
        val limit = args["limit"]?.jsonPrimitive?.int ?: AlarmSchemas.MAX_PAGE
        val offset = args["offset"]?.jsonPrimitive?.int ?: 0
        val label = args["label"]?.jsonPrimitive?.content?.trim()
        if (label != null && label.isEmpty()) invalid()
        val day = args.day()
        // One bounded snapshot keeps page contents and count consistent even during edits.
        val matches = store.list(AlarmSchemas.MAX_ALARMS, 0).filter { row ->
            (label == null || row.spec.label.contains(label, ignoreCase = true)) &&
                (day == null || row.occursOn(day, zone))
        }
        val page = matches.drop(offset).take(limit)
        val next = (offset + page.size).takeIf { it < matches.size }
        return buildJsonObject {
            put("items", JsonArray(page.map { it.details(zone) }))
            put("totalCount", matches.size)
            put("hasMore", next != null)
            put("nextOffset", JsonPrimitive(next))
        }
    }

    private fun AlarmRecord.occursOn(day: LocalDate, zone: ZoneId): Boolean {
        if (!spec.enabled) return false
        if (nextAt != null && Instant.ofEpochMilli(nextAt).atZone(zone).toLocalDate() == day) return true
        if (lastDay != null && lastDay >= day.toEpochDay()) return false
        return AlarmTimes.occurrence(spec, day, zone) != null
    }

    private fun JsonObject.day(): LocalDate? {
        val date = get("date")?.jsonPrimitive?.content ?: return null
        return try {
            LocalDate.parse(date).takeIf { it.year in 1..9999 } ?: invalid()
        } catch (_: DateTimeParseException) {
            invalid()
        }
    }

    private fun JsonObject.spec(clock: Clock, prior: AlarmSpec? = null): AlarmSpec {
        val delay = get("inMinutes")?.jsonPrimitive?.int
        val weekdays = get("weekdays")?.jsonArray?.map { it.jsonPrimitive.int }
        if (weekdays != null && ("date" in this || weekdays.distinct().size != weekdays.size)) invalid()
        if (delay != null && keys.any { it == "hour" || it == "minute" || it == "date" || it == "weekdays" }) invalid()
        val target = delay?.let {
            val minute = (clock.millis() + 59_999L) / 60_000L + it
            Instant.ofEpochSecond(minute * 60L).atZone(clock.zone)
        }
        val spec = AlarmSpec(
            hour = target?.hour ?: get("hour")?.jsonPrimitive?.int ?: prior?.hour ?: invalid(),
            minute = target?.minute ?: get("minute")?.jsonPrimitive?.int ?: prior?.minute ?: invalid(),
            label = get("label")?.jsonPrimitive?.content ?: prior?.label.orEmpty(),
            date = when {
                target != null -> target.toLocalDate().toString()
                weekdays != null -> null
                else -> day()?.toString() ?: prior?.date
            },
            days = when {
                weekdays != null -> weekdays.fold(0) { mask, d -> mask or (1 shl (d - 1)) }
                "date" in this -> 0
                else -> prior?.days ?: 0
            },
            ringtone = when (get("ringtone")?.jsonPrimitive?.content) {
                "default" -> null
                "fallback" -> "fallback"
                else -> prior?.ringtone
            },
            vibrate = get("vibrate")?.jsonPrimitive?.boolean ?: prior?.vibrate ?: true,
            gradual = get("gradual")?.jsonPrimitive?.boolean ?: prior?.gradual ?: false,
            snoozeMinutes = get("snoozeMinutes")?.jsonPrimitive?.int ?: prior?.snoozeMinutes ?: 5,
            enabled = get("enabled")?.jsonPrimitive?.boolean ?: prior?.enabled ?: true
        )
        // A second occurrence of the same local minute during a DST fold cannot be represented.
        if (target != null && AlarmTimes.occurrence(spec, target.toLocalDate(), clock.zone) != target.toInstant().toEpochMilli()) {
            throw AlarmFailure("AMBIGUOUS_TIME")
        }
        return spec
    }

    private fun JsonObjectBuilder.status(row: AlarmRecord) {
        put("alarmId", row.id)
        put("revision", row.revision)
        put("enabled", row.spec.enabled)
        put("state", row.state)
        put("registered", row.registered)
        put("issue", JsonPrimitive(row.issue))
    }

    private fun AlarmRecord.details(zone: ZoneId) = buildJsonObject {
        status(this@details)
        put("label", spec.label)
        put("hour", spec.hour)
        put("minute", spec.minute)
        put("date", JsonPrimitive(spec.date))
        put("weekdays", JsonArray((1..7).filter { spec.days and (1 shl (it - 1)) != 0 }.map(::JsonPrimitive)))
        put("snoozeMinutes", spec.snoozeMinutes)
        put("vibrate", spec.vibrate)
        put("gradual", spec.gradual)
        put("ringtone", when (spec.ringtone) {
            null -> "default"
            "fallback" -> "fallback"
            else -> "custom"
        })
        put("nextAt", JsonPrimitive(nextAt?.let { Instant.ofEpochMilli(it).atZone(zone).toOffsetDateTime().toString() }))
        put("lastOutcome", JsonPrimitive(lastOutcome))
        put("playbackStarted", active != null && startedAt != null)
    }

    private fun invalid(): Nothing = throw AlarmFailure("INVALID_ARGUMENT")

    private fun AlarmFailure.toAap(): AapException {
        val type = when (code) {
            "INVALID_ARGUMENT" -> AapErrorType.INVALID_ARGUMENTS
            "IDEMPOTENCY_CONFLICT" -> AapErrorType.IDEMPOTENCY_CONFLICT
            else -> AapErrorType.BUSINESS_REJECTED
        }
        val message = when (code) {
            "INVALID_ARGUMENT" -> "闹钟参数无效 / Invalid alarm parameters"
            "PAST_TIME" -> "请选择未来时间 / Choose a future time"
            "AMBIGUOUS_TIME" -> "夏令时切换，请明确时间 / Ambiguous clock change, clarify the time"
            "REVISION_CONFLICT" -> "闹钟已变更，请重新查询 / Alarm changed, read it again"
            "NOT_FOUND" -> "未找到闹钟 / Alarm not found"
            "RINGING" -> "请在设备上处理响铃 / Manage ringing alarms on the device"
            "IDEMPOTENCY_CONFLICT" -> "请求标识已用于其他参数 / Key already used for different arguments"
            "LIMIT_REACHED" -> "闹钟数量已达上限 / Alarm limit reached"
            else -> return AapException(AapErrorType.EXECUTION_FAILED, "闹钟操作失败 / Alarm operation failed")
        }
        return AapException(type, message, buildJsonObject { put("reason", code) })
    }
}
