package com.stuassistant.app.nativeapp

import android.graphics.Matrix
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.stuassistant.app.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

internal val LaunchPorcelainColor = Color(0xFFE8E8EA)
internal val LaunchObsidianColor = Color(0xFF0E0E0F)

internal fun launchStageColor(dark: Boolean): Color =
    if (dark) LaunchObsidianColor else LaunchPorcelainColor

internal fun smoothstepScalar(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0 + 1e-7f)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun evalCubicBezier(u: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
    val clamped = u.coerceIn(0f, 1f)
    if (clamped <= 0f) return 0f
    if (clamped >= 1f) return 1f
    var s = clamped
    repeat(14) {
        val mt = 1f - s
        val bx = 3f * mt * mt * s * x1 + 3f * mt * s * s * x2 + s * s * s - clamped
        val dbx = 3f * mt * mt * x1 + 6f * mt * s * (x2 - x1) + 3f * s * s * (1f - x2)
        s = (s - bx / max(1e-6f, dbx)).coerceIn(0f, 1f)
    }
    val mt = 1f - s
    return (3f * mt * mt * s * y1 + 3f * mt * s * s * y2 + s * s * s).coerceIn(0f, 1f)
}

/**
 * Asymmetric Ease-In-Out S-curve (`CubicBezier(0.45, 0.00, 0.16, 1.00)`):
 * - 0.00..0.25: Gentle zero-velocity Ease-In start (organic birth from center, zero flash pop)
 * - 0.25..0.50: Peak velocity mid-sweep opening the main card area smoothly
 * - 0.50..1.00: Long viscous Ease-Out deceleration settling into all 4 screen corners
 */
internal fun scurveRevealCurve(u: Float): Float =
    evalCubicBezier(u, 0.45f, 0.00f, 0.16f, 1.00f)

@Stable
internal class SundialLaunchState(activeInitially: Boolean) {
    var active by mutableStateOf(activeInitially)
    var virtualElapsedMs by mutableFloatStateOf(0f)
    var irisElapsedMs by mutableFloatStateOf(-1f)
    var revealTriggerMs by mutableFloatStateOf(-1f)
    var scaleAtTrigger by mutableFloatStateOf(0.964f)
    private var handoffMs by mutableFloatStateOf(0f)
    val opacity: Float get() = 1f - smoothstepScalar(0f, HANDOFF_MS, handoffMs)

    val irisActive: Boolean
        get() = active && irisElapsedMs >= 0f

    val irisNormalizedU: Float
        get() = if (irisElapsedMs < 0f) 0f else (irisElapsedMs / IRIS_DURATION_MS).coerceIn(0f, 1f)

    val irisSCurveProgress: Float
        get() = if (irisElapsedMs < 0f) 0f else scurveRevealCurve(irisNormalizedU)

    internal fun currentBreathScale(tMs: Float): Float {
        return if (tMs <= HARMONIC_BREATH_MS) {
            val preU = (tMs / HARMONIC_BREATH_MS).coerceIn(0f, 1f)
            1f - 0.036f * sin((0.5 * PI * preU).toFloat())
        } else {
            // Calm ambient breath if storage/migration takes longer than the opening beat
            val holdPhase = ((tMs - HARMONIC_BREATH_MS) / 900f) * (2f * PI.toFloat())
            0.972f - 0.008f * cos(holdPhase)
        }
    }

    // Cap a single slow frame, but don't turn 30 Hz into slow motion.
    // The very first sample is still bounded even after cold layout or migration.
    fun stepFrame(
        rawFrameDeltaMs: Float,
        isReady: Boolean,
        reducedMotion: Boolean,
        interacting: Boolean = false,
    ): Boolean {
        if (!active) return true
        if (reducedMotion && isReady) {
            irisElapsedMs = IRIS_DURATION_MS
            return true
        }
        val limit = if (virtualElapsedMs == 0f) 24f else MAX_FRAME_STEP_MS
        val clampedDt = if (rawFrameDeltaMs.isFinite()) rawFrameDeltaMs.coerceIn(0f, limit) else 0f
        // Input already reaches the page. Fade the current veil in place instead of
        // jumping from a solid background to a full page on the first touch.
        if (isReady && (interacting || handoffMs > 0f)) {
            handoffMs = (handoffMs + clampedDt).coerceAtMost(HANDOFF_MS)
            return handoffMs >= HANDOFF_MS
        }
        val curMs = virtualElapsedMs + clampedDt
        virtualElapsedMs = curMs

        if (revealTriggerMs < 0f && isReady && curMs >= HARMONIC_RELEASE_MS) {
            revealTriggerMs = curMs
            scaleAtTrigger = currentBreathScale(curMs)
        }

        return if (revealTriggerMs >= 0f) {
            val revMs = (curMs - revealTriggerMs).coerceAtLeast(0f)
            irisElapsedMs = revMs
            revMs >= IRIS_DURATION_MS
        } else {
            false
        }
    }

