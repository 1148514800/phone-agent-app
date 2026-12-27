package com.paos.alarm.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.paos.alarm.AlarmApplication
import com.paos.alarm.R
import com.paos.alarm.data.AlarmFailure
import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmRepository
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.ring.AccessPage
import com.paos.alarm.ring.AlarmAccess
import com.paos.locale.PaosDesign
import com.paos.locale.paosPage
import com.paos.locale.paosPress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (getSystemService(UserManager::class.java)?.isUserUnlocked != true) {
            finish()
            return
        }
        enableEdgeToEdge()
        val app = application as AlarmApplication
        setContent {
            PaosDesign {
                val model = viewModel<AlarmUiModel> { AlarmUiModel(app.repository) }
                AlarmApp(model)
            }
        }
    }
}

private enum class Page { HOME, SETTINGS, EDIT, TONES }

/** The revision belongs to the snapshot opened by the user, even if another writer edits it. */
private class AlarmUiModel(private val repository: AlarmRepository) : ViewModel() {
    val records = repository.observe()
    var page by mutableStateOf(Page.HOME)
    var original by mutableStateOf<AlarmRecord?>(null)
    var draft by mutableStateOf(AlarmSpec(7, 0))
    var deletion by mutableStateOf<AlarmRecord?>(null)
    var error by mutableStateOf<Int?>(null)
    var busy by mutableStateOf(false)
        private set

    fun edit(record: AlarmRecord?) {
        if (busy) return
        original = record
        draft = record?.spec ?: AlarmSpec(7, 0)
        page = Page.EDIT
    }

    fun back() {
        if (busy) return
        page = if (page == Page.TONES) Page.EDIT else Page.HOME
    }

    fun save() {
        val base = original
        val spec = draft.copy(label = draft.label.trim())
        write {
            if (base == null) repository.create(spec)
            else repository.update(base.id, base.revision, spec)
        }
    }

    fun toggle(record: AlarmRecord, enabled: Boolean) = write(reactivating = record.takeIf { enabled }) {
        repository.setEnabled(record.id, record.revision, enabled)
    }

    fun remove(record: AlarmRecord) {
        deletion = null
        write { repository.delete(record.id, record.revision) }
    }

    private fun write(reactivating: AlarmRecord? = null, block: suspend () -> AlarmRecord) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                page = Page.HOME
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                val code = (failure as? AlarmFailure)?.code
                if (code == "PAST_TIME" && reactivating != null) {
                    // Keep the original date until the user explicitly changes or clears it.
                    original = reactivating
                    draft = reactivating.spec.copy(enabled = true)
                    page = Page.EDIT
                }
                error = when (code) {
                    "REVISION_CONFLICT", "NOT_FOUND" -> R.string.alarm_conflict
                    "RINGING" -> R.string.alarm_ringing_error
                    "PAST_TIME" -> R.string.alarm_past
                    "LIMIT_REACHED" -> R.string.alarm_limit
                    "INVALID_ARGUMENT" -> R.string.alarm_invalid
                    else -> R.string.alarm_write_failed
                }
            } finally {
                busy = false
            }
        }
    }

    suspend fun reconcile() {
        try {
            withContext(Dispatchers.IO) { repository.reconcile() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = R.string.alarm_reconcile_failed
        }
    }
}

@Composable
private fun AlarmApp(model: AlarmUiModel) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val records by model.records.collectAsStateWithLifecycle(initialValue = null)
    val ringing = (context.applicationContext as AlarmApplication).engine.ringing
    val queue by ringing.collectAsStateWithLifecycle()
    val head = queue.firstOrNull()?.token
    var presented by rememberSaveable { mutableStateOf<String?>(null) }
    fun openRinging() {
        if (head == null || ringing.value.firstOrNull()?.token != head) return
        presented = head
        runCatching { context.startActivity(Intent(context, RingActivity::class.java)) }
            .onFailure { model.error = R.string.alarm_controls_failed }
    }
    // Restore alarm controls only from a visible Activity, including when notifications
    // are blocked. Returning with Back must not immediately reopen the same instance.
    LaunchedEffect(owner, head) {
        if (head != null) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (presented != head) openRinging()
        }
    }
    var access by remember(context) { mutableStateOf(AlarmAccess.read(context)) }
    var requestedNotifications by rememberSaveable { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        access = AlarmAccess.read(context)
    }
    LaunchedEffect(owner, model) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            access = AlarmAccess.read(context)
            model.reconcile()
        }
    }

    val page = model.page
    BackHandler(page != Page.HOME || model.busy) { model.back() }
    val editScroll = if (page == Page.EDIT || page == Page.TONES) rememberScrollState() else null
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().paosPage(page.ordinal)) {
            when (page) {
                Page.HOME -> AlarmHome(
                    records = records,
                    access = access,
                    busy = model.busy,
                    onEdit = model::edit,
                    onToggle = model::toggle,
                    onDelete = { model.deletion = it },
                    onSettings = { if (!model.busy) model.page = Page.SETTINGS },
                    onOpenRinging = if (head == null) null else ::openRinging
                )
                Page.SETTINGS -> AlarmSettings(access, model::back) { target ->
                    if (target == AccessPage.NOTIFICATIONS && Build.VERSION.SDK_INT >= 33 &&
                        !requestedNotifications &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        requestedNotifications = true
                        request.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else if (!AlarmAccess.open(context, target)) {
                        model.error = R.string.alarm_settings_failed
                    }
                }
                Page.EDIT -> AlarmEditor(
                    draft = model.draft,
                    existing = model.original != null,
                    busy = model.busy,
                    onChange = { if (!model.busy) model.draft = it },
                    onChooseTone = { if (!model.busy) model.page = Page.TONES },
                    onBack = model::back,
                    onSave = model::save,
                    onDelete = { model.deletion = model.original },
                    scroll = checkNotNull(editScroll)
                )
                Page.TONES -> TonePicker(
                    selected = model.draft.ringtone,
                    gradual = model.draft.gradual,
                    onSelect = { model.draft = model.draft.copy(ringtone = it) },
                    onBack = model::back
                )
            }
        }
    }
    model.deletion?.let { record ->
        val time = alarmTimeText(LocalTime.of(record.spec.hour, record.spec.minute))
        AlertDialog(
            onDismissRequest = { model.deletion = null },
            title = { Text(stringResource(R.string.alarm_delete_confirm, time)) },
            text = if (record.spec.label.isBlank()) null else ({ Text(record.spec.label) }),
            confirmButton = {
                Button(
                    onClick = { model.remove(record) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.paosPress().testTag("alarm_delete_confirm")
                ) { Text(stringResource(R.string.alarm_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { model.deletion = null }) { Text(stringResource(R.string.alarm_cancel)) }
            }
        )
    }
    model.error?.let { message ->
        AlertDialog(
            onDismissRequest = { model.error = null },
            title = { Text(stringResource(message), Modifier.testTag("alarm_error")) },
            confirmButton = {
                TextButton(onClick = { model.error = null }) { Text(stringResource(R.string.alarm_ok)) }
            }
        )
    }
}
