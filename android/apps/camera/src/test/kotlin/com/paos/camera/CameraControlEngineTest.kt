package com.paos.camera

import com.paos.camera.capture.StillCaptureCorrelator
import com.paos.camera.control.AiExposurePreference
import com.paos.camera.control.AiFocusTarget
import com.paos.camera.control.AiPhotographyPolicy
import com.paos.camera.control.AiWhiteBalanceStrategy
import com.paos.camera.control.CameraControlEngine
import com.paos.camera.control.CameraControlState
import com.paos.camera.control.CameraCoordinateMapper
import com.paos.camera.control.ExposureControlState
import com.paos.camera.control.FocusControlState
import com.paos.camera.control.LensSwitchActualMode
import com.paos.camera.control.LocalExposureFeedbackSolver
import com.paos.camera.control.NormalizedPoint
import com.paos.camera.control.NormalizedRect
import com.paos.camera.control.ParamControlMode
import com.paos.camera.control.ParamVerificationStatus
import com.paos.camera.control.RequestSubmissionState
import com.paos.camera.control.ShootingMode
import com.paos.camera.control.WhiteBalanceControlState
import com.paos.camera.control.WhiteBalanceLockSource
import com.paos.camera.control.WhiteBalancePreset
import com.paos.camera.model.CaptureMetadataStatus
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.model.DeviceBuildInfo
import com.paos.camera.model.FloatRangeInfo
import com.paos.camera.model.FloatSizeInfo
import com.paos.camera.model.InferredLensRole
import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import com.paos.camera.model.RationalInfo
import com.paos.camera.model.RectInfo
import com.paos.camera.model.SizeInfo
import com.paos.camera.scanner.Camera2Constants
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.camera.scanner.CameraCharacteristicsProvider
import com.paos.camera.scanner.RawCameraCharacteristics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for PAOS AI Camera 0.2 parameter control, exposure/ISO linkage,
 * logical multi-camera lens discovery, tap-to-focus sensor coordinate mapping, white balance,
 * closed-loop CaptureResult verification, StillCaptureCorrelator timestamp isolation, and AI policy precedence.
 */
class CameraControlEngineTest {

    private val fakeDevice = DeviceBuildInfo(
        manufacturer = "Xiaomi", brand = "Xiaomi", model = "2410DPN6CC",
        device = "haotian", product = "haotian", androidRelease = "17",
        sdkInt = 37, buildDisplay = "TEST", buildIncremental = "OS4.0.5.0"
    )

