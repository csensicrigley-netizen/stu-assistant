package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * True only for the foreground interactive page. Exiting pages during a transition, dormant
 * warm primary tabs, and pages covered by a full-screen overlay receive `false` so their
 * BackHandlers, bottom-bar suppressors, tickers, and network probes immediately yield.
 */
internal val LocalNativePageActive = compositionLocalOf { true }

/**
 * True when a page slot is currently placed and drawn on screen (`ACTIVE` or `EXITING`), and
 * `false` when retained in a `DORMANT` warm primary-tab slot. Screens that own child
 * `LayerBackdrop` instances (such as Items) release them while `false` so dormant tabs hold
 * zero GPU `GraphicsLayer` / RenderNode VRAM.
 */
internal val LocalNativePageVisible = compositionLocalOf { true }

/** Bounded 5 primary tab keys eligible for warm retention and staggered idle prewarm. */
internal val PRIMARY_TAB_SCREEN_KEYS: List<String> =
    listOf("today", "week", "items", "campus", "me")

internal const val PREWARM_INITIAL_SETTLE_MS: Long = 450L
internal const val PREWARM_STEP_INTERVAL_MS: Long = 300L

/** The content lambda must render this snapshot rather than the latest outer route. */
internal data class NativePageRoute(val route: String, val campusView: String) {
    val tab: String
        get() = when (route.substringBefore(':')) {
            "import", "medical" -> "me"
            "today", "week", "items", "campus", "me" -> route.substringBefore(':')
            else -> "today"
        }

    val index: Int
        get() = when (tab) {
            "week" -> 1
            "items" -> 2
            "campus" -> 3
            "me" -> 4
            else -> 0
        }

    /**
     * Distinct full-screen composition key owned by [NativePageTransition].
     * - Primary tabs: `"today"`, `"week"`, `"items"`, `"campus"`, `"me"` (including `"me:*"`).
     * - Full-screen pushed routes inside the `"me"` tab: `"medical"`, `"import"`.
     */
    val screenKey: String
        get() = when {
            route == "medical" -> "medical"
            route == "import" -> "import"
            else -> tab
        }

    /** Hierarchy depth within a tab (`0` for tab roots, `1` for pushed sub-pages). */
    val depth: Int
        get() = if (screenKey == "medical" || screenKey == "import") 1 else 0

    /** Only the 5 root tabs stay warm across tab switches; pushed sub-pages dispose after exit. */
    val isPrimaryTab: Boolean
        get() = screenKey in PRIMARY_TAB_SCREEN_KEYS
}

internal enum class PageTransitionKind {
    TAB_FORWARD,
    TAB_BACKWARD,
    SUBPAGE_PUSH,
    SUBPAGE_POP,
}

internal enum class PageSlotRole {
    ACTIVE,
    EXITING,
    DORMANT,
}

internal data class PageVisual(
    val alpha: Float,
    val translationXDp: Float,
    val scale: Float,
) {
    companion object {
        val Rest = PageVisual(alpha = 1f, translationXDp = 0f, scale = 1f)
    }
}

internal data class PageVisualVelocity(
    val alphaPerSec: Float = 0f,
    val translationXDpPerSec: Float = 0f,
    val scalePerSec: Float = 0f,
) {
    companion object {
        val Zero = PageVisualVelocity()
    }
}

internal fun resolvePageTransition(
    from: NativePageRoute,
    to: NativePageRoute,
): PageTransitionKind? {
    if (from.screenKey == to.screenKey) return null
    return when {
        from.tab == to.tab -> when {
            to.depth > from.depth -> PageTransitionKind.SUBPAGE_PUSH
            to.depth < from.depth -> PageTransitionKind.SUBPAGE_POP
            else -> PageTransitionKind.SUBPAGE_PUSH
        }
        to.index > from.index -> PageTransitionKind.TAB_FORWARD
        else -> PageTransitionKind.TAB_BACKWARD
    }
}

internal fun enterStartVisual(kind: PageTransitionKind): PageVisual = when (kind) {
    PageTransitionKind.TAB_FORWARD -> PageVisual(alpha = 0f, translationXDp = 16f, scale = 0.994f)
    PageTransitionKind.TAB_BACKWARD -> PageVisual(alpha = 0f, translationXDp = -16f, scale = 0.994f)
    PageTransitionKind.SUBPAGE_PUSH -> PageVisual(alpha = 0f, translationXDp = 26f, scale = 0.992f)
    PageTransitionKind.SUBPAGE_POP -> PageVisual(alpha = 0.50f, translationXDp = -12f, scale = 0.994f)
}

internal fun exitEndVisual(kind: PageTransitionKind): PageVisual = when (kind) {
    PageTransitionKind.TAB_FORWARD -> PageVisual(alpha = 0f, translationXDp = -12f, scale = 0.996f)
    PageTransitionKind.TAB_BACKWARD -> PageVisual(alpha = 0f, translationXDp = 12f, scale = 0.996f)
    PageTransitionKind.SUBPAGE_PUSH -> PageVisual(alpha = 0f, translationXDp = -12f, scale = 0.994f)
    PageTransitionKind.SUBPAGE_POP -> PageVisual(alpha = 0f, translationXDp = 26f, scale = 0.996f)
}

