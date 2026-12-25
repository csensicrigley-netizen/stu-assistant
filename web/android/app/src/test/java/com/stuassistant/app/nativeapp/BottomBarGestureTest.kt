package com.stuassistant.app.nativeapp

import com.stuassistant.app.glass.ContinuousDragKernel
import com.stuassistant.app.glass.DragLockDecision
import com.stuassistant.app.glass.TabDragMath
import com.stuassistant.app.glass.TabScrubSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomBarGestureTest {

    @Test
    fun bottomBarLockForgivesThumbArcsAndStartsFromAnyTab() {
        val touchSlop = 24f
        // Tiny tap jitter stays pending.
        assertEquals(
            DragLockDecision.PENDING,
            TabDragMath.evaluateHorizontalLock(
                totalDx = 4f,
                totalDy = 3f,
                touchSlop = touchSlop,
                yieldToVerticalScroll = false,
                startedOnSelected = false,
            ),
        )
        // Responsive lock even when drag starts on an unselected tab.
        assertEquals(
            DragLockDecision.LOCK_HORIZONTAL,
            TabDragMath.evaluateHorizontalLock(
                totalDx = 10f,
                totalDy = 4f,
                touchSlop = touchSlop,
                yieldToVerticalScroll = false,
                startedOnSelected = false,
            ),
        )
        // One-handed thumb arc with noticeable vertical drift still locks horizontally.
        assertEquals(
            DragLockDecision.LOCK_HORIZONTAL,
            TabDragMath.evaluateHorizontalLock(
                totalDx = 24f,
                totalDy = -26f,
                touchSlop = touchSlop,
                yieldToVerticalScroll = false,
                startedOnSelected = true,
            ),
        )
        // Only a steep straight-up swipe away from the floating dock aborts vertically.
        assertEquals(
            DragLockDecision.ABORT_VERTICAL,
            TabDragMath.evaluateHorizontalLock(
                totalDx = 8f,
                totalDy = -64f,
                touchSlop = touchSlop,
                yieldToVerticalScroll = false,
                startedOnSelected = true,
            ),
        )
    }

    @Test
    fun scrollableSegmentedControlYieldsCleanlyToVerticalScroll() {
        val touchSlop = 24f
        assertEquals(
            DragLockDecision.ABORT_VERTICAL,
            TabDragMath.evaluateHorizontalLock(
                totalDx = 6f,
                totalDy = 26f,
                touchSlop = touchSlop,
                yieldToVerticalScroll = true,
                startedOnSelected = true,
            ),
        )
        assertEquals(
            DragLockDecision.LOCK_HORIZONTAL,
            TabDragMath.evaluateHorizontalLock(
                totalDx = 14f,
                totalDy = 4f,
                touchSlop = touchSlop,
                yieldToVerticalScroll = true,
                startedOnSelected = false,
            ),
        )
    }

    @Test
    fun tabIndexForXMapsAllFiveTabsAndRimOffsetsInLtrAndRtl() {
        val padding = 12f
        val contentWidth = 1000f // 5 tabs * 200px
        assertEquals(0, TabDragMath.tabIndexForX(0f, padding, contentWidth, 5, isLtr = true))
        assertEquals(0, TabDragMath.tabIndexForX(112f, padding, contentWidth, 5, isLtr = true))
        assertEquals(1, TabDragMath.tabIndexForX(312f, padding, contentWidth, 5, isLtr = true))
        assertEquals(2, TabDragMath.tabIndexForX(512f, padding, contentWidth, 5, isLtr = true))
        assertEquals(4, TabDragMath.tabIndexForX(912f, padding, contentWidth, 5, isLtr = true))
        assertEquals(4, TabDragMath.tabIndexForX(1024f, padding, contentWidth, 5, isLtr = true))

        // RTL mirrors indices symmetrically.
        assertEquals(4, TabDragMath.tabIndexForX(112f, padding, contentWidth, 5, isLtr = false))
        assertEquals(2, TabDragMath.tabIndexForX(512f, padding, contentWidth, 5, isLtr = false))
        assertEquals(0, TabDragMath.tabIndexForX(912f, padding, contentWidth, 5, isLtr = false))

        // Safe on degenerate counts / widths / NaN.
        assertEquals(0, TabDragMath.tabIndexForX(Float.NaN, padding, contentWidth, 5, isLtr = true))
        assertEquals(0, TabDragMath.tabIndexForX(500f, padding, 0f, 5, isLtr = true))
        assertEquals(0, TabDragMath.tabIndexForX(500f, padding, contentWidth, 1, isLtr = true))
    }

    @Test
    fun dragPositionTracksContinuousRelativeMotionOnSelectedTabAndDirectFingerOnUnselectedTab() {
        val padding = 12f
        val contentWidth = 1000f // 5 tabs * 200px

        // Started on selected tab 0: tracks 1:1 with totalDx across full bar with zero drift.
        assertEquals(
            0f,
            TabDragMath.dragPositionForTabBar(
                startedOnSelected = true,
                startSelectedIndex = 0,
                totalDx = 0f,
                pointerX = 112f,
                paddingStartPx = padding,
                contentWidthPx = contentWidth,
                tabsCount = 5,
                isLtr = true,
            ),
            0.001f,
        )
        assertEquals(
            2.5f,
            TabDragMath.dragPositionForTabBar(
                startedOnSelected = true,
                startSelectedIndex = 0,
                totalDx = 500f,
                pointerX = 612f,
                paddingStartPx = padding,
                contentWidthPx = contentWidth,
                tabsCount = 5,
                isLtr = true,
            ),
            0.001f,
        )
        // RTL: dragging left (negative dx) increases tab index.
        assertEquals(
            2.0f,
            TabDragMath.dragPositionForTabBar(
                startedOnSelected = true,
                startSelectedIndex = 0,
                totalDx = -400f,
                pointerX = 512f,
                paddingStartPx = padding,
                contentWidthPx = contentWidth,
                tabsCount = 5,
                isLtr = false,
            ),
            0.001f,
        )

        // Started on unselected tab (selected = 0, finger lands near center of tab 2 = 512px):
        // lens/indicator moves directly under the finger and scrubs across to tab 4.
        assertEquals(
            2.0f,
            TabDragMath.dragPositionForTabBar(
                startedOnSelected = false,
                startSelectedIndex = 0,
                totalDx = 15f,
                pointerX = 512f,
                paddingStartPx = padding,
                contentWidthPx = contentWidth,
                tabsCount = 5,
                isLtr = true,
            ),
            0.001f,
        )
        assertEquals(
            3.5f,
            TabDragMath.dragPositionForTabBar(
                startedOnSelected = false,
                startSelectedIndex = 0,
                totalDx = 315f,
                pointerX = 812f,
                paddingStartPx = padding,
                contentWidthPx = contentWidth,
                tabsCount = 5,
                isLtr = true,
            ),
            0.001f,
        )
        // Clamped cleanly at ends.
        assertEquals(
            4.0f,
            TabDragMath.dragPositionForTabBar(
                startedOnSelected = true,
                startSelectedIndex = 3,
                totalDx = 900f,
                pointerX = 1200f,
                paddingStartPx = padding,
                contentWidthPx = contentWidth,
                tabsCount = 5,
                isLtr = true,
            ),
            0.001f,
        )
    }

    @Test
    fun resolveDragTargetSupportsSlowScrubQuickFlickAndBoundedOvershoot() {
        val tabWidth = 200f

        // Slow scrub past midpoint advances; below midpoint stays.
        assertEquals(
            0,
            TabDragMath.resolveDragTargetIndex(0.42f, velocityPxPerSec = 50f, totalDx = 84f, tabWidth, 5, true),
        )
        assertEquals(
            1,
            TabDragMath.resolveDragTargetIndex(0.55f, velocityPxPerSec = 50f, totalDx = 110f, tabWidth, 5, true),
        )

        // Short crisp flick right (only 0.30 tab distance, velocity = 700 px/s = 3.5 tabs/s) advances to tab 1.
        assertEquals(
            1,
            TabDragMath.resolveDragTargetIndex(0.30f, velocityPxPerSec = 700f, totalDx = 60f, tabWidth, 5, true),
        )

        // Reverse flick back left from 0.70 cancels back to tab 0.
        assertEquals(
            0,
            TabDragMath.resolveDragTargetIndex(0.70f, velocityPxPerSec = -650f, totalDx = 140f, tabWidth, 5, true),
        )

        // Bounded overshoot: fast scrub at position 1.90 NEVER jumps past ceil(1.90) == 2.
        assertEquals(
            2,
            TabDragMath.resolveDragTargetIndex(1.90f, velocityPxPerSec = 3000f, totalDx = 380f, tabWidth, 5, true),
        )

        // RTL: negative screen velocity advances tab index forward.
        assertEquals(
            1,
            TabDragMath.resolveDragTargetIndex(0.30f, velocityPxPerSec = -700f, totalDx = -60f, tabWidth, 5, false),
        )

        // Non-finite velocity safely falls back to nearest tab.
        assertEquals(
            2,
            TabDragMath.resolveDragTargetIndex(2.2f, velocityPxPerSec = Float.NaN, totalDx = 440f, tabWidth, 5, true),
        )
        assertEquals(
            0,
            TabDragMath.resolveDragTargetIndex(0.4f, velocityPxPerSec = 900f, totalDx = 80f, tabWidth, 1, true),
        )
    }

    @Test
    fun rapid240HzDragAdvancesMonotonicallyEveryFrameWithoutFreezing() {
        val kernel = ContinuousDragKernel(valueRange = 0f..4f, visibilityThreshold = 0.001f)
        kernel.syncExternalValue(0f)
        kernel.beginDrag(currentAnimatedValue = 0f, initialTarget = 0.05f, immediateLock = true)
        assertTrue(kernel.lockedOneToOne)

        val totalSamples = 72 // 72 samples at 240 Hz = 300 ms sweep from 0 -> 4
        val dtVsync = 1f / 120f // 120 Hz display (2 touch samples per VSync!)
        var prevFrameValue = 0f

        for (frame in 1..36) {
            val sampleA = ((frame * 2 - 1).toFloat() / totalSamples) * 4f
            val sampleB = ((frame * 2).toFloat() / totalSamples) * 4f
            // Two rapid 4.16 ms touch updates arrive before a single VSync frame runs:
            kernel.updateTarget(sampleA)
            kernel.updateTarget(sampleB)

            val next = kernel.stepFrame(dtVsync, reducedMotion = false)
            assertTrue("Frame $frame froze instead of advancing: $next <= $prevFrameValue", next > prevFrameValue)
            assertEquals(sampleB, next, 1e-5f)
            assertTrue("Expected positive drag velocity during sweep", kernel.valueVelocityPerSec > 1f)
            prevFrameValue = next
        }

        assertEquals(4f, kernel.currentValue, 1e-5f)

        // When finger holds stationary at tab 4, velocity decays smoothly to 0f and kernel parks at rest.
        repeat(24) {
            kernel.stepFrame(dtVsync, reducedMotion = false)
        }
        assertEquals(0f, kernel.valueVelocityPerSec, 1e-5f)
        assertTrue(kernel.isAtRest())
    }

    @Test
    fun unselectedTabCatchUpConvergesWithoutOvershootAndLocksOneToOne() {
        val kernel = ContinuousDragKernel(valueRange = 0f..4f, visibilityThreshold = 0.001f)
        kernel.syncExternalValue(0f)

        // Active tab is 0, finger touches down on unselected tab 3 and scrubs right toward 3.6.
        kernel.beginDrag(currentAnimatedValue = 0f, initialTarget = 3.0f, immediateLock = false)
        assertFalse(kernel.lockedOneToOne)

        val dtVsync = 1f / 120f
        var prev = 0f
        var lockedFrame = -1

        for (frame in 1..28) {
            val movingFingerTarget = (3.0f + frame * 0.02f).coerceAtMost(3.6f)
            kernel.updateTarget(movingFingerTarget)
            val current = kernel.stepFrame(dtVsync, reducedMotion = false)
            assertTrue("Catch-up must advance immediately from frame 1 (frame=$frame)", current > prev || current == movingFingerTarget)
            assertTrue("Critically-damped catch-up must never overshoot target", current <= movingFingerTarget + 1e-4f)
            if (kernel.lockedOneToOne && lockedFrame < 0) {
                lockedFrame = frame
            }
            if (kernel.lockedOneToOne) {
                // Once locked in, tracking must be exact 1:1 with zero lag on every subsequent frame.
                assertEquals(movingFingerTarget, current, 1e-5f)
            }
            prev = current
        }

        assertTrue("Expected catch-up to lock into 1:1 tracking within ~20 frames, got $lockedFrame", lockedFrame in 1..22)
        assertTrue(kernel.lockedOneToOne)
    }

    @Test
    fun scrubHysteresisTicksOncePerTabAndIgnoresBoundaryChatter() {
        val session = TabScrubSession(tabsCount = 5, startSelectedIndex = 0)
        assertFalse(session.onDragLocked(initialDragPos = 0.06f, uptimeMillis = 0L))

        val tickedTabs = mutableListOf<Int>()
        // Sweep 0 -> 4 in fine 0.04 tab increments: must tick strictly once for 1, 2, 3, 4.
        var t = 4L
        var pos = 0.08f
        while (pos <= 4.0f) {
            if (session.onDragMoved(pos, t)) {
                tickedTabs += session.lastTickIndex
            }
            pos += 0.04f
            t += 4L
        }
        assertEquals(listOf(1, 2, 3, 4), tickedTabs)

        // Boundary chatter around 3.49 <-> 3.51 must NOT emit any false ticks.
        val chatterTicks = mutableListOf<Int>()
        for (osc in listOf(3.52f, 3.49f, 3.51f, 3.48f, 3.52f, 3.49f)) {
            t += 4L
            if (session.onDragMoved(osc, t)) {
                chatterTicks += session.lastTickIndex
            }
        }
        assertTrue("Boundary micro-jitter must not buzz repeatedly", chatterTicks.isEmpty())

        // Reversing intentionally back into tab 3 and tab 2 ticks once each.
        for (backPos in listOf(3.35f, 3.00f, 2.35f, 2.00f)) {
            t += 8L
            if (session.onDragMoved(backPos, t)) {
                chatterTicks += session.lastTickIndex
            }
        }
        assertEquals(listOf(3, 2), chatterTicks)
    }

    @Test
    fun dwellCommitFiresOnceOnIntentionalHoldButNeverDuringFastOrSlowSweep() {
        // 1. Fast 240 Hz sweep across 0 -> 4: zero intermediate dwell commits.
        val fastSweep = TabScrubSession(tabsCount = 5, startSelectedIndex = 0)
        fastSweep.onDragLocked(0.05f, uptimeMillis = 100L)
        for (step in 1..60) {
            val pos = (step / 60f) * 4f
            val now = 100L + step * 4L
            fastSweep.onDragMoved(pos, now)
            assertEquals(-1, fastSweep.pollDwellCommit(now))
        }

        // 2. Steady moderate sweep across 0 -> 4 over 800 ms: zero intermediate dwell commits.
        val steadySweep = TabScrubSession(tabsCount = 5, startSelectedIndex = 0)
        steadySweep.onDragLocked(0.05f, uptimeMillis = 1000L)
        for (step in 1..80) {
            val pos = (step / 80f) * 4f // 0.05 tabs every 10 ms = 5 tabs/sec (> jitter threshold)
            val now = 1000L + step * 10L
            steadySweep.onDragMoved(pos, now)
            assertEquals(-1, steadySweep.pollDwellCommit(now))
        }

        // 3. Intentional drag to tab 2 + stationary hold (with capacitive micro-jitter <= 0.025f) >= 115 ms:
        val dwell = TabScrubSession(tabsCount = 5, startSelectedIndex = 0)
        dwell.onDragLocked(0.05f, uptimeMillis = 2000L)
        dwell.onDragMoved(1.10f, uptimeMillis = 2030L)
        dwell.onDragMoved(2.02f, uptimeMillis = 2060L)

        // Micro-jitter before 115 ms must not reset the dwell anchor or fire prematurely.
        dwell.onDragMoved(2.035f, uptimeMillis = 2110L)
        assertEquals(-1, dwell.pollDwellCommit(2110L))
        dwell.onDragMoved(2.005f, uptimeMillis = 2150L)
        assertEquals(-1, dwell.pollDwellCommit(2150L))
        assertTrue(dwell.remainingMillisUntilDwellCommit(2150L) in 1L..30L)

        // At 2060 + 115 = 2175 ms, dwell commits tab 2 strictly ONCE!
        assertEquals(2, dwell.pollDwellCommit(2175L))
        assertEquals(2, dwell.lastCommittedIndex)
        assertEquals(Long.MAX_VALUE, dwell.remainingMillisUntilDwellCommit(2250L))
        assertEquals(-1, dwell.pollDwellCommit(2300L))

        // Continuing finger slide from tab 2 to tab 3 and holding another 115 ms commits tab 3 once.
        dwell.onDragMoved(3.04f, uptimeMillis = 2350L)
        assertEquals(-1, dwell.pollDwellCommit(2420L))
        assertEquals(3, dwell.pollDwellCommit(2466L))
        assertEquals(-1, dwell.pollDwellCommit(2600L))
    }
}
