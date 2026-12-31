package com.paos.phoneagent.ui

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.paos.expense.EntryReview
import com.paos.phoneagent.session.EntryDraft
import com.paos.phoneagent.session.EntryEditor
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Render the production dialog. Inject only its initial draft, never a gateway or approval. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EntryDialogHostTest {
    @get:Rule val ui = createComposeRule()

    @Test fun imageDuplicateRequiresAnIntactImageBindingAndDeliberateChoice() {
        val editor = EntryEditor(null)
        @Suppress("UNCHECKED_CAST")
        val drafts = EntryEditor::class.java.getDeclaredField("active").run {
            isAccessible = true
            get(editor) as MutableStateFlow<EntryDraft?>
        }
        val fields = buildJsonObject {
            put("currency","CNY"); put("timeZone","UTC"); put("category","food")
            put("amount","45.00"); put("date","2024-02-29"); put("time","12:00")
            put("timeSource","default"); put("ledgerVersion",3)
        }
        val valid = checkNotNull(com.paos.expense.ImageEntry.bind(fields,"a".repeat(64),false))
        val invalid = buildJsonObject { valid.forEach { (k,v) -> put(k,v) }; put("amount","46.00") }
        val sameDay = buildJsonObject {
            put("amount","45.00"); put("category","food"); put("spentAt","2024-02-29")
        }
        drafts.value = EntryDraft("fixture",invalid,emptyMap(),sameDay)
        ui.setContent { EntryEditorDialog(editor) }
        val next = ui.onNodeWithTag("entry_next")
        next.assertIsNotEnabled()
        for (sameImage in listOf(true,false)) {
            val draft = EntryDraft("fixture",valid,emptyMap(),if (sameImage) buildJsonObject {} else sameDay,sameImage)
            ui.runOnIdle { drafts.value = draft }
            next.assertIsEnabled().performClick()
            ui.waitForIdle()
            check(editor.pending.value == null && draft.answer.isCompleted)
            check(runBlocking { draft.answer.await() } == emptyMap<String,String>())
        }
    }

    @Test fun fillEditCancelAndIgnoreOldAnswers() {
        val editor = EntryEditor(null)
        @Suppress("UNCHECKED_CAST")
        val drafts = EntryEditor::class.java.getDeclaredField("active").run {
            isAccessible = true
            get(editor) as MutableStateFlow<EntryDraft?>
        }
        val today = LocalDate.now(ZoneOffset.UTC)
        fun draft(missing: Boolean): EntryDraft {
            val data = buildJsonObject {
                put("currency","CNY"); put("timeZone","UTC"); put("category","food")
                put("amount", if (missing) "" else "48.00")
                put("originalRequest",if (missing) "今天午饭帮我记账" else "今天午饭48元帮我记账")
                put("date",today.toString()); put("time","12:00"); put("timeSource","default"); put("ledgerVersion",1)
            }
            return EntryDraft("fixture",data,EntryReview.editable.associateWith { EntryReview.fields(data)[it].orEmpty() })
        }
        val initial = draft(true)
        drafts.value = initial
        ui.setContent { EntryEditorDialog(editor) }
        val next = ui.onNodeWithTag("entry_next")
        val amount = ui.onNodeWithTag("entry_amount")
        next.assertIsNotEnabled()
        amount.performTextReplacement("48.00")
        next.assertIsEnabled()
        ui.onNodeWithTag("entry_cancel").performClick()
        ui.waitForIdle()
        check(initial.answer.isCompleted)
        val cancelled = runBlocking { runCatching { initial.answer.await() }.exceptionOrNull() }
        check(cancelled is com.paos.agent.core.EntryReviewCancelled)
        next.assertDoesNotExist()
        val edit = draft(false)
        ui.runOnIdle { drafts.value = edit }
        editor.submit(initial.id,null)
        amount.performTextReplacement("45.00")
        ui.onNodeWithTag("entry_category").performScrollTo().performClick()
        ui.onNodeWithTag("entry_choose_transport").performClick()
        ui.onNodeWithTag("entry_date").performScrollTo().performTextReplacement(today.minusDays(1).toString())
        next.assertIsEnabled().performClick()
        ui.waitForIdle()
        check(edit.answer.isCompleted)
        val answer = checkNotNull(runBlocking { edit.answer.await() })
        check(answer["amount"] == "45.00" && answer["date"] == today.minusDays(1).toString())
        check(answer["category"] == "transport")
        check(EntryReview.revise(edit.original,answer,false) != null)
        check(editor.pending.value == null)
    }
}
