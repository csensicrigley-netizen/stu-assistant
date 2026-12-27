package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import com.stuassistant.app.glass.liquidGlassThemeProgress
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.roundToInt

// A trim notification or low-RAM device keeps the normal color/position transitions
// but doesn't allocate decorative layers. System motion scale zero always wins.
internal val LocalNativeRichMotion = staticCompositionLocalOf { true }
private val GlassTravel = CubicBezierEasing(.24f, .65f, .21f, 1f)

internal fun pageFoldDegrees(offsetDp: Float, depth: Boolean): Float =
    if (abs(offsetDp) < .04f) 0f else (offsetDp * if (depth) -.49f else -.35f).coerceIn(-14f, 14f)

internal fun physicalSelectorIndex(index: Int, count: Int, rtl: Boolean): Int {
    if (count <= 1) return 0
    val i = index.coerceIn(0, count - 1)
    return if (rtl) count - 1 - i else i
}

/** A reversal swaps the weights and the side, leaving the same pixel on the crease. */
internal fun foldBoundary(width: Float, incoming: Float, outgoing: Float, forward: Boolean): Float {
    val a = incoming.coerceIn(0f, 1f)
    val b = outgoing.coerceIn(0f, 1f)
    val leftFraction = if (a + b < .001f) {
        if (forward) 0f else 1f
    } else (if (forward) b else a) / (a + b)
    return (leftFraction * width).roundToInt().toFloat()
}

/** Clip in the shared viewport, outside each moving layer. Glyphs never cross-fade in place. */
internal fun Modifier.foldFace(
    forward: Boolean,
    entering: Boolean,
    boundary: (Float) -> Float,
): Modifier = drawWithCache {
    val right = forward == entering
    val reach = 34.dp.toPx()
    val shade = Brush.horizontalGradient(
        0f to Color.Transparent, .49f to Color.Black.copy(.12f),
        .5f to Color.White.copy(.42f), .52f to Color.Black.copy(.065f), 1f to Color.Transparent,
        startX = -reach, endX = reach,
    )
    onDrawWithContent {
        val x = boundary(size.width)
        val start = if (right) x else 0f
        val end = if (right) size.width else x
        if (end > start) clipRect(left = start, right = end) {
            // Keep each page's inner edge on the hinge. A stationary wipe splices
            // the two page titles together for a few frames as the seam passes.
            val exposed = (end - start) / size.width
            val depth = 1f - exposed
            val edge = if (right) 0f else size.width
            translate(if (right) x else x - size.width, 0f) {
                scale(1f - .14f * depth, 1f - .038f * depth, Offset(edge, size.height * .5f)) {
                    this@onDrawWithContent.drawContent()
                }
            }
            val strength = (min(x, size.width - x) / reach).coerceIn(0f, 1f)
            if (strength > 0f) translate(x, 0f) {
                drawRect(shade, Offset(-reach, 0f), Size(2 * reach, size.height), strength)
            }
        }
    }
}

/** Reveal the day from the sign-in area, leaving the rest of the page opaque until uncovered. */
internal fun Modifier.entryAperture(progress: () -> Float): Modifier = drawWithCache {
    val hole = Path()
    val focus = Offset(size.width * .5f, size.height * .64f)
    val extent = focus.getDistance() + 2f
    onDrawWithContent {
        val t = progress()
        if (t <= 0f) drawContent()
        else if (t < 1f) {
            val r = t * extent
            hole.reset()
            hole.addOval(androidx.compose.ui.geometry.Rect(focus, r))
            clipPath(hole, ClipOp.Difference) { this@onDrawWithContent.drawContent() }
            drawCircle(Color.White.copy(alpha = .34f * (1f - t)), r, focus, style = Stroke(1.5.dp.toPx()))
        }
    }
}

/** Derive the hinge from the live displacement, including the velocity of a reversed swipe. */
internal fun GraphicsLayerScope.pageHinge(offsetDp: Float, depth: Boolean, rich: Boolean) {
    val turn = if (rich) pageFoldDegrees(offsetDp, depth) else 0f
    rotationY = turn
    transformOrigin = if (turn == 0f) TransformOrigin.Center
        else TransformOrigin(if (turn < 0f) .08f else .92f, .43f)
    cameraDistance = maxOf(18f * density, size.width * 4.8f)
}

