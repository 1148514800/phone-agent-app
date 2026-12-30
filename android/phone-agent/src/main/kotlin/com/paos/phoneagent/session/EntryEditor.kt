package com.paos.phoneagent.session

import com.paos.agent.core.AgentCallableTool
import com.paos.expense.EntryIntent
import com.paos.expense.EntryReview
import com.paos.gateway.PhoneGateway
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

class EntryDraft(val run: String, val original: JsonObject, val values: Map<String,String>,
                 val duplicate: JsonObject? = null) {
    val id = UUID.randomUUID().toString()
    internal val answer = CompletableDeferred<Map<String,String>?>()
}

/** Drafts have no write authority. Neither duplicate rows nor form input go back to the model. */
class EntryEditor(private val gateway: PhoneGateway?) {
    private val active = MutableStateFlow<EntryDraft?>(null)
    val pending = active.asStateFlow()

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
        draft.answer.complete(input?.toMap())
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
    suspend fun confirmed(summary: com.paos.agent.core.PersistedPendingWriteSummary): Boolean {
        if (summary.appId != "paos.expense" || summary.aapToolName != "expense.create" ||
            summary.entryScope == null || summary.entryGeneration == null) return false
        val id = EntryReview.entryId(summary.idempotencyKey,summary.entryHash ?: return false)
        val g = gateway ?: return false
        val app = g.ensureApps(setOf(summary.appId),8000).singleOrNull {
            it.appId == summary.appId && it.identity.grantScopeKey == summary.entryScope
        } ?: return false
        if (!g.permissionStore.isGranted(app.identity,"expense.read")) return false
        val row = g.callTool(summary.appId,"expense.get",buildJsonObject { put("id",id) },
            expectedApp=app,expectedAppInstanceGeneration=summary.entryGeneration)
            .envelope.result?.get("output")?.jsonObject ?: return false
        return row["id"] == JsonPrimitive(id) && row["revision"] == JsonPrimitive(1) &&
            g.permissionStore.isGranted(app.identity,"expense.read")
    }

    private suspend fun matches(tool: AgentCallableTool, a: JsonObject): List<JsonObject>? {
        val g = gateway ?: return null
        val app = g.apps.value.singleOrNull { it.appId == "paos.expense" &&
            it.identity.grantScopeKey == tool.trustRef.grantScopeKey } ?: return null
        if (!g.permissionStore.isGranted(app.identity,"expense.write")) return null
        val day = a.getValue("date")
        // Bounded, permission-checked, local-only read. An incomplete scan never means no duplicate.
        repeat(8) { page ->
            val query = buildJsonObject {
                put("from",day); put("to",day); put("version",a.getValue("ledgerVersion"))
                put("offset",page*50); put("limit",50)
            }
            val r = g.callTool("paos.expense","expense.list",query,expectedApp = app,
                expectedAppInstanceGeneration = tool.appInstanceGeneration).envelope.result?.get("output")?.jsonObject ?: return null
            if (r["version"] != a["ledgerVersion"] || r["from"] != day || r["to"] != day ||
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