internal fun exitingLayerOnTop(kind: PageTransitionKind): Boolean =
    kind == PageTransitionKind.SUBPAGE_POP

internal fun interpolatePageVisual(
    from: PageVisual,
    to: PageVisual,
    motionProgress: Float,
    alphaProgress: Float,
): PageVisual {
    val mp = motionProgress.coerceIn(0f, 1f)
    val ap = alphaProgress.coerceIn(0f, 1f)
    return PageVisual(
        alpha = (from.alpha + (to.alpha - from.alpha) * ap).coerceIn(0f, 1f),
        translationXDp = from.translationXDp + (to.translationXDp - from.translationXDp) * mp,
        scale = from.scale + (to.scale - from.scale) * mp,
    )
}

internal data class PageSlotDescriptor(
    val route: NativePageRoute,
    val startVisual: PageVisual,
    val endVisual: PageVisual,
    val animated: Boolean,
    val isExiting: Boolean,
    val initialVelocity: PageVisualVelocity = PageVisualVelocity.Zero,
    val transitionKind: PageTransitionKind? = null,
) {
    val screenKey: String get() = route.screenKey
}

internal data class PageTransitionPlan(
    val active: PageSlotDescriptor,
    val exiting: PageSlotDescriptor? = null,
    val exitingOnTop: Boolean = false,
    val generation: Int = 0,
) {
    val isAnimating: Boolean get() = active.animated || exiting != null
}

/**
 * Pure, deterministic transition state reducer shared by runtime and JVM tests.
 * Handles tab switches, sub-page push/pop, same-screen route updates, rapid `A -> B -> A`
 * reversals (promoting the still-exiting slot from its exact live transform AND velocity),
 * rapid `A -> B -> C` interruptions (retaining whichever page is more visible with velocity
 * continuity and complementary alpha floor so the background never flashes), and reduced-motion
 * immediate settlement.
 */
internal fun reducePageTransitionPlan(
    previous: PageTransitionPlan,
    target: NativePageRoute,
    reducedMotion: Boolean,
    activeVisual: PageVisual,
    exitingVisual: PageVisual?,
    activeVelocity: PageVisualVelocity = PageVisualVelocity.Zero,
    exitingVelocity: PageVisualVelocity = PageVisualVelocity.Zero,
): PageTransitionPlan {
    if (reducedMotion) {
        if (previous.active.route == target && !previous.active.animated && previous.exiting == null) {
            return previous
        }
        return PageTransitionPlan(
            active = PageSlotDescriptor(
                route = target,
                startVisual = PageVisual.Rest,
                endVisual = PageVisual.Rest,
                animated = false,
                isExiting = false,
            ),
            exiting = null,
            exitingOnTop = false,
            generation = previous.generation + 1,
        )
    }

    if (previous.active.route == target) return previous

    val kind = resolvePageTransition(previous.active.route, target)
    if (kind == null) {
        // Same screenKey (e.g. `me` <-> `me:sources`, `campus:home` <-> `campus:notices`,
        // `items` <-> `items:school`): update snapshot synchronously while preserving any
        // already-running primary transition.
        return previous.copy(
            active = previous.active.copy(route = target),
        )
    }

    val nextGeneration = previous.generation + 1
    val exitTop = exitingLayerOnTop(kind)
    val exitTarget = exitEndVisual(kind)

    // Reversal `A -> B -> A` while `A` is still exiting: promote `A` smoothly from its current
    // visual & live velocity back to Rest and demote `B` from its current visual & live velocity
    // to exit, keeping unique screen keys.
    val prevExiting = previous.exiting
    if (prevExiting != null && prevExiting.screenKey == target.screenKey && exitingVisual != null) {
        val demoted = if (activeVisual.alpha > 0.005f) {
            PageSlotDescriptor(
                route = previous.active.route,
                startVisual = activeVisual,
                endVisual = exitTarget,
                animated = true,
                isExiting = true,
                initialVelocity = activeVelocity,
                transitionKind = kind,
            )
        } else {
            null
        }
        return PageTransitionPlan(
            active = PageSlotDescriptor(
                route = target,
                startVisual = exitingVisual,
                endVisual = PageVisual.Rest,
                animated = true,
                isExiting = false,
                initialVelocity = exitingVelocity,
                transitionKind = kind,
            ),
            exiting = demoted,
            // The current top layer stays on top when roles swap. Flipping two translucent
            // layers in place changes the colour of every overlapping glyph for one frame.
            exitingOnTop = demoted != null && !previous.exitingOnTop,
            generation = nextGeneration,
        )
    }

    // Rapid `A -> B -> C`: retain whichever currently-mounted layer has higher opacity so an
    // almost-transparent intermediate page never replaces a still-visible departing page, while
    // preserving its exact live velocity.
    val retainedExiting = when {
        prevExiting != null && exitingVisual != null && exitingVisual.alpha > activeVisual.alpha ->
            if (exitingVisual.alpha > 0.005f) {
                PageSlotDescriptor(
                    route = prevExiting.route,
                    startVisual = exitingVisual,
                    endVisual = exitTarget,
                    animated = true,
                    isExiting = true,
                    initialVelocity = exitingVelocity,
                    transitionKind = kind,
                )
            } else {
                null
            }
        activeVisual.alpha > 0.005f ->
            PageSlotDescriptor(
                route = previous.active.route,
                startVisual = activeVisual,
                endVisual = exitTarget,
                animated = true,
                isExiting = true,
                initialVelocity = activeVelocity,
                transitionKind = kind,
            )
        else -> null
    }

    val baseEnter = enterStartVisual(kind)
    val retainedAlpha = retainedExiting?.startVisual?.alpha ?: 1f
    // When interrupting an in-flight transition mid-crossfade (`retainedAlpha < 0.90f`), lift the
    // incoming layer's starting alpha just enough to keep combined foreground coverage smooth and
    // prevent any background flash during rapid multi-tab dock scrubbing.
    val enterStart = if (previous.isAnimating && retainedExiting != null && retainedAlpha < 0.90f) {
        val antiFlashFloor = ((0.88f - retainedAlpha) / (1f - retainedAlpha).coerceAtLeast(0.10f))
            .coerceIn(0f, 0.38f)
        baseEnter.copy(alpha = maxOf(baseEnter.alpha, antiFlashFloor))
    } else {
        baseEnter
    }

    // Carry directional scrub momentum when interrupting a running lateral tab switch.
    val scrubEnterVelocity = if (previous.isAnimating && (kind == PageTransitionKind.TAB_FORWARD || kind == PageTransitionKind.TAB_BACKWARD)) {
        val sign = if (kind == PageTransitionKind.TAB_FORWARD) -1f else 1f
        PageVisualVelocity(translationXDpPerSec = sign * 120f)
    } else {
        PageVisualVelocity.Zero
    }

    return PageTransitionPlan(
        active = PageSlotDescriptor(
            route = target,
            startVisual = enterStart,
            endVisual = PageVisual.Rest,
            animated = true,
            isExiting = false,
            initialVelocity = scrubEnterVelocity,
            transitionKind = kind,
        ),
        exiting = retainedExiting,
        exitingOnTop = exitTop,
        generation = nextGeneration,
    )
}

