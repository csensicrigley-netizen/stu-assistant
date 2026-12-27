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

internal data class TabRelease(val index: Int, val velocityTabsPerSec: Float)

/** Keep one coordinate system for DOWN, MOVE and UP even if a second pointer takes over. */
internal class TabDragOrigin(
    private val pointerX: Float,
    private val startSelectedIndex: Int,
    private val paddingStartPx: Float,
    private val contentWidthPx: Float,
    private val tabsCount: Int,
    private val isLtr: Boolean,
) {
    val startedOnSelected = TabDragMath.tabIndexForX(
        pointerX, paddingStartPx, contentWidthPx, tabsCount, isLtr,
    ) == startSelectedIndex

    // A prior tap may have changed the route while the lens is still several tabs away.
    // Keep the normal direct grab, including large first MOVE samples, once it arrives.
    fun canTrackImmediately(lensPosition: Float): Boolean =
        startedOnSelected && abs(lensPosition - startSelectedIndex) <= TabDragMath.DWELL_JITTER_TOLERANCE_TABS

    fun positionAt(totalDx: Float): Float = TabDragMath.dragPositionForTabBar(
        startedOnSelected, startSelectedIndex, totalDx, pointerX + totalDx,
        paddingStartPx, contentWidthPx, tabsCount, isLtr,
    )
}

/**
 * Hysteretic tab-crossing detent + stationary dwell-commit state machine shared by Liquid Glass
 * and Modern tab bars. Kept pure Kotlin so 120–240 Hz sweeps and micro-jitter dwells can be
 * deterministically verified on JVM.
 */
internal class TabScrubSession(
    private val tabsCount: Int,
    startSelectedIndex: Int,
    val dwellCommitMs: Long = TabDragMath.DWELL_COMMIT_MILLIS,
    private val dwellJitterToleranceTabs: Float = TabDragMath.DWELL_JITTER_TOLERANCE_TABS,
    private val dwellCommitZoneHalfWidth: Float = TabDragMath.DWELL_COMMIT_ZONE_HALF_WIDTH,
    private val tickHysteresisTabs: Float = TabDragMath.SCRUB_TICK_HYSTERESIS_TABS,
) {
    private val maxIndex: Int = (tabsCount - 1).coerceAtLeast(0)
    private val clampedStart: Int = startSelectedIndex.coerceIn(0, maxIndex)

    var lastTickIndex: Int = clampedStart
        private set
    var lastCommittedIndex: Int = clampedStart
        private set

    private var anchorDragPos: Float = clampedStart.toFloat()
    private var lastDragPos: Float = anchorDragPos
    private var lastMotionDelta: Float = 0f
    private var anchorTabIndex: Int = clampedStart
    private var anchorTimeMs: Long = 0L
    private var active: Boolean = false

    private fun clampPos(pos: Float): Float =
        if (pos.isFinite()) pos.coerceIn(0f, maxIndex.toFloat()) else clampedStart.toFloat()

    /**
     * Marks horizontal scrub lock-in and returns true if the cursor immediately locked onto
     * a different tab than [lastTickIndex] (e.g. scrub started directly on an unselected tab).
     */
    fun onDragLocked(initialDragPos: Float, uptimeMillis: Long): Boolean {
        if (tabsCount <= 1) return false
        active = true
        val clamped = clampPos(initialDragPos)
        val rounded = clamped.roundToInt().coerceIn(0, maxIndex)
        lastDragPos = clamped
        lastMotionDelta = 0f
        anchorDragPos = clamped
        anchorTabIndex = rounded
        anchorTimeMs = uptimeMillis
        return if (rounded != lastTickIndex && abs(clamped - rounded) <= (0.5f - tickHysteresisTabs)) {
            lastTickIndex = rounded
            true
        } else {
            false
        }
    }

    /**
     * Processes a continuous drag sample. Returns true strictly once each time the cursor's
     * hysteretic rounded index crosses to a different tab, preventing boundary chatter.
     */
    fun onDragMoved(dragPos: Float, uptimeMillis: Long): Boolean {
        if (!active || tabsCount <= 1) return false
        val clamped = clampPos(dragPos)
        val rounded = clamped.roundToInt().coerceIn(0, maxIndex)
        lastDragPos = clamped
        val delta = clamped - anchorDragPos
        if (abs(delta) > dwellJitterToleranceTabs) lastMotionDelta = delta
        if (rounded != anchorTabIndex || abs(delta) > dwellJitterToleranceTabs) {
            anchorDragPos = clamped
            anchorTabIndex = rounded
            anchorTimeMs = uptimeMillis
        }
        return if (rounded != lastTickIndex && abs(clamped - rounded) <= (0.5f - tickHysteresisTabs)) {
            lastTickIndex = rounded
            true
        } else {
            false
        }
    }

    /**
     * Milliseconds remaining until the current stationary hover qualifies for dwell commit,
     * or [Long.MAX_VALUE] when no dwell commit is eligible (already committed or near border).
     */
    fun remainingMillisUntilDwellCommit(nowMillis: Long): Long {
        if (!active || tabsCount <= 1) return Long.MAX_VALUE
        val candidate = anchorTabIndex
        if (candidate == lastCommittedIndex) return Long.MAX_VALUE
        if (abs(anchorDragPos - candidate) > dwellCommitZoneHalfWidth) return Long.MAX_VALUE
        val elapsed = (nowMillis - anchorTimeMs).coerceAtLeast(0L)
        return (dwellCommitMs - elapsed).coerceAtLeast(0L)
    }

    /**
     * Atomically consumes a due dwell commit, returning the newly committed tab index `0..maxIndex`
     * strictly once for that stationary hold, or `-1` if not yet due.
     */
    fun pollDwellCommit(nowMillis: Long): Int {
        if (remainingMillisUntilDwellCommit(nowMillis) != 0L) return -1
        val committed = anchorTabIndex
        lastCommittedIndex = committed
        return committed
    }

    /**
     * VelocityTracker has no clock while the finger is still. Use the same meaningful-motion
     * anchor as dwell, so vertical drift and sub-threshold jitter cannot revive a stale flick.
     * UP can carry a final displacement; use it for hit testing without refreshing that clock.
     */
    fun release(
        uptimeMillis: Long,
        dragPosition: Float,
        velocityPxPerSec: Float,
        totalDx: Float,
        tabWidthPx: Float,
        isLtr: Boolean,
        reducedMotion: Boolean,
    ): TabRelease {
        val position = if (dragPosition.isFinite()) clampPos(dragPosition) else lastDragPos
        val velocity = TabDragMath.logicalVelocityTabsPerSec(velocityPxPerSec, tabWidthPx, isLtr)
        val finalDelta = position - lastDragPos
        // A very recent reversal can still have a tracker estimate pointing the old way.
        val motion = if (abs(finalDelta) > dwellJitterToleranceTabs) finalDelta else lastMotionDelta
        val reversed = motion * velocity < 0f
        val outward = (position == 0f && velocity < 0f) || (position == maxIndex.toFloat() && velocity > 0f)
        val fresh = active && (uptimeMillis - anchorTimeMs) in 0L until TabDragMath.RELEASE_IDLE_MILLIS
        active = false
        if (!fresh || reversed || outward || !velocity.isFinite() || !totalDx.isFinite() || !dragPosition.isFinite()) {
            return TabRelease(position.roundToInt(), 0f)
        }
        val index = TabDragMath.resolveDragTargetIndex(
            position, velocityPxPerSec, totalDx, tabWidthPx, tabsCount, isLtr,
        )
        // Reduced motion changes the spring only. A deliberate flick selects the same tab.
        return TabRelease(index, if (reducedMotion) 0f else velocity)
    }
}

