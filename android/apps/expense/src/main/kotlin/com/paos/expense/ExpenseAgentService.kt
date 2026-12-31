package com.paos.expense

import androidx.room.withTransaction
import com.paos.protocol.*
import com.paos.sdk.AgentAapService
import com.paos.sdk.AgentAppRegistry
import java.time.*
import kotlinx.serialization.json.*

class ExpenseAgentService : AgentAapService() {
    override fun pinnedCertSha256() = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
    private val db get() = (application as ExpenseApplication).db
    override fun createDispatcher() = ExpenseTools.dispatcher(db)
    override suspend fun dynamicDispatcher() = if (entryPilot) ExpenseTools.pilotDispatcher(db) else null
}

object ExpenseTools {
    private fun schema(type: String, more: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("type", type)
        more()
    }
    private val text = schema("string")
    private val number = schema("integer")
    private fun choices(values: List<String>) = schema("string") { put("enum", JsonArray(values.map(::JsonPrimitive))) }
    private fun obj(fields: Map<String, JsonObject>, required: Set<String> = fields.keys) = schema("object") {
        put("properties", JsonObject(fields))
        put("additionalProperties", false)
        put("required", JsonArray(required.map(::JsonPrimitive)))
    }
    private fun array(fields: Map<String, JsonObject>) = schema("array") { put("items", obj(fields)) }
    private val category = choices(Category.entries.map { it.name })
    private val identity = mapOf("id" to schema("string") {
        put("pattern", "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    })
    private val date = schema("string") { put("pattern", "^[0-9]{4}-[0-9]{2}-[0-9]{2}$") }
    private val filters = mapOf("from" to date, "to" to date, "category" to category,
        "period" to choices(listOf("today","yesterday","week","lastWeek","month","all")), "version" to number)
    private val book = mapOf("currency" to choices(Money.entries.map { it.name }), "unit" to text,
        "timeZone" to text, "version" to number, "sourceFact" to text, "categoryTerms" to text)
    private val scope = book + mapOf("from" to date, "to" to date, "categoryFilter" to text)
    private val item = identity + mapOf("amount" to text, "category" to category, "spentAt" to text,
        "title" to text, "revision" to number)
    private const val rangeHelp = " Use period (all by default, Monday week) OR both from/to inclusive YYYY-MM-DD in ledger time zone. Optional category. Decimal strings in currency units. Pass returned version for consistent follow-up reads."
    private fun tool(name: String, description: String, input: JsonObject, output: Map<String, JsonObject>) =
        ToolDescriptor("expense.$name", description + " For downstream writes use literal @sourceFact as the entire body or description. Use summary for totals, get for one item.", input, obj(output), listOf("expense.read"), SideEffect.READ_ONLY,
            IdempotencySpec(false, "none"), DataClassification.PRIVATE_CONTENT)

    private fun reject(): Nothing = throw AapException(AapErrorType.INVALID_ARGUMENTS, "Invalid date range or identifier")
    private fun range(args: JsonObject, zone: ZoneId): Period {
        val today = LocalDate.now(zone)
        if ("from" in args || "to" in args) {
            if ("period" in args || "from" !in args || "to" !in args) reject()
            return runCatching { Period(LocalDate.parse(args.getValue("from").jsonPrimitive.content),
                LocalDate.parse(args.getValue("to").jsonPrimitive.content), zone) }.getOrElse { reject() }
        }
        return when (args["period"]?.jsonPrimitive?.content) {
            "today" -> Period(today, today, zone)
            "yesterday" -> Period(today.minusDays(1), today.minusDays(1), zone)
            "week" -> Period.week(today, zone)
            "lastWeek" -> Period.week(today.minusWeeks(1), zone)
            "month" -> Period.month(today, zone)
            null, "all" -> Period(LocalDate.of(1,1,1), LocalDate.of(9999,12,31), zone)
            else -> reject()
        }
    }

    fun dispatcher(db: ExpenseDatabase) = dispatcher(db, 0L)

    internal suspend fun pilotDispatcher(db: ExpenseDatabase): AapDispatcher? {
        if (!entryPilot) return null
        val since = db.ledger().book()?.entrySince ?: 0L
        return if (since > 0) dispatcher(db, since) else null
    }

    private fun dispatcher(db: ExpenseDatabase, entrySince: Long): AapDispatcher {
        val tools = listOf(
            tool("summary", "消费统计 花了多少钱 餐饮支出 分类总计 One call gives exact total, count AND every non-empty category total, count and percent. Omit category for breakdown. Never query categories separately for a breakdown.$rangeHelp",
                obj(filters, emptySet()), scope + mapOf("total" to text, "count" to number,
                    "categories" to array(mapOf("category" to category, "total" to text, "percent" to text, "count" to number)))),
            tool("list", "消费明细 最近交通消费 List expenses newest first. food=餐饮 transport=交通. Default limit 20, offset 0. Never total a page.$rangeHelp",
                obj(filters + mapOf("limit" to schema("integer") { put("minimum",1); put("maximum",50) },
                    "offset" to schema("integer") { put("minimum",0); put("maximum",1000000000) }), emptySet()),
                scope + mapOf("items" to array(item), "offset" to number, "hasMore" to schema("boolean"))),
            tool("get", "消费记录详情 Read one expense by exact list id, including notes and revision. Amount is in major currency units. Optional version checks snapshot.",
                obj(identity + ("version" to number), identity.keys), book + item + mapOf("note" to text, "createdAt" to text, "updatedAt" to text))
        )
        val registry = AgentAppRegistry.builder("paos.expense", "PAOS Expense", BuildConfig.VERSION_NAME)
        for (tool in tools) registry.registerTool(tool) { ctx ->
            val args = ctx.arguments
            val dao = db.ledger()
            db.withTransaction {
                val b = dao.book() ?: throw AapException(AapErrorType.BUSINESS_REJECTED, "Choose currency in Expense first")
                if ("version" in args && args["version"] != JsonPrimitive(b.version))
                    throw AapException(AapErrorType.BUSINESS_REJECTED, "Ledger changed. Query again.")
                val zone = ZoneId.of(b.zone)
                fun JsonObjectBuilder.row(e: Expense) {
                    put("id", e.id); put("amount", b.currency.show(e.minor)); put("category", e.category.name)
                    put("spentAt", Instant.ofEpochMilli(e.time).atZone(zone).toOffsetDateTime().toString())
                    put("title", e.title); put("revision", e.revision)
                }
                val output = buildJsonObject {
                    put("categoryTerms", "food=餐饮|餐费|餐钱|dining|meals;transport=交通|出行|transit;shopping=购物;entertainment=娱乐;housing=居住|住房;daily=日常生活|日用品;other=其他")
                    put("currency", b.currency.name); put("unit", "major"); put("timeZone", b.zone); put("version", b.version)
                    if (tool.name == "expense.get") {
                        val e = dao.get(args.getValue("id").jsonPrimitive.content) ?: reject()
                        row(e)
                        put("sourceFact", "${e.id} v${e.revision} · ${Instant.ofEpochMilli(e.time).atZone(zone).toOffsetDateTime()} · ${e.category} · ${b.currency} ${b.currency.show(e.minor)}")
                        put("note", e.note); put("createdAt", Instant.ofEpochMilli(e.created).toString())
                        put("updatedAt", Instant.ofEpochMilli(e.updated).toString())
                    } else {
                        val period = range(args, zone)
                        val cat = args["category"]?.jsonPrimitive?.content?.let { Category.valueOf(it) }
                        put("from", period.from.toString()); put("to", period.to.toString())
                        put("categoryFilter", cat?.name ?: "all")
                        if (tool.name == "expense.list") {
                            fun int(key: String, default: Int) = args[key]?.let { AapJsonNumbers.requireStrictInt(it,key) } ?: default
                            val limit = int("limit",20)
                            val offset = int("offset",0)
                            val page = dao.list(period.start, period.end, cat, limit + 1, offset)
                            put("sourceFact", "")
                            put("offset",offset); put("hasMore",page.size > limit)
                            put("items", JsonArray(page.take(limit).map { buildJsonObject { row(it) } }))
                        } else {
                            val stats = dao.stats(period, cat)
                            val parts = stats.categories.entries.sortedBy { it.key.name }.joinToString(", ") { (c,v) -> "$c ${b.currency.show(v)}" }
                            put("sourceFact", "${period.from} – ${period.to} ($zone) · ${cat?.name ?: "all"} · ${stats.count} · ${b.currency} ${b.currency.show(stats.total)} · ${parts.ifEmpty { "—" }}")
                            put("count",stats.count); put("total",b.currency.show(stats.total))
                            put("categories", JsonArray(stats.categories.map { (c, amount) -> buildJsonObject {
                                put("category",c.name); put("total",b.currency.show(amount))
                                put("percent",stats.percent(amount).toPlainString()); put("count",stats.counts.getValue(c))
                            } }))
                        }
                    }
                }
                ToolExecutionOutcome(output)
            }
        }
        if (entryPilot && entrySince > 0) {
            val fields = mapOf(
                "amount" to schema("string") { put("pattern","^[0-9]{1,19}(\\.[0-9]{1,2})?$") },
                "currency" to book.getValue("currency"), "category" to category, "date" to date,
                "time" to schema("string") { put("pattern","^[0-2][0-9]:[0-5][0-9]$") }, "timeZone" to text
            )
            val required = fields + mapOf(
                "ledgerVersion" to schema("integer") { put("minimum", entrySince) },
                "timeSource" to choices(listOf("default","user")),
                "originalRequest" to schema("string") { put("maxLength",180) })
            val input = obj(required + mapOf("title" to schema("string"){put("maxLength",100)},
                "note" to schema("string"){put("maxLength",500)}),required.keys)
            val output = obj(fields + identity + mapOf("revision" to number, "version" to number, "approvedHash" to text))
            registry.registerTool(ToolDescriptor("expense.create",
                "记账 记一笔消费 Record ONE explicitly requested expense after approval. Ask for missing or ambiguous details, never infer intent from prices. " +
                "Read summary(today) once for ledgerVersion=version, timeZone and currency. No conversion. Use decimal major amount string. " +
                "Default date today, time 12:00 with timeSource=default unless user specified HH:mm. Omit unspecified title/note. Set originalRequest to empty string (host binds).",
                input,output,listOf("expense.write"),SideEffect.WRITE,IdempotencySpec(true,"caller_and_tool"),DataClassification.PRIVATE_CONTENT)) {
                db.createEntry(it, entrySince)
            }
        }
        return registry.build().toDispatcher()
    }
}
