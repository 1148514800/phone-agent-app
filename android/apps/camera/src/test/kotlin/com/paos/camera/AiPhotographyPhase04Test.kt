package com.paos.camera

import com.paos.camera.ai.*
import com.paos.camera.control.*
import com.paos.camera.model.*
import org.junit.Assert.*
import org.junit.Test

class AiPhotographyPhase04Test {
    private val bounds = ActiveLensBounds("0", supportsManualShutter = true, supportsManualIso = true,
        exposureTimeRangeNs = LongRangeInfo(50_000, 1_000_000_000), isoSensitivityRange = IntRangeInfo(50, 3200),
        aeCompensationStep = RationalInfo(1, 3))
    private val auto = CaptureResultSnapshot(sensorExposureTimeNs = 20_000_000, sensorSensitivityIso = 400,
        aeMode = "ON", aeState = "CONVERGED", timestampIso = "test")
    private val freeze = ExposureGoal(AiShutterPreference.FAST_FREEZE, AiIsoPreference.LOW_NOISE)
    private val request = AiPhotographyPolicy(exposurePreference = AiExposurePreference.FREEZE_MOTION)
    private val warnings = mutableListOf<String>()
    private fun solve(ae: CaptureResultSnapshot? = auto, mm: Double = 24.0,
        current: ExposureControlState = ExposureControlState()) =
        freeze.solve(request, current, bounds, ae, mm, emptySet(), warnings)

    @Test fun linkedShutterFitsIsoRangeAndHonorsFocalLength() {
        val wide = solve().targetShutterNs!!
        val tele = solve(mm = 120.0).targetShutterNs!!
        assertTrue(tele < wide)
        assertTrue(8e9 / tele <= 3200)
        assertEquals(ParamControlMode.AUTO, solve().isoMode)
        assertEquals(10_000_000L, solve(auto.copy(sensorSensitivityIso = 1600)).targetShutterNs)
        assertTrue("motionLimit" in warnings)
        assertEquals(1.0, ExposureGoal.compensation(auto.copy(aeExposureCompensation = 3), 3, bounds), 0.00001)
    }

    @Test fun autoReleasesManualTargetsAndMissingAeNeverInventsExposure() {
        val manual = ExposureControlState(ParamControlMode.MANUAL, 100_000, ParamControlMode.MANUAL, 50)
        val goal = ExposureGoal(AiShutterPreference.AUTO, AiIsoPreference.AUTO)
        assertEquals(ExposureControlState(), goal.solve(request, manual, bounds, auto, 24.0, emptySet(), warnings))
        val quiet = goal.copy(iso = AiIsoPreference.LOW_NOISE)
            .solve(AiPhotographyPolicy(), manual, bounds, auto, 24.0, emptySet(), warnings)
        assertTrue(quiet.targetIso!! < auto.sensorSensitivityIso!!)
        assertEquals(ParamControlMode.AUTO, quiet.shutterMode)
        val limited = goal.copy(maxShutterNs = 5_000_000)
            .solve(AiPhotographyPolicy(), manual, bounds, auto, 24.0, emptySet(), warnings)
        assertEquals(5_000_000L, limited.targetShutterNs)
        assertEquals(ExposureControlState(), solve(auto.copy(sensorSensitivityIso = 3200)))
        assertEquals(ExposureControlState(), solve(null, current = manual))
        assertEquals(ExposureControlState(), solve(auto.copy(aeState = "SEARCHING")))
        val locked = manual.copy(isoMode = ParamControlMode.LOCKED)
        assertEquals(locked.copy(shutterMode = ParamControlMode.AUTO, targetShutterNs = null), solve(current = locked))
        assertEquals(manual.copy(aeLocked = true), solve(current = manual.copy(aeLocked = true)))
    }

    @Test fun undoPreservesLaterEditsAndLocksOnly() {
        val active = CameraControlState(shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(ParamControlMode.MANUAL, 200_000, ParamControlMode.LOCKED, 800),
            focus = FocusControlState(ParamControlMode.MANUAL, 2f))
        val undo = CameraControlState().restoreUnedited(active, UserParameterEpochs(),
            UserParameterEpochs(isoEpoch = 1, focusEpoch = 2))
        assertNull(undo.exposure.targetShutterNs)
        assertEquals(ParamControlMode.LOCKED, undo.exposure.isoMode)
        assertEquals(800, undo.exposure.targetIso)
        assertEquals(active.focus, undo.focus)
        assertEquals(ShootingMode.PRO, undo.shootingMode)
    }

    @Test fun boxAccountsForStreamCropBeforeMetering() {
        val box = CameraCoordinateMapper.imageNormalizedBoxToMeteringRect(
            subjectBox = NormalizedRect(0f, 0f, 1f, 1f), sourceAspect = 16f/9,
            activeArray = RectInfo(0, 0, 4000, 3000), sensorOrientation = 90, displayRotationDegrees = 0,
            isFrontFacing = true, usesControlZoomRatio = true, zoomRatio = 5f)
        assertEquals(375, box.top)
        assertEquals(2625, box.bottom)
    }
}
