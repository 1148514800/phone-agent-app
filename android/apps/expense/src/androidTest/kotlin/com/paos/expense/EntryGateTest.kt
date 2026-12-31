package com.paos.expense

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*

class EntryGateTest {
    private val checks get() = EntryGateChecks(ApplicationProvider.getApplicationContext())

    @Before fun isolated() {
        Assume.assumeTrue(Build.HARDWARE == "ranchu" && InstrumentationRegistry.getArguments().getString("synthetic") == "gate")
    }

    @Test fun directWriteDenied() = checks.directWriteDenied()
    @Test fun imageEntryRecoveryOrReadOnly() = checks.imageEntryRecoveryOrReadOnly()
    @Test fun staleApprovalsAndCurrencyLedgers() = checks.staleApprovalsAndCurrencyLedgers()
    @Test fun upgradeDefaultsOffAndPreservesRecords() = checks.upgradeDefaultsOffAndPreservesRecords()
}
