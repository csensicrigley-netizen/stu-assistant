package com.stuassistant.app.nativeapp

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeMotionTest {
    private fun gesture() = SwipeMotion(8f, 52f, 440f, 32f)

    @Test fun verticalAndAmbiguousGesturesNeverStealTheScroll() {
        val vertical = gesture()
        vertical.move(10f, 12f, 100L)
        vertical.move(80f, 14f, 120L)
        assertTrue(vertical.rejected)
        assertFalse(vertical.locked)
        assertEquals(SwipeDestination.NONE, vertical.release(80f, 14f, 125L, 900f, true, true))
        val diagonal = gesture()
        diagonal.move(16f, 12f, 100L)
        assertFalse(diagonal.locked)
        assertFalse(diagonal.rejected)
        diagonal.move(24f, 13f, 110L)
        assertTrue(diagonal.locked)
    }

    @Test fun firstLockedSampleIsRenderedAndRegrabKeepsTheReturningPosition() {
        for (sign in listOf(-1f, 1f)) {
            val swipe = gesture()
            swipe.move(8f * sign, 0f, 100L)
            assertFalse(swipe.locked)
            val residual = -7f * sign
            swipe.move(8.01f * sign, 0f, 101L)
            assertTrue(swipe.locked)
            assertEquals(residual, swipe.offset(residual, true, true), 0.01f)
            swipe.move(9f * sign, 0f, 102L)
            assertTrue((swipe.offset(residual, true, true) - residual) * sign > 0f)

            val coalesced = gesture()
            coalesced.move(35f * sign, 0f, 100L)
            val atLock = coalesced.offset(0f, true, true)
            assertTrue(atLock * sign > 0f)
            coalesced.move(35f * sign, 0f, 110L)
            assertEquals(atLock, coalesced.offset(0f, true, true), 0f)
        }
    }

    @Test fun blockedEdgesResistSmoothlyAndDoNotCommit() {
        for (sign in listOf(-1f, 1f)) {
            val swipe = gesture()
            var last = 0f
            for (dx in 9..420) {
                swipe.move(dx * sign, 1f, dx.toLong())
                val allowed = swipe.offset(0f, true, true) * sign
                val blocked = swipe.offset(0f, sign < 0f, sign > 0f) * sign
                assertTrue(allowed > last && allowed <= 32f)
                assertTrue(blocked in 0f..9.6f && blocked < allowed)
                assertTrue(allowed - last <= 0.261f)
                last = allowed
            }
            assertEquals(
                SwipeDestination.NONE,
                swipe.release(420f * sign, 0f, 425L, 1800f * sign, sign < 0f, sign > 0f),
            )
        }
    }

    @Test fun aDeliberateReversalCancelsTheOldDirectionEvenBeyondTheThreshold() {
        for (sign in listOf(-1f, 1f)) {
            val swipe = gesture()
            swipe.move(98f * sign, 0f, 100L)
            swipe.move(87f * sign, 0f, 110L)
            // The tracker is still pointing along the old stroke.
            assertEquals(SwipeDestination.NONE, swipe.release(74f * sign, 0f, 114L, 850f * sign, true, true))

            val finalReversal = gesture()
            finalReversal.move(92f * sign, 0f, 100L)
            assertEquals(SwipeDestination.NONE, finalReversal.release(70f * sign, 0f, 109L, 0f, true, true))

            val resumed = gesture()
            resumed.move(92f * sign, 0f, 100L)
            resumed.move(63f * sign, 0f, 124L)
            resumed.move(79f * sign, 0f, 140L)
            val expected = if (sign > 0f) SwipeDestination.PREVIOUS else SwipeDestination.NEXT
            assertEquals(expected, resumed.release(78f * sign, 0f, 151L, 0f, true, true))
        }
    }

    @Test fun crossingTheOriginCanCommitOnlyTheNewDirection() {
        val swipe = gesture()
        swipe.move(90f, 3f, 100L)
        swipe.move(-23f, 2f, 180L)
        assertEquals(SwipeDestination.NEXT, swipe.release(-26f, 2f, 188L, -850f, true, true))
        val finalMove = gesture()
        finalMove.move(-50f, 0f, 100L)
        assertEquals(SwipeDestination.NEXT, finalMove.release(-53f, 0f, 110L, 0f, true, true))
    }

    @Test fun staleMomentumInvalidSamplesAndJitterDoNotProduceShortFlicks() {
        fun finish(time: Long): SwipeDestination {
            val swipe = gesture()
            swipe.move(24f, 1f, 100L)
            swipe.move(25f, 3f, time - 1L)
            return swipe.release(25f, 3f, time, 900f, true, true)
        }
        assertEquals(SwipeDestination.PREVIOUS, finish(108L))
        assertEquals(SwipeDestination.NONE, finish(160L))
        assertEquals(SwipeDestination.NONE, finish(320L))
        val invalid = gesture()
        invalid.move(80f, 0f, 100L)
        invalid.move(Float.NaN, 0f, 110L)
        assertEquals(SwipeDestination.NONE, invalid.release(95f, 0f, 112L, 1000f, true, true))
    }

    @Test fun repeatingAndReversingDirectionalStepsKeepTheLiveOpacityAndBoundVelocity() {
        for (dir in listOf(-1f, 1f)) {
            val first = directionalStepStart(true, dir, dir, false, 0f, 0f, 1f)
            assertTrue(first.animate)
            assertEquals(16f * dir, first.offsetDp, 0f)
            val forward = directionalStepStart(true, dir, dir, true, 8f * dir, -60f * dir, 0.84f)
            assertTrue(forward.offsetDp * dir in 8f..12f)
            assertEquals(-60f * dir, forward.velocityDp, 0f)
            assertEquals(0.84f, forward.alpha, 0f)
            val reverse = directionalStepStart(true, -dir, dir, true, 8f * dir, -60f * dir, 0.84f)
            assertTrue(-dir * reverse.offsetDp in 2f..6f)
            assertEquals(0f, reverse.velocityDp, 0f)
            assertEquals(0.84f, reverse.alpha, 0f)
            val nearEnd = directionalStepStart(true, dir, dir, true, 0.1f * dir, -1000f * dir, 1f)
            assertTrue(abs(nearEnd.velocityDp) < abs(nearEnd.offsetDp) * 27f)
        }
    }

    @Test fun inactiveAndReducedMotionSlotsAlwaysReturnToIdentity() {
        val stopped = directionalStepStart(false, -1f, 1f, true, 12f, -120f, 0.85f)
        assertEquals(DirectionalStepStart(0f, 0f, 1f, false), stopped)
    }
}