internal data class WarmRenderSlot(
    val screenKey: String,
    val route: NativePageRoute,
    val role: PageSlotRole,
    val descriptor: PageSlotDescriptor?,
    val zIndex: Float,
) {
    val isActive: Boolean get() = role == PageSlotRole.ACTIVE
    val isExiting: Boolean get() = role == PageSlotRole.EXITING
    val isDormant: Boolean get() = role == PageSlotRole.DORMANT
    val isPageVisible: Boolean get() = role != PageSlotRole.DORMANT
}

/**
 * Bounded Warm Primary-Tab Host state (max 5 primary keys: `today`, `week`, `items`, `campus`, `me`).
 * Transient sub-pages (`medical`, `import`) are never stored in [warmPrimaryRoutes] and leave
 * [slots] immediately once their exit transition completes.
 */
internal data class WarmTabHostState(
    val resetKey: Any? = Unit,
    val transitionPlan: PageTransitionPlan,
    val warmPrimaryRoutes: Map<String, NativePageRoute>,
) {
    val slots: List<WarmRenderSlot> = buildList(PRIMARY_TAB_SCREEN_KEYS.size + 2) {
        val active = transitionPlan.active
        val exiting = transitionPlan.exiting
        val activeZ = if (transitionPlan.exitingOnTop) 0f else 1f
        val exitingZ = if (transitionPlan.exitingOnTop) 1f else 0f

        // Canonical stable iteration order across primary tabs so Compose's SlotTable never
        // needs to reorder movable groups on tab switches; visual stacking uses zIndex.
        for (primaryKey in PRIMARY_TAB_SCREEN_KEYS) {
            when {
                active.screenKey == primaryKey -> add(
                    WarmRenderSlot(
                        screenKey = primaryKey,
                        route = active.route,
                        role = PageSlotRole.ACTIVE,
                        descriptor = active,
                        zIndex = activeZ,
                    ),
                )
                exiting?.screenKey == primaryKey -> add(
                    WarmRenderSlot(
                        screenKey = primaryKey,
                        route = exiting.route,
                        role = PageSlotRole.EXITING,
                        descriptor = exiting,
                        zIndex = exitingZ,
                    ),
                )
                warmPrimaryRoutes.containsKey(primaryKey) -> add(
                    WarmRenderSlot(
                        screenKey = primaryKey,
                        route = warmPrimaryRoutes.getValue(primaryKey),
                        role = PageSlotRole.DORMANT,
                        descriptor = null,
                        zIndex = -1f,
                    ),
                )
            }
        }

        // Transient pushed sub-pages ("medical", "import") are mounted only while ACTIVE or EXITING.
        if (exiting != null && !exiting.route.isPrimaryTab) {
            add(
                WarmRenderSlot(
                    screenKey = exiting.screenKey,
                    route = exiting.route,
                    role = PageSlotRole.EXITING,
                    descriptor = exiting,
                    zIndex = exitingZ,
                ),
            )
        }
        if (!active.route.isPrimaryTab) {
            add(
                WarmRenderSlot(
                    screenKey = active.screenKey,
                    route = active.route,
                    role = PageSlotRole.ACTIVE,
                    descriptor = active,
                    zIndex = activeZ,
                ),
            )
        }
    }
}

