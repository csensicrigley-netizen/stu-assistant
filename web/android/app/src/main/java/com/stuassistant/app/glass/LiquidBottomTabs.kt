/*
 * Source: Kyant0/AndroidLiquidGlass, licensed under Apache-2.0.
 * Upstream: https://github.com/Kyant0/AndroidLiquidGlass/blob/65ab177e90e5c1d8c62e70cf7755841982da65f6/app/src/commonMain/kotlin/com/kyant/backdrop/catalog/components/LiquidBottomTabs.kt
 * Commit: 65ab177e90e5c1d8c62e70cf7755841982da65f6
 * Local adaptations are recorded in UPSTREAM.md; original material/physics remain upstream.
 */
package com.stuassistant.app.glass

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.animate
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastFirstOrNull
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/** Read in draw, so the glyphs and the moving selection use the same VSync sample. */
internal val LocalTabIndicatorPosition = staticCompositionLocalOf<(() -> Float)?> { null }
private val LocalAccentLens = staticCompositionLocalOf<DampedDragAnimation?> { null }

/** Reuse LiquidBottomTab's graphics layer so tracking the lens never recomposes the icon row. */
@Composable
internal fun LiquidTabMagnification(index: Int, content: @Composable () -> Unit) {
    val lens = LocalAccentLens.current
    if (lens == null || lens.reducedMotion) {
        content()
        return
    }
    val scale = remember(lens, index) {
        { TabDragMath.accentScale(index, lens.value, lens.pressProgress * .36f) }
    }
    CompositionLocalProvider(LocalLiquidBottomTabScale provides scale, content = content)
}

internal fun performTabScrubHapticTick(view: View, hapticStrength: Int, reducedMotion: Boolean) {
    if (reducedMotion || hapticStrength <= 0) return
    val constant = if (Build.VERSION.SDK_INT >= 34) {
        HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
    } else {
        HapticFeedbackConstants.CLOCK_TICK
    }
    try {
        view.performHapticFeedback(constant)
    } catch (_: RuntimeException) {
        // Haptic feedback must never interrupt touch handling.
    }
}

