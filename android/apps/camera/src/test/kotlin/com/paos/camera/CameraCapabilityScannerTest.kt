package com.paos.camera

import com.paos.camera.model.CameraDeviceReport
import com.paos.camera.model.DeviceBuildInfo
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
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure-JVM unit tests for PAOS AI Camera 0.1 capability scanning, evaluation,
 * size/orientation selection, auto-3A policy, JSON report generation, and i18n parity.
 * Zero Android hardware dependency (strictly Fake/synthetic characteristics).
 */
class CameraCapabilityScannerTest {

    private val fakeDevice = DeviceBuildInfo(
        manufacturer = "TestOEM",
        brand = "TestBrand",
        model = "TestPhone Pro",
        device = "testphone",
        product = "testphone_cn",
        androidRelease = "15",
        sdkInt = 35,
        buildDisplay = "TEST.1.0.0",
        buildIncremental = "20261214"
    )

    private fun fullManualRearRaw(
        cameraId: String = "rear_logical_10",
        focalMm: Float = 6.7f,
        isLogical: Boolean = true,
        physicalIds: List<String> = listOf("phys_20", "phys_21")
    ): RawCameraCharacteristics = RawCameraCharacteristics(
        cameraId = cameraId,
        lensFacingCode = Camera2Constants.LENS_FACING_BACK,
        hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_3,
        sensorOrientation = 90,
        flashAvailable = true,
        capabilities = buildSet {
            add(Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE)
            add(Camera2Constants.CAPABILITY_MANUAL_SENSOR)
            add(Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING)
            add(Camera2Constants.CAPABILITY_READ_SENSOR_SETTINGS)
            if (isLogical) add(Camera2Constants.CAPABILITY_LOGICAL_MULTI_CAMERA)
        },
        physicalCameraIds = physicalIds,
        pixelArraySize = SizeInfo(8192, 6144),
        activeArraySize = RectInfo(0, 0, 8192, 6144),
        exposureTimeRangeNs = LongRangeInfo(10_000L, 30_000_000_000L),
        isoSensitivityRange = IntRangeInfo(50, 12800),
        maxFrameDurationNs = 30_000_000_000L,
        aeAvailableModes = listOf(
            Camera2Constants.CONTROL_AE_MODE_OFF,
            Camera2Constants.CONTROL_AE_MODE_ON,
            Camera2Constants.CONTROL_AE_MODE_ON_AUTO_FLASH
        ),
        aeCompensationRange = IntRangeInfo(-12, 12),
        aeCompensationStep = RationalInfo(1, 6),
        afAvailableModes = listOf(
            Camera2Constants.CONTROL_AF_MODE_OFF,
            Camera2Constants.CONTROL_AF_MODE_AUTO,
            Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        ),
        minimumFocusDistanceDiopters = 10.0f,
        hyperfocalDistanceDiopters = 0.25f,
        awbAvailableModes = listOf(
            Camera2Constants.CONTROL_AWB_MODE_OFF,
            Camera2Constants.CONTROL_AWB_MODE_AUTO,
            Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT
        ),
        focalLengthsMm = listOf(focalMm),
        apertures = listOf(1.44f),
        filterDensities = listOf(0.0f),
        opticalStabilizationModes = listOf(Camera2Constants.OIS_MODE_OFF, Camera2Constants.OIS_MODE_ON),
        jpegSizes = listOf(
            SizeInfo(4096, 3072),
            SizeInfo(4096, 2304),
            SizeInfo(1920, 1440),
            SizeInfo(1280, 960)
        ),
        yuv420888Sizes = listOf(SizeInfo(4096, 3072), SizeInfo(1920, 1440)),
        highResolutionJpegSizes = listOf(SizeInfo(8192, 6144)),
        previewSizes = listOf(
            SizeInfo(3840, 2160),
            SizeInfo(1920, 1440),
            SizeInfo(1920, 1080),
            SizeInfo(1440, 1080),
            SizeInfo(1280, 720)
        ),
        maxNumOutputRaw = 1,
        maxNumOutputProc = 3,
        maxNumOutputProcStalling = 1,
        availableRequestKeyNames = setOf(
            Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
            Camera2Constants.KEY_SENSOR_SENSITIVITY,
            Camera2Constants.KEY_CONTROL_AE_MODE,
            Camera2Constants.KEY_CONTROL_AF_MODE,
            Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
            Camera2Constants.KEY_CONTROL_AWB_MODE,
            Camera2Constants.KEY_COLOR_CORRECTION_MODE,
            Camera2Constants.KEY_COLOR_CORRECTION_GAINS,
            Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM,
            Camera2Constants.KEY_JPEG_ORIENTATION
        ),
        availableResultKeyNames = setOf(
            Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
            Camera2Constants.KEY_SENSOR_SENSITIVITY,
            Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
            Camera2Constants.KEY_COLOR_CORRECTION_GAINS
        ),
        availableCharacteristicsKeyNames = setOf("android.lens.facing", "android.info.supportedHardwareLevel")
    )

