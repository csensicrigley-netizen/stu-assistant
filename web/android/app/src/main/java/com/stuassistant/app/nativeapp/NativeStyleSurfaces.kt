package com.stuassistant.app.nativeapp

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
import androidx.compose.runtime.snapshotFlow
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
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastFirstOrNull
import com.kyant.backdrop.Backdrop
import com.kyant.shapes.RoundedRectangle
import com.kyant.shapes.RoundedRectangularShape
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
import com.stuassistant.app.glass.awaitFrame
import com.stuassistant.app.glass.liquidGlassThemeProgress
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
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
            content = content,
        )
        return
    }
    val c = LocalNativeColors.current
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
    // Match LiquidBottomTabs' 64.dp geometry so toggling glass <-> modern never shifts layout height.
    val outerHeight = 64.dp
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

    val indicatorAnim = remember(count) { Animatable(selected.toFloat()) }
    val dragLiftAnim = remember(count) { Animatable(0f) }
    var indicatorTarget by remember(count) { mutableFloatStateOf(selected.toFloat()) }
    var isDragging by remember(count) { mutableStateOf(false) }
    var dragStartedOnSelected by remember(count) { mutableStateOf(true) }
    var dragTarget by remember(count) { mutableFloatStateOf(selected.toFloat()) }
    var dragPreviewIndex by remember(count) { mutableStateOf<Int?>(null) }
    var indicatorJob by remember(count) { mutableStateOf<Job?>(null) }
    var liftJob by remember(count) { mutableStateOf<Job?>(null) }

    LaunchedEffect(count, selected, reduced) {
        if (!isDragging) {
            val target = selected.toFloat()
            if (indicatorTarget != target || (!indicatorAnim.isRunning && abs(indicatorAnim.value - target) > 0.001f)) {
                indicatorTarget = target
                indicatorJob?.cancel()
                indicatorJob = animationScope.launch {
                    if (reduced) {
                        indicatorAnim.snapTo(target)
                    } else {
                        indicatorAnim.animateTo(target, NativeMotion.select(0.001f))
                    }
                }
            }
        }
    }

    LaunchedEffect(count, isDragging, reduced) {
        if (!isDragging) return@LaunchedEffect
        val catchUpSpec = spring<Float>(dampingRatio = 1f, stiffness = 1200f, visibilityThreshold = 0.001f)
        snapshotFlow { dragTarget }
            .collectLatest { pos ->
                indicatorTarget = pos
                indicatorJob?.cancel()
                if (reduced || dragStartedOnSelected || abs(indicatorAnim.value - pos) < 0.03f) {
                    indicatorAnim.snapTo(pos)
                } else {
                    indicatorAnim.animateTo(pos, catchUpSpec)
                }
            }
    }

    BoxWithConstraints(
        modifier = modifier
            .height(outerHeight)
            .shadow(
                elevation = if (compact) 0.dp else (8f + 4f * darkProgress).dp,
                shape = shape,
                ambientColor = Color.Black.copy(alpha = 0.08f),
                spotColor = Color.Black.copy(alpha = 0.14f),
            )
            .clip(shape)
            .background(fill, shape)
            .border(0.75.dp, stroke, shape),
        contentAlignment = Alignment.CenterStart,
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
                        val startSelected = latestSelected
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
                                        val target = TabDragMath.resolveDragTargetIndex(
                                            dragPosition = dragPos,
                                            velocityPxPerSec = velocityX,
                                            totalDx = totalDx,
                                            tabWidthPx = tabWidthPx,
                                            tabsCount = count,
                                            isLtr = isLtr,
                                        )
                                        val targetFloat = target.toFloat()
                                        indicatorTarget = targetFloat
                                        isDragging = false
                                        dragPreviewIndex = null
                                        indicatorJob?.cancel()
                                        indicatorJob = animationScope.launch {
                                            if (reduced) {
                                                indicatorAnim.snapTo(targetFloat)
                                            } else {
                                                indicatorAnim.animateTo(targetFloat, NativeMotion.select(0.001f))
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
                                        if (target != latestSelected) {
                                            latestOnTabSelected(target)
                                            animationScope.launch {
                                                awaitFrame()
                                                if (!isDragging) {
                                                    val actual = latestSelected.toFloat()
                                                    if (indicatorTarget != actual) {
                                                        indicatorTarget = actual
                                                        indicatorJob?.cancel()
                                                        indicatorJob = animationScope.launch {
                                                            if (reduced) {
                                                                indicatorAnim.snapTo(actual)
                                                            } else {
                                                                indicatorAnim.animateTo(
                                                                    actual,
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
                                            dragStartedOnSelected = startedOnSelected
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
                                            dragTarget = dragPos
                                            dragPreviewIndex = dragPos.roundToInt().coerceIn(0, count - 1)
                                            isDragging = true
                                            change.consume()
                                            if (!reduced) {
                                                liftJob?.cancel()
                                                liftJob = animationScope.launch {
                                                    dragLiftAnim.animateTo(1f, NativeMotion.press(0.001f))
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
                                    dragTarget = dragPos
                                    val preview = dragPos.roundToInt().coerceIn(0, count - 1)
                                    if (dragPreviewIndex != preview) {
                                        dragPreviewIndex = preview
                                    }
                                }
                            }
                        } finally {
                            if (!finished) {
                                isDragging = false
                                dragPreviewIndex = null
                                if (lockedHorizontal) {
                                    val actual = latestSelected.toFloat()
                                    indicatorTarget = actual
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
                }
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
