package com.paos.camera.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.camera.R
import com.paos.camera.control.ActiveLensBounds
import com.paos.camera.control.CameraControlState
import com.paos.camera.control.ControlVerificationSnapshot
import com.paos.camera.control.ParamControlMode
import com.paos.camera.control.ParamVerificationStatus
import com.paos.camera.control.RequestSubmissionState
import com.paos.camera.control.ResolvedCameraRequestParams
import com.paos.camera.control.WhiteBalancePreset
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.locale.PaosMotion
import com.paos.locale.PaosSwap
import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import com.paos.locale.paosPress
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class ProParamTab {
    SHUTTER,
    ISO,
    FOCUS,
    WB,
    EV
}

/**
 * Compact, professional Pro Mode control panel supporting Shutter, ISO, Focus, White Balance,
 * and EV compensation with per-parameter Auto, Lock, real target-vs-actual verification readout,
 * and one-tap All Auto reset.
 */
@Composable
fun ProControlPanel(
    controlState: CameraControlState,
    resolvedParams: ResolvedCameraRequestParams?,
    verification: ControlVerificationSnapshot?,
    onShutterNsChange: (Long) -> Unit,
    onShutterAuto: () -> Unit,
    onToggleShutterLock: () -> Unit,
    onIsoChange: (Int) -> Unit,
    onIsoAuto: () -> Unit,
    onToggleIsoLock: () -> Unit,
    onEvChange: (Int) -> Unit,
    onToggleAeLock: () -> Unit,
    onFocusDistanceChange: (Float) -> Unit,
    onFocusAuto: () -> Unit,
    onToggleFocusLock: () -> Unit,
    onWbPresetSelect: (WhiteBalancePreset) -> Unit,
    onWbApproxKelvinChange: (Int) -> Unit,
    onWbAuto: () -> Unit,
    onToggleWbLock: () -> Unit,
    onResetAllAuto: () -> Unit
) {
    var activeTab by rememberSaveable { mutableStateOf(ProParamTab.SHUTTER) }
    val bounds = controlState.activeBounds

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .paosEnter()
            .testTag("panel_pro_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Request failure / Long exposure / digital gain live warning pills
        if (verification?.submissionState == RequestSubmissionState.FAILED && !verification.submissionError.isNullOrBlank()) {
            WarningStrip(text = verification.submissionError)
        }
        if (resolvedParams?.longExposurePreviewWarning == true) {
            WarningStrip(text = stringResource(R.string.pro_long_exposure_warning))
        }
        if (resolvedParams?.digitalGainWarning == true) {
            WarningStrip(text = stringResource(R.string.pro_digital_gain_warning))
        }

        // Switch tabs without retaining the previous slider. Live readouts and drag values stay immediate.
        Surface(
            color = Color(0xCC121417),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .paosChange(activeTab)
                .testTag("drawer_pro_param_${activeTab.name}")
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                when (activeTab) {
                    ProParamTab.SHUTTER -> ShutterControls(
                        controlState = controlState,
                        bounds = bounds,
                        resolvedParams = resolvedParams,
                        verification = verification,
                        onShutterNsChange = onShutterNsChange,
                        onShutterAuto = onShutterAuto,
                        onToggleShutterLock = onToggleShutterLock
                    )
                    ProParamTab.ISO -> IsoControls(
                        controlState = controlState,
                        bounds = bounds,
                        verification = verification,
                        onIsoChange = onIsoChange,
                        onIsoAuto = onIsoAuto,
                        onToggleIsoLock = onToggleIsoLock
                    )
                    ProParamTab.FOCUS -> FocusControls(
                        controlState = controlState,
                        bounds = bounds,
                        verification = verification,
                        onFocusDistanceChange = onFocusDistanceChange,
                        onFocusAuto = onFocusAuto,
                        onToggleFocusLock = onToggleFocusLock
                    )
                    ProParamTab.WB -> WhiteBalanceControls(
                        controlState = controlState,
                        bounds = bounds,
                        verification = verification,
                        onWbPresetSelect = onWbPresetSelect,
                        onWbApproxKelvinChange = onWbApproxKelvinChange,
                        onWbAuto = onWbAuto,
                        onToggleWbLock = onToggleWbLock
                    )
                    ProParamTab.EV -> EvControls(
                        controlState = controlState,
                        bounds = bounds,
                        verification = verification,
                        onEvChange = onEvChange,
                        onToggleAeLock = onToggleAeLock
                    )
                }
            }
        }

        // Parameter tab strip + One-tap All Auto button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ParamTabChip(
                selected = activeTab == ProParamTab.SHUTTER,
                label = buildParamChipLabel(
                    title = stringResource(R.string.pro_param_shutter),
                    mode = controlState.exposure.shutterMode,
                    value = verification?.shutter?.actualDisplay
                ),
                onClick = { activeTab = ProParamTab.SHUTTER },
                tag = "tab_pro_shutter"
            )
            ParamTabChip(
                selected = activeTab == ProParamTab.ISO,
                label = buildParamChipLabel(
                    title = stringResource(R.string.pro_param_iso),
                    mode = controlState.exposure.isoMode,
                    value = verification?.iso?.actualDisplay
                ),
                onClick = { activeTab = ProParamTab.ISO },
                tag = "tab_pro_iso"
            )
            ParamTabChip(
                selected = activeTab == ProParamTab.FOCUS,
                label = buildParamChipLabel(
                    title = stringResource(R.string.pro_param_focus),
                    mode = controlState.focus.mode,
                    value = verification?.focus?.actualDisplay
                ),
                onClick = { activeTab = ProParamTab.FOCUS },
                tag = "tab_pro_focus"
            )
            ParamTabChip(
                selected = activeTab == ProParamTab.WB,
                label = buildParamChipLabel(
                    title = stringResource(R.string.pro_param_wb),
                    mode = controlState.whiteBalance.mode,
                    value = if (controlState.whiteBalance.mode == ParamControlMode.MANUAL && controlState.whiteBalance.targetApproximateKelvin != null) {
                        "~${controlState.whiteBalance.targetApproximateKelvin}K"
                    } else if (controlState.whiteBalance.preset != WhiteBalancePreset.AUTO) {
                        controlState.whiteBalance.preset.name.take(4)
                    } else {
                        null
                    }
                ),
                onClick = { activeTab = ProParamTab.WB },
                tag = "tab_pro_wb"
            )
            ParamTabChip(
                selected = activeTab == ProParamTab.EV,
                label = "${stringResource(R.string.pro_param_ev)} ${if (controlState.exposure.evCompensationSteps == 0) "0" else "%+d".format(controlState.exposure.evCompensationSteps)}",
                onClick = { activeTab = ProParamTab.EV },
                tag = "tab_pro_ev"
            )
            FilterChip(
                selected = false,
                onClick = onResetAllAuto,
                leadingIcon = {
                    Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                },
                label = {
                    Text(stringResource(R.string.pro_reset_all_auto), style = MaterialTheme.typography.labelSmall)
                },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = Color(0x33FFCA28),
                    labelColor = Color(0xFFFFE082),
                    iconColor = Color(0xFFFFE082)
                ),
                modifier = Modifier.paosPress().testTag("btn_pro_reset_all")
            )
        }
    }
}

