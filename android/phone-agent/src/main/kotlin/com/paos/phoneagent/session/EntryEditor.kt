package com.paos.phoneagent.session

import com.paos.agent.core.AgentCallableTool
import com.paos.expense.EntryIntent
import com.paos.expense.EntryReview
import com.paos.gateway.PhoneGateway
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

internal class EntryBook(val scope: String, val generation: String, val version: Long,
                         val currency: String, val zone: java.time.ZoneId, val current: () -> Boolean) {
    fun sameDay(start: java.time.Instant, now: java.time.Instant = java.time.Instant.now()) =
        start.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate()
}

class EntryDraft(val run: String, val original: JsonObject, val values: Map<String,String>,
                 val duplicate: JsonObject? = null, val repeatImage: Boolean = false) {
    val id = UUID.randomUUID().toString()
    internal val answer = CompletableDeferred<Map<String,String>?>()
}

/** Drafts have no write authority. Neither duplicate rows nor form input go back to the model. */
class EntryEditor(private val gateway: PhoneGateway?) {
    private val active = MutableStateFlow<EntryDraft?>(null)
    val pending = active.asStateFlow()

    /** An authorized, local snapshot. Only book metadata leaves this function. */
    internal suspend fun book(): EntryBook? {
        val g = gateway ?: return null
        return try {
            val app = g.ensureApps(setOf("paos.expense")).singleOrNull { it.appId == "paos.expense" }
                ?: return null
            val identity = app.identity
            val generation = app.instanceGeneration ?: return null
            if (app.status != com.paos.gateway.AppConnectionStatus.CONNECTED ||
                identity.deviceId != com.paos.gateway.TrustedAppIdentity.LOCAL_DEVICE_ID ||
                identity.transportKind != com.paos.gateway.TrustedAppIdentity.TRANSPORT_ANDROID_BINDER ||
                app.tools.none { it.name == "expense.create" }) return null
            val required = listOf("expense.read","expense.write")
            val epoch = g.permissionStore.revocationEpoch(identity,required)
            fun current() = g.apps.value.any { it === app } && g.effectiveGrantsFor(identity).containsAll(required) &&
                g.permissionStore.revocationEpoch(identity,required) == epoch
            if (!current()) return null
            val response = g.callTool(app.appId,"expense.summary",buildJsonObject { put("period","today") },
                expectedApp=app,expectedAppInstanceGeneration=generation,verifyToolDefinition=true,
                callerAuthorizeAtDispatch={ if (current()) null else "Expired ledger permission" })
            val row = response.envelope.result?.get("output") as? JsonObject ?: return null
            if (!current() || row["unit"] != JsonPrimitive("major")) return null
            EntryBook(identity.grantScopeKey,generation,row.getValue("version").jsonPrimitive.long,
                row.getValue("currency").jsonPrimitive.content,
                java.time.ZoneId.of(row.getValue("timeZone").jsonPrimitive.content),::current)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    internal suspend fun confirmDuplicate(run: String, tool: AgentCallableTool, args: JsonObject,
                                          repeatImage: Boolean): Boolean {
        val rows = withTimeoutOrNull(8000) { matches(tool,args) } ?: error("Cannot verify ledger")
        if (rows.isEmpty() && !repeatImage) return false
        val duplicate = rows.firstOrNull() ?: buildJsonObject {}
        val draft = EntryDraft(run,args,emptyMap(),duplicate,repeatImage)
        if (waitFor(draft) == null) throw com.paos.agent.core.EntryReviewCancelled()
        return true
    }

    fun eligible(a: JsonObject): Boolean {
        val fields = EntryReview.fields(a)
        if (gateway == null || a["originalRequest"] == null || a.any { (k,v) -> v !is JsonPrimitive || v === JsonNull ||
                (k == "ledgerVersion") == v.isString || k !in EntryReview.editable &&
                    k !in setOf("ledgerVersion","currency","timeZone","originalRequest","timeSource") }) return false
        return EntryIntent.valid(fields) || EntryIntent.missing(fields) != null
    }

    fun cancel(run: String?) {
        pending.value?.takeIf { run == null || it.run == run }?.let { submit(it.id,null) }
    }

    fun submit(id: String, input: Map<String,String>?) {
        val draft = active.value ?: return
        if (id != draft.id || !active.compareAndSet(draft,null)) return
        if (input == null) draft.answer.completeExceptionally(com.paos.agent.core.EntryReviewCancelled())
        else draft.answer.complete(input.toMap())
    }

    private suspend fun waitFor(draft: EntryDraft): Map<String,String>? {
        check(active.compareAndSet(null,draft))
        return try { draft.answer.await() } finally { active.compareAndSet(draft,null) }
    }

    suspend fun review(run: String, tool: AgentCallableTool, original: JsonObject): JsonObject? {
        if (!eligible(original)) return null
        val fields = EntryReview.fields(original)
        val missing = EntryIntent.missing(fields)
        val input = waitFor(EntryDraft(run,original,EntryReview.editable.associateWith {
            if (it == missing) "" else fields[it].orEmpty()
        })) ?: return null
        val revised = EntryReview.revise(original,input,false) ?: return null
        val rows = try { withTimeoutOrNull(8000) { matches(tool,revised) } } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { null } ?: return null
        if (rows.isEmpty()) return revised
        // A positive choice creates a separate goal. It is not approval to execute.
        if (waitFor(EntryDraft(run,original,input,rows.first())) == null) return null
        return EntryReview.revise(original,input,true)
    }

    /** Read only, no persisted arguments, no replay authority. A missing/edited row proves nothing. */
    suspend fun confirmed(summary: com.paos.agent.core.PersistedPendingWriteSummary): Boolean =
        lookup(summary) != null

    internal suspend fun lookup(summary: com.paos.agent.core.PersistedPendingWriteSummary, valid: () -> Boolean = { true }):
        com.paos.agent.core.autonomous.EntryLookup? {
        if (summary.appId != "paos.expense" || summary.aapToolName != "expense.create" ||
            summary.entryScope == null || summary.entryGeneration == null) return null
        val id = EntryReview.entryId(summary.idempotencyKey,summary.entryHash ?: return null)
        val g = gateway ?: return null
        val app = g.ensureApps(setOf(summary.appId),8000).singleOrNull {
            it.appId == summary.appId && it.identity.grantScopeKey == summary.entryScope &&
                it.instanceGeneration == summary.entryGeneration
        } ?: return null
        val store = g.permissionStore
        val permissions = listOf("expense.read")
        val epoch = store.revocationEpoch(app.identity,permissions)
        fun current() = valid() && !store.loadFailed && g.apps.value.any { it === app } &&
            "expense.read" in g.effectiveGrantsFor(app.identity) && store.revocationEpoch(app.identity,permissions) == epoch
        if (!current()) return null
        val result = g.callTool(summary.appId,"expense.get",buildJsonObject { put("id",id) },
            expectedApp=app,expectedAppInstanceGeneration=summary.entryGeneration).envelope.result ?: return null
        val row = result["output"] as? JsonObject ?: return null
        if (row["id"] != JsonPrimitive(id) || row["revision"] != JsonPrimitive(1) || !current()) return null
        return com.paos.agent.core.autonomous.EntryLookup(id,row.getValue("id").jsonPrimitive.content,1,::current)
    }

    private suspend fun matches(tool: AgentCallableTool, a: JsonObject): List<JsonObject>? {
        val g = gateway ?: return null
        val app = g.apps.value.singleOrNull { it.appId == "paos.expense" &&
            it.identity.grantScopeKey == tool.trustRef.grantScopeKey } ?: return null
        val required = listOf("expense.read","expense.write")
        val epoch = g.permissionStore.revocationEpoch(app.identity,required)
        fun allowed() = g.effectiveGrantsFor(app.identity).containsAll(required) &&
            g.permissionStore.revocationEpoch(app.identity,required) == epoch
        if (!allowed()) return null
        val day = a.getValue("date")
        // Bounded, permission-checked, local-only read. An incomplete scan never means no duplicate.
        repeat(8) { page ->
            val query = buildJsonObject {
                put("from",day); put("to",day); put("version",a.getValue("ledgerVersion"))
                put("offset",page*50); put("limit",50)
            }
            val r = g.callTool("paos.expense","expense.list",query,expectedApp = app,
                expectedAppInstanceGeneration = tool.appInstanceGeneration,verifyToolDefinition = true).envelope.result?.get("output")?.jsonObject ?: return null
            if (!allowed() || r["version"] != a["ledgerVersion"] || r["from"] != day || r["to"] != day ||
                r["timeZone"] != a["timeZone"] || r["currency"] != a["currency"] ||
                r["offset"] != query["offset"] || r["categoryFilter"] != JsonPrimitive("all")) return null
            val same = r.getValue("items").jsonArray.map { it.jsonObject }.filter {
                it.getValue("amount").jsonPrimitive.content.toBigDecimal()
                    .compareTo(a.getValue("amount").jsonPrimitive.content.toBigDecimal()) == 0
            }
            if (same.isNotEmpty() || !r.getValue("hasMore").jsonPrimitive.boolean) return same
        }
        return null
    }
}
