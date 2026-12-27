package com.stuassistant.app.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePageTransitionTest {

    @Test fun dockUsesOnlyTheDestinationDuringAQuickReversal() {
        var host = initialWarmTabHostState(NativePageRoute("today", "home"))
        for (tab in listOf("items", "week", "items", "today", "me")) {
            val plan = reduceWarmTabHost(host, NativePageRoute(tab, "home"),
                reducedMotion = false, activeVisual = PageVisual.Rest, exitingVisual = null)
            host = singleFaceTabSwitch(plan)
            assertNull(host.transitionPlan.exiting)
            assertEquals(listOf(tab), host.slots.filter { it.isPageVisible }.map { it.screenKey })
            assertEquals(1f, host.transitionPlan.active.startVisual.alpha, 0f)
            assertTrue(kotlin.math.abs(host.transitionPlan.active.startVisual.translationXDp) <= 9f)
        }
        val detail = reduceWarmTabHost(host, NativePageRoute("import", "home"),
            reducedMotion = false, activeVisual = PageVisual.Rest, exitingVisual = null)
        assertNotNull(singleFaceTabSwitch(detail).transitionPlan.exiting)
        val instant = reduceWarmTabHost(host, NativePageRoute("week", "home"),
            reducedMotion = true, activeVisual = PageVisual.Rest, exitingVisual = null)
        assertFalse(singleFaceTabSwitch(instant).transitionPlan.isAnimating)
    }

    @Test fun foldHasNoResidualRotationAndReversesWithoutAJump() {
        for (deep in listOf(false, true)) {
            for (x in listOf(0f, -.02f, .02f)) assertEquals(0f, pageFoldDegrees(x, deep), 0f)
            for (x in listOf(.1f, 5f, 16f, 26f, 480f)) {
                assertEquals(-pageFoldDegrees(x, deep), pageFoldDegrees(-x, deep), .001f)
                assertTrue(pageFoldDegrees(x, deep) in -14f..0f)
            }
        }
        assertTrue(pageFoldDegrees(15f, true) < pageFoldDegrees(15f, false))
    }

    @Test fun liquidTrackFollowsThePhysicalTabOrderAndClampsStaleSelections() {
        assertEquals(0, physicalSelectorIndex(4, 0, true))
        assertEquals(0, physicalSelectorIndex(-1, 4, false))
        assertEquals(0, physicalSelectorIndex(6, 4, true))
        for (i in 0..3) {
            assertEquals(i, physicalSelectorIndex(i, 4, false))
            assertEquals(3 - i, physicalSelectorIndex(i, 4, true))
        }
    }

    @Test fun memoryPressureDropsOnlyDormantTabsWhileMotionKeepsItsLayers() {
        var host = initialWarmTabHostState(NativePageRoute("today", "home"))
        for (name in listOf("week", "items", "campus", "me")) {
            host = prewarmPrimaryTab(host, NativePageRoute(name, "home"))
        }
        assertEquals(5, host.slots.size)
        val moving = reduceWarmTabHost(host, NativePageRoute("items:school", "home"),
            reducedMotion = false, activeVisual = PageVisual.Rest, exitingVisual = null)
        val trimmed = trimWarmTabs(moving)
        assertTrue(trimmed.transitionPlan === moving.transitionPlan)
        assertEquals(setOf("today", "items"), trimmed.slots.map { it.screenKey }.toSet())
        val resting = trimWarmTabs(settleWarmTabHostAll(trimmed))
        assertEquals("items:school", resting.slots.single().route.route)
        assertTrue(trimWarmTabs(resting) === resting)
    }

    @Test fun constrainedNavigationNeverRetainsAnUnusedTab() {
        var host = initialWarmTabHostState(NativePageRoute("today", "home"))
        val names = listOf("week", "items:inbox", "campus:calendar", "me", "import", "today")
        repeat(300) { index ->
            val target = NativePageRoute(names[index % names.size], "calendar")
            host = trimWarmTabs(reduceWarmTabHost(host, target, reducedMotion = index % 3 == 1,
                activeVisual = PageVisual.Rest, exitingVisual = null))
            assertTrue(host.slots.size <= 2)
            host = trimWarmTabs(settleWarmTabHostAll(host))
            assertEquals(target.screenKey, host.slots.single().screenKey)
        }
    }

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

        assertTrue(me.isPrimaryTab)
        assertTrue(meSources.isPrimaryTab)
        assertFalse(medical.isPrimaryTab)
        assertFalse(importRoute.isPrimaryTab)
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
    fun reducePageTransitionPlan_handlesRapidReversalWithSpatialAndVelocityContinuity() {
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

        // Mid-flight reversal back to "today" while "today" is still exiting with live velocities.
        val midItemsVisual = PageVisual(alpha = 0.62f, translationXDp = 8f, scale = 0.996f)
        val midTodayVisual = PageVisual(alpha = 0.54f, translationXDp = -6f, scale = 0.997f)
        val midItemsVelocity = PageVisualVelocity(alphaPerSec = 5.4f, translationXDpPerSec = -180f, scalePerSec = 0.02f)
        val midTodayVelocity = PageVisualVelocity(alphaPerSec = -4.2f, translationXDpPerSec = -95f, scalePerSec = -0.01f)
        val reversed = reducePageTransitionPlan(
            previous = toItems,
            target = NativePageRoute("today", "home"),
            reducedMotion = false,
            activeVisual = midItemsVisual,
            exitingVisual = midTodayVisual,
            activeVelocity = midItemsVelocity,
            exitingVelocity = midTodayVelocity,
        )

        assertEquals("today", reversed.active.screenKey)
        assertEquals("items", reversed.exiting?.screenKey)
        assertNotEquals(reversed.active.screenKey, reversed.exiting?.screenKey)
        // Promoted "today" continues smoothly from its exact in-flight transform and velocity.
        assertEquals(midTodayVisual, reversed.active.startVisual)
        assertEquals(PageVisual.Rest, reversed.active.endVisual)
        assertEquals(midTodayVelocity, reversed.active.initialVelocity)
        // Demoted "items" exits smoothly from its exact in-flight transform and velocity.
        assertEquals(midItemsVisual, reversed.exiting?.startVisual)
        assertEquals(exitEndVisual(PageTransitionKind.TAB_BACKWARD), reversed.exiting?.endVisual)
        assertEquals(midItemsVelocity, reversed.exiting?.initialVelocity)
    }

    @Test
    fun reducePageTransitionPlan_retainsMoreVisiblePageAndPreventsOpacityDipOnRapidThreeWaySwitch() {
        val initial = idlePlan("today")
        val toWeek = reducePageTransitionPlan(
            previous = initial,
            target = NativePageRoute("week", "home"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )

        // Rapid A -> B -> C while B ("week") is still barely visible compared to A ("today").
        val barelyVisibleWeek = PageVisual(alpha = 0.18f, translationXDp = 14f, scale = 0.995f)
        val midCrossfadeToday = PageVisual(alpha = 0.56f, translationXDp = -5f, scale = 0.998f)
        val todayVel = PageVisualVelocity(alphaPerSec = -3.8f, translationXDpPerSec = -110f)
        val toMe = reducePageTransitionPlan(
            previous = toWeek,
            target = NativePageRoute("me", "home"),
            reducedMotion = false,
            activeVisual = barelyVisibleWeek,
            exitingVisual = midCrossfadeToday,
            activeVelocity = PageVisualVelocity(translationXDpPerSec = -200f),
            exitingVelocity = todayVel,
        )

        assertEquals("me", toMe.active.screenKey)
        assertEquals("today", toMe.exiting?.screenKey)
        assertEquals(midCrossfadeToday, toMe.exiting?.startVisual)
        assertEquals(todayVel, toMe.exiting?.initialVelocity)
        // Incoming "me" receives an anti-flash alpha floor + directional scrub velocity.
        assertTrue(
            "Incoming tab during mid-crossfade interruption must lift starting alpha to avoid background flash",
            toMe.active.startVisual.alpha > 0.20f,
        )
        assertTrue(
            "Forward scrub interruption should carry negative X velocity toward Rest",
            toMe.active.initialVelocity.translationXDpPerSec < 0f,
        )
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

    @Test
    fun warmTabHost_retainsMaxFivePrimaryTabsAndDisposesMedicalAndImportAfterExit() {
        var host = initialWarmTabHostState(NativePageRoute("today", "home"), resetKey = false to 0)
        assertEquals(setOf("today"), host.warmPrimaryRoutes.keys)

        // Visit all 5 primary tabs and settle each transition.
        for (tab in listOf("week", "items:school", "campus:notices", "me:sources")) {
            val campusView = if (tab.startsWith("campus:")) tab.substringAfter(':') else "notices"
            host = reduceWarmTabHost(
                previous = host,
                target = NativePageRoute(tab, campusView),
                reducedMotion = false,
                activeVisual = PageVisual.Rest,
                exitingVisual = null,
            )
            host = settleWarmTabHostAll(host)
        }

        assertEquals(PRIMARY_TAB_SCREEN_KEYS.toSet(), host.warmPrimaryRoutes.keys)
        assertEquals(5, host.warmPrimaryRoutes.size)
        assertEquals(5, host.slots.size)
        // Only "me" is ACTIVE; the other 4 primary tabs are DORMANT (unplaced, not visible).
        val byKey = host.slots.associateBy { it.screenKey }
        assertEquals(PageSlotRole.ACTIVE, byKey.getValue("me").role)
        assertTrue(byKey.getValue("me").isPageVisible)
        for (dormantKey in listOf("today", "week", "items", "campus")) {
            val slot = byKey.getValue(dormantKey)
            assertEquals(PageSlotRole.DORMANT, slot.role)
            assertTrue(slot.isDormant)
            assertFalse(slot.isPageVisible)
            assertNull(slot.descriptor)
        }
        // Dormant `items` normalizes its stored route to `"items"` so future `items:school`
        // deep-links always trigger a fresh route transition.
        assertEquals("items", host.warmPrimaryRoutes.getValue("items").route)

        // Push transient sub-page `medical`: `medical` mounts as ACTIVE, `me` is EXITING,
        // `warmPrimaryRoutes` stays capped at 5 primary tabs (never retaining `medical`).
        host = reduceWarmTabHost(
            previous = host,
            target = NativePageRoute("medical", "notices"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        assertFalse("medical" in host.warmPrimaryRoutes)
        assertEquals(5, host.warmPrimaryRoutes.size)
        assertEquals(PageSlotRole.ACTIVE, host.slots.first { it.screenKey == "medical" }.role)
        assertEquals(PageSlotRole.EXITING, host.slots.first { it.screenKey == "me" }.role)

        // Once push settles, `me` stays warm (DORMANT) while `medical` is ACTIVE.
        host = settleWarmTabHostAll(host)
        assertEquals(PageSlotRole.DORMANT, host.slots.first { it.screenKey == "me" }.role)
        assertEquals(PageSlotRole.ACTIVE, host.slots.first { it.screenKey == "medical" }.role)

        // Push `import` from `medical`, then pop back to `me:sources`.
        host = reduceWarmTabHost(
            previous = host,
            target = NativePageRoute("import", "notices"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        host = settleWarmTabHostAll(host)
        assertNull("Disposed medical must no longer exist in slots", host.slots.firstOrNull { it.screenKey == "medical" })
        assertEquals(PageSlotRole.ACTIVE, host.slots.first { it.screenKey == "import" }.role)

        // Pop `import` -> `me:sources`: `import` is EXITING on top while warm `me` reveals underneath.
        host = reduceWarmTabHost(
            previous = host,
            target = NativePageRoute("me:sources", "notices"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        val exitingImport = host.slots.first { it.screenKey == "import" }
        val revealingMe = host.slots.first { it.screenKey == "me" }
        assertEquals(PageSlotRole.EXITING, exitingImport.role)
        assertEquals(PageSlotRole.ACTIVE, revealingMe.role)
        assertTrue("Popping subpage must render above revealed warm parent", exitingImport.zIndex > revealingMe.zIndex)

        // As soon as `import` exit completes, `import` is completely disposed from slots!
        host = settleWarmTabHostExiting(host)
        assertNull("Transient import must dispose immediately after exit", host.slots.firstOrNull { it.screenKey == "import" })
        assertEquals(5, host.slots.size)
        assertEquals(5, host.warmPrimaryRoutes.size)
    }

    @Test
    fun warmTabHost_clearsAllWarmSlotsImmediatelyOnResetEpochOrPreviewToggle() {
        var host = initialWarmTabHostState(NativePageRoute("today", "home"), resetKey = false to 0)
        for (key in listOf("week", "items", "campus", "me")) {
            host = settleWarmTabHostAll(
                reduceWarmTabHost(
                    previous = host,
                    target = NativePageRoute(key, "home"),
                    resetKey = false to 0,
                    reducedMotion = true,
                    activeVisual = PageVisual.Rest,
                    exitingVisual = null,
                ),
            )
        }
        assertEquals(5, host.warmPrimaryRoutes.size)

        // Sign-out / reset increments shellResetEpoch -> clears all 4 other warm tabs immediately.
        val afterReset = reduceWarmTabHost(
            previous = host,
            target = NativePageRoute("today", "home"),
            resetKey = false to 1,
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        assertEquals(false to 1, afterReset.resetKey)
        assertEquals(setOf("today"), afterReset.warmPrimaryRoutes.keys)
        assertEquals(1, afterReset.slots.size)
        assertEquals("today", afterReset.slots.single().screenKey)
        assertFalse(afterReset.transitionPlan.isAnimating)
    }

    @Test
    fun staggeredPrewarm_prioritizesNearestNeighborsAndPausesDuringTransitions() {
        var host = initialWarmTabHostState(NativePageRoute("items", "home"))
        // Entering items should warm its two neighbors, not eagerly instantiate every tab.
        val order = mutableListOf<String>()
        while (true) {
            val next = nextPrewarmPrimaryRoute(host, defaultCampusView = "notices") ?: break
            order += next.screenKey
            host = prewarmPrimaryTab(host, next)
        }
        assertEquals(listOf("week", "campus"), order)
        assertEquals("notices", host.warmPrimaryRoutes.getValue("campus").campusView)
        assertNull(nextPrewarmPrimaryRoute(host))

        // While a transition is animating, prewarm immediately pauses (returns null).
        val animatingHost = reduceWarmTabHost(
            previous = initialWarmTabHostState(NativePageRoute("today", "home")),
            target = NativePageRoute("week", "home"),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        assertTrue(animatingHost.transitionPlan.isAnimating)
        assertNull(nextPrewarmPrimaryRoute(animatingHost))

        // Transient routes (`medical`, `import`) are ignored by prewarmPrimaryTab.
        val unchanged = prewarmPrimaryTab(
            initialWarmTabHostState(NativePageRoute("today", "home")),
            NativePageRoute("medical", "home"),
        )
        assertFalse("medical" in unchanged.warmPrimaryRoutes)
    }

    @Test
    fun prewarm_stopsAtOneNeighborOnLaunchAndResumesAfterNavigation() {
        val launch = initialWarmTabHostState(NativePageRoute("today", "home"))
        val warm = prewarmPrimaryTab(launch, requireNotNull(nextPrewarmPrimaryRoute(launch)))
        assertEquals(setOf("today", "week"), warm.warmPrimaryRoutes.keys)
        assertNull(nextPrewarmPrimaryRoute(warm))
        val week = reduceWarmTabHost(
            previous = warm,
            target = NativePageRoute("week", "home"),
            reducedMotion = true,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        assertEquals("items", nextPrewarmPrimaryRoute(week)?.screenKey)
        assertTrue("today" in week.warmPrimaryRoutes)
        assertNull(nextPrewarmPrimaryRoute(initialWarmTabHostState(NativePageRoute("import", "home"))))
    }

    @Test
    fun warmSubRouteHelpers_normalizeCampusDeepLinksAndSyncWarmCampusView() {
        assertEquals("home", normalizeCampusSection("home"))
        assertEquals("notices", normalizeCampusSection("notices"))
        assertEquals("life", normalizeCampusSection("bus"))
        assertEquals("life", normalizeCampusSection("network"))
        assertEquals("life", normalizeCampusSection("charging"))
        assertEquals("calendar", normalizeCampusSection("calendar"))

        // When `campus` is already warm in background and outer `campusView` changes via deep-link,
        // `warmPrimaryRoutes["campus"]` stays synchronized without duplicating slots.
        var host = initialWarmTabHostState(NativePageRoute("campus", "home"))
        host = settleWarmTabHostAll(
            reduceWarmTabHost(
                previous = host,
                target = NativePageRoute("today", "home"),
                reducedMotion = true,
                activeVisual = PageVisual.Rest,
                exitingVisual = null,
            ),
        )
        val deepLinked = reduceWarmTabHost(
            previous = host,
            target = NativePageRoute("campus:bus", normalizeCampusSection("bus")),
            reducedMotion = false,
            activeVisual = PageVisual.Rest,
            exitingVisual = null,
        )
        assertEquals("life", deepLinked.transitionPlan.active.route.campusView)
        assertEquals("life", deepLinked.warmPrimaryRoutes.getValue("campus").campusView)
    }
}
