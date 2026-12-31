package com.paos.phoneagent.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.paos.agent.core.receipt.ReceiptDraft
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Synthetic drafts and an in-memory thumbnail. No provider, approval, gateway or ledger. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReceiptDialogHostTest {
    @get:Rule val ui = createComposeRule()
    private val paid = ReceiptDraft(sourceRef = "synthetic", sha256 = "a".repeat(64),
        type = "receipt", status = "paid", merchant = "Spring", amount = "48.00",
        currency = "CNY", date = "2024-01-01", category = "food")
    private val active = mutableStateOf(paid)
    private val answers = mutableListOf<Pair<Map<String, String>, Boolean>>()
    private var cancelled = 0

    private fun show(pilot: Boolean, ledgerCurrency: String = "CNY") {
        val thumbnail = Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
        ui.setContent {
            ReceiptReviewDialog("local", thumbnail, active.value, ledgerCurrency, pilot,
                { cancelled++ }, { fields, request -> answers += fields to request }, "America/New_York")
        }
    }

    private fun node(key: String) = ui.onNodeWithTag("receipt_$key")
    private fun edit(key: String, value: String) = node(key).performScrollTo().performTextReplacement(value)

    @Test fun manualTransferUsesOnlyEditedFieldsAndNeverRequestsAnAgentWrite() {
        val thumbnail = Bitmap.createBitmap(40,60,Bitmap.Config.ARGB_8888)
        val sent = mutableListOf<Map<String,String>>()
        ui.setContent {
            ReceiptReviewDialog("review",thumbnail,active.value,null,false,
                { cancelled++ },{ f,w -> answers += f to w },onManual = { sent += it })
        }
        edit("amount","45")
        edit("merchant","Updated")
        node("manual").performScrollTo().performClick()
        node("manual").assertIsNotEnabled()
        node("request").assertDoesNotExist()
        check(sent.single()["amount"] == "45.00" && sent.single()["merchant"] == "Updated" && answers.isEmpty())
        active.value = paid.copy(sha256="d".repeat(64),observedCurrencies=setOf("CNY","USD"))
        node("manual").assertDoesNotExist()
        active.value = paid.copy(sha256="e".repeat(64),status="refunded")
        node("manual").assertDoesNotExist()
    }

    @Test fun readOnlyCanEditAndReviewWithoutRequestingEntry() {
        show(false)
        node("preview").assertExists()
        node("request").assertDoesNotExist()
        edit("amount", "45")
        edit("merchant", "Orchard")
        edit("title", "Lunch")
        edit("note", "Team")
        node("category").performScrollTo().performClick()
        node("choose_transport").performClick()
        node("done").assertIsEnabled().performClick()
        node("done").assertIsNotEnabled()
        val (fields, request) = answers.single()
        check(!request && fields["amount"] == "45.00" && fields["category"] == "transport")
        check(fields["merchant"] == "Orchard" && fields["title"] == "Lunch" && fields["note"] == "Team")
    }

    @Test fun chooseActualPaymentValidateTimeAndRequestSeparateApproval() {
        active.value = paid.copy(amount = "", ambiguous = setOf("amount"),
            candidates = listOf("CNY 55.00", "CNY 45.00"))
        show(true)
        node("done").assertIsNotEnabled()
        node("request").assertIsNotEnabled()
        node("candidate_1").performScrollTo().performClick()
        node("done").assertIsEnabled()
        edit("date", "2024-03-10")
        edit("time", "02:30")
        node("done").assertIsNotEnabled()
        edit("time", "03:30")
        node("request").performScrollTo().assertIsEnabled().performClick()
        val (fields, request) = answers.single()
        check(request && fields["amount"] == "45.00" && fields["date"] == "2024-03-10")
        check(fields["time"] == "03:30")
    }

    @Test fun changedSourceDropsEditsAndAnotherCurrencyCannotBypassLedger() {
        show(true)
        edit("amount", "20")
        ui.runOnIdle {
            active.value = paid.copy(sha256 = "b".repeat(64), currency = "JPY", amount = "",
                missing = setOf("amount"))
        }
        node("done").assertIsNotEnabled()
        node("request").assertDoesNotExist()
        edit("amount", "20.5")
        node("done").assertIsNotEnabled()
        edit("amount", "21")
        node("done").assertIsEnabled()
        node("currency").performScrollTo().performClick()
        node("choose_CNY").performClick()
        node("request").assertDoesNotExist()
        node("cancel").performClick()
        check(cancelled == 1 && answers.isEmpty())
    }

    @Test fun pilotMayReviewOnlyAndMustFillRequiredFields() {
        active.value = paid.copy(category = "", date = "", currency = "", amount = "",
            observedCurrencies = emptySet(), missing = setOf("category", "date", "currency", "amount"))
        show(true, "JPY")
        node("done").assertIsNotEnabled()
        node("currency").performScrollTo().performClick()
        node("choose_JPY").performClick()
        node("category").performScrollTo().performClick()
        node("choose_food").performClick()
        edit("amount", "820")
        edit("date", "2999-08-13")
        node("request").assertIsNotEnabled()
        edit("date", "2024-02-29")
        node("request").assertIsEnabled()
        node("done").performClick()
        val (fields, request) = answers.single()
        check(!request && fields["currency"] == "JPY" && fields["amount"] == "820")
        check(fields["date"] == "2024-02-29" && fields["time"] == "")
    }

    @Test fun paymentUnconfirmedOrReversedOnlyAllowsClosing() {
        show(true)
        for ((index, status) in listOf("pending", "unpaid", "failed", "refunded", "unknown").withIndex()) {
            ui.runOnIdle { active.value = paid.copy(sha256 = index.toString().repeat(64), status = status) }
            node("done").assertDoesNotExist()
            node("request").assertDoesNotExist()
            node("cancel").performClick()
        }
        check(cancelled == 5 && answers.isEmpty())
    }
}
