package com.paos.alarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.paos.alarm.R
import com.paos.alarm.ring.AlarmSoundPreview
import com.paos.alarm.ring.AlarmTones
import com.paos.locale.PaosMotion
import com.paos.locale.PaosSwap
import com.paos.locale.paosPress

@Composable
internal fun TonePicker(
    selected: String?,
    gradual: Boolean,
    onSelect: (String?) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    // Keep the two built-in choices usable while a slow media provider responds.
    val builtIn = remember(context) { AlarmTones.builtIns(context) }
    var tones by remember(context) { mutableStateOf(builtIn) }
    LaunchedEffect(context) { tones = AlarmTones.list(context) }
    val preview = remember(context) { AlarmSoundPreview(context) }
    val playing by preview.playing.collectAsStateWithLifecycle()
    var source by remember { mutableStateOf<String?>(null) }
    DisposableEffect(owner, preview) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) preview.stop()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            preview.close()
        }
    }
    Scaffold(topBar = {
        AlarmHeader(stringResource(R.string.alarm_tone), onBack) {
            TextButton(onBack, Modifier.paosPress().testTag("alarm_tone_done")) {
                Text(stringResource(R.string.alarm_done))
            }
        }
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().selectableGroup().testTag("alarm_tones"),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(tones, key = { _, tone -> tone.id ?: "system" }) { index, tone ->
                    val current = tone.id == selected
                    val audible = playing && source == tone.id
                    val colors = MaterialTheme.colorScheme
                    val container by PaosMotion.color(
                        if (current) colors.primaryContainer else colors.surfaceContainerLowest
                    )
                    Surface(shape = MaterialTheme.shapes.medium, color = container) {
                        Row(Modifier.fillMaxWidth().padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Row(
                                modifier = Modifier.weight(1f).paosPress()
                                    .selectable(current, role = Role.RadioButton) {
                                        if (source != tone.id) preview.stop()
                                        onSelect(tone.id)
                                    }
                                    .heightIn(min = 60.dp).padding(14.dp).testTag("alarm_tone_$index"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                RadioButton(selected = current, onClick = null)
                                Text(tone.title, style = MaterialTheme.typography.bodyLarge)
                            }
                            IconButton(
                                onClick = {
                                    if (audible) preview.stop() else {
                                        source = tone.id
                                        preview.play(tone.id, gradual)
                                    }
                                },
                                modifier = Modifier.paosPress().testTag("alarm_preview_$index")
                            ) {
                                PaosSwap(audible) { active ->
                                    Icon(
                                        if (active) Icons.Default.Stop else Icons.Default.PlayArrow,
                                        stringResource(
                                            if (active) R.string.alarm_stop_preview else R.string.alarm_preview,
                                            tone.title
                                        ),
                                        tint = colors.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
