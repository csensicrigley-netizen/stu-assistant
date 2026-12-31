package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassDarkTheme
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import com.stuassistant.app.glass.liquidGlassThemeProgress
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** A small pair of glass drops meets, shares a meniscus, then settles into a single bead. */
@Composable
internal fun EntryFusion(modifier: Modifier = Modifier) {
    val accent = LocalNativeColors.current.brand
    val second = currentNativeSemanticTones().leaf
    val still = LocalLiquidGlassReducedMotion.current || !LocalNativeRichMotion.current
    val phase = remember { Animatable(if (still) 1f else 0f) }
    val bridge = remember { Path() }
    LaunchedEffect(still) {
        if (still) phase.snapTo(1f)
        else phase.animateTo(1f, tween(780, easing = LinearEasing))
    }
    Canvas(modifier.size(66.dp, 38.dp)) {
        val t = phase.value
        val meet = smoothstepScalar(.03f, .78f, t)
        val settle = sin(PI.toFloat() * smoothstepScalar(.58f, 1f, t))
        val r = size.height * (.27f + .064f * meet)
        val d = size.width * .315f * (1f - meet)
        val a = center - Offset(d, 0f)
        val b = center + Offset(d, 0f)
        val tint = lerp(accent, second, .42f * meet)
        val paint = Brush.linearGradient(
            listOf(lerp(tint, Color.White, .33f), accent, lerp(second, accent, .23f)),
            a - Offset(r, r), b + Offset(r, r),
        )
        val neck = smoothstepScalar(.14f, .58f, meet)
        if (neck > 0f && d > r * .45f) {
            val h = r * neck * .93f
            val pinch = h * (.18f + .67f * neck)
            bridge.reset()
            bridge.moveTo(a.x, a.y - h)
            bridge.cubicTo(a.x + d, a.y - pinch, b.x - d, b.y - pinch, b.x, b.y - h)
            bridge.lineTo(b.x, b.y + h)
            bridge.cubicTo(b.x - d, b.y + pinch, a.x + d, a.y + pinch, a.x, a.y + h)
            bridge.close()
            drawPath(bridge, paint)
        }
        drawCircle(paint, r * (1f + .06f * settle), a)
        if (d > .01f) drawCircle(paint, r * (1f + .06f * settle), b)
        drawCircle(Color.White.copy(.78f), r * .19f, a - Offset(r * .30f, r * .39f))
        drawCircle(Color.White.copy(.55f * (1f - meet)), r * .14f, b - Offset(r * .30f, r * .39f))
    }
}

/** Logo particles use the existing iris clock; no second frame loop or bitmap readback. */
@Composable
internal fun EntryDust(phase: () -> Float, dark: Boolean, opacity: () -> Float) {
    Canvas(Modifier.size(244.dp)) {
        val progress = phase()
        if (progress <= 0f || progress >= 1f) return@Canvas
        val intensity = .56f * opacity()
        val ink = if (dark) Color(0xFFE8F0FF) else Color(0xFF384F6E)
        repeat(30) { i ->
            val u = ((progress - (i % 6) * .036f) / .82f).coerceIn(0f, 1f)
            val angle = i * 2.399963f
            val span = size.minDimension * (.10f + .021f * (i % 5) + (.13f + (i % 4) * .033f) * (2f - u) * u)
            val p = center + Offset(cos(angle + .26f * u) * span, sin(angle + .26f * u) * span - u * 13.dp.toPx())
            val fade = sin(PI.toFloat() * u).coerceIn(0f, 1f)
            drawCircle(ink.copy(alpha = intensity * fade), (.85f + .51f * (i % 4)).dp.toPx() * (1f - u * .75f), p)
        }
    }
}

@Composable
internal fun EntryWelcomeArt(expanded: Boolean = false) {
    val colors = LocalNativeColors.current
    val dark = LocalLiquidGlassDarkTheme.current == true
    val phase = remember { campusLightPhase(AcademicClock.moment().minutes) }
    val shape = RoundedRectangle(30.dp)
    val night = liquidGlassThemeProgress()
    val cover = if (isModernStyle(LocalNativeStyle.current)) {
        Modifier.background(Brush.linearGradient(listOf(colors.surface.copy(.86f), lerp(colors.surface, colors.brand, .15f))))
    } else {
        Modifier.campusSky(colors.surface, colors.brand, phase, night)
            .campusGlassFinish(shape, colors.surface, colors.brand, night, elevated = true, tinted = true, edgeOnly = true)
    }
    BoxWithConstraints(Modifier.fillMaxWidth().clip(shape).then(cover)) {
        val typeWidth = (maxWidth.value - 38f) / LocalDensity.current.fontScale
        val stacked = typeWidth < 290f
        val narrow = typeWidth < 170f
        val artHeight = if (expanded) 169.dp else if (stacked) 116.dp else 138.dp
        CampusTide(Modifier.fillMaxWidth().height(artHeight).align(Alignment.BottomEnd), colors.brand, dark, phase)
        Column(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 18.dp, top = 18.dp,
                bottom = if (expanded) 128.dp else if (stacked) 92.dp else 57.dp),
            verticalArrangement = Arrangement.spacedBy(19.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                NativeLogo(34)
                NText("STU 事项助手", if (narrow) 14 else 16, bold = true)
            }
            NTitle(
                if (narrow) "下一节，\n去哪上课？" else "下一节课在哪？\n作业几点截止？",
                if (stacked) 23 else if (expanded) 29 else 26,
                maxLines = Int.MAX_VALUE,
            )
        }
    }
}

@Composable
internal fun EntryRoute(label: String, icon: String, onClick: () -> Unit) {
    val c = LocalNativeColors.current
    Row(
        Modifier.fillMaxWidth()
            .nativeCardAction(onClick, haptic = NativeButtonHaptic.Navigation, shape = RoundedRectangle(16.dp))
            .heightIn(min = 54.dp).padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NIconBadge(icon, sizeDp = 32, iconDp = 17)
        NText(label, 15, bold = true, modifier = Modifier.weight(1f))
        NativeIcon("chevron-right", c.muted, size = 17.dp)
    }
}

@Composable
internal fun EntryAction(label: String, primary: Boolean = false, onClick: () -> Unit) {
    val c = LocalNativeColors.current
    val shape = RoundedRectangle(24.dp)
    val finish = if (primary && !isModernStyle(LocalNativeStyle.current)) {
        Modifier.clip(shape).campusGlassFinish(shape, c.brand, c.onBrand, liquidGlassThemeProgress(),
            elevated = true, tinted = true, edgeOnly = true)
    } else Modifier
    Box(
        Modifier.fillMaxWidth()
            .nativeCardAction(onClick, haptic = NativeButtonHaptic.Navigation, shape = shape)
            .then(if (primary) Modifier.lightTrace(label, shape) else Modifier)
            .background(if (primary) c.brand else Color.Transparent, shape)
            .then(finish)
            .heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        NText(label, 16, bold = true, color = if (primary) c.onBrand else c.brand, align = TextAlign.Center)
    }
}
