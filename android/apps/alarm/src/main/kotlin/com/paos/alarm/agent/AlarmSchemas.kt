package com.paos.alarm.agent

import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only the JSON Schema subset validated by AAP. Cross-field checks run before any mutation. */
internal object AlarmSchemas {
    const val MAX_PAGE = 20
    const val MAX_ALARMS = 128

    private fun field(
        type: String,
        description: String,
        nullable: Boolean = false,
        constraints: JsonObjectBuilder.() -> Unit = {}
    ) = buildJsonObject {
        if (nullable) put("type", strings(listOf(type, "null"))) else put("type", type)
        put("description", description)
        constraints()
    }

    private fun strings(values: Collection<String>) = JsonArray(values.map(::JsonPrimitive))

    private fun obj(
        properties: Map<String, JsonObject>,
        required: Collection<String> = properties.keys,
        description: String = "闹钟参数 / Alarm parameters",
        nullable: Boolean = false
    ) = field("object", description, nullable) {
        put("properties", JsonObject(properties))
        put("required", strings(required))
        put("additionalProperties", false)
    }

    private fun number(description: String, min: Int, max: Int? = null) = field("integer", description) {
        put("minimum", min)
        max?.let { put("maximum", it) }
    }

    private fun date(nullable: Boolean = false) = field(
        "string", "设备本地日期 / Local date on this device, YYYY-MM-DD", nullable
    ) {
        put("pattern", "^\\d{4}-\\d{2}-\\d{2}$")
        put("maxLength", 10)
    }

    private val id = mapOf("alarmId" to field("string", "闹钟标识 / Alarm ID from list, get or create") {
        put("minLength", 1)
        put("maxLength", 64)
        put("pattern", "^[a-zA-Z0-9_-]+$")
    })
    private val target = id + ("expectedRevision" to number("最新版本 / Latest revision of this alarm", 1))
    private val enabled = field("boolean", "是否启用，创建默认开 / Enabled, true by default on create")
    private val editable = mapOf(
        "hour" to number("本地小时 / Local hour", 0, 23),
        "minute" to number("分钟 / Minute", 0, 59),
        "label" to field("string", "标签，空串清除 / Label, empty string clears it") { put("maxLength", 120) },
        "date" to date(),
        "weekdays" to field("array", "重复日，不能同时指定日期。空数组为一次 / Unique ISO weekdays instead of date, [] for one shot") {
            put("items", number("周一至周日 / Monday=1 to Sunday=7", 1, 7))
            put("maxItems", 7)
        },
        "snoozeMinutes" to field("integer", "贪睡分钟数 / Snooze duration in minutes") {
            put("enum", JsonArray(listOf(5, 10, 15).map(::JsonPrimitive)))
        },
        "vibrate" to field("boolean", "振动 / Vibrate"),
        "gradual" to field("boolean", "音量渐强 / Gradually increase volume")
    )
    private val input = editable + ("ringtone" to field("string", "系统默认或离线铃声 / System default or offline tone") {
        put("enum", strings(listOf("default", "fallback")))
    })

    private val status = id + mapOf(
        "revision" to number("当前版本 / Current revision", 1),
        "enabled" to enabled,
        "state" to field("string", "状态，ERROR 表示失败 / State, ERROR means failure") {
            put("enum", strings(listOf("DISABLED", "PENDING", "SCHEDULED", "RINGING", "SNOOZED", "COMPLETED", "MISSED", "ERROR")))
        },
        "registered" to field("boolean", "已向系统注册，不保证响铃 / Registered with Android, no guarantee of playback"),
        "issue" to field("string", "失败原因，无则为空 / Failure code or null", nullable = true) { put("maxLength", 64) }
    )
    private val details = status + editable + mapOf(
        "date" to date(nullable = true),
        "ringtone" to field("string", "铃声类型，不含路径 / Tone type, no URI") {
            put("enum", strings(listOf("default", "fallback", "custom")))
        },
        "nextAt" to field("string", "计划时间，注册结果见 registered / Planned time with UTC offset. Check registered separately.", nullable = true),
        "lastOutcome" to field("string", "上次处理结果 / Last occurrence outcome, if available", nullable = true),
        "playbackStarted" to field("boolean", "本次已开始播放 / Playback has begun for this active occurrence")
    )
    private val record = obj(details, description = "闹钟详情 / Alarm details")
    private val receipt = obj(status + mapOf(
        "id" to field("string", "回执标识，与 alarmId 相同 / Standard receipt ID, same as alarmId") {
            put("minLength", 1)
            put("maxLength", 64)
        },
        "saved" to field("boolean", "已保存，删除后为假 / Stored, false on delete"),
        "deleted" to field("boolean", "已删除 / Deleted"),
        "matchesRequest" to field("boolean", "按本次版本核对保存内容或删除结果 / Verified against current storage at the requested revision")
    ), description = "保存不等于注册或已响铃 / Storage, registration and playback are separate outcomes")