    @Test
    fun t01_capabilityScannerMapsAllFieldsAndSeparatesLogicalFromPhysicalCameras() {
        val logical = fullManualRearRaw(cameraId = "rear_main_10", physicalIds = listOf("phys_wide_20", "phys_tele_21"))
        val physWide = fullManualRearRaw(cameraId = "phys_wide_20", focalMm = 2.1f, isLogical = false, physicalIds = emptyList())
        val physTele = fullManualRearRaw(cameraId = "phys_tele_21", focalMm = 18.5f, isLogical = false, physicalIds = emptyList())
            .copy(capabilities = setOf(Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE))

        val provider = object : CameraCharacteristicsProvider {
            override fun deviceBuildInfo(): DeviceBuildInfo = fakeDevice
            override fun listAccessibleCameraIds(): List<String> = listOf("rear_main_10")
            override fun readCameraCharacteristics(cameraId: String): RawCameraCharacteristics = when (cameraId) {
                "rear_main_10" -> logical
                "phys_wide_20" -> physWide
                "phys_tele_21" -> physTele
                else -> RawCameraCharacteristics(cameraId, queryError = "Unknown ID $cameraId")
            }
        }

        val report = CameraCapabilityEvaluator.scanDevice(provider, appVersion = "0.1.0", generatedAtIso = "2026-12-14T15:00:00Z")
        assertEquals(1, report.accessibleCameraCount)
        assertEquals("rear_main_10", report.defaultCameraId)

        val unit = report.cameras.single()
        assertTrue(unit.isDirectlyOpenable)
        assertTrue(unit.isLogicalMultiCamera)
        assertEquals("LEVEL_3", unit.hardwareLevel)
        assertEquals("BACK", unit.lensFacing)
        assertEquals(90, unit.sensorOrientation)
        assertTrue(unit.flashAvailable)
        assertEquals(listOf("phys_wide_20", "phys_tele_21"), unit.physicalCameraIds)
        assertEquals(2, unit.physicalCameras.size)
        // Physical sub-cameras are nested, NOT inflated into accessible top-level openable Camera IDs
        assertTrue(unit.physicalCameras.first { it.physicalCameraId == "phys_wide_20" }.supportsManualShutter)
        assertFalse(unit.physicalCameras.first { it.physicalCameraId == "phys_tele_21" }.supportsManualShutter)
        assertEquals(InferredLensRole.LOGICAL_REAR, unit.lens?.inferredRole)
    }

