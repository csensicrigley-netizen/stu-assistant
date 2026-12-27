package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion

@Composable
internal fun itemsFineMotionEnabled(): Boolean =
    LocalNativeRichMotion.current && !LocalLiquidGlassReducedMotion.current && LocalNativePageActive.current

// Asymmetric spokes have unequal lengths. No random samples or per-frame path creation.
private val completionSpokes = arrayOf(
    Offset(-.29f, -.95f), Offset(.46f, -.74f), Offset(.92f, -.27f),
    Offset(.82f, .39f), Offset(.34f, .91f), Offset(-.46f, .74f),
    Offset(-.94f, .24f), Offset(-.79f, -.47f),
)

/** Draw within the existing touch target, and leave composition at the end of this tap. */
@Composable
internal fun CompletionDissolve(leaf: Color, brand: Color, onFinished: () -> Unit) {
    val clock = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        clock.animateTo(1f, tween(390, easing = LinearEasing))
        onFinished()
    }
    Canvas(Modifier.fillMaxSize()) {
        val t = clock.value
        val radius = size.minDimension * .5f
        val stroke = 1.dp.toPx()
        val ring = (t * 1.7f).coerceAtMost(1f)
        if (ring < 1f) {
            drawCircle(
                leaf.copy(alpha = .44f * (1f - ring) * (1f - ring)),
                radius = radius * (.48f + .36f * ring),
                style = Stroke(stroke * (2f - ring)),
            )
        }
        completionSpokes.forEachIndexed { i, dir ->
            val p = ((t - (i % 3) * .055f) / .89f).coerceIn(0f, 1f)
            if (p <= 0f || p >= 1f) return@forEachIndexed
            val travel = p * (2f - p)
            val tip = center + dir * (radius * (.52f + .44f * travel)) +
                Offset(0f, stroke * (2.5f * p * p - 1.6f * p))
            val tone = if (i % 3 == 1) brand else leaf
            val opacity = (p * 8f).coerceAtMost(1f) * (1f - p * p)
            drawLine(
                tone.copy(alpha = opacity),
                tip - dir * (stroke * (if (i % 2 == 0) 4f else 2f) * (1f - travel)),
                tip,
                strokeWidth = stroke * (2.5f - 1.7f * p),
                cap = StrokeCap.Round,
            )
        }
    }
}

/** Two shallow page edges under a grouped preview, without stacking translucent full cards. */
internal fun Modifier.agendaStack(tint: Color, surface: Color, radiusDp: Int): Modifier = drawWithCache {
    val shape = RoundedRectangle(radiusDp.dp)
    val step = 4.dp.toPx()
    val inset = 10.dp.toPx()
    val edgeHeight = minOf(46.dp.toPx(), size.height)
    val line = Stroke(.85.dp.toPx())
    val outlines = List(2) { layer ->
        shape.createOutline(
            Size((size.width - inset * (layer + 1) * 2f).coerceAtLeast(1f), edgeHeight),
            layoutDirection,
            this,
        )
    }
    onDrawBehind {
        if (size.width > inset * 6f && edgeHeight > 0f) {
            clipRect(top = size.height - step, bottom = size.height + step * 2f + line.width) {
                for (i in 1 downTo 0) {
                    translate(inset * (i + 1), size.height - edgeHeight + step * (i + 1)) {
                        drawOutline(outlines[i], surface)
                        drawOutline(outlines[i], tint.copy(alpha = if (i == 0) .115f else .06f))
                        drawOutline(outlines[i], tint.copy(alpha = .15f), style = line)
                    }
                }
            }
        }
    }
}
