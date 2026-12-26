package com.stuassistant.app.nativeapp

import org.junit.Assert.*
import org.junit.Test

class PreviewTransitionGeometryTest {
    @Test fun opacityTracksNeverRunBackwardOrFlashThePaper() {
        var lastIn = 0f
        var lastOut = 1f
        for (i in 0..1000) {
            val t = i / 1000f
            val entering = pageBlendProgress(t, true)
            val leaving = 1f - pageBlendProgress(t, false)
            assertTrue(entering >= lastIn && leaving <= lastOut)
            assertTrue(entering + (1 - entering) * leaving >= .8399f)
            lastIn = entering
            lastOut = leaving
        }
        assertEquals(1f, lastIn, .00001f)
        assertEquals(0f, lastOut, .00001f)
    }

    @Test fun shortReversalsKeepTheCompositingOrderAndFinishSooner() {
        val a = NativePageRoute("today", "home")
        val b = NativePageRoute("week", "home")
        val ab = reducePageTransitionPlan(initialWarmTabHostState(a).transitionPlan, b, false, PageVisual.Rest, null)
        val ba = reducePageTransitionPlan(ab, a, false, PageVisual(.26f, 12f, .996f), PageVisual(.88f, -4f, .998f))
        assertTrue(ba.exitingOnTop)
        assertTrue(pageBlendMillis(ba) < pageBlendMillis(ab))
        val again = reducePageTransitionPlan(ba, b, false, PageVisual(.90f,-3f,.998f), PageVisual(.15f,14f,.994f))
        assertFalse(again.exitingOnTop)
        assertEquals("today", again.exiting?.screenKey)
    }

    @Test fun focusAreaMatchesDrawnEventsAtBothDensities() {
        val start = AcademicClock.dayStart("2026-12-26")
        val mark = CalendarMark("sample", "组会", start + 900*60000L, start + 960*60000L)
        val slots = calendarDaySlots(listOf(mark), start)
        for (single in listOf(true, false)) for (scale in listOf(1f, 2.75f)) {
            val width = 360f * scale
            val lanes = CalendarLanes(single)
            val box = calendarBoxes(slots, start, 720f, 360f, width, 400f * scale, scale, lanes).single()
            assertTrue(box.left >= lanes.gutterDp * scale && box.right <= width)
            assertEquals(0, lanes.dayOffset((box.left + box.right) / 2, width, scale))
            assertEquals(if (single) 0 else 1, lanes.dayOffset(width - 8*scale, width, scale))
        }
    }

    @Test fun firstPaintCentersTheDraftWithoutPanningThroughMorning() {
        val midnight = AcademicClock.dayStart("2026-12-26")
        fun window(start: Int) = calendarWindow(CalendarMark("x", "组会",
            midnight + start * 60000L, midnight + (start + 60) * 60000L))
        assertEquals(750f to 360f, window(900))
        assertEquals(0f to 360f, window(0))
        assertEquals(1080f to 360f, window(1370))
        assertEquals(480f to 360f, calendarWindow(null))
    }

    @Test fun waterlineOnlyRunsAroundTheSelectedClass() {
        assertNull(campusWaterline(119,180,280))
        assertEquals(.5f, campusWaterline(150,180,280)!!, .001f)
        assertEquals(0f, campusWaterline(180,180,280)!!, .001f)
        assertEquals(.5f, campusWaterline(230,180,280)!!, .001f)
        assertNull(campusWaterline(280,180,280))
        assertNull(campusWaterline(180,180,180))
    }
}