/** One sweep along the exact continuous contour. The center, shadow and content are untouched. */
@Composable
internal fun Modifier.lightTrace(trigger: Any?, shape: Shape, active: Boolean = true): Modifier {
    if (!LocalNativeRichMotion.current || LocalLiquidGlassReducedMotion.current) return this
    val ink = LocalNativeColors.current.brand
    val sweep = remember { Animatable(1f) }
    val visible = LocalNativePageActive.current && active
    LaunchedEffect(trigger, visible) {
        if (visible) {
            sweep.snapTo(0f)
            sweep.animateTo(1f, tween(610, easing = GlassTravel))
        } else sweep.snapTo(1f)
    }
    return drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val stroke = Stroke(2.5.dp.toPx())
        val band = min(92.dp.toPx(), size.width * .62f).coerceAtLeast(1f)
        val matrix = android.graphics.Matrix()
        val shader = android.graphics.LinearGradient(
            -band, 0f, band, band * .56f,
            intArrayOf(ink.copy(alpha = 0f).toArgb(), ink.copy(alpha = .38f).toArgb(),
                Color.White.toArgb(), lerp(ink, Color.White, .3f).toArgb(), ink.copy(alpha = 0f).toArgb()),
            floatArrayOf(0f, .3f, .5f, .63f, 1f), android.graphics.Shader.TileMode.CLAMP,
        )
        val ray = ShaderBrush(shader)
        onDrawWithContent {
            drawContent()
            val t = sweep.value
            if (t > 0f && t < 1f) {
                val center = -band + t * (size.width + 2.2f * band + size.height * .28f)
                // Move a narrow gradient over the perimeter without rotating the shape.
                matrix.setTranslate(center, 0f)
                shader.setLocalMatrix(matrix)
                drawOutline(outline, ray, alpha = min(1f, (1f - t) * 8f), style = stroke)
            }
        }
    }
}

/** Two shallow paper edges, never two copies of the top card or its actions. */
@Composable
internal fun Modifier.campusStack(accent: Color, radius: Int = 24): Modifier {
    val rich = LocalNativeRichMotion.current && !LocalLiquidGlassReducedMotion.current
    val active = LocalNativePageActive.current
    val night = liquidGlassThemeProgress()
    val paper = LocalNativeColors.current.surface
    val depth = remember { Animatable(if (rich) 0f else 1f) }
    LaunchedEffect(active, rich) {
        if (!rich) depth.snapTo(1f)
        else if (active && depth.value < .999f) depth.animateTo(1f, spring(.71f, 295f))
    }
    return drawWithCache {
        val base = lerp(paper, accent, .22f + night * .14f)
        val rim = Stroke(.8.dp.toPx())
        val distance = 9.dp.toPx()
        val edge = RoundedRectangle(radius.dp)
        val outlines = List(2) { i ->
            val inset = (12 + i * 13).dp.toPx()
            edge.createOutline(Size((size.width - inset * 2).coerceAtLeast(1f), size.height - distance), layoutDirection, this)
        }
        onDrawBehind {
            val d = depth.value
            if (d > .002f) {
                // Leave the panel behind the translucent face clear.
                clipRect(top = size.height - distance - 1.dp.toPx()) {
                    for (i in 1 downTo 0) {
                        val widthInset = (12 + i * 13).dp.toPx()
                        translate(widthInset, (i + 1) * distance * .48f * d) {
                            drawOutline(outlines[i], if (i == 0) lerp(base, paper, .55f) else base)
                            drawOutline(outlines[i], accent.copy(alpha = .13f), style = rim)
                        }
                    }
                }
            }
        }
    }.padding(bottom = 9.dp)
}

