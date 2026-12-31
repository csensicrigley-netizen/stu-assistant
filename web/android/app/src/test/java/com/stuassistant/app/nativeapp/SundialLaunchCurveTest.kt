package com.stuassistant.app.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SundialLaunchCurveTest {

    @Test
    fun scurveRevealCurve_hasSlowStartFastMiddleAndLongSlowTail() {
        assertEquals(0f, scurveRevealCurve(0f), 1e-6f)
        assertEquals(1f, scurveRevealCurve(1f), 1e-6f)

        var prev = 0f
        for (i in 1..1000) {
            val u = i / 1000f
            val y = scurveRevealCurve(u)
            assertTrue("Expected monotonic S-curve at u=$u ($y >= $prev)", y >= prev)
            prev = y
        }

        // Slow start (Ease-In): at u=0.15, still gently gathering momentum (< 9%)
        val early = scurveRevealCurve(0.15f)
        assertTrue("Expected gentle slow start at u=0.15, got $early", early in 0.01f..0.09f)

        // Peak velocity in middle (u=0.25..0.45) > early slope and > tail slope
        val dyEarly = (scurveRevealCurve(0.15f) - scurveRevealCurve(0.05f)) / 0.10f
        val dyMid = (scurveRevealCurve(0.40f) - scurveRevealCurve(0.30f)) / 0.10f
        val dyTail = (scurveRevealCurve(0.85f) - scurveRevealCurve(0.75f)) / 0.10f
        assertTrue("Expected mid slope ($dyMid) > early slope ($dyEarly)", dyMid > dyEarly * 2.2f)
        assertTrue("Expected mid slope ($dyMid) > tail slope ($dyTail)", dyMid > dyTail * 3.0f)
    }

    @Test
    fun stepFrame_clampsFirstFrameSpikeAndCompletesHarmonicBreathBeforeReveal() {
        val state = SundialLaunchState(activeInitially = true)

        // Simulate a 250ms Frame-1 layout spike when ready is already true:
        // Clamped to 24ms so animation NEVER jumps straight to 60% open!
        assertFalse(state.stepFrame(rawFrameDeltaMs = 250f, isReady = true, reducedMotion = false))
        assertEquals(24f, state.virtualElapsedMs, 1e-4f)
        assertFalse("Must complete harmonic breath beat before opening iris", state.irisActive)

        // The shorter breath releases on the first frame at or after 220ms.
        repeat(12) {
            state.stepFrame(rawFrameDeltaMs = 16f, isReady = true, reducedMotion = false)
        }
        assertFalse(state.irisActive)
        assertFalse(state.stepFrame(rawFrameDeltaMs = 16f, isReady = true, reducedMotion = false))
        assertTrue(state.irisActive)
        assertEquals(0f, state.irisElapsedMs, 1e-4f)
        assertTrue(state.scaleAtTrigger in 0.960f..0.970f)
    }

    @Test
    fun slowStorageNeverExposesAnUnreadyPageAndReducedMotionSkipsTheReveal() {
        val state = SundialLaunchState(true)
        repeat(210) { assertFalse(state.stepFrame(16f, isReady = false, reducedMotion = false)) }
        assertFalse(state.irisActive)
        assertFalse(state.stepFrame(16f, isReady = true, reducedMotion = false))
        assertEquals(0f, state.irisNormalizedU, .0001f)
        assertEquals(state.currentBreathScale(state.virtualElapsedMs), state.scaleAtTrigger, .0001f)
        assertTrue(state.stepFrame(16f, isReady = true, reducedMotion = true))
        assertTrue(SundialLaunchState(true).stepFrame(0f, isReady = true, reducedMotion = true))
        assertTrue(SundialLaunchState(false).stepFrame(0f, isReady = false, reducedMotion = false))
    }

    @Test
    fun revealCoversTheCornersBeforeDetachAndKeepsTheSameTempoAt30To165Hz() {
        for (hz in listOf(30, 60, 90, 120, 144, 165)) {
            val state = SundialLaunchState(true)
            val dt = 1000f / hz
            var elapsed = 0f
            var previous = 0f
            do {
                val done = state.stepFrame(dt, isReady = true, reducedMotion = false)
                val edge = launchIrisRadius(1386f, state.irisSCurveProgress)
                if (!state.irisActive) assertEquals(0f, edge, .0001f)
                assertTrue(edge.isFinite() && edge >= previous)
                previous = edge
                elapsed += dt
                assertTrue("Cold start at $hz Hz took $elapsed", elapsed <= 860f)
            } while (!done)
            assertTrue(elapsed >= 779f)
            assertTrue(previous * IRIS_CLEAR_FRACTION > 1386f)
        }
    }

    @Test
    fun earlyTouchFadesFromTheCurrentFrameWithoutShowingContentDuringMigration() {
        val state = SundialLaunchState(true)
        repeat(18) { assertFalse(state.stepFrame(16f, false, false, interacting = true)) }
        assertEquals(1f, state.opacity, 0f)
        var before = state.opacity
        repeat(6) { index ->
            assertEquals(index == 5, state.stepFrame(16f, true, false, interacting = index == 0))
            assertTrue(state.opacity < before && before - state.opacity < .26f)
            before = state.opacity
        }
        assertEquals(0f, state.opacity, .001f)
        assertFalse(state.irisActive)
    }

    @Test
    fun invalidAndDelayedTicksCannotPoisonOrSkipTheReveal() {
        val state = SundialLaunchState(true)
        for (dt in listOf(-1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFalse(state.stepFrame(dt, true, false))
            assertEquals(0f, state.virtualElapsedMs, 0f)
        }
        repeat(15) { state.stepFrame(16f, true, false) }
        val before = state.irisElapsedMs
        assertFalse(state.stepFrame(950f, true, false))
        assertEquals(before + SundialLaunchState.MAX_FRAME_STEP_MS, state.irisElapsedMs, .01f)
    }

    @Test
    fun launcherThemeSync_mapsAllThemeModesToExpectedAliases() {
        assertEquals(LauncherThemeSync.ALIAS_LIGHT, LauncherThemeSync.targetAliasForTheme("light"))
        assertEquals(LauncherThemeSync.ALIAS_DARK, LauncherThemeSync.targetAliasForTheme("dark"))
        assertEquals(LauncherThemeSync.ALIAS_SYSTEM, LauncherThemeSync.targetAliasForTheme("system"))
        assertEquals(LauncherThemeSync.ALIAS_SYSTEM, LauncherThemeSync.targetAliasForTheme("unexpected"))
    }
}
