package com.paos.camera

import com.paos.camera.agent.parameters
import com.paos.camera.control.*
import com.paos.camera.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CameraCommandsTest {
    private val bounds = ActiveLensBounds("rear", supportsManualIso = true, isoSensitivityRange = IntRangeInfo(50, 800),
        supportsManualShutter = true, exposureTimeRangeNs = LongRangeInfo(100000, 50000000),
        aeCompensationRange = IntRangeInfo(-6, 6), aeCompensationStep = RationalInfo(1, 3))
    private val original = CameraControlState(activeBounds = bounds,
        exposure = ExposureControlState(ParamControlMode.LOCKED, 10000000, ParamControlMode.MANUAL, 400))

    @Test fun mixedRequestsPreserveLocksAndEdits() {
        val change = parameters(original, buildJsonObject {
            put("autoShutter", true)
            put("autoIso", true)
            put("ev", -1)
            put("kelvin", 4200)
        }, null, setOf("iso"))
        assertEquals(original.exposure.copy(evCompensationSteps = -3), change.state.exposure)
        assertEquals(setOf("ev"), change.requested)
        assertEquals(3, change.skipped.size)
    }

    @Test fun unsupportedTargetsNeverClampIntoAFalseSuccess() {
        val rejected = parameters(original, buildJsonObject {
            put("iso", 9999)
            put("ev", 0.5)
            put("focusDiopters", 2)
        }, null, emptySet())
        assertTrue(rejected.requested.isEmpty())
        assertEquals(original.exposure, rejected.state.exposure)
        val released = parameters(original, buildJsonObject { put("autoIso", true) }, null, emptySet())
        assertEquals(original.exposure.copy(isoMode = ParamControlMode.AUTO, targetIso = null), released.state.exposure)
    }
}
