package com.paos.phoneagent

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.phoneagent.ui.MainActivity
import com.paos.transport.binder.ExpenseDraftContract as Contract
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Dedicated emulator with a synthetic CNY ledger only. No inference or save. */
@RunWith(AndroidJUnit4::class)
class ManualExpenseHandoffTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ui get() = runner.uiAutomation

    private fun shows(node: AccessibilityNodeInfo?, text: String): Boolean {
        if (node == null || node.packageName?.toString() != Contract.PACKAGE) return false
        return node.text?.toString()?.contains(text) == true || (0 until node.childCount).any {
            shows(node.getChild(it),text)
        }
    }

    @Test fun twoFreshFormsAndBackReturnToAgent() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolatedCnyLedger") == "true")
        val app = runner.targetContext.applicationContext as PhoneAgentApplication
        val target = checkNotNull(Contract.verified(app,Contract.PACKAGE,BuildConfig.PAOS_CERT_SHA256))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for ((amount,title) in listOf("32.08" to "Synthetic Alpha","45.00" to "Synthetic Beta")) {
                val id = app.manualDrafts.offer(target,mapOf("date" to "2024-01-07","currency" to "CNY",
                    "category" to "food","amount" to amount,"title" to title,"note" to ""))
                val intent = checkNotNull(Contract.target(app,id))
                check(intent.extras?.size() == 1 && intent.clipData == null && intent.data == null)
                scenario.onActivity { it.startActivityForResult(intent,8411) }
                runBlocking {
                    withTimeout(20_000) {
                        while (!shows(ui.rootInActiveWindow,title) || !shows(ui.rootInActiveWindow,amount)) delay(120)
                    }
                    check(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                    withTimeout(10_000) {
                        while (ui.rootInActiveWindow?.packageName?.toString() != app.packageName) delay(120)
                    }
                }
                check(app.manualDrafts.access(Contract.TAKE,id,target).isEmpty)
                app.manualDrafts.discard(id)
            }
        }
    }
}
