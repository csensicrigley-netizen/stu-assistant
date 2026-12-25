package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.zIndex
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * True only for the foreground interactive page. Exiting pages during a transition (and pages
 * covered by a full-screen overlay) receive `false` so their BackHandlers, bottom-bar suppressors,
 * and network probes immediately yield without waiting for the exit animation to complete.
 */
internal val LocalNativePageActive = compositionLocalOf { true }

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
}

internal enum class PageTransitionKind {
    TAB_FORWARD,
    TAB_BACKWARD,
    SUBPAGE_PUSH,
    SUBPAGE_POP,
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
    PageTransitionKind.TAB_FORWARD -> PageVisual(alpha = 0f, translationXDp = 20f, scale = 0.992f)
    PageTransitionKind.TAB_BACKWARD -> PageVisual(alpha = 0f, translationXDp = -20f, scale = 0.992f)
    PageTransitionKind.SUBPAGE_PUSH -> PageVisual(alpha = 0f, translationXDp = 28f, scale = 0.990f)
    PageTransitionKind.SUBPAGE_POP -> PageVisual(alpha = 0.45f, translationXDp = -14f, scale = 0.992f)
}

internal fun exitEndVisual(kind: PageTransitionKind): PageVisual = when (kind) {
    PageTransitionKind.TAB_FORWARD -> PageVisual(alpha = 0f, translationXDp = -14f, scale = 0.994f)
    PageTransitionKind.TAB_BACKWARD -> PageVisual(alpha = 0f, translationXDp = 14f, scale = 0.994f)
    PageTransitionKind.SUBPAGE_PUSH -> PageVisual(alpha = 0f, translationXDp = -14f, scale = 0.992f)
    PageTransitionKind.SUBPAGE_POP -> PageVisual(alpha = 0f, translationXDp = 28f, scale = 0.995f)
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
 * reversals (promoting the still-exiting slot from its exact live transform), rapid `A -> B -> C`
 * interruptions (retaining whichever page is more visible so the background never flashes),
 * and reduced-motion immediate settlement.
 */
internal fun reducePageTransitionPlan(
    previous: PageTransitionPlan,
    target: NativePageRoute,
    reducedMotion: Boolean,
    activeVisual: PageVisual,
    exitingVisual: PageVisual?,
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
    // visual back to Rest and demote `B` from its current visual to exit, keeping unique keys.
    val prevExiting = previous.exiting
    if (prevExiting != null && prevExiting.screenKey == target.screenKey && exitingVisual != null) {
        val demoted = if (activeVisual.alpha > 0.005f) {
            PageSlotDescriptor(
                route = previous.active.route,
                startVisual = activeVisual,
                endVisual = exitTarget,
                animated = true,
                isExiting = true,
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
            ),
            exiting = demoted,
            exitingOnTop = exitTop,
            generation = nextGeneration,
        )
    }

    // Rapid `A -> B -> C`: retain whichever currently-mounted layer has higher opacity so an
    // almost-transparent intermediate page never replaces a still-visible departing page.
    val retainedExiting = when {
        prevExiting != null && exitingVisual != null && exitingVisual.alpha > activeVisual.alpha ->
            if (exitingVisual.alpha > 0.005f) {
                PageSlotDescriptor(
                    route = prevExiting.route,
                    startVisual = exitingVisual,
                    endVisual = exitTarget,
                    animated = true,
                    isExiting = true,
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
            )
        else -> null
    }

    return PageTransitionPlan(
        active = PageSlotDescriptor(
            route = target,
            startVisual = enterStartVisual(kind),
            endVisual = PageVisual.Rest,
            animated = true,
            isExiting = false,
        ),
        exiting = retainedExiting,
        exitingOnTop = exitTop,
        generation = nextGeneration,
    )
}

private class LiveSlotAnim(
    val motion: Animatable<Float, AnimationVector1D>,
    val fade: Animatable<Float, AnimationVector1D>,
)

private class PageTransitionStateHolder(initialRoute: NativePageRoute) {
    var plan: PageTransitionPlan = PageTransitionPlan(
        active = PageSlotDescriptor(
            route = initialRoute,
            startVisual = PageVisual.Rest,
            endVisual = PageVisual.Rest,
            animated = false,
            isExiting = false,
        ),
    )
    var activeAnim: LiveSlotAnim = LiveSlotAnim(Animatable(1f), Animatable(1f))
    var exitingAnim: LiveSlotAnim? = null
}

private val ExitAlphaEasing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)

private fun Modifier.blockExitingPointers(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/**
 * Synchronous, zero-lag, critically damped page transition host.
 *
 * Key invariants:
 * - Resolves route changes synchronously during composition (zero 1-frame lag behind the bottom
 *   bar) using fresh per-generation [Animatable] instances (zero `snapTo` mutex suspension flash).
 * - Never records pages into extra offscreen `GraphicsLayer` display lists at rest or across
 *   child disposal — eliminating both double full-screen GPU recording and HWUI blank flashes
 *   when leaving screens that own a `rememberLayerBackdrop()` (such as Items).
 * - Retains the departing screen live only during its ~170ms exit with `LocalNativePageActive =
 *   false`, blocked pointers, blocked focus, and cleared semantics.
 * - Uses critically damped motion (`dampingRatio = 1.0f`) and complementary alpha curves so
 *   combined opacity stays above ~91% (zero background flash) with zero overshoot twitch.
 */
@Composable
internal fun NativePageTransition(
    target: NativePageRoute,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (NativePageRoute) -> Unit,
) {
    val holder = remember { PageTransitionStateHolder(target) }
    var settleTick by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_VARIABLE")
    val observedSettle = settleTick

    val prevPlan = holder.plan
    val nextPlan = Snapshot.withoutReadObservation {
        val activeVisual = if (!prevPlan.active.animated) {
            prevPlan.active.endVisual
        } else {
            interpolatePageVisual(
                prevPlan.active.startVisual,
                prevPlan.active.endVisual,
                holder.activeAnim.motion.value,
                holder.activeAnim.fade.value,
            )
        }
        val exitingVisual = prevPlan.exiting?.let { ex ->
            val anim = holder.exitingAnim
            if (!ex.animated || anim == null) {
                ex.endVisual
            } else {
                interpolatePageVisual(
                    ex.startVisual,
                    ex.endVisual,
                    anim.motion.value,
                    anim.fade.value,
                )
            }
        }
        reducePageTransitionPlan(
            previous = prevPlan,
            target = target,
            reducedMotion = reducedMotion,
            activeVisual = activeVisual,
            exitingVisual = exitingVisual,
        )
    }

    val nextActiveAnim: LiveSlotAnim
    val nextExitingAnim: LiveSlotAnim?
    if (nextPlan.generation != prevPlan.generation) {
        val startVal = if (nextPlan.active.animated) 0f else 1f
        nextActiveAnim = LiveSlotAnim(Animatable(startVal), Animatable(startVal))
        nextExitingAnim = nextPlan.exiting?.let {
            LiveSlotAnim(Animatable(0f), Animatable(0f))
        }
    } else {
        nextActiveAnim = holder.activeAnim
        nextExitingAnim = holder.exitingAnim
    }

    SideEffect {
        holder.plan = nextPlan
        holder.activeAnim = nextActiveAnim
        holder.exitingAnim = nextExitingAnim
    }

    LaunchedEffect(nextPlan.generation) {
        if (!nextPlan.isAnimating) return@LaunchedEffect
        val gen = nextPlan.generation
        coroutineScope {
            if (nextPlan.active.animated) {
                launch {
                    nextActiveAnim.motion.animateTo(
                        targetValue = 1f,
                        animationSpec = spring(
                            dampingRatio = 1.0f,
                            stiffness = 720f,
                            visibilityThreshold = 0.004f,
                        ),
                    )
                }
                launch {
                    nextActiveAnim.fade.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                    )
                }
            }
            if (nextPlan.exiting != null && nextExitingAnim != null) {
                launch {
                    coroutineScope {
                        launch {
                            nextExitingAnim.motion.animateTo(
                                targetValue = 1f,
                                animationSpec = tween(durationMillis = 175, easing = FastOutSlowInEasing),
                            )
                        }
                        launch {
                            nextExitingAnim.fade.animateTo(
                                targetValue = 1f,
                                animationSpec = tween(durationMillis = 165, easing = ExitAlphaEasing),
                            )
                        }
                    }
                    // Dispose the exiting layer as soon as it becomes invisible so an on-top
                    // popping sub-page never leaves a dead touch window over the revealed parent.
                    if (holder.plan.generation == gen && holder.plan.exiting != null) {
                        holder.plan = holder.plan.copy(
                            exiting = null,
                            exitingOnTop = false,
                        )
                        holder.exitingAnim = null
                        settleTick++
                    }
                }
            }
        }
        if (holder.plan.generation == gen && (holder.plan.active.animated || holder.plan.exiting != null)) {
            holder.plan = holder.plan.copy(
                active = holder.plan.active.copy(
                    startVisual = PageVisual.Rest,
                    endVisual = PageVisual.Rest,
                    animated = false,
                ),
                exiting = null,
                exitingOnTop = false,
            )
            holder.exitingAnim = null
            settleTick++
        }
    }

    val pxPerDp = LocalDensity.current.density
    val outerActive = LocalNativePageActive.current
    val slots = remember(nextPlan, nextActiveAnim, nextExitingAnim) {
        buildList(2) {
            nextPlan.exiting?.let { ex ->
                if (nextExitingAnim != null) add(ex to nextExitingAnim)
            }
            add(nextPlan.active to nextActiveAnim)
        }
    }

    Box(modifier.fillMaxSize().clipToBounds()) {
        for ((slot, anim) in slots) {
            key(slot.screenKey) {
                val layerZ = if (slot.isExiting) {
                    if (nextPlan.exitingOnTop) 1f else 0f
                } else {
                    if (nextPlan.exitingOnTop) 0f else 1f
                }
                val slotModifier = Modifier
                    .fillMaxSize()
                    .zIndex(layerZ)
                    .graphicsLayer {
                        if (!slot.animated) {
                            alpha = 1f
                            translationX = 0f
                            scaleX = 1f
                            scaleY = 1f
                        } else {
                            val visual = interpolatePageVisual(
                                from = slot.startVisual,
                                to = slot.endVisual,
                                motionProgress = anim.motion.value,
                                alphaProgress = anim.fade.value,
                            )
                            alpha = visual.alpha
                            translationX = visual.translationXDp * pxPerDp
                            scaleX = visual.scale
                            scaleY = visual.scale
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
                Box(slotModifier) {
                    CompositionLocalProvider(
                        LocalNativePageActive provides (outerActive && !slot.isExiting),
                    ) {
                        content(slot.route)
                    }
                }
            }
        }
    }
}
