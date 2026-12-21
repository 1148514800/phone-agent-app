package com.paos.gallery

import android.app.Application
import com.paos.gallery.agent.GalleryTasks
import com.paos.gallery.ai.AndroidKeystoreGallerySecretStore
import com.paos.gallery.ai.GalleryModelConfigStore
import com.paos.gallery.ai.GallerySecretStorage
import com.paos.gallery.ai.GalleryVisionProvider
import com.paos.gallery.ai.OpenAiGalleryVisionProvider
import com.paos.gallery.data.GalleryAnalysisRepository
import com.paos.gallery.data.GalleryDatabase
import com.paos.gallery.media.MediaStorePhotoRepository
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.ui.GalleryController

/**
 * Independent PAOS AI Gallery Application (`com.paos.gallery`, v0.1.0).
 * Holds independent Keystore secret storage, Room analysis database, read-only MediaStore repository,
 * and test hooks so Android instrumented tests can inject deterministic fakes without touching user photos.
 */
class GalleryApplication : Application() {

    @Volatile
    var autoRequestPhotoPermissionOnLaunch: Boolean = false

    val database: GalleryDatabase by lazy { GalleryDatabase.build(this) }

    val analysisRepository: GalleryAnalysisRepository by lazy { GalleryAnalysisRepository(database) }

    private val defaultPhotoRepository: PhotoSourceRepository by lazy { MediaStorePhotoRepository(this) }

    @Volatile
    private var photoRepositoryOverride: PhotoSourceRepository? = null

    val photoRepository: PhotoSourceRepository
        get() = photoRepositoryOverride ?: defaultPhotoRepository

    private val defaultSecretStorage: GallerySecretStorage by lazy { AndroidKeystoreGallerySecretStore(this) }

    @Volatile
    private var modelConfigStoreOverride: GalleryModelConfigStore? = null

    private val defaultModelConfigStore: GalleryModelConfigStore by lazy {
        GalleryModelConfigStore(this, defaultSecretStorage)
    }

    val modelConfigStore: GalleryModelConfigStore
        get() = modelConfigStoreOverride ?: defaultModelConfigStore

    @Volatile
    private var tasksOverride: GalleryTasks? = null

    private val defaultTasks: GalleryTasks by lazy {
        GalleryTasks(
            context = this,
            db = database,
            photoAccessValidator = { stableRef, versionFingerprint ->
                val photos = photoRepository.loadAccessiblePhotos(galleryController.currentPickerUris())
                photos.any { it.stableRef == stableRef && it.versionFingerprint == versionFingerprint }
            }
        )
    }

    val tasks: GalleryTasks
        get() = tasksOverride ?: defaultTasks

    @Volatile
    private var controllerOverride: GalleryController? = null

    private val defaultController: GalleryController by lazy {
        GalleryController(
            photoRepository = photoRepository,
            analysisRepository = analysisRepository,
            modelConfigStore = modelConfigStore,
            visionProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = false),
            tasks = tasks
        )
    }

    val galleryController: GalleryController
        get() = controllerOverride ?: defaultController

    /** Test hook exclusively for Android instrumented tests. */
    fun installTestDependencies(
        photoRepository: PhotoSourceRepository,
        secretStorage: GallerySecretStorage,
        visionProvider: GalleryVisionProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true),
        grantCheckerOverride: ((String, Long, String) -> Boolean)? = null
    ): GalleryController {
        controllerOverride?.shutdown()
        photoRepositoryOverride = photoRepository
        val cfgStore = GalleryModelConfigStore(this, secretStorage)
        modelConfigStoreOverride = cfgStore
        val testTasks = GalleryTasks(
            context = this,
            db = database,
            grantCheckerOverride = grantCheckerOverride,
            photoAccessValidator = { stableRef, versionFingerprint ->
                val photos = photoRepository.loadAccessiblePhotos(galleryController.currentPickerUris())
                photos.any { it.stableRef == stableRef && it.versionFingerprint == versionFingerprint }
            }
        )
        tasksOverride = testTasks
        val created = GalleryController(
            photoRepository = photoRepository,
            analysisRepository = analysisRepository,
            modelConfigStore = cfgStore,
            visionProvider = visionProvider,
            tasks = testTasks
        )
        controllerOverride = created
        return created
    }

    fun resetTestDependencies() {
        controllerOverride?.shutdown()
        controllerOverride = null
        photoRepositoryOverride = null
        modelConfigStoreOverride = null
        tasksOverride = null
    }
}
