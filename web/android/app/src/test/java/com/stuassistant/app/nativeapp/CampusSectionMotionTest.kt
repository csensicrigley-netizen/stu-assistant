package com.stuassistant.app.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Test

class CampusSectionMotionTest {
    @Test fun sectionChangesStayOpaqueAndBoundedInBothDirections() {
        for (sign in listOf(-1f, 1f)) {
            val first = directionalStepStart(true, sign, sign, false, 0f, 0f, 1f, translationOnly = true)
            assertEquals(DirectionalStepStart(9f * sign, 0f, 1f, true), first)

            val again = directionalStepStart(true, sign, sign, true, 5f * sign, -90f * sign, .84f, translationOnly = true)
            assertEquals(DirectionalStepStart(5f * sign, 0f, 1f, true), again)

            val reverse = directionalStepStart(true, -sign, sign, true, 5f * sign, -90f * sign, .84f, translationOnly = true)
            assertEquals(DirectionalStepStart(-4f * sign, 0f, 1f, true), reverse)
        }
    }

    @Test fun disabledSectionMotionSettlesEvenOnReversal() {
        val stopped = directionalStepStart(false, -1f, 1f, true, 6f, -90f, .86f, translationOnly = true)
        assertEquals(DirectionalStepStart(0f, 0f, 1f, false), stopped)
    }
}
