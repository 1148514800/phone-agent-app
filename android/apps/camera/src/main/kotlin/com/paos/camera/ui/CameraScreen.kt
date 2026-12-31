package com.paos.camera.ui

import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.LocalConfiguration
import android.graphics.BitmapFactory
import android.net.Uri
import com.paos.camera.ai.VisionGoal
import kotlinx.serialization.json.*
import androidx.compose.foundation.layout.heightIn
import android.view.Surface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import com.paos.camera.BuildConfig
import com.paos.transport.binder.ReceiptImageContract
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.paos.camera.R
import com.paos.camera.ai.AiAnalysisState
import com.paos.camera.ai.AiAnalysisStatus
import com.paos.camera.capture.CameraPreviewState
import com.paos.camera.capture.CameraUiState
import com.paos.camera.control.CameraCoordinateMapper
import com.paos.camera.control.ControlVerificationSnapshot
import com.paos.camera.control.LensSwitchActualMode
import com.paos.camera.control.ShootingMode
import com.paos.camera.control.WhiteBalancePreset
import com.paos.camera.model.CaptureMetadataStatus
import com.paos.camera.model.CapturedPhotoInfo
import com.paos.camera.model.InferredLensRole
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.locale.PaosMotion
import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import com.paos.locale.paosPress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private enum class AiPanel { DETAILS, CONTROLS }

