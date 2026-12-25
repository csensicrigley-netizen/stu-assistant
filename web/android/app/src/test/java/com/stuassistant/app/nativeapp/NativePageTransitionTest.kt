package com.stuassistant.app.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePageTransitionTest {

    private fun idlePlan(route: String, campusView: String = "home"): PageTransitionPlan =
        PageTransitionPlan(
            active = PageSlotDescriptor(
                route = NativePageRoute(route, campusView),
                startVisual = PageVisual.Rest,
                endVisual = PageVisual.Rest,
                animated = false,
                isExiting = false,
            ),
        )

    @Test
    fun routeMetadata_preservesMeTabWhileSeparatingPushedSubpages() {
        val me = NativePageRoute("me", "home")
        val meSources = NativePageRoute("me:sources", "home")
        val medical = NativePageRoute("medical", "home")
        val importRoute = NativePageRoute("import", "home")

        assertEquals("me", me.tab)
        assertEquals("me", meSources.tab)
        assertEquals("me", medical.tab)
        assertEquals("me", importRoute.tab)
        assertEquals(4, medical.index)
        assertEquals(4, importRoute.index)

        assertEquals("me", me.screenKey)
        assertEquals("me", meSources.screenKey)
        assertEquals("medical", medical.screenKey)
        assertEquals("import", importRoute.screenKey)

        assertEquals(0, me.depth)
        assertEquals(0, meSources.depth)
        assertEquals(1, medical.depth)
        assertEquals(1, importRoute.depth)
    }

    @Test
    fun resolvePageTransition_classifiesTabsSubpagesAndSameScreenUpdates() {
        val today = NativePageRoute("today", "home")
        val week = NativePageRoute("week", "home")
        val items = NativePageRoute("items", "home")
        val itemsSchool = NativePageRoute("items:school", "home")
        val campusHome = NativePageRoute("campus", "home")
        val campusNotices = NativePageRoute("campus:notices", "notices")
        val me = NativePageRoute("me", "home")
        val meSources = NativePageRoute("me:sources", "home")
        val medical = NativePageRoute("medical", "home")
        val importRoute = NativePageRoute("import", "home")

        assertEquals(PageTransitionKind.TAB_FORWARD, resolvePageTransition(today, week))
        assertEquals(PageTransitionKind.TAB_FORWARD, resolvePageTransition(today, me))
        assertEquals(PageTransitionKind.TAB_BACKWARD, resolvePageTransition(me, today))
        assertEquals(PageTransitionKind.TAB_BACKWARD, resolvePageTransition(items, week))

        assertEquals(PageTransitionKind.SUBPAGE_PUSH, resolvePageTransition(me, medical))
        assertEquals(PageTransitionKind.SUBPAGE_PUSH, resolvePageTransition(meSources, importRoute))
        assertEquals(PageTransitionKind.SUBPAGE_POP, resolvePageTransition(medical, me))
        assertEquals(PageTransitionKind.SUBPAGE_POP, resolvePageTransition(importRoute, me))
        assertEquals(PageTransitionKind.SUBPAGE_PUSH, resolvePageTransition(medical, importRoute))

        assertNull(resolvePageTransition(me, meSources))
        assertNull(resolvePageTransition(meSources, me))
        assertNull(resolvePageTransition(items, itemsSchool))
        assertNull(resolvePageTransition(campusHome, campusNotices))
    }

    @Test
    fun subpagePop_keepsExitingLayerOnTopWhileRevealingParentUnderneath() {
        assertTrue(exitingLayerOnTop(PageTransitionKind.SUBPAGE_POP))
        assertFalse(exitingLayerOnTop(PageTransitionKind.SUBPAGE_PUSH))
        assertFalse(exitingLayerOnTop(PageTransitionKind.TAB_FORWARD))
        assertFalse(exitingLayerOnTop(PageTransitionKind.TAB_BACKWARD))

        val popEnter = enterStartVisual(PageTransitionKind.SUBPAGE_POP)
        val popExit = exitEndVisual(PageTransitionKind.SUBPAGE_POP)
        assertTrue("Revealed parent should enter from left", popEnter.translationXDp < 0f)
        assertTrue("Revealed parent should start partially opaque to avoid background flash", popEnter.alpha >= 0.4f)
        assertTrue("Popping subpage should exit to the right", popExit.translationXDp > 0f)
        assertEquals(0f, popExit.alpha, 0.0001f)
    }

    @Test
    fun interpolatePageVisual_clampsOvershootAndPreventsAlphaDipOrTwitch() {
        val start = enterStartVisual(PageTransitionKind.TAB_FORWARD)
        val end = PageVisual.Rest

        // Even if an upstream driver ever passes > 1.0 or < 0.0, visual must never overshoot.
        val over = interpolatePageVisual(start, end, motionProgress = 1.15f, alphaProgress = 1.2f)
        assertEquals(1f, over.alpha, 0.0001f)
        assertEquals(0f, over.translationXDp, 0.0001f)
        assertEquals(1f, over.scale, 0.0001f)

        val under = interpolatePageVisual(start, end, motionProgress = -0.2f, alphaProgress = -0.1f)
        assertEquals(start.alpha, under.alpha, 0.0001f)
        assertEquals(start.translationXDp, under.translationXDp, 0.0001f)
        assertEquals(start.scale, under.scale, 0.0001f)
    }

    @Test
    fun reducePageTransitionPlan_handlesRapidReversalWithoutDuplicateScreenKeys() {
        val initial = idlePlan("today")
        val toItems = reducePageTransitionPlan(
            previous = initial,
            target = NativePageRoute("items", "home"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        assertEquals("items", toItems.active.screenKey)
        assertEquals("today", toItems.exiting?.screenKey)
        assertNotEquals(toItems.active.screenKey, toItems.exiting?.screenKey)

        // Mid-flight reversal back to "today" while "today" is still exiting.
        val midItemsVisual = PageVisual(alpha = 0.62f, translationXDp = 8f, scale = 0.996f)
        val midTodayVisual = PageVisual(alpha = 0.54f, translationXDp = -6f, scale = 0.997f)
        val reversed = reducePageTransitionPlan(
            previous = toItems,
            target = NativePageRoute("today", "home"),
            reducedMotion = false,
            activeVisual = midItemsVisual,
            exitingVisual = midTodayVisual,
        )

        assertEquals("today", reversed.active.screenKey)
        assertEquals("items", reversed.exiting?.screenKey)
        assertNotEquals(reversed.active.screenKey, reversed.exiting?.screenKey)
        // Promoted "today" continues smoothly from its exact in-flight transform.
        assertEquals(midTodayVisual, reversed.active.startVisual)
        assertEquals(PageVisual.Rest, reversed.active.endVisual)
        // Demoted "items" exits smoothly from its exact in-flight transform.
        assertEquals(midItemsVisual, reversed.exiting?.startVisual)
        assertEquals(exitEndVisual(PageTransitionKind.TAB_BACKWARD), reversed.exiting?.endVisual)
    }

    @Test
    fun reducePageTransitionPlan_retainsMoreVisiblePageOnRapidThreeWaySwitch() {
        val initial = idlePlan("today")
        val toWeek = reducePageTransitionPlan(
            previous = initial,
            target = NativePageRoute("week", "home"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )

        // Rapid A -> B -> C while B ("week") is still barely visible compared to A ("today").
        val barelyVisibleWeek = PageVisual(alpha = 0.18f, translationXDp = 16f, scale = 0.993f)
        val stillVisibleToday = PageVisual(alpha = 0.82f, translationXDp = -3f, scale = 0.999f)
        val toMe = reducePageTransitionPlan(
            previous = toWeek,
            target = NativePageRoute("me", "home"),
            reducedMotion = false,
            activeVisual = barelyVisibleWeek,
            exitingVisual = stillVisibleToday,
        )

        assertEquals("me", toMe.active.screenKey)
        assertEquals("today", toMe.exiting?.screenKey)
        assertEquals(stillVisibleToday, toMe.exiting?.startVisual)
    }

    @Test
    fun reducePageTransitionPlan_sameScreenUpdatePreservesRunningTransition() {
        val initial = idlePlan("today")
        val toMeSources = reducePageTransitionPlan(
            previous = initial,
            target = NativePageRoute("me:sources", "home"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        assertEquals(1, toMeSources.generation)
        assertNotNull(toMeSources.exiting)

        val backToMeMain = reducePageTransitionPlan(
            previous = toMeSources,
            target = NativePageRoute("me", "home"),
            reducedMotion = false,
            activeVisual = PageVisual(0.5f, 10f, 0.996f),
            exitingVisual = PageVisual(0.6f, -5f, 0.997f),
        )
        assertEquals("me", backToMeMain.active.route.route)
        assertEquals(toMeSources.generation, backToMeMain.generation)
        assertEquals("today", backToMeMain.exiting?.screenKey)
    }

    @Test
    fun reducePageTransitionPlan_reducedMotionSettlesImmediatelyWithNoExitingLayer() {
        val initial = idlePlan("today")
        val inFlight = reducePageTransitionPlan(
            previous = initial,
            target = NativePageRoute("items", "home"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        val reduced = reducePageTransitionPlan(
            previous = inFlight,
            target = NativePageRoute("me", "home"),
            reducedMotion = true,
            activeVisual = PageVisual(0.5f, 10f, 0.995f),
            exitingVisual = PageVisual(0.5f, -7f, 0.997f),
        )
        assertEquals("me", reduced.active.screenKey)
        assertFalse(reduced.active.animated)
        assertNull(reduced.exiting)
        assertFalse(reduced.isAnimating)
    }
}
