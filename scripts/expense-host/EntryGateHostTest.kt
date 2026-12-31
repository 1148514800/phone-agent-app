package com.paos.expense

import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Tests actual generated Room DAOs and local AAP dispatch, not system Binder or human approval. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class EntryGateHostTest {
    private val checks = EntryGateChecks(RuntimeEnvironment.getApplication() as ExpenseApplication)

    @Before fun buildMode() {
        check(entryPilot == System.getProperty("paos.expense.pilot").toBoolean())
        println("Expense Room pilot=$entryPilot")
    }

    @Test fun imageEntryRecoveryOrReadOnly() = checks.imageEntryRecoveryOrReadOnly()
    @Test fun staleApprovalsAndCurrencyLedgers() = checks.staleApprovalsAndCurrencyLedgers()
    @Test fun upgradeDefaultsOffAndPreservesRecords() = checks.upgradeDefaultsOffAndPreservesRecords()

    @Test fun durableEntryReceiptOrDefaultRefusal() {
        if (entryPilot) checks.durableEntryReceipt()
        else checks.directWriteDenied()
    }
}