/** A shared fluid track. The ends have different response times and meet at rest. */
@Composable
internal fun Modifier.campusLiquidSelector(index: Int, count: Int): Modifier {
    if (count <= 0) return this
    val reduced = !LocalNativeRichMotion.current || LocalLiquidGlassReducedMotion.current
    val target = physicalSelectorIndex(index, count, LocalLayoutDirection.current == LayoutDirection.Rtl).toFloat()
    val front = animateFloatAsState(target, if (reduced) snap() else spring(.79f, 630f), label = "selector-front")
    val tail = animateFloatAsState(target, if (reduced) snap() else spring(.87f, 245f), label = "selector-tail")
    val c = LocalNativeColors.current
    val night = liquidGlassThemeProgress()
    return drawWithCache {
        val w = size.width / count
        val h = (size.height - 8.dp.toPx()).coerceAtLeast(1f)
        val r = min(h / 2, w * .38f)
        val track = Path()
        val fill = Brush.verticalGradient(listOf(
            lerp(c.surface, c.brand, .08f + .1f * night),
            lerp(c.surface, c.brand, .16f + .13f * night),
        ))
        val edge = Stroke(.9.dp.toPx())
        onDrawBehind {
            val a = front.value
            val b = tail.value.coerceIn(a - 1.35f, a + 1.35f)
            val left = min(a,b).coerceAtLeast(0f) * w + 4.dp.toPx()
            val right = (maxOf(a,b) + 1f).coerceAtMost(count.toFloat()) * w - 4.dp.toPx()
            val mid = (left + right) * .5f
            val top = (size.height - h) * .5f
            val bot = top + h
            val neck = min(1f, abs(a-b) * 1.55f) * h * .28f
            val k = r * .5522848f
            track.reset()
            track.moveTo(left + r, top)
            track.cubicTo(mid, top, mid, top + neck, right-r, top)
            track.cubicTo(right-r+k, top, right, top+r-k, right, top+r)
            track.lineTo(right, bot-r)
            track.cubicTo(right, bot-r+k, right-r+k, bot, right-r, bot)
            track.cubicTo(mid, bot, mid, bot-neck, left+r, bot)
            track.cubicTo(left+r-k, bot, left, bot-r+k, left, bot-r)
            track.lineTo(left, top+r)
            track.cubicTo(left, top+r-k, left+r-k, top, left+r, top)
            track.close()
            drawPath(track, fill)
            drawPath(track, c.brand.copy(alpha = .21f), style = edge)
        }
    }
}

/**
 * A moving mirror seam in the live content. Retain a render node only for this sweep.
 * No readback, screenshot, second composition, or copy of the user's form data.
 */
@Composable
internal fun Modifier.themeMirror(dark: Boolean, enabled: Boolean, tint: Color): Modifier {
    var previous by remember { mutableStateOf(dark) }
    var sweeping by remember { mutableStateOf(false) }
    val travel = remember { Animatable(1f) }
    LaunchedEffect(dark, enabled) {
        val changed = dark != previous
        previous = dark
        sweeping = false
        if (enabled && changed) {
            travel.snapTo(0f)
            sweeping = true
            try {
                travel.animateTo(1f, tween(480, easing = CubicBezierEasing(.22f, .46f, .24f, 1f)))
            } finally {
                sweeping = false
            }
        }
    }
    if (!sweeping || !enabled) return this
    val surface = rememberGraphicsLayer()
    return drawWithCache {
        val band = min(size.width * .088f, 32.dp.toPx()).coerceAtLeast(1f)
        val glaze = Brush.horizontalGradient(
            0f to tint.copy(alpha = 0f), .36f to tint.copy(alpha = .23f),
            .485f to Color.White.copy(alpha = .48f), .5f to Color.White.copy(alpha = .84f),
            .575f to Color.White.copy(alpha = .24f), 1f to tint.copy(alpha = 0f),
            startX = -band, endX = band,
        )
        onDrawWithContent {
            val t = travel.value
            val x = (size.width + 2 * band) * (if (dark) 1f - t else t) - band
            surface.record { this@onDrawWithContent.drawContent() }
            drawLayer(surface)
            val width = band * sin(Math.PI * t).toFloat().coerceAtLeast(0f)
            if (width > 1f) {
                clipRect(left = x - width * .28f, right = x + width * .28f) {
                    scale(-1f, 1f, Offset(x, 0f)) { drawLayer(surface) }
                }
                translate(x, 0f) {
                    drawRect(glaze, Offset(-band, 0f), Size(band * 2f, size.height), alpha = width / band)
                }
            }
        }
    }
}