@Composable
fun CameraScreen(
    uiState: CameraUiState,
    displayRotation: Int,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onSurfaceAvailable: (android.graphics.SurfaceTexture) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onSelectCamera: (String) -> Unit,
    onSelectLensTarget: (String) -> Unit,
    onFlipCamera: () -> Unit,
    onCapture: () -> Unit,
    onRetry: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenAiSettings: () -> Unit = {},
    onOpenLanguagePicker: () -> Unit,
    onClearBanner: () -> Unit,
    onAiIntentChange: (String) -> Unit = {},
    onVisionMode: (VisionGoal?) -> Unit = {},
    onReturnToAssistant: () -> Unit = {},
    onStartAiAnalysis: () -> Unit = {},
    onCancelAiAnalysis: () -> Unit = {},
    onCancelTask: () -> Unit = {},
    onTakeTask: () -> Unit = {},
    onUndoAi: () -> Unit = {},
    onConfirmApplyStaleAi: () -> Unit = {},
    onDismissAiStatus: () -> Unit = {},
    onSetShootingMode: (ShootingMode) -> Unit = {},
    onTapToFocus: (Float, Float) -> Unit = { _, _ -> },
    onShutterNsChange: (Long) -> Unit = {},
    onShutterAuto: () -> Unit = {},
    onToggleShutterLock: () -> Unit = {},
    onIsoChange: (Int) -> Unit = {},
    onIsoAuto: () -> Unit = {},
    onToggleIsoLock: () -> Unit = {},
    onEvChange: (Int) -> Unit = {},
    onToggleAeLock: () -> Unit = {},
    onFocusDistanceChange: (Float) -> Unit = {},
    onFocusAuto: () -> Unit = {},
    onToggleFocusLock: () -> Unit = {},
    onWbPresetSelect: (WhiteBalancePreset) -> Unit = {},
    onWbApproxKelvinChange: (Int) -> Unit = {},
    onWbAuto: () -> Unit = {},
    onToggleWbLock: () -> Unit = {},
    onResetAllAuto: () -> Unit = {}
) {
    // A still completing in the background must not swap the image under a pending handoff.
    var showCaptureDetail by remember(uiState.lastCapturedPhoto?.uriString) { mutableStateOf(false) }
    var viewfinderSize by remember { mutableStateOf(IntSize.Zero) }
    var focusReticleOffset by remember { mutableStateOf<Offset?>(null) }

    // Auto-clear transient capture toast banners after 3.5s
    LaunchedEffect(uiState.lastStatusBanner) {
        if (uiState.lastStatusBanner != null) {
            delay(3_500L)
            onClearBanner()
        }
    }

    // Auto-fade tap-to-focus reticle after 1.5s
    LaunchedEffect(focusReticleOffset) {
        if (focusReticleOffset != null) {
            delay(1_500L)
            focusReticleOffset = null
        }
    }

    val selectedCamera = uiState.selectedCamera
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val ai = uiState.aiAnalysis
    val resultVisible = ai.status == AiAnalysisStatus.APPLIED || ai.status == AiAnalysisStatus.PARTIAL
    val localRequest = uiState.command?.analysis == false
    var panel by remember(ai.analysisId, resultVisible, uiState.command?.commandId) { mutableStateOf<AiPanel?>(null) }
    val hideControls = uiState.vision != null || ((resultVisible || localRequest) && panel != AiPanel.CONTROLS) || ai.status == AiAnalysisStatus.SUBMITTED
    val safeBars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    fun togglePanel(next: AiPanel) {
        focusManager.clearFocus()
        panel = next.takeUnless { it == panel }
    }
    BackHandler(enabled = panel != null && !typing) { panel = null }
    val view = LocalView.current
    var wasPending by remember { mutableStateOf(false) }
    LaunchedEffect(ai.status) {
        if (wasPending && (ai.status == AiAnalysisStatus.APPLIED || ai.status == AiAnalysisStatus.PARTIAL || ai.waitingForFraming)) {
            view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        }
        wasPending = ai.isInFlight
    }
    val hasFrontAndRear = remember(uiState.availableCameras) {
        val facings = uiState.availableCameras.map { it.lensFacing }.toSet()
        "BACK" in facings && "FRONT" in facings
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("screen_camera")
    ) {
        // 1. Live viewfinder surface with Tap-to-Focus gesture layer
        if (uiState.hasCameraPermission && uiState.previewState != CameraPreviewState.NO_CAMERA) {
            val size = uiState.activePreviewSize
            // Keep the full buffer between the two toolbars. Touch coordinates use this same rectangle.
            val frame = if (resultVisible && size != null && size.height > 0 && size.width > 0) {
                val landscape = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
                val aspect = size.width.toFloat() / size.height
                Modifier.fillMaxSize().windowInsetsPadding(safeBars)
                    .padding(top = 48.dp, bottom = 94.dp).wrapContentSize()
                    .aspectRatio(if (landscape) aspect else 1f / aspect)
            } else Modifier.fillMaxSize()
            Box(
                modifier = frame
                    .onSizeChanged { viewfinderSize = it }
                    .pointerInput(
                        uiState.controlState.activeBounds?.supportsTapToFocus,
                        viewfinderSize,
                        uiState.activePreviewSize,
                        selectedCamera?.sensorOrientation,
                        displayRotation
                    ) {
                        detectTapGestures { offset ->
                            if (viewfinderSize.width > 0 && viewfinderSize.height > 0 &&
                                uiState.controlState.activeBounds?.supportsTapToFocus == true
                            ) {
                                focusReticleOffset = offset
                                val rotDeg = when (displayRotation) {
                                    Surface.ROTATION_90 -> 90
                                    Surface.ROTATION_180 -> 180
                                    Surface.ROTATION_270 -> 270
                                    else -> 0
                                }
                                val bufferPt = CameraCoordinateMapper.viewfinderTouchToBufferNormalized(
                                    viewX = offset.x,
                                    viewY = offset.y,
                                    viewWidth = viewfinderSize.width,
                                    viewHeight = viewfinderSize.height,
                                    previewSize = uiState.activePreviewSize,
                                    sensorOrientation = selectedCamera?.sensorOrientation ?: 90,
                                    displayRotationDegrees = rotDeg
                                )
                                onTapToFocus(bufferPt.x, bufferPt.y)
                            }
                        }
                    }
            ) {
                CameraPreviewTextureView(
                    previewSize = uiState.activePreviewSize,
                    displayRotation = displayRotation,
                    onSurfaceAvailable = onSurfaceAvailable,
                    onSurfaceDestroyed = onSurfaceDestroyed,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("camera_preview_surface")
                )

                // Tap-to-focus reticle indicator
                focusReticleOffset?.let { pos ->
                    val halfPx = with(LocalDensity.current) { 30.dp.toPx() }
                    Box(
                        modifier = Modifier
                            .offset {
                                IntOffset(
                                    (pos.x - halfPx).roundToInt(),
                                    (pos.y - halfPx).roundToInt()
                                )
                            }
                            .size(60.dp)
                            .border(2.dp, Color(0xFFFFD54F), RoundedCornerShape(8.dp))
                            .testTag("focus_reticle")
                    )
                }

                // AI-identified subject focus region indicator (normalized box)
                if (panel == AiPanel.DETAILS) uiState.controlState.focus.subjectBox?.let { box ->
                    if (viewfinderSize.width > 0 && viewfinderSize.height > 0) {
                        val density = LocalDensity.current
                        val leftPx = (box.left * viewfinderSize.width).roundToInt()
                        val topPx = (box.top * viewfinderSize.height).roundToInt()
                        val wDp = with(density) { ((box.right - box.left) * viewfinderSize.width).coerceAtLeast(36f).toDp() }
                        val hDp = with(density) { ((box.bottom - box.top) * viewfinderSize.height).coerceAtLeast(36f).toDp() }
                        Box(
                            modifier = Modifier
                                .offset { IntOffset(leftPx, topPx) }
                                .size(wDp, hDp)
                                .border(2.dp, Color(0xFF4FC3F7), RoundedCornerShape(8.dp))
                                .testTag("ai_subject_box_overlay")
                        )
                    }
                }
            }
        }

        // 2. Center status overlays (Permission / Scanning / Opening / No Camera / Error)
        when (uiState.previewState) {
            CameraPreviewState.PERMISSION_REQUIRED -> {
                PermissionOverlayCard(
                    deniedOnce = uiState.permissionDeniedOnce,
                    onRequestPermission = onRequestPermission,
                    onOpenSettings = onOpenAppSettings,
                    onOpenDiagnostics = onOpenDiagnostics
                )
            }
            CameraPreviewState.SCANNING -> {
                LoadingOverlay(text = stringResource(R.string.status_scanning_cameras))
            }
            CameraPreviewState.OPENING -> {
                LoadingOverlay(text = stringResource(R.string.status_opening_camera))
            }
            CameraPreviewState.NO_CAMERA -> {
                ErrorOverlayCard(
                    title = stringResource(R.string.status_no_camera_title),
                    body = uiState.errorMessage ?: stringResource(R.string.status_no_camera_body),
                    onRetry = onRetry,
                    onOpenDiagnostics = onOpenDiagnostics
                )
            }
            CameraPreviewState.ERROR -> {
                ErrorOverlayCard(
                    title = stringResource(R.string.status_camera_error_title),
                    body = uiState.errorMessage ?: stringResource(R.string.status_camera_error_title),
                    onRetry = onRetry,
                    onOpenDiagnostics = onOpenDiagnostics
                )
            }
            else -> Unit
        }

        if (resultVisible) {
            Row(
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .windowInsetsPadding(safeBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .height(48.dp).padding(horizontal = 8.dp).paosEnter().testTag("ai_result_toolbar"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                if (ai.canUndoAi) IconButton(onClick = onUndoAi, modifier = Modifier.paosPress().testTag("btn_ai_undo")) {
                    Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.ai_undo_btn), tint = Color.White)
                }
                TextButton(onClick = { togglePanel(AiPanel.DETAILS) }, modifier = Modifier.paosPress().testTag("btn_ai_details")) {
                    Text(stringResource(if (panel == AiPanel.DETAILS) R.string.ai_collapse else R.string.ai_details),
                        color = Color(0xFF81D4FA), maxLines = 1, modifier = Modifier.paosChange(panel == AiPanel.DETAILS))
                }
                TextButton(onClick = { togglePanel(AiPanel.CONTROLS) }, modifier = Modifier.paosPress().testTag("btn_ai_controls")) {
                    Text(stringResource(if (panel == AiPanel.CONTROLS) R.string.ai_collapse else R.string.ai_controls),
                        color = Color.White, maxLines = 1, modifier = Modifier.paosChange(panel == AiPanel.CONTROLS))
                }
                TextButton(onClick = onResetAllAuto, modifier = Modifier.paosPress().testTag("btn_ai_restore_auto")) {
                    Text(stringResource(R.string.ai_restore_auto_btn), color = Color.White, maxLines = 1)
                }
            }
        } else Surface(
            color = Color.Black.copy(alpha = 0.62f),
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        val headerText = if (selectedCamera != null) {
                            val roleLabel = lensRoleLabel(selectedCamera.lens?.inferredRole)
                            val resLabel = uiState.activeJpegSize?.label()
                                ?: selectedCamera.outputs?.recommendedStandardJpegSize?.label()
                                ?: "--"
                            stringResource(R.string.camera_header_summary, roleLabel, selectedCamera.cameraId, resLabel)
                        } else {
                            stringResource(R.string.app_name)
                        }
                        Text(
                            text = headerText,
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.paosChange(uiState.selectedCameraId).testTag("text_camera_header")
                        )
                        Spacer(Modifier.height(2.dp))
                        // Live observed hardware parameters & optical physical lens indicator
                        val liveSummary = buildList {
                            uiState.latestTelemetry?.sensorExposureTimeNs?.let {
                                add(CameraCapabilityEvaluator.formatExposureDuration(it).substringBefore(" "))
                            }
                            uiState.latestTelemetry?.sensorSensitivityIso?.let { add("ISO $it") }
                            uiState.latestTelemetry?.lensFocusDistanceDiopters?.let {
                                add(String.format(java.util.Locale.US, "%.1fD", it))
                            }
                            uiState.liveVerification?.let { ver ->
                                when (ver.lensSwitchMode) {
                                    LensSwitchActualMode.OPTICAL_PHYSICAL_CONFIRMED ->
                                        add(stringResource(R.string.pro_lens_optical, ver.actualPhysicalCameraId ?: "-"))
                                    LensSwitchActualMode.DIGITAL_ZOOM_ONLY ->
                                        add(stringResource(R.string.pro_lens_digital, ver.actualPhysicalCameraId ?: "-"))
                                    else -> Unit
                                }
                            }
                        }.joinToString(" • ")

                        Text(
                            text = liveSummary.ifBlank { stringResource(R.string.auto_3a_badge) },
                            color = Color(0xFFB3E5FC),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("text_live_telemetry")
                        )
                    }

                    // AUTO / PRO mode switch pills
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModeTogglePill(
                            label = stringResource(R.string.mode_auto),
                            selected = uiState.controlState.shootingMode == ShootingMode.AUTO,
                            onClick = { onSetShootingMode(ShootingMode.AUTO) },
                            tag = "btn_mode_auto"
                        )
                        ModeTogglePill(
                            label = stringResource(R.string.mode_pro),
                            selected = uiState.controlState.shootingMode == ShootingMode.PRO,
                            onClick = { onSetShootingMode(ShootingMode.PRO) },
                            tag = "btn_mode_pro"
                        )
                    }

                    IconButton(
                        onClick = onOpenAiSettings,
                        modifier = Modifier.paosPress().testTag("btn_open_ai_settings")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = stringResource(R.string.action_ai_settings),
                            tint = if (uiState.cloudModelConfig.isConfigured) Color(0xFF81D4FA) else Color.White
                        )
                    }

                    IconButton(
                        onClick = onOpenDiagnostics,
                        modifier = Modifier.paosPress().testTag("btn_open_diagnostics")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = stringResource(R.string.action_open_diagnostics),
                            tint = Color.White
                        )
                    }

                    IconButton(
                        onClick = onOpenLanguagePicker,
                        modifier = Modifier.paosPress().testTag("btn_camera_language")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Language,
                            contentDescription = stringResource(R.string.action_language),
                            tint = Color.White
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding()
                .padding(top = 68.dp, start = 12.dp, end = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // 4. Transient status toast banner (photo saved / save failed)
            uiState.lastStatusBanner?.let { rawBanner ->
                val bannerText = when {
                    rawBanner.startsWith("SAVED:") ->
                        when (uiState.lastPhotoAiStatus) {
                            AiAnalysisStatus.CAPTURING_FRAME, AiAnalysisStatus.UPLOADING_AND_ANALYZING,
                            AiAnalysisStatus.APPLYING, AiAnalysisStatus.STALE_AWAITING_CONFIRM -> stringResource(R.string.ai_saved_before)
                            AiAnalysisStatus.SUBMITTED -> stringResource(R.string.ai_saved_pending)
                            AiAnalysisStatus.APPLIED -> stringResource(R.string.ai_saved_ready)
                            AiAnalysisStatus.PARTIAL -> stringResource(R.string.ai_saved_partial)
                            else -> stringResource(R.string.status_photo_saved, rawBanner.removePrefix("SAVED:"))
                        }
                    rawBanner.startsWith("SAVE_FAILED:") ->
                        stringResource(R.string.status_photo_save_failed, rawBanner.removePrefix("SAVE_FAILED:"))
                    else -> rawBanner
                }
                val isError = rawBanner.startsWith("SAVE_FAILED:")
                Surface(
                    color = if (isError) Color(0xCC9A1C1C) else Color(0xCC1B5E20),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .paosEnter()
                        .testTag("banner_capture_status")
                ) {
                    Text(
                        text = bannerText,
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }

            if (uiState.vision == null && uiState.hasCameraPermission && ai.status != AiAnalysisStatus.IDLE &&
                (!resultVisible || panel == AiPanel.DETAILS)) {
                AiPhotographyStatusCard(
                    aiState = uiState.aiAnalysis,
                    focusPending = uiState.resolvedParams?.afMode != 0 &&
                        uiState.latestTelemetry?.afState !in listOf("PASSIVE_FOCUSED", "FOCUSED_LOCKED"),
                    isModelConfigured = uiState.cloudModelConfig.isConfigured,
                    onAnalyze = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        onStartAiAnalysis()
                    },
                    onApplyStale = onConfirmApplyStaleAi,
                    onDismissStatus = if (resultVisible) ({ panel = null }) else onDismissAiStatus,
                    onOpenSettings = onOpenAiSettings
                )
            }
        }

        // 5. Bottom camera dock: AI Photography strip + Pro panel (when PRO) + logical lens chips + thumbnail / shutter / flip
        Surface(
            color = Color.Black.copy(alpha = 0.74f),
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .testTag("camera_dock")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (uiState.taskId == null && uiState.vision == null && !ai.isInFlight && !typing && !resultVisible) {
                    TextButton(onClick = { onVisionMode(VisionGoal.QUESTION) },
                        modifier = Modifier.height(36.dp).paosPress().testTag("vision_mode")) {
                        Text(stringResource(R.string.vision_mode), color = Color(0xFF81D4FA))
                    }
                }
                if (uiState.handoffRejected) {
                    Text(stringResource(R.string.bad_handoff), color = Color.Yellow, modifier = Modifier.paosEnter())
                }
                if (!typing && (uiState.taskId != null || uiState.queuedTask)) {
                    uiState.command?.let { cmd ->
                        val status = androidx.compose.ui.res.stringArrayResource(R.array.command_states)[cmd.status.ordinal]
                        val goal = com.paos.camera.agent.Goal.entries.find { "goal=" + it.name == cmd.args }
                        val label = when {
                            cmd.analysis -> stringResource(R.string.scene_request)
                            goal != null -> androidx.compose.ui.res.stringArrayResource(R.array.agent_goals)[goal.ordinal]
                            else -> cmd.args.replace(Regex("shutterNs=([0-9]+)")) {
                                val ns = it.groupValues[1].toLong()
                                if (ns < 1_000_000_000L) "1/${kotlin.math.round(1e9 / ns).toLong()}s" else "${ns / 1e9}s"
                            }.replace("focusDiopters=", "D ")
                                .replace("iso=", "ISO ").replace("ev=", "EV ").replace("kelvin=", "K ")
                                .replace("autoFocus=true", "AF").replace("autoIso=true", "ISO AUTO")
                                .replace("autoShutter=true", "S AUTO").replace("autoEv=true", "EV AUTO")
                                .replace("whiteBalance=", "WB ")
                        }
                        val detail = cmd.detail.replace("locked", stringResource(R.string.agent_locked))
                            .replace("unsupported", stringResource(R.string.agent_unsupported))
                            .replace("permission", stringResource(R.string.agent_denied))
                            .replace("unverified", stringResource(R.string.agent_unverified))
                            .replace("motionLimit", stringResource(R.string.agent_motion_limit))
                            .replace("nativeAE", stringResource(R.string.agent_native))
                        Text("$status · $label $detail", color = Color.White, maxLines = 2,
                            modifier = Modifier.paosChange(cmd.status),
                            style = MaterialTheme.typography.bodySmall, overflow = TextOverflow.Ellipsis)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (uiState.command != null && !resultVisible) {
                            if (ai.canUndoAi) IconButton(onClick = onUndoAi, modifier = Modifier.paosPress()) {
                                Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.ai_undo_btn), tint = Color.White)
                            }
                            if (localRequest) TextButton(onClick = { togglePanel(AiPanel.CONTROLS) }, modifier = Modifier.paosPress()) {
                                Text(stringResource(if (panel == AiPanel.CONTROLS) R.string.ai_collapse else R.string.ai_controls))
                            }
                            TextButton(onClick = onResetAllAuto, modifier = Modifier.paosPress()) { Text("AUTO") }
                        }
                        uiState.taskId?.let { id ->
                            Text(stringResource(if (uiState.vision == null) R.string.photo_task else R.string.vision_task, id.take(8)), color = Color.White,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        }
                        val active = uiState.taskId != null
                        val enabled = !uiState.isCapturing && (active || !ai.isInFlight)
                        TextButton(onClick = if (active) onCancelTask else onTakeTask,
                            enabled = enabled, modifier = Modifier.paosPress(enabled)) {
                            Text(stringResource(when {
                                uiState.vision?.result != null -> R.string.vision_clear
                                active -> R.string.cancel_task
                                else -> R.string.take_task
                            }))
                        }
                    }
                }
                if (uiState.vision != null) {
                    VisionDock(uiState, onVisionMode, onAiIntentChange, onStartAiAnalysis, onCancelAiAnalysis, onReturnToAssistant)
                } else if (((!resultVisible && !localRequest) || panel == AiPanel.CONTROLS) && uiState.hasCameraPermission &&
                    uiState.previewState != CameraPreviewState.NO_CAMERA) {
                    AiPhotographyInputBar(
                        aiState = uiState.aiAnalysis,
                        canStartAnalysis = uiState.previewState == CameraPreviewState.PREVIEWING,
                        onIntentChange = onAiIntentChange,
                        onAnalyze = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            onStartAiAnalysis()
                        },
                        onCancel = if (uiState.aiAnalysis.status == AiAnalysisStatus.SUBMITTED) onUndoAi else onCancelAiAnalysis
                    )
                }

                if (!hideControls && !typing && uiState.controlState.shootingMode == ShootingMode.PRO && uiState.hasCameraPermission) {
                    ProControlPanel(
                        controlState = uiState.controlState,
                        resolvedParams = uiState.resolvedParams,
                        verification = uiState.liveVerification,
                        onShutterNsChange = onShutterNsChange,
                        onShutterAuto = onShutterAuto,
                        onToggleShutterLock = onToggleShutterLock,
                        onIsoChange = onIsoChange,
                        onIsoAuto = onIsoAuto,
                        onToggleIsoLock = onToggleIsoLock,
                        onEvChange = onEvChange,
                        onToggleAeLock = onToggleAeLock,
                        onFocusDistanceChange = onFocusDistanceChange,
                        onFocusAuto = onFocusAuto,
                        onToggleFocusLock = onToggleFocusLock,
                        onWbPresetSelect = onWbPresetSelect,
                        onWbApproxKelvinChange = onWbApproxKelvinChange,
                        onWbAuto = onWbAuto,
                        onToggleWbLock = onToggleWbLock,
                        onResetAllAuto = onResetAllAuto
                    )
                }

                // Rear logical multi-camera optical lens selector (e.g. Ultra-Wide / Main / Telephoto via zoomRatio)
                val lensTargets = uiState.controlState.availableLensTargets
                if (!hideControls && !typing && lensTargets.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(bottom = 8.dp)
                            .testTag("row_logical_lens_targets"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                    ) {
                        lensTargets.forEach { target ->
                            val selected = target.targetId == uiState.controlState.selectedLensTargetId
                            val label = "${target.labelZoomText} ${lensRoleLabel(target.role)}"
                            FilterChip(
                                selected = selected,
                                onClick = { onSelectLensTarget(target.targetId) },
                                label = {
                                    Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                        modifier = Modifier.paosChange(selected))
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = Color.White.copy(alpha = 0.14f),
                                    labelColor = Color.White,
                                    selectedContainerColor = Color(0xFFFFD54F),
                                    selectedLabelColor = Color.Black
                                ),
                                modifier = Modifier.paosPress().testTag("chip_lens_${target.targetId}")
                            )
                        }
                    }
                } else if (!hideControls && !typing && uiState.availableCameras.size > 1) {
                    // Fallback top-level Camera ID selector for non-logical multi-camera devices
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(bottom = 8.dp)
                            .testTag("row_lens_selector"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                    ) {
                        uiState.availableCameras.forEach { cam ->
                            val selected = cam.cameraId == uiState.selectedCameraId
                            val label = "${lensRoleLabel(cam.lens?.inferredRole)} (${cam.cameraId})"
                            FilterChip(
                                selected = selected,
                                onClick = { onSelectCamera(cam.cameraId) },
                                label = {
                                    Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                                        modifier = Modifier.paosChange(selected))
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = Color.White.copy(alpha = 0.12f),
                                    labelColor = Color.White,
                                    selectedContainerColor = Color.White,
                                    selectedLabelColor = Color.Black
                                ),
                                modifier = Modifier.paosPress().testTag("chip_camera_${cam.cameraId}")
                            )
                        }
                    }
                }

                // A vision task never offers a shutter.
                if (uiState.vision == null) Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RecentPhotoThumbnail(
                        photo = uiState.lastCapturedPhoto,
                        onClick = { if (uiState.lastCapturedPhoto != null) showCaptureDetail = true }
                    )

                    ShutterButton(
                        ai = ai,
                        previewReady = uiState.hasCameraPermission && uiState.previewState == CameraPreviewState.PREVIEWING,
                        isCapturing = uiState.isCapturing,
                        onCapture = onCapture
                    )

                    Box(
                        modifier = Modifier.size(54.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (hasFrontAndRear) {
                            Surface(
                                shape = CircleShape,
                                color = Color.White.copy(alpha = 0.16f),
                                modifier = Modifier.size(48.dp)
                            ) {
                                IconButton(
                                    onClick = onFlipCamera,
                                    modifier = Modifier.paosPress().testTag("btn_flip_camera")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Cameraswitch,
                                        contentDescription = stringResource(R.string.action_flip_camera),
                                        tint = Color.White
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

    }

    if (showCaptureDetail && uiState.lastCapturedPhoto != null) {
        CaptureMetadataDialog(
            photo = uiState.lastCapturedPhoto,
            verification = uiState.lastCaptureVerification,
            onDismiss = { showCaptureDetail = false }
        )
    }
}

// Keep shutter color updates local, outside the composition that hosts the live preview.
@Composable
private fun ShutterButton(
    ai: AiAnalysisState,
    previewReady: Boolean,
    isCapturing: Boolean,
    onCapture: () -> Unit
) {
    val canCapture = previewReady && !isCapturing
    val shutterAccent by PaosMotion.color(when {
        !canCapture -> Color.Gray
        ai.status == AiAnalysisStatus.APPLIED -> Color(0xFF57E5AE)
        ai.status == AiAnalysisStatus.PARTIAL -> Color(0xFFFFD166)
        ai.isInFlight -> Color(0xFF81D4FA)
        else -> Color.White
    })
    val shutterLabel = stringResource(R.string.action_shutter)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(74.dp)
            .paosPress(enabled = canCapture)
            .clip(CircleShape)
            .border(
                width = 4.dp,
                color = shutterAccent,
                shape = CircleShape
            )
            .clickable(enabled = canCapture, onClick = onCapture)
            .semantics { contentDescription = shutterLabel }
            .testTag("btn_shutter")
    ) {
        if (isCapturing) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 3.dp,
                modifier = Modifier.size(34.dp)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(58.dp)
                    .clip(CircleShape)
                    .background(if (canCapture) shutterAccent else Color.DarkGray),
                contentAlignment = Alignment.Center
            ) {
                val label = when {
                    ai.waitingForFraming -> R.string.ai_frame_again
                    ai.status == AiAnalysisStatus.SUBMITTED -> R.string.ai_checking
                    ai.isInFlight -> R.string.ai_wait
                    ai.status == AiAnalysisStatus.APPLIED -> R.string.ai_ready
                    ai.status == AiAnalysisStatus.PARTIAL && ai.manuallyEdited -> R.string.ai_edited_short
                    ai.status == AiAnalysisStatus.PARTIAL -> R.string.ai_partial_short
                    else -> null
                }
                if (label != null) Text(stringResource(label), color = Color.Black,
                    style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                    modifier = Modifier.paosChange(label).testTag("ai_shutter_status"))
            }
        }
    }
}