internal fun initialWarmTabHostState(
    initialRoute: NativePageRoute,
    resetKey: Any? = Unit,
): WarmTabHostState {
    val plan = PageTransitionPlan(
        active = PageSlotDescriptor(
            route = initialRoute,
            startVisual = PageVisual.Rest,
            endVisual = PageVisual.Rest,
            animated = false,
            isExiting = false,
        ),
    )
    val warm = if (initialRoute.isPrimaryTab) {
        mapOf(initialRoute.screenKey to initialRoute)
    } else {
        emptyMap()
    }
    return WarmTabHostState(
        resetKey = resetKey,
        transitionPlan = plan,
        warmPrimaryRoutes = warm,
    )
}

private fun sanitizeWarmPrimaryRoutes(
    routes: Map<String, NativePageRoute>,
    activeRoute: NativePageRoute,
    exitingRoute: NativePageRoute?,
): Map<String, NativePageRoute> {
    val next = LinkedHashMap<String, NativePageRoute>(PRIMARY_TAB_SCREEN_KEYS.size)
    for (key in PRIMARY_TAB_SCREEN_KEYS) {
        val existing = routes[key] ?: continue
        // Normalize dormant `items` route to `"items"` once it is neither active nor exiting so a
        // subsequent one-shot deep-link (`items:school`, `items:inbox`, etc.) always registers cleanly.
        val normalized = if (
            key == "items" &&
            activeRoute.screenKey != "items" &&
            exitingRoute?.screenKey != "items" &&
            existing.route != "items"
        ) {
            existing.copy(route = "items")
        } else {
            existing
        }
        next[key] = normalized
    }
    if (activeRoute.isPrimaryTab) {
        next[activeRoute.screenKey] = activeRoute
    }
    // Sync outer campusView into a warm `campus` slot whenever campusView changes externally.
    val warmCampus = next["campus"]
    if (warmCampus != null && activeRoute.screenKey != "campus" && warmCampus.campusView != activeRoute.campusView) {
        next["campus"] = warmCampus.copy(campusView = activeRoute.campusView)
    }
    return next
}

internal fun reduceWarmTabHost(
    previous: WarmTabHostState,
    target: NativePageRoute,
    resetKey: Any? = previous.resetKey,
    reducedMotion: Boolean,
    activeVisual: PageVisual,
    exitingVisual: PageVisual?,
    activeVelocity: PageVisualVelocity = PageVisualVelocity.Zero,
    exitingVelocity: PageVisualVelocity = PageVisualVelocity.Zero,
): WarmTabHostState {
    if (resetKey != previous.resetKey) {
        return WarmTabHostState(
            resetKey = resetKey,
            transitionPlan = PageTransitionPlan(
                active = PageSlotDescriptor(
                    route = target,
                    startVisual = PageVisual.Rest,
                    endVisual = PageVisual.Rest,
                    animated = false,
                    isExiting = false,
                ),
                exiting = null,
                exitingOnTop = false,
                generation = previous.transitionPlan.generation + 1,
            ),
            warmPrimaryRoutes = if (target.isPrimaryTab) {
                mapOf(target.screenKey to target)
            } else {
                emptyMap()
            },
        )
    }

    val nextPlan = reducePageTransitionPlan(
        previous = previous.transitionPlan,
        target = target,
        reducedMotion = reducedMotion,
        activeVisual = activeVisual,
        exitingVisual = exitingVisual,
        activeVelocity = activeVelocity,
        exitingVelocity = exitingVelocity,
    )
    val nextWarm = sanitizeWarmPrimaryRoutes(
        routes = previous.warmPrimaryRoutes,
        activeRoute = nextPlan.active.route,
        exitingRoute = nextPlan.exiting?.route,
    )
    if (nextPlan === previous.transitionPlan && nextWarm == previous.warmPrimaryRoutes) {
        return previous
    }
    return WarmTabHostState(
        resetKey = resetKey,
        transitionPlan = nextPlan,
        warmPrimaryRoutes = nextWarm,
    )
}

