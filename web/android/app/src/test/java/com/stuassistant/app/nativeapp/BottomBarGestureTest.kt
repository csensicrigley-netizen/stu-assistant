package com.stuassistant.app.nativeapp

import com.stuassistant.app.glass.DragLockDecision
import com.stuassistant.app.glass.TabDragMath
import org.junit.Assert.assertEquals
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
}
