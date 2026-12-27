package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sqrt
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal enum class SwipeDestination { NONE, PREVIOUS, NEXT }

/** Screen-space samples, independent of the moving content layer. One instance per gesture. */
internal class SwipeMotion(
    touchSlop: Float,
    private val distanceThreshold: Float,
    private val velocityThreshold: Float,
    private val maxFollow: Float,
) {
    private val slop = touchSlop.coerceAtLeast(1f)
    private var displacement = 0f
    private var turningPoint = 0f
    private var direction = 0f
    private var motionAnchor = 0f
    private var lastMotionMs = 0L
    var locked = false
        private set
    var rejected = false
        private set

    fun move(dx: Float, dy: Float, timeMs: Long) {
        if (rejected) return
        if (!dx.isFinite() || !dy.isFinite()) {
            rejected = true
            return
        }
        if (!locked) {
            if (abs(dy) > slop && abs(dy) >= abs(dx) * 0.85f) {
                rejected = true
                return
            }
            if (abs(dx) <= slop || abs(dx) <= abs(dy) * 1.4f) return
            locked = true
        }
        displacement = dx
        // Track the last deliberate stroke independently of the net displacement.
        // A small tremor near a peak should not veto a long, intentional swipe.
        val delta = dx - turningPoint
        if (direction == 0f || delta * direction > 0f || abs(delta) >= slop * 1.25f) {
            direction = delta.sign
            turningPoint = dx
        }
        if (abs(dx - motionAnchor) >= slop * 0.35f) {
            motionAnchor = dx
            lastMotionMs = timeMs
        }
    }

    /** Remove touch slop, then ease into a smaller elastic limit at the first/last page. */
    fun offset(start: Float, canPrevious: Boolean, canNext: Boolean): Float {
        val distance = (abs(displacement) - slop).coerceAtLeast(0f)
        if (distance == 0f || maxFollow <= 0f) return start
        val allowed = if (displacement > 0f) canPrevious else canNext
        val limit = maxFollow * if (allowed) 1f else 0.3f
        val pull = distance * if (allowed) 0.26f else 0.07f
        val fraction = pull / hypot(pull, limit)
        return start + (displacement.sign * limit - start) * fraction
    }

    fun release(
        dx: Float, dy: Float, timeMs: Long, velocity: Float,
        canPrevious: Boolean, canNext: Boolean,
    ): SwipeDestination {
        if (!locked || rejected) return SwipeDestination.NONE
        // UP can carry a final reversal or cross the distance threshold. A stale
        // tracker estimate must not gain a new lease on life from the UP sample.
        val fresh = (timeMs - lastMotionMs) in 0L until 60L
        move(dx, dy, timeMs)
        if (rejected || dx * direction <= 0f) return SwipeDestination.NONE
        val speed = if (fresh && velocity.isFinite()) velocity * dx.sign else 0f
        val retreat = (turningPoint - dx) * dx.sign
        if (retreat > slop * 0.5f && speed < -velocityThreshold) return SwipeDestination.NONE
        val flick = abs(dx) > slop * 1.5f && speed > velocityThreshold
        if (abs(dx) <= distanceThreshold && !flick) return SwipeDestination.NONE
        return when {
            dx > 0f && canPrevious -> SwipeDestination.PREVIOUS
            dx < 0f && canNext -> SwipeDestination.NEXT
            else -> SwipeDestination.NONE
        }
    }
}

/**
 * Ergonomic horizontal swipe modifier designed for mobile thumb navigation:
 * - Angle-locks strictly when horizontal intent exceeds 1.4x vertical travel, so vertical
 *   scrolling and inner horizontal chip strips never suffer gesture interference.
 * - Updates drag offset synchronously without per-frame coroutine allocations, reading it
 *   exclusively inside RenderNode (`graphicsLayer`) for zero layout recomposition.
 * - Settles via critically damped spring physics and plays light selection haptics on commit,
 *   returning to exact identity `graphicsLayer` (`CompositingStrategy.Auto`) at rest.
 */
