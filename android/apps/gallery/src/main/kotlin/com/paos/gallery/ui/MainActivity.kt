package com.paos.gallery.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.paos.gallery.GalleryApplication
import com.paos.gallery.R
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguagePickerDialog
import com.paos.locale.PaosDesign
import com.paos.locale.paosChange

private enum class GalleryPage(val depth: Int) {
    HOME(0), ALBUMS(1), CATEGORIES(1), CLUSTERS(1), SIMILAR(1), INDEX(1),
    MULTI(2), PHOTO(3), SETTINGS(4)
}

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as GalleryApplication

        setContent {
            PaosDesign {
                val controller = app.galleryController
                val uiState by controller.uiState.collectAsState()
                val lifecycleOwner = LocalLifecycleOwner.current

                // Protect active sensitive handoff tasks from screenshots/recents leakage.
                DisposableEffect(uiState.activeTask != null) {
                    val secure = WindowManager.LayoutParams.FLAG_SECURE
                    if (uiState.activeTask != null) window.addFlags(secure)
                    onDispose { window.clearFlags(secure) }
                }

                // Observe Phone Agent grant revocations live while a handoff task is active.
                DisposableEffect(controller, uiState.activeTask?.id) {
                    val watch = uiState.activeTask != null
                    val observer = object : ContentObserver(Handler(mainLooper)) {
                        override fun onChange(selfChange: Boolean) {
                            controller.validateActiveHandoffTask()
                        }
                    }
                    if (watch) {
                        runCatching {
                            contentResolver.registerContentObserver(
                                Uri.parse("content://com.paos.phoneagent.grants"),
                                false,
                                observer
                            )
                        }
                    }
                    onDispose {
                        if (watch) runCatching { contentResolver.unregisterContentObserver(observer) }
                    }
                }

                var showSettings by rememberSaveable { mutableStateOf(false) }
                var showSemanticIndex by rememberSaveable { mutableStateOf(false) }
                var showVirtualAlbums by rememberSaveable { mutableStateOf(false) }
                var showCategories by rememberSaveable { mutableStateOf(false) }
                var showSimilarGroups by rememberSaveable { mutableStateOf(false) }
                var showCleanup by rememberSaveable { mutableStateOf(false) }
                var showSimilarSearch by rememberSaveable { mutableStateOf(false) }
                var showLanguageDialog by rememberSaveable { mutableStateOf(false) }
                var selectedLanguage by remember { mutableStateOf(AppLocaleManager.currentOption()) }

                val requestPhotoPermissionsLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    controller.refreshPhotos()
                }

                val systemPhotoPickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 50)
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        uris.forEach { uri ->
                            runCatching {
                                contentResolver.takePersistableUriPermission(
                                    uri,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                                )
                            }
                        }
                        controller.addPickedPhotoUris(uris.map { it.toString() })
                    }
                }

                val launchPermissionRequest: () -> Unit = {
                    val permissions = when {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                            Manifest.permission.READ_MEDIA_IMAGES,
                            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                        )
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                            Manifest.permission.READ_MEDIA_IMAGES
                        )
                        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                    }
                    requestPhotoPermissionsLauncher.launch(permissions)
                }

                val launchSystemPicker: () -> Unit = {
                    systemPhotoPickerLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }

                val openAppSettings: () -> Unit = {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null)
                        )
                    )
                }

                val returnToPhoneAgent: () -> Unit = {
                    val launch = packageManager.getLaunchIntentForPackage("com.paos.phoneagent")
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        startActivity(launch)
                    } else {
                        finish()
                    }
                }

                // 0.1 Audit Fix: Strictly bind cloud analysis to ON_START / ON_STOP foreground lifecycle!
                DisposableEffect(lifecycleOwner, controller) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_START -> {
                                val handoffKey = "com.paos.taskId"
                                val trustedCaller = callingPackage == "com.paos.phoneagent" &&
                                    packageManager.checkSignatures(packageName, "com.paos.phoneagent") ==
                                    PackageManager.SIGNATURE_MATCH
                                val requestedTaskId = if (intent.hasExtra(handoffKey) && trustedCaller) {
                                    intent.getStringExtra(handoffKey)
                                } else {
                                    null
                                }
                                controller.onForegroundStarted(requestedTaskId)
                            }
                            Lifecycle.Event.ON_STOP -> {
                                controller.onForegroundStopped()
                            }
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                val selectedPhoto = uiState.selectedPhoto
                val multiPhotoSession = uiState.multiPhotoSession
                val page = when {
                    showSettings -> GalleryPage.SETTINGS
                    showSemanticIndex -> GalleryPage.INDEX
                    selectedPhoto != null -> GalleryPage.PHOTO
                    multiPhotoSession != null -> GalleryPage.MULTI
                    showSimilarSearch -> GalleryPage.SIMILAR
                    showVirtualAlbums -> GalleryPage.ALBUMS
                    showCategories -> GalleryPage.CATEGORIES
                    showSimilarGroups || showCleanup -> GalleryPage.CLUSTERS
                    else -> GalleryPage.HOME
                }
                // Move only the current page. Keeping the outgoing page alive would retain
                // its bitmap loads, gestures and upload controls during navigation.
                var previousPage by remember { mutableStateOf(page) }
                val direction = remember(page) { page.depth.compareTo(previousPage.depth) }
                if (previousPage != page) SideEffect { previousPage = page }
                Box(Modifier.fillMaxSize().paosChange(page, direction)) {
                    when (page) {
                        GalleryPage.SETTINGS -> {
                            GalleryModelSettingsScreen(
                                config = uiState.modelConfig,
                                isTesting = uiState.isTestingConnection,
                                testResult = uiState.connectionTestResult,
                                onBack = { showSettings = false },
                                onSave = { baseUrl, modelName, timeoutSec, apiKey ->
                                    val res = controller.saveModelConfig(baseUrl, modelName, timeoutSec, apiKey)
                                    res.onSuccess {
                                        Toast.makeText(this@MainActivity, getString(R.string.settings_saved), Toast.LENGTH_SHORT).show()
                                    }.onFailure { err ->
                                        Toast.makeText(this@MainActivity, err.message ?: "Error", Toast.LENGTH_LONG).show()
                                    }
                                },
                                onTest = { baseUrl, modelName, timeoutSec, apiKey ->
                                    controller.testModelConnection(baseUrl, modelName, timeoutSec, apiKey)
                                },
                                onClearKey = {
                                    controller.clearApiKey().onSuccess {
                                        Toast.makeText(this@MainActivity, getString(R.string.settings_cleared), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        }
                        GalleryPage.INDEX -> {
                            SemanticIndexScreen(
                                state = uiState,
                                onBack = { showSemanticIndex = false },
                                onToggleConsent = { controller.setLocalSemanticIndexEnabled(it) },
                                onDownloadModel = { controller.downloadSemanticModel() },
                                onCancelDownload = { controller.cancelSemanticModelDownload() },
                                onDeleteModel = { controller.deleteSemanticModel() },
                                onIndexAll = { controller.startIndexAllAccessible(forceRebuild = false) },
                                onRebuildAll = { controller.startIndexAllAccessible(forceRebuild = true) },
                                onPause = { controller.pauseIndexing() },
                                onResume = { controller.resumeIndexing() },
                                onCancelIndexing = { controller.cancelIndexing() },
                                onClearIndex = {
                                    controller.clearAllSemanticIndex { count ->
                                        Toast.makeText(
                                            this@MainActivity,
                                            getString(R.string.semantic_cleared_toast, count),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            )
                        }
                        GalleryPage.PHOTO -> {
                            val photo = checkNotNull(selectedPhoto)
                            PhotoDetailViewerScreen(
                                photo = photo,
                                analysis = uiState.selectedAnalysis,
                                categories = uiState.selectedPhotoCategories,
                                photoRepository = app.photoRepository,
                                isAnalyzing = uiState.analyzingPhotoRef == photo.stableRef,
                                analysisError = uiState.analysisError,
                                modelConfig = uiState.modelConfig,
                                activeTask = uiState.activeTask,
                                pendingConfirmPhoto = uiState.pendingConfirmPhoto,
                                onBack = { controller.closePhotoViewer() },
                                onRequestAnalyze = { controller.requestAnalyzeConfirmation(photo) },
                                onFindSimilar = {
                                    controller.findSimilarToPhoto(photo)
                                    controller.closePhotoViewer()
                                    showSimilarSearch = true
                                },
                                onToggleCategory = { cat, include ->
                                    controller.setUserCategoryOverride(photo, cat, include)
                                },
                                onDismissConfirm = { controller.dismissAnalyzeConfirmation() },
                                onConfirmUpload = { goal, question ->
                                    controller.confirmUploadAndAnalyze(goal, question)
                                },
                                onCancelAnalysis = { controller.cancelActiveAnalysis() },
                                onClearAnalysis = { controller.clearAnalysisForPhoto(photo.stableRef) },
                                onOpenSettings = {
                                    controller.dismissAnalyzeConfirmation()
                                    showSettings = true
                                },
                                onReturnToPhoneAgent = returnToPhoneAgent
                            )
                        }
                        GalleryPage.MULTI -> {
                            val session = checkNotNull(multiPhotoSession)
                            MultiPhotoVisionScreen(
                                session = session,
                                modelConfig = uiState.modelConfig,
                                photoRepository = app.photoRepository,
                                onBack = { controller.closeMultiPhotoSession() },
                                onMoveItem = { from, to -> controller.moveMultiPhotoItem(from, to) },
                                onRemoveItem = { ref -> controller.removeMultiPhotoItem(ref) },
                                onGoalChange = { controller.updateMultiPhotoGoal(it) },
                                onQuestionChange = { controller.updateMultiPhotoQuestion(it) },
                                onRequestConfirmUpload = { mode, singleRef ->
                                    controller.requestMultiPhotoUploadConfirmation(mode, singleRef)
                                },
                                onDismissConfirmUpload = { controller.dismissMultiPhotoUploadConfirmation() },
                                onConfirmRun = { retryFailedOnly, singleRef ->
                                    controller.confirmAndRunMultiPhotoAnalysis(
                                        retryFailedOnly = retryFailedOnly,
                                        reanalyzeSingleRef = singleRef
                                    )
                                },
                                onCancelRun = { controller.cancelMultiPhotoAnalysis() },
                                onOpenPhotoByOpaqueId = { opaque -> controller.openPhotoFromMultiSession(opaque) },
                                onOpenSettings = { showSettings = true },
                                onReturnToPhoneAgent = returnToPhoneAgent
                            )
                        }
                        GalleryPage.SIMILAR -> {
                            SimilarPhotosSearchScreen(
                                state = uiState,
                                photoRepository = app.photoRepository,
                                onBack = {
                                    controller.closeSimilarSearch()
                                    showSimilarSearch = false
                                },
                                onFilterChange = { cat, timeQ ->
                                    uiState.similarSearchResponse?.referencePhoto?.let { ref ->
                                        controller.findSimilarToPhoto(ref, categoryFilter = cat, timeFilterQuery = timeQ)
                                    }
                                },
                                onOpenPhoto = { photo -> controller.openPhoto(photo) }
                            )
                        }
                        GalleryPage.ALBUMS -> {
                            VirtualAlbumsScreen(
                                state = uiState,
                                photoRepository = app.photoRepository,
                                onBack = {
                                    controller.openVirtualAlbum(null)
                                    showVirtualAlbums = false
                                },
                                onSelectAlbum = { controller.openVirtualAlbum(it) },
                                onCreateAlbum = { name, desc, theme ->
                                    controller.createVirtualAlbum(name, desc, theme)
                                },
                                onUpdateAlbum = { id, name, desc, theme ->
                                    controller.renameOrUpdateVirtualAlbum(id, name, desc, theme)
                                },
                                onDeleteAlbum = { controller.deleteVirtualAlbum(it) },
                                onRemovePhotoFromAlbum = { aid, ref -> controller.removePhotoFromVirtualAlbum(aid, ref) },
                                onOpenPhoto = { photo -> controller.openPhoto(photo) },
                                onAnalyzeAlbumPhotos = { photos ->
                                    showVirtualAlbums = false
                                    controller.openMultiPhotoSessionWithPhotos(photos)
                                },
                                onUndoChange = { controller.undoAlbumChange(it) }
                            )
                        }
                        GalleryPage.CATEGORIES -> {
                            SmartCategoriesScreen(
                                state = uiState,
                                photoRepository = app.photoRepository,
                                onBack = {
                                    controller.selectSmartCategory(null)
                                    showCategories = false
                                },
                                onRunCategorize = {
                                    controller.startOrganizeScan(runCategorization = true, runClustering = false)
                                },
                                onSelectCategory = { controller.selectSmartCategory(it) },
                                onSelectUncategorized = { controller.selectUncategorized() },
                                onOpenPhoto = { photo -> controller.openPhoto(photo) }
                            )
                        }
                        GalleryPage.CLUSTERS -> {
                            ClusterGroupsScreen(
                                cleanupMode = showCleanup,
                                state = uiState,
                                photoRepository = app.photoRepository,
                                onBack = {
                                    showSimilarGroups = false
                                    showCleanup = false
                                },
                                onStartScan = { rebuild ->
                                    controller.startOrganizeScan(runCategorization = false, runClustering = true, forceRebuild = rebuild)
                                },
                                onPauseScan = { controller.pauseOrganizeScan() },
                                onResumeScan = { controller.resumeOrganizeScan() },
                                onCancelScan = { controller.cancelOrganizeScan() },
                                onClearClusters = { controller.clearAllClusters() },
                                onSelectBestPhoto = { gid, ref -> controller.selectBestPhotoForGroup(gid, ref) },
                                onOpenPhoto = { photo -> controller.openPhoto(photo) }
                            )
                        }
                        GalleryPage.HOME -> {
                            GalleryHomeScreen(
                                state = uiState,
                                photoRepository = app.photoRepository,
                                onSearchChange = { controller.updateSearchQuery(it) },
                                onPhotoClick = { photo ->
                                    if (uiState.selectionMode) {
                                        controller.togglePhotoSelection(photo.stableRef)
                                    } else {
                                        controller.openPhoto(photo)
                                    }
                                },
                                onToggleSelectionMode = { controller.toggleSelectionMode() },
                                onIndexSelected = {
                                    controller.startIndexSelectedPhotos()
                                    showSemanticIndex = true
                                },
                                onAnalyzeSelected = {
                                    controller.startMultiPhotoSessionFromSelection()
                                },
                                onLoadMore = { controller.loadNextPage() },
                                onRequestPermission = launchPermissionRequest,
                                onPickWithSystemPicker = launchSystemPicker,
                                onOpenAppSettings = openAppSettings,
                                onRefresh = { controller.refreshPhotos() },
                                onOpenSemanticIndex = { showSemanticIndex = true },
                                onOpenVirtualAlbums = { showVirtualAlbums = true },
                                onOpenCategories = { showCategories = true },
                                onOpenSimilarGroups = { showSimilarGroups = true },
                                onOpenCleanup = { showCleanup = true },
                                onOpenSettings = { showSettings = true },
                                onOpenLanguage = {
                                    selectedLanguage = AppLocaleManager.currentOption()
                                    showLanguageDialog = true
                                },
                                onClearAllAnalyses = {
                                    controller.clearAllAnalyses { count ->
                                        Toast.makeText(
                                            this@MainActivity,
                                            getString(R.string.status_cleared_records, count),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                                onClaimPendingTask = { controller.claimPendingTask() },
                                onCancelTask = { controller.cancelActiveTask() },
                                onReturnToPhoneAgent = returnToPhoneAgent
                            )
                        }
                    }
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
}
