/*
 * Source: Kyant0/AndroidLiquidGlass, licensed under Apache-2.0.
 * Upstream: https://github.com/Kyant0/AndroidLiquidGlass/blob/65ab177e90e5c1d8c62e70cf7755841982da65f6/app/src/commonMain/kotlin/com/kyant/backdrop/catalog/utils/DampedDragAnimation.kt
 * Commit: 65ab177e90e5c1d8c62e70cf7755841982da65f6
 * Local adaptations are recorded in UPSTREAM.md; original material/physics remain upstream.
 */
package com.stuassistant.app.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

private const val VALUE_SPRING_STIFFNESS = 1000f
private val valueSpringOmega = sqrt(VALUE_SPRING_STIFFNESS)

/** Seed only the first sample after the drag loop wakes, then use measured VSync intervals. */
internal fun displayFrameSeconds(hz: Float): Float =
    if (hz.isFinite() && hz in 20f..480f) 1f / hz else 1f / 60f

/**
 * For a critically damped spring the error is (x + (v + omega*x)*t) * exp(-omega*t).
 * Keep incoming momentum toward the destination, up to the speed that reaches it
 * without crossing it. Retargeting right at a tab centre must leave the lens there.
 */
internal fun monotonicSpringVelocity(
    current: Float,
    target: Float,
    velocity: Float,
    omega: Float = valueSpringOmega,
): Float {
    val limit = (target - current) * omega
    if (!limit.isFinite() || !velocity.isFinite()) return 0f
    return velocity.coerceIn(minOf(0f, limit), maxOf(0f, limit))
}

/**
 * Pure, deterministic continuous drag integrator shared by Liquid Glass and Modern tab/slider kernels.
 *
 * Updates target values in O(1) at 120–240 Hz touch sampling rates with zero coroutine cancellation,
 * integrating either immediate 1:1 finger tracking (when started on/near the active indicator) or an
 * analytical critically-damped catch-up (tau ~ 22 ms, zero overshoot) that locks into 1:1 zero-lag
 * tracking as soon as it converges within epsilon.
 */
