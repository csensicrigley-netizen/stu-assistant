package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.State
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal val LocalNativeDialogStart = staticCompositionLocalOf<State<Long?>?> { null }

private val Reveal = CubicBezierEasing(.2f, 0f, 0f, 1f)
private val Dismiss = CubicBezierEasing(.4f, 0f, 1f, 1f)
private val SheetDismiss = CubicBezierEasing(.32f, 0f, .67f, 1f)

/** Avoid holding an invisible input barrier for the length of a fully open modal. */
internal fun modalExitMillis(centered: Boolean, panel: Float, scrim: Float, reduced: Boolean): Int {
    val shown = maxOf(panel, scrim).coerceIn(0f, 1f)
    if (reduced || shown <= 0f) return 0
    val full = if (centered) 260 else 190
    return (full * shown).roundToInt().coerceAtLeast(60)
}

/** One display-clock timeline per retained card. The host only draws the strongest scrim. */
internal class NativeDialogMotion(
    private val centered: Boolean = true,
    initialScrim: Float = 0f,
    visibleImmediately: Boolean = false,
) {
    private val start = if (visibleImmediately) 1f else 0f
    val startedAtNanos = mutableStateOf<Long?>(null)
    val arrival = Animatable(start)
    val departure = Animatable(0f)
    val opacity = Animatable(if (centered) start else 1f)
    val scrim = Animatable(maxOf(start, initialScrim.coerceIn(0f, 1f)))
    val isRunning get() = arrival.isRunning || departure.isRunning || opacity.isRunning || scrim.isRunning

    suspend fun enter(reduced: Boolean) {
        if (reduced) {
            arrival.snapTo(1f)
            opacity.snapTo(1f)
            scrim.snapTo(1f)
            return
        }
        if (centered && startedAtNanos.value == null) {
            // Record the glass and its page backdrop before starting the one-shot effect.
            withFrameNanos { }
            startedAtNanos.value = withFrameNanos { it }
        }
        if (arrival.value == 1f && opacity.value == 1f && scrim.value == 1f) return
        coroutineScope {
            if (centered) {
                launch { arrival.animateTo(1f, tween(560, easing = CubicBezierEasing(.16f, 1f, .3f, 1f))) }
                launch { opacity.animateTo(1f, tween(260, easing = Reveal)) }
            } else {
                launch { arrival.animateTo(1f, spring(dampingRatio = 1f, stiffness = 480f, visibilityThreshold = .0005f)) }
            }
            if (scrim.value < 1f) {
                launch { scrim.animateTo(1f, tween(if (centered) 320 else 190, easing = Reveal)) }
            }
        }
    }

    suspend fun exit(reduced: Boolean, covered: Boolean = false) {
        val panel = if (centered) opacity.value else arrival.value
        val duration = modalExitMillis(centered, panel, if (covered) 0f else scrim.value, reduced)
        if (duration == 0) {
            if (centered) opacity.snapTo(0f) else arrival.snapTo(0f)
            scrim.snapTo(0f)
            return
        }
        // A cancelled entrance leaves the last presented values in the Animatables.
        // In particular, reversing a sheet must not send it further up the screen.
        coroutineScope {
            if (centered) {
                launch { departure.animateTo(1f, tween(duration, easing = Dismiss)) }
                launch { opacity.animateTo(0f, tween(duration * 12 / 13, easing = Dismiss)) }
            } else {
                launch { arrival.animateTo(0f, tween(duration, easing = SheetDismiss)) }
            }
            launch { scrim.animateTo(0f, tween(duration, easing = Dismiss)) }
        }
    }
}
