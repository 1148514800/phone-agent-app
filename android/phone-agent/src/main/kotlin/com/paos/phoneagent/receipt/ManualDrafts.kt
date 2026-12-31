package com.paos.phoneagent.receipt

import android.os.Bundle
import android.os.SystemClock
import com.paos.transport.binder.ExpenseDraftContract as Contract
import com.paos.transport.binder.IdentityVerificationResult.Verified
import java.util.UUID
import kotlinx.coroutines.*

/** One pending transfer. No photo, model response, URI, AAP grant or saved instance state. */
internal class ManualDrafts(
    private val scope: CoroutineScope,
    private val blocked: () -> Boolean,
    private val epoch: () -> Long,
    private val now: () -> Long = SystemClock::elapsedRealtime
) {
    private class Pending(val id: String, val target: Verified, val issued: Long, val epoch: Long, var fields: Bundle?)
    private var pending: Pending? = null
    private var timeout: Job? = null

    @Synchronized fun offer(target: Verified, values: Map<String,String>): String {
        check(!blocked() && target.identity.packageName == Contract.PACKAGE)
        val id = UUID.randomUUID().toString()
        val fields = Bundle().apply {
            for (name in listOf("amount","currency","date","category","note")) putString(name,values.getValue(name))
            putString("time",values["time"].orEmpty().ifBlank { "12:00" })
            putString("title",listOfNotNull(values["merchant"],values["title"])
                .filter(String::isNotBlank).joinToString(" · "))
        }
        timeout?.cancel()
        pending = Pending(id,target,now(),epoch(),fields)
        timeout = scope.launch {
            delay(30_000)
            synchronized(this@ManualDrafts) {
                if (pending?.id == id && pending?.fields != null) pending = null
            }
        }
        return id
    }

    @Synchronized fun discard(id: String) {
        if (pending?.id == id) pending = null
    }

    @Synchronized fun access(method: String, id: String?, caller: Verified): Bundle {
        val p = pending?.takeIf { it.id == id } ?: return Bundle.EMPTY
        val age = now() - p.issued
        // Starting a stopped package changes its stopped flag, not its installed identity.
        if (p.target.identity != caller.identity || p.target.installVersion != caller.installVersion ||
            age !in 0 until Contract.LIFETIME_MS || p.epoch != epoch() || blocked()) {
            pending = null
            return Bundle.EMPTY
        }
        if (method == Contract.TAKE && age < 30_000) {
            val fields = p.fields ?: return Bundle.EMPTY
            p.fields = null
            return fields.apply { putLong("issued",p.issued) }
        }
        if (method == Contract.CHECK && p.fields == null) {
            pending = null
            return Bundle().apply { putBoolean("current",true) }
        }
        return Bundle.EMPTY
    }
}
