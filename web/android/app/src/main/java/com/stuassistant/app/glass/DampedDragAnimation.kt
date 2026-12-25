/*
 * Source: Kyant0/AndroidLiquidGlass, licensed under Apache-2.0.
 * Upstream: https://github.com/Kyant0/AndroidLiquidGlass/blob/65ab177e90e5c1d8c62e70cf7755841982da65f6/app/src/commonMain/kotlin/com/kyant/backdrop/catalog/utils/DampedDragAnimation.kt
 * Commit: 65ab177e90e5c1d8c62e70cf7755841982da65f6
 * Local adaptations are recorded in UPSTREAM.md; original material/physics remain upstream.
 */
package com.stuassistant.app.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.MutatorMutex
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.time.Clock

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
) {

    private val valueAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(1f, 1000f, visibilityThreshold)
    private val velocityAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(0.5f, 300f, visibilityThreshold * 10f)
    private val pressProgressAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(1f, 1000f, 0.001f)
    private val scaleXAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(0.6f, 250f, 0.001f)
    private val scaleYAnimationSpec =
        if (reducedMotion) snap<Float>() else spring(0.7f, 250f, 0.001f)

    private val valueSpan =
        (valueRange.endInclusive - valueRange.start).coerceAtLeast(0f)

    private val valueAnimation =
        Animatable(initialValue.coerceIn(valueRange), visibilityThreshold)
    private val velocityAnimation =
        Animatable(0f, 5f)
    private val pressProgressAnimation =
        Animatable(0f, 0.001f)
    private val scaleXAnimation =
        Animatable(initialScale, 0.001f)
    private val scaleYAnimation =
        Animatable(initialScale, 0.001f)

    private val mutatorMutex = MutatorMutex()

    private val velocityTracker = VelocityTracker()

    private var _targetValue: Float = initialValue.coerceIn(valueRange)
    private var pressJob: Job? = null
    private var releaseJob: Job? = null
    private var valueJob: Job? = null
    private var velocityJob: Job? = null

    val value: Float get() = valueAnimation.value
    val progress: Float get() = if (valueSpan > 0f) (value - valueRange.start) / valueSpan else 0f
    val targetValue: Float get() = _targetValue
    val pressProgress: Float get() = pressProgressAnimation.value
    val scaleX: Float get() = scaleXAnimation.value
    val scaleY: Float get() = scaleYAnimation.value
    val velocity: Float get() = velocityAnimation.value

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
        velocityTracker.resetTracking()
        pressJob?.cancel()
        pressJob = animationScope.launch {
            launch { pressProgressAnimation.animateTo(1f, pressProgressAnimationSpec) }
            launch { scaleXAnimation.animateTo(pressedScale, scaleXAnimationSpec) }
            launch { scaleYAnimation.animateTo(pressedScale, scaleYAnimationSpec) }
        }
    }

    fun release() {
        releaseJob?.cancel()
        releaseJob = animationScope.launch {
            awaitFrame()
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
            if (velocityAnimation.value != 0f || velocityAnimation.targetValue != 0f) {
                velocityJob?.cancel()
                velocityJob = launch { velocityAnimation.animateTo(0f, velocityAnimationSpec) }
            }
        }
    }

    fun updateValue(value: Float) {
        val target = value.coerceIn(valueRange)
        _targetValue = target
        valueJob?.cancel()
        valueJob = animationScope.launch {
            if (reducedMotion) {
                valueAnimation.animateTo(target, valueAnimationSpec)
            } else {
                valueAnimation.animateTo(target, valueAnimationSpec) { updateVelocity() }
            }
            if (velocityAnimation.value != 0f || velocityAnimation.targetValue != 0f) {
                velocityJob?.cancel()
                velocityJob = animationScope.launch {
                    velocityAnimation.animateTo(0f, velocityAnimationSpec)
                }
            }
        }
    }

    /** Settles smoothly to [value] without re-inflating press state or kicking drag velocity. */
    fun settleToValue(value: Float) {
        val target = value.coerceIn(valueRange)
        _targetValue = target
        valueJob?.cancel()
        valueJob = animationScope.launch {
            valueAnimation.animateTo(target, valueAnimationSpec)
        }
        if (velocityAnimation.value != 0f || velocityAnimation.targetValue != 0f) {
            velocityJob?.cancel()
            velocityJob = animationScope.launch {
                velocityAnimation.animateTo(0f, velocityAnimationSpec)
            }
        }
    }

    fun animateToValue(value: Float) {
        val target = value.coerceIn(valueRange)
        _targetValue = target
        animationScope.launch {
            mutatorMutex.mutate {
                press()
                valueJob?.cancel()
                valueJob = animationScope.launch {
                    valueAnimation.animateTo(target, valueAnimationSpec)
                }
                if (velocity != 0f || velocityAnimation.targetValue != 0f) {
                    velocityJob?.cancel()
                    velocityJob = animationScope.launch {
                        velocityAnimation.animateTo(0f, velocityAnimationSpec)
                    }
                }
                release()
            }
        }
    }

    private fun updateVelocity() {
        if (reducedMotion || valueSpan <= 0f) return
        velocityTracker.addPosition(
            Clock.System.now().toEpochMilliseconds(),
            Offset(value, 0f)
        )
        val targetVelocity = velocityTracker.calculateVelocity().x / valueSpan
        if (!targetVelocity.isFinite()) return
        velocityJob?.cancel()
        velocityJob = animationScope.launch { velocityAnimation.animateTo(targetVelocity, velocityAnimationSpec) }
    }
}