    private fun rearLogicalRaw(): RawCameraCharacteristics = RawCameraCharacteristics(
        cameraId = "0",
        lensFacingCode = Camera2Constants.LENS_FACING_BACK,
        hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_3,
        sensorOrientation = 90,
        flashAvailable = true,
        capabilities = setOf(
            Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE,
            Camera2Constants.CAPABILITY_MANUAL_SENSOR,
            Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING,
            Camera2Constants.CAPABILITY_LOGICAL_MULTI_CAMERA
        ),
        physicalCameraIds = listOf("phys_main", "phys_uw", "phys_tele"),
        pixelArraySize = SizeInfo(4096, 3072),
        activeArraySize = RectInfo(0, 0, 4096, 3072),
        exposureTimeRangeNs = LongRangeInfo(48_829L, 1_000_000_000L),
        isoSensitivityRange = IntRangeInfo(50, 3188),
        maxFrameDurationNs = 1_000_000_000L,
        maxAnalogSensitivity = 1600,
        aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_OFF, Camera2Constants.CONTROL_AE_MODE_ON),
        aeCompensationRange = IntRangeInfo(-24, 24),
        aeCompensationStep = RationalInfo(1, 6),
        aeLockAvailable = true,
        maxRegionsAe = 1,
        afAvailableModes = listOf(
            Camera2Constants.CONTROL_AF_MODE_OFF,
            Camera2Constants.CONTROL_AF_MODE_AUTO,
            Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        ),
        minimumFocusDistanceDiopters = 8.333f,
        focusDistanceCalibrationCode = Camera2Constants.FOCUS_CALIBRATION_APPROXIMATE,
        maxRegionsAf = 1,
        awbAvailableModes = listOf(
            Camera2Constants.CONTROL_AWB_MODE_OFF,
            Camera2Constants.CONTROL_AWB_MODE_AUTO,
            Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT,
            Camera2Constants.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            Camera2Constants.CONTROL_AWB_MODE_INCANDESCENT
        ),
        awbLockAvailable = true,
        focalLengthsMm = listOf(6.68f),
        apertures = listOf(1.44f),
        zoomRatioRange = FloatRangeInfo(0.6f, 30.0f),
        maxDigitalZoom = 10.0f,
        jpegSizes = listOf(SizeInfo(4096, 3072)),
        previewSizes = listOf(SizeInfo(1920, 1440)),
        availableRequestKeyNames = setOf(
            Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
            Camera2Constants.KEY_SENSOR_SENSITIVITY,
            Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
            Camera2Constants.KEY_COLOR_CORRECTION_MODE,
            Camera2Constants.KEY_COLOR_CORRECTION_GAINS,
            Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM,
            Camera2Constants.KEY_CONTROL_ZOOM_RATIO
        ),
        availableResultKeyNames = setOf(
            Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
            Camera2Constants.KEY_SENSOR_SENSITIVITY,
            Camera2Constants.KEY_LENS_FOCUS_DISTANCE
        )
    )

    private fun physMainRaw() = rearLogicalRaw().copy(
        cameraId = "phys_main",
        physicalCameraIds = emptyList(),
        capabilities = setOf(
            Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE,
            Camera2Constants.CAPABILITY_MANUAL_SENSOR,
            Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING
        ),
        focalLengthsMm = listOf(6.68f),
        isoSensitivityRange = IntRangeInfo(50, 3188),
        minimumFocusDistanceDiopters = 8.333f
    )

    private fun physUltraWideRaw() = physMainRaw().copy(
        cameraId = "phys_uw",
        focalLengthsMm = listOf(2.16f),
        isoSensitivityRange = IntRangeInfo(50, 3200),
        minimumFocusDistanceDiopters = 20.0f
    )

    private fun physTeleRaw() = physMainRaw().copy(
        cameraId = "phys_tele",
        focalLengthsMm = listOf(19.4f),
        isoSensitivityRange = IntRangeInfo(50, 1119),
        maxAnalogSensitivity = 800,
        minimumFocusDistanceDiopters = 3.333f
    )

    private fun fixedFocusFrontRaw() = rearLogicalRaw().copy(
        cameraId = "1",
        lensFacingCode = Camera2Constants.LENS_FACING_FRONT,
        sensorOrientation = 270,
        physicalCameraIds = emptyList(),
        capabilities = setOf(
            Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE,
            Camera2Constants.CAPABILITY_MANUAL_SENSOR,
            Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING
        ),
        exposureTimeRangeNs = LongRangeInfo(25_002L, 409_629_081L),
        isoSensitivityRange = IntRangeInfo(50, 800),
        afAvailableModes = listOf(Camera2Constants.CONTROL_AF_MODE_OFF),
        minimumFocusDistanceDiopters = 0.0f,
        maxRegionsAf = 0,
        focalLengthsMm = listOf(2.84f),
        zoomRatioRange = FloatRangeInfo(1.0f, 4.0f)
    )

    private fun scanTestDevice() = CameraCapabilityEvaluator.scanDevice(
        object : CameraCharacteristicsProvider {
            override fun deviceBuildInfo(): DeviceBuildInfo = fakeDevice
            override fun listAccessibleCameraIds(): List<String> = listOf("0", "1")
            override fun readCameraCharacteristics(cameraId: String): RawCameraCharacteristics = when (cameraId) {
                "0" -> rearLogicalRaw()
                "1" -> fixedFocusFrontRaw()
                "phys_main" -> physMainRaw()
                "phys_uw" -> physUltraWideRaw()
                "phys_tele" -> physTeleRaw()
                else -> RawCameraCharacteristics(cameraId, queryError = "unknown")
            }
        },
        appVersion = "0.2.0"
    )

    @Test
    fun c01_autoToProSmoothSeedingFullManualClampingAndLongExposureWarning() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")
        val telemetry = CaptureResultSnapshot(
            sensorExposureTimeNs = 16_666_666L,
            sensorSensitivityIso = 400,
            timestampIso = "2026-12-15T10:00:00Z"
        )

        // Smooth seeding from real CaptureResult
        val seeded = CameraControlEngine.seedManualExposureFromTelemetry(ExposureControlState(), telemetry, bounds)
        assertEquals(16_666_666L, seeded.targetShutterNs)
        assertEquals(400, seeded.targetIso)

        // Request shutter beyond 1.0s ceiling (e.g. 5s) -> clamped to 1.0s + longExposurePreviewWarning=true
        val state = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.MANUAL,
                targetShutterNs = 5_000_000_000L,
                isoMode = ParamControlMode.MANUAL,
                targetIso = 6400
            ),
            activeBounds = bounds
        )
        val resolved = CameraControlEngine.resolveRequestParams(state, raw, unit, telemetry)
        assertEquals(Camera2Constants.CONTROL_AE_MODE_OFF, resolved.aeMode)
        assertEquals("FULL_MANUAL", resolved.exposureLinkageMode)
        assertEquals(1_000_000_000L, resolved.sensorExposureTimeNs)
        assertEquals(3188, resolved.sensorSensitivityIso)
        assertTrue(resolved.shutterClamped)
        assertTrue(resolved.isoClamped)
        assertTrue(resolved.longExposurePreviewWarning)
        assertTrue(resolved.digitalGainWarning) // 3188 > maxAnalogSensitivity (1600)
        assertEquals(1_000_000_000L, resolved.sensorFrameDurationNs)
    }

    @Test
    fun c02_shutterPriorityAndIsoPriorityLinkagePreventAeOverwritingLockedParam() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")
        // Baseline auto exposure: 1/100s (10ms) @ ISO 200 -> EV product = 2,000,000,000
        val baseline = CaptureResultSnapshot(
            sensorExposureTimeNs = 10_000_000L,
            sensorSensitivityIso = 200,
            timestampIso = "2026-12-15T10:00:00Z"
        )

        // 1. Shutter locked at 1/200s (5ms) with ISO AUTO -> must use AE_OFF and solve ISO = 400!
        val shutterPriorityState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.LOCKED,
                targetShutterNs = 5_000_000L,
                isoMode = ParamControlMode.AUTO
            ),
            activeBounds = bounds
        )
        val spResolved = CameraControlEngine.resolveRequestParams(shutterPriorityState, raw, unit, baseline)
        assertEquals(Camera2Constants.CONTROL_AE_MODE_OFF, spResolved.aeMode)
        assertEquals("SHUTTER_PRIORITY", spResolved.exposureLinkageMode)
        assertEquals(5_000_000L, spResolved.sensorExposureTimeNs)
        assertEquals(400, spResolved.sensorSensitivityIso)

        // 2. ISO locked at 100 with Shutter AUTO -> must use AE_OFF and solve Shutter = 20ms (1/50s)!
        val isoPriorityState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.AUTO,
                isoMode = ParamControlMode.LOCKED,
                targetIso = 100
            ),
            activeBounds = bounds
        )
        val ipResolved = CameraControlEngine.resolveRequestParams(isoPriorityState, raw, unit, baseline)
        assertEquals(Camera2Constants.CONTROL_AE_MODE_OFF, ipResolved.aeMode)
        assertEquals("ISO_PRIORITY", ipResolved.exposureLinkageMode)
        assertEquals(20_000_000L, ipResolved.sensorExposureTimeNs)
        assertEquals(100, ipResolved.sensorSensitivityIso)
    }

    @Test
    fun c03_evCompensationAppliesInAutoAndShiftsExposureInPriorityLinkage() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")
        val baseline = CaptureResultSnapshot(sensorExposureTimeNs = 10_000_000L, sensorSensitivityIso = 200, timestampIso = "t")

        // +6 steps at 1/6 EV step = +1.0 EV -> doubles solved ISO from 200 to 400 when shutter locked at 10ms
        val spWithEv = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.LOCKED,
                targetShutterNs = 10_000_000L,
                isoMode = ParamControlMode.AUTO,
                evCompensationSteps = 6
            ),
            activeBounds = bounds
        )
        val res = CameraControlEngine.resolveRequestParams(spWithEv, raw, unit, baseline)
        assertEquals(400, res.sensorSensitivityIso)

        // In Auto AE, EV compensation passes through CONTROL_AE_EXPOSURE_COMPENSATION
        val autoWithEv = CameraControlState(
            shootingMode = ShootingMode.AUTO,
            exposure = ExposureControlState(evCompensationSteps = -6),
            activeBounds = bounds
        )
        val autoRes = CameraControlEngine.resolveRequestParams(autoWithEv, raw, unit, baseline)
        assertEquals(Camera2Constants.CONTROL_AE_MODE_ON, autoRes.aeMode)
        assertEquals(-6, autoRes.aeExposureCompensation)
    }

    @Test
    fun c04_logicalMultiCameraLensDiscoveryAndTelephotoIsoReclamping() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()

        val targets = CameraControlEngine.discoverLogicalLensTargets(unit, raw)
        assertEquals(3, targets.size)
        assertEquals(InferredLensRole.ULTRA_WIDE, targets[0].role)
        assertEquals("phys_uw", targets[0].expectedPhysicalCameraId)
        assertTrue(targets[0].zoomRatio <= 0.7f)
        assertEquals(InferredLensRole.MAIN, targets[1].role)
        assertEquals(1.0f, targets[1].zoomRatio, 0.01f)
        assertEquals(InferredLensRole.TELEPHOTO, targets[2].role)
        assertEquals("phys_tele", targets[2].expectedPhysicalCameraId)
        assertTrue(targets[2].zoomRatio > 2.5f)

        // Switching active physical lens to Telephoto MUST clamp ISO from 2800 down to 1119 and focus to 3.333D!
        val teleBounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_tele")
        assertEquals(IntRangeInfo(50, 1119), teleBounds.isoSensitivityRange)
        assertEquals(3.333f, teleBounds.minimumFocusDistanceDiopters, 0.01f)

        val mainState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(isoMode = ParamControlMode.MANUAL, targetIso = 2800),
            focus = FocusControlState(mode = ParamControlMode.MANUAL, targetFocusDistanceDiopters = 8.0f)
        )
        val clamped = CameraControlEngine.clampStateToBounds(mainState, teleBounds)
        assertEquals(1119, clamped.exposure.targetIso)
        assertEquals(3.333f, clamped.focus.targetFocusDistanceDiopters!!, 0.01f)
    }

    @Test
    fun c05_fixedFocusFrontLensDisablesManualFocusAndTapToFocus() {
        val report = scanTestDevice()
        val frontUnit = report.cameras.first { it.cameraId == "1" }
        val frontRaw = fixedFocusFrontRaw()
        val frontBounds = CameraControlEngine.computeActiveLensBounds(frontUnit, frontRaw)

        assertFalse(frontBounds.supportsManualFocus)
        assertFalse(frontBounds.supportsTapToFocus)
        assertEquals(IntRangeInfo(50, 800), frontBounds.isoSensitivityRange)

        val manualFocusAttempt = CameraControlState(
            shootingMode = ShootingMode.PRO,
            focus = FocusControlState(mode = ParamControlMode.MANUAL, targetFocusDistanceDiopters = 2.0f),
            activeBounds = frontBounds
        )
        val clamped = CameraControlEngine.clampStateToBounds(manualFocusAttempt, frontBounds)
        assertEquals(ParamControlMode.AUTO, clamped.focus.mode)
        assertNull(clamped.focus.targetFocusDistanceDiopters)

        val resolved = CameraControlEngine.resolveRequestParams(manualFocusAttempt, frontRaw, frontUnit, null)
        assertTrue(resolved.focusUnsupported)
        assertNull(resolved.lensFocusDistanceDiopters)
    }

    @Test
    fun c06_tapToFocusCoordinateMappingStaysStrictlyWithinSensorActiveArray() {
        val active = RectInfo(0, 0, 4096, 3072)
        // Center tap stays centered across all rotations & zoom ratios
        for (rot in listOf(0, 90, 180, 270)) {
            for (front in listOf(false, true)) {
                val rect = CameraControlEngine.mapPreviewTapToMeteringRect(
                    tap = NormalizedPoint(0.5f, 0.5f),
                    activeArray = active,
                    sensorOrientation = if (front) 270 else 90,
                    displayRotationDegrees = rot,
                    isFrontFacing = front,
                    zoomRatio = 2.0f
                )
                assertTrue(rect.left >= 0 && rect.right <= 4096 && rect.left < rect.right)
                assertTrue(rect.top >= 0 && rect.bottom <= 3072 && rect.top < rect.bottom)
                val cx = (rect.left + rect.right) / 2
                val cy = (rect.top + rect.bottom) / 2
                assertTrue("Center tap X should be near 2048, got $cx", kotlin.math.abs(cx - 2048) < 100)
                assertTrue("Center tap Y should be near 1536, got $cy", kotlin.math.abs(cy - 1536) < 100)
            }
        }

        // Corner tap clamps cleanly inside active array without negative/overflow coords
        val corner = CameraControlEngine.mapPreviewTapToMeteringRect(
            tap = NormalizedPoint(0.0f, 1.0f),
            activeArray = active,
            sensorOrientation = 90,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            zoomRatio = 1.0f
        )
        assertTrue(corner.left >= 0 && corner.right <= 4096 && corner.top >= 0 && corner.bottom <= 3072)
    }

    @Test
    fun c07_whiteBalancePresetsAwbLockAndApproximateKelvinCurve() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")

        // Preset DAYLIGHT
        val presetRes = CameraControlEngine.resolveRequestParams(
            CameraControlState(
                shootingMode = ShootingMode.PRO,
                whiteBalance = WhiteBalanceControlState(mode = ParamControlMode.AUTO, preset = WhiteBalancePreset.DAYLIGHT),
                activeBounds = bounds
            ),
            raw, unit, null
        )
        assertEquals(Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT, presetRes.awbMode)
        assertNull(presetRes.colorCorrectionGainsRgbg)

        // Hardware AWB Lock (avoids color jump)
        val lockRes = CameraControlEngine.resolveRequestParams(
            CameraControlState(
                shootingMode = ShootingMode.PRO,
                whiteBalance = WhiteBalanceControlState(mode = ParamControlMode.LOCKED),
                activeBounds = bounds
            ),
            raw, unit, null
        )
        assertEquals(Camera2Constants.CONTROL_AWB_MODE_AUTO, lockRes.awbMode)
        assertEquals(true, lockRes.awbLock)

        // Manual Approximate Kelvin -> AWB_OFF + TRANSFORM_MATRIX + RGBG gains + honest approximate flag
        val warmGains = CameraControlEngine.approximateKelvinToRgbgGains(7000)
        val coolGains = CameraControlEngine.approximateKelvinToRgbgGains(3200)
        assertTrue("Warmer Kelvin must boost R/B ratio over cooler Kelvin", warmGains[0] / warmGains[3] > coolGains[0] / coolGains[3])

        val manualWbRes = CameraControlEngine.resolveRequestParams(
            CameraControlState(
                shootingMode = ShootingMode.PRO,
                whiteBalance = WhiteBalanceControlState(mode = ParamControlMode.MANUAL, targetApproximateKelvin = 6500),
                activeBounds = bounds
            ),
            raw, unit, null
        )
        assertEquals(Camera2Constants.CONTROL_AWB_MODE_OFF, manualWbRes.awbMode)
        assertEquals(Camera2Constants.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX, manualWbRes.colorCorrectionMode)
        assertNotNull(manualWbRes.colorCorrectionGainsRgbg)
        assertNotNull(manualWbRes.colorCorrectionTransformMatrix3x3)
        assertTrue(manualWbRes.wbIsApproximateKelvin)
    }

    @Test
    fun c08_closedLoopVerificationDistinguishesAppliedClampedMismatchUnverifiedAndLensMode() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val targets = CameraControlEngine.discoverLogicalLensTargets(unit, raw)
        val teleTarget = targets.first { it.role == InferredLensRole.TELEPHOTO }
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_tele")

        val state = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.MANUAL,
                targetShutterNs = 10_000_000L,
                isoMode = ParamControlMode.MANUAL,
                targetIso = 2000 // Will clamp to 1119 on Telephoto!
            ),
            focus = FocusControlState(mode = ParamControlMode.MANUAL, targetFocusDistanceDiopters = 2.0f),
            selectedLensTargetId = teleTarget.targetId,
            requestedZoomRatio = teleTarget.zoomRatio,
            availableLensTargets = targets,
            activeBounds = bounds
        )
        val resolved = CameraControlEngine.resolveRequestParams(state, raw, unit, null)

        // Case 1: Hardware applied shutter (within quantization), clamped ISO 1119, ignored focus (returned 0.1D), confirmed optical phys_tele
        val actual = CaptureResultSnapshot(
            sensorExposureTimeNs = 10_020_000L, // within 6% tolerance
            sensorSensitivityIso = 1120,         // within tolerance of clamped 1119
            lensFocusDistanceDiopters = 0.1f,    // mismatch against requested 2.0D
            activePhysicalCameraId = "phys_tele",
            zoomRatio = teleTarget.zoomRatio,
            timestampIso = "t"
        )
        val ver = CameraControlEngine.verifyAgainstCaptureResult(state, resolved, actual)
        assertEquals(com.paos.camera.control.ParamVerificationStatus.APPLIED, ver.shutter.status)
        assertEquals(com.paos.camera.control.ParamVerificationStatus.CLAMPED, ver.iso.status)
        assertEquals(com.paos.camera.control.ParamVerificationStatus.IGNORED_OR_MISMATCH, ver.focus.status)
        assertEquals(LensSwitchActualMode.OPTICAL_PHYSICAL_CONFIRMED, ver.lensSwitchMode)

        // Case 2: Hardware remained on phys_main despite requesting phys_tele -> DIGITAL_ZOOM_ONLY!
        val digitalVer = CameraControlEngine.verifyAgainstCaptureResult(
            state, resolved, actual.copy(activePhysicalCameraId = "phys_main")
        )
        assertEquals(LensSwitchActualMode.DIGITAL_ZOOM_ONLY, digitalVer.lensSwitchMode)

        // Case 3: Null CaptureResult -> strictly UNVERIFIED (never fake APPLIED!)
        val missingVer = CameraControlEngine.verifyAgainstCaptureResult(state, resolved, null)
        assertFalse(missingVer.captureMetadataAvailable)
        assertEquals(com.paos.camera.control.ParamVerificationStatus.UNVERIFIED, missingVer.shutter.status)
        assertEquals(com.paos.camera.control.ParamVerificationStatus.UNVERIFIED, missingVer.iso.status)
        assertEquals(LensSwitchActualMode.UNVERIFIED, missingVer.lensSwitchMode)
    }

    @Test
    fun c09_stillCaptureCorrelatorRejectsLateTimedOutJpegAndMatchesExactSensorTimestamp() {
        val corr = StillCaptureCorrelator()

        // Capture #1 registers in sessionGen=1, starts at ts=1000, then TIMES OUT before JPEG arrives!
        corr.registerCapture(captureId = 1L, sessionGeneration = 1L, width = 4096, height = 3072, jpegOrientation = 90)
        corr.onCaptureStarted(sessionGeneration = 1L, captureId = 1L, sensorTimestampNs = 1000L)
        val timeoutRes = corr.onTimeout(captureId = 1L)
        assertNotNull(timeoutRes)
        assertTrue(timeoutRes!!.isFailure)

        // Capture #2 starts at ts=2000
        corr.registerCapture(captureId = 2L, sessionGeneration = 1L, width = 4096, height = 3072, jpegOrientation = 90)
        corr.onCaptureStarted(sessionGeneration = 1L, captureId = 2L, sensorTimestampNs = 2000L)

        // Late JPEG from timed-out Capture #1 (ts=1000) arrives NOW -> MUST NOT attach to Capture #2!
        val staleMatch = corr.onImageAvailable(sessionGeneration = 1L, imageTimestampNs = 1000L, jpegBytes = byteArrayOf(1, 1, 1))
        assertNull("Late JPEG from timed-out capture #1 MUST NOT match capture #2!", staleMatch)

        // Capture #2's metadata and real JPEG (ts=2000) arrive -> matches exact capture #2 bytes!
        val snap2 = CaptureResultSnapshot(sensorTimestampNs = 2000L, sensorSensitivityIso = 320, timestampIso = "t2")
        assertNull(corr.onCaptureCompleted(sessionGeneration = 1L, captureId = 2L, sensorTimestampNs = 2000L, snapshot = snap2))
        val matched = corr.onImageAvailable(sessionGeneration = 1L, imageTimestampNs = 2000L, jpegBytes = byteArrayOf(2, 2, 2))
        assertNotNull(matched)
        assertEquals(2L, matched!!.captureId)
        assertEquals(2000L, matched.sensorTimestampNs)
        assertEquals(320, matched.captureMetadata?.sensorSensitivityIso)
        assertEquals(CaptureMetadataStatus.MATCHED_EXACT, matched.captureMetadataStatus)
        assertEquals(2.toByte(), matched.jpegBytes[0])
    }

    @Test
    fun c10_stillCaptureCorrelatorTimeoutWithJpegMarksMetadataUnavailableNeverFaked() {
        val corr = StillCaptureCorrelator()
        corr.registerCapture(captureId = 10L, sessionGeneration = 3L, width = 4096, height = 3072, jpegOrientation = 90)
        corr.onCaptureStarted(sessionGeneration = 3L, captureId = 10L, sensorTimestampNs = 9999L)
        // JPEG arrives with exact timestamp, but TotalCaptureResult never arrives before timeout
        assertNull(corr.onImageAvailable(sessionGeneration = 3L, imageTimestampNs = 9999L, jpegBytes = byteArrayOf(7, 8, 9)))
        val res = corr.onTimeout(captureId = 10L)!!
        assertTrue(res.isSuccess)
        val out = res.getOrThrow()
        assertNull("Missing CaptureResult MUST remain null (never preview fallback)", out.captureMetadata)
        assertEquals(CaptureMetadataStatus.UNAVAILABLE_TIMEOUT, out.captureMetadataStatus)
        assertEquals(9999L, out.sensorTimestampNs)
    }

    @Test
    fun c11_aiPhotographyPolicyStrictlyHonorsUserLockedParametersOverAiSuggestions() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")
        val targets = CameraControlEngine.discoverLogicalLensTargets(unit, raw)

        // User explicitly LOCKED shutter (1/500s) and focus (3.0D), left ISO & WB unlocked
        val userState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.LOCKED,
                targetShutterNs = 2_000_000L,
                isoMode = ParamControlMode.AUTO
            ),
            focus = FocusControlState(
                mode = ParamControlMode.LOCKED,
                targetFocusDistanceDiopters = 3.0f
            ),
            whiteBalance = WhiteBalanceControlState(mode = ParamControlMode.AUTO),
            availableLensTargets = targets,
            activeBounds = bounds
        )

        val aiPolicy = AiPhotographyPolicy(
            preferredShutterNs = 500_000_000L, // AI wants 0.5s — MUST BE REJECTED (user locked shutter!)
            preferredIso = 800,                // Unlocked — MUST APPLY!
            focusTarget = AiFocusTarget.INFINITY, // AI wants infinity — MUST BE REJECTED (user locked focus!)
            wbStrategy = AiWhiteBalanceStrategy.WARM, // No AWB matrix supplied, retain automatic color.
            exposurePreference = AiExposurePreference.LONG_EXPOSURE,
            rationale = "Night scene suggestion"
        )

        val res = CameraControlEngine.applyAiPolicy(userState, aiPolicy, unit, raw)
        assertTrue("shutter" in res.lockedOverridesSkipped)
        assertTrue("focus" in res.lockedOverridesSkipped)
        // User locked values strictly preserved
        assertEquals(ParamControlMode.LOCKED, res.updatedState.exposure.shutterMode)
        assertEquals(2_000_000L, res.updatedState.exposure.targetShutterNs)
        assertEquals(ParamControlMode.LOCKED, res.updatedState.focus.mode)
        assertEquals(3.0f, res.updatedState.focus.targetFocusDistanceDiopters!!, 0.001f)
        // Unlocked AI suggestions applied cleanly
        assertEquals(ParamControlMode.MANUAL, res.updatedState.exposure.isoMode)
        assertEquals(800, res.updatedState.exposure.targetIso)
        assertEquals(ParamControlMode.AUTO, res.updatedState.whiteBalance.mode)
        assertNull(res.updatedState.whiteBalance.targetApproximateKelvin)
    }

    @Test
    fun c12_logicalLensTargetsUseSensorPhysicalSizeForTrueEquivalentZoom() {
        // Different physical sensor sizes across Main / Ultra-Wide / Periscope Telephoto:
        // Main 6.68mm on 9.806x7.354mm, UW 2.16mm on 5.222x3.932mm (~0.6x), Tele 19.4mm on 5.734x4.301mm (~5.0x)
        val base = rearLogicalRaw()
        val mainRaw = base.copy(
            cameraId = "phys_m",
            physicalCameraIds = emptyList(),
            focalLengthsMm = listOf(6.68f),
            sensorPhysicalSizeMm = FloatSizeInfo(9.805824f, 7.354368f)
        )
        val uwRaw = base.copy(
            cameraId = "phys_uw",
            physicalCameraIds = emptyList(),
            focalLengthsMm = listOf(2.16f),
            sensorPhysicalSizeMm = FloatSizeInfo(5.2224f, 3.93216f)
        )
        val teleRaw = base.copy(
            cameraId = "phys_tele",
            physicalCameraIds = emptyList(),
            focalLengthsMm = listOf(19.4f),
            isoSensitivityRange = IntRangeInfo(50, 1119),
            sensorPhysicalSizeMm = FloatSizeInfo(5.7344f, 4.3008f)
        )
        val logicalRaw = base.copy(
            cameraId = "0",
            physicalCameraIds = listOf("phys_m", "phys_uw", "phys_tele"),
            focalLengthsMm = listOf(6.68f),
            sensorPhysicalSizeMm = FloatSizeInfo(9.805824f, 7.354368f)
        )
        val provider = object : CameraCharacteristicsProvider {
            override fun deviceBuildInfo() = DeviceBuildInfo("OEM", "B", "M", "D", "P", "15", 35, "D", "1")
            override fun listAccessibleCameraIds() = listOf("0")
            override fun readCameraCharacteristics(cameraId: String) = when (cameraId) {
                "0" -> logicalRaw
                "phys_m" -> mainRaw
                "phys_uw" -> uwRaw
                "phys_tele" -> teleRaw
                else -> error("Unknown $cameraId")
            }
        }
        val report = CameraCapabilityEvaluator.scanDevice(provider, "0.2.0")
        val unit = report.cameras.first { it.cameraId == "0" }
        val targets = CameraControlEngine.discoverLogicalLensTargets(unit, logicalRaw)

        assertEquals(3, targets.size)
        assertEquals(InferredLensRole.ULTRA_WIDE, targets[0].role)
        assertEquals(0.6f, targets[0].zoomRatio, 0.02f)
        assertEquals("0.6x", targets[0].labelZoomText)

        assertEquals(InferredLensRole.MAIN, targets[1].role)
        assertEquals(1.0f, targets[1].zoomRatio, 0.01f)
        assertEquals("1x", targets[1].labelZoomText)

        assertEquals(InferredLensRole.TELEPHOTO, targets[2].role)
        assertEquals(5.0f, targets[2].zoomRatio, 0.02f)
        assertEquals("5x", targets[2].labelZoomText)
    }

    @Test
    fun c13_nativeAePriorityModeSelectedWhenHardwareDeclaresSupport() {
        val raw = rearLogicalRaw().copy(
            aeAvailablePriorityModes = listOf(
                Camera2Constants.CONTROL_AE_PRIORITY_MODE_OFF,
                Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY,
                Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY
            ),
            availableRequestKeyNames = rearLogicalRaw().availableRequestKeyNames + Camera2Constants.KEY_CONTROL_AE_PRIORITY_MODE
        )
        val unit = CameraCapabilityEvaluator.evaluateCameraUnit(raw)
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw)
        assertTrue(bounds.supportsNativeShutterPriority)
        assertTrue(bounds.supportsNativeIsoPriority)

        val spState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.LOCKED,
                targetShutterNs = 2_000_000L,
                isoMode = ParamControlMode.AUTO,
                evCompensationSteps = 6
            ),
            activeBounds = bounds
        )
        val spResolved = CameraControlEngine.resolveRequestParams(spState, raw, unit, null)
        assertEquals("NATIVE_SHUTTER_PRIORITY", spResolved.exposureLinkageMode)
        assertEquals(Camera2Constants.CONTROL_AE_MODE_ON, spResolved.aeMode)
        assertEquals(Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY, spResolved.aePriorityMode)
        assertEquals(2_000_000L, spResolved.sensorExposureTimeNs)
        assertNull(spResolved.sensorSensitivityIso)
        assertEquals(6, spResolved.aeExposureCompensation)
        assertFalse(spResolved.requiresLumaFeedback)

        val ipState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.AUTO,
                isoMode = ParamControlMode.LOCKED,
                targetIso = 200,
                evCompensationSteps = -6
            ),
            activeBounds = bounds
        )
        val ipResolved = CameraControlEngine.resolveRequestParams(ipState, raw, unit, null)
        assertEquals("NATIVE_ISO_PRIORITY", ipResolved.exposureLinkageMode)
        assertEquals(Camera2Constants.CONTROL_AE_MODE_ON, ipResolved.aeMode)
        assertEquals(Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY, ipResolved.aePriorityMode)
        assertEquals(200, ipResolved.sensorSensitivityIso)
        assertNull(ipResolved.sensorExposureTimeNs)
        assertEquals(-6, ipResolved.aeExposureCompensation)
        assertFalse(ipResolved.requiresLumaFeedback)
    }

    @Test
    fun c14_localExposureFeedbackSolverConvergesWithoutOscillationForShutterAndIsoPriority() {
        val solver = LocalExposureFeedbackSolver()
        val sRange = LongRangeInfo(48_829L, 1_000_000_000L)
        val iRange = IntRangeInfo(50, 3188)

        var iso = 100
        var now = 1000L
        var updates = 0
        for (step in 0 until 6) {
            val simLinear = (0.023 * (iso / 100.0)).coerceIn(0.005, 0.99)
            val simLuma = Math.pow(simLinear, 1.0 / 2.2).toFloat()
            val dec = solver.evaluate(
                mode = LocalExposureFeedbackSolver.PriorityMode.SHUTTER_PRIORITY,
                measuredLuma01 = simLuma,
                currentActualShutterNs = 4_000_000L,
                currentActualIso = iso,
                currentSubmittedShutterNs = 4_000_000L,
                currentSubmittedIso = iso,
                evBiasStops = 0.0,
                shutterRange = sRange,
                isoRange = iRange,
                nowMs = now
            )
            assertEquals("Locked shutter MUST NEVER change", 4_000_000L, dec.nextShutterNs)
            if (dec.shouldUpdate) {
                iso = dec.nextIso
                updates++
            }
            now += 400L
        }
        assertTrue("ISO should rise significantly in dark scene (got $iso)", iso in 600..950)
        assertTrue("Should converge in <= 5 steps without oscillating (updates=$updates)", updates in 2..5)

        solver.reset()
        var shutter = 50_000_000L
        now = 10_000L
        for (step in 0 until 6) {
            val simLinear = (0.72 * (shutter / 50_000_000.0)).coerceIn(0.005, 0.99)
            val simLuma = Math.pow(simLinear, 1.0 / 2.2).toFloat()
            val dec = solver.evaluate(
                mode = LocalExposureFeedbackSolver.PriorityMode.ISO_PRIORITY,
                measuredLuma01 = simLuma,
                currentActualShutterNs = shutter,
                currentActualIso = 200,
                currentSubmittedShutterNs = shutter,
                currentSubmittedIso = 200,
                evBiasStops = 0.0,
                shutterRange = sRange,
                isoRange = iRange,
                nowMs = now
            )
            assertEquals("Locked ISO MUST NEVER change", 200, dec.nextIso)
            if (dec.shouldUpdate) shutter = dec.nextShutterNs
            now += 500L
        }
        assertTrue("Shutter should shorten near ~12.5ms in bright scene (got ${shutter}ns)", shutter in 9_000_000L..17_000_000L)
    }

    @Test
    fun c15_manualWhiteBalanceLockPreservesManualColorCorrectionAndHardwareCcmNeverRevertsToAwb() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")
        val realHardwareCcm = listOf(1.62f, -0.51f, -0.11f, -0.18f, 1.35f, -0.17f, 0.04f, -0.44f, 1.40f)
        val manualGains = CameraControlEngine.approximateKelvinToRgbgGains(3400)

        val lockedManualWbState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            whiteBalance = WhiteBalanceControlState(
                mode = ParamControlMode.LOCKED,
                lockSource = WhiteBalanceLockSource.MANUAL_CC,
                targetApproximateKelvin = 3400,
                targetGainsRgbg = manualGains,
                targetTransform3x3 = realHardwareCcm
            ),
            activeBounds = bounds
        )
        val resolved = CameraControlEngine.resolveRequestParams(
            state = lockedManualWbState,
            raw = raw,
            unit = unit,
            baselineAutoTelemetry = null,
            lastAutoWbTransform3x3 = realHardwareCcm
        )
        assertEquals(Camera2Constants.CONTROL_AWB_MODE_OFF, resolved.awbMode)
        assertNull(resolved.awbLock)
        assertEquals(Camera2Constants.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX, resolved.colorCorrectionMode)
        assertEquals(manualGains, resolved.colorCorrectionGainsRgbg)
        assertEquals(realHardwareCcm, resolved.colorCorrectionTransformMatrix3x3)
        assertEquals(WhiteBalanceLockSource.MANUAL_CC, resolved.wbLockSource)
        assertTrue(resolved.wbIsApproximateKelvin)

        val ver = CameraControlEngine.verifyAgainstCaptureResult(
            state = lockedManualWbState,
            resolved = resolved,
            actual = CaptureResultSnapshot(
                awbMode = "OFF",
                colorCorrectionGainsRgbg = manualGains,
                timestampIso = "t"
            )
        )
        assertEquals(ParamVerificationStatus.APPLIED, ver.whiteBalance.status)
    }

    @Test
    fun c16_autoWhiteBalanceLockPreservesAwbLockDistinctFromManualLock() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")

        val autoLockedState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            whiteBalance = WhiteBalanceControlState(
                mode = ParamControlMode.LOCKED,
                lockSource = WhiteBalanceLockSource.AUTO_AWB
            ),
            activeBounds = bounds
        )
        val resolved = CameraControlEngine.resolveRequestParams(autoLockedState, raw, unit, null)
        assertEquals(Camera2Constants.CONTROL_AWB_MODE_AUTO, resolved.awbMode)
        assertEquals(true, resolved.awbLock)
        assertNull(resolved.colorCorrectionGainsRgbg)
        assertEquals(WhiteBalanceLockSource.AUTO_AWB, resolved.wbLockSource)
    }

    @Test
    fun c17_coordinateMapperPreventsDoubleZoomCropUnderControlZoomRatioAndHandlesViewfinderCenterCrop() {
        val activeArray = RectInfo(0, 0, 4096, 3072)

        val rect1x = CameraCoordinateMapper.imageNormalizedPointToMeteringRect(
            imagePoint = NormalizedPoint(0.1f, 0.1f),
            activeArray = activeArray,
            sensorOrientation = 90,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            usesControlZoomRatio = true,
            zoomRatio = 1.0f
        )
        val rect5x = CameraCoordinateMapper.imageNormalizedPointToMeteringRect(
            imagePoint = NormalizedPoint(0.1f, 0.1f),
            activeArray = activeArray,
            sensorOrientation = 90,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            usesControlZoomRatio = true,
            zoomRatio = 5.0f
        )
        assertEquals("CONTROL_ZOOM_RATIO must NOT double-crop metering rect!", rect1x, rect5x)

        val leftEdge = CameraCoordinateMapper.viewfinderTouchToBufferNormalized(
            viewX = 0f,
            viewY = 1200f,
            viewWidth = 1080,
            viewHeight = 2400,
            previewSize = SizeInfo(1920, 1440),
            sensorOrientation = 90,
            displayRotationDegrees = 0
        )
        assertEquals(0.20f, leftEdge.x, 0.01f)
        assertEquals(0.50f, leftEdge.y, 0.01f)
    }

    @Test
    fun c18_coordinateMapperHandlesScalerCropFallbackAndAiSubjectBoundingBox() {
        val activeArray = RectInfo(0, 0, 4096, 3072)
        val crop = CameraCoordinateMapper.computeScalerCropRegion(activeArray, 2.0f)
        assertEquals(RectInfo(1024, 768, 3072, 2304), crop)

        val legacyRect = CameraCoordinateMapper.imageNormalizedPointToMeteringRect(
            imagePoint = NormalizedPoint(0.05f, 0.05f),
            activeArray = activeArray,
            sensorOrientation = 0,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            usesControlZoomRatio = false,
            zoomRatio = 2.0f,
            scalerCropRegion = crop
        )
        assertTrue(legacyRect.left >= crop.left && legacyRect.right <= crop.right)
        assertTrue(legacyRect.top >= crop.top && legacyRect.bottom <= crop.bottom)

        val aiRect = CameraCoordinateMapper.imageNormalizedBoxToMeteringRect(
            subjectBox = NormalizedRect(0.25f, 0.25f, 0.75f, 0.75f),
            activeArray = activeArray,
            sensorOrientation = 0,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            usesControlZoomRatio = true
        )
        assertEquals(1024, aiRect.left)
        assertEquals(768, aiRect.top)
        assertEquals(3072, aiRect.right)
        assertEquals(2304, aiRect.bottom)
    }

    @Test
    fun c19_requestVersionRejectsStaleCaptureResultAndFailedSubmissionNeverClaimsApplied() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")
        val state = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.MANUAL,
                targetShutterNs = 2_000_000L,
                isoMode = ParamControlMode.MANUAL,
                targetIso = 200
            ),
            activeBounds = bounds
        )
        val resolved = CameraControlEngine.resolveRequestParams(state, raw, unit, null)

        val staleSnap = CaptureResultSnapshot(
            sensorExposureTimeNs = 50_000_000L,
            sensorSensitivityIso = 1600,
            requestVersion = 3L,
            timestampIso = "t"
        )
        val staleVer = CameraControlEngine.verifyAgainstCaptureResult(
            state = state,
            resolved = resolved,
            actual = staleSnap,
            expectedRequestVersion = 5L,
            submissionState = RequestSubmissionState.CONFIRMED
        )
        assertEquals(RequestSubmissionState.PENDING, staleVer.submissionState)
        assertEquals(ParamVerificationStatus.UNVERIFIED, staleVer.shutter.status)
        assertEquals(ParamVerificationStatus.UNVERIFIED, staleVer.iso.status)

        val failedVer = CameraControlEngine.verifyAgainstCaptureResult(
            state = state,
            resolved = resolved,
            actual = CaptureResultSnapshot(sensorExposureTimeNs = 2_000_000L, sensorSensitivityIso = 200, requestVersion = 5L, timestampIso = "t"),
            expectedRequestVersion = 5L,
            submissionState = RequestSubmissionState.FAILED,
            submissionError = "HAL rejected request"
        )
        assertEquals(RequestSubmissionState.FAILED, failedVer.submissionState)
        assertEquals("HAL rejected request", failedVer.submissionError)
        assertEquals(ParamVerificationStatus.UNVERIFIED, failedVer.shutter.status)
        assertEquals(ParamVerificationStatus.UNVERIFIED, failedVer.iso.status)
    }

    @Test
    fun c20_aiPolicyCannotChangeLensZoomOrUserLocks() {
        val report = scanTestDevice()
        val unit = report.cameras.first { it.cameraId == "0" }
        val raw = rearLogicalRaw()
        val boundsMain = CameraControlEngine.computeActiveLensBounds(unit, raw, "phys_main")
        val targets = CameraControlEngine.discoverLogicalLensTargets(unit, raw)

        val userState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(isoMode = ParamControlMode.LOCKED, targetIso = 2000),
            whiteBalance = WhiteBalanceControlState(
                mode = ParamControlMode.LOCKED,
                lockSource = WhiteBalanceLockSource.MANUAL_CC,
                targetApproximateKelvin = 3600,
                targetGainsRgbg = CameraControlEngine.approximateKelvinToRgbgGains(3600)
            ),
            availableLensTargets = targets,
            activePhysicalCameraId = "phys_main",
            activeBounds = boundsMain
        )

        val aiPolicy = AiPhotographyPolicy(
            preferredLensRole = InferredLensRole.TELEPHOTO,
            preferredZoomRatio = 5f,
            preferredIso = 400,
            wbStrategy = AiWhiteBalanceStrategy.COOL,
            focusTarget = AiFocusTarget.TAP_POINT,
            focusSubjectBox = NormalizedRect(0.3f, 0.3f, 0.7f, 0.7f)
        )
        val res = CameraControlEngine.applyAiPolicy(userState, aiPolicy, unit, raw)

        assertTrue("iso" in res.lockedOverridesSkipped)
        assertTrue("whiteBalance" in res.lockedOverridesSkipped)
        assertEquals(ParamControlMode.LOCKED, res.updatedState.exposure.isoMode)
        assertTrue("lensSwitchForbidden" in res.unsupportedSkipped)
        assertTrue("zoomChangeForbidden" in res.unsupportedSkipped)
        assertEquals(userState.requestedZoomRatio, res.updatedState.requestedZoomRatio)
        assertEquals(boundsMain, res.updatedState.activeBounds)
        assertEquals(2000, res.updatedState.exposure.targetIso)
        assertEquals(ParamControlMode.LOCKED, res.updatedState.whiteBalance.mode)
        assertEquals(WhiteBalanceLockSource.MANUAL_CC, res.updatedState.whiteBalance.lockSource)
        assertEquals(3600, res.updatedState.whiteBalance.targetApproximateKelvin)
        assertEquals(0.5f, res.updatedState.focus.tapPoint!!.x, 0.001f)
        assertEquals(0.5f, res.updatedState.focus.tapPoint!!.y, 0.001f)
    }
}
