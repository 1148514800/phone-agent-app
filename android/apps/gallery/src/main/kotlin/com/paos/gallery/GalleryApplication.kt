package com.paos.gallery

import android.app.Application
import android.content.Context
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
import com.paos.gallery.model.PhotoAccessCheckResult
import com.paos.gallery.semantic.HybridPhotoSearchEngine
import com.paos.gallery.semantic.LocalSemanticEmbedder
import com.paos.gallery.semantic.OnnxSigLip2Embedder
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import com.paos.gallery.semantic.SemanticIndexEngine
import com.paos.gallery.semantic.SemanticModelManager
import com.paos.gallery.ui.GalleryController
import java.util.UUID

/**
 * Independent PAOS AI Gallery Application (`com.paos.gallery`, v0.2.0).
 * Holds independent Keystore secret storage, Room v2 database (analyses + local semantic embeddings +
 * persisted picker URIs), ONNX Runtime SigLIP 2 embedder, read-only MediaStore repository, and test hooks.
 */
class GalleryApplication : Application() {

    @Volatile
    var autoRequestPhotoPermissionOnLaunch: Boolean = false

    val database: GalleryDatabase by lazy { GalleryDatabase.build(this) }

    val analysisRepository: GalleryAnalysisRepository by lazy { GalleryAnalysisRepository(database) }

    val semanticModelManager: SemanticModelManager by lazy { SemanticModelManager(this) }

    val opaquePhotoTokenMapper: OpaquePhotoTokenMapper by lazy {
        val prefs = getSharedPreferences("paos_gallery_opaque_salt_v1", Context.MODE_PRIVATE)
        val salt = prefs.getString("salt", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("salt", it).commit()
        }
        OpaquePhotoTokenMapper(salt)
    }

    val searchEngine: HybridPhotoSearchEngine by lazy {
        HybridPhotoSearchEngine(tokenMapper = opaquePhotoTokenMapper)
    }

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

    private val defaultEmbedder: LocalSemanticEmbedder by lazy {
        OnnxSigLip2Embedder(modelDirProvider = { semanticModelManager.modelDirectory() })
    }

    @Volatile
    private var embedderOverride: LocalSemanticEmbedder? = null

    val semanticEmbedder: LocalSemanticEmbedder
        get() = embedderOverride ?: defaultEmbedder

    @Volatile
    private var indexEngineOverride: SemanticIndexEngine? = null

    private val defaultIndexEngine: SemanticIndexEngine by lazy {
        SemanticIndexEngine(
            photoRepository = photoRepository,
            analysisRepository = analysisRepository,
            embedderProvider = { semanticEmbedder },
            isConsentGranted = { semanticModelManager.isLocalSemanticIndexEnabled() }
        )
    }

    val semanticIndexEngine: SemanticIndexEngine
        get() = indexEngineOverride ?: defaultIndexEngine

    @Volatile
    private var tasksOverride: GalleryTasks? = null

    private val defaultTasks: GalleryTasks by lazy {
        GalleryTasks(
            context = this,
            db = database,
            photoAccessValidator = { stableRef, versionFingerprint ->
                val pickers = analysisRepository.listPersistedPickerUris()
                photoRepository.checkPhotoVersion(stableRef, versionFingerprint, pickers)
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
            tasks = tasks,
            semanticModelManager = semanticModelManager,
            embedderProvider = { semanticEmbedder },
            semanticIndexEngine = semanticIndexEngine,
            searchEngine = searchEngine,
            opaqueTokenMapper = opaquePhotoTokenMapper
        )
    }

    val galleryController: GalleryController
        get() = controllerOverride ?: defaultController

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) {
            runCatching { semanticEmbedder.releaseVisionSession() }
            runCatching { semanticEmbedder.releaseTextSession() }
        }
    }

    /** Test hook exclusively for Android instrumented tests. */
    fun installTestDependencies(
        photoRepository: PhotoSourceRepository,
        secretStorage: GallerySecretStorage,
        visionProvider: GalleryVisionProvider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true),
        grantCheckerOverride: ((String, Long, String) -> Boolean)? = null,
        embedderOverride: LocalSemanticEmbedder? = null,
        photoAccessValidatorOverride: (suspend (String, String) -> PhotoAccessCheckResult)? = null
    ): GalleryController {
        controllerOverride?.shutdown()
        indexEngineOverride?.shutdown()
        photoRepositoryOverride = photoRepository
        this.embedderOverride = embedderOverride
        val cfgStore = GalleryModelConfigStore(this, secretStorage)
        modelConfigStoreOverride = cfgStore
        val testIndexEngine = SemanticIndexEngine(
            photoRepository = photoRepository,
            analysisRepository = analysisRepository,
            embedderProvider = { this.embedderOverride ?: defaultEmbedder },
            isConsentGranted = { semanticModelManager.isLocalSemanticIndexEnabled() }
        )
        indexEngineOverride = testIndexEngine
        val testTasks = GalleryTasks(
            context = this,
            db = database,
            grantCheckerOverride = grantCheckerOverride,
            photoAccessValidator = photoAccessValidatorOverride ?: { stableRef, versionFingerprint ->
                val pickers = analysisRepository.listPersistedPickerUris()
                photoRepository.checkPhotoVersion(stableRef, versionFingerprint, pickers)
            }
        )
        tasksOverride = testTasks
        val created = GalleryController(
            photoRepository = photoRepository,
            analysisRepository = analysisRepository,
            modelConfigStore = cfgStore,
            visionProvider = visionProvider,
            tasks = testTasks,
            semanticModelManager = semanticModelManager,
            embedderProvider = { this.embedderOverride ?: defaultEmbedder },
            semanticIndexEngine = testIndexEngine,
            searchEngine = searchEngine,
            opaqueTokenMapper = opaquePhotoTokenMapper
        )
        controllerOverride = created
        return created
    }

    fun resetTestDependencies() {
        controllerOverride?.shutdown()
        indexEngineOverride?.shutdown()
        runCatching { embedderOverride?.close() }
        controllerOverride = null
        indexEngineOverride = null
        photoRepositoryOverride = null
        modelConfigStoreOverride = null
        tasksOverride = null
        embedderOverride = null
    }
}
