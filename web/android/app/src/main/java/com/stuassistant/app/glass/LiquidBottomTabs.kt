/*
 * Source: Kyant0/AndroidLiquidGlass, licensed under Apache-2.0.
 * Upstream: https://github.com/Kyant0/AndroidLiquidGlass/blob/65ab177e90e5c1d8c62e70cf7755841982da65f6/app/src/commonMain/kotlin/com/kyant/backdrop/catalog/components/LiquidBottomTabs.kt
 * Commit: 65ab177e90e5c1d8c62e70cf7755841982da65f6
 * Local adaptations are recorded in UPSTREAM.md; original material/physics remain upstream.
 */
package com.stuassistant.app.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastFirstOrNull
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.RuntimeShader
import com.kyant.backdrop.asComposeShader
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.isRuntimeShaderSupported
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/** True while composing the hidden offscreen tabsBackdrop pass revealed through the moving lens. */
internal val LocalLiquidBottomTabAccentPass = staticCompositionLocalOf { false }

@Composable
fun LiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    modifier: Modifier = Modifier,
    yieldToVerticalScroll: Boolean = false,
    content: @Composable RowScope.() -> Unit
) {
    val safeTabsCount = tabsCount.coerceAtLeast(1)
    val darkProgress = liquidGlassThemeProgress()
    val reducedMotion = LocalLiquidGlassReducedMotion.current
    val accentColor = LocalLiquidGlassAccentColor.current ?:
        lerp(Color(0xFF0088FF), Color(0xFF0091FF), darkProgress)
    val containerColor = lerp(
        Color(0xFFFAFAFA).copy(0.4f), Color(0xFF121212).copy(0.4f), darkProgress,
    )

    val tabsBackdrop = rememberLayerBackdrop()
    val highlightShader = remember {
        if (isRuntimeShaderSupported()) {
            RuntimeShader(
                """
uniform float2 size;
layout(color) uniform half4 color;
uniform float radius;
uniform float2 position;

half4 main(float2 coord) {
    float dist = distance(coord, position);
    float intensity = smoothstep(radius, radius * 0.5, dist);
    return color * intensity;
}"""
            )
        } else {
            null
        }
    }

    BoxWithConstraints(
        modifier,
        contentAlignment = Alignment.CenterStart
    ) {
        val density = LocalDensity.current
        val paddingPx = with(density) { 4f.dp.toPx() }
        val maxWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val contentWidthPx = (maxWidthPx - paddingPx * 2f).coerceAtLeast(1f)
        val tabWidth = (contentWidthPx / safeTabsCount).coerceAtLeast(1f)

        val offsetAnimation = remember { Animatable(0f) }
        var offsetJob by remember { mutableStateOf<Job?>(null) }
        val panelOffset by remember(density, maxWidthPx, reducedMotion) {
            derivedStateOf {
                val fraction = (offsetAnimation.value / maxWidthPx).fastCoerceIn(-1f, 1f)
                with(density) {
                    if (reducedMotion) 0f else 4f.dp.toPx() * fraction.sign * EaseOut.transform(abs(fraction))
                }
            }
        }

        val latestSelectedTabIndex by rememberUpdatedState(selectedTabIndex)
        val latestOnTabSelected by rememberUpdatedState(onTabSelected)
        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()
        var isDragging by remember(safeTabsCount) { mutableStateOf(false) }
        val dampedDragAnimation = remember(animationScope, reducedMotion, tabWidth, isLtr, safeTabsCount) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = latestSelectedTabIndex().coerceIn(0, safeTabsCount - 1).toFloat(),
                valueRange = 0f..(safeTabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = if (reducedMotion) 1f else 78f / 56f,
                reducedMotion = reducedMotion,
                onDragStarted = {},
                onDragStopped = {},
                onDragCancelled = {},
                onDrag = { _, _ -> },
                lockHorizontalAxis = true,
            )
        }

        LaunchedEffect(dampedDragAnimation, safeTabsCount) {
            snapshotFlow { latestSelectedTabIndex().coerceIn(0, safeTabsCount - 1) }
                .collectLatest { index ->
                    if (!isDragging) {
                        val target = index.toFloat()
                        if (dampedDragAnimation.targetValue != target) {
                            dampedDragAnimation.animateToValue(target)
                        }
                    }
                }
        }

        val highlightDrawModifier = Modifier.drawWithContent {
            val progress = dampedDragAnimation.pressProgress
            if (progress > 0f) {
                if (highlightShader != null) {
                    drawRect(
                        Color.White.copy(0.08f * progress),
                        blendMode = BlendMode.Plus
                    )
                    val centerX = if (isLtr) {
                        paddingPx + (dampedDragAnimation.value + 0.5f) * tabWidth
                    } else {
                        size.width - paddingPx - (dampedDragAnimation.value + 0.5f) * tabWidth
                    }
                    highlightShader.apply {
                        setFloatUniform("size", size.width, size.height)
                        setColorUniform("color", Color.White.copy(0.15f * progress))
                        setFloatUniform("radius", size.minDimension * 1.5f)
                        setFloatUniform(
                            "position",
                            centerX.fastCoerceIn(0f, size.width),
                            (size.height / 2f).fastCoerceIn(0f, size.height)
                        )
                    }
                    drawRect(
                        ShaderBrush(highlightShader.asComposeShader()),
                        blendMode = BlendMode.Plus
                    )
                } else {
                    drawRect(
                        Color.White.copy(0.25f * progress),
                        blendMode = BlendMode.Plus
                    )
                }
            }
            drawContent()
        }

        // Stationary full-bar gesture host in Initial pass:
        // - Horizontal drags starting anywhere on the bar (selected OR unselected tab, including
        //   the 4dp rim) lock and consume events in Initial pass so child clickable cancels cleanly.
        // - Synchronous drag position + VelocityTracker eliminate async targetValue loss and enable
        //   crisp flick-to-switch across tabs.
        // - Plain taps pass unconsumed to child LiquidBottomTab.clickable on Main pass (with a
        //   Final-pass fallback for taps on the 4dp outer rim).
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64f.dp)
                .pointerInput(
                    dampedDragAnimation,
                    safeTabsCount,
                    isLtr,
                    yieldToVerticalScroll,
                    contentWidthPx,
                    paddingPx,
                    reducedMotion,
                ) {
                    if (safeTabsCount <= 1) return@pointerInput
                    val touchSlop = viewConfiguration.touchSlop

                    awaitEachGesture {
                        val down = awaitFirstDown(
                            requireUnconsumed = true,
                            pass = PointerEventPass.Initial,
                        )
                        var pointerId = down.id
                        var downX = down.position.x
                        var downY = down.position.y
                        var totalDx = 0f
                        var totalDy = 0f
                        var lockedHorizontal = false
                        var abortedVertical = false
                        var finished = false
                        val startSelected = latestSelectedTabIndex().coerceIn(0, safeTabsCount - 1)
                        val downTab = TabDragMath.tabIndexForX(
                            pointerX = downX,
                            paddingStartPx = paddingPx,
                            contentWidthPx = contentWidthPx,
                            tabsCount = safeTabsCount,
                            isLtr = isLtr,
                        )
                        val startedOnSelected = downTab == startSelected
                        var dragPos = startSelected.toFloat()
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, Offset(downX, 0f))

                        var pressedVisual = false
                        if (startedOnSelected) {
                            dampedDragAnimation.press()
                            pressedVisual = true
                        }

                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.fastFirstOrNull { it.id == pointerId } ?: break
                                if (change.isConsumed) break
                                if (change.changedToUpIgnoreConsumed()) {
                                    if (event.type != PointerEventType.Release) break
                                    val otherDown = event.changes.fastFirstOrNull { it.pressed }
                                    if (otherDown != null) {
                                        pointerId = otherDown.id
                                        downX = otherDown.position.x - totalDx
                                        downY = otherDown.position.y - totalDy
                                        velocityTracker.resetTracking()
                                        velocityTracker.addPosition(
                                            otherDown.uptimeMillis,
                                            Offset(otherDown.position.x, 0f),
                                        )
                                        continue
                                    }
                                    if (lockedHorizontal) {
                                        change.consume()
                                        val velocityX = velocityTracker.calculateVelocity().x
                                        val targetIndex = TabDragMath.resolveDragTargetIndex(
                                            dragPosition = dragPos,
                                            velocityPxPerSec = velocityX,
                                            totalDx = totalDx,
                                            tabWidthPx = tabWidth,
                                            tabsCount = safeTabsCount,
                                            isLtr = isLtr,
                                        )
                                        dampedDragAnimation.settleToValue(targetIndex.toFloat())
                                        isDragging = false
                                        if (pressedVisual) {
                                            dampedDragAnimation.release()
                                            pressedVisual = false
                                        }
                                        offsetJob?.cancel()
                                        offsetJob = animationScope.launch {
                                            if (reducedMotion) {
                                                offsetAnimation.snapTo(0f)
                                            } else {
                                                offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                                            }
                                        }
                                        val currentCommitted = latestSelectedTabIndex().coerceIn(0, safeTabsCount - 1)
                                        if (targetIndex != currentCommitted) {
                                            latestOnTabSelected(targetIndex)
                                            animationScope.launch {
                                                awaitFrame()
                                                if (!isDragging) {
                                                    val actual = latestSelectedTabIndex()
                                                        .coerceIn(0, safeTabsCount - 1)
                                                        .toFloat()
                                                    if (dampedDragAnimation.targetValue != actual) {
                                                        dampedDragAnimation.settleToValue(actual)
                                                    }
                                                }
                                            }
                                        }
                                        finished = true
                                    } else {
                                        val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                                        val finalChange = finalEvent.changes.fastFirstOrNull { it.id == pointerId }
                                        if (pressedVisual) {
                                            dampedDragAnimation.release()
                                            pressedVisual = false
                                        }
                                        val inBounds = finalChange != null &&
                                            finalChange.position.x in 0f..size.width.toFloat() &&
                                            finalChange.position.y in 0f..size.height.toFloat()
                                        if (
                                            finalEvent.type == PointerEventType.Release &&
                                            finalChange != null &&
                                            !finalChange.isConsumed &&
                                            !abortedVertical &&
                                            inBounds &&
                                            abs(totalDx) < touchSlop &&
                                            abs(totalDy) < touchSlop
                                        ) {
                                            val tappedIndex = TabDragMath.tabIndexForX(
                                                pointerX = finalChange.position.x,
                                                paddingStartPx = paddingPx,
                                                contentWidthPx = contentWidthPx,
                                                tabsCount = safeTabsCount,
                                                isLtr = isLtr,
                                            )
                                            latestOnTabSelected(tappedIndex)
                                        }
                                        finished = true
                                    }
                                    break
                                }

                                val nextDx = change.position.x - downX
                                val nextDy = change.position.y - downY
                                if (nextDx == totalDx && nextDy == totalDy) continue
                                totalDx = nextDx
                                totalDy = nextDy
                                velocityTracker.addPosition(change.uptimeMillis, Offset(change.position.x, 0f))

                                if (!lockedHorizontal) {
                                    when (
                                        TabDragMath.evaluateHorizontalLock(
                                            totalDx = totalDx,
                                            totalDy = totalDy,
                                            touchSlop = touchSlop,
                                            yieldToVerticalScroll = yieldToVerticalScroll,
                                            startedOnSelected = startedOnSelected,
                                        )
                                    ) {
                                        DragLockDecision.ABORT_VERTICAL -> {
                                            abortedVertical = true
                                            break
                                        }
                                        DragLockDecision.LOCK_HORIZONTAL -> {
                                            lockedHorizontal = true
                                            isDragging = true
                                            change.consume()
                                            if (!pressedVisual) {
                                                dampedDragAnimation.press()
                                                pressedVisual = true
                                            }
                                            dragPos = TabDragMath.dragPositionForTabBar(
                                                startedOnSelected = startedOnSelected,
                                                startSelectedIndex = startSelected,
                                                totalDx = totalDx,
                                                pointerX = change.position.x,
                                                paddingStartPx = paddingPx,
                                                contentWidthPx = contentWidthPx,
                                                tabsCount = safeTabsCount,
                                                isLtr = isLtr,
                                            )
                                            dampedDragAnimation.updateValue(dragPos)
                                            if (!reducedMotion) {
                                                val targetOffset = totalDx
                                                offsetJob?.cancel()
                                                offsetJob = animationScope.launch {
                                                    offsetAnimation.snapTo(targetOffset)
                                                }
                                            }
                                        }
                                        DragLockDecision.PENDING -> Unit
                                    }
                                } else {
                                    change.consume()
                                    dragPos = TabDragMath.dragPositionForTabBar(
                                        startedOnSelected = startedOnSelected,
                                        startSelectedIndex = startSelected,
                                        totalDx = totalDx,
                                        pointerX = change.position.x,
                                        paddingStartPx = paddingPx,
                                        contentWidthPx = contentWidthPx,
                                        tabsCount = safeTabsCount,
                                        isLtr = isLtr,
                                    )
                                    dampedDragAnimation.updateValue(dragPos)
                                    if (!reducedMotion) {
                                        val targetOffset = totalDx
                                        offsetJob?.cancel()
                                        offsetJob = animationScope.launch {
                                            offsetAnimation.snapTo(targetOffset)
                                        }
                                    }
                                }
                            }
                        } finally {
                            if (!finished) {
                                isDragging = false
                                if (lockedHorizontal) {
                                    val actual = latestSelectedTabIndex()
                                        .coerceIn(0, safeTabsCount - 1)
                                        .toFloat()
                                    dampedDragAnimation.settleToValue(actual)
                                    offsetJob?.cancel()
                                    offsetJob = animationScope.launch {
                                        if (reducedMotion) {
                                            offsetAnimation.snapTo(0f)
                                        } else {
                                            offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                                        }
                                    }
                                }
                                if (pressedVisual) {
                                    dampedDragAnimation.release()
                                }
                            }
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            // Layer 1 (z-order bottom): hidden offscreen accent-tinted capture layer for the moving
            // lens. Placed beneath the visible row and non-focusable so it never intercepts clicks
            // or keyboard focus while still recording into tabsBackdrop before the lens draws.
            CompositionLocalProvider(
                LocalLiquidBottomTabScale provides {
                    if (reducedMotion) 1f else lerp(1f, 1.2f, dampedDragAnimation.pressProgress)
                },
                LocalLiquidBottomTabAccentPass provides true,
            ) {
                Row(
                    Modifier
                        .clearAndSetSemantics {}
                        .focusProperties { onEnter = { cancelFocusChange() } }
                        .alpha(0f)
                        .layerBackdrop(tabsBackdrop)
                        .graphicsLayer {
                            translationX = panelOffset
                        }
                        .drawBackdrop(
                            backdrop = backdrop,
                            shape = { Capsule() },
                            effects = {
                                val progress = dampedDragAnimation.pressProgress
                                vibrancy()
                                blur(8f.dp.toPx())
                                lens(
                                    24f.dp.toPx() * progress,
                                    24f.dp.toPx() * progress
                                )
                            },
                            highlight = {
                                val progress = dampedDragAnimation.pressProgress
                                Highlight.Default.copy(alpha = progress)
                            },
                            onDrawSurface = { drawRect(containerColor) }
                        )
                        .then(highlightDrawModifier)
                        .height(56f.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 4f.dp)
                        .graphicsLayer(colorFilter = ColorFilter.tint(accentColor)),
                    verticalAlignment = Alignment.CenterVertically,
                    content = content
                )
            }

            // Layer 2 (z-order middle): visible dock container and real interactive tab buttons.
            Row(
                Modifier
                    .graphicsLayer {
                        translationX = panelOffset
                    }
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { Capsule() },
                        effects = {
                            vibrancy()
                            blur(8f.dp.toPx())
                            lens(24f.dp.toPx(), 24f.dp.toPx())
                        },
                        layerBlock = {
                            val progress = dampedDragAnimation.pressProgress
                            val scale = if (reducedMotion) 1f else lerp(1f, 1f + 16f.dp.toPx() / size.width, progress)
                            scaleX = scale
                            scaleY = scale
                        },
                        onDrawSurface = { drawRect(containerColor) }
                    )
                    .then(highlightDrawModifier)
                    .height(64f.dp)
                    .fillMaxWidth()
                    .padding(4f.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = content
            )

            // Layer 3 (z-order top): draw-only moving refractive glass lens (pointer events pass
            // straight through to the stationary full-bar gesture host and visible tab buttons).
            Box(
                Modifier
                    .padding(horizontal = 4f.dp)
                    .graphicsLayer {
                        translationX =
                            if (isLtr) dampedDragAnimation.value * tabWidth + panelOffset
                            else -dampedDragAnimation.value * tabWidth + panelOffset
                    }
                    .drawBackdrop(
                        backdrop = rememberCombinedBackdrop(backdrop, tabsBackdrop),
                        shape = { Capsule() },
                        effects = {
                            val progress = dampedDragAnimation.pressProgress
                            lens(
                                10f.dp.toPx() * progress,
                                14f.dp.toPx() * progress,
                                chromaticAberration = true
                            )
                        },
                        highlight = {
                            val progress = dampedDragAnimation.pressProgress
                            Highlight.Default.copy(alpha = progress)
                        },
                        shadow = {
                            val progress = dampedDragAnimation.pressProgress
                            Shadow(alpha = progress)
                        },
                        innerShadow = {
                            val progress = dampedDragAnimation.pressProgress
                            InnerShadow(
                                radius = 8f.dp * progress,
                                alpha = progress
                            )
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
                            drawRect(
                                lerp(Color.Black, Color.White, darkProgress).copy(0.1f),
                                alpha = 1f - progress
                            )
                            drawRect(Color.Black.copy(alpha = 0.03f * progress))
                        }
                    )
                    .height(56f.dp)
                    .fillMaxWidth(1f / safeTabsCount)
            )
        }
    }
}