@Composable
private fun AiPhotographyStatusCard(
    aiState: AiAnalysisState,
    focusPending: Boolean,
    isModelConfigured: Boolean,
    onAnalyze: () -> Unit,
    onApplyStale: () -> Unit,
    onDismissStatus: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = when (aiState.status) {
        AiAnalysisStatus.STALE_AWAITING_CONFIRM -> Color(0xE05D4000)
        AiAnalysisStatus.FAILED -> Color(0xE06B1717)
        AiAnalysisStatus.APPLIED -> Color(0xE00D3B4C)
        else -> Color(0xE01E2630)
    }
    Surface(
        color = PaosMotion.color(containerColor).value,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
        modifier = modifier
            .fillMaxWidth()
            .paosEnter()
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag("card_ai_status")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            when (aiState.status) {
                AiAnalysisStatus.CAPTURING_FRAME,
                AiAnalysisStatus.UPLOADING_AND_ANALYZING,
                AiAnalysisStatus.SUBMITTED, AiAnalysisStatus.APPLYING -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            color = Color(0xFF4FC3F7),
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = when (aiState.status) {
                                AiAnalysisStatus.CAPTURING_FRAME -> stringResource(R.string.ai_status_capturing)
                                AiAnalysisStatus.UPLOADING_AND_ANALYZING -> stringResource(R.string.ai_status_analyzing)
                                AiAnalysisStatus.SUBMITTED -> stringResource(R.string.ai_submitted)
                                else -> stringResource(R.string.ai_status_applying)
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.weight(1f).paosChange(aiState.status)
                        )
                    }
                }

                AiAnalysisStatus.PARTIAL, AiAnalysisStatus.APPLIED -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(when {
                                aiState.manuallyEdited -> R.string.ai_manual_edit
                                aiState.status == AiAnalysisStatus.APPLIED -> R.string.ai_status_applied
                                focusPending -> R.string.ai_partial_focus
                                else -> R.string.ai_partial
                            }) +
                                (aiState.latestStrategy?.primarySubject?.let { " • $it" } ?: ""),
                            color = Color(0xFF81D4FA),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = Color.White.copy(alpha = 0.75f),
                            modifier = Modifier
                                .size(18.dp)
                                .paosPress()
                                .clickable(onClick = onDismissStatus)
                        )
                    }
                    aiState.latestStrategy?.rationale?.let { rationale ->
                        Text(
                            text = rationale,
                            color = Color.White,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("text_ai_rationale")
                        )
                    }
                    val limits = aiState.lastApplicationResult?.unsupportedSkipped.orEmpty()
                    if (limits.isNotEmpty()) {
                        val hint = when {
                            "motionLimit" in limits || "lockedExposure" in limits -> R.string.ai_motion_limit
                            "nativeAWB" in limits -> R.string.ai_color_limit
                            else -> R.string.ai_limit
                        }
                        Text(stringResource(hint), color = Color(0xFFFFD54F), style = MaterialTheme.typography.labelSmall)
                    }
                    val lockedSkipped = aiState.lastApplicationResult?.lockedOverridesSkipped.orEmpty()
                    if (lockedSkipped.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.ai_locked_preserved, lockedSkipped.joinToString(", ")),
                            color = Color(0xFFFFD54F),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (aiState.userEditedAfterStartSkipped.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.ai_edited_preserved, aiState.userEditedAfterStartSkipped.joinToString(", ")),
                            color = Color(0xFFFFD54F),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                AiAnalysisStatus.STALE_AWAITING_CONFIRM -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.testTag("card_ai_stale")
                    ) {
                        Icon(Icons.Default.WarningAmber, contentDescription = null, tint = Color(0xFFFFD54F), modifier = Modifier.size(16.dp))
                        Text(
                            text = stringResource(if (aiState.waitingForFraming) R.string.ai_reframe else R.string.ai_status_stale_title),
                            color = Color(0xFFFFD54F),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            onClick = onAnalyze,
                            color = Color(0xFFFFD54F),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.paosPress().testTag("btn_ai_reanalyze")
                        ) {
                            Text(
                                text = stringResource(R.string.ai_reanalyze_btn),
                                color = Color.Black,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                        if (aiState.pendingStaleStrategy != null) Surface(
                            onClick = onApplyStale,
                            color = Color.White.copy(alpha = 0.18f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.paosPress().testTag("btn_ai_apply_stale")
                        ) {
                            Text(
                                text = stringResource(R.string.ai_apply_anyway_btn),
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                AiAnalysisStatus.CANCELLED -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.ai_status_cancelled),
                            color = Color.White.copy(alpha = 0.85f),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier
                                .weight(1f)
                                .paosEnter()
                                .testTag("text_ai_error")
                        )
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = Color.White.copy(alpha = 0.7f),
                            modifier = Modifier
                                .size(16.dp)
                                .paosPress()
                                .clickable(onClick = onDismissStatus)
                        )
                    }
                }

                AiAnalysisStatus.FAILED -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${stringResource(R.string.ai_status_failed)}: ${aiState.errorMessage.orEmpty()}",
                            color = Color(0xFFFFCDD2),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("text_ai_error")
                        )
                        if (!isModelConfigured) {
                            Surface(
                                color = Color.White.copy(alpha = 0.18f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .padding(start = 6.dp)
                                    .paosPress()
                                    .clickable(onClick = onOpenSettings)
                            ) {
                                Text(
                                    text = stringResource(R.string.ai_open_settings_hint),
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = Color.White.copy(alpha = 0.7f),
                            modifier = Modifier
                                .padding(start = 4.dp)
                                .size(16.dp)
                                .paosPress()
                                .clickable(onClick = onDismissStatus)
                        )
                    }
                }

                AiAnalysisStatus.IDLE -> Unit
            }
        }
    }
}