internal fun Modifier.ergonomicHorizontalSwipe(
    enabled: Boolean = true,
    canSwipePrevious: Boolean = true,
    canSwipeNext: Boolean = true,
    onSwipePrevious: () -> Unit,
    onSwipeNext: () -> Unit,
): Modifier = composed {
    if (!enabled || !LocalNativePageActive.current || !LocalNativePageVisible.current) {
        return@composed Modifier
    }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val reducedMotion = LocalLiquidGlassReducedMotion.current
    val tick = rememberUpdatedState(nSelectionFeedback())
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }
    val settleJob = remember { arrayOfNulls<Job>(1) }

    val latestCanPrev = rememberUpdatedState(canSwipePrevious)
    val latestCanNext = rememberUpdatedState(canSwipeNext)
    val latestPrev = rememberUpdatedState(onSwipePrevious)
    val latestNext = rememberUpdatedState(onSwipeNext)
    val latestReduced = rememberUpdatedState(reducedMotion)

    val distanceThresholdPx = with(density) { 52.dp.toPx() }
    val velocityThresholdPx = with(density) { 440.dp.toPx() }
    val maxFollowPx = with(density) { 32.dp.toPx() }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            settleJob[0]?.cancel()
            settleJob[0] = null
            dragOffsetPx = 0f
        }
    }

    this
        // Keep the pointer host stationary so the moving layer never alters the next sample.
        .pointerInput(distanceThresholdPx, velocityThresholdPx) {
            val slop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val motion = SwipeMotion(slop, distanceThresholdPx, velocityThresholdPx, maxFollowPx)
                val tracker = VelocityTracker()
                tracker.addPosition(down.uptimeMillis, down.position)
                var startOffset = 0f
                var destination = SwipeDestination.NONE

                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        val delta = change.position - down.position
                        if (!change.pressed) {
                            if (event.type == PointerEventType.Release && motion.locked) {
                                if (delta.x.isFinite() && delta.y.isFinite()) {
                                    tracker.addPosition(change.uptimeMillis, change.position)
                                }
                                destination = motion.release(
                                    delta.x, delta.y, change.uptimeMillis, tracker.calculateVelocity().x,
                                    latestCanPrev.value, latestCanNext.value,
                                )
                                change.consume()
                            }
                            break
                        }

                        val wasLocked = motion.locked
                        motion.move(delta.x, delta.y, change.uptimeMillis)
                        if (motion.rejected) break
                        tracker.addPosition(change.uptimeMillis, change.position)
                        if (!motion.locked) continue
                        if (!wasLocked) {
                            // A tap or vertical scroll should never interrupt the previous return.
                            settleJob[0]?.cancel()
                            settleJob[0] = null
                            startOffset = dragOffsetPx
                        }
                        change.consume()
                        if (!latestReduced.value) {
                            dragOffsetPx = motion.offset(startOffset, latestCanPrev.value, latestCanNext.value)
                        }
                    }
                } finally {
                    // Cancellation, secondary pointers and child consumption can never commit.
                    if (motion.locked) {
                        if (latestReduced.value || destination != SwipeDestination.NONE) {
                            // Hand the next frame to the directional enter motion alone.
                            dragOffsetPx = 0f
                        } else if (dragOffsetPx != 0f) {
                            val start = dragOffsetPx
                            settleJob[0] = scope.launch {
                                animate(
                                    initialValue = start,
                                    targetValue = 0f,
                                    animationSpec = spring(dampingRatio = 1.0f, stiffness = 560f),
                                ) { value, _ -> dragOffsetPx = value }
                                dragOffsetPx = 0f
                            }
                        }
                    }
                }
                if (destination != SwipeDestination.NONE) {
                    tick.value()
                    if (destination == SwipeDestination.PREVIOUS) latestPrev.value() else latestNext.value()
                }
            }
        }
        .graphicsLayer {
            val x = if (reducedMotion) 0f else dragOffsetPx
            translationX = if (abs(x) < 0.05f) 0f else x
            translationY = 0f
            val progress = (abs(translationX) / (maxFollowPx * 3.2f)).coerceIn(0f, 1f)
            scaleX = 1f - 0.010f * progress
            scaleY = scaleX
            compositingStrategy = CompositingStrategy.Auto
        }
}

