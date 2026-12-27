package com.paos.agent.core

import kotlinx.serialization.json.*

/** A page is useful for an absence or ordering claim only as part of a complete
 * query. Ignore page size changes, never combine offsets from different filters. */
internal class ReadCoverage(private val idField: String, private val maxItems: Int) {
    private var query: JsonObject? = null
    private var count = -1
    private val ids = mutableSetOf<String>()
    var complete = false
        private set

    fun reset() {
        query = null
        ids.clear()
        count = -1
        complete = false
    }

    fun add(args: JsonObject, output: JsonObject): Boolean {
        val offset = if ("offset" in args) args.number("offset") else 0
        if (offset == 0) reset()
        val filter = JsonObject(args - "offset" - "limit")
        val rows = output["items"] as? JsonArray
        val total = output.number("totalCount")
        val more = output["hasMore"]
        val next = output["nextOffset"]
        fun invalid(): Boolean {
            reset()
            return false
        }
        if (complete || offset != ids.size || total == null || total !in 0..maxItems || rows == null ||
            rows.size > (args.number("limit") ?: maxItems) || (rows.isEmpty() && total != 0)
        ) return invalid()
        if (offset == 0) {
            query = filter
            count = total
        }
        if (query != filter || count != total) return invalid()
        for (item in rows) {
            val id = (item as? JsonObject)?.get(idField) as? JsonPrimitive
            if (id?.isString != true || id.content.isBlank() || !ids.add(id.content)) return invalid()
        }
        if (ids.size > count || more != JsonPrimitive(ids.size < count)) return invalid()
        if (ids.size < count) {
            if (next != JsonPrimitive(ids.size)) return invalid()
        } else {
            if (next != null && next != JsonNull) return invalid()
            complete = true
        }
        return true
    }

    private fun JsonObject.number(key: String) =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
}
