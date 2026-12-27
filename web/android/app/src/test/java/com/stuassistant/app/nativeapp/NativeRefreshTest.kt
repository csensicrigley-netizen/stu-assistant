package com.stuassistant.app.nativeapp

import com.stuassistant.app.glass.ContinuousDragKernel
import com.stuassistant.app.glass.TabDragMath
import com.stuassistant.app.glass.displayFrameSeconds
import com.stuassistant.app.glass.monotonicSpringVelocity
import org.junit.Assert.*
import org.junit.Test

class NativeRefreshTest {
    @Test fun dockColourTracksTheCurrentLensEvenOnReversal() {
        for (sample in (0..400) + (400 downTo 0)) {
            val position = sample / 100f
            val weights = (0..4).map { TabDragMath.accentWeight(it, position) }
            assertEquals(1f, weights.sum(), .0001f)
            assertTrue(weights.count { it > 0f } <= 2)
            if (sample % 100 == 0) assertEquals(1f, weights[sample / 100], 0f)
        }
        assertEquals(0f, TabDragMath.accentWeight(0, Float.NaN), 0f)
    }

    @Test fun respectsSeamlessModesAndFractionalRates() {
        assertEquals(0f, seamlessRefreshHint(60f, floatArrayOf()), 0f)
        assertEquals(0f, seamlessRefreshHint(60f, floatArrayOf(30f, 60f)), 0f)
        assertEquals(0f, seamlessRefreshHint(120f, floatArrayOf(Float.NaN, 0f, 119.98f)), 0f)
        assertEquals(0f, seamlessRefreshHint(Float.NaN, floatArrayOf(120f)), 0f)
        assertEquals(119.88f, seamlessRefreshHint(59.94f, floatArrayOf(119.88f, 90f)), 0f)
        assertEquals(144f, seamlessRefreshHint(144f, floatArrayOf(60f, 90f)), 0f)
        assertEquals(165f, seamlessRefreshHint(60f, floatArrayOf(120f, 165f, 90f)), 0f)
    }

    @Test fun releaseHintsAtRestAndExtendThroughFling() {
        val window = InteractionWindow()
        assertEquals(0L, window.remaining(0))
        window.pulse(100)
        window.pulse(500)
        assertEquals(400L, window.remaining(560))
        assertEquals(0L, window.remaining(960))
        window.pulse(1100)
        window.clear()
        assertEquals(0L, window.remaining(1101))
    }

    @Test fun powerHeatAndAccessibilityOverrideMotion() {
        assertTrue(canRequestHighRate(true, false, false, false))
        assertFalse(canRequestHighRate(false, false, false, false))
        assertFalse(canRequestHighRate(true, true, false, false))
        assertFalse(canRequestHighRate(true, false, true, false))
        assertFalse(canRequestHighRate(true, false, false, true))
    }

    @Test fun dragUsesTimeNotFrameCountAcrossPanels() {
        val readings = listOf(60, 90, 120, 144, 165).map { rate ->
            val kernel = ContinuousDragKernel(0f..4f, 0.001f)
            val dt = displayFrameSeconds(rate.toFloat())
            assertEquals(1f / rate, dt, 1e-7f)
            kernel.beginDrag(0f, 4f, false)
            var value = 0f
            var remaining = .075f
            while (remaining > 1e-5f) {
                value = kernel.stepFrame(minOf(remaining, dt), false)
                remaining -= dt
            }
            value
        }
        assertTrue(readings.first() in 3.6f..3.9f)
        assertTrue(readings.max() - readings.min() < .001f)
        for (invalid in listOf(0f, Float.NaN, -1f, Float.POSITIVE_INFINITY)) {
            assertEquals(1f / 60f, displayFrameSeconds(invalid), 0f)
        }
    }

    @Test fun modernIndicatorCannotOvershootOnRapidReversal() {
        val omega = kotlin.math.sqrt(820f)
        assertEquals(0f, monotonicSpringVelocity(1.8f, 1f, 12f, omega), 0f)
        assertEquals(.1f * omega, monotonicSpringVelocity(1.9f, 2f, 18f, omega), .0001f)
    }
}
