/*
 * Source: Kyant0/AndroidLiquidGlass, licensed under Apache-2.0.
 * Upstream: https://github.com/Kyant0/AndroidLiquidGlass/blob/65ab177e90e5c1d8c62e70cf7755841982da65f6/app/src/commonMain/kotlin/com/kyant/backdrop/catalog/utils/DragGestureInspector.kt
 * Commit: 65ab177e90e5c1d8c62e70cf7755841982da65f6
 * Local adaptations are recorded in UPSTREAM.md; original material/physics remain upstream.
 */
package com.stuassistant.app.glass

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.util.fastFirstOrNull
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class DragLockDecision {
    PENDING,
    LOCK_HORIZONTAL,
    ABORT_VERTICAL,
}

/**
 * Pure gesture geometry and velocity-snap math shared by Liquid Glass and Modern tab bars.
 * Kept Android-runtime-free so it can be unit-tested exhaustively on JVM.
 */
internal object TabDragMath {
    const val FLICK_VELOCITY_TABS_PER_SEC: Float = 2.0f
    const val VELOCITY_PROJECTION_SECONDS: Float = 0.085f

    fun evaluateHorizontalLock(
        totalDx: Float,
        totalDy: Float,
        touchSlop: Float,
        yieldToVerticalScroll: Boolean,
        startedOnSelected: Boolean,
    ): DragLockDecision {
        val safeSlop = touchSlop.coerceAtLeast(1f)
        val absX = abs(totalDx)
        val absY = abs(totalDy)
        return if (yieldToVerticalScroll) {
            if (absY >= safeSlop && absY > absX * 1.15f) {
                DragLockDecision.ABORT_VERTICAL
            } else {
                val lockSlop = safeSlop * if (startedOnSelected) 0.4f else 0.5f
                if ((absX >= lockSlop && absX > absY * 1.25f) || (absX >= safeSlop && absX >= absY)) {
                    DragLockDecision.LOCK_HORIZONTAL
                } else {
                    DragLockDecision.PENDING
                }
            }
        } else {
            // Floating bottom bar has no vertical scroll ancestor: forgive one-handed thumb arcs
            // while still aborting steep straight-up swipes away from the dock.
            if (absY >= safeSlop * 2.5f && absY > absX * 2.0f) {
                DragLockDecision.ABORT_VERTICAL
            } else {
                val lockSlop = safeSlop * 0.35f
                if ((absX >= lockSlop && absX >= absY * 0.65f) || absX >= safeSlop) {
                    DragLockDecision.LOCK_HORIZONTAL
                } else {
                    DragLockDecision.PENDING
                }
            }
        }
    }

    fun tabIndexForX(
        pointerX: Float,
        paddingStartPx: Float,
        contentWidthPx: Float,
        tabsCount: Int,
        isLtr: Boolean,
    ): Int {
        if (tabsCount <= 1 || contentWidthPx <= 0f || !pointerX.isFinite()) return 0
        val localX = pointerX - paddingStartPx
        val logicalX = if (isLtr) localX else contentWidthPx - localX
        val tabWidth = contentWidthPx / tabsCount
        return floor(logicalX / tabWidth).toInt().coerceIn(0, tabsCount - 1)
    }

    fun dragPositionForTabBar(
        startedOnSelected: Boolean,
        startSelectedIndex: Int,
        totalDx: Float,
        pointerX: Float,
        paddingStartPx: Float,
        contentWidthPx: Float,
        tabsCount: Int,
        isLtr: Boolean,
    ): Float {
        if (tabsCount <= 1 || contentWidthPx <= 0f) return 0f
        val maxIndex = (tabsCount - 1).toFloat()
        val tabWidth = contentWidthPx / tabsCount
        val dir = if (isLtr) 1f else -1f
        return if (startedOnSelected) {
            val safeDx = if (totalDx.isFinite()) totalDx else 0f
            (startSelectedIndex + safeDx / tabWidth * dir).coerceIn(0f, maxIndex)
        } else {
            if (!pointerX.isFinite()) return startSelectedIndex.toFloat().coerceIn(0f, maxIndex)
            val localX = pointerX - paddingStartPx
            val logicalX = if (isLtr) localX else contentWidthPx - localX
            (logicalX / tabWidth - 0.5f).coerceIn(0f, maxIndex)
        }
    }

    fun resolveDragTargetIndex(
        dragPosition: Float,
        velocityPxPerSec: Float,
        totalDx: Float,
        tabWidthPx: Float,
        tabsCount: Int,
        isLtr: Boolean,
    ): Int {
        if (tabsCount <= 1) return 0
        val maxIndex = tabsCount - 1
        val clamped = if (dragPosition.isFinite()) {
            dragPosition.coerceIn(0f, maxIndex.toFloat())
        } else {
            0f
        }
        val rounded = clamped.roundToInt().coerceIn(0, maxIndex)
        if (tabWidthPx <= 0f || !velocityPxPerSec.isFinite() || !totalDx.isFinite()) {
            return rounded
        }
        val dir = if (isLtr) 1f else -1f
        val logicalVelocityTabs = (velocityPxPerSec * dir) / tabWidthPx
        if (abs(logicalVelocityTabs) < FLICK_VELOCITY_TABS_PER_SEC) {
            return rounded
        }
        val projected = (clamped + logicalVelocityTabs * VELOCITY_PROJECTION_SECONDS)
            .roundToInt()
            .coerceIn(0, maxIndex)
        return if (logicalVelocityTabs > 0f) {
            val maxAllowed = ceil(clamped.toDouble()).toInt().coerceIn(0, maxIndex)
            projected.coerceIn(rounded, maxAllowed)
        } else {
            val minAllowed = floor(clamped.toDouble()).toInt().coerceIn(0, maxIndex)
            projected.coerceIn(minAllowed, rounded)
        }
    }
}