/**
 * A dock selection only needs the destination. Park the old tree immediately,
 * keep state and semantics on the visible page, and move one opaque RenderNode.
 * Detail navigation still uses the two-layer push/pop plan.
 */
internal fun singleFaceTabSwitch(host: WarmTabHostState): WarmTabHostState {
    val plan = host.transitionPlan
    val dest = plan.active
    val sign = when (dest.transitionKind) {
        PageTransitionKind.TAB_FORWARD -> 1f
        PageTransitionKind.TAB_BACKWARD -> -1f
        else -> return host
    }
    if (!dest.animated || (plan.exiting == null && dest.startVisual.alpha == 1f)) return host
    return settleWarmTabHostExiting(host).copy(
        transitionPlan = PageTransitionPlan(
            active = dest.copy(
                startVisual = PageVisual.Rest.copy(translationXDp = sign * 9f),
                initialVelocity = PageVisualVelocity.Zero,
            ),
            generation = plan.generation,
        ),
    )
}

/** Active and exiting layers are owned by the motion plan. Preserve those layers
 * and their velocity while letting the outer SaveableStateHolder park offscreen tabs. */
internal fun trimWarmTabs(state: WarmTabHostState): WarmTabHostState {
    val plan = state.transitionPlan
    val active = plan.active.screenKey
    val leaving = plan.exiting?.screenKey
    if (state.warmPrimaryRoutes.keys.all { it == active || it == leaving }) return state
    return state.copy(warmPrimaryRoutes = state.warmPrimaryRoutes.filterKeys { it == active || it == leaving })
}

internal fun settleWarmTabHostExiting(state: WarmTabHostState): WarmTabHostState {
    if (state.transitionPlan.exiting == null) return state
    val nextPlan = state.transitionPlan.copy(
        exiting = null,
        exitingOnTop = false,
    )
    return state.copy(
        transitionPlan = nextPlan,
        warmPrimaryRoutes = sanitizeWarmPrimaryRoutes(
            routes = state.warmPrimaryRoutes,
            activeRoute = nextPlan.active.route,
            exitingRoute = null,
        ),
    )
}

internal fun settleWarmTabHostAll(state: WarmTabHostState): WarmTabHostState {
    val plan = state.transitionPlan
    if (!plan.active.animated && plan.exiting == null) return state
    val nextPlan = plan.copy(
        active = plan.active.copy(
            startVisual = PageVisual.Rest,
            endVisual = PageVisual.Rest,
            animated = false,
            initialVelocity = PageVisualVelocity.Zero,
            transitionKind = null,
        ),
        exiting = null,
        exitingOnTop = false,
    )
    return state.copy(
        transitionPlan = nextPlan,
        warmPrimaryRoutes = sanitizeWarmPrimaryRoutes(
            routes = state.warmPrimaryRoutes,
            activeRoute = nextPlan.active.route,
            exitingRoute = null,
        ),
    )
}

/**
 * Warm only the direct neighbors of the current tab. A cold launch should not inflate all
 * five screens when the user only needs today's classes. Keep previously visited tabs intact.
 */
internal fun nextPrewarmPrimaryRoute(
    state: WarmTabHostState,
    defaultCampusView: String = "home",
): NativePageRoute? {
    if (state.transitionPlan.isAnimating) return null
    val active = state.transitionPlan.active.route
    if (!active.isPrimaryTab) return null
    val nextKey = PRIMARY_TAB_SCREEN_KEYS.getOrNull(active.index - 1)
        ?.takeUnless { it in state.warmPrimaryRoutes }
        ?: PRIMARY_TAB_SCREEN_KEYS.getOrNull(active.index + 1)
            ?.takeUnless { it in state.warmPrimaryRoutes }
        ?: return null
    return NativePageRoute(route = nextKey, campusView = defaultCampusView)
}

internal fun prewarmPrimaryTab(
    state: WarmTabHostState,
    route: NativePageRoute,
): WarmTabHostState {
    if (!route.isPrimaryTab || route.screenKey in state.warmPrimaryRoutes) return state
    return state.copy(
        warmPrimaryRoutes = state.warmPrimaryRoutes + (route.screenKey to route),
    )
}

private class LiveSlotAnim(start: PageVisual) {
    val alpha: Animatable<Float, AnimationVector1D> = Animatable(start.alpha)
    val translationXDp: Animatable<Float, AnimationVector1D> = Animatable(start.translationXDp)
    val scale: Animatable<Float, AnimationVector1D> = Animatable(start.scale)

    fun currentVisual(): PageVisual = PageVisual(
        alpha = alpha.value.coerceIn(0f, 1f),
        translationXDp = translationXDp.value,
        scale = scale.value,
    )

    fun currentVelocity(): PageVisualVelocity = PageVisualVelocity(
        alphaPerSec = alpha.velocity,
        translationXDpPerSec = translationXDp.velocity,
        scalePerSec = scale.velocity,
    )
}

