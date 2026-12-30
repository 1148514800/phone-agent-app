package com.paos.expense

import com.paos.protocol.CanonicalJson
import kotlinx.serialization.json.*

/**
 * A UI revision is bound to exactly one set of fields. The digest is NOT a credential:
 * the agent always replaces originalRequest with the actual user text, checks the
 * unedited intent first and requires a separate approval after local review.
 */
object EntryReview {
    // Unpredictable lookup ID for *new* rows only. Old receipts replay their original IDs.
    fun entryId(key: String, approvedHash: String): String {
        val h = CanonicalJson.sha256Hex(buildJsonObject {
            put("expense.create",key)
            put("approvedHash",approvedHash)
        })
        return "${h.take(8)}-${h.substring(8,12)}-8${h.substring(13,16)}-a${h.substring(17,20)}-${h.substring(20,32)}"
    }

    val editable = listOf("amount","category","date","time","title","note")
    fun fields(a: JsonObject) = a.mapValues { (_,v) -> (v as? JsonPrimitive)?.contentOrNull.orEmpty() }
    private fun bind(a: JsonObject, changes: String, separate: Boolean): String {
        val prefix = if (separate) "确认另记一笔" else "核对"
        return "ui1|$prefix|$changes|" + CanonicalJson.sha256Hex(JsonObject((a - "originalRequest") +
            ("review" to JsonPrimitive("$prefix|$changes"))))
    }

    fun revise(original: JsonObject, input: Map<String,String>, separate: Boolean): JsonObject? {
        val before = fields(original)
        val missing = EntryIntent.missing(before)
        if (!EntryIntent.valid(before) && missing == null || input.keys.any { it !in editable }) return null
        val changes = editable.filter { it == missing || input[it].orEmpty() != before[it].orEmpty() }
        if (changes.isEmpty() && !separate && !EntryIntent.separate(before.getValue("originalRequest"))) return original
        val revised = buildJsonObject {
            for ((key,value) in original) if (key !in editable && key != "originalRequest") put(key,value)
            for (key in editable) input[key]?.takeIf { it.isNotBlank() }?.let { put(key,it) }
            if ("time" in changes) put("timeSource","user")
        }
        val marker = bind(revised,changes.joinToString(","),separate)
        return JsonObject(revised + ("originalRequest" to JsonPrimitive(marker))).takeIf(::verified)
    }

    fun verified(args: JsonObject): Boolean {
        val a = fields(args)
        val marker = a["originalRequest"] ?: return false
        if (!marker.startsWith("ui1|")) return EntryIntent.valid(a)
        val parts = marker.split('|')
        if (parts.size != 4 || marker != bind(args,parts[2],EntryIntent.separate(marker))) return false
        if (a["title"].orEmpty().length > 100 || a["note"].orEmpty().length > 500 ||
            a.values.any { it.any { c -> c.isISOControl() || Character.getType(c)==Character.FORMAT.toInt() } }) return false
        val time = if (a["timeSource"]=="user") a["time"] else ""
        val statement = "记账 ${a["date"]} $time ${a["category"]} ${a["currency"]} ${a["amount"]}"
        return EntryIntent.valid((a - "title" - "note") + ("originalRequest" to statement))
    }
}
