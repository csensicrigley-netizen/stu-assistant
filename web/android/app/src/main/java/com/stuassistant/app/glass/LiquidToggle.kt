/*
 * Source: Kyant0/AndroidLiquidGlass, licensed under Apache-2.0.
 * Upstream: https://github.com/Kyant0/AndroidLiquidGlass/blob/65ab177e90e5c1d8c62e70cf7755841982da65f6/app/src/commonMain/kotlin/com/kyant/backdrop/catalog/components/LiquidToggle.kt
 * Commit: 65ab177e90e5c1d8c62e70cf7755841982da65f6
 * Local adaptations are recorded in UPSTREAM.md; original material/physics remain upstream.
 */
package com.stuassistant.app.glass

import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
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
import kotlinx.coroutines.launch

@Composable
fun LiquidToggle(
    selected: () -> Boolean,
    onSelect: (Boolean) -> Unit,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val latestSelected by rememberUpdatedState(selected)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val reducedMotion = LocalLiquidGlassReducedMotion.current
    val darkProgress = liquidGlassThemeProgress()
    val accentColor = LocalLiquidGlassAccentColor.current ?:
        lerp(Color(0xFF34C759), Color(0xFF30D158), darkProgress)
    val trackColor = lerp(
        Color(0xFF787878).copy(0.2f), Color(0xFF787880).copy(0.36f), darkProgress,
    )

    val capsuleShape = remember { Capsule() }
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val dragWidth = with(density) { 20f.dp.toPx() }.coerceAtLeast(1f)
    val animationScope = rememberCoroutineScope()
    var didDrag by remember(dragWidth, isLtr, reducedMotion, enabled) { mutableStateOf(false) }
    var isDragging by remember(dragWidth, isLtr, reducedMotion, enabled) { mutableStateOf(false) }
    var pendingDesired by remember(dragWidth, isLtr, reducedMotion, enabled) { mutableStateOf<Boolean?>(null) }
    var fraction by remember(dragWidth, isLtr, reducedMotion, enabled) {
        mutableFloatStateOf(if (latestSelected()) 1f else 0f)
    }
    val dampedDragAnimation = remember(animationScope, dragWidth, isLtr, reducedMotion, enabled) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = if (latestSelected()) 1f else 0f,
            valueRange = 0f..1f,
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = if (reducedMotion) 1f else 1.5f,
            reducedMotion = reducedMotion,
            onDragStarted = {
                didDrag = false
                isDragging = true
                pendingDesired = null
                fraction = if (latestSelected()) 1f else 0f
                beginDrag(initialDragValue = fraction, immediateLock = true)
            },
            onDragStopped = {
                val current = latestSelected()
                val desired = if (didDrag) fraction >= 0.5f else !current
                didDrag = false
                isDragging = false
                val target = if (desired) 1f else 0f
                fraction = target
                if (desired != current) {
                    pendingDesired = desired
                }
                settleToValue(target)
                if (desired != current) {
                    latestOnSelect(desired)
                    animationScope.launch {
                        withFrameNanos { }
                        withFrameNanos { }
                        if (!isDragging && pendingDesired == desired) {
                            pendingDesired = null
                            val actual = if (latestSelected()) 1f else 0f
                            if (fraction != actual || targetValue != actual) {
                                fraction = actual
                                settleToValue(actual)
                            }
                        }
                    }
                }
            },
            onDragCancelled = {
                didDrag = false
                isDragging = false
                pendingDesired = null
                fraction = if (latestSelected()) 1f else 0f
                settleToValue(fraction)
            },
            onDrag = { _, dragAmount ->
                if (dragAmount.x != 0f) {
                    didDrag = true
                    val delta = dragAmount.x / dragWidth
                    fraction =
                        if (isLtr) (fraction + delta).fastCoerceIn(0f, 1f)
                        else (fraction - delta).fastCoerceIn(0f, 1f)
                    updateValue(fraction)
                }
            },
            lockHorizontalAxis = true,
        )
    }
    val isThumbElevated by remember(dampedDragAnimation) {
        derivedStateOf { dampedDragAnimation.pressProgress > 0.001f }
    }
    LaunchedEffect(dampedDragAnimation) {
        snapshotFlow { latestSelected() }
            .collectLatest { isSelected ->
                if (pendingDesired == isSelected) {
                    pendingDesired = null
                }
                if (isDragging) return@collectLatest
                if (pendingDesired != null) {
                    return@collectLatest
                }
                val target = if (isSelected) 1f else 0f
                if (target != fraction || dampedDragAnimation.targetValue != target) {
                    fraction = target
                    dampedDragAnimation.animateToValue(target)
                }
            }
    }

    val trackBackdrop = rememberLayerBackdrop()

    Box(
        modifier
            .then(if (enabled) dampedDragAnimation.modifier else Modifier)
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = if (latestSelected()) ToggleableState.On else ToggleableState.Off
                if (!enabled) disabled() else onClick {
                    latestOnSelect(!latestSelected())
                    true
                }
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier
                .layerBackdrop(trackBackdrop)
                .clip(capsuleShape)
                .drawBehind {
                    val value = dampedDragAnimation.value
                    drawRect(lerp(trackColor, accentColor, value))
                }
                .size(64f.dp, 28f.dp)
        )

        Box(
            Modifier
                .graphicsLayer {
                    val value = dampedDragAnimation.value
                    val padding = 2f.dp.toPx()
                    translationX =
                        if (isLtr) lerp(padding, padding + dragWidth, value)
                        else lerp(-padding, -(padding + dragWidth), value)
                }
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(
                        backdrop,
                        rememberBackdrop(trackBackdrop) { drawBackdrop ->
                            val progress = dampedDragAnimation.pressProgress
                            val scaleX = lerp(2f / 3f, 0.75f, progress)
                            val scaleY = lerp(0f, 0.75f, progress)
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
                                5f.dp.toPx() * progress,
                                10f.dp.toPx() * progress,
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
                        val velocity = if (reducedMotion) 0f else dampedDragAnimation.velocity / 50f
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
    }
}
