/*
 * Source: Kyant0/AndroidLiquidGlass, licensed under Apache-2.0.
 * Upstream: https://github.com/Kyant0/AndroidLiquidGlass/blob/65ab177e90e5c1d8c62e70cf7755841982da65f6/app/src/commonMain/kotlin/com/kyant/backdrop/catalog/components/LiquidSlider.kt
 * Commit: 65ab177e90e5c1d8c62e70cf7755841982da65f6
 * Local adaptations are recorded in UPSTREAM.md; original material/physics remain upstream.
 */
package com.stuassistant.app.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastFirstOrNull
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs

@Composable
fun LiquidSlider(
    value: () -> Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    visibilityThreshold: Float,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onValueChangeFinished: () -> Unit = {},
    onValueChangeCancelled: () -> Unit = {},
) {
    require(valueRange.start.isFinite() && valueRange.endInclusive.isFinite() && valueRange.endInclusive > valueRange.start)
    require(visibilityThreshold.isFinite() && visibilityThreshold > 0f)
    val latestValue by rememberUpdatedState(value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val latestOnValueChangeCancelled by rememberUpdatedState(onValueChangeCancelled)
    val reducedMotion = LocalLiquidGlassReducedMotion.current
    val darkProgress = liquidGlassThemeProgress()
    val accentColor = LocalLiquidGlassAccentColor.current ?:
        lerp(Color(0xFF0088FF), Color(0xFF0091FF), darkProgress)
    val trackColor = lerp(
        Color(0xFF787878).copy(0.2f), Color(0xFF787880).copy(0.36f), darkProgress,
    )

    val capsuleShape = remember { Capsule() }
    val trackBackdrop = rememberLayerBackdrop()

    BoxWithConstraints(
        modifier.fillMaxWidth().semantics {
            progressBarRangeInfo = ProgressBarRangeInfo(latestValue().coerceIn(valueRange), valueRange)
            if (!enabled) disabled() else setProgress { requested ->
                latestOnValueChange(requested.coerceIn(valueRange))
                latestOnValueChangeFinished()
                true
            }
        },
        contentAlignment = Alignment.CenterStart
    ) {
        val trackWidth = constraints.maxWidth
        val density = LocalDensity.current
        val thumbWidthPx = with(density) { 40f.dp.toPx() }
        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()
        var didDrag by remember(trackWidth, isLtr, valueRange, reducedMotion, enabled) { mutableStateOf(false) }
        var isDragging by remember(trackWidth, isLtr, valueRange, reducedMotion, enabled) { mutableStateOf(false) }
        var dragValue by remember(trackWidth, isLtr, valueRange, reducedMotion, enabled) {
            mutableFloatStateOf(latestValue().coerceIn(valueRange))
        }
        val dragInput = remember(trackWidth, isLtr, valueRange, reducedMotion, enabled) { SliderDragValue(valueRange) }
        val dampedDragAnimation = remember(animationScope, trackWidth, isLtr, valueRange, visibilityThreshold, reducedMotion, enabled) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = latestValue().coerceIn(valueRange),
                valueRange = valueRange,
                visibilityThreshold = visibilityThreshold,
                initialScale = 1f,
                pressedScale = if (reducedMotion) 1f else 1.5f,
                reducedMotion = reducedMotion,
                onDragStarted = {},
                onDragStopped = {},
                onDragCancelled = {},
                onDrag = { _, _ -> },
            )
        }
        val isThumbElevated by remember(dampedDragAnimation) {
            derivedStateOf { dampedDragAnimation.pressProgress > 0.001f }
        }
        LaunchedEffect(dampedDragAnimation) {
            // Observe external value mutations only when not actively dragging; active drag feeds
            // DampedDragAnimation's zero-cancel frame kernel synchronously in pointerInput.
            snapshotFlow { isDragging to latestValue().coerceIn(valueRange) }
                .collectLatest { (dragging, externalValue) ->
                    if (!dragging && abs(dampedDragAnimation.targetValue - externalValue) > visibilityThreshold * 0.5f) {
                        dampedDragAnimation.settleToValue(externalValue)
                    }
                }
        }

        fun valueForPositionX(x: Float): Float {
            if (trackWidth <= 0 || !x.isFinite()) return latestValue().coerceIn(valueRange)
            val fraction = (x / trackWidth.toFloat()).fastCoerceIn(0f, 1f)
            return (if (isLtr) {
                valueRange.start + (valueRange.endInclusive - valueRange.start) * fraction
            } else {
                valueRange.endInclusive - (valueRange.endInclusive - valueRange.start) * fraction
            }).coerceIn(valueRange)
        }

        fun isOnThumb(x: Float): Boolean {
            val progress = dampedDragAnimation.progress.fastCoerceIn(0f, 1f)
            val minOffset = -thumbWidthPx / 4f
            val maxOffset = (trackWidth - thumbWidthPx * 3f / 4f).coerceAtLeast(minOffset)
            val thumbOffset = (-thumbWidthPx / 2f + trackWidth * progress).fastCoerceIn(minOffset, maxOffset)
            val thumbCenterX = if (isLtr) {
                thumbOffset + thumbWidthPx / 2f
            } else {
                trackWidth - (thumbOffset + thumbWidthPx / 2f)
            }
            return abs(x - thumbCenterX) <= thumbWidthPx * 0.6f
        }

        Box(Modifier.layerBackdrop(trackBackdrop)) {
            Box(
                Modifier
                    .clip(capsuleShape)
                    .background(trackColor)
                    .height(6f.dp)
                    .fillMaxWidth()
                    .drawWithContent {
                        drawContent()
                        val fillWidth = (size.width * dampedDragAnimation.progress).fastCoerceIn(0f, size.width)
                        if (fillWidth > 0f) {
                            val radius = size.height / 2f
                            val left = if (isLtr) 0f else size.width - fillWidth
                            drawRoundRect(
                                color = accentColor,
                                topLeft = Offset(left, 0f),
                                size = Size(fillWidth, size.height),
                                cornerRadius = CornerRadius(radius, radius),
                            )
                        }
                    }
            )
        }

        Box(
            Modifier
                .graphicsLayer {
                    val minOffset = -size.width / 4f
                    val maxOffset = (trackWidth - size.width * 3f / 4f).coerceAtLeast(minOffset)
                    translationX =
                        (-size.width / 2f + trackWidth * dampedDragAnimation.progress)
                            .fastCoerceIn(minOffset, maxOffset) * if (isLtr) 1f else -1f
                }
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(
                        backdrop,
                        rememberBackdrop(trackBackdrop) { drawBackdrop ->
                            val progress = dampedDragAnimation.pressProgress
                            val scaleX = lerp(2f / 3f, 1f, progress)
                            val scaleY = lerp(0f, 1f, progress)
                            scale(scaleX, scaleY) {
                                drawBackdrop()
                            }
                        }
                    ),
                    shape = { capsuleShape },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        if (progress < 1f) {
                            blur(8f.dp.toPx() * (1f - progress))
                        }
                        if (progress > 0f) {
                            lens(
                                10f.dp.toPx() * progress,
                                14f.dp.toPx() * progress,
                                chromaticAberration = true
                            )
                        }
                    },
                    highlight = if (isThumbElevated) {
                        {
                            val progress = dampedDragAnimation.pressProgress
                            Highlight.Ambient.copy(
                                width = Highlight.Ambient.width / 1.5f,
                                blurRadius = Highlight.Ambient.blurRadius / 1.5f,
                                alpha = progress
                            )
                        }
                    } else {
                        null
                    },
                    shadow = {
                        Shadow(
                            radius = 4f.dp,
                            color = Color.Black.copy(alpha = 0.05f)
                        )
                    },
                    innerShadow = if (isThumbElevated) {
                        {
                            val progress = dampedDragAnimation.pressProgress
                            InnerShadow(
                                radius = 4f.dp * progress,
                                alpha = progress
                            )
                        }
                    } else {
                        null
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = if (reducedMotion) 0f else dampedDragAnimation.velocity / 10f
                        scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                        scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(Color.White.copy(alpha = 1f - progress))
                    }
                )
                .size(40f.dp, 24f.dp)
        )

        // Stationary full-area gesture overlay so pointer deltas never suffer moving-layer
        // coordinate drift, full 56dp height accepts taps/scrubs, and horizontal drags lock
        // cleanly against ancestor vertical scrolling.
        Box(
            Modifier
                .matchParentSize()
                .pointerInput(dampedDragAnimation, enabled, trackWidth, isLtr, valueRange) {
                    if (!enabled || trackWidth <= 0) return@pointerInput
                    val touchSlop = viewConfiguration.touchSlop
                    val horizontalLockSlop = touchSlop * 0.5f

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        val startedOnThumb = isOnThumb(down.position.x)
                        var pointerId = down.id
                        var downX = down.position.x
                        var downY = down.position.y
                        var lastAppliedX = downX
                        var totalDx = 0f
                        var totalDy = 0f
                        var lockedHorizontal = false
                        var pressedVisual = false
                        var emittedDraft = false
                        var finished = false

                        if (startedOnThumb) {
                            didDrag = false
                            dragInput.start(latestValue())
                            dragValue = dragInput.value
                            isDragging = true
                            dampedDragAnimation.beginDrag(
                                initialDragValue = dragValue,
                                immediateLock = true,
                            )
                            dampedDragAnimation.press()
                            pressedVisual = true
                        }

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.fastFirstOrNull { it.id == pointerId } ?: break
                                if (change.isConsumed) break
                                if (change.changedToUpIgnoreConsumed()) {
                                    if (event.type != PointerEventType.Release) break
                                    val otherDown = event.changes.fastFirstOrNull { it.pressed }
                                    if (otherDown != null) {
                                        pointerId = otherDown.id
                                        lastAppliedX = otherDown.position.x
                                        downX = otherDown.position.x - totalDx
                                        downY = otherDown.position.y - totalDy
                                        continue
                                    }
                                    if (!lockedHorizontal && abs(totalDy) > abs(totalDx) && abs(totalDy) > touchSlop * 0.5f) {
                                        break
                                    }
                                    if (startedOnThumb || lockedHorizontal) {
                                        if (didDrag) {
                                            dampedDragAnimation.settleToValue(dragInput.value)
                                            latestOnValueChange(dragInput.value)
                                            latestOnValueChangeFinished()
                                        } else {
                                            dampedDragAnimation.settleToValue(dampedDragAnimation.targetValue)
                                        }
                                    } else {
                                        val targetValue = valueForPositionX(change.position.x)
                                        dampedDragAnimation.animateToValue(targetValue)
                                        latestOnValueChange(targetValue)
                                        latestOnValueChangeFinished()
                                    }
                                    change.consume()
                                    finished = true
                                    break
                                }

                                val nextDx = change.position.x - downX
                                val nextDy = change.position.y - downY
                                if (nextDx == totalDx && nextDy == totalDy && change.position.x == lastAppliedX) continue

                                totalDx = nextDx
                                totalDy = nextDy
                                val absX = abs(totalDx)
                                val absY = abs(totalDy)

                                if (!lockedHorizontal) {
                                    if (absY >= touchSlop && absY > absX) {
                                        break
                                    }
                                    val shouldLockHorizontal =
                                        (absX >= horizontalLockSlop && absX > absY * 1.4f) ||
                                            (absX >= touchSlop && absX >= absY)
                                    if (shouldLockHorizontal) {
                                        lockedHorizontal = true
                                        change.consume()
                                        if (!startedOnThumb) {
                                            val targetValue = valueForPositionX(change.position.x)
                                            dragInput.start(targetValue)
                                            dragValue = dragInput.value
                                            lastAppliedX = change.position.x
                                            isDragging = true
                                            didDrag = true
                                            emittedDraft = true
                                            dampedDragAnimation.beginDrag(
                                                initialDragValue = dragValue,
                                                immediateLock = false,
                                            )
                                            dampedDragAnimation.press()
                                            pressedVisual = true
                                            latestOnValueChange(dragValue)
                                        } else {
                                            val stepX = change.position.x - lastAppliedX
                                            if (stepX != 0f) {
                                                lastAppliedX = change.position.x
                                                didDrag = true
                                                emittedDraft = true
                                                dragValue = dragInput.dragBy(stepX, trackWidth, isLtr)
                                                dampedDragAnimation.updateValue(dragValue)
                                                latestOnValueChange(dragValue)
                                            }
                                        }
                                    } else if (startedOnThumb && absX >= absY) {
                                        val stepX = change.position.x - lastAppliedX
                                        if (stepX != 0f) {
                                            lastAppliedX = change.position.x
                                            didDrag = true
                                            emittedDraft = true
                                            dragValue = dragInput.dragBy(stepX, trackWidth, isLtr)
                                            dampedDragAnimation.updateValue(dragValue)
                                            latestOnValueChange(dragValue)
                                        }
                                    }
                                } else {
                                    change.consume()
                                    val stepX = change.position.x - lastAppliedX
                                    if (stepX != 0f) {
                                        lastAppliedX = change.position.x
                                        didDrag = true
                                        emittedDraft = true
                                        dragValue = dragInput.dragBy(stepX, trackWidth, isLtr)
                                        dampedDragAnimation.updateValue(dragValue)
                                        latestOnValueChange(dragValue)
                                    }
                                }
                            }
                        } finally {
                            if (!finished) {
                                didDrag = false
                                if (isDragging || emittedDraft) {
                                    isDragging = false
                                    latestOnValueChangeCancelled()
                                    dampedDragAnimation.settleToValue(latestValue().coerceIn(valueRange))
                                }
                                if (pressedVisual) {
                                    dampedDragAnimation.release()
                                }
                            } else {
                                didDrag = false
                                isDragging = false
                                if (pressedVisual) {
                                    dampedDragAnimation.release()
                                }
                            }
                        }
                    }
                }
        )
    }
}
