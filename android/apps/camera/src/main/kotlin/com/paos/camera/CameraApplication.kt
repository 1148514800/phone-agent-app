package com.paos.camera

import android.app.Application
import com.paos.camera.ai.AiCameraModelConfigRepository
import com.paos.camera.ai.AiCameraModelConfigStore
import com.paos.camera.ai.InMemoryAiCameraModelConfigStore
import com.paos.camera.ai.MultimodalPhotographyProvider
import com.paos.camera.ai.OpenAiMultimodalPhotographyProvider
import com.paos.camera.capture.Camera2Controller
import com.paos.camera.capture.CameraSessionBackend
import com.paos.camera.capture.MediaStorePhotoSaver
import com.paos.camera.capture.PhotoSaver
import com.paos.camera.capture.RealCamera2Backend
import com.paos.camera.scanner.AndroidCameraCharacteristicsProvider
import com.paos.camera.scanner.CameraCharacteristicsProvider

/**
 * Independent PAOS AI Camera Application (com.paos.camera, v0.7.0).
 * Holds replaceable camera and cloud AI dependencies so Android Instrumented Tests can inject
 * deterministic Fakes or loopback HTTP providers without touching real hardware or user credentials.
 */
class CameraApplication : Application() {

    @Volatile
    private var controllerOverride: Camera2Controller? = null

    @Volatile
    var autoRequestCameraPermissionOnLaunch: Boolean = true

    private val defaultModelConfigStore: AiCameraModelConfigStore by lazy {
        AiCameraModelConfigStore(this)
    }

    val tasks by lazy { com.paos.camera.agent.CameraTasks(this) }

    private val defaultController: Camera2Controller by lazy {
        Camera2Controller(
            characteristicsProvider = AndroidCameraCharacteristicsProvider(this),
            backend = RealCamera2Backend(this),
            photoSaver = MediaStorePhotoSaver(this),
            tasks = tasks,
            aiModelConfigRepository = defaultModelConfigStore,
            multimodalProvider = OpenAiMultimodalPhotographyProvider(allowLoopbackHttp = false)
        )
    }

    val cameraController: Camera2Controller
        get() = controllerOverride ?: defaultController

    /** Test hook used exclusively by Android instrumented tests to inject Fake camera & AI backends. */
    fun installTestController(
        characteristicsProvider: CameraCharacteristicsProvider,
        backend: CameraSessionBackend,
        photoSaver: PhotoSaver,
        aiModelConfigRepository: AiCameraModelConfigRepository = InMemoryAiCameraModelConfigStore(),
        multimodalProvider: MultimodalPhotographyProvider = OpenAiMultimodalPhotographyProvider(allowLoopbackHttp = true)
    ): Camera2Controller {
        controllerOverride?.shutdown()
        val created = Camera2Controller(
            characteristicsProvider = characteristicsProvider,
            backend = backend,
            photoSaver = photoSaver,
            tasks = tasks,
            aiModelConfigRepository = aiModelConfigRepository,
            multimodalProvider = multimodalProvider
        ).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        controllerOverride = created
        return created
    }

    fun resetTestController() {
        controllerOverride?.shutdown()
        controllerOverride = null
    }
}