internal class ContinuousDragKernel(
    private val valueRange: ClosedRange<Float>,
    private val visibilityThreshold: Float,
    private val catchUpOmega: Float = 58f,
    private val velocitySmoothTauSeconds: Float = 0.030f,
    private val idleDecayTauSeconds: Float = 0.020f,
) {
    val valueSpan: Float = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0f)

    private val lockInEpsilon: Float = maxOf(visibilityThreshold * 6f, valueSpan * 0.004f)
    private val immediateLockThreshold: Float = maxOf(visibilityThreshold * 16f, valueSpan * 0.045f)
    private val zeroVelFloor: Float = maxOf(visibilityThreshold * 2f, valueSpan * 0.005f)

    var currentValue: Float = valueRange.start
        private set
    var targetValue: Float = valueRange.start
        private set
    var lockedOneToOne: Boolean = true
        private set
    var valueVelocityPerSec: Float = 0f
        private set

    // Decayed in the finger's moving reference frame (`current = target + catchUpOffset`)
    // so steady-state ramp lag against a moving finger is identically 0 and lock-in is guaranteed.
    private var catchUpOffset: Float = 0f
    private var catchUpOffsetVel: Float = 0f

    val normalizedVelocity: Float
        get() = if (valueSpan > 0f) valueVelocityPerSec / valueSpan else 0f

    fun syncExternalValue(value: Float, velocityPerSec: Float = 0f) {
        val clamped = value.coerceIn(valueRange)
        currentValue = clamped
        targetValue = clamped
        val safeVel = if (velocityPerSec.isFinite()) velocityPerSec else 0f
        catchUpOffset = 0f
        catchUpOffsetVel = 0f
        valueVelocityPerSec = safeVel
        lockedOneToOne = true
    }

    fun beginDrag(
        currentAnimatedValue: Float,
        initialTarget: Float,
        immediateLock: Boolean,
        currentAnimatedVelocity: Float = 0f,
    ) {
        currentValue = currentAnimatedValue.coerceIn(valueRange)
        targetValue = initialTarget.coerceIn(valueRange)
        val safeVel = if (currentAnimatedVelocity.isFinite()) currentAnimatedVelocity else 0f
        valueVelocityPerSec = safeVel
        val initialOffset = currentValue - targetValue
        lockedOneToOne = immediateLock || abs(initialOffset) <= immediateLockThreshold
        if (lockedOneToOne) {
            catchUpOffset = 0f
            catchUpOffsetVel = 0f
        } else {
            catchUpOffset = initialOffset
            catchUpOffsetVel = monotonicSpringVelocity(currentValue, targetValue, safeVel, catchUpOmega)
        }
    }

    fun updateTarget(newTarget: Float) {
        if (!newTarget.isFinite()) return
        targetValue = newTarget.coerceIn(valueRange)
    }

    fun stepFrame(dtSeconds: Float, reducedMotion: Boolean): Float {
        if (reducedMotion) {
            currentValue = targetValue
            catchUpOffset = 0f
            catchUpOffsetVel = 0f
            valueVelocityPerSec = 0f
            lockedOneToOne = true
            return currentValue
        }
        val dt = if (dtSeconds.isFinite() && dtSeconds > 0f) {
            dtSeconds.coerceIn(1e-4f, 0.05f)
        } else {
            displayFrameSeconds(0f)
        }
        val prev = currentValue
        val target = targetValue
        val next: Float
        if (lockedOneToOne) {
            next = target
        } else {
            // When the finger doubles back during catch-up, the old offset can be larger
            // than the remaining gap. Shorten both terms together to keep the decay phase
            // without projecting the lens backwards, away from the finger.
            val remaining = abs(prev - target)
            val shrink = if (remaining < abs(catchUpOffset)) remaining / abs(catchUpOffset) else 1f
            val x0 = catchUpOffset * shrink
            val v0 = catchUpOffsetVel * shrink
            val w = catchUpOmega
            val decay = exp((-w * dt).toDouble()).toFloat()
            val term = v0 + w * x0
            val x1 = (x0 + term * dt) * decay
            val v1 = (v0 - w * term * dt) * decay
            if (x0 * x1 <= 0f || abs(x1) <= lockInEpsilon || (target - prev) * x1 > 0f) {
                lockedOneToOne = true
                catchUpOffset = 0f
                catchUpOffsetVel = 0f
                next = target
            } else {
                catchUpOffset = x1
                catchUpOffsetVel = v1
                next = (target + x1).coerceIn(valueRange)
            }
        }
        currentValue = next
        val instVel = (next - prev) / dt
        val stationaryAtTarget =
            abs(target - next) <= visibilityThreshold * 0.5f && abs(instVel) <= visibilityThreshold
        val tau = if (stationaryAtTarget) idleDecayTauSeconds else velocitySmoothTauSeconds
        val alpha = 1f - exp((-dt / tau).toDouble()).toFloat()
        val smoothed = valueVelocityPerSec + alpha * (instVel - valueVelocityPerSec)
        valueVelocityPerSec =
            if (abs(smoothed) < zeroVelFloor && abs(target - next) <= visibilityThreshold * 0.5f) {
                0f
            } else {
                smoothed
            }
        return next
    }

    fun isAtRest(): Boolean =
        abs(targetValue - currentValue) <= visibilityThreshold * 0.5f && valueVelocityPerSec == 0f
}

