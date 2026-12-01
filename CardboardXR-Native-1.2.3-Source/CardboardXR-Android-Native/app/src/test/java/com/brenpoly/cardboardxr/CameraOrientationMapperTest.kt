package com.brenpoly.cardboardxr

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraOrientationMapperTest {
    @Test fun portraitDisplayRotatesTypicalRearSensorClockwise() {
        val p = CameraOrientationMapper.imageToDisplay(0.2f, 0.3f, 90, 0)
        assertEquals(0.7f, p.first, 0.0001f)
        assertEquals(0.2f, p.second, 0.0001f)
    }

    @Test fun landscapeDisplayCancelsTypicalRearSensorRotation() {
        val p = CameraOrientationMapper.imageToDisplay(0.2f, 0.3f, 90, 1)
        assertEquals(0.2f, p.first, 0.0001f)
        assertEquals(0.3f, p.second, 0.0001f)
    }

    @Test fun oppositeRearSensorOrientationRotatesCounterClockwise() {
        val p = CameraOrientationMapper.imageToDisplay(0.2f, 0.3f, 270, 0)
        assertEquals(0.3f, p.first, 0.0001f)
        assertEquals(0.8f, p.second, 0.0001f)
    }
}
