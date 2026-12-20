package com.paos.camera.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.Surface
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.paos.locale.PaosDesign
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.paos.camera.CameraApplication
import com.paos.camera.R
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguagePickerDialog

class MainActivity : AppCompatActivity() {

    private val cameraOwner = Any()
    private var orientationListener: OrientationEventListener? = null
    private val deviceRotationDegrees = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = when {
                    orientation >= 315 || orientation < 45 -> 0
                    orientation in 45..134 -> 90
                    orientation in 135..224 -> 180
                    else -> 270
                }
                deviceRotationDegrees.intValue = snapped
            }
        }

        val app = application as CameraApplication

        setContent {
            PaosDesign(dark = true) {
                val controller = app.cameraController
                val uiState by controller.uiState.collectAsState()
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(uiState.vision != null) {
                    val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
                    if (uiState.vision != null) window.addFlags(secure)
                    onDispose { window.clearFlags(secure) }
                }
                DisposableEffect(controller, uiState.vision != null, uiState.taskId) {
                    val observer = object : android.database.ContentObserver(android.os.Handler(mainLooper)) {
                        override fun onChange(selfChange: Boolean) = controller.validateActiveVision()
                    }
                    val watch = uiState.vision != null && uiState.taskId != null
                    if (watch) contentResolver.registerContentObserver(Uri.parse("content://com.paos.phoneagent.grants"), false, observer)
                    onDispose { if (watch) contentResolver.unregisterContentObserver(observer) }
                }

                var showDiagnostics by rememberSaveable { mutableStateOf(false) }
                var showAiSettings by rememberSaveable { mutableStateOf(false) }
                var showLanguageDialog by rememberSaveable { mutableStateOf(false) }
                var selectedLanguage by remember { mutableStateOf(AppLocaleManager.currentOption()) }
                var pendingCaptureAfterLegacyStorage by remember { mutableStateOf(false) }

                val cameraPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    controller.onPermissionChanged(granted = granted, deniedExplicitly = !granted)
                }

                val legacyStoragePermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    if (granted && pendingCaptureAfterLegacyStorage) {
                        pendingCaptureAfterLegacyStorage = false
                        controller.capturePhoto(deviceRotationDegrees.intValue)
                    } else {
                        pendingCaptureAfterLegacyStorage = false
                        if (!granted) {
                            Toast.makeText(
                                this@MainActivity,
                                getString(R.string.perm_storage_legacy_needed),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }

                // Sync permission state on initial launch & request CAMERA permission automatically if not granted
                LaunchedEffect(Unit) {
                    val granted = hasCameraPermission()
                    controller.onPermissionChanged(granted = granted, deniedExplicitly = false)
                    if (!granted && app.autoRequestCameraPermissionOnLaunch) {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }

                // Lifecycle hook: strictly release Camera2 resources in ON_STOP and restore in ON_START
                DisposableEffect(lifecycleOwner, controller) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_START -> {
                                orientationListener?.enable()
                                val granted = hasCameraPermission()
                                controller.onPermissionChanged(granted = granted, deniedExplicitly = false)
                                val handoff = "com.paos.taskId"
                                val trusted = callingPackage == "com.paos.phoneagent" &&
                                    packageManager.checkSignatures(packageName, "com.paos.phoneagent") == PackageManager.SIGNATURE_MATCH
                                val requested = if (!intent.hasExtra(handoff)) null
                                    else if (trusted) intent.getStringExtra(handoff).orEmpty() else ""
                                controller.onForegroundStarted(requested, cameraOwner)
                            }
                            Lifecycle.Event.ON_STOP -> {
                                orientationListener?.disable()
                                controller.onForegroundStopped(cameraOwner)
                            }
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                        orientationListener?.disable()
                    }
                }

                val displayRotation = remember(resources.configuration.orientation) {
                    currentDisplayRotation()
                }
                LaunchedEffect(displayRotation) {
                    val deg = when (displayRotation) {
                        Surface.ROTATION_90 -> 90
                        Surface.ROTATION_180 -> 180
                        Surface.ROTATION_270 -> 270
                        else -> 0
                    }
                    controller.updateDisplayRotationDegrees(deg)
                }

                if (showDiagnostics) {
                    CameraDiagnosticsScreen(
                        analysis = uiState.aiAnalysis,
                        recentTimings = uiState.recentAiTimings,
                        report = uiState.deviceReport,
                        onBack = { showDiagnostics = false },
                        onRescan = { controller.scanCapabilities(autoOpenIfReady = false) },
                        onOpenLanguagePicker = {
                            selectedLanguage = AppLocaleManager.currentOption()
                            showLanguageDialog = true
                        }
                    )
                } else if (showAiSettings) {
                    AiModelSettingsScreen(
                        config = uiState.cloudModelConfig,
                        onBack = { showAiSettings = false },
                        onSaveConfig = controller::saveCloudModelConfig,
                        onClearApiKey = controller::clearCloudApiKey,
                        onTestConnection = controller::testCloudModelConnection
                    )
                } else {
                    CameraScreen(
                        uiState = uiState,
                        displayRotation = displayRotation,
                        onRequestPermission = {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onOpenAppSettings = {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", packageName, null)
                            }
                            startActivity(intent)
                        },
                        onSurfaceAvailable = { surfaceTexture ->
                            controller.onSurfaceAvailable(surfaceTexture, cameraOwner)
                        },
                        onSurfaceDestroyed = {
                            controller.onSurfaceDestroyed(cameraOwner)
                        },
                        onSelectCamera = { cameraId ->
                            controller.selectCamera(cameraId)
                        },
                        onSelectLensTarget = { targetId ->
                            controller.selectLensTarget(targetId)
                        },
                        onFlipCamera = {
                            controller.flipFrontBack()
                        },
                        onCapture = {
                            if (needsLegacyStoragePermission()) {
                                pendingCaptureAfterLegacyStorage = true
                                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            } else {
                                controller.capturePhoto(deviceRotationDegrees.intValue)
                            }
                        },
                        onRetry = {
                            controller.retryOpen()
                        },
                        onOpenDiagnostics = {
                            if (uiState.deviceReport == null) {
                                controller.scanCapabilities(autoOpenIfReady = false)
                            }
                            showDiagnostics = true
                        },
                        onOpenAiSettings = {
                            showAiSettings = true
                        },
                        onOpenLanguagePicker = {
                            selectedLanguage = AppLocaleManager.currentOption()
                            showLanguageDialog = true
                        },
                        onClearBanner = {
                            controller.clearStatusBanner()
                        },
                        onAiIntentChange = controller::updateAiUserIntent,
                        onVisionMode = controller::setVisionGoal,
                        onReturnToAssistant = {
                            if (callingPackage == "com.paos.phoneagent") finish()
                            else packageManager.getLaunchIntentForPackage("com.paos.phoneagent")?.let { startActivity(it) }
                        },
                        onStartAiAnalysis = controller::startAiSceneAnalysis,
                        onCancelAiAnalysis = controller::cancelAiSceneAnalysis,
                        onCancelTask = controller::cancelCurrentTask,
                        onTakeTask = { controller.takeNextTask() },
                        onUndoAi = controller::undoLastAiAdjustment,
                        onConfirmApplyStaleAi = controller::confirmApplyStaleAiStrategy,
                        onDismissAiStatus = controller::dismissAiResult,
                        onSetShootingMode = controller::setShootingMode,
                        onTapToFocus = { nx, ny ->
                            val deg = when (displayRotation) {
                                Surface.ROTATION_90 -> 90
                                Surface.ROTATION_180 -> 180
                                Surface.ROTATION_270 -> 270
                                else -> 0
                            }
                            controller.tapToFocus(nx, ny, deg)
                        },
                        onShutterNsChange = controller::setShutterNs,
                        onShutterAuto = controller::setShutterAuto,
                        onToggleShutterLock = controller::toggleShutterLock,
                        onIsoChange = controller::setIso,
                        onIsoAuto = controller::setIsoAuto,
                        onToggleIsoLock = controller::toggleIsoLock,
                        onEvChange = controller::setEvCompensationSteps,
                        onToggleAeLock = controller::toggleAeLock,
                        onFocusDistanceChange = controller::setFocusDistanceDiopters,
                        onFocusAuto = controller::setFocusAuto,
                        onToggleFocusLock = controller::toggleFocusLock,
                        onWbPresetSelect = controller::setWhiteBalancePreset,
                        onWbApproxKelvinChange = controller::setWhiteBalanceApproximateKelvin,
                        onWbAuto = controller::setWhiteBalanceAuto,
                        onToggleWbLock = controller::toggleWhiteBalanceLock,
                        onResetAllAuto = controller::resetAllParametersToAuto
                    )
                }

                if (showLanguageDialog) {
                    LanguagePickerDialog(
                        selected = selectedLanguage,
                        onSelect = { option ->
                            selectedLanguage = option
                            AppLocaleManager.applyOption(option)
                        },
                        onDismiss = { showLanguageDialog = false }
                    )
                }
            }
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun needsLegacyStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return false
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) != PackageManager.PERMISSION_GRANTED
    }

    private fun currentDisplayRotation(): Int =
        window.decorView.display?.rotation ?: Surface.ROTATION_0
}