class DampedDragAnimation(
    private val animationScope: CoroutineScope,
    val initialValue: Float,
    val valueRange: ClosedRange<Float>,
    val visibilityThreshold: Float,
    val initialScale: Float,
    val pressedScale: Float,
    val reducedMotion: Boolean = false,
    val onDragStarted: DampedDragAnimation.(position: Offset) -> Unit,
    val onDragStopped: DampedDragAnimation.() -> Unit,
    val onDragCancelled: DampedDragAnimation.() -> Unit,
    val onDrag: DampedDragAnimation.(size: IntSize, dragAmount: Offset) -> Unit,
    val lockHorizontalAxis: Boolean = true,
    private val preventSettleOvershoot: Boolean = false,
    private val displayHz: () -> Float = { 0f },
) {

    private val valueAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(1f, VALUE_SPRING_STIFFNESS, visibilityThreshold)
    private val pressProgressAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(1f, 1000f, 0.001f)
    private val scaleXAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(0.6f, 250f, 0.001f)
    private val scaleYAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(0.7f, 250f, 0.001f)

    private val valueSpan =
        (valueRange.endInclusive - valueRange.start).coerceAtLeast(0f)
    private val maxReleaseVelocity =
        maxOf(valueSpan * 8f, 12f)

    private val clampedInitial = initialValue.coerceIn(valueRange)

    private val valueAnimation =
        Animatable(clampedInitial, visibilityThreshold)
    private val pressProgressAnimation =
        Animatable(0f, 0.001f)
    private val scaleXAnimation =
        Animatable(initialScale, 0.001f)
    private val scaleYAnimation =
        Animatable(initialScale, 0.001f)

    private val dragKernel = ContinuousDragKernel(
        valueRange = valueRange,
        visibilityThreshold = visibilityThreshold,
    ).apply {
        syncExternalValue(clampedInitial, 0f)
    }
    private val dragWakeChannel = Channel<Unit>(Channel.CONFLATED)

    private var _targetValue: Float = clampedInitial
    private var velocityState by mutableFloatStateOf(0f)
    private var dragActive: Boolean = false
    private var pressJob: Job? = null
    private var releaseJob: Job? = null
    private var valueJob: Job? = null
    private var dragLoopJob: Job? = null

    val value: Float get() = valueAnimation.value
    val progress: Float get() = if (valueSpan > 0f) (value - valueRange.start) / valueSpan else 0f
    val targetValue: Float get() = _targetValue
    val pressProgress: Float get() = pressProgressAnimation.value
    val scaleX: Float get() = scaleXAnimation.value
    val scaleY: Float get() = scaleYAnimation.value
    val velocity: Float get() = velocityState

    // Key pointerInput on `this` so recreating DampedDragAnimation (e.g. on width,
    // layout direction, reduced-motion, or enabled changes) always binds to the new instance.
    val modifier: Modifier = Modifier.pointerInput(this) {
        inspectDragGestures(
            onDragStart = { down ->
                onDragStarted(down.position)
                press()
            },
            onDragEnd = {
                onDragStopped()
                release()
            },
            onDragCancel = {
                onDragCancelled()
                release()
            },
            lockHorizontalAxis = lockHorizontalAxis,
        ) { _, dragAmount ->
            onDrag(size, dragAmount)
        }
    }

    fun press() {
        releaseJob?.cancel()
        releaseJob = null
        // A second tap can interrupt the wait for the travelling lens. Keep the
        // ongoing lift and its velocity until release() actually starts lowering it.
        if (pressJob != null) return
        pressJob = animationScope.launch {
            launch { pressProgressAnimation.animateTo(1f, pressProgressAnimationSpec) }
            launch { scaleXAnimation.animateTo(pressedScale, scaleXAnimationSpec) }
            launch { scaleYAnimation.animateTo(pressedScale, scaleYAnimationSpec) }
        }
    }

    fun release() {
        if (dragActive) {
            settleToValue(_targetValue)
        }
        releaseJob?.cancel()
        releaseJob = animationScope.launch {
            withFrameNanos { }
            val threshold = maxOf(valueSpan * 0.025f, visibilityThreshold)
            if (abs(valueAnimation.value - _targetValue) >= threshold) {
                snapshotFlow { valueAnimation.value }
                    .filter { abs(it - _targetValue) < threshold }
                    .first()
            }
            pressJob?.cancel()
            pressJob = null
            launch { pressProgressAnimation.animateTo(0f, pressProgressAnimationSpec) }
            launch { scaleXAnimation.animateTo(initialScale, scaleXAnimationSpec) }
            launch { scaleYAnimation.animateTo(initialScale, scaleYAnimationSpec) }
        }
    }

    /**
     * Starts a zero-cancel continuous drag session powered by a single persistent VSync frame loop.
     * Subsequent [updateValue] calls at 120–240 Hz update the target in O(1) without cancelling
     * any coroutine, preventing frame starvation on high-rate touchscreens.
     */
    fun beginDrag(
        initialDragValue: Float = _targetValue,
        immediateLock: Boolean = false,
    ) {
        val target = initialDragValue.coerceIn(valueRange)
        _targetValue = target
        val liveVel = if (dragActive) dragKernel.valueVelocityPerSec else valueAnimation.velocity
        valueJob?.cancel()
        valueJob = null
        dragKernel.beginDrag(
            currentAnimatedValue = valueAnimation.value,
            initialTarget = target,
            immediateLock = immediateLock,
            currentAnimatedVelocity = liveVel,
        )
        dragActive = true
        ensureDragLoopRunning()
        dragWakeChannel.trySend(Unit)
    }

    fun updateValue(value: Float) {
        if (!value.isFinite()) return
        val target = value.coerceIn(valueRange)
        _targetValue = target
        if (!dragActive) {
            beginDrag(initialDragValue = target, immediateLock = false)
        } else {
            dragKernel.updateTarget(target)
            dragWakeChannel.trySend(Unit)
        }
    }

    /**
     * Settles smoothly to [value] from the live drag/animation position and velocity without
     * re-inflating press state or introducing a velocity discontinuity on release.
     */
    fun settleToValue(value: Float, initialVelocity: Float = Float.NaN) {
        val target = value.coerceIn(valueRange)
        _targetValue = target
        val handoffVelocity = resolveHandoffVelocity(initialVelocity)
        stopDragLoop()
        dragKernel.syncExternalValue(target, 0f)
        valueJob?.cancel()
        valueJob = animationScope.launch {
            if (reducedMotion) {
                valueAnimation.snapTo(target)
                velocityState = 0f
            } else {
                valueAnimation.animateTo(
                    targetValue = target,
                    animationSpec = valueAnimationSpec,
                    initialVelocity = handoffVelocity,
                ) {
                    velocityState = if (valueSpan > 0f) this.velocity / valueSpan else 0f
                }
                velocityState = 0f
            }
        }
    }

    fun animateToValue(value: Float) {
        val target = value.coerceIn(valueRange)
        _targetValue = target
        val handoffVelocity = resolveHandoffVelocity(Float.NaN)
        stopDragLoop()
        dragKernel.syncExternalValue(target, 0f)
        if (!reducedMotion &&
            abs(valueAnimation.value - target) <= visibilityThreshold &&
            abs(handoffVelocity) <= visibilityThreshold
        ) {
            valueJob?.cancel()
            valueJob = animationScope.launch {
                if (valueAnimation.value != target) {
                    valueAnimation.snapTo(target)
                }
                velocityState = 0f
            }
            if (pressProgressAnimation.targetValue > 0f || pressProgressAnimation.value > 0f) {
                release()
            }
            return
        }
        press()
        valueJob?.cancel()
        valueJob = animationScope.launch {
            if (reducedMotion) {
                valueAnimation.snapTo(target)
                velocityState = 0f
            } else {
                valueAnimation.animateTo(
                    targetValue = target,
                    animationSpec = valueAnimationSpec,
                    initialVelocity = handoffVelocity,
                ) {
                    velocityState = if (valueSpan > 0f) this.velocity / valueSpan else 0f
                }
                velocityState = 0f
            }
        }
        release()
    }

    private fun resolveHandoffVelocity(explicitVelocity: Float): Float {
        if (reducedMotion) return 0f
        val raw = when {
            explicitVelocity.isFinite() -> explicitVelocity
            dragActive -> dragKernel.valueVelocityPerSec
            else -> valueAnimation.velocity
        }
        val bounded = if (raw.isFinite()) raw.coerceIn(-maxReleaseVelocity, maxReleaseVelocity) else 0f
        return if (preventSettleOvershoot) {
            monotonicSpringVelocity(valueAnimation.value, _targetValue, bounded)
        } else {
            bounded
        }
    }

    private fun stopDragLoop() {
        dragActive = false
        dragLoopJob?.cancel()
        dragLoopJob = null
    }

    private fun ensureDragLoopRunning() {
        if (dragLoopJob?.isActive == true) return
        dragLoopJob = animationScope.launch {
            var prevFrameNanos = 0L
            while (isActive && dragActive) {
                if (reducedMotion) {
                    while (dragWakeChannel.tryReceive().isSuccess) {
                        // Drain coalesced pointer updates already reflected in dragKernel.targetValue
                    }
                    val target = dragKernel.targetValue
                    dragKernel.syncExternalValue(target, 0f)
                    if (velocityState != 0f) velocityState = 0f
                    if (valueAnimation.value != target) {
                        valueAnimation.snapTo(target)
                        continue
                    }
                    dragWakeChannel.receive()
                    prevFrameNanos = 0L
                    continue
                }

                while (dragWakeChannel.tryReceive().isSuccess) {
                    // Drain coalesced pointer updates already reflected in dragKernel.targetValue
                }
                if (dragKernel.isAtRest() && valueAnimation.value == dragKernel.targetValue) {
                    if (velocityState != 0f) velocityState = 0f
                    dragWakeChannel.receive()
                    prevFrameNanos = 0L
                    continue
                }

                var nextValue = valueAnimation.value
                var normVel = 0f
                val firstInterval = if (prevFrameNanos == 0L) displayFrameSeconds(displayHz()) else 0f
                withFrameNanos { frameTimeNanos ->
                    val dt = if (prevFrameNanos == 0L) {
                        firstInterval
                    } else {
                        (frameTimeNanos - prevFrameNanos) * 1e-9f
                    }
                    prevFrameNanos = frameTimeNanos
                    nextValue = dragKernel.stepFrame(dt, reducedMotion = false)
                    normVel = dragKernel.normalizedVelocity
                }
                if (!dragActive) break
                if (velocityState != normVel) {
                    velocityState = normVel
                }
                if (valueAnimation.value != nextValue) {
                    valueAnimation.snapTo(nextValue)
                }
            }
        }
    }
}
