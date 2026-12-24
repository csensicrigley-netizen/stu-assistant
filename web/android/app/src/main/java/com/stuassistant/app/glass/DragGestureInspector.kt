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
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.util.fastFirstOrNull
import kotlin.math.abs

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
            val down = awaitFirstDown(requireUnconsumed = true)
            val touchSlop = viewConfiguration.touchSlop
            val horizontalLockSlop = touchSlop * 0.5f

            onDragStart(down)
            val upEvent =
                horizontalLockedDrag(
                    pointerId = down.id,
                    touchSlop = touchSlop,
                    horizontalLockSlop = horizontalLockSlop,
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
    horizontalLockSlop: Float,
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
        val change = awaitDragOrUp(pointer) ?: return null
        if (change.isConsumed) {
            return null
        }
        if (change.changedToUpIgnoreConsumed()) {
            if (!lockedHorizontal && abs(totalDy) > abs(totalDx) && abs(totalDy) > touchSlop * 0.5f) {
                return null
            }
            change.consume()
            return change
        }
        val delta = change.positionChange()
        if (!lockedHorizontal) {
            totalDx += delta.x
            totalDy += delta.y
            val absX = abs(totalDx)
            val absY = abs(totalDy)
            if (absY >= touchSlop && absY > absX) {
                return null
            }
            if ((absX >= horizontalLockSlop && absX > absY * 1.4f) || (absX >= touchSlop && absX >= absY)) {
                lockedHorizontal = true
                change.consume()
                onDrag(change, Offset(totalDx, 0f))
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
        val change = awaitDragOrUp(pointer) ?: return null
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
    pointerId: PointerId
): PointerInputChange? {
    var pointer = pointerId
    while (true) {
        val event = awaitPointerEvent()
        val dragEvent = event.changes.fastFirstOrNull { it.id == pointer } ?: return null
        if (dragEvent.changedToUpIgnoreConsumed()) {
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