    private fun descriptor(
        name: String, description: String, args: JsonObject,
        result: JsonObject = receipt, effect: SideEffect = SideEffect.WRITE
    ) = ToolDescriptor(
        name = name,
        description = description,
        inputSchema = JsonObject(args + ("title" to JsonPrimitive("闹钟 / Alarm"))),
        outputSchema = result,
        requiredPermissions = listOf(when (effect) {
            SideEffect.READ_ONLY -> AlarmToolsFactory.PERM_READ
            SideEffect.WRITE -> AlarmToolsFactory.PERM_WRITE
            SideEffect.DESTRUCTIVE -> AlarmToolsFactory.PERM_DELETE
        }),
        sideEffect = effect,
        idempotency = IdempotencySpec(required = effect != SideEffect.READ_ONLY),
        outputDataClassification = DataClassification.PRIVATE_CONTENT
    )

    val tools = listOf(
        descriptor(
            "alarm.list",
            "列出闹钟，按日期查当天启用的单次和重复闹钟。多个匹配先澄清。/ List alarms. Date filters enabled one-shot and recurring occurrences. Clarify ambiguous matches before editing.",
            obj(mapOf(
                "label" to field("string", "标签包含 / Case-insensitive label substring") {
                    put("minLength", 1)
                    put("maxLength", 120)
                },
                "date" to date(),
                "limit" to number("每页条数，默认20 / Page size, default 20", 1, MAX_PAGE),
                "offset" to number("起始位置，默认0 / Zero-based offset, default 0", 0, MAX_ALARMS)
            ), required = emptyList()),
            obj(mapOf(
                "items" to field("array", "匹配项 / Matching alarms") {
                    put("items", record)
                    put("maxItems", MAX_PAGE)
                },
                "totalCount" to number("匹配总数 / Total matches", 0, MAX_ALARMS),
                "hasMore" to field("boolean", "还有下一页 / More results available"),
                "nextOffset" to field("integer", "下一页起点 / Next offset or null", nullable = true)
            ), description = "闹钟列表 / Alarm page"), SideEffect.READ_ONLY
        ),
        descriptor("alarm.get", "按标识查详情和版本 / Get one alarm and its revision by ID.",
            obj(id), record, SideEffect.READ_ONLY),
        descriptor(
            "alarm.next", "下一个已注册闹钟，无则返回空 / Get the next registered alarm, or null.",
            obj(emptyMap()),
            obj(mapOf("alarm" to obj(details, description = "下个闹钟 / Next alarm or null", nullable = true)),
                description = "下次触发 / Next trigger"),
            SideEffect.READ_ONLY
        ),
        descriptor(
            "alarm.create",
            "创建闹钟。用 hour、minute 和可选日期或重复日，或只用 inMinutes 指定相对时间。仅在 matchesRequest 和 registered 均为真且 issue 为空时确认可靠注册，勿因注册失败重复创建。/ Create with hour and minute (next occurrence unless date or weekdays supplied), or inMinutes alone for timing. Require matchesRequest, registered and no issue before claiming reliable registration. Never recreate a saved alarm.",
            obj(input + mapOf(
                "enabled" to enabled,
                "inMinutes" to number("多少分钟后，向上取整到分 / Minutes from now, rounded up to a whole minute", 1, 1440)
            ), required = emptyList())
        ),
        descriptor(
            "alarm.update",
            "仅改指定字段。日期和重复日互相替换。/ Patch at least one field. Date and weekdays replace one another. Verify registered after edits.",
            obj(target + input, required = target.keys)
        ),
        descriptor(
            "alarm.set_enabled",
            "启用或停用，不能停止正在响的闹钟 / Enable or disable. Cannot stop a ringing alarm. Check registered when enabling.",
            obj(target + ("enabled" to enabled))
        ),
        descriptor(
            "alarm.delete",
            "永久删除指定闹钟，不能删除正在响的闹钟 / Permanently delete one alarm unless ringing.",
            obj(target), effect = SideEffect.DESTRUCTIVE
        )
    )
}
