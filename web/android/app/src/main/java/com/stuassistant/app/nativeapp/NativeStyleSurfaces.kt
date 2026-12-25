package com.stuassistant.app.nativeapp

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastFirstOrNull
import com.kyant.backdrop.Backdrop
import com.kyant.shapes.RoundedRectangle
import com.kyant.shapes.RoundedRectangularShape
import com.stuassistant.app.glass.ContinuousDragKernel
import com.stuassistant.app.glass.DragLockDecision
import com.stuassistant.app.glass.LiquidBottomTabs
import com.stuassistant.app.glass.LiquidDialogSurface
import com.stuassistant.app.glass.LiquidSlider
import com.stuassistant.app.glass.LocalLiquidGlassAccentColor
import com.stuassistant.app.glass.LocalLiquidGlassDarkTheme
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import com.stuassistant.app.glass.LocalLiquidGlassThemeProgress
import com.stuassistant.app.glass.SliderDragValue
import com.stuassistant.app.glass.TabDragMath
import com.stuassistant.app.glass.TabScrubSession
import com.stuassistant.app.glass.liquidGlassThemeProgress
import com.stuassistant.app.glass.performTabScrubHapticTick
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Live tab index hovered by the user's finger while dragging Modern tabs; null at rest. */
internal val LocalNativeTabDragPreviewIndex = compositionLocalOf<Int?> { null }

internal fun isModernStyle(style: String = NATIVE_DEFAULT_STYLE): Boolean =
    style == "modern"

