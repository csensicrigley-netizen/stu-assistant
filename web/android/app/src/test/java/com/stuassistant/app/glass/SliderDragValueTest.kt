package com.stuassistant.app.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class SliderDragValueTest {
    @Test fun slowSubIntegerMovesAccumulateEvenWhenDisplayedValuesAreRounded() {
        val input = SliderDragValue(0f..100f)
        input.start(40f)
        repeat(100) {
            // Each event is 0.1 of the value range: none should be lost merely
            // because a label, persistence layer or host still shows an integer.
            input.dragBy(1f, 1000, true).roundToInt()
        }
        assertEquals(50f, input.value, 0.001f)
    }

    @Test fun reversalsAndRtlUseTheSameContinuousInputPosition() {
        val ltr = SliderDragValue(0f..100f)
        val rtl = SliderDragValue(0f..100f)
        ltr.start(50f)
        rtl.start(50f)
        repeat(70) { ltr.dragBy(1f, 1000, true); rtl.dragBy(1f, 1000, false) }
        assertEquals(57f, ltr.value, 0.001f)
        assertEquals(43f, rtl.value, 0.001f)
        repeat(70) { ltr.dragBy(-1f, 1000, true); rtl.dragBy(-1f, 1000, false) }
        assertEquals(50f, ltr.value, 0.001f)
        assertEquals(50f, rtl.value, 0.001f)
    }

    @Test fun clampDoesNotAccumulateHiddenOverscrollAndNextGestureResetsPosition() {
        val input = SliderDragValue(10f..20f)
        input.start(19f)
        input.dragBy(1000f, 1000, true)
        assertEquals(20f, input.value, 0f)
        assertEquals(19.9f, input.dragBy(-10f, 1000, true), 0.001f)
        input.start(12f)
        assertEquals(12.1f, input.dragBy(10f, 1000, true), 0.001f)
        assertEquals(12.1f, input.dragBy(10f, 0, true), 0.001f)
    }

    @Test fun continuousDragKernelTracks240HzSliderUpdatesAndNormalizesVelocityAcrossRefreshRates() {
        val kernel120 = ContinuousDragKernel(valueRange = 0f..100f, visibilityThreshold = 0.01f)
        val kernel60 = ContinuousDragKernel(valueRange = 0f..100f, visibilityThreshold = 0.01f)
        kernel120.syncExternalValue(20f)
        kernel60.syncExternalValue(20f)

        // Off-thumb grab at 70f smoothly catches up and locks 1:1 onto moving slider draft.
        kernel120.beginDrag(currentAnimatedValue = 20f, initialTarget = 70f, immediateLock = false)
        kernel60.beginDrag(currentAnimatedValue = 20f, initialTarget = 70f, immediateLock = false)
        assertFalse(kernel120.lockedOneToOne)

        for (step in 1..48) { // 200 ms at 240 Hz
            val draft = 70f + step * 0.5f // 70 -> 94 at 120 units/sec (= 1.20 spans/sec)
            kernel120.updateTarget(draft)
            kernel60.updateTarget(draft)
            if (step % 2 == 0) {
                kernel120.stepFrame(1f / 120f, reducedMotion = false)
            }
            if (step % 4 == 0) {
                kernel60.stepFrame(1f / 60f, reducedMotion = false)
            }
        }

        assertTrue(kernel120.lockedOneToOne)
        assertTrue(kernel60.lockedOneToOne)
        assertEquals(94f, kernel120.currentValue, 1e-4f)
        assertEquals(94f, kernel60.currentValue, 1e-4f)
        // Refresh-rate-invariant EMA produces consistent normalized span velocity on 60 Hz and 120 Hz.
        assertTrue(abs(kernel120.normalizedVelocity - kernel60.normalizedVelocity) < 0.08f)
        assertTrue(kernel120.normalizedVelocity > 0.8f)
    }
}
