package com.paos.phoneagent.receipt

import android.app.Application
import androidx.room.Room
import com.paos.agent.core.*
import com.paos.agent.core.autonomous.*
import com.paos.agent.core.receipt.ReceiptParser
import com.paos.expense.*
import com.paos.gateway.*
import com.paos.phoneagent.session.EntryBook
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.protocol.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Real in-process AAP and SQLite. Transport, generation, vision response and user decisions are fixtures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ReceiptPipelineHostTest {
    private val digest = "c".repeat(64)
    private val observation = """{"type":"receipt","status":"paid","merchant":"Cafe","date":"2025-01-20","time":"12:00","category":"food","currency":"CNY","amounts":[{"role":"subtotal","value":"52.00","currency":"CNY"},{"role":"paid","value":"48.00","currency":"CNY"}],"ambiguous":[],"inferred":["category"],"items":[]}"""
    private val draft = checkNotNull(ReceiptParser.parse(observation,"selected",digest))
    private val edits = mapOf("amount" to "45.00","currency" to "CNY","category" to "transport",
        "date" to "2025-01-19","time" to "12:30","merchant" to "Cafe","title" to "Trip","note" to "Edited")

    @Test fun dayBoundaryAndNonPayment() {
        val before = Instant.parse("2025-02-05T15:59:59Z")
        fun book(zone: String) = EntryBook("scope","gen",1,"CNY",ZoneId.of(zone)) { true }
        val cn = book("Asia/Shanghai")
        check(!cn.sameDay(before,before.plusSeconds(2)) && book("America/New_York").sameDay(before,before.plusSeconds(2)))
        for (status in listOf("failed","refunded","pending","unknown","unpaid")) {
            val rejected = checkNotNull(ReceiptParser.parse(observation.replace("\"paid\",\"merchant","\"$status\",\"merchant"),"selected",digest))
            check(runCatching { ReceiptBooking(cn,rejected,"selected",digest,edits) }.isFailure)
        }
        check(runCatching { ReceiptBooking(cn,draft,"other",digest,edits) }.isFailure)
        check(runCatching { ReceiptBooking(cn,draft,"selected","d".repeat(64),edits) }.isFailure)
        check(runCatching { ReceiptBooking(cn,draft,"selected",digest,edits+("currency" to "JPY")) }.isFailure)
        check(runCatching { ReceiptBooking(cn,draft.copy(observedCurrencies=setOf("JPY","CNY")),"selected",digest,edits) }.isFailure)
    }

    @Test fun reviewedPhotoThroughRealDispatcher(): Unit = runBlocking(Dispatchers.Default) {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app,ExpenseDatabase::class.java).build()
        val dao = db.ledger()
        val permissions = InMemoryPermissionStore()
        val wire = object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long) =
                (ExpenseTools.pilotDispatcher(db) ?: ExpenseTools.dispatcher(db))
                    .withInstanceGenerationProvider { "host-generation" }.handleRaw(requestJson,caller)
        }
        val gateway = PhoneGateway(object : EndpointDiscovery {
            override suspend fun discover() = DiscoveryResult(listOf(DiscoveredEndpoint(
                "test/.Expense","com.paos.expense","Expense",10100,"test",wire,expectedAppId="paos.expense"
            )),emptyList())
        },permissions,InMemoryCallHistoryStore())
        val gate = SharedUiInteractionCoordinator(gateway) { ExecutionAuthorityLevel.FULL_AUTONOMOUS }
        val ledger = InMemoryAutonomousOperationLedger()
        val journal = InMemoryPendingWriteJournal()
        var drop = false
        var writes = 0
        val real = GatewayAgentToolExecutor(gateway)
        val tools = object : AgentToolExecutor by real, LocalBinderToolSource by real {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = error("Remote discovery not needed")
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val response = real.executeTool(request)
                if (request.aapToolName == "expense.create" && response.isSuccess) {
                    writes++
                    if (drop) return response.copy(output=null)
                }
                return response
            }
        }
        fun restart() = SecureToolExecutor(tools,gate,journal,autonomousOperationLedger=ledger)
        var executor = restart()
        try {
            dao.setup(Money.CNY)
            val id = gateway.ensureAllApps().single().identity
            check(gate.entryEditor.book() == null)
            permissions.grant(id,"expense.read")
            permissions.grant(id,"expense.write")
            check(gate.entryEditor.book() == null && dao.empty())
            if (!java.lang.Boolean.getBoolean("paos.expense.pilot")) {
                check(runCatching { dao.setEntryEnabled(true) }.isFailure)
                check(writes == 0 && dao.empty())
                return@runBlocking
            }
            dao.setEntryEnabled(true)
            gateway.refreshConnectedApp("paos.expense")
            val first = checkNotNull(gate.entryEditor.book())
            // Read the real synthetic PNG through a transient Android URI, substitute only the
            // model observation. This deliberately has no connection to an inference server.
            val uri = android.net.Uri.parse("content://synthetic/r01")
            val context = object : android.content.ContextWrapper(app) {
                override fun checkUriPermission(target: android.net.Uri, pid: Int, uid: Int, modeFlags: Int) =
                    if (target == uri && modeFlags == 1) 0 else -1
            }
            val originalBytes = java.io.File(System.getProperty("paos.synthetic.image")!!).readBytes()
            var bytes = originalBytes
            org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
            val source = checkNotNull(ReceiptSource.fromPicker(uri))
            val image = checkNotNull(source.preview(context))
            val jpeg = checkNotNull(image.jpeg())
            check(jpeg.takeBase64().isNotBlank() && runCatching { jpeg.takeBase64() }.isFailure)
            val synthetic = observation.replace("Cafe","禾风食堂").replace("2025-01-20","2026-03-01")
                .replace("12:00","12:18").replace("subtotal","change")
            val selectedDraft = checkNotNull(ReceiptParser.parse(synthetic,source.ref,image.digest))
            check(selectedDraft.amount == "48.00")
            val history = RecentReceipts(app,first,image.digest)
            check(!history.seen())
            suspend fun submit(booking: ReceiptBooking, repeated: Boolean = false) =
                booking.submit(executor,ledger,gate,repeated,{true},{image.current(context)})
            suspend fun approve(yes: Boolean = true, during: suspend () -> Unit = {}): ApprovalRequest {
                val req = withTimeout(5000) { gate.pendingApproval.filterNotNull().first().request }
                check(req.requireExplicitApproval && req.arguments["amount"] == JsonPrimitive("45.00"))
                check(!gate.canReviewEntry(req.arguments) && gate.acceptsEntry(req.arguments))
                check(!gate.acceptsEntry(JsonObject(req.arguments+("amount" to JsonPrimitive("49.00")))))
                during()
                gate.resolveApproval(yes,req.approvalId)
                return req
            }
            fun proposal(book: EntryBook) = ReceiptBooking(book,selectedDraft,source.ref,image.digest,edits)
            val declined = async { submit(proposal(first)) }
            val prior = approve(false)
            check(!declined.await().isSuccess && dao.empty() && !gate.acceptsEntry(prior.arguments))
            val stale = async { submit(proposal(first)) }
            approve { bytes = originalBytes + 0.toByte() }
            check(!stale.await().isSuccess && dao.empty())
            bytes = originalBytes
            val revoked = async { submit(proposal(first)) }
            approve {
                permissions.revoke(id,"expense.write")
                permissions.grant(id,"expense.write")
            }
            check(!revoked.await().isSuccess && !first.current() && dao.empty())
            val changed = async { submit(proposal(checkNotNull(gate.entryEditor.book()))) }
            approve {
                dao.setEntryEnabled(false)
                dao.setEntryEnabled(true)
            }
            check(!changed.await().isSuccess && dao.empty())
            gateway.refreshConnectedApp("paos.expense")
            val fresh = proposal(checkNotNull(gate.entryEditor.book()))
            drop = true
            val lost = async { submit(fresh) }
            val final = approve()
            check(final.approvalId != prior.approvalId && final.canonicalArgsHash != prior.canonicalArgsHash)
            check(lost.await().outcomeUncertain && writes == 1)
            val row = dao.snapshot().records.single()
            check(row.minor == 4500L && row.title=="Cafe · Trip" && row.category == Category.transport && row.note == "Edited")
            check(runCatching { submit(fresh) }.isFailure)
            executor = restart()
            drop = false
            val pending = checkNotNull(journal.load())
            check(runCatching { submit(proposal(checkNotNull(gate.entryEditor.book()))) }.isFailure)
            check(!executor.dismissUnresolvedWrite())
            check(executor.reconcileEntry(pending,{ gate.entryEditor.lookup(it) },{ s,p -> EntryRecovery.confirm(ledger,s,p) != null }))
            check(journal.load() == null && writes == 1 && dao.snapshot().records.single() == row)
            history.remember()
            check(RecentReceipts(app,first,image.digest).seen())
            val second = async { submit(proposal(checkNotNull(gate.entryEditor.book())),true) }
            val duplicate = withTimeout(5000) { gate.entryEditor.pending.filterNotNull().first() }
            check(duplicate.repeatImage && duplicate.duplicate?.get("id")==JsonPrimitive(row.id))
            gate.entryEditor.submit(duplicate.id,emptyMap())
            val next = approve()
            check(next.approvalId != final.approvalId && EntryIntent.separate(next.arguments.getValue("originalRequest").jsonPrimitive.content))
            check(second.await().isSuccess && writes == 2 && dao.snapshot().records.size == 2)
        } finally {
            gateway.shutdown()
            db.close()
        }
    }
}