private const val DIRECTIONAL_STEP_DISTANCE_DP = 16f

internal data class DirectionalStepStart(
    val offsetDp: Float,
    val velocityDp: Float,
    val alpha: Float,
    val animate: Boolean,
)

/** A new target replaces the previous subtree. Never add a full entrance to a live one. */
internal fun directionalStepStart(
    enabled: Boolean,
    direction: Float,
    previousDirection: Float,
    inFlight: Boolean,
    liveOffsetDp: Float,
    liveVelocityDp: Float,
    liveAlpha: Float,
    translationOnly: Boolean = false,
): DirectionalStepStart {
    if (!enabled) return DirectionalStepStart(0f, 0f, 1f, false)
    if (translationOnly) {
        val travel = when {
            !inFlight -> 9f
            direction != previousDirection -> 4f
            else -> abs(liveOffsetDp).coerceIn(3f, 9f)
        }
        return DirectionalStepStart(direction * travel, 0f, 1f, true)
    }
    if (!inFlight) return DirectionalStepStart(direction * DIRECTIONAL_STEP_DISTANCE_DP, 0f, 0.82f, true)
    val remaining = abs(liveOffsetDp).coerceAtMost(DIRECTIONAL_STEP_DISTANCE_DP)
    val settled = 1f - remaining / DIRECTIONAL_STEP_DISTANCE_DP
    val same = direction == previousDirection
    val travel = if (same) {
        // Continue the running glide. Near rest the next step needs only a short cue.
        remaining + 4f * settled * settled
    } else {
        // On reversal, discard outward momentum and keep the opposite cue small.
        2f + 4f * settled
    }
    val speed = if (same) {
        val limit = sqrt(NativeMotion.DirectionalStepStiffness) * travel
        (-liveVelocityDp * direction).coerceIn(0f, limit)
    } else 0f
    return DirectionalStepStart(direction * travel, -direction * speed, liveAlpha.coerceIn(0.82f, 1f), true)
}

private class DirectionalMotionState<T>(
    var committedState: T,
    var committedOrder: Comparable<*>,
    var wasMotionEnabled: Boolean,
) {
    var lastDirection: Float = 1f
    var generation: Int = 0
    var animating: Boolean = false
    var initialVelocityDp: Float = 0f
    var offsetDp: Animatable<Float, AnimationVector1D> = Animatable(0f)
    var alpha: Animatable<Float, AnimationVector1D> = Animatable(1f)
}

/**
 * Single-subtree velocity-continuous directional spring container for date/week/segment stepping.
 *
 * - Avoids dual-subtree composition and layout thrashing on large scroll lists while delivering
 *   responsive GPU-only (`graphicsLayer`) directional glide and fade.
 * - Preserves live spatial momentum and avoids snap-back hitches on rapid consecutive taps/swipes.
 * - Settles immediately when targetState changes while the outer page is dormant/entering from
 *   another tab so cross-tab deep-links never stack competing inner + outer slide animations.
 * - Guarantees exact identity `graphicsLayer` (`alpha = 1f`, `translationX = 0f`, `scale = 1f`,
 *   `CompositingStrategy.Auto`) at rest.
 */
