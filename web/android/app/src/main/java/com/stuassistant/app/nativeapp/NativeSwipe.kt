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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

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
    if (!enabled) return@composed Modifier
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val reducedMotion = LocalLiquidGlassReducedMotion.current
    val tick = nSelectionFeedback()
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

    this
        .graphicsLayer {
            val x = dragOffsetPx
            if (abs(x) < 0.05f) {
                translationX = 0f
                translationY = 0f
                scaleX = 1f
                scaleY = 1f
            } else {
                translationX = x
                translationY = 0f
                val progress = (abs(x) / (maxFollowPx * 3.2f)).coerceIn(0f, 1f)
                val s = 1f - 0.010f * progress
                scaleX = s
                scaleY = s
            }
            compositingStrategy = CompositingStrategy.Auto
        }
        .pointerInput(distanceThresholdPx, velocityThresholdPx) {
            val slop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val pointerId = down.id
                val velocityTracker = VelocityTracker()
                velocityTracker.addPosition(down.uptimeMillis, down.position)

                var totalDx = 0f
                var totalDy = 0f
                var lockedHorizontal = false
                var rejected = false

                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                    if (!change.pressed) {
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        break
                    }
                    if (!lockedHorizontal && change.isConsumed) {
                        rejected = true
                        break
                    }
                    val delta = change.positionChange()
                    totalDx += delta.x
                    totalDy += delta.y
                    velocityTracker.addPosition(change.uptimeMillis, change.position)

                    if (!lockedHorizontal) {
                        val absX = abs(totalDx)
                        val absY = abs(totalDy)
                        if (absY > slop && absY >= absX * 0.85f) {
                            rejected = true
                            break
                        }
                        if (absX > slop && absX > absY * 1.4f) {
                            lockedHorizontal = true
                            settleJob[0]?.cancel()
                            change.consume()
                        }
                    } else {
                        change.consume()
                        if (!latestReduced.value) {
                            val allowed = (totalDx > 0f && latestCanPrev.value) || (totalDx < 0f && latestCanNext.value)
                            val factor = if (allowed) 0.26f else 0.07f
                            dragOffsetPx = (totalDx * factor).coerceIn(-maxFollowPx, maxFollowPx)
                        }
                    }
                }

                var committedSwipe = false
                if (lockedHorizontal && !rejected) {
                    val vx = velocityTracker.calculateVelocity().x
                    val triggerPrev = latestCanPrev.value &&
                        (totalDx > distanceThresholdPx || (totalDx > slop * 1.5f && vx > velocityThresholdPx))
                    val triggerNext = latestCanNext.value &&
                        (totalDx < -distanceThresholdPx || (totalDx < -slop * 1.5f && vx < -velocityThresholdPx))

                    if (triggerPrev) {
                        committedSwipe = true
                        tick()
                        latestPrev.value()
                    } else if (triggerNext) {
                        committedSwipe = true
                        tick()
                        latestNext.value()
                    }
                }

                if (dragOffsetPx != 0f) {
                    settleJob[0]?.cancel()
                    if (latestReduced.value || committedSwipe) {
                        // Hand off directly to the incoming directional transition so the
                        // gesture settle spring never collides with the page enter spring.
                        dragOffsetPx = 0f
                    } else {
                        val startOffset = dragOffsetPx
                        settleJob[0] = scope.launch {
                            animate(
                                initialValue = startOffset,
                                targetValue = 0f,
                                animationSpec = spring(dampingRatio = 1.0f, stiffness = 560f),
                            ) { value, _ -> dragOffsetPx = value }
                            dragOffsetPx = 0f
                        }
                    }
                }
            }
        }
}

private const val DIRECTIONAL_STEP_DISTANCE_DP = 16f