    @Test
    fun t02_manualSensorExposureAndIsoRequireCapabilityAeOffKeyAndValidRange() {
        val full = CameraCapabilityEvaluator.evaluateExposure(fullManualRearRaw())
        assertTrue(full.hasManualSensorCapability)
        assertTrue(full.supportsAutoExposure)
        assertTrue(full.supportsManualShutter)
        assertTrue(full.supportsManualIso)
        assertEquals(LongRangeInfo(10_000L, 30_000_000_000L), full.exposureTimeRangeNs)
        assertEquals(IntRangeInfo(50, 12800), full.isoSensitivityRange)

        // Missing MANUAL_SENSOR capability -> false even if ranges & keys exist
        val noCap = CameraCapabilityEvaluator.evaluateExposure(
            fullManualRearRaw().copy(capabilities = setOf(Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE))
        )
        assertFalse(noCap.supportsManualShutter)
        assertFalse(noCap.supportsManualIso)

        // Missing exposure range -> shutter false, ISO still true
        val missingExpRange = CameraCapabilityEvaluator.evaluateExposure(
            fullManualRearRaw().copy(exposureTimeRangeNs = null)
        )
        assertFalse(missingExpRange.supportsManualShutter)
        assertTrue(missingExpRange.supportsManualIso)

        // Invalid inverted ISO range -> ISO false
        val badIsoRange = CameraCapabilityEvaluator.evaluateExposure(
            fullManualRearRaw().copy(isoSensitivityRange = IntRangeInfo(6400, 100))
        )
        assertFalse(badIsoRange.supportsManualIso)

        // Missing AE_OFF -> both manual shutter and manual ISO false
        val noAeOff = CameraCapabilityEvaluator.evaluateExposure(
            fullManualRearRaw().copy(aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_ON))
        )
        assertFalse(noAeOff.supportsManualShutter)
        assertFalse(noAeOff.supportsManualIso)
        assertTrue(noAeOff.supportsAutoExposure)
    }

    @Test
    fun t03_manualFocusRejectsFixedFocusLensesAndMissingRequestKeys() {
        val variable = CameraCapabilityEvaluator.evaluateFocus(fullManualRearRaw())
        assertTrue(variable.supportsAutoFocus)
        assertTrue(variable.supportsContinuousAutoFocus)
        assertTrue(variable.supportsVariableFocusDistance)
        assertTrue(variable.supportsManualFocus)

        // Fixed-focus front camera: minimumFocusDistance == 0f MUST NOT claim manual focus!
        val fixedFocus = CameraCapabilityEvaluator.evaluateFocus(
            fullManualRearRaw().copy(minimumFocusDistanceDiopters = 0f)
        )
        assertFalse(fixedFocus.supportsVariableFocusDistance)
        assertFalse(fixedFocus.supportsManualFocus)

        // Missing LENS_FOCUS_DISTANCE request key -> false
        val missingKey = CameraCapabilityEvaluator.evaluateFocus(
            fullManualRearRaw().copy(
                availableRequestKeyNames = fullManualRearRaw().availableRequestKeyNames - Camera2Constants.KEY_LENS_FOCUS_DISTANCE
            )
        )
        assertFalse(missingKey.hasLensFocusDistanceRequestKey)
        assertFalse(missingKey.supportsManualFocus)
    }

    @Test
    fun t04_manualWhiteBalanceRejectsAwbOffWithoutManualPostProcessingAndColorKeys() {
        val full = CameraCapabilityEvaluator.evaluateWhiteBalance(fullManualRearRaw())
        assertTrue(full.hasManualPostProcessingCapability)
        assertTrue(full.supportsAutoWhiteBalance)
        assertTrue(full.supportsAwbOff)
        assertTrue(full.supportsManualColorCorrection)
        assertTrue(full.supportsManualWhiteBalanceParameters)

        // AWB_OFF present WITHOUT MANUAL_POST_PROCESSING -> MUST NOT claim full manual WB!
        val awbOffOnly = CameraCapabilityEvaluator.evaluateWhiteBalance(
            fullManualRearRaw().copy(
                capabilities = setOf(Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE, Camera2Constants.CAPABILITY_MANUAL_SENSOR)
            )
        )
        assertTrue(awbOffOnly.supportsAwbOff)
        assertFalse(awbOffOnly.supportsManualColorCorrection)
        assertFalse(awbOffOnly.supportsManualWhiteBalanceParameters)

        // Missing COLOR_CORRECTION_GAINS key -> false
        val missingGains = CameraCapabilityEvaluator.evaluateWhiteBalance(
            fullManualRearRaw().copy(
                availableRequestKeyNames = fullManualRearRaw().availableRequestKeyNames - Camera2Constants.KEY_COLOR_CORRECTION_GAINS
            )
        )
        assertFalse(missingGains.supportsManualWhiteBalanceParameters)
    }

    @Test
    fun t05_missingCharacteristicsAndPerCameraExceptionDoNotAbortOtherLenses() {
        val provider = object : CameraCharacteristicsProvider {
            override fun deviceBuildInfo(): DeviceBuildInfo = fakeDevice
            override fun listAccessibleCameraIds(): List<String> = listOf("broken_cam", "minimal_cam", "good_rear")
            override fun readCameraCharacteristics(cameraId: String): RawCameraCharacteristics = when (cameraId) {
                "broken_cam" -> throw SecurityException("Restricted OEM camera")
                "minimal_cam" -> RawCameraCharacteristics(cameraId = "minimal_cam") // all optional fields null/empty
                "good_rear" -> fullManualRearRaw(cameraId = "good_rear", isLogical = false, physicalIds = emptyList())
                else -> error("unexpected")
            }
        }

        val report = CameraCapabilityEvaluator.scanDevice(provider, appVersion = "0.1.0")
        assertEquals(3, report.accessibleCameraCount)
        assertEquals("good_rear", report.defaultCameraId)

        val broken = report.cameras.first { it.cameraId == "broken_cam" }
        assertNotNull(broken.queryError)
        assertFalse(broken.isDirectlyOpenable)

        val minimal = report.cameras.first { it.cameraId == "minimal_cam" }
        assertNull(minimal.queryError)
        assertEquals("UNKNOWN", minimal.lensFacing)
        assertFalse(minimal.exposure!!.supportsManualShutter)
        assertFalse(minimal.exposure!!.supportsManualIso)
        assertFalse(minimal.focus!!.supportsManualFocus)
        assertFalse(minimal.whiteBalance!!.supportsManualWhiteBalanceParameters)
    }

    @Test
    fun t06_defaultCameraSelectionNeverHardcodesIdZeroAndInfersLensRolesByFocalLength() {
        val frontZero = fullManualRearRaw(cameraId = "0", focalMm = 3.5f, isLogical = false, physicalIds = emptyList())
            .copy(lensFacingCode = Camera2Constants.LENS_FACING_FRONT)
        val rearUltraWide = fullManualRearRaw(cameraId = "5", focalMm = 2.0f, isLogical = false, physicalIds = emptyList())
            .copy(hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_FULL)
        val rearMain = fullManualRearRaw(cameraId = "2", focalMm = 6.7f, isLogical = false, physicalIds = emptyList())
            .copy(hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_3)
        val rearTele = fullManualRearRaw(cameraId = "8", focalMm = 18.0f, isLogical = false, physicalIds = emptyList())
            .copy(hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_FULL)

        val provider = object : CameraCharacteristicsProvider {
            override fun deviceBuildInfo(): DeviceBuildInfo = fakeDevice
            override fun listAccessibleCameraIds(): List<String> = listOf("0", "5", "2", "8")
            override fun readCameraCharacteristics(cameraId: String): RawCameraCharacteristics = when (cameraId) {
                "0" -> frontZero
                "5" -> rearUltraWide
                "2" -> rearMain
                "8" -> rearTele
                else -> error("unexpected")
            }
        }

        val report = CameraCapabilityEvaluator.scanDevice(provider, appVersion = "0.1.0")
        // ID "0" is FRONT, so default MUST pick rear main ID "2"!
        assertEquals("2", report.defaultCameraId)
        assertEquals(InferredLensRole.FRONT, report.cameras.first { it.cameraId == "0" }.lens?.inferredRole)
        assertEquals(InferredLensRole.ULTRA_WIDE, report.cameras.first { it.cameraId == "5" }.lens?.inferredRole)
        assertEquals(InferredLensRole.MAIN, report.cameras.first { it.cameraId == "2" }.lens?.inferredRole)
        assertEquals(InferredLensRole.TELEPHOTO, report.cameras.first { it.cameraId == "8" }.lens?.inferredRole)
    }

    @Test
    fun t07_previewAndStandardJpegSizeSelectionAvoidsDefaultingToSlowHighResMode() {
        val raw = fullManualRearRaw()
        val outputs = CameraCapabilityEvaluator.evaluateOutputs(raw)

        // Standard 4:3 max JPEG (4096x3072) selected, NOT 8192x6144 high-res stalling mode!
        assertEquals(SizeInfo(4096, 3072), outputs.recommendedStandardJpegSize)
        assertEquals(listOf(SizeInfo(8192, 6144)), outputs.highResolutionJpegSizes)

        // Preview selects 1920x1440 (4:3 match within 1920x1440 bound) rather than 3840x2160 (16:9 oversized)
        assertEquals(SizeInfo(1920, 1440), outputs.recommendedPreviewSize)
        assertTrue(outputs.previewAndJpegCompatible)
    }

    @Test
    fun t08_jpegOrientationCalculationHandlesRearAndFrontAcrossAllRotations() {
        // Rear sensor 90°
        assertEquals(90, CameraCapabilityEvaluator.computeJpegOrientation(90, 0, isFrontFacing = false))
        assertEquals(180, CameraCapabilityEvaluator.computeJpegOrientation(90, 90, isFrontFacing = false))
        assertEquals(270, CameraCapabilityEvaluator.computeJpegOrientation(90, 180, isFrontFacing = false))
        assertEquals(0, CameraCapabilityEvaluator.computeJpegOrientation(90, 270, isFrontFacing = false))

        // Front sensor 270°
        assertEquals(270, CameraCapabilityEvaluator.computeJpegOrientation(270, 0, isFrontFacing = true))
        assertEquals(180, CameraCapabilityEvaluator.computeJpegOrientation(270, 90, isFrontFacing = true))
        assertEquals(90, CameraCapabilityEvaluator.computeJpegOrientation(270, 180, isFrontFacing = true))
        assertEquals(0, CameraCapabilityEvaluator.computeJpegOrientation(270, 270, isFrontFacing = true))
    }

    @Test
    fun t09_auto3APolicyNeverForcesAeOffOrUnsupportedModes() {
        val fullAuto = CameraCapabilityEvaluator.resolveAuto3AModes(fullManualRearRaw())
        assertEquals(Camera2Constants.CONTROL_MODE_AUTO, fullAuto.controlMode)
        assertEquals(Camera2Constants.CONTROL_AE_MODE_ON, fullAuto.aeMode)
        assertEquals(Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE, fullAuto.afMode)
        assertEquals(Camera2Constants.CONTROL_AWB_MODE_AUTO, fullAuto.awbMode)

        // Device only exposing AE_OFF and AF_AUTO -> aeMode MUST remain null (never force AE_OFF!)
        val limited = CameraCapabilityEvaluator.resolveAuto3AModes(
            RawCameraCharacteristics(
                cameraId = "limited",
                aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_OFF),
                afAvailableModes = listOf(Camera2Constants.CONTROL_AF_MODE_AUTO),
                awbAvailableModes = listOf(Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT)
            )
        )
        assertNull(limited.aeMode)
        assertEquals(Camera2Constants.CONTROL_AF_MODE_AUTO, limited.afMode)
        assertEquals(Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT, limited.awbMode)
    }

    @Test
    fun t10_jsonReportSerializationRoundTripAndZeroPiiFields() {
        val provider = object : CameraCharacteristicsProvider {
            override fun deviceBuildInfo(): DeviceBuildInfo = fakeDevice
            override fun listAccessibleCameraIds(): List<String> = listOf("rear_main")
            override fun readCameraCharacteristics(cameraId: String): RawCameraCharacteristics =
                fullManualRearRaw(cameraId = cameraId, isLogical = false, physicalIds = emptyList())
        }
        val report = CameraCapabilityEvaluator.scanDevice(provider, appVersion = "0.1.0", generatedAtIso = "2026-12-14T15:00:00Z")
        val json = CameraCapabilityEvaluator.toPrettyJson(report)

        assertTrue(json.contains("\"schemaVersion\": \"1.0\""))
        assertTrue(json.contains("\"model\": \"TestPhone Pro\""))
        assertTrue(json.contains("\"supportsManualShutter\": true"))
        assertFalse("JSON report must NEVER contain IMEI field", json.lowercase().contains("imei"))
        assertFalse("JSON report must NEVER contain androidId field", json.lowercase().contains("androidid"))
        assertFalse("JSON report must NEVER contain serialNumber field", json.lowercase().contains("serialnumber"))

        val decoded = CameraCapabilityEvaluator.reportJson.decodeFromString(CameraDeviceReport.serializer(), json)
        assertEquals(report, decoded)
    }

    @Test
    fun t11_bilingualStringsXmlEnAndZhCnHaveIdenticalKeys() {
        val enFile = File("src/main/res/values/strings.xml")
        val zhFile = File("src/main/res/values-zh-rCN/strings.xml")
        assertTrue("Missing en strings.xml at ${enFile.absolutePath}", enFile.exists())
        assertTrue("Missing zh-rCN strings.xml at ${zhFile.absolutePath}", zhFile.exists())

        fun extractKeys(file: File): Set<String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            val keys = linkedSetOf<String>()
            for (i in 0 until nodes.length) {
                val name = nodes.item(i).attributes.getNamedItem("name")?.nodeValue
                if (!name.isNullOrBlank()) keys.add(name)
            }
            return keys
        }

        val enKeys = extractKeys(enFile)
        val zhKeys = extractKeys(zhFile)
        assertTrue("Expected at least 50 localized strings", enKeys.size >= 50)
        assertEquals("Missing zh-rCN translations: ${enKeys - zhKeys}", enKeys, zhKeys)
    }
}
