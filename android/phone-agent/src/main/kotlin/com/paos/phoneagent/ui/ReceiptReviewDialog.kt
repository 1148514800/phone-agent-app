package com.paos.phoneagent.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.paos.agent.core.receipt.ReceiptDraft
import com.paos.agent.core.receipt.ReceiptParser
import com.paos.expense.EntryIntent
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

private val currencies = listOf("CNY", "USD", "JPY")
private val categories = listOf("food", "transport", "shopping", "entertainment", "housing", "daily", "other")

private fun validReceiptDate(date: String, time: String, zone: String?): Boolean = runCatching {
    val day = LocalDate.parse(date)
    val local = day.atTime(LocalTime.parse(time.ifEmpty { "12:00" }))
    day.year in 1..9999 && (time.isBlank() || time.length == 5) && (zone == null ||
        ZoneId.of(zone).let { day <= LocalDate.now(it) && it.rules.getValidOffsets(local).size == 1 })
}.getOrDefault(false)

/** The photo and local edits stay in memory. A review never carries a write approval. */
@Composable
internal fun ReceiptReviewDialog(
    id: String,
    preview: Bitmap,
    draft: ReceiptDraft,
    ledgerCurrency: String?,
    pilot: Boolean,
    onCancel: () -> Unit,
    onReviewed: (Map<String, String>, Boolean) -> Unit,
    ledgerZone: String? = null,
    onManual: ((Map<String,String>) -> Unit)? = null
) = key(id, draft.sha256) {
    val config = LocalConfiguration.current
    val zh = config.locales[0].language == "zh"
    fun tr(c: String, e: String) = if (zh) c else e
    val original = remember {
        mapOf("amount" to draft.amount, "currency" to draft.currency, "category" to draft.category,
            "date" to draft.date, "time" to draft.time, "merchant" to draft.merchant, "title" to "", "note" to "")
    }
    var values by remember { mutableStateOf(original) }
    var answered by remember { mutableStateOf(false) }
    val fields = values
    val paid = draft.status == "paid"
    val currency = fields.getValue("currency")
    val amount = ReceiptParser.normalizeAmount(fields.getValue("amount"), currency)
    val dateOk = validReceiptDate(fields.getValue("date"), fields.getValue("time"), ledgerZone)
    val titleOk = listOf(fields["merchant"], fields["title"]).filterNot { it.isNullOrBlank() }
        .joinToString(" · ").length <= 100
    val valid = paid && amount != null && currency in currencies && dateOk && titleOk &&
        fields["category"] in categories
    val eligible = paid && pilot && ledgerCurrency != null && ledgerZone != null &&
        draft.canReviewFor(ledgerCurrency) && ledgerCurrency == currency

    fun change(name: String, value: String) {
        val maxLength = when (name) {
            "note" -> 500
            "merchant", "title" -> 100
            else -> 22
        }
        if (value.length > maxLength || value.any { it.isISOControl() || it.category == CharCategory.FORMAT }) return
        if (name == "currency" && currency.isNotBlank() && currency != value) {
            values = values + ("amount" to "")
        }
        values = values + (name to value)
    }
    fun label(name: String, text: String): String {
        val origin = when {
            fields[name] != original[name] -> tr("已修改", "Edited")
            name in draft.ambiguous -> tr("待确认", "Check")
            name in draft.inferred -> tr("推测", "Suggested")
            name in draft.missing -> tr("未识别", "Missing")
            !fields[name].isNullOrBlank() -> tr("图中识别", "Detected")
            else -> return text
        }
        return "$text · $origin"
    }
    fun cancel() {
        if (answered) return
        answered = true
        onCancel()
    }
    val manual = onManual != null && !pilot && draft.canReviewFor(currency)
    fun review(requestEntry: Boolean, transfer: Boolean = false) {
        if (answered || values != fields || !valid || (requestEntry && !eligible) || (transfer && !manual)) return
        answered = true
        val confirmed = fields + ("amount" to checkNotNull(amount))
        if (transfer) checkNotNull(onManual)(confirmed) else onReviewed(confirmed, requestEntry)
    }

    AlertDialog(
        onDismissRequest = ::cancel,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn,
            decorFitsSystemWindows = false, usePlatformDefaultWidth = false),
        modifier = Modifier.safeDrawingPadding().imePadding().padding(12.dp).widthIn(max = 480.dp)
            .testTag("receipt_review"),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("核对票据", "Review receipt"), style = MaterialTheme.typography.headlineSmall)
                val status = when (draft.status) {
                    "paid" -> tr("已识别草稿，尚未记账", "Draft only · no expense recorded")
                    "refunded" -> tr("退款记录，不能记为支出", "Refund · cannot record as an expense")
                    "unpaid", "pending" -> tr("尚未付款，不能记账", "Payment incomplete · cannot record")
                    "failed" -> tr("付款失败，不能记账", "Payment failed · cannot record")
                    else -> tr("无法确认已付款，不能记账", "Payment unconfirmed · cannot record")
                }
                Text(status, color = if (paid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                var large by remember { mutableStateOf(false) }
                Image(remember(preview) { preview.asImageBitmap() }, tr("所选票据", "Selected receipt"),
                    Modifier.fillMaxWidth().height(if (large) 420.dp else 138.dp)
                        .clickable(onClickLabel = if (large) tr("缩小", "Shrink") else tr("放大", "Enlarge")) {
                            large = !large
                        }.testTag("receipt_preview"))
                if (!paid) return@Column

                if (draft.observedCurrencies.size > 1 || draft.observedCurrencies.any { it !in currencies }) {
                    val codes = draft.observedCurrencies.joinToString(" / ")
                    Text(tr("票据含 $codes，仅核对，不换汇", "Receipt shows $codes · review only, no conversion"))
                }
                if (draft.type == "split") Text(tr("分账请只填你实际支付的金额", "For a split bill enter only your own payment."))
                if (draft.candidates.isNotEmpty()) {
                    Text(tr("请选实际支付金额，或手动输入", "Choose the amount paid or enter it below"))
                    draft.candidates.forEachIndexed { index, candidate ->
                        OutlinedButton({
                            values = values + mapOf("amount" to candidate.substringAfter(" "),
                                "currency" to candidate.substringBefore(" "))
                        }, Modifier.testTag("receipt_candidate_$index")) { Text(candidate) }
                    }
                }
                ReceiptChoice("currency", label("currency", tr("币种", "Currency")), currency, currencies,
                    { it }, { change("currency", it) })
                OutlinedTextField(fields.getValue("amount"), { change("amount", it) },
                    Modifier.fillMaxWidth().testTag("receipt_amount"), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    label = { Text(label("amount", tr("实付金额", "Amount paid"))) })
                if (amount == null && currency in currencies) {
                    Text(if (currency == "JPY") tr("请输入正整数日元", "Enter whole yen above zero")
                        else tr("请输入正金额，最多两位小数", "Enter a positive amount with up to two decimal places"))
                }
                ReceiptChoice("category", label("category", tr("类别", "Category")), fields.getValue("category"),
                    categories, { EntryIntent.label(it, zh) }, { change("category", it) })
                for ((name, text) in listOf("date" to tr("日期", "Date"), "time" to tr("时间", "Time"),
                        "merchant" to tr("商户", "Merchant"), "title" to tr("标题（可选）", "Title (optional)"),
                        "note" to tr("备注（可选）", "Note (optional)"))) {
                    OutlinedTextField(fields.getValue(name), { change(name, it) },
                        Modifier.fillMaxWidth().testTag("receipt_$name"), singleLine = true,
                        label = { Text(label(name, text)) }, placeholder = {
                            when (name) {
                                "date" -> Text("YYYY-MM-DD")
                                "time" -> Text("HH:mm")
                                else -> Unit
                            }
                        })
                    if (name == "time") {
                        if (fields[name].isNullOrBlank()) Text(tr("留空将使用 12:00", "Blank time defaults to 12:00"))
                        ledgerZone?.let { Text(tr("账本时区", "Ledger time zone") + " · $it") }
                        if (!dateOk) Text(tr("请核对日期和时间，不能使用未来日期或有歧义的时间",
                            "Check date and time. Avoid future dates and ambiguous times."),
                            color = MaterialTheme.colorScheme.error)
                    }
                }
                if (!titleOk) Text(tr("商户和标题合并后最多 100 字", "Merchant and title together must fit 100 characters"),
                    color = MaterialTheme.colorScheme.error)
                if (eligible) {
                    Text(tr("提交后还需查重并单独审批", "A duplicate check and a separate approval follow."))
                    OutlinedButton({ review(true) }, Modifier.fillMaxWidth().testTag("receipt_request"),
                        enabled = valid && !answered) { Text(tr("核对并申请记账", "Review and request entry")) }
                } else if (ledgerCurrency != null && currency.isNotBlank() &&
                    (currency != ledgerCurrency || !draft.canReviewFor(ledgerCurrency))) {
                    Text(tr("无法匹配 $ledgerCurrency 账本，仅核对草稿，不换汇",
                        "Cannot match the $ledgerCurrency ledger. Review only, no conversion."))
                } else if (manual) {
                    Text(tr("仅传核对后的字段，不传图片。请在记账中确认保存。",
                        "Only the reviewed fields are shared. Confirm in Expense to save."))
                    OutlinedButton({ review(false,true) },Modifier.fillMaxWidth().testTag("receipt_manual"),
                        enabled = valid && !answered) { Text(tr("在记账中填写","Open form in Expense")) }
                } else Text(tr("仅核对草稿，不写入账本", "Review only · no ledger changes"))
            }
        },
        confirmButton = {
            if (paid) Button({ review(false) }, Modifier.testTag("receipt_done"), enabled = valid && !answered) {
                Text(if (manual) tr("仅完成核对","Finish without saving") else tr("完成核对", "Finish review"))
            }
        },
        dismissButton = {
            TextButton(::cancel, Modifier.testTag("receipt_cancel")) {
                Text(if (paid) tr("取消", "Cancel") else tr("关闭", "Close"))
            }
        }
    )
}

@Composable
private fun ReceiptChoice(
    name: String, label: String, current: String, choices: List<String>,
    display: (String) -> String, onChoice: (String) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }, Modifier.testTag("receipt_$name")) {
            Text(if (current.isBlank()) label else "$label · " + display(current))
        }
        DropdownMenu(open, { open = false }) {
            for (item in choices) DropdownMenuItem({ Text(display(item)) }, {
                onChoice(item)
                open = false
            }, Modifier.testTag("receipt_choose_$item"))
        }
    }
}
