package com.paos.alarm.ui

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.UserManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.Snooze
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.paos.alarm.AlarmApplication
import com.paos.alarm.R
import com.paos.alarm.data.RingEvent
import com.paos.alarm.ring.RingNotifications
import com.paos.alarm.ring.prepareAlarmWindow
import com.paos.locale.PaosDesign
import com.paos.locale.paosChange
import com.paos.locale.paosPress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

/** Direct Boot must never initialize the editor, its credential database or AppCompat locale storage. */
class RingActivity : ComponentActivity() {
    private var privateContent by mutableStateOf(false)
    private val lockObserver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            privateContent = intent.action == Intent.ACTION_USER_PRESENT && canShowLabel()
        }
    }

    private fun canShowLabel(): Boolean {
        val guard = getSystemService(KeyguardManager::class.java) ?: return false
        return getSystemService(UserManager::class.java)?.isUserUnlocked == true &&
            !guard.isKeyguardLocked && !guard.isDeviceLocked
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prepareAlarmWindow()
        enableEdgeToEdge()
        val engine = (application as AlarmApplication).engine
        setContent {
            PaosDesign {
                val queue by engine.ringing.collectAsStateWithLifecycle()
                val head = queue.firstOrNull()
                val scope = rememberCoroutineScope()
                // This guard spans queue changes so a second tap cannot dismiss the next alarm.
                var busy by remember { mutableStateOf(false) }
                var failed by remember(head?.token) { mutableStateOf(false) }
                if (head == null) {
                    LaunchedEffect(Unit) { if (engine.ringing.value.isEmpty()) finish() }
                } else {
                    RingScreen(head, privateContent, busy, failed) { action ->
                        if (!busy && engine.ringing.value.firstOrNull()?.token == head.token) {
                            busy = true
                            failed = false
                            scope.launch {
                                try {
                                    if (engine.finish(head.token, action)) {
                                        delay(700L)
                                    } else if (engine.ringing.value.firstOrNull()?.token == head.token) {
                                        failed = true
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    failed = true
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, lockObserver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onResume() {
        super.onResume()
        privateContent = canShowLabel()
    }

    override fun onPause() {
        privateContent = false
        super.onPause()
    }

    override fun onStop() {
        unregisterReceiver(lockObserver)
        super.onStop()
    }
}

@Composable
internal fun RingScreen(
    event: RingEvent,
    showLabel: Boolean,
    busy: Boolean,
    failed: Boolean,
    onAction: (String) -> Unit
) {
    val compact = LocalConfiguration.current.screenHeightDp < 520
    val label = event.label?.takeIf { showLabel && it.isNotBlank() } ?: stringResource(R.string.alarm_ringing)
    val hint = if (failed && !event.snoozeFailed) R.string.alarm_write_failed else RingNotifications.hint(event)
    val now = Instant.ofEpochMilli(currentMinute()).atZone(ZoneId.systemDefault()).toLocalTime()
    Surface(Modifier.fillMaxSize().testTag("alarm_ringing_screen")) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = if (compact) 8.dp else 24.dp)
                    .paosChange(event.token),
                verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Keep Dismiss on screen even in landscape and with enlarged text.
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!compact) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                            Icon(Icons.Default.Alarm, null, Modifier.padding(18.dp).size(40.dp))
                        }
                    }
                    Text(
                        text = label, modifier = Modifier.testTag("alarm_ring_title"),
                        style = MaterialTheme.typography.headlineSmall, maxLines = if (compact) 1 else 2,
                        overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center
                    )
                    AlarmTime(now, size = if (compact) 52 else 80)
                    Button(
                        onClick = { onAction("SNOOZE") }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 68.dp)
                            .paosPress(!busy).testTag("alarm_ring_snooze")
                    ) {
                        Icon(Icons.Default.Snooze, null)
                        Text(
                            stringResource(R.string.ring_snooze, event.snoozeMinutes),
                            modifier = Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center
                        )
                    }
                }
                if (hint != null) Text(
                    text = stringResource(hint), modifier = Modifier.testTag("alarm_ring_status"),
                    color = if (failed || event.snoozeFailed || event.audioState == "FAILED")
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
                OutlinedButton(
                    onClick = { onAction("DISMISS") }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .paosPress(!busy).testTag("alarm_ring_dismiss")
                ) {
                    Text(stringResource(R.string.alarm_dismiss), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}