@Composable
internal fun NativeStyledTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    modifier: Modifier = Modifier,
    isLightTheme: Boolean = !(LocalLiquidGlassDarkTheme.current ?: isSystemInDarkTheme()),
    accentColor: Color = LocalLiquidGlassAccentColor.current ?: LocalNativeColors.current.brand,
    containerColor: Color = Color.Unspecified,
    compact: Boolean = false,
    hapticStrength: Int = LocalNativeStrength.current,
    topTouchPadding: Dp = 0.dp,
    bottomTouchPadding: Dp = 0.dp,
    content: @Composable RowScope.() -> Unit,
) {
    if (!isModernStyle(LocalNativeStyle.current)) {
        LiquidBottomTabs(
            selectedTabIndex = selectedTabIndex,
            onTabSelected = onTabSelected,
            backdrop = backdrop,
            tabsCount = tabsCount,
            modifier = modifier,
            yieldToVerticalScroll = compact,
            hapticStrength = hapticStrength,
            enableDwellCommit = !compact,
            topTouchPadding = topTouchPadding,
            bottomTouchPadding = bottomTouchPadding,
            content = content,
        )
        return
    }
    val c = LocalNativeColors.current
    val view = LocalView.current
    val density = LocalDensity.current
    val reduced = LocalLiquidGlassReducedMotion.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val animationScope = rememberCoroutineScope()
    val sharedProgress = LocalLiquidGlassThemeProgress.current
    val darkProgress = if (sharedProgress != null && LocalLiquidGlassDarkTheme.current == !isLightTheme) {
        sharedProgress
    } else if (isLightTheme) {
        0f
    } else {
        1f
    }
    val count = tabsCount.coerceAtLeast(1)
    val selected = selectedTabIndex().coerceIn(0, count - 1)
    val latestSelected by rememberUpdatedState(selected)
    val latestOnTabSelected by rememberUpdatedState(onTabSelected)
    val latestHapticStrength by rememberUpdatedState(hapticStrength)
    // Match LiquidBottomTabs' 64.dp geometry so toggling glass <-> modern never shifts layout height.
    val outerHeight = 64.dp
    val safeTopTouch = topTouchPadding.coerceAtLeast(0.dp)
    val safeBottomTouch = bottomTouchPadding.coerceAtLeast(0.dp)
    val gestureHeight = outerHeight + safeTopTouch + safeBottomTouch
    val outerRadius = 32.dp
    val innerRadius = 28.dp
    val shape = RoundedCornerShape(outerRadius)
    val fill = if (containerColor != Color.Unspecified) {
        containerColor
    } else {
        c.surface
    }
    val stroke = c.border.copy(alpha = 0.65f + 0.20f * darkProgress)
    val indicatorColor by animateColorAsState(
        targetValue = accentColor.copy(alpha = 0.14f + 0.10f * darkProgress),
        animationSpec = if (reduced) snap() else NativeMotion.select(),
        label = "modern_tab_indicator_color",
    )

    val indicatorAnim = remember(count) { Animatable(selected.toFloat(), 0.001f) }
    val dragLiftAnim = remember(count) { Animatable(0f, 0.001f) }
    val dragKernel = remember(count) {
        ContinuousDragKernel(
            valueRange = 0f..(count - 1).toFloat(),
            visibilityThreshold = 0.001f,
        ).apply {
            syncExternalValue(selected.toFloat(), 0f)
        }
    }
    val dragWakeChannel = remember(count) { Channel<Unit>(Channel.CONFLATED) }
    val releaseSettleSpec = remember {
        spring<Float>(dampingRatio = 1.0f, stiffness = 820f, visibilityThreshold = 0.001f)
    }
    val maxReleaseVel = remember(count) { maxOf((count - 1) * 8f, 12f) }

    var indicatorTarget by remember(count) { mutableFloatStateOf(selected.toFloat()) }
    var isDragging by remember(count) { mutableStateOf(false) }
    var pendingCommittedIndex by remember(count) { mutableStateOf<Int?>(null) }
    var dragPreviewIndex by remember(count) { mutableStateOf<Int?>(null) }
    var indicatorJob by remember(count) { mutableStateOf<Job?>(null) }
    var liftJob by remember(count) { mutableStateOf<Job?>(null) }

    LaunchedEffect(count, selected, reduced) {
        if (pendingCommittedIndex == selected) {
            pendingCommittedIndex = null
        }
        if (isDragging) return@LaunchedEffect
        if (pendingCommittedIndex != null) {
            // Host recomposition for our just-emitted selection is still in flight;
            // never yank the settling indicator back to the stale index.
            return@LaunchedEffect
        }
        val target = selected.toFloat()
        // Never cancel an already-running release settle targeting this same destination tab.
        if (indicatorTarget == target &&
            (indicatorJob?.isActive == true || abs(indicatorAnim.value - target) <= 0.001f)
        ) {
            return@LaunchedEffect
        }
        indicatorTarget = target
        dragKernel.syncExternalValue(target, 0f)
        indicatorJob?.cancel()
        indicatorJob = animationScope.launch {
            if (reduced) {
                indicatorAnim.snapTo(target)
            } else {
                indicatorAnim.animateTo(target, NativeMotion.select(0.001f))
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier.height(gestureHeight),
        contentAlignment = Alignment.TopStart,
    ) {
        val paddingPx = with(density) { 4.dp.toPx() }
        val maxWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val contentWidthPx = (maxWidthPx - paddingPx * 2f).coerceAtLeast(1f)
        val tabWidthPx = (contentWidthPx / count).coerceAtLeast(1f)
        val dir = if (isLtr) 1f else -1f

        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(count, isLtr, compact, contentWidthPx, paddingPx, reduced) {
                    if (count <= 1) return@pointerInput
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
                        val startSelected = (pendingCommittedIndex ?: latestSelected)
                            .coerceIn(0, count - 1)
                        pendingCommittedIndex = null
                        val downTab = TabDragMath.tabIndexForX(
                            pointerX = downX,
                            paddingStartPx = paddingPx,
                            contentWidthPx = contentWidthPx,
                            tabsCount = count,
                            isLtr = isLtr,
                        )
                        val startedOnSelected = downTab == startSelected
                        var dragPos = startSelected.toFloat()
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, Offset(downX, 0f))

                        val scrubSession = TabScrubSession(
                            tabsCount = count,
                            startSelectedIndex = startSelected,
                        )
                        val dwellWakeChannel = Channel<Unit>(Channel.CONFLATED)
                        var dwellJob: Job? = null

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
                                        val velocityX = velocityTracker.calculateVelocity().x
                                        val target = TabDragMath.resolveDragTargetIndex(
                                            dragPosition = dragPos,
                                            velocityPxPerSec = velocityX,
                                            totalDx = totalDx,
                                            tabWidthPx = tabWidthPx,
                                            tabsCount = count,
                                            isLtr = isLtr,
                                        )
                                        val pointerVelTabs = TabDragMath.logicalVelocityTabsPerSec(
                                            velocityPxPerSec = velocityX,
                                            tabWidthPx = tabWidthPx,
                                            isLtr = isLtr,
                                        )
                                        val handoffVel = if (reduced) {
                                            0f
                                        } else if (pointerVelTabs.isFinite() && abs(pointerVelTabs) > 0.05f) {
                                            pointerVelTabs.coerceIn(-maxReleaseVel, maxReleaseVel)
                                        } else {
                                            dragKernel.valueVelocityPerSec.coerceIn(-maxReleaseVel, maxReleaseVel)
                                        }
                                        val targetFloat = target.toFloat()
                                        val effectiveCommitted = (pendingCommittedIndex ?: latestSelected)
                                            .coerceIn(0, count - 1)
                                        if (target != effectiveCommitted) {
                                            pendingCommittedIndex = target
                                        }
                                        indicatorTarget = targetFloat
                                        isDragging = false
                                        dragPreviewIndex = null
                                        indicatorJob?.cancel()
                                        dragKernel.syncExternalValue(targetFloat, 0f)
                                        indicatorJob = animationScope.launch {
                                            if (reduced) {
                                                indicatorAnim.snapTo(targetFloat)
                                            } else {
                                                indicatorAnim.animateTo(
                                                    targetValue = targetFloat,
                                                    animationSpec = releaseSettleSpec,
                                                    initialVelocity = handoffVel,
                                                )
                                            }
                                        }
                                        liftJob?.cancel()
                                        liftJob = animationScope.launch {
                                            if (reduced) {
                                                dragLiftAnim.snapTo(0f)
                                            } else {
                                                dragLiftAnim.animateTo(0f, NativeMotion.release(0.001f))
                                            }
                                        }
                                        if (target != effectiveCommitted) {
                                            latestOnTabSelected(target)
                                        }
                                        val verifyExpected = pendingCommittedIndex
                                        if (verifyExpected != null) {
                                            animationScope.launch {
                                                withFrameNanos { }
                                                withFrameNanos { }
                                                if (!isDragging && pendingCommittedIndex == verifyExpected) {
                                                    pendingCommittedIndex = null
                                                    val actual = latestSelected.coerceIn(0, count - 1)
                                                    val actualFloat = actual.toFloat()
                                                    if (actual != verifyExpected && indicatorTarget != actualFloat) {
                                                        indicatorTarget = actualFloat
                                                        dragKernel.syncExternalValue(actualFloat, 0f)
                                                        indicatorJob?.cancel()
                                                        indicatorJob = animationScope.launch {
                                                            if (reduced) {
                                                                indicatorAnim.snapTo(actualFloat)
                                                            } else {
                                                                indicatorAnim.animateTo(
                                                                    actualFloat,
                                                                    NativeMotion.select(0.001f),
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        finished = true
                                    } else {
                                        val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                                        val finalChange = finalEvent.changes.fastFirstOrNull { it.id == pointerId }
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
                                                tabsCount = count,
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
                                            yieldToVerticalScroll = compact,
                                            startedOnSelected = startedOnSelected,
                                        )
                                    ) {
                                        DragLockDecision.ABORT_VERTICAL -> {
                                            abortedVertical = true
                                            break
                                        }
                                        DragLockDecision.LOCK_HORIZONTAL -> {
                                            lockedHorizontal = true
                                            dragPos = TabDragMath.dragPositionForTabBar(
                                                startedOnSelected = startedOnSelected,
                                                startSelectedIndex = startSelected,
                                                totalDx = totalDx,
                                                pointerX = change.position.x,
                                                paddingStartPx = paddingPx,
                                                contentWidthPx = contentWidthPx,
                                                tabsCount = count,
                                                isLtr = isLtr,
                                            )
                                            indicatorJob?.cancel()
                                            dragKernel.beginDrag(
                                                currentAnimatedValue = indicatorAnim.value,
                                                initialTarget = dragPos,
                                                immediateLock = startedOnSelected,
                                                currentAnimatedVelocity = indicatorAnim.velocity,
                                            )
                                            indicatorTarget = dragPos
                                            dragPreviewIndex = dragPos.roundToInt().coerceIn(0, count - 1)
                                            isDragging = true
                                            change.consume()

                                            // Single persistent zero-cancel VSync drag loop for the entire gesture
                                            indicatorJob = animationScope.launch {
                                                var prevFrameNanos = 0L
                                                while (isActive && isDragging) {
                                                    if (reduced) {
                                                        while (dragWakeChannel.tryReceive().isSuccess) { }
                                                        val t = dragKernel.targetValue
                                                        dragKernel.syncExternalValue(t, 0f)
                                                        if (indicatorAnim.value != t) {
                                                            indicatorAnim.snapTo(t)
                                                            continue
                                                        }
                                                        dragWakeChannel.receive()
                                                        prevFrameNanos = 0L
                                                        continue
                                                    }
                                                    while (dragWakeChannel.tryReceive().isSuccess) { }
                                                    if (dragKernel.isAtRest() && indicatorAnim.value == dragKernel.targetValue) {
                                                        dragWakeChannel.receive()
                                                        prevFrameNanos = 0L
                                                        continue
                                                    }
                                                    var nextVal = indicatorAnim.value
                                                    withFrameNanos { frameNanos ->
                                                        val dt = if (prevFrameNanos == 0L) {
                                                            1f / 120f
                                                        } else {
                                                            (frameNanos - prevFrameNanos) * 1e-9f
                                                        }
                                                        prevFrameNanos = frameNanos
                                                        nextVal = dragKernel.stepFrame(dt, reducedMotion = false)
                                                    }
                                                    if (!isDragging) break
                                                    if (indicatorAnim.value != nextVal) {
                                                        indicatorAnim.snapTo(nextVal)
                                                    }
                                                }
                                            }
                                            dragWakeChannel.trySend(Unit)

                                            if (!reduced) {
                                                liftJob?.cancel()
                                                liftJob = animationScope.launch {
                                                    dragLiftAnim.animateTo(1f, NativeMotion.press(0.001f))
                                                }
                                            }
                                            if (scrubSession.onDragLocked(dragPos, change.uptimeMillis)) {
                                                performTabScrubHapticTick(view, latestHapticStrength, reduced)
                                            }
                                            if (!compact) {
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
                                    dragPos = TabDragMath.dragPositionForTabBar(
                                        startedOnSelected = startedOnSelected,
                                        startSelectedIndex = startSelected,
                                        totalDx = totalDx,
                                        pointerX = change.position.x,
                                        paddingStartPx = paddingPx,
                                        contentWidthPx = contentWidthPx,
                                        tabsCount = count,
                                        isLtr = isLtr,
                                    )
                                    indicatorTarget = dragPos
                                    dragKernel.updateTarget(dragPos)
                                    dragWakeChannel.trySend(Unit)
                                    val preview = dragPos.roundToInt().coerceIn(0, count - 1)
                                    if (dragPreviewIndex != preview) {
                                        dragPreviewIndex = preview
                                    }
                                    if (scrubSession.onDragMoved(dragPos, change.uptimeMillis)) {
                                        performTabScrubHapticTick(view, latestHapticStrength, reduced)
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
                                dragPreviewIndex = null
                                if (lockedHorizontal) {
                                    val actual = latestSelected.toFloat()
                                    indicatorTarget = actual
                                    dragKernel.syncExternalValue(actual, 0f)
                                    indicatorJob?.cancel()
                                    indicatorJob = animationScope.launch {
                                        if (reduced) {
                                            indicatorAnim.snapTo(actual)
                                        } else {
                                            indicatorAnim.animateTo(actual, NativeMotion.select(0.001f))
                                        }
                                    }
                                }
                                liftJob?.cancel()
                                liftJob = animationScope.launch {
                                    if (reduced) {
                                        dragLiftAnim.snapTo(0f)
                                    } else {
                                        dragLiftAnim.animateTo(0f, NativeMotion.release(0.001f))
                                    }
                                }
                            }
                        }
                    }
                },
        ) {
            Box(
                Modifier
                    .padding(top = safeTopTouch, bottom = safeBottomTouch)
                    .fillMaxWidth()
                    .height(outerHeight)
                    .shadow(
                        elevation = if (compact) 0.dp else (8f + 4f * darkProgress).dp,
                        shape = shape,
                        ambientColor = Color.Black.copy(alpha = 0.08f),
                        spotColor = Color.Black.copy(alpha = 0.14f),
                    )
                    .clip(shape)
                    .background(fill, shape)
                    .border(0.75.dp, stroke, shape)
                    .padding(4.dp),
            ) {
                val indicatorShape = RoundedCornerShape(innerRadius)
                Box(
                    Modifier
                        .fillMaxWidth(1f / count)
                        .fillMaxHeight()
                        .graphicsLayer {
                            translationX = indicatorAnim.value * tabWidthPx * dir
                            val lift = if (reduced) 0f else dragLiftAnim.value
                            scaleX = 1f + 0.03f * lift
                            scaleY = 1f + 0.045f * lift
                        }
                        .clip(indicatorShape)
                        .background(indicatorColor, indicatorShape)
                        .border(0.75.dp, accentColor.copy(alpha = 0.28f), indicatorShape),
                )
                CompositionLocalProvider(LocalNativeTabDragPreviewIndex provides dragPreviewIndex) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .selectableGroup(),
                        verticalAlignment = Alignment.CenterVertically,
                        content = content,
                    )
                }
            }
        }
    }
}

@Composable
internal fun RowScope.NativeStyledTab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale = rememberPressScale(pressed, NativeMotion.PressRow)
    Column(
        modifier = modifier
            .nativeScale(scale)
            .clip(RoundedCornerShape(28.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .fillMaxHeight()
            .weight(1f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        content = content,
    )
}

@Composable
internal fun NativeStyledDialogSurface(
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    shape: RoundedRectangularShape = RoundedRectangle(48.dp),
    frosted: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!isModernStyle(LocalNativeStyle.current)) {
        LiquidDialogSurface(
            backdrop = backdrop,
            modifier = modifier,
            shape = shape,
            frosted = frosted,
            content = content,
        )
        return
    }
    val c = LocalNativeColors.current
    val darkProgress = liquidGlassThemeProgress()
    val stroke = c.border.copy(alpha = 0.72f + 0.16f * darkProgress)
    Column(
        modifier = modifier
            .shadow(
                elevation = (14f + 6f * darkProgress).dp,
                shape = shape,
                ambientColor = Color.Black.copy(alpha = 0.14f),
                spotColor = Color.Black.copy(alpha = 0.22f),
            )
            .clip(shape)
            .background(c.surface, shape)
            .border(0.75.dp, stroke, shape),
        content = content,
    )
}

@Composable
internal fun NativeStyledSlider(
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
    if (!isModernStyle(LocalNativeStyle.current)) {
        LiquidSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            visibilityThreshold = visibilityThreshold,
            backdrop = backdrop,
            modifier = modifier,
            enabled = enabled,
            onValueChangeFinished = onValueChangeFinished,
            onValueChangeCancelled = onValueChangeCancelled,
        )
        return
    }
    val c = LocalNativeColors.current
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val reduced = LocalLiquidGlassReducedMotion.current
    val darkProgress = liquidGlassThemeProgress()
    val accentColor = LocalLiquidGlassAccentColor.current ?: c.brand
    val latestValue by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val currentOnValueChangeCancelled by rememberUpdatedState(onValueChangeCancelled)
    val min = valueRange.start
    val max = valueRange.endInclusive
    val span = (max - min).takeIf { it > 0f } ?: 1f
    val clamped = latestValue().coerceIn(min, max)
    val fraction = ((clamped - min) / span).coerceIn(0f, 1f)
    var widthPx by remember { mutableFloatStateOf(1f) }
    var isDragging by remember(enabled, min, max, isLtr) { mutableStateOf(false) }
    val dragInput = remember(min, max) { SliderDragValue(valueRange) }
    val animatedFraction by animateFloatAsState(
        targetValue = fraction,
        animationSpec = if (reduced || isDragging) snap() else NativeMotion.select(0.001f),
        label = "modern_slider_fraction",
    )
    val thumbRadiusPx = with(density) { 11.dp.toPx() }
    val thumbGrabHalfPx = max(thumbRadiusPx * 2f, with(density) { 24.dp.toPx() })
    val trackBg = lerp(c.ink.copy(alpha = 0.12f), Color.White.copy(alpha = 0.14f), darkProgress)
    val thumbStroke = accentColor.copy(alpha = 0.45f)

    fun usableBounds(): Pair<Float, Float> {
        val left = thumbRadiusPx
        val right = (widthPx - thumbRadiusPx).coerceAtLeast(left + 1f)
        return left to (right - left).coerceAtLeast(1f)
    }

    fun valueForPositionX(x: Float): Float {
        if (!x.isFinite()) return latestValue().coerceIn(min, max)
        val (left, usable) = usableBounds()
        val rawRatio = ((x - left) / usable).coerceIn(0f, 1f)
        val ratio = if (isLtr) rawRatio else 1f - rawRatio
        return (min + ratio * span).coerceIn(min, max)
    }

    fun isOnThumb(x: Float): Boolean {
        val (left, usable) = usableBounds()
        val currentFraction = ((latestValue().coerceIn(min, max) - min) / span).coerceIn(0f, 1f)
        val thumbCenterX = if (isLtr) left + usable * currentFraction else left + usable * (1f - currentFraction)
        return abs(x - thumbCenterX) <= thumbGrabHalfPx
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(clamped, valueRange, 0)
                if (!enabled) {
                    disabled()
                } else {
                    setProgress { target ->
                        currentOnValueChange(target.coerceIn(min, max))
                        currentOnValueChangeFinished()
                        true
                    }
                }
            }
            .pointerInput(enabled, min, max, isLtr, thumbRadiusPx, widthPx) {
                if (!enabled) return@pointerInput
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
                    var didDrag = false
                    var emittedDraft = false
                    var finished = false

                    if (startedOnThumb) {
                        dragInput.start(latestValue())
                        isDragging = true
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
                                        currentOnValueChange(dragInput.value)
                                        currentOnValueChangeFinished()
                                    }
                                } else {
                                    val targetValue = valueForPositionX(change.position.x)
                                    currentOnValueChange(targetValue)
                                    currentOnValueChangeFinished()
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
                            val usablePx = usableBounds().second.roundToInt().coerceAtLeast(1)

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
                                        lastAppliedX = change.position.x
                                        isDragging = true
                                        didDrag = true
                                        emittedDraft = true
                                        currentOnValueChange(dragInput.value)
                                    } else {
                                        val stepX = change.position.x - lastAppliedX
                                        if (stepX != 0f) {
                                            lastAppliedX = change.position.x
                                            didDrag = true
                                            emittedDraft = true
                                            currentOnValueChange(dragInput.dragBy(stepX, usablePx, isLtr))
                                        }
                                    }
                                } else if (startedOnThumb && absX >= absY) {
                                    val stepX = change.position.x - lastAppliedX
                                    if (stepX != 0f) {
                                        lastAppliedX = change.position.x
                                        didDrag = true
                                        emittedDraft = true
                                        currentOnValueChange(dragInput.dragBy(stepX, usablePx, isLtr))
                                    }
                                }
                            } else {
                                change.consume()
                                val stepX = change.position.x - lastAppliedX
                                if (stepX != 0f) {
                                    lastAppliedX = change.position.x
                                    didDrag = true
                                    emittedDraft = true
                                    currentOnValueChange(dragInput.dragBy(stepX, usablePx, isLtr))
                                }
                            }
                        }
                    } finally {
                        if (!finished) {
                            if (isDragging || emittedDraft) {
                                isDragging = false
                                currentOnValueChangeCancelled()
                            }
                        } else {
                            isDragging = false
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp),
        ) {
            val trackHeight = 6.dp.toPx()
            val thumbRadius = 11.dp.toPx()
            val left = thumbRadius
            val right = (size.width - thumbRadius).coerceAtLeast(left + 1f)
            val usable = right - left
            val centerY = size.height / 2f
            val activeX = if (isLtr) left + usable * animatedFraction else right - usable * animatedFraction

            drawRoundRect(
                color = trackBg,
                topLeft = Offset(left, centerY - trackHeight / 2f),
                size = Size(usable, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
            )
            val activeStart = if (isLtr) left else activeX
            val activeWidth = if (isLtr) activeX - left else right - activeX
            if (activeWidth > 0.5f) {
                drawRoundRect(
                    color = accentColor,
                    topLeft = Offset(activeStart, centerY - trackHeight / 2f),
                    size = Size(activeWidth, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
                )
            }
            drawCircle(
                color = Color.Black.copy(alpha = 0.14f),
                radius = thumbRadius + 1.dp.toPx(),
                center = Offset(activeX, centerY + 1.dp.toPx()),
            )
            drawCircle(
                color = Color.White,
                radius = thumbRadius,
                center = Offset(activeX, centerY),
            )
            drawCircle(
                color = thumbStroke,
                radius = thumbRadius - 1.dp.toPx(),
                center = Offset(activeX, centerY),
                style = Stroke(width = 2.dp.toPx()),
            )
        }
    }
}
