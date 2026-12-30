package com.paos.expense

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.room.withTransaction
import java.io.InputStream
import java.security.MessageDigest
import java.time.*
import kotlinx.coroutines.*
import kotlinx.serialization.*
import kotlinx.serialization.json.Json

@Serializable
data class LedgerFile(val format: Int, val currency: Money, val scale: Int, val zone: String,
                      val version: Long, val records: List<Expense>) {
    fun validate() {
        require(format == 1 && scale == currency.scale && version >= records.size && version < Long.MAX_VALUE)
        val tz = ZoneId.of(zone)
        val seen = hashSetOf<String>()
        records.forEach { r ->
            require(java.util.UUID.fromString(r.id).toString() == r.id && seen.add(r.id))
            require(r.minor > 0 && r.revision in 1..version && r.created in 0..r.updated &&
                r.title.length <= 100 && r.note.length <= 500)
            for (ts in listOf(r.created,r.updated,r.time)) require(Instant.ofEpochMilli(ts).atZone(tz).year in 1..9999)
        }
    }
}

@Serializable private data class Envelope(val ledger: LedgerFile, val sha256: String)
private val codec = Json { encodeDefaults = true }
private const val MAX_BYTES = 16 * 1024 * 1024
private fun LedgerFile.digest() = MessageDigest.getInstance("SHA-256")
    .digest(codec.encodeToString(this).encodeToByteArray()).joinToString("") { "%02x".format(it) }

internal fun LedgerFile.bytes(): ByteArray {
    validate()
    return codec.encodeToString(Envelope(this,digest())).encodeToByteArray().also { require(it.size <= MAX_BYTES) }
}

internal fun readFile(input: InputStream): LedgerFile {
    val bytes = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        require(bytes.size() + n <= MAX_BYTES)
        bytes.write(buffer,0,n)
    }
    val raw = bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    val envelope = codec.decodeFromString<Envelope>(raw)
    // Accept only the exact exported format, including all fields and no duplicate JSON keys.
    require(codec.encodeToString(envelope) == raw && envelope.sha256 == envelope.ledger.digest())
    return envelope.ledger.also { it.validate() }
}

@Composable internal fun BackupActions(db: ExpenseDatabase, book: Book?) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<LedgerFile?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var canRestore by remember { mutableStateOf(false) }
    val error = tr("操作失败。请检查文件、币种、时区或存储位置。","Check the file, currency, time zone or storage location.")
    val exported = tr("已导出明文备份","Plaintext backup exported")
    val restored = tr("账本已恢复","Ledger restored")
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = error }
            finally { busy = false }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) work {
            withContext(Dispatchers.IO) {
                val bytes = db.withTransaction { db.ledger().snapshot() }.bytes()
                checkNotNull(resolver.openOutputStream(uri,"wt")).use { it.write(bytes) }
            }
            message = exported
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work {
            val file = withContext(Dispatchers.IO) { checkNotNull(resolver.openInputStream(uri)).use(::readFile) }
            canRestore = db.ledger().empty() && (book == null || book.currency == file.currency && book.zone == file.zone)
            preview = file
        }
    }
    Column {
        Text(tr("明文 JSON 包含私人财务数据。请选择可信的本地位置。","Plaintext JSON contains private financial data. Choose trusted local storage."),
            style = MaterialTheme.typography.bodySmall)
        if (book != null) OutlinedButton({ save.launch("PAOS-Expense.json") },enabled = !busy) {
            Text(tr("导出账本","Export ledger"))
        }
        OutlinedButton({ open.launch(arrayOf("application/json","text/plain")) },enabled = !busy) {
            Text(tr("从备份恢复","Restore backup"))
        }
        if (busy) LinearProgressIndicator()
        if (message.isNotEmpty()) Text(message)
    }
    preview?.let { file ->
        AlertDialog(onDismissRequest = { preview = null }, title = { Text(tr("恢复预览","Restore preview")) },
            text = { Column {
                Text("${file.currency} · ${file.zone} · ${file.records.size} " + tr("笔","records"))
                if (!canRestore) Text(tr("仅支持空账本，已有币种和时区须一致。不会覆盖现有数据。",
                    "Only empty ledgers with matching currency and time zone can be restored. No data will be overwritten."))
            } }, confirmButton = {
                if (canRestore) Button({
                    preview = null
                    work { db.ledger().restore(file); message = restored }
                }) { Text(tr("确认恢复","Restore")) }
            }, dismissButton = { TextButton({ preview = null }) { Text(tr("取消","Cancel")) } })
    }
}