private class DirectionalMotionState<T>(
    var committedState: T,
    var committedOrder: Comparable<*>,
    var wasPageVisible: Boolean,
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
    content: @Composable (T) -> Unit,
) {
    val reduced = LocalLiquidGlassReducedMotion.current
    val pageVisible = LocalNativePageVisible.current
    val pxPerDp = LocalDensity.current.density
    val targetOrder = orderOf(targetState)
    val state = remember { DirectionalMotionState(targetState, targetOrder, pageVisible) }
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
        val startOffsetDp: Float
        val startAlpha: Float
        if (reduced || !pageVisible || !state.wasPageVisible) {
            nextAnimating = false
            nextInitialVelDp = 0f
            startOffsetDp = 0f
            startAlpha = 1f
        } else {
            val (liveOffsetDp, liveVelDp, liveAlpha) = Snapshot.withoutReadObservation {
                if (state.animating) {
                    Triple(
                        state.offsetDp.value,
                        state.offsetDp.velocity,
                        state.alpha.value.coerceIn(0f, 1f),
                    )
                } else {
                    Triple(0f, 0f, 1f)
                }
            }
            if (state.animating) {
                if (nextDirection == state.lastDirection) {
                    startOffsetDp = nextDirection * maxOf(abs(liveOffsetDp), 9f).coerceAtMost(DIRECTIONAL_STEP_DISTANCE_DP)
                    nextInitialVelDp = if (nextDirection > 0f) minOf(liveVelDp, -45f) else maxOf(liveVelDp, 45f)
                    startAlpha = maxOf(liveAlpha, 0.88f)
                } else {
                    startOffsetDp = (liveOffsetDp * 0.35f + nextDirection * 10f)
                        .coerceIn(-DIRECTIONAL_STEP_DISTANCE_DP, DIRECTIONAL_STEP_DISTANCE_DP)
                    nextInitialVelDp = liveVelDp * 0.35f
                    startAlpha = maxOf(liveAlpha, 0.90f)
                }
            } else {
                startOffsetDp = nextDirection * DIRECTIONAL_STEP_DISTANCE_DP
                nextInitialVelDp = 0f
                startAlpha = 0.82f
            }
            nextAnimating = true
        }
        // Each transition owns its animatables until SideEffect commits them to state.
        nextOffsetAnim = remember(nextGeneration) { Animatable(startOffsetDp) }
        nextAlphaAnim = remember(nextGeneration) { Animatable(startAlpha) }
    } else {
        nextDirection = state.lastDirection
        nextGeneration = state.generation
        nextAnimating = state.animating && !reduced
        nextInitialVelDp = state.initialVelocityDp
        nextOffsetAnim = state.offsetDp
        nextAlphaAnim = state.alpha
    }

    SideEffect {
        state.committedState = targetState
        state.committedOrder = targetOrder
        state.wasPageVisible = pageVisible
        state.lastDirection = nextDirection
        state.generation = nextGeneration
        state.animating = nextAnimating
        state.initialVelocityDp = nextInitialVelDp
        state.offsetDp = nextOffsetAnim
        state.alpha = nextAlphaAnim
    }

    LaunchedEffect(nextGeneration, reduced) {
        if (!nextAnimating || reduced) {
            if (state.animating) {
                state.animating = false
                settleTick++
            }
            return@LaunchedEffect
        }
        val gen = nextGeneration
        coroutineScope {
            launch {
                nextOffsetAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = NativeMotion.directionalStep(visibilityThreshold = 0.06f),
                    initialVelocity = nextInitialVelDp,
                )
            }
            launch {
                nextAlphaAnim.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 135, easing = FastOutSlowInEasing),
                )
            }
        }
        if (state.generation == gen && state.animating) {
            state.animating = false
            settleTick++
        }
    }

    Box(
        modifier = modifier.graphicsLayer {
            // Read animatable values unconditionally while animating so SnapshotStateObserver tracks frames.
            val currentOffsetDp = nextOffsetAnim.value
            val currentAlpha = nextAlphaAnim.value
            if (!nextAnimating || reduced) {
                alpha = 1f
                translationX = 0f
                translationY = 0f
                scaleX = 1f
                scaleY = 1f
                compositingStrategy = CompositingStrategy.Auto
            } else {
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