@Composable
internal fun <T> NativeDirectionalContent(
    targetState: T,
    orderOf: (T) -> Comparable<*>,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") label: String = "directional-content",
    translationOnly: Boolean = false,
    content: @Composable (T) -> Unit,
) {
    val reduced = LocalLiquidGlassReducedMotion.current
    val motionEnabled = !reduced && LocalNativePageVisible.current && LocalNativePageActive.current
    val rich = LocalNativeRichMotion.current && motionEnabled
    val pxPerDp = LocalDensity.current.density
    val targetOrder = orderOf(targetState)
    val state = remember { DirectionalMotionState(targetState, targetOrder, motionEnabled) }
    var settleTick by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_VARIABLE")
    val observedSettle = settleTick

    val isNewTarget = state.committedState != targetState
    val nextDirection: Float
    val nextGeneration: Int
    val nextAnimating: Boolean
    val nextInitialVelDp: Float
    val nextOffsetAnim: Animatable<Float, AnimationVector1D>
    val nextAlphaAnim: Animatable<Float, AnimationVector1D>

    if (isNewTarget) {
        @Suppress("UNCHECKED_CAST")
        val prev = state.committedOrder as Comparable<Any>
        nextDirection = if (prev.compareTo(targetOrder as Any) <= 0) 1f else -1f
        nextGeneration = state.generation + 1
        val start = Snapshot.withoutReadObservation {
            directionalStepStart(
                enabled = motionEnabled && state.wasMotionEnabled,
                direction = nextDirection,
                previousDirection = state.lastDirection,
                inFlight = state.animating,
                liveOffsetDp = state.offsetDp.value,
                liveVelocityDp = state.offsetDp.velocity,
                liveAlpha = state.alpha.value,
                translationOnly = translationOnly,
            )
        }
        nextAnimating = start.animate
        nextInitialVelDp = start.velocityDp
        // A dormant slot needs neither an animation nor new animatables to display identity.
        nextOffsetAnim = if (start.animate) {
            remember(nextGeneration, targetState) { Animatable(start.offsetDp) }
        } else state.offsetDp
        nextAlphaAnim = if (start.animate && !translationOnly) {
            remember(nextGeneration, targetState) { Animatable(start.alpha) }
        } else state.alpha
    } else {
        nextDirection = state.lastDirection
        nextGeneration = state.generation
        nextAnimating = state.animating && motionEnabled
        nextInitialVelDp = state.initialVelocityDp
        nextOffsetAnim = state.offsetDp
        nextAlphaAnim = state.alpha
    }

    SideEffect {
        state.committedState = targetState
        state.committedOrder = targetOrder
        state.wasMotionEnabled = motionEnabled
        state.lastDirection = nextDirection
        state.generation = nextGeneration
        state.animating = nextAnimating
        state.initialVelocityDp = nextInitialVelDp
        state.offsetDp = nextOffsetAnim
        state.alpha = nextAlphaAnim
    }

    LaunchedEffect(nextGeneration, motionEnabled) {
        if (!nextAnimating) return@LaunchedEffect
        val gen = nextGeneration
        if (translationOnly) {
            nextOffsetAnim.animateTo(0f, tween(145, easing = FastOutSlowInEasing))
        } else coroutineScope {
            launch {
                nextOffsetAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = NativeMotion.directionalStep(visibilityThreshold = 0.06f),
                    initialVelocity = nextInitialVelDp,
                )
            }
            if (nextAlphaAnim.value < 1f) {
                launch {
                    nextAlphaAnim.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 135, easing = FastOutSlowInEasing),
                    )
                }
            }
        }
        if (state.generation == gen && state.animating) {
            state.animating = false
            settleTick++
        }
    }

    Box(
        modifier = modifier.graphicsLayer {
            // The campus section can span many viewports. Keep its entire layer opaque.
            if (!nextAnimating || translationOnly) {
                pageHinge(0f, false, false)
                alpha = 1f
                translationX = if (nextAnimating) nextOffsetAnim.value * pxPerDp else 0f
                translationY = 0f
                scaleX = 1f
                scaleY = 1f
                compositingStrategy = CompositingStrategy.Auto
            } else {
                val currentOffsetDp = nextOffsetAnim.value
                pageHinge(currentOffsetDp, true, rich)
                val currentAlpha = nextAlphaAnim.value
                val fracRemaining = (abs(currentOffsetDp) / DIRECTIONAL_STEP_DISTANCE_DP).coerceIn(0f, 1f)
                alpha = currentAlpha.coerceIn(0f, 1f)
                translationX = currentOffsetDp * pxPerDp
                translationY = 0f
                val sc = 1f - 0.005f * fracRemaining
                scaleX = sc
                scaleY = sc
                compositingStrategy = CompositingStrategy.Auto
            }
        },
    ) {
        key(targetState) {
            content(targetState)
        }
    }
}
