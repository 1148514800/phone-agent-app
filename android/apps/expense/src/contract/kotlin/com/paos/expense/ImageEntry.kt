package com.paos.expense

import com.paos.protocol.CanonicalJson
import java.time.*
import kotlinx.serialization.json.*

/**
 * Wire binding only, never a credential. The caller must hold a live foreground
 * UI decision and independently approve the final argument hash. No invented
 * user sentence, URI, OCR output or raw photo digest travels as a command.
 */
object ImageEntry {
    private val tag = Regex("photo1[|](核对|确认另记一笔)[|]([a-f0-9]{64})[|]([a-f0-9]{64})")
    private val categories = setOf("food","transport","shopping","entertainment","housing","daily","other")
    private val money = Regex("[0-9]{1,19}([.][0-9]{2})?")
    private val required = setOf("currency","date","time","timeSource","amount","category","timeZone","ledgerVersion")

    private fun marker(fields: JsonObject, binding: String, separate: Boolean): String {
        val kind = if (separate) "确认另记一笔" else "核对"
        val digest = CanonicalJson.sha256Hex(buildJsonObject {
            put("review", kind)
            put("source", binding)
            put("fields", fields)
        })
        return "photo1|$kind|$binding|$digest"
    }

    fun bind(fields: JsonObject, binding: String, separate: Boolean): JsonObject? =
        JsonObject(fields + ("originalRequest" to JsonPrimitive(marker(fields,binding,separate))))
            .takeIf { verified(it) }

    fun verified(args: JsonObject, clock: Clock = Clock.systemUTC()): Boolean = runCatching {
        val text = args["originalRequest"]?.jsonPrimitive?.content ?: return false
        val parts = tag.matchEntire(text) ?: return false
        val fields = JsonObject(args - "originalRequest")
        if (text != marker(fields,parts.groupValues[2],EntryIntent.separate(text)) ||
            !fields.keys.containsAll(required) || (fields.keys - required - "title" - "note").isNotEmpty() ||
            args.any { (k,v) -> v !is JsonPrimitive || v === JsonNull || v.isString == (k == "ledgerVersion") })
            return false
        val f = EntryReview.fields(fields)
        if (f.values.any { it.any { ch -> ch.isISOControl() || Character.getType(ch) == Character.FORMAT.toInt() } } ||
            f["title"].orEmpty().length > 100 || f["note"].orEmpty().length > 500 ||
            f["category"] !in categories || fields.getValue("ledgerVersion").jsonPrimitive.long <= 0) return false
        val amount = f.getValue("amount")
        val scale = when (f["currency"]) { "JPY" -> 0; "USD","CNY" -> 2; else -> return false }
        if (!money.matches(amount) || amount.toBigDecimal().scale() != scale ||
            amount.toBigDecimal().movePointRight(scale).longValueExact() <= 0) return false
        val zone = ZoneId.of(f.getValue("timeZone"))
        val day = LocalDate.parse(f.getValue("date"))
        val time = f.getValue("time")
        day <= LocalDate.now(clock.withZone(zone)) && day.toString().length == 10 &&
            time.length == 5 && (f["timeSource"] == "user" || f["timeSource"] == "default" && time == "12:00") &&
            zone.rules.getValidOffsets(day.atTime(LocalTime.parse(time))).size == 1
    }.getOrDefault(false)
}
