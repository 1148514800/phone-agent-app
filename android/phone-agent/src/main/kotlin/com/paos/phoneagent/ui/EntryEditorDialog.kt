package com.paos.phoneagent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.paos.expense.EntryIntent
import com.paos.expense.EntryReview
import com.paos.phoneagent.session.EntryEditor

internal fun entryLabel(key: String, zh: Boolean) = if (!zh) key else when(key) {
    "amount" -> "金额"
    "category" -> "消费类别"
    "date" -> "日期"
    "time" -> "时间"
    "title" -> "标题"
    else -> "备注"
}

@Composable
fun EntryEditorDialog(editor: EntryEditor) {
    val pending by editor.pending.collectAsState()
    val draft = pending ?: return
    val zh = LocalConfiguration.current.locales[0].language == "zh"
    fun tr(c: String,e: String) = if (zh) c else e
    val a = EntryReview.fields(draft.original)
    val duplicate = draft.duplicate
    val fields = remember(draft.id) { mutableStateMapOf<String,String>().apply { putAll(draft.values) } }
    fun cancel() = editor.submit(draft.id,null)
    val valid = remember(draft.id,fields.toMap()) {
        if (duplicate != null && a["originalRequest"]?.startsWith("photo1|") == true)
            com.paos.expense.ImageEntry.verified(draft.original)
        else EntryReview.revise(draft.original,fields,false) != null
    }
    AlertDialog(
        properties = androidx.compose.ui.window.DialogProperties(securePolicy=androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        onDismissRequest = ::cancel, modifier = Modifier.testTag("entry_review"),
        title = { Text(if (duplicate == null) tr("核对消费","Review expense") else tr("可能重复","Possible duplicate")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("PAOS Expense · ${a["currency"]} · ${a["timeZone"]} · v${a["ledgerVersion"]}")
                if (duplicate != null) {
                    val row = EntryReview.fields(duplicate)
                    if (draft.repeatImage) Text(tr("最近已用过这张图片，请核对原记录。","This image was used recently. Check the original entry."))
                    if (row.isNotEmpty()) {
                        Text(tr("账本中已有同日、同金额消费","Already recorded on this date for the same amount"))
                        Text("${row["spentAt"]} · ${row["amount"]} · " + EntryIntent.label(row.getValue("category"),zh))
                        row["title"]?.takeIf { it.isNotBlank() }?.let { Text(it) }
                    }
                    TextButton(::cancel,Modifier.testTag("entry_existing")) {
                        Text(tr("已经记过，不再新增","Already recorded · skip"))
                    }
                } else {
                    Text(a.getValue("originalRequest"))
                    if (EntryIntent.defaultDate(a.getValue("originalRequest"))) Text(tr("日期默认今天","Date defaults to today"))
                    if (a["timeSource"]=="default") Text(tr("时间默认 12:00","Time defaults to 12:00"))
                    for (key in EntryReview.editable) {
                        if (key == "category") {
                            var open by remember(draft.id) { mutableStateOf(false) }
                            Box {
                                OutlinedButton({ open = true },Modifier.testTag("entry_category")) {
                                    val category = fields[key].orEmpty()
                                    Text(if (category.isBlank()) tr("选择消费类别","Choose category")
                                        else entryLabel(key,zh)+" · "+EntryIntent.label(category,zh))
                                }
                                DropdownMenu(open,{ open=false }) {
                                    for (id in listOf("food","transport","shopping","entertainment","housing","daily","other"))
                                        DropdownMenuItem({ Text(EntryIntent.label(id,zh)) },{ fields[key]=id; open=false },
                                            Modifier.testTag("entry_choose_$id"))
                                }
                            }
                        } else OutlinedTextField(fields[key].orEmpty(),{ fields[key]=it },
                            Modifier.fillMaxWidth().testTag("entry_$key"), singleLine = true,
                            label = { Text(entryLabel(key,zh)+when(key) {
                                "date" -> " YYYY-MM-DD"
                                "time" -> " HH:mm"
                                else -> ""
                            }) })
                    }
                    if (!valid) Text(when {
                        fields["amount"].isNullOrBlank() -> tr("请输入消费金额。","Enter the amount.")
                        fields["category"].isNullOrBlank() -> tr("请选择消费类别。","Choose the category.")
                        else -> tr("请检查金额、日期和时间。","Check the amount, date and time.")
                    })
                }
            }
        },
        confirmButton = {
            Button({ editor.submit(draft.id,fields) },Modifier.testTag("entry_next"),enabled=valid) {
                Text(if (duplicate == null) tr("下一步 · 审批","Review for approval") else tr("另一笔，重新审批","Separate purchase"))
            }
        },
        dismissButton = {
            TextButton(::cancel,Modifier.testTag("entry_cancel")) {
                Text(if (duplicate == null) tr("取消","Cancel") else tr("取消并核对账本","Cancel and check ledger"))
            }
        }
    )
}