@Composable
private fun AiPhotographyInputBar(
    aiState: AiAnalysisState,
    canStartAnalysis: Boolean,
    onIntentChange: (String) -> Unit,
    onAnalyze: () -> Unit,
    onCancel: () -> Unit
) {
    val focus = LocalFocusManager.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .paosEnter()
            .testTag("panel_ai_photography"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            color = Color.White.copy(alpha = 0.12f),
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f)),
            modifier = Modifier
                .weight(1f)
                .height(36.dp)
        ) {
            Box(
                contentAlignment = Alignment.CenterStart,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp)
            ) {
                if (aiState.userIntent.isEmpty()) {
                    Text(
                        text = stringResource(R.string.ai_intent_placeholder),
                        color = Color.White.copy(alpha = 0.55f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = aiState.userIntent,
                    onValueChange = onIntentChange,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.labelMedium.copy(color = Color.White),
                    cursorBrush = SolidColor(Color(0xFF4FC3F7)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("input_ai_intent")
                )
            }
        }

        if (aiState.isInFlight) {
            Button(
                onClick = onCancel,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFD32F2F),
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(18.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier
                    .height(38.dp)
                    .paosPress()
                    .testTag("btn_ai_cancel")
            ) {
                Text(
                    text = stringResource(if (aiState.status == AiAnalysisStatus.SUBMITTED) R.string.ai_undo_btn else R.string.ai_cancel_btn),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        } else {
            Button(
                onClick = onAnalyze,
                enabled = canStartAnalysis,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF0288D1),
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(18.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier
                    .height(38.dp)
                    .paosPress(enabled = canStartAnalysis)
                    .testTag("btn_ai_analyze")
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.ai_analyze_btn),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun ModeTogglePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String
) {
    Surface(
        color = if (selected) Color(0xFFFFD54F) else Color.White.copy(alpha = 0.14f),
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .paosPress()
            .semantics { this.selected = selected }
            .clickable(onClick = onClick)
            .testTag(tag)
    ) {
        Text(
            text = label,
            color = if (selected) Color.Black else Color.White,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(
                horizontal = if (LocalConfiguration.current.screenWidthDp < 360) 8.dp else 12.dp,
                vertical = 8.dp
            ).paosChange(selected)
        )
    }
}

@Composable
private fun RecentPhotoThumbnail(
    photo: CapturedPhotoInfo?,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val thumbnailPx = with(LocalDensity.current) { 54.dp.roundToPx() }
    var bitmap by remember(photo?.uriString, thumbnailPx) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(photo?.uriString, thumbnailPx) {
        bitmap = if (photo == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val uri = Uri.parse(photo.uriString)
                    // The capture result already contains the JPEG dimensions.
                    val shortEdge = minOf(photo.width, photo.height)
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = if (shortEdge > 0) {
                            Integer.highestOneBit((shortEdge / thumbnailPx).coerceAtLeast(1))
                        } else 8
                    }
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream, null, opts)?.asImageBitmap()
                    }
                }.getOrNull()
            }
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color.White.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.4f)),
        modifier = Modifier
            .size(54.dp)
            .paosPress(enabled = photo != null)
            .clickable(enabled = photo != null, onClick = onClick)
            .testTag("btn_recent_thumbnail")
    ) {
        Box(contentAlignment = Alignment.Center) {
            val bmp = bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = photo?.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().paosEnter()
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Photo,
                    contentDescription = null,
                    tint = if (photo != null) Color.White else Color.Gray,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
private fun PermissionOverlayCard(
    deniedOnce: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .paosEnter()
                .testTag("card_camera_permission")
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.CameraAlt,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(52.dp)
                )
                Text(
                    text = stringResource(R.string.perm_camera_title),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (deniedOnce) {
                        stringResource(R.string.perm_camera_denied_hint)
                    } else {
                        stringResource(R.string.perm_camera_rationale)
                    },
                    color = Color(0xFFCFD8DC),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.paosChange(deniedOnce)
                )
                Button(
                    onClick = onRequestPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .paosPress()
                        .testTag("btn_grant_camera_permission")
                ) {
                    Text(stringResource(R.string.perm_camera_grant_btn))
                }
                if (deniedOnce) {
                    OutlinedButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.fillMaxWidth().paosPress()
                    ) {
                        Text(stringResource(R.string.perm_open_settings), color = Color.White)
                    }
                }
                TextButton(onClick = onOpenDiagnostics, modifier = Modifier.paosPress()) {
                    Text(stringResource(R.string.action_open_diagnostics))
                }
            }
        }
    }
}