private class PageTransitionStateHolder(
    initialRoute: NativePageRoute,
    initialResetKey: Any?,
) {
    var hostState: WarmTabHostState = initialWarmTabHostState(initialRoute, initialResetKey)
    var activeAnim: LiveSlotAnim = LiveSlotAnim(PageVisual.Rest)
    var exitingAnim: LiveSlotAnim? = null
}

// Use one blend clock. With over-compositing, two half-transparent cards expose
// 25% of the background. The symmetric shoulder limits the trough to 16% and
// keeps both legs monotone, even if the old alpha velocity pointed the wrong way.
internal fun pageBlendProgress(progress: Float, entering: Boolean): Float {
    val p = progress.coerceIn(0f, 1f)
    val shoulder = .40f * p * (1f - p)
    return if (entering) p + shoulder else p - shoulder
}

private val PageBlendEase = CubicBezierEasing(.30f, .13f, .26f, 1f)
private val EnterAlphaEasing = Easing { pageBlendProgress(PageBlendEase.transform(it), entering = true) }
private val ExitAlphaEasing = Easing { pageBlendProgress(PageBlendEase.transform(it), entering = false) }

internal fun pageBlendMillis(plan: PageTransitionPlan): Int {
    val remaining = maxOf(1f - plan.active.startVisual.alpha, plan.exiting?.startVisual?.alpha ?: 0f)
    val full = if (plan.active.transitionKind == PageTransitionKind.SUBPAGE_POP ||
        plan.active.transitionKind == PageTransitionKind.SUBPAGE_PUSH) 166 else 143
    return (72f + (full - 72) * remaining.coerceIn(0f, 1f)).roundToInt()
}

private fun Modifier.blockExitingPointers(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/**
 * Measures the tab subtree at full incoming viewport constraints (so `SubcomposeLayout` containers
 * such as `BoxWithConstraints`, `HorizontalPager`, and `LazyColumn` stay composed at real dimensions
 * and retain scroll/pager positions), while skipping placement when [isDormant] is `true`.
 *
 * In Compose UI, an unplaced `LayoutNode` (`isPlaced == false`) executes 0 draw passes, releases
 * child `RenderNode` / `OwnedLayer` hardware buffers (0 GPU VRAM), and is automatically excluded
 * from pointer hit-testing, focus traversal, and accessibility semantics.
 */
private fun Modifier.warmSlotPlacement(isDormant: Boolean): Modifier =
    layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            if (!isDormant) {
                placeable.place(0, 0)
            }
        }
    }

private fun enterMotionStiffness(kind: PageTransitionKind?): Float = when (kind) {
    PageTransitionKind.SUBPAGE_PUSH,
    PageTransitionKind.SUBPAGE_POP -> NativeMotion.SubpageSwitchStiffness
    else -> NativeMotion.TabSwitchStiffness
}

/**
 * Synchronous, zero-lag, velocity-continuous, critically-damped page transition & warm-tab host.
 *
 * Key invariants:
 * - Retains at most 5 primary tab UI trees (`today`, `week`, `items`, `campus`, `me`) warm in
 *   composition (`LocalNativePageActive = false`, `LocalNativePageVisible = false`, unplaced ->
 *   0 draw passes, 0 GPU `GraphicsLayer` VRAM), eliminating 40–90ms cold composition spikes.
 * - Disposes transient sub-pages (`medical`, `import`) immediately after exit, and disposes all
 *   warm slots immediately when [resetKey] changes.
 * - Staggers idle prewarm one primary tab at a time (~450ms initial settle, ~300ms apart), pausing
 *   immediately if a transition or modal overlay begins.
 * - Preserves live spatial transform AND velocity across mid-flight interruptions (`A -> B -> C`
 *   and `A -> B -> A`), and guarantees exact identity `graphicsLayer` (`alpha = 1f`,
 *   `translationX = 0f`, `translationY = 0f`, `scaleX = 1f`, `scaleY = 1f`,
 *   `CompositingStrategy.Auto`) at rest so Android HWUI never allocates an offscreen `SaveLayer`.
 */
