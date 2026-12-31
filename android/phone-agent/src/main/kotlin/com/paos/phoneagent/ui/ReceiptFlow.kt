package com.paos.phoneagent.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.paos.agent.core.EntryReviewCancelled
import com.paos.agent.core.receipt.ReceiptDraft
import com.paos.expense.EntryIntent
import com.paos.expense.EntryReview
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.BuildConfig
import com.paos.transport.binder.ExpenseDraftContract as Contract
import com.paos.phoneagent.proactive.CoordinatedRunKind
import com.paos.phoneagent.proactive.RunAcquireResult
import com.paos.phoneagent.receipt.*
import com.paos.phoneagent.session.EntryBook
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

private sealed interface Stage {
    class Progress(val text: String) : Stage
    class Consent(val image: ReceiptImage, val vision: ReceiptVision) : Stage
    class Review(val image: ReceiptImage, val draft: ReceiptDraft, val book: EntryBook?, val manualAvailable: Boolean) : Stage
    class Result(val text: String) : Stage
    data object Approving : Stage
    data object Saving : Stage
}

/** One non-restorable foreground selection. No attachment, OCR or edit enters a chat turn. */
@Composable
internal fun ReceiptFlow(source: ReceiptSource, handOff: (android.content.Intent) -> Unit, close: () -> Unit) {
    val app = LocalContext.current.applicationContext as PhoneAgentApplication
    val zh = LocalConfiguration.current.locales[0].language == "zh"
    fun tr(c: String,e: String) = if (zh) c else e
    val session = app.sessionController
    val executor = app.secureToolExecutor
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val resumed = remember { AtomicBoolean(false) }
    val expired = remember { AtomicBoolean(false) }
    val permission = remember { CompletableDeferred<Unit>() }
    val decision = remember { CompletableDeferred<Pair<Map<String,String>,Boolean>>() }
    var manual by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf<Stage>(Stage.Progress(tr("正在读取票据","Opening receipt"))) }
    fun dismiss() {
        if (expired.compareAndSet(false,true)) close()
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            resumed.set(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            if (event == Lifecycle.Event.ON_STOP) dismiss()
        }
        lifecycle.addObserver(observer)
        onDispose {
            expired.set(true)
            lifecycle.removeObserver(observer)
        }
    }

    val unknown = tr("记账结果待核实。请在对话中核对原记录，勿重新提交。","Check the original entry in chat before trying again.")
    val changed = tr("图片、授权或账本已变化，请重新选择。","Image, access or ledger changed. Choose again.")
    val cancelled = tr("已取消，未新增消费。","Cancelled. No expense added.")
    suspend fun process(): String {
        val image = source.preview(app) ?: return tr("无法读取图片，请重新选择一张清晰的票据。","Cannot open image. Choose a clear receipt.")
        val vision = withContext(Dispatchers.IO) { ReceiptVision.prepare(app,image) }
            ?: return tr("请先在助手设置中配置支持图片的 HTTPS 模型，并允许前台云端请求。图片未上传。",
                "Configure a vision model over HTTPS and allow foreground cloud requests in settings. No image sent.")
        val job = currentCoroutineContext().job
        fun live() = job.isActive && resumed.get() && !expired.get()
        stage = Stage.Consent(image,vision)
        permission.await()
        stage = Stage.Progress(tr("正在识别票据","Reading receipt"))
        val draft = vision.recognizeOnce(::live)
            ?: return tr("未得到可核对的票据。请检查图片、模型和授权。未记账。",
                "No usable receipt. Check the image, model and access. No expense added.")
        check(live() && vision.current())
        val book = if (draft.status == "paid") session.entryEditor.book() else null
        val available = book == null && draft.status == "paid" && withContext(Dispatchers.IO) {
            Contract.available(app,BuildConfig.PAOS_CERT_SHA256)
        }
        stage = Stage.Review(image,draft,book,available)
        val (values, requestEntry) = decision.await()
        if (!live() || !vision.current() || !image.current(app)) return changed
        if (manual) {
            check(!requestEntry && book == null && draft.canReviewFor(values.getValue("currency")))
            val unavailable = tr("无法打开表单，请检查记账应用是否为最新版。未记账。",
                "Cannot open the form. Check that Expense is up to date. Nothing saved.")
            val target = withContext(Dispatchers.IO) {
                Contract.verified(app,Contract.PACKAGE,BuildConfig.PAOS_CERT_SHA256)
            } ?: return unavailable
            if (executor.hasUnresolvedWrite()) return unknown
            if (!live() || !vision.current() || !image.current(app) || !live()) return changed
            val id = app.manualDrafts.offer(target,values)
            try {
                handOff(checkNotNull(Contract.target(app,id)))
            } catch (_: Exception) {
                app.manualDrafts.discard(id)
                return unavailable
            }
            return tr("已交给记账应用核对。","Sent to Expense for review.")
        }
        if (!requestEntry) return tr("草稿已核对，未写入账本。","Draft reviewed. Nothing saved to the ledger.")
        if (executor.hasUnresolvedWrite()) return unknown
        if (book == null || !book.current()) return changed

        stage = Stage.Approving
        val recent = RecentReceipts(app,book,image.digest)
        val booking = ReceiptBooking(book,draft,source.ref,image.digest,values)
        val result = booking.submit(executor,session.autonomousOperationLedger,app.interactionCoordinator,
            recent.seen(),{ live() && vision.current() },{ image.current(app) }) { stage = Stage.Saving }
        if (result.isSuccess || result.outcomeUncertain) recent.remember()
        if (result.outcomeUncertain || executor.hasUnresolvedWrite()) return unknown
        if (result.blockedStatus == "USER_REJECTED") return tr("已拒绝记账，未新增消费。","Declined. No expense added.")
        if (!result.isSuccess) return tr("本次未记账。请检查图片、授权和账本状态。","Not recorded. Check the image, permissions and ledger.")
        // Only a validated, committed expense.create receipt reaches this point.
        val saved = EntryReview.fields(result.toolResult.output ?: return unknown)
        return tr("已记账 ","Recorded ") + saved["currency"] + " " + saved["amount"] + "\n" +
            EntryIntent.label(saved.getValue("category"),zh) + " · " + saved["date"] + " · PAOS Expense"
    }

    LaunchedEffect(source) {
        val lease = app.runCoordinator.tryAcquire(source.ref,CoordinatedRunKind.MANUAL_CHAT,
            tr("票据核对","Receipt review"),currentCoroutineContext().job)
        if (lease !is RunAcquireResult.Acquired) {
            stage = Stage.Result(tr("请先完成当前任务。","Finish the current task first."))
            return@LaunchedEffect
        }
        try {
            val reply = if (executor.hasUnresolvedWrite()) unknown else withTimeoutOrNull(10 * 60_000L) { process() }
                ?: if (executor.hasUnresolvedWrite()) unknown else tr("核对已过期，请重新选择。","Review expired. Choose again.")
            stage = Stage.Result(reply)
        } catch (e: CancellationException) {
            throw e
        } catch (_: EntryReviewCancelled) {
            stage = Stage.Result(cancelled)
        } catch (_: Exception) {
            stage = Stage.Result(if (executor.hasUnresolvedWrite()) unknown else changed)
        } finally {
            withContext(NonCancellable) { lease.lease.release() }
        }
    }

    val secure = DialogProperties(securePolicy=SecureFlagPolicy.SecureOn)
    when (val view = stage) {
        is Stage.Consent -> AlertDialog(
            properties=secure, onDismissRequest=::dismiss,
            title={ Text(tr("识别这张票据？","Read this receipt?")) },
            text={
                Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Image(view.image.preview.asImageBitmap(),null,Modifier.fillMaxWidth().heightIn(max=230.dp))
                    Text(view.vision.providerName + " · " + view.vision.modelId + "\n" + view.vision.endpointHost)
                    Text(tr("将发送这一张图片和识别要求。压缩图最长边 1920 像素，包含所有可见文字，请先确认没有不愿共享的个人信息。",
                        "Sends this one image and extraction instructions. The JPEG (up to 1920 px) includes all visible text. Check personal details first."))
                    Text(tr("只生成草稿，不会自动记账。","Creates a draft only. No automatic entry."))
                }
            },
            confirmButton={ Button({ permission.complete(Unit) },Modifier.testTag("receipt_allow_once")) {
                Text(tr("仅允许这一次","Allow once")) } },
            dismissButton={ TextButton(::dismiss) { Text(tr("取消","Cancel")) } }
        )
        is Stage.Review -> ReceiptReviewDialog(source.ref,view.image.preview,view.draft,
            view.book?.currency,view.book != null,::dismiss,{ fields, write -> decision.complete(fields.toMap() to write) },
            view.book?.zone?.id, onManual = if (!view.manualAvailable) null else { fields ->
                manual = true
                decision.complete(fields.toMap() to false)
            })
        is Stage.Progress -> AlertDialog(properties=secure,onDismissRequest=::dismiss,
            text={ Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(24.dp)); Text(view.text) } },
            confirmButton={ TextButton(::dismiss) { Text(tr("取消","Cancel")) } })
        is Stage.Result -> AlertDialog(properties=secure,onDismissRequest=::dismiss,text={ Text(view.text) },
            confirmButton={ TextButton(::dismiss) { Text(tr("完成","Done")) } })
        Stage.Approving, Stage.Saving -> {
            val approval by session.pendingApproval.collectAsState()
            val duplicate by session.entryEditor.pending.collectAsState()
            if (approval == null && duplicate == null) AlertDialog(
                properties=secure, onDismissRequest={}, confirmButton={},
                text={ Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Text(if (view == Stage.Saving) tr("已批准，正在核实记账结果","Approved. Verifying the entry…")
                        else tr("正在核对账本和图片","Checking ledger and image…"))
                } }
            )
        }
    }
}