@Composable
private fun LoadingOverlay(text: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CircularProgressIndicator(color = Color.White)
            Text(text = text, color = Color.White, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ErrorOverlayCard(
    title: String,
    body: String,
    onRetry: () -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = Color(0xFF221A1A),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .paosEnter()
                .testTag("card_camera_error")
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = Color(0xFFEF9A9A),
                    modifier = Modifier.size(40.dp)
                )
                Text(
                    text = title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = body,
                    color = Color(0xFFE0E0E0),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onRetry, modifier = Modifier.paosPress().testTag("btn_camera_retry")) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_retry))
                    }
                    OutlinedButton(onClick = onOpenDiagnostics, modifier = Modifier.paosPress()) {
                        Text(stringResource(R.string.action_open_diagnostics), color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptureMetadataDialog(
    photo: CapturedPhotoInfo,
    verification: ControlVerificationSnapshot?,
    onDismiss: () -> Unit
) {
    val notReported = stringResource(R.string.value_not_reported)
    val meta = photo.captureMetadata
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.capture_detail_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.capture_detail_file, photo.displayName), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(R.string.capture_detail_resolution, photo.width, photo.height, photo.jpegOrientation),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(stringResource(R.string.capture_detail_camera, photo.cameraId), style = MaterialTheme.typography.bodySmall)
                Text(
                    text = if (photo.captureMetadataStatus == CaptureMetadataStatus.MATCHED_EXACT) {
                        stringResource(R.string.pro_metadata_matched)
                    } else {
                        stringResource(R.string.pro_metadata_unavailable)
                    },
                    color = if (photo.captureMetadataStatus == CaptureMetadataStatus.MATCHED_EXACT) {
                        Color(0xFF81C784)
                    } else {
                        Color(0xFFFFB74D)
                    },
                    style = MaterialTheme.typography.labelSmall
                )
                if (meta != null) {
                    Text(
                        stringResource(
                            R.string.capture_detail_exposure,
                            meta.sensorExposureTimeNs?.let { CameraCapabilityEvaluator.formatExposureDuration(it) } ?: notReported
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        stringResource(R.string.capture_detail_iso, meta.sensorSensitivityIso?.toString() ?: notReported),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        stringResource(
                            R.string.capture_detail_focus,
                            meta.lensFocusDistanceDiopters?.let { String.format(java.util.Locale.US, "%.3f D", it) } ?: notReported
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        stringResource(
                            R.string.capture_detail_3a_states,
                            meta.aeState ?: notReported,
                            meta.afState ?: notReported,
                            meta.awbState ?: notReported
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    meta.colorCorrectionGainsRgbg?.let { g ->
                        Text(
                            stringResource(
                                R.string.capture_detail_gains,
                                g.joinToString(", ") { String.format(java.util.Locale.US, "%.2f", it) }
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                if (verification != null) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text(
                        text = stringResource(R.string.pro_verification_section),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                    listOf(
                        verification.shutter,
                        verification.iso,
                        verification.focus,
                        verification.whiteBalance
                    ).forEach { fb ->
                        Text(
                            text = "${fb.parameter}: ${fb.targetDisplay} → ${fb.submittedDisplay} → ${fb.actualDisplay} [${verificationStatusLabel(fb.status)}]",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                if (ReceiptImageContract.open(context, BuildConfig.PAOS_CERT_SHA256, Uri.parse(photo.uriString))) {
                    onDismiss()
                } else Toast.makeText(context, R.string.receipt_unavailable, Toast.LENGTH_SHORT).show()
            }, modifier = Modifier.paosPress().testTag("receipt_camera")) {
                Text(stringResource(R.string.receipt_agent))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.paosPress()) {
                Text(stringResource(R.string.action_close))
            }
        }
    )
}

@Composable
internal fun lensRoleLabel(role: InferredLensRole?): String = when (role) {
    InferredLensRole.LOGICAL_REAR -> stringResource(R.string.lens_logical_rear)
    InferredLensRole.MAIN -> stringResource(R.string.lens_main)
    InferredLensRole.ULTRA_WIDE -> stringResource(R.string.lens_ultra_wide)
    InferredLensRole.TELEPHOTO -> stringResource(R.string.lens_telephoto)
    InferredLensRole.FRONT -> stringResource(R.string.lens_front)
    InferredLensRole.EXTERNAL -> stringResource(R.string.lens_external)
    InferredLensRole.AUXILIARY -> stringResource(R.string.lens_auxiliary)
    InferredLensRole.UNKNOWN, null -> stringResource(R.string.lens_unknown)
}

@Composable
private fun VisionDock(
    state: CameraUiState, select: (VisionGoal?) -> Unit, edit: (String) -> Unit,
    analyze: () -> Unit, cancel: () -> Unit, resume: () -> Unit
) {
    val vision = state.vision ?: return
    val ai = state.aiAnalysis
    val busy = ai.isInFlight
    val standalone = state.taskId == null
    val focus = LocalFocusManager.current
    val names = androidx.compose.ui.res.stringArrayResource(R.array.vision_goals)
    var confirm by remember(state.taskId, vision.goal, ai.analysisId) { mutableStateOf(false) }
    if (standalone) Row(
        modifier = Modifier.paosEnter().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = { select(null) }, enabled = !busy, modifier = Modifier.paosPress(!busy)) {
            Text(stringResource(R.string.vision_photo))
        }
        VisionGoal.entries.forEach { goal ->
            TextButton(onClick = { select(goal) }, enabled = !busy, modifier = Modifier.paosPress(!busy)) {
                val color by PaosMotion.color(if (goal == vision.goal) Color(0xFF81D4FA) else Color.White)
                Text(names[goal.ordinal], color = color)
            }
        }
    }
    if (standalone && !busy) {
        androidx.compose.material3.OutlinedTextField(
            value = ai.userIntent, onValueChange = edit, maxLines = 2,
            placeholder = { Text(stringResource(R.string.vision_question)) },
            modifier = Modifier.fillMaxWidth().testTag("vision_question")
        )
    } else Text(names[vision.goal.ordinal] + " · " + ai.userIntent, color = Color.White,
        maxLines = 3, overflow = TextOverflow.Ellipsis)
    if (busy) Text(stringResource(R.string.vision_busy), color = Color.White, modifier = Modifier.paosEnter())
    else if (ai.status == AiAnalysisStatus.FAILED || ai.status == AiAnalysisStatus.CANCELLED)
        Text(stringResource(R.string.vision_failed), color = Color.Yellow, modifier = Modifier.paosEnter())
    val data = vision.result
    if (data != null && !busy) Column(Modifier.fillMaxWidth().heightIn(max = 220.dp)
        .paosEnter().verticalScroll(rememberScrollState()).padding(8.dp).testTag("vision_result")) {
        Text(data.getValue("answer").jsonPrimitive.content, color = Color.White)
        data.getValue("fields").jsonArray.forEach { row ->
            Text(row.jsonObject.values.joinToString(" · ") { it.jsonPrimitive.content }, color = Color(0xFFB3E5FC))
        }
        val issues = data.getValue("uncertainty").jsonPrimitive.content
        if (issues.isNotBlank()) Text(stringResource(R.string.vision_uncertainty) + " · " + issues, color = Color.Yellow)
        if (data["needsConfirmation"] == JsonPrimitive(true)) Text(stringResource(R.string.vision_review), color = Color.Yellow)
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.horizontalScroll(rememberScrollState())) {
        if (busy) TextButton(onClick = cancel, modifier = Modifier.paosPress()) { Text(stringResource(R.string.vision_cancel)) }
        else {
            if (data != null && !standalone) Button(onClick = resume, modifier = Modifier.paosPress().testTag("vision_return")) {
                Text(stringResource(R.string.vision_return))
            }
            val canSend = state.previewState == CameraPreviewState.PREVIEWING
            TextButton(
                onClick = { focus.clearFocus(); confirm = true },
                enabled = canSend,
                modifier = Modifier.paosPress(canSend).testTag("vision_send")
            ) {
                Text(stringResource(if (data == null) R.string.vision_send else R.string.vision_retry))
            }
            if (data != null && standalone) TextButton(onClick = { select(vision.goal) }, modifier = Modifier.paosPress()) {
                Text(stringResource(R.string.vision_clear))
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        text = { Text(stringResource(R.string.vision_confirm)) },
        confirmButton = { Button(onClick = { confirm = false; analyze() }, modifier = Modifier.paosPress().testTag("vision_confirm")) {
            Text(stringResource(R.string.vision_send))
        } },
        dismissButton = { TextButton(onClick = { confirm = false }, modifier = Modifier.paosPress()) { Text(stringResource(R.string.vision_cancel)) } })
}