@Composable
internal fun NativePageTransition(
    target: NativePageRoute,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    resetKey: Any? = Unit,
    prewarmEnabled: Boolean = false,
    trimInactive: Boolean = false,
    content: @Composable (NativePageRoute) -> Unit,
) {
    val holder = remember { PageTransitionStateHolder(target, resetKey) }
    var settleTick by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_VARIABLE")
    val observedSettle = settleTick

    val prevHost = holder.hostState
    val prevPlan = prevHost.transitionPlan
    val nextHost = Snapshot.withoutReadObservation {
        val activeVisual = if (!prevPlan.active.animated) {
            prevPlan.active.endVisual
        } else {
            holder.activeAnim.currentVisual()
        }
        val activeVel = if (!prevPlan.active.animated) {
            PageVisualVelocity.Zero
        } else {
            holder.activeAnim.currentVelocity()
        }
        val prevEx = prevPlan.exiting
        val prevExAnim = holder.exitingAnim
        val exitingVisual = prevEx?.let { ex ->
            if (!ex.animated || prevExAnim == null) ex.endVisual else prevExAnim.currentVisual()
        }
        val exitingVel = if (prevEx == null || !prevEx.animated || prevExAnim == null) {
            PageVisualVelocity.Zero
        } else {
            prevExAnim.currentVelocity()
        }
        val host = reduceWarmTabHost(
            previous = prevHost,
            target = target,
            resetKey = resetKey,
            reducedMotion = reducedMotion,
            activeVisual = activeVisual,
            exitingVisual = exitingVisual,
            activeVelocity = activeVel,
            exitingVelocity = exitingVel,
        )
        val visible = singleFaceTabSwitch(host)
        if (trimInactive) trimWarmTabs(visible) else visible
    }

    val nextPlan = nextHost.transitionPlan
    val rich = LocalNativeRichMotion.current && !reducedMotion && !trimInactive
    val tabSwitch = nextPlan.active.transitionKind == PageTransitionKind.TAB_FORWARD ||
        nextPlan.active.transitionKind == PageTransitionKind.TAB_BACKWARD
    val nextActiveAnim: LiveSlotAnim
    val nextExitingAnim: LiveSlotAnim?
    if (nextPlan.generation != prevPlan.generation) {
        nextActiveAnim = LiveSlotAnim(
            if (nextPlan.active.animated) nextPlan.active.startVisual else PageVisual.Rest,
        )
        nextExitingAnim = nextPlan.exiting?.let { ex -> LiveSlotAnim(ex.startVisual) }
    } else {
        nextActiveAnim = holder.activeAnim
        nextExitingAnim = holder.exitingAnim
    }

    SideEffect {
        holder.hostState = nextHost
        holder.activeAnim = nextActiveAnim
        holder.exitingAnim = nextExitingAnim
    }

    LaunchedEffect(nextPlan.generation) {
        if (!nextPlan.isAnimating) return@LaunchedEffect
        val gen = nextPlan.generation
        if (tabSwitch && nextPlan.exiting == null) {
            // No second page, alpha clock, offscreen buffer, or touch suppression.
            nextActiveAnim.translationXDp.animateTo(0f, tween(145, easing = PageBlendEase))
            if (holder.hostState.transitionPlan.generation == gen) {
                holder.hostState = settleWarmTabHostAll(holder.hostState)
                settleTick++
            }
            return@LaunchedEffect
        }
        val blendMs = pageBlendMillis(nextPlan)
        coroutineScope {
            if (nextPlan.active.animated) {
                val activeDesc = nextPlan.active
                val stiffness = enterMotionStiffness(activeDesc.transitionKind)
                launch {
                    nextActiveAnim.translationXDp.animateTo(
                        targetValue = activeDesc.endVisual.translationXDp,
                        animationSpec = spring(
                            dampingRatio = 1.0f,
                            stiffness = stiffness,
                            visibilityThreshold = 0.08f,
                        ),
                        initialVelocity = activeDesc.initialVelocity.translationXDpPerSec,
                    )
                }
                launch {
                    nextActiveAnim.scale.animateTo(
                        targetValue = activeDesc.endVisual.scale,
                        animationSpec = spring(
                            dampingRatio = 1.0f,
                            stiffness = stiffness,
                            visibilityThreshold = 0.0005f,
                        ),
                        initialVelocity = activeDesc.initialVelocity.scalePerSec,
                    )
                }
                launch {
                    nextActiveAnim.alpha.animateTo(
                        targetValue = activeDesc.endVisual.alpha,
                        animationSpec = tween(durationMillis = blendMs, easing = EnterAlphaEasing),
                    )
                }
            }
            val exitingDesc = nextPlan.exiting
            if (exitingDesc != null && nextExitingAnim != null) {
                launch {
                    coroutineScope {
                        val slide = launch {
                            nextExitingAnim.translationXDp.animateTo(
                                targetValue = exitingDesc.endVisual.translationXDp,
                                animationSpec = spring(
                                    dampingRatio = 1.0f,
                                    stiffness = 720f,
                                    visibilityThreshold = 0.10f,
                                ),
                                initialVelocity = exitingDesc.initialVelocity.translationXDpPerSec,
                            )
                        }
                        val resize = launch {
                            nextExitingAnim.scale.animateTo(
                                targetValue = exitingDesc.endVisual.scale,
                                animationSpec = spring(
                                    dampingRatio = 1.0f,
                                    stiffness = 720f,
                                    visibilityThreshold = 0.0005f,
                                ),
                                initialVelocity = exitingDesc.initialVelocity.scalePerSec,
                            )
                        }
                        nextExitingAnim.alpha.animateTo(
                            targetValue = exitingDesc.endVisual.alpha,
                            animationSpec = tween(durationMillis = blendMs, easing = ExitAlphaEasing),
                        )
                        // A transparent outgoing layer must not intercept another tap.
                        slide.cancel()
                        resize.cancel()
                    }
                    // Immediately unplace warm primary tabs / dispose transient sub-pages once invisible
                    // so an on-top popping sub-page never leaves a dead touch window over the parent.
                    if (holder.hostState.transitionPlan.generation == gen &&
                        holder.hostState.transitionPlan.exiting != null
                    ) {
                        holder.hostState = settleWarmTabHostExiting(holder.hostState)
                        holder.exitingAnim = null
                        settleTick++
                    }
                }
            }
        }
        if (holder.hostState.transitionPlan.generation == gen &&
            holder.hostState.transitionPlan.isAnimating
        ) {
            holder.hostState = settleWarmTabHostAll(holder.hostState)
            holder.exitingAnim = null
            settleTick++
        }
    }

    // A long fling can outlast a page transition. Never warm the next full tab under a finger
    // or during momentum scroll. Read the signal in the coroutine, outside recomposition.
    val interaction = LocalNativeInteraction.current
    LaunchedEffect(
        interaction,
        prewarmEnabled,
        trimInactive,
        nextHost.resetKey,
        nextPlan.isAnimating,
        nextPlan.generation,
    ) {
        if (!prewarmEnabled || trimInactive || nextPlan.isAnimating) return@LaunchedEffect
        if (nextPrewarmPrimaryRoute(holder.hostState, target.campusView) == null) return@LaunchedEffect
        snapshotFlow { interaction?.value == true }.collectLatest { busy ->
            if (busy || nextPrewarmPrimaryRoute(holder.hostState, target.campusView) == null) return@collectLatest
            delay(PREWARM_INITIAL_SETTLE_MS)
            while (!holder.hostState.transitionPlan.isAnimating) {
                val nextPrewarm = nextPrewarmPrimaryRoute(holder.hostState, target.campusView) ?: break
                withFrameNanos { }
                if (interaction?.value == true || holder.hostState.transitionPlan.isAnimating) break
                holder.hostState = prewarmPrimaryTab(holder.hostState, nextPrewarm)
                settleTick++
                withFrameNanos { }
                if (nextPrewarmPrimaryRoute(holder.hostState, target.campusView) == null) break
                delay(PREWARM_STEP_INTERVAL_MS)
            }
        }
    }

    val pxPerDp = LocalDensity.current.density
    val outerActive = LocalNativePageActive.current

    key(nextHost.resetKey) {
        Box(
            modifier
                .fillMaxSize()
                .clipToBounds()
                .motionFrameRate(nextPlan.isAnimating),
        ) {
            for (slot in nextHost.slots) {
                key(slot.screenKey) {
                    val descriptor = slot.descriptor
                    val anim = when (slot.role) {
                        PageSlotRole.ACTIVE -> nextActiveAnim
                        PageSlotRole.EXITING -> nextExitingAnim
                        PageSlotRole.DORMANT -> null
                    }
                    val slotModifier = Modifier
                        .warmSlotPlacement(isDormant = slot.isDormant)
                        .fillMaxSize()
                        .then(
                            if (slot.isDormant) {
                                Modifier
                                    .focusProperties {
                                        canFocus = false
                                        onEnter = { cancelFocusChange() }
                                    }
                                    .clearAndSetSemantics {}
                            } else {
                                Modifier
                                    .zIndex(slot.zIndex)
                                    .graphicsLayer {
                                        if (descriptor == null || !descriptor.animated || anim == null) {
                                            pageHinge(0f, false, false)
                                            alpha = 1f
                                            translationX = 0f
                                            translationY = 0f
                                            scaleX = 1f
                                            scaleY = 1f
                                            compositingStrategy = CompositingStrategy.Auto
                                        } else {
                                            alpha = anim.alpha.value.coerceIn(0f, 1f)
                                            translationX = anim.translationXDp.value * pxPerDp
                                            pageHinge(anim.translationXDp.value, descriptor.route.depth > 0, rich && !tabSwitch)
                                            translationY = 0f
                                            val sc = anim.scale.value
                                            scaleX = sc
                                            scaleY = sc
                                            compositingStrategy = CompositingStrategy.Auto
                                        }
                                    }
                                    .then(
                                        if (slot.isExiting) {
                                            Modifier
                                                .focusProperties {
                                                    canFocus = false
                                                    onEnter = { cancelFocusChange() }
                                                }
                                                .clearAndSetSemantics {}
                                                .blockExitingPointers()
                                        } else {
                                            Modifier
                                        },
                                    )
                            },
                        )
                    Box(slotModifier) {
                        CompositionLocalProvider(
                            LocalNativePageActive provides (outerActive && slot.isActive),
                            LocalNativePageVisible provides slot.isPageVisible,
                        ) {
                            content(slot.route)
                        }
                    }
                }
            }
        }
    }
}
