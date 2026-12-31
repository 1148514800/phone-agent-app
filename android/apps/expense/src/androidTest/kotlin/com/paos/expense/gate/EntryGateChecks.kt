package com.paos.expense

import androidx.room.Room
import com.paos.protocol.*
import java.time.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Shared by Android instrumentation and the optional Robolectric runner. */
internal class EntryGateChecks(private val app: ExpenseApplication) {
    private val reader = CallerContext("synthetic", setOf("expense.read"))
    private val writer = CallerContext("synthetic", setOf("expense.read", "expense.write"))
    private val reads = setOf("expense.list", "expense.summary", "expense.get")

    private suspend fun withLedger(name: String, test: suspend (ExpenseDatabase) -> Unit) {
        val db = Room.databaseBuilder(app, ExpenseDatabase::class.java, name)
            .addMigrations(ledgerMigration, entryGateMigration).build()
        try { test(db) } finally { db.close() }
    }

    private suspend fun ExpenseDatabase.current() = ExpenseTools.pilotDispatcher(this) ?: ExpenseTools.dispatcher(this)

    // Use the same full-definition check as the gateway. The route remains alive across switches.
    private suspend fun ExpenseDatabase.manifestCheck(): suspend () -> Boolean {
        val client = AapClient(object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long) =
                current().handleRaw(requestJson, caller)
        })
        lateinit var template: AapClient.ListTemplate
        val accepted = client.listTools(reader, "paos.expense") { template = it }
        val tools = client.decodeToolsList(accepted).tools
        return { client.confirmTools(reader, "paos.expense", tools, AapConstants.DEFAULT_TIMEOUT_MS, template).isSuccess }
    }

    private suspend fun AapDispatcher.catalog(): Map<String, JsonObject> {
        val result = AapCodec.parseResponse(handleRaw(AapCodec.buildRequestJson("test", "tools/list"), reader)).result!!
        return result.getValue("tools").jsonArray.map { it.jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }
    }

    private suspend fun AapDispatcher.call(args: JsonObject, caller: CallerContext = writer,
                                           name: String = "expense.create", key: String = "key-approved") =
        AapCodec.parseResponse(handleRaw(AapCodec.buildRequestJson("test", "tools/call", buildJsonObject {
            put("protocolVersion", AapConstants.PROTOCOL_VERSION)
            put("name", name)
            put("arguments", args)
            if (name == "expense.create") put("idempotencyKey", key)
        }), caller))

    private fun candidate(b: Book, amount: String) = buildJsonObject {
        put("amount", amount)
        put("category", "food")
        put("currency", b.currency.name)
        put("timeZone", b.zone)
        put("date", "2020-01-02")
        put("time", "12:00")
        put("timeSource", "default")
        put("ledgerVersion", b.version)
        put("originalRequest", "记一笔2020-01-02午饭 ${b.currency} $amount")
    }

    fun staleApprovalsAndCurrencyLedgers(): Unit = runBlocking {
        for ((currency, amount, expected) in listOf(Triple(Money.JPY, "820", 820L), Triple(Money.USD, "48.50", 4850L))) {
            val name = "gate-" + UUID.randomUUID() + ".db"
            withLedger(name) { db ->
                val dao = db.ledger()
                dao.setup(currency)
                val initial = checkNotNull(dao.book())
                check(initial.entrySince == 0L && db.current().catalog().keys == reads)
                check(db.current().call(candidate(initial, amount)).error?.data?.errorType == "TOOL_NOT_FOUND")
                val previous = db.manifestCheck()
                check(previous())
                if (entryPilot) {
                    repeat(2) { dao.setEntryEnabled(true) }
                    check(dao.book()?.entrySince == 1L && !previous())
                } else {
                    check(runCatching { dao.setEntryEnabled(true) }.isFailure)
                    check(dao.book() == initial && dao.empty() && previous())
                }
            }
            if (!entryPilot) continue
            withLedger(name) { db ->
                val dao = db.ledger()
                val first = db.current()
                check(first.catalog().keys == reads + "expense.create")
                val live = db.manifestCheck()
                check(live())
                val approved = candidate(checkNotNull(dao.book()), amount)
                check(first.call(approved, reader).error?.data?.errorType == "PERMISSION_DENIED")
                // Close after approval, including the race after dispatcher selection.
                dao.setEntryEnabled(false)
                check(!live() && db.current().catalog().keys == reads)
                check(first.call(approved).error?.data?.errorType == "BUSINESS_REJECTED")
                dao.setEntryEnabled(true)
                val current = db.current()
                check(!live() && current.catalog()["expense.create"] != first.catalog()["expense.create"])
                val refreshed = db.manifestCheck()
                check(refreshed())
                check(current.call(approved).error?.data?.errorType == "INVALID_ARGUMENTS")
                val revised = candidate(checkNotNull(dao.book()), amount)
                check(first.call(revised).error?.data?.errorType == "BUSINESS_REJECTED")
                check(dao.empty() && dao.receipt(writer.callerId, "key-approved") == null)

                val saved = current.call(revised).result!!.getValue("output").jsonObject
                val row = dao.snapshot().records.single()
                check(row.minor == expected && row.category == Category.food && saved["id"] == JsonPrimitive(row.id))
                check(saved["amount"] == JsonPrimitive(amount) && saved["currency"] == JsonPrimitive(currency.name))
                check(saved["approvedHash"] == JsonPrimitive(CanonicalJson.sha256Hex(revised)))
                dao.setEntryEnabled(false)
                check(current.call(revised).error?.data?.errorType == "BUSINESS_REJECTED")
            }
            withLedger(name) { db ->
                val row = db.ledger().snapshot().records.single()
                check(db.current().catalog().keys == reads && db.ledger().receipt(writer.callerId, "key-approved") != null)
                val detail = db.current().call(buildJsonObject { put("id", row.id) }, reader, "expense.get")
                check(detail.result!!.getValue("output").jsonObject["amount"] == JsonPrimitive(amount))
            }
        }
    }

    /** Local synthetic review bindings. Exercises the real ledger boundary, not image recognition or approval. */
    fun imageEntryRecoveryOrReadOnly(): Unit = runBlocking {
        val cases = listOf(Triple(Money.CNY, "45.00", 4500L), Triple(Money.USD, "48.50", 4850L),
            Triple(Money.JPY, "820", 820L))
        for ((currency, amount, minor) in cases) {
            val name = "photo-" + UUID.randomUUID() + ".db"
            fun reviewed(book: Book, separate: Boolean = false): JsonObject {
                val fields = buildJsonObject {
                    put("currency", currency.name)
                    put("amount", amount)
                    put("category", "transport")
                    put("date", "2024-02-29")
                    put("time", "13:45")
                    put("timeSource", "user")
                    put("timeZone", book.zone)
                    put("ledgerVersion", book.version)
                    put("title", "Spring · Trip")
                    put("note", "Synthetic fare")
                }
                return checkNotNull(ImageEntry.bind(fields, (if (separate) "b" else "a").repeat(64), separate))
            }
            val key = "photo-first"
            lateinit var approved: JsonObject
            lateinit var output: JsonObject
            withLedger(name) { db ->
                val dao = db.ledger()
                dao.setup(currency)
                val disabled = db.current()
                val proposed = reviewed(checkNotNull(dao.book()).copy(version = 1))
                check(disabled.catalog().keys == reads)
                check(disabled.call(proposed, key = key).error?.data?.errorType == "TOOL_NOT_FOUND")
                check(dao.empty() && dao.receipt(writer.callerId, key) == null)
                if (!entryPilot) return@withLedger

                dao.setEntryEnabled(true)
                val stale = db.current()
                dao.setEntryEnabled(false)
                dao.setEntryEnabled(true)
                val live = db.current()
                approved = reviewed(checkNotNull(dao.book()))
                check(approved.getValue("originalRequest").jsonPrimitive.content.startsWith("photo1|核对|"))
                check(!EntryReview.verified(approved) && ImageEntry.verified(approved))
                check(stale.call(approved, key = key).error?.data?.errorType == "BUSINESS_REJECTED")
                check(live.call(proposed, key = key).error?.data?.errorType == "INVALID_ARGUMENTS")
                check(live.call(approved, reader, key = key).error?.data?.errorType == "PERMISSION_DENIED")
                val tampered = JsonObject(approved + ("amount" to JsonPrimitive(if (currency == Money.JPY) "821" else "99.00")))
                check(live.call(tampered, key = key).error?.data?.errorType == "BUSINESS_REJECTED")
                check(dao.empty() && dao.receipt(writer.callerId, key) == null)

                output = live.call(approved, key = key).result!!.getValue("output").jsonObject
                val hash = CanonicalJson.sha256Hex(approved)
                val row = dao.snapshot().records.single()
                check(row.id == EntryReview.entryId(key, hash) && row.revision == 1L)
                check(row.minor == minor && row.category == Category.transport && row.title == "Spring · Trip")
                check(row.note == "Synthetic fare" && Instant.ofEpochMilli(row.time)
                    .atZone(ZoneId.of(checkNotNull(dao.book()).zone)).toLocalDateTime() == LocalDateTime.parse("2024-02-29T13:45"))
                check(output["id"] == JsonPrimitive(row.id) && output["approvedHash"] == JsonPrimitive(hash))
                for (field in listOf("amount", "currency", "category", "date", "time", "timeZone"))
                    check(output[field] == approved.getValue(field))
                check(live.call(tampered, key = key).error?.data?.errorType == "IDEMPOTENCY_CONFLICT")
            }
            if (!entryPilot) continue
            withLedger(name) { db ->
                val dao = db.ledger()
                val live = db.current()
                val recorded = checkNotNull(dao.book())
                val persisted = checkNotNull(dao.receipt(writer.callerId, key))
                check(persisted.hash == CanonicalJson.sha256Hex(approved))
                check(Json.parseToJsonElement(persisted.output) == output)
                check(live.call(approved, reader, key = key).error?.data?.errorType == "PERMISSION_DENIED")
                val replay = checkNotNull(live.call(approved, key = key).result)
                check(replay["replayed"] == JsonPrimitive(true) && replay["output"] == output)
                check(live.call(reviewed(recorded), key = "photo-duplicate").error?.data?.errorType == "BUSINESS_REJECTED")
                check(dao.receipt(writer.callerId, "photo-duplicate") == null)
                check(dao.snapshot().records.single().minor == minor && dao.book() == recorded)

                val second = reviewed(recorded, separate = true)
                val secondOutput = live.call(second, key = "photo-second").result!!.getValue("output").jsonObject
                val snapshot = dao.snapshot()
                check(snapshot.currency == currency && snapshot.version == recorded.version + 1)
                check(snapshot.records.size == 2 && snapshot.records.all { it.minor == minor && it.revision == 1L })
                check(snapshot.records.map { JsonPrimitive(it.id) }.toSet() == setOf(output["id"], secondOutput["id"]))
                dao.setEntryEnabled(false)
                val detail = db.current().call(buildJsonObject { put("id", output.getValue("id")) }, reader, "expense.get")
                check(detail.result!!.getValue("output").jsonObject["amount"] == JsonPrimitive(amount))
                check(dao.receipt(writer.callerId, key) == persisted)
            }
        }
    }

    fun upgradeDefaultsOffAndPreservesRecords(): Unit = runBlocking {
        val name = "v2-" + UUID.randomUUID() + ".db"
        app.openOrCreateDatabase(name, 0, null).use { db ->
            db.execSQL("CREATE TABLE Book(id INTEGER NOT NULL PRIMARY KEY, currency TEXT NOT NULL, zone TEXT NOT NULL, version INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE Expense(id TEXT NOT NULL PRIMARY KEY, minor INTEGER NOT NULL, category TEXT NOT NULL, time INTEGER NOT NULL, title TEXT NOT NULL, note TEXT NOT NULL, created INTEGER NOT NULL, updated INTEGER NOT NULL, revision INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX index_Expense_time_id ON Expense(time, id)")
            db.execSQL("CREATE INDEX index_Expense_category_time_id ON Expense(category, time, id)")
            db.execSQL("CREATE TABLE EntryReceipt(caller TEXT NOT NULL, `key` TEXT NOT NULL, hash TEXT NOT NULL, output TEXT NOT NULL, PRIMARY KEY(caller, `key`))")
            db.execSQL("INSERT INTO Book VALUES(1, 'CNY', 'UTC', 3)")
            db.execSQL("INSERT INTO Expense VALUES('sample', 321, 'food', 1000, '', '', 1000, 1000, 1)")
            db.execSQL("INSERT INTO EntryReceipt VALUES('test', 'original', 'hash', '{}')")
            db.version = 2
        }
        withLedger(name) { db ->
            val dao = db.ledger()
            check(dao.book() == Book(currency = Money.CNY, zone = "UTC", version = 3L))
            check(dao.get("sample")?.minor == 321L && dao.receipt("test", "original")?.hash == "hash")
            check(db.current().catalog().keys == reads)
        }
    }

    fun directWriteDenied(): Unit = runBlocking {
        withLedger("disabled-" + UUID.randomUUID() + ".db") { db ->
            val dao = db.ledger()
            dao.setup(Money.CNY)
            val args = candidate(checkNotNull(dao.book()), "12.34")
            val ctx = ToolExecutionContext(writer, "expense.create", args, "test-disabled", CanonicalJson.sha256Hex(args))
            for (epoch in listOf(0L, 1L)) {
                val error = runCatching { db.createEntry(ctx, epoch) }.exceptionOrNull()
                check(error is AapException && error.errorType == AapErrorType.BUSINESS_REJECTED)
            }
            check(dao.empty() && dao.receipt(writer.callerId, "test-disabled") == null)
        }
    }

    fun durableEntryReceipt(): Unit = runBlocking {
        check(entryPilot) { "Requires the dedicated Expense pilot build" }
        val name = "entry-" + UUID.randomUUID() + ".db"
        fun open() = androidx.room.Room.databaseBuilder(app,ExpenseDatabase::class.java,name).build()
        val start = open()
        start.ledger().setup(Money.CNY)
        start.ledger().setEntryEnabled(true)
        val since = checkNotNull(start.ledger().book()).entrySince
        check(since == 1L)
        val caller = CallerContext("synthetic",setOf("expense.write"))
        fun request(key: String, version: Long=0, amount: String="48.00", separate: Boolean=false): ToolExecutionContext {
            val args = buildJsonObject {
                put("currency","CNY"); put("timeZone",ZoneId.systemDefault().id); put("ledgerVersion",since + version)
                put("category","food"); put("date",LocalDate.now().toString()); put("amount",amount)
                put("time","12:00"); put("timeSource","default")
                put("originalRequest",if(separate) "确认另记一笔午饭48元" else "记一笔午饭48元")
            }
            return ToolExecutionContext(caller,"expense.create",args,key,CanonicalJson.sha256Hex(args))
        }
        val original = request("key-first")
        val replies = List(3) { async { start.createEntry(original, since) } }.awaitAll()
        check(replies.count { !it.replayed }==1 && replies.map { it.output }.distinct().size==1)
        start.close()
        val db = open()
        try {
            val retry = db.createEntry(original, since)
            check(retry.replayed && retry.output == replies.first().output)
            for (invalid in listOf(request("key-first",1),request("key-stale"),request("key-repeat",1),
                request("key-other",1,"49.00"))) check(runCatching { db.createEntry(invalid, since) }.exceptionOrNull() is AapException)
            check(db.ledger().snapshot().records.single().minor==4800L)
            check(!db.createEntry(request("key-second",1,separate=true), since).replayed)
            check(db.ledger().snapshot().records.size==2 && db.ledger().book()?.version==since + 2L)
        } finally { db.close() }
    }

}