    companion object {
        const val MAX_FRAME_STEP_MS = 36f
        const val HANDOFF_MS = 96f
        const val HARMONIC_BREATH_MS = 220f
        const val HARMONIC_RELEASE_MS = HARMONIC_BREATH_MS
        const val LOGO_EXIT_DURATION_MS = 310f
        const val IRIS_DURATION_MS = 560f
    }
}

// At rest the first pixel is fully opaque. At the end even the most distant
// corner lies inside the clear part of the gradient, before the layer detaches.
internal const val IRIS_CLEAR_FRACTION = .68f
internal fun launchIrisRadius(halfDiagonal: Float, progress: Float): Float =
    (halfDiagonal + 1f) / IRIS_CLEAR_FRACTION * progress.coerceIn(0f, 1f)

/**
 * Paint one translucent veil above the real content, never filter the whole page.
 * A cool inner reflection and a soft outer lip travel with the aperture. A cached
 * gradient + local matrix works from API 24, including software rendering.
 */
private fun Modifier.launchVeil(state: SundialLaunchState, dark: Boolean) = drawWithCache {
    val stage = launchStageColor(dark)
    val lip = lerp(stage, Color(0xFFBBD9FF), if (dark) .22f else .38f)
    val center = Offset(size.width / 2, size.height / 2)
    val radius = center.getDistance().coerceAtLeast(1f)
    val matrix = Matrix()
    val shader = RadialGradient(
        center.x, center.y, radius,
        intArrayOf(
            stage.copy(alpha = 0f).toArgb(),
            lip.copy(alpha = .09f).toArgb(),
            lip.copy(alpha = .35f).toArgb(),
            stage.copy(alpha = .65f).toArgb(),
            stage.toArgb(),
        ),
        floatArrayOf(IRIS_CLEAR_FRACTION, .75f, .80f, .86f, 1f),
        Shader.TileMode.CLAMP,
    )
    val veil = ShaderBrush(shader)
    onDrawBehind {
        val progress = state.irisSCurveProgress
        val edge = launchIrisRadius(radius, progress)
        if (edge < 1f) {
            drawRect(stage, alpha = state.opacity)
        } else if (edge * IRIS_CLEAR_FRACTION < radius) {
            val zoom = edge / radius
            matrix.setScale(zoom, zoom, center.x, center.y)
            shader.setLocalMatrix(matrix)
            drawRect(veil, alpha = state.opacity)
        }
    }
}

/** Only the veil, particles and logo layers subscribe to the frame clock.
 * The page is ready for input throughout. Backgrounding never replays the intro. */
@Composable
internal fun SundialLaunchOverlay(
    state: SundialLaunchState,
    ready: Boolean,
    reducedMotion: Boolean,
    dark: Boolean,
    onFinished: () -> Unit,
) {
    if (!state.active) return
    val currentOnFinished by rememberUpdatedState(onFinished)
    val activity = LocalNativeInteraction.current
    val rich = LocalNativeRichMotion.current && !reducedMotion
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, state) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && state.active) {
                state.active = false
                currentOnFinished()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(state, reducedMotion, ready) {
        // Keep a static bell while waiting for a slow migration with animations disabled.
        if (reducedMotion && !ready) return@LaunchedEffect
        var previous = -1L
        while (state.active) {
            if (reducedMotion) break
            val finished = withFrameNanos { now ->
                val dt = if (previous < 0L) 0f else (now - previous) / 1_000_000f
                previous = now
                state.stepFrame(dt, ready, reducedMotion, interacting = activity?.value == true)
            }
            if (finished) break
        }
        if (state.active) {
            state.active = false
            currentOnFinished()
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clearAndSetSemantics {}
            .motionFrameRate(ready && !reducedMotion)
            .launchVeil(state, dark),
        contentAlignment = Alignment.Center,
    ) {
        if (rich) EntryDust({ state.irisNormalizedU }, dark) { state.opacity }
        Image(
            painter = painterResource(if (dark) R.drawable.truth_bell_bare_dark else R.drawable.truth_bell_bare_light),
            contentDescription = null,
            modifier = Modifier.size(176.dp).graphicsLayer {
                val u = (state.irisElapsedMs / SundialLaunchState.LOGO_EXIT_DURATION_MS).coerceIn(0f, 1f)
                val zoom = when {
                    reducedMotion -> 1f
                    !state.irisActive -> state.currentBreathScale(state.virtualElapsedMs)
                    else -> state.scaleAtTrigger + (1.096f - state.scaleAtTrigger) * scurveRevealCurve(u)
                }
                scaleX = zoom
                scaleY = zoom
                alpha = state.opacity * (1f - smoothstepScalar(.04f, .92f, u))
                renderEffect = if (rich && Build.VERSION.SDK_INT >= 31 && u > .02f && alpha > .01f) {
                    val blur = 10.dp.toPx() * u * u
                    BlurEffect(blur, blur, TileMode.Decal)
                } else null
            },
        )
    }
}