/**
 * Pure gesture geometry and velocity-snap math shared by Liquid Glass and Modern tab bars.
 * Kept Android-runtime-free so it can be unit-tested exhaustively on JVM.
 */
internal object TabDragMath {
    const val FLICK_VELOCITY_TABS_PER_SEC: Float = 2.0f
    const val VELOCITY_PROJECTION_SECONDS: Float = 0.085f
    const val RELEASE_IDLE_MILLIS: Long = 50L
    const val DWELL_COMMIT_MILLIS: Long = 115L
    const val DWELL_JITTER_TOLERANCE_TABS: Float = 0.04f
    const val DWELL_COMMIT_ZONE_HALF_WIDTH: Float = 0.38f
    const val SCRUB_TICK_HYSTERESIS_TABS: Float = 0.055f

    /** A horizontal lens stretches in the direction of travel equally in LTR and RTL. */
    fun lensStretch(velocityInSpans: Float): Float {
        if (!velocityInSpans.isFinite()) return 1f
        val speed = velocityInSpans.coerceIn(-20f, 20f)
        val squared = speed * speed
        return 1f + 0.2f * squared / (squared + 9f)
    }

    /** Smooth, complementary colour weights at the boundary between adjacent tabs. */
    fun accentWeight(index: Int, position: Float): Float {
        if (!position.isFinite()) return 0f
        val t = (1f - abs(position - index)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Lift the glyph under the moving lens. At the rim it meets the regular icon scale. */
    fun accentScale(index: Int, lensPosition: Float, pressProgress: Float): Float {
        if (!lensPosition.isFinite() || !pressProgress.isFinite()) return 1f
        val t = (1f - abs(lensPosition - index) / 0.65f).coerceIn(0f, 1f)
        return 1f + 0.2f * pressProgress.coerceIn(0f, 1f) * t * t * (3f - 2f * t)
    }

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

    fun logicalVelocityTabsPerSec(
        velocityPxPerSec: Float,
        tabWidthPx: Float,
        isLtr: Boolean,
    ): Float {
        if (tabWidthPx <= 0f || !velocityPxPerSec.isFinite()) return 0f
        val dir = if (isLtr) 1f else -1f
        return (velocityPxPerSec * dir) / tabWidthPx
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
        val logicalVelocityTabs = logicalVelocityTabsPerSec(velocityPxPerSec, tabWidthPx, isLtr)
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
