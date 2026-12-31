package com.paos.phoneagent.receipt

import android.app.Application
import com.paos.transport.binder.ExpenseDraftContract as Contract
import com.paos.transport.binder.IdentityVerificationResult.Verified
import com.paos.transport.binder.VerifiedPackageIdentity
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReceiptManualHostTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var blocked = false
    private var epoch = 1L
    private var now = 2048L
    private val draft = ManualDrafts(scope,{ blocked },{ epoch },{ now })
    private val target = Verified(VerifiedPackageIdentity(Contract.PACKAGE,4321,"fixture"),19L)
    private val edit = mapOf("amount" to "45.00","date" to "2024-03-18","currency" to "CNY",
        "category" to "food","merchant" to "Garden","title" to "Lunch","note" to "Changed",
        "uri" to "content://never-transfer","image" to "not-a-photo","operation" to "expense.create")
    @After fun stop() = scope.cancel()

    @Test fun oneShotFieldsOnlyNoSaveAuthority() {
        val id = draft.offer(target,edit)
        check(draft.access(Contract.CHECK,id,target).isEmpty)
        check(draft.access(Contract.TAKE,"wrong",target).isEmpty)
        val out = draft.access(Contract.TAKE,id,target)
        check(out.keySet() == setOf("currency","date","category","amount","title","note","time","issued"))
        check(out.getString("amount") == "45.00" && out.getString("time") == "12:00")
        check(out.getString("title") == "Garden · Lunch" && out.getString("note") == "Changed")
        check(draft.access(Contract.TAKE,id,target).isEmpty)
        check(draft.access(Contract.CHECK,id,target).getBoolean("current"))
        check(draft.access(Contract.CHECK,id,target).isEmpty)
    }

    @Test fun newerSelectionWrongIdentityAndExpiryInvalidateOldHandles() {
        val old = draft.offer(target,edit)
        val new = draft.offer(target,edit)
        check(old != new && draft.access(Contract.TAKE,old,target).isEmpty)
        check(draft.access(Contract.TAKE,new,target.copy(installVersion=20L)).isEmpty)
        check(draft.access(Contract.TAKE,new,target).isEmpty)
        val wrong = target.copy(identity=target.identity.copy(uid=4322))
        check(draft.access(Contract.TAKE,draft.offer(target,edit),wrong).isEmpty)
        val expired = draft.offer(target,edit)
        now += 30_000
        check(draft.access(Contract.TAKE,expired,target).isEmpty)
        val active = draft.offer(target,edit)
        check(!draft.access(Contract.TAKE,active,target).isEmpty)
        now += Contract.LIFETIME_MS
        check(draft.access(Contract.CHECK,active,target).isEmpty)
    }

    @Test fun unresolvedJournalAndRegrantCannotAuthorizeOldDraft() {
        val id = draft.offer(target,edit)
        check(!draft.access(Contract.TAKE,id,target).isEmpty)
        blocked = true
        check(runCatching { draft.offer(target,edit) }.isFailure)
        check(draft.access(Contract.CHECK,id,target).isEmpty)
        blocked = false
        check(draft.access(Contract.CHECK,id,target).isEmpty)
        val next = draft.offer(target,edit)
        check(!draft.access(Contract.TAKE,next,target).isEmpty)
        epoch++
        check(draft.access(Contract.CHECK,next,target).isEmpty)
    }
}
