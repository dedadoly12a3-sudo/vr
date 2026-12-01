package com.brenpoly.cardboardxr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinchGateTest {
    @Test fun requiresThreeHandResultsBeforePinch() {
        val gate = PinchGate()
        assertFalse(gate.update(0.7f))
        assertFalse(gate.update(0.7f))
        assertTrue(gate.update(0.39f))
    }

    @Test fun keepsPinchUntilRatioIsAboveReleaseThreshold() {
        val gate = PinchGate()
        gate.update(0.7f)
        gate.update(0.7f)
        assertTrue(gate.update(0.3f))
        assertTrue(gate.update(0.8f))
        assertFalse(gate.update(0.81f))
    }

    @Test fun resetsWhenHandIsLost() {
        val gate = PinchGate()
        gate.update(0.3f)
        gate.update(0.3f)
        assertTrue(gate.update(0.3f))
        assertFalse(gate.update(null, 0f))
        assertFalse(gate.isPinched)
        assertFalse(gate.update(0.3f))
    }
}
