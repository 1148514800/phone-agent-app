package com.paos.phoneagent.receipt

import android.content.Context
import com.paos.agent.core.*
import com.paos.agent.core.autonomous.AutonomousOperationContext
import com.paos.agent.core.autonomous.AutonomousOperationLedger
import com.paos.agent.core.autonomous.LogicalIdempotencyKeyGenerator
import com.paos.agent.core.receipt.ReceiptDraft
import com.paos.agent.core.receipt.ReceiptParser
import com.paos.expense.ImageEntry
import com.paos.phoneagent.session.EntryBook
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.protocol.CanonicalJson
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** One foreground review. Neither the provider nor the conversational tool loop has this handle. */
internal class ReceiptBooking(
    private val book: EntryBook,
    private val draft: ReceiptDraft,
    private val sourceRef: String,
    digest: String,
    private val edited: Map<String,String>
) {
    private val run = UUID.randomUUID().toString()
    private val used = AtomicBoolean()
    private val binding = CanonicalJson.sha256Hex(buildJsonObject {
        put("action","request-expense-entry")
        put("review",run)
        put("source",sourceRef)
        put("digest",digest)
        put("instance",book.generation)
        put("scope",book.scope)
        put("form",JsonObject(edited.mapValues { JsonPrimitive(it.value) }))
    })

    init {
        require(sourceRef.isNotBlank() && sourceRef == draft.sourceRef && digest == draft.sha256 &&
            digest.matches(Regex("[0-9a-f]{64}")))
        require(book.current() && draft.canReviewFor(book.currency) && edited["currency"] == book.currency)
    }

    private val fields = buildJsonObject {
        put("ledgerVersion",book.version)
        put("currency",book.currency)
        put("timeZone",book.zone.id)
        put("category",edited.getValue("category"))
        put("amount",requireNotNull(ReceiptParser.normalizeAmount(edited.getValue("amount"),book.currency)))
        put("date",edited.getValue("date"))
        val time = edited["time"].orEmpty()
        put("time",time.ifBlank { "12:00" })
        put("timeSource",if (time.isBlank()) "default" else "user")
        val title = listOfNotNull(edited["merchant"],edited["title"]).filter(String::isNotBlank).joinToString(" · ")
        if (title.isNotBlank()) put("title",title)
        edited["note"]?.takeIf(String::isNotBlank)?.let { put("note",it) }
    }

    suspend fun submit(
        executor: SecureToolExecutor, ledger: AutonomousOperationLedger, gate: SharedUiInteractionCoordinator,
        repeatImage: Boolean, live: () -> Boolean, sourceCurrent: suspend () -> Boolean,
        onDispatch: () -> Unit = {}
    ): SecureToolExecutionOutcome {
        check(used.compareAndSet(false,true))
        fun current() = live() && book.current()
        check(!executor.hasUnresolvedWrite() && current() && sourceCurrent())
        val local = checkNotNull(executor.liveToolExecutor as? LocalBinderToolSource)
        val tool = local.listAuthorizedLocalBinderTools().single {
            it.trustRef.isLocalBinderTransport && it.trustRef.appId == "paos.expense" &&
                it.trustRef.grantScopeKey == book.scope && it.appInstanceGeneration == book.generation &&
                it.aapToolName == "expense.create" && it.idempotencyRequired && it.sideEffect == SideEffect.WRITE &&
                "expense.write" in it.requiredPermissions
        }
        val initial = requireNotNull(ImageEntry.bind(fields,binding,false))
        check(current())
        val separate = gate.entryEditor.confirmDuplicate(run,tool,initial,repeatImage)
        check(current())
        val args = if (separate) requireNotNull(ImageEntry.bind(fields,binding,true)) else initial
        val operation = AutonomousOperationContext(run,"direct",
            LogicalIdempotencyKeyGenerator.logicalOperationId(run,1),1,ledger)
        // Expense cannot be replayed. Do not let a long-lived pending-write record retain a photo,
        // an activity or a provider through its source verification callback.
        var recheck: (suspend () -> Boolean)? = sourceCurrent
        return try {
            gate.withReviewedPhoto(run,book.scope,args) {
                executor.execute(SecureToolExecutionRequest(
                    caller = TrustedCallerPrincipal.localAgent(), runId = run,
                    trustRef = tool.trustRef, aapToolName = tool.aapToolName,
                    expectedToolDefinition = tool, arguments = args, autonomousContext = operation,
                    requireExplicitApproval = true, isRequestAlive = ::current,
                    onStateChanged = { phase, _ -> if (phase == SecureExecutionPhase.EXECUTING_TOOL) onDispatch() },
                    preDispatchGuard = { if (recheck?.invoke() == true) null else "RECEIPT_SOURCE_CHANGED" },
                    preDispatchAuthorize = { if (current()) null else "SOURCE_EXPIRED" }
                ))
            }
        } finally {
            recheck = null
        }
    }
}

/** Bounded local warning only. Never a business identity or a substitute for the ledger check. */
internal class RecentReceipts(context: Context, book: EntryBook, digest: String) {
    private val store = context.getSharedPreferences("receipt_warnings",Context.MODE_PRIVATE)
    private val key = CanonicalJson.sha256Hex(buildJsonObject {
        put("generation",book.generation)
        put("scope",book.scope)
        put("image",digest)
    })

    private fun cutoff() = System.currentTimeMillis() - 30L * 86400000
    fun seen() = store.getLong(key,0L) >= cutoff()
    fun remember() {
        val recent = store.all.entries.filter { (it.value as? Long ?: 0) >= cutoff() && it.key != key }
            .sortedByDescending { it.value as Long }.take(31)
        val update = store.edit().clear()
        recent.forEach { update.putLong(it.key,it.value as Long) }
        update.putLong(key,System.currentTimeMillis()).apply()
    }
}