@Composable
fun LiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    modifier: Modifier = Modifier,
    yieldToVerticalScroll: Boolean = false,
    hapticStrength: Int = 100,
    enableDwellCommit: Boolean = !yieldToVerticalScroll,
    topTouchPadding: Dp = 0.dp,
    bottomTouchPadding: Dp = 0.dp,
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

    val view = LocalView.current
    val latestHapticStrength by rememberUpdatedState(hapticStrength)
    val latestEnableDwellCommit by rememberUpdatedState(enableDwellCommit)

    val capsuleShape = remember { Capsule() }
    BoxWithConstraints(
        modifier,
        contentAlignment = Alignment.CenterStart
    ) {
        val density = LocalDensity.current
        val paddingPx = with(density) { 4f.dp.toPx() }
        val maxWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val contentWidthPx = (maxWidthPx - paddingPx * 2f).coerceAtLeast(1f)
        val tabWidth = (contentWidthPx / safeTabsCount).coerceAtLeast(1f)

        var rawPanelOffsetPx by remember { mutableFloatStateOf(0f) }
        var returningPanelOffsetPx by remember { mutableFloatStateOf(0f) }
        var offsetReturnJob by remember { mutableStateOf<Job?>(null) }
        val panelOffset by remember(density, maxWidthPx, reducedMotion) {
            derivedStateOf {
                // A new scrub may begin before the old displacement has settled.
                // Let the residual fade independently instead of resetting the whole row.
                val displacement = rawPanelOffsetPx + returningPanelOffsetPx
                if (reducedMotion || displacement == 0f) {
                    0f
                } else {
                    val fraction = (displacement / maxWidthPx).fastCoerceIn(-1f, 1f)
                    with(density) {
                        4f.dp.toPx() * fraction.sign * EaseOut.transform(abs(fraction))
                    }
                }
            }
        }

        val latestSelectedTabIndex by rememberUpdatedState(selectedTabIndex)
        val latestOnTabSelected by rememberUpdatedState(onTabSelected)
        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()
        var isDragging by remember(safeTabsCount) { mutableStateOf(false) }
        var pendingCommittedIndex by remember(safeTabsCount) { mutableStateOf<Int?>(null) }

        fun animatePanelOffsetToZero() {
            offsetReturnJob?.cancel()
            val initial = (rawPanelOffsetPx + returningPanelOffsetPx).coerceIn(-maxWidthPx, maxWidthPx)
            rawPanelOffsetPx = 0f
            returningPanelOffsetPx = if (reducedMotion) 0f else initial
            if (returningPanelOffsetPx == 0f) {
                offsetReturnJob = null
                return
            }
            offsetReturnJob = animationScope.launch {
                animate(
                    initialValue = initial,
                    targetValue = 0f,
                    animationSpec = spring(1f, 300f, 0.5f),
                ) { value, _ ->
                    returningPanelOffsetPx = value
                }
                returningPanelOffsetPx = 0f
            }
        }

        val dampedDragAnimation = remember(animationScope, reducedMotion, tabWidth, isLtr, safeTabsCount, view) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = latestSelectedTabIndex().coerceIn(0, safeTabsCount - 1).toFloat(),
                valueRange = 0f..(safeTabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = if (reducedMotion) 1f else 65f / 56f,
                reducedMotion = reducedMotion,
                onDragStarted = {},
                onDragStopped = {},
                onDragCancelled = {},
                onDrag = { _, _ -> },
                lockHorizontalAxis = true,
                preventSettleOvershoot = true,
                displayHz = { view.display?.refreshRate ?: 0f },
            )
        }

        // Only attach pressed highlight/shadow offscreen GraphicsLayers while pressProgress > 0f,
        // freeing 4 offscreen GPU buffers and shader passes during normal resting page scroll.
        val isLensElevated by remember(dampedDragAnimation) {
            derivedStateOf { dampedDragAnimation.pressProgress > 0.001f }
        }

        LaunchedEffect(dampedDragAnimation, safeTabsCount) {
            snapshotFlow { latestSelectedTabIndex().coerceIn(0, safeTabsCount - 1) }
                .collectLatest { index ->
                    if (pendingCommittedIndex == index) {
                        pendingCommittedIndex = null
                    }
                    if (isDragging) return@collectLatest
                    if (pendingCommittedIndex != null) {
                        // Host recomposition for the just-emitted tab selection is still in flight;
                        // never yank the settling lens backward to the stale index.
                        return@collectLatest
                    }
                    val target = index.toFloat()
                    if (dampedDragAnimation.targetValue != target) {
                        dampedDragAnimation.animateToValue(target)
                    }
                }
        }

        // Follow the same sampled position as the glyph row, including on pre-33
        // devices. A single cached spot avoids compiling a shader on first use.
        val highlightDrawModifier = Modifier.drawWithCache {
            val radius = size.minDimension.coerceAtLeast(1f) * 1.45f
            val spot = Brush.radialGradient(
                0f to Color.White.copy(alpha = .36f - darkProgress * .18f),
                .50f to Color.White.copy(alpha = .12f - darkProgress * .055f),
                1f to Color.White.copy(alpha = 0f),
                center = Offset.Zero, radius = radius,
            )
            onDrawBehind {
                val progress = dampedDragAnimation.pressProgress.coerceIn(0f, 1f)
                if (progress > 0f) {
                    val offset = paddingPx + (dampedDragAnimation.value + .5f) * tabWidth
                    val x = if (isLtr) offset else size.width - offset
                    translate(x.coerceIn(0f, size.width), size.height * .34f) {
                        drawCircle(spot, radius, Offset.Zero, alpha = progress)
                    }
                }
            }
        }

        // The backdrop clips the light to its own continuous capsule. Keep all
        // tint and reflection below the single, unfiltered icon and label row.
        val lensFinish = Modifier.drawWithCache {
            val outline = capsuleShape.createOutline(size, layoutDirection, this)
            val edge = Stroke(2.dp.toPx())
            val bright = lerp(Color.White, accentColor, .15f * darkProgress)
            val gloss = Brush.verticalGradient(
                0f to bright.copy(alpha = .54f - .39f * darkProgress),
                .34f to bright.copy(alpha = .05f),
                .78f to accentColor.copy(alpha = .04f),
                1f to accentColor.copy(alpha = .14f),
            )
            val rim = Brush.linearGradient(
                0f to bright.copy(alpha = .97f - .52f * darkProgress),
                .32f to bright.copy(alpha = .23f),
                .62f to accentColor.copy(alpha = .12f),
                1f to bright.copy(alpha = .80f - .53f * darkProgress),
            )
            onDrawBehind {
                drawOutline(outline, gloss)
                drawOutline(outline, rim, style = edge)
            }
        }

        val safeTopTouch = topTouchPadding.coerceAtLeast(0.dp)
        val safeBottomTouch = bottomTouchPadding.coerceAtLeast(0.dp)
        val gestureHeight = 64f.dp + safeTopTouch + safeBottomTouch

        // Stationary full-bar gesture host in Initial pass (with optional vertical touch apron for
        // the floating bottom dock so slightly high/low thumb contacts never fall into dead zones):
        // - Horizontal drags starting anywhere on the bar lock and drive DampedDragAnimation's
        //   zero-cancel persistent VSync loop with 0 per-move coroutine churn.
        // - Crisp subtle scrub ticks fire once per hysteretic tab crossing, and stationary 115ms
        //   dwells commit the hovered tab without spamming intermediate tabs during fast sweeps.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(gestureHeight)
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
                        val startSelected = (pendingCommittedIndex ?: latestSelectedTabIndex())
                            .coerceIn(0, safeTabsCount - 1)
                        pendingCommittedIndex = null
                        val origin = TabDragOrigin(
                            pointerX = downX,
                            startSelectedIndex = startSelected,
                            paddingStartPx = paddingPx,
                            contentWidthPx = contentWidthPx,
                            tabsCount = safeTabsCount,
                            isLtr = isLtr,
                        )
                        val startedOnSelected = origin.startedOnSelected
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, Offset(downX, 0f))

                        val scrubSession = TabScrubSession(
                            tabsCount = safeTabsCount,
                            startSelectedIndex = startSelected,
                        )
                        val dwellWakeChannel = Channel<Unit>(Channel.CONFLATED)
                        var dwellJob: Job? = null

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
                                        dwellJob?.cancel()
                                        dwellJob = null
                                        val releaseDx = (change.position.x - downX).takeIf { it.isFinite() } ?: totalDx
                                        val release = scrubSession.release(
                                            uptimeMillis = change.uptimeMillis,
                                            dragPosition = origin.positionAt(releaseDx),
                                            velocityPxPerSec = velocityTracker.calculateVelocity().x,
                                            totalDx = releaseDx,
                                            tabWidthPx = tabWidth,
                                            isLtr = isLtr,
                                            reducedMotion = reducedMotion,
                                        )
                                        val targetIndex = release.index
                                        val effectiveCommitted = (pendingCommittedIndex ?: latestSelectedTabIndex())
                                            .coerceIn(0, safeTabsCount - 1)
                                        if (targetIndex != effectiveCommitted) {
                                            pendingCommittedIndex = targetIndex
                                        }
                                        dampedDragAnimation.settleToValue(
                                            value = targetIndex.toFloat(),
                                            initialVelocity = release.velocityTabsPerSec,
                                        )
                                        isDragging = false
                                        if (pressedVisual) {
                                            dampedDragAnimation.release()
                                            pressedVisual = false
                                        }
                                        animatePanelOffsetToZero()
                                        if (targetIndex != effectiveCommitted) {
                                            latestOnTabSelected(targetIndex)
                                        }
                                        val verifyExpected = pendingCommittedIndex
                                        if (verifyExpected != null) {
                                            animationScope.launch {
                                                // Wait two Compose frame boundaries so Recomposer has
                                                // applied state.current before checking for host rejection.
                                                withFrameNanos { }
                                                withFrameNanos { }
                                                if (!isDragging && pendingCommittedIndex == verifyExpected) {
                                                    pendingCommittedIndex = null
                                                    val actual = latestSelectedTabIndex()
                                                        .coerceIn(0, safeTabsCount - 1)
                                                    if (actual != verifyExpected &&
                                                        dampedDragAnimation.targetValue != actual.toFloat()
                                                    ) {
                                                        dampedDragAnimation.settleToValue(actual.toFloat())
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
                                            finalChange.position.x in -touchSlop..(size.width.toFloat() + touchSlop) &&
                                            finalChange.position.y in -touchSlop..(size.height.toFloat() + touchSlop)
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
                                            val dragPos = origin.positionAt(totalDx)
                                            dampedDragAnimation.beginDrag(
                                                initialDragValue = dragPos,
                                                immediateLock = origin.canTrackImmediately(dampedDragAnimation.value),
                                            )
                                            if (!reducedMotion) {
                                                rawPanelOffsetPx = totalDx
                                            }
                                            if (scrubSession.onDragLocked(dragPos, change.uptimeMillis)) {
                                                performTabScrubHapticTick(view, latestHapticStrength, reducedMotion)
                                            }
                                            if (latestEnableDwellCommit) {
                                                dwellJob = animationScope.launch {
                                                    while (isActive && isDragging) {
                                                        val remaining = scrubSession.remainingMillisUntilDwellCommit(
                                                            SystemClock.uptimeMillis(),
                                                        )
                                                        if (remaining == Long.MAX_VALUE) {
                                                            dwellWakeChannel.receive()
                                                        } else if (remaining > 0L) {
                                                            delay(remaining)
                                                        } else {
                                                            val commitIdx = scrubSession.pollDwellCommit(
                                                                SystemClock.uptimeMillis(),
                                                            )
                                                            if (commitIdx >= 0 && isDragging) {
                                                                pendingCommittedIndex = commitIdx
                                                                latestOnTabSelected(commitIdx)
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        DragLockDecision.PENDING -> Unit
                                    }
                                } else {
                                    change.consume()
                                    val dragPos = origin.positionAt(totalDx)
                                    dampedDragAnimation.updateValue(dragPos)
                                    if (!reducedMotion) {
                                        rawPanelOffsetPx = totalDx
                                    }
                                    if (scrubSession.onDragMoved(dragPos, change.uptimeMillis)) {
                                        performTabScrubHapticTick(view, latestHapticStrength, reducedMotion)
                                    }
                                    if (dwellJob != null) {
                                        dwellWakeChannel.trySend(Unit)
                                    }
                                }
                            }
                        } finally {
                            dwellJob?.cancel()
                            dwellJob = null
                            if (!finished) {
                                isDragging = false
                                pendingCommittedIndex = null
                                if (lockedHorizontal) {
                                    val actual = latestSelectedTabIndex()
                                        .coerceIn(0, safeTabsCount - 1)
                                        .toFloat()
                                    dampedDragAnimation.settleToValue(actual)
                                    animatePanelOffsetToZero()
                                }
                                if (pressedVisual) {
                                    dampedDragAnimation.release()
                                }
                            }
                        }
                    }
                },
            contentAlignment = Alignment.TopStart,
        ) {
            Box(
                modifier = Modifier
                    .padding(top = safeTopTouch, bottom = safeBottomTouch)
                    .fillMaxWidth()
                    .height(64f.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                // Refract the material below the text. One foreground row owns all labels,
                // semantics and hit targets, even while the lens straddles two tabs.
                Box(
                    Modifier
                        .graphicsLayer {
                            translationX = panelOffset
                        }
                        .drawBackdrop(
                            backdrop = backdrop,
                            shape = { capsuleShape },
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
                )
                Box(
                    Modifier
                        .padding(horizontal = 4f.dp)
                        .graphicsLayer {
                            translationX =
                                if (isLtr) dampedDragAnimation.value * tabWidth + panelOffset
                                else -dampedDragAnimation.value * tabWidth + panelOffset
                        }
                        .drawBackdrop(
                            backdrop = backdrop,
                            shape = { capsuleShape },
                            effects = {
                                val progress = dampedDragAnimation.pressProgress
                                if (progress > 0f) {
                                    lens(
                                        7f.dp.toPx() * progress,
                                        6f.dp.toPx() * progress,
                                        chromaticAberration = false
                                    )
                                }
                            },
                            highlight = if (isLensElevated) {
                                {
                                    val progress = dampedDragAnimation.pressProgress
                                    Highlight.Default.copy(alpha = progress)
                                }
                            } else {
                                null
                            },
                            shadow = if (isLensElevated) {
                                {
                                    val progress = dampedDragAnimation.pressProgress
                                    Shadow(alpha = progress)
                                }
                            } else {
                                null
                            },
                            innerShadow = if (isLensElevated) {
                                {
                                    val progress = dampedDragAnimation.pressProgress
                                    InnerShadow(
                                        radius = 8f.dp * progress,
                                        alpha = progress
                                    )
                                }
                            } else {
                                null
                            },
                            layerBlock = {
                                val stretch = if (reducedMotion) 1f else TabDragMath.lensStretch(dampedDragAnimation.velocity)
                                scaleX = dampedDragAnimation.scaleX * stretch
                                scaleY = dampedDragAnimation.scaleY / stretch
                            },
                            onDrawSurface = {
                                val progress = dampedDragAnimation.pressProgress.coerceIn(0f, 1f)
                                drawRect(accentColor.copy(alpha = .14f + .048f * progress))
                            }
                        )
                        .then(lensFinish)
                        .height(56f.dp)
                        .fillMaxWidth(1f / safeTabsCount)
                )
                val position = remember(dampedDragAnimation) { { dampedDragAnimation.value } }
                CompositionLocalProvider(
                    LocalTabIndicatorPosition provides position,
                    LocalAccentLens provides dampedDragAnimation,
                ) {
                    Row(
                        Modifier.height(64.dp).fillMaxWidth().padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        content = content,
                    )
                }
            }
        }
    }
}
