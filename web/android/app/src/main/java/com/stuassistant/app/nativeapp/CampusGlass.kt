package com.stuassistant.app.nativeapp

import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.min

/** Light strikes from the upper left. The outer clip supplies the exact continuous corner.
 * Keep the centre translucent and low contrast: the foreground is usually timetable text.
 * All brushes and the actual contour are cached per size. No backdrop copy per list item. */
internal fun Modifier.campusGlassFinish(
    shape: Shape,
    surface: Color,
    brand: Color,
    dark: Float,
    elevated: Boolean,
    tinted: Boolean,
    edgeOnly: Boolean = false,
): Modifier = drawWithCache {
    val d = dark.coerceIn(0f, 1f)
    fun mix(day: Float, night: Float) = day + (night - day) * d
    val w = size.width.coerceAtLeast(1f)
    val h = size.height.coerceAtLeast(1f)
    val outline = shape.createOutline(size, layoutDirection, this)
    val light = lerp(Color.White, lerp(brand, Color(0xFFD8E4FF), .73f), d)
    val shade = lerp(Color(0xFF25416B), Color(0xFF030715), d)
    val bounce = lerp(brand, light, .62f)
    val upper = min(h * .44f, 72.dp.toPx()) / h
    val lower = min(h * .36f, 46.dp.toPx()) / h
    val rimDepth = min(.40f, 22.dp.toPx() / h)

    // Tint is already a semantic colour (for example, success or a course). Do not recolour it.
    val paper = if (tinted) surface else lerp(surface, lerp(Color(0xFFFFFBF3), Color(0xFF172151), d), mix(.24f, .12f))
    val opacity = if (tinted) mix(.84f, .78f) else if (elevated) mix(.76f, .72f) else mix(.68f, .62f)
    val fill = if (edgeOnly) null else Brush.verticalGradient(
        0f to lerp(paper, light, mix(.52f, .058f)).copy(alpha = opacity + .08f),
        upper to paper.copy(alpha = opacity),
        1f - lower to paper.copy(alpha = opacity - .035f),
        1f to lerp(paper, shade, mix(.042f, .17f)).copy(alpha = opacity + .04f),
        endY = h,
    )
    val glow = if (!elevated) null else Brush.radialGradient(
        colors = listOf(light.copy(alpha = mix(if (edgeOnly) .19f else .38f, .05f)), light.copy(alpha = 0f)),
        center = Offset(w * .14f, -h * .035f),
        radius = min(w * .78f, 218.dp.toPx()).coerceAtLeast(1f),
    )
    val side = lerp(shade, light, d).copy(alpha = mix(.072f, .105f))
    val rim = Brush.verticalGradient(
        0f to light.copy(alpha = mix(.98f, .24f)),
        rimDepth to side,
        (1f - rimDepth) to side,
        1f to lerp(shade, bounce, d).copy(alpha = mix(.16f, .19f)),
        endY = h,
    )
    val reflection = if (!elevated) null else Brush.linearGradient(
        0f to light.copy(alpha = mix(.77f, .14f)),
        .33f to light.copy(alpha = 0f),
        .69f to bounce.copy(alpha = 0f),
        1f to bounce.copy(alpha = mix(.30f, .085f)),
        start = Offset.Zero,
        end = Offset(w, min(h, w * .85f)),
    )
    // Only the inner half of each stroke survives clipping.
    val bevel = Stroke(min(6.dp.toPx(), min(w, h) * .15f))
    val hairline = Stroke(1.65.dp.toPx().coerceAtLeast(2f))
    onDrawWithContent {
        if (fill != null) drawRect(fill)
        if (glow != null) drawRect(glow)
        drawContent()
        // An illustration runs all the way to the edge of the cover card.
        if (reflection != null) drawOutline(outline, brush = reflection, style = bevel)
        drawOutline(outline, brush = rim, style = hairline)
    }
}

/** The same interaction source drives the haptic, displacement and reflected light.
 * A held press is static. Reading position and intensity here leaves layout alone. */
internal fun Modifier.campusPressLight(
    origin: State<Offset>,
    intensity: State<Float>,
    ink: Color,
    brand: Color,
    dark: Float,
    glass: Boolean,
): Modifier = drawWithCache {
    val tint = lerp(brand, Color(0xFFCFDEFF), dark.coerceIn(0f, 1f) * .68f)
    val radius = (size.maxDimension * .64f).coerceIn(58.dp.toPx(), 158.dp.toPx())
    val brush = if (glass) Brush.radialGradient(
        colors = listOf(tint.copy(alpha = .13f), tint.copy(alpha = .064f), tint.copy(alpha = 0f)),
        center = Offset.Zero,
        radius = radius,
    ) else null
    onDrawWithContent {
        drawContent()
        val strength = intensity.value.coerceIn(0f, 1f)
        if (strength > .001f) {
            drawRect(ink, alpha = strength * if (glass) .017f else .055f)
            if (brush != null) {
                val pos = origin.value
                val at = if (pos.isSpecified) pos else center
                translate(at.x, at.y) {
                    drawCircle(brush, radius, Offset.Zero, alpha = strength)
                }
            }
        }
    }
}
