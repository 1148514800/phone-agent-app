package com.paos.camera

import android.app.Application
import com.paos.camera.capture.Camera2Controller
import com.paos.camera.capture.CameraSessionBackend
import com.paos.camera.capture.MediaStorePhotoSaver
import com.paos.camera.capture.PhotoSaver
import com.paos.camera.capture.RealCamera2Backend
import com.paos.camera.scanner.AndroidCameraCharacteristicsProvider
import com.paos.camera.scanner.CameraCharacteristicsProvider

/**
 * Independent PAOS AI Camera Application (com.paos.camera, v0.1.0).
 * Holds replaceable camera dependencies so Android Instrumented Tests can inject a
 * deterministic FakeCameraProvider without touching real hardware or emulator webcams.
 */
class CameraApplication : Application() {

    @Volatile
    private var controllerOverride: Camera2Controller? = null

    @Volatile
    var autoRequestCameraPermissionOnLaunch: Boolean = true

    private val defaultController: Camera2Controller by lazy {
        Camera2Controller(
            characteristicsProvider = AndroidCameraCharacteristicsProvider(this),
            backend = RealCamera2Backend(this),
            photoSaver = MediaStorePhotoSaver(this)
        )
    }

    val cameraController: Camera2Controller
        get() = controllerOverride ?: defaultController

    /** Test hook used exclusively by Android instrumented tests to inject Fake camera backends. */
    fun installTestController(
        characteristicsProvider: CameraCharacteristicsProvider,
        backend: CameraSessionBackend,
        photoSaver: PhotoSaver
    ): Camera2Controller {
        controllerOverride?.shutdown()
        val created = Camera2Controller(
            characteristicsProvider = characteristicsProvider,
            backend = backend,
            photoSaver = photoSaver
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