suspend fun PointerInputScope.inspectDragGestures(
    onDragStart: (down: PointerInputChange) -> Unit = {},
    onDragEnd: (change: PointerInputChange) -> Unit = {},
    onDragCancel: () -> Unit = {},
    lockHorizontalAxis: Boolean = false,
    onDrag: (change: PointerInputChange, dragAmount: Offset) -> Unit
) {
    awaitEachGesture {
        if (!lockHorizontalAxis) {
            val initialDown = awaitFirstDown(false, PointerEventPass.Initial)

            val down = awaitFirstDown(false)
            val drag = initialDown

            onDragStart(down)
            onDrag(drag, Offset.Zero)
            val upEvent =
                drag(
                    pointerId = drag.id,
                    onDrag = { onDrag(it, it.positionChange()) }
                )
            if (upEvent == null) {
                onDragCancel()
            } else {
                onDragEnd(upEvent)
            }
        } else {
            // Observe in Initial pass so containers with clickable children (e.g. scope/tab bars)
            // still see gestures before child clickable consumes DOWN on Main pass, while modal
            // overlays blocking Initial pass still take precedence.
            val down = awaitFirstDown(
                requireUnconsumed = true,
                pass = PointerEventPass.Initial,
            )
            val touchSlop = viewConfiguration.touchSlop

            onDragStart(down)
            val upEvent =
                horizontalLockedDrag(
                    pointerId = down.id,
                    touchSlop = touchSlop,
                    onDrag = onDrag,
                )
            if (upEvent == null) {
                onDragCancel()
            } else {
                onDragEnd(upEvent)
            }
        }
    }
}

private suspend inline fun AwaitPointerEventScope.horizontalLockedDrag(
    pointerId: PointerId,
    touchSlop: Float,
    onDrag: (PointerInputChange, Offset) -> Unit,
): PointerInputChange? {
    val isPointerUp = currentEvent.changes.fastFirstOrNull { it.id == pointerId }?.pressed != true
    if (isPointerUp) {
        return null
    }
    var pointer = pointerId
    var totalDx = 0f
    var totalDy = 0f
    var lockedHorizontal = false

    while (true) {
        val change = awaitDragOrUp(pointer, PointerEventPass.Initial) ?: return null
        if (change.isConsumed) {
            return null
        }
        if (change.changedToUpIgnoreConsumed()) {
            if (lockedHorizontal) {
                change.consume()
                return change
            }
            if (abs(totalDy) > abs(totalDx) && abs(totalDy) > touchSlop * 0.5f) {
                return null
            }
            // Tap without horizontal drag: let clickable children run on Main pass first.
            // If a child handled the tap, cancel cleanly without double-emitting; otherwise
            // (e.g. LiquidToggle with no clickable children) consume on Main and complete.
            val mainEvent = awaitPointerEvent(PointerEventPass.Main)
            val mainChange = mainEvent.changes.fastFirstOrNull { it.id == change.id } ?: return null
            if (mainChange.isConsumed) {
                return null
            }
            mainChange.consume()
            return mainChange
        }
        val delta = change.positionChange()
        if (!lockedHorizontal) {
            totalDx += delta.x
            totalDy += delta.y
            when (
                TabDragMath.evaluateHorizontalLock(
                    totalDx = totalDx,
                    totalDy = totalDy,
                    touchSlop = touchSlop,
                    yieldToVerticalScroll = true,
                    startedOnSelected = true,
                )
            ) {
                DragLockDecision.ABORT_VERTICAL -> return null
                DragLockDecision.LOCK_HORIZONTAL -> {
                    lockedHorizontal = true
                    change.consume()
                    onDrag(change, Offset(totalDx, 0f))
                }
                DragLockDecision.PENDING -> Unit
            }
        } else {
            change.consume()
            onDrag(change, delta)
        }
        pointer = change.id
    }
}

private suspend inline fun AwaitPointerEventScope.drag(
    pointerId: PointerId,
    onDrag: (PointerInputChange) -> Unit
): PointerInputChange? {
    val isPointerUp = currentEvent.changes.fastFirstOrNull { it.id == pointerId }?.pressed != true
    if (isPointerUp) {
        return null
    }
    var pointer = pointerId
    while (true) {
        val change = awaitDragOrUp(pointer, PointerEventPass.Main) ?: return null
        if (change.isConsumed) {
            return null
        }
        if (change.changedToUpIgnoreConsumed()) {
            return change
        }
        onDrag(change)
        pointer = change.id
    }
}

private suspend inline fun AwaitPointerEventScope.awaitDragOrUp(
    pointerId: PointerId,
    pass: PointerEventPass = PointerEventPass.Main,
): PointerInputChange? {
    var pointer = pointerId
    while (true) {
        val event = awaitPointerEvent(pass)
        val dragEvent = event.changes.fastFirstOrNull { it.id == pointer } ?: return null
        if (dragEvent.changedToUpIgnoreConsumed()) {
            if (event.type != PointerEventType.Release) {
                return null
            }
            val otherDown = event.changes.fastFirstOrNull { it.pressed }
            if (otherDown == null) {
                return dragEvent
            } else {
                pointer = otherDown.id
            }
        } else {
            val hasDragged = dragEvent.previousPosition != dragEvent.position
            if (hasDragged) {
                return dragEvent
            }
        }
    }
}