@Composable
private fun ShutterControls(
    controlState: CameraControlState,
    bounds: ActiveLensBounds?,
    resolvedParams: ResolvedCameraRequestParams?,
    verification: ControlVerificationSnapshot?,
    onShutterNsChange: (Long) -> Unit,
    onShutterAuto: () -> Unit,
    onToggleShutterLock: () -> Unit
) {
    val expRange = bounds?.exposureTimeRangeNs
    val supported = bounds?.supportsManualShutter == true && expRange != null

    ParamHeaderRow(
        title = stringResource(R.string.pro_param_shutter),
        mode = controlState.exposure.shutterMode,
        supported = supported,
        onAuto = onShutterAuto,
        onToggleLock = onToggleShutterLock,
        autoTag = "btn_shutter_auto",
        lockTag = "btn_shutter_lock"
    )

    verification?.shutter?.let { fb ->
        Text(
            text = stringResource(R.string.pro_target_actual, fb.targetDisplay, fb.actualDisplay, verificationStatusLabel(fb.status)),
            color = Color(0xFFB0BEC5),
            style = MaterialTheme.typography.labelSmall
        )
    }
    resolvedParams?.let {
        Text(
            text = stringResource(R.string.pro_linkage_badge, it.exposureLinkageMode),
            color = Color(0xFF81D4FA),
            style = MaterialTheme.typography.labelSmall
        )
    }

    if (!supported) {
        Text(stringResource(R.string.pro_unsupported_on_lens), color = Color(0xFFEF9A9A), style = MaterialTheme.typography.bodySmall)
        return
    }

    // Logarithmic slider across [expRange.min .. expRange.max] for natural photographic shutter stops
    val minLn = ln(expRange.min.coerceAtLeast(1L).toDouble())
    val maxLn = ln(expRange.max.coerceAtLeast(expRange.min + 1L).toDouble())
    val curNs = (controlState.exposure.targetShutterNs ?: 10_000_000L).coerceIn(expRange.min, expRange.max)
    val frac = ((ln(curNs.toDouble()) - minLn) / (maxLn - minLn).coerceAtLeast(1e-6)).toFloat().coerceIn(0f, 1f)

    Slider(
        value = frac,
        onValueChange = { v ->
            val targetNs = exp(minLn + v.toDouble() * (maxLn - minLn)).roundToLong().coerceIn(expRange.min, expRange.max)
            onShutterNsChange(targetNs)
        },
        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color(0xFF4FC3F7)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("slider_pro_shutter")
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(CameraCapabilityEvaluator.formatExposureDuration(expRange.min).substringBefore(" "), color = Color.Gray, style = MaterialTheme.typography.labelSmall)
        Text(CameraCapabilityEvaluator.formatExposureDuration(curNs).substringBefore(" "), color = Color.White, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelSmall)
        Text(CameraCapabilityEvaluator.formatExposureDuration(expRange.max).substringBefore(" "), color = Color.Gray, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun IsoControls(
    controlState: CameraControlState,
    bounds: ActiveLensBounds?,
    verification: ControlVerificationSnapshot?,
    onIsoChange: (Int) -> Unit,
    onIsoAuto: () -> Unit,
    onToggleIsoLock: () -> Unit
) {
    val isoRange = bounds?.isoSensitivityRange
    val supported = bounds?.supportsManualIso == true && isoRange != null

    ParamHeaderRow(
        title = stringResource(R.string.pro_param_iso),
        mode = controlState.exposure.isoMode,
        supported = supported,
        onAuto = onIsoAuto,
        onToggleLock = onToggleIsoLock,
        autoTag = "btn_iso_auto",
        lockTag = "btn_iso_lock"
    )

    verification?.iso?.let { fb ->
        Text(
            text = stringResource(R.string.pro_target_actual, fb.targetDisplay, fb.actualDisplay, verificationStatusLabel(fb.status)),
            color = Color(0xFFB0BEC5),
            style = MaterialTheme.typography.labelSmall
        )
    }

    if (!supported) {
        Text(stringResource(R.string.pro_unsupported_on_lens), color = Color(0xFFEF9A9A), style = MaterialTheme.typography.bodySmall)
        return
    }

    val minLn = ln(isoRange.min.coerceAtLeast(1).toDouble())
    val maxLn = ln(isoRange.max.coerceAtLeast(isoRange.min + 1).toDouble())
    val curIso = (controlState.exposure.targetIso ?: 200).coerceIn(isoRange.min, isoRange.max)
    val frac = ((ln(curIso.toDouble()) - minLn) / (maxLn - minLn).coerceAtLeast(1e-6)).toFloat().coerceIn(0f, 1f)

    Slider(
        value = frac,
        onValueChange = { v ->
            val targetIso = exp(minLn + v.toDouble() * (maxLn - minLn)).roundToInt().coerceIn(isoRange.min, isoRange.max)
            onIsoChange(targetIso)
        },
        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color(0xFF4FC3F7)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("slider_pro_iso")
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("ISO ${isoRange.min}", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
        Text("ISO $curIso", color = Color.White, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelSmall)
        Text("ISO ${isoRange.max}", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun FocusControls(
    controlState: CameraControlState,
    bounds: ActiveLensBounds?,
    verification: ControlVerificationSnapshot?,
    onFocusDistanceChange: (Float) -> Unit,
    onFocusAuto: () -> Unit,
    onToggleFocusLock: () -> Unit
) {
    val supported = bounds?.supportsManualFocus == true && (bounds.minimumFocusDistanceDiopters > 0f)

    ParamHeaderRow(
        title = stringResource(R.string.pro_param_focus),
        mode = controlState.focus.mode,
        supported = supported,
        onAuto = onFocusAuto,
        onToggleLock = onToggleFocusLock,
        autoTag = "btn_focus_auto",
        lockTag = "btn_focus_lock"
    )

    if (!supported) {
        Text(
            text = stringResource(R.string.pro_fixed_focus_hint),
            color = Color(0xFFEF9A9A),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("text_fixed_focus_disabled")
        )
        return
    }

    verification?.focus?.let { fb ->
        Text(
            text = stringResource(R.string.pro_target_actual, fb.targetDisplay, fb.actualDisplay, verificationStatusLabel(fb.status)),
            color = Color(0xFFB0BEC5),
            style = MaterialTheme.typography.labelSmall
        )
    }
    Text(
        text = stringResource(R.string.pro_focus_calibration_note, bounds.focusDistanceCalibration),
        color = Color(0xFF90A4AE),
        style = MaterialTheme.typography.labelSmall
    )

    val maxDiopters = bounds.minimumFocusDistanceDiopters
    val curD = (controlState.focus.targetFocusDistanceDiopters ?: 0f).coerceIn(0f, maxDiopters)
    Slider(
        value = curD,
        onValueChange = { onFocusDistanceChange(it.coerceIn(0f, maxDiopters)) },
        valueRange = 0f..maxDiopters,
        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color(0xFF4FC3F7)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("slider_pro_focus")
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("∞ (0.0 D)", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
        Text(String.format(java.util.Locale.US, "%.2f D", curD), color = Color.White, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelSmall)
        Text(String.format(java.util.Locale.US, "%.1f D (Macro)", maxDiopters), color = Color.Gray, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun WhiteBalanceControls(
    controlState: CameraControlState,
    bounds: ActiveLensBounds?,
    verification: ControlVerificationSnapshot?,
    onWbPresetSelect: (WhiteBalancePreset) -> Unit,
    onWbApproxKelvinChange: (Int) -> Unit,
    onWbAuto: () -> Unit,
    onToggleWbLock: () -> Unit
) {
    val supportedManual = bounds?.supportsManualWhiteBalance == true
    val supportedLock = bounds?.supportsAwbLock == true || supportedManual

    ParamHeaderRow(
        title = stringResource(R.string.pro_param_wb),
        mode = controlState.whiteBalance.mode,
        supported = supportedLock,
        onAuto = onWbAuto,
        onToggleLock = onToggleWbLock,
        autoTag = "btn_wb_auto",
        lockTag = "btn_wb_lock"
    )

    verification?.whiteBalance?.let { fb ->
        Text(
            text = stringResource(R.string.pro_target_actual, fb.targetDisplay, fb.actualDisplay, verificationStatusLabel(fb.status)),
            color = Color(0xFFB0BEC5),
            style = MaterialTheme.typography.labelSmall
        )
    }

    // Device-supported AWB preset chips
    val presets = bounds?.supportedAwbPresets ?: listOf(WhiteBalancePreset.AUTO)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        presets.forEach { preset ->
            val selected = controlState.whiteBalance.mode == ParamControlMode.AUTO && controlState.whiteBalance.preset == preset
            FilterChip(
                selected = selected,
                onClick = { onWbPresetSelect(preset) },
                label = { Text(wbPresetLabel(preset), style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.paosPress().testTag("chip_wb_${preset.name}")
            )
        }
    }

    if (supportedManual) {
        val curK = (controlState.whiteBalance.targetApproximateKelvin ?: 5500).coerceIn(2500, 8500)
        Text(
            text = stringResource(R.string.pro_wb_approx_kelvin_hint, curK),
            color = Color(0xFFFFCC80),
            style = MaterialTheme.typography.labelSmall
        )
        Slider(
            value = curK.toFloat(),
            onValueChange = { onWbApproxKelvinChange((it / 100f).roundToInt() * 100) },
            valueRange = 2500f..8500f,
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color(0xFFFFB74D)),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("slider_pro_wb_kelvin")
        )
    } else {
        Text(stringResource(R.string.pro_unsupported_on_lens), color = Color(0xFFEF9A9A), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun EvControls(
    controlState: CameraControlState,
    bounds: ActiveLensBounds?,
    verification: ControlVerificationSnapshot?,
    onEvChange: (Int) -> Unit,
    onToggleAeLock: () -> Unit
) {
    val evRange = bounds?.aeCompensationRange
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.pro_param_ev),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold
        )
        if (bounds?.supportsAeLock == true) {
            FilterChip(
                selected = controlState.exposure.aeLocked,
                onClick = onToggleAeLock,
                leadingIcon = { LockIndicator(controlState.exposure.aeLocked) },
                label = { Text(stringResource(R.string.pro_ae_lock), style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.paosPress().testTag("btn_ae_lock")
            )
        }
    }

    verification?.evCompensation?.let { fb ->
        Text(
            text = stringResource(R.string.pro_target_actual, fb.targetDisplay, fb.actualDisplay, verificationStatusLabel(fb.status)),
            color = Color(0xFFB0BEC5),
            style = MaterialTheme.typography.labelSmall
        )
    }

    if (evRange == null) {
        Text(stringResource(R.string.pro_unsupported_on_lens), color = Color(0xFFEF9A9A), style = MaterialTheme.typography.bodySmall)
        return
    }
    val curEv = controlState.exposure.evCompensationSteps.coerceIn(evRange.min, evRange.max)
    val stepStops = bounds.aeCompensationStep?.let { if (it.denominator > 0) it.numerator.toFloat() / it.denominator else 0.167f } ?: 0.167f
    Slider(
        value = curEv.toFloat(),
        onValueChange = { onEvChange(it.roundToInt()) },
        valueRange = evRange.min.toFloat()..evRange.max.toFloat(),
        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color(0xFF4FC3F7)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("slider_pro_ev")
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("${evRange.min}", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
        Text(
            String.format(java.util.Locale.US, "%+.1f EV (%+d)", curEv * stepStops, curEv),
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.labelSmall
        )
        Text("+${evRange.max}", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun LockIndicator(locked: Boolean) {
    PaosSwap(locked) { isLocked ->
        Icon(
            imageVector = if (isLocked) Icons.Default.Lock else Icons.Default.LockOpen,
            contentDescription = null,
            modifier = Modifier.size(14.dp)
        )
    }
}

@Composable
private fun ParamHeaderRow(
    title: String,
    mode: ParamControlMode,
    supported: Boolean,
    onAuto: () -> Unit,
    onToggleLock: () -> Unit,
    autoTag: String,
    lockTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = title, color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = mode == ParamControlMode.AUTO,
                onClick = onAuto,
                label = { Text(stringResource(R.string.pro_auto), style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.paosPress().testTag(autoTag)
            )
            if (supported) {
                FilterChip(
                    selected = mode == ParamControlMode.LOCKED,
                    onClick = onToggleLock,
                    leadingIcon = { LockIndicator(mode == ParamControlMode.LOCKED) },
                    label = {
                        Text(
                            text = stringResource(if (mode == ParamControlMode.LOCKED) R.string.pro_locked else R.string.pro_lock),
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    modifier = Modifier.paosPress().testTag(lockTag)
                )
            }
        }
    }
}

@Composable
private fun ParamTabChip(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
    tag: String
) {
    val background by PaosMotion.color(if (selected) Color(0xFF0288D1) else Color.White.copy(alpha = 0.10f))
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(text = label, style = MaterialTheme.typography.labelSmall, maxLines = 1) },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = background,
            labelColor = Color.White,
            selectedContainerColor = background,
            selectedLabelColor = Color.White
        ),
        modifier = Modifier.paosPress().testTag(tag)
    )
}

@Composable
private fun WarningStrip(text: String) {
    Surface(
        color = Color(0xCC6D4C00),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = text,
            color = Color(0xFFFFECB3),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

private fun buildParamChipLabel(title: String, mode: ParamControlMode, value: String?): String {
    val prefix = when (mode) {
        ParamControlMode.LOCKED -> "🔒 "
        ParamControlMode.MANUAL -> "• "
        ParamControlMode.AUTO -> ""
    }
    val tail = value?.takeIf { it.isNotBlank() && it != "--" }?.let { " $it" }.orEmpty()
    return "$prefix$title$tail"
}

@Composable
internal fun wbPresetLabel(preset: WhiteBalancePreset): String = when (preset) {
    WhiteBalancePreset.AUTO -> stringResource(R.string.wb_preset_auto)
    WhiteBalancePreset.DAYLIGHT -> stringResource(R.string.wb_preset_daylight)
    WhiteBalancePreset.CLOUDY_DAYLIGHT -> stringResource(R.string.wb_preset_cloudy)
    WhiteBalancePreset.SHADE -> stringResource(R.string.wb_preset_shade)
    WhiteBalancePreset.INCANDESCENT -> stringResource(R.string.wb_preset_incandescent)
    WhiteBalancePreset.FLUORESCENT -> stringResource(R.string.wb_preset_fluorescent)
    WhiteBalancePreset.WARM_FLUORESCENT -> stringResource(R.string.wb_preset_warm_fluorescent)
    WhiteBalancePreset.TWILIGHT -> stringResource(R.string.wb_preset_twilight)
}

@Composable
internal fun verificationStatusLabel(status: ParamVerificationStatus): String = when (status) {
    ParamVerificationStatus.APPLIED -> stringResource(R.string.ver_status_applied)
    ParamVerificationStatus.CLAMPED -> stringResource(R.string.ver_status_clamped)
    ParamVerificationStatus.UNVERIFIED -> stringResource(R.string.ver_status_unverified)
    ParamVerificationStatus.IGNORED_OR_MISMATCH -> stringResource(R.string.ver_status_mismatch)
    ParamVerificationStatus.UNSUPPORTED -> stringResource(R.string.ver_status_unsupported)
    ParamVerificationStatus.AUTO_MANAGED -> stringResource(R.string.ver_status_auto)
}
