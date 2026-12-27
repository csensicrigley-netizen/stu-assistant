package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import kotlinx.coroutines.delay

private data class IslandEvent(val title: String, val icon: String)
private data class AppearanceChoice(val palette: String, val theme: String, val style: String)

/** Transform the existing appearance caption in its own slot, never over a touch target. */
@Composable
internal fun StatusIsland(s: NativeState, modifier: Modifier = Modifier, caption: @Composable () -> Unit) {
    val reduced = LocalLiquidGlassReducedMotion.current || !LocalNativeRichMotion.current
    val active = LocalNativePageActive.current
    val style = remember(s.palette, s.theme, s.style) { AppearanceChoice(s.palette, s.theme, s.style) }
    var previous by remember { mutableStateOf(style) }
    var event by remember { mutableStateOf<IslandEvent?>(null) }
    val p = remember { Animatable(0f) }
    LaunchedEffect(style, active, reduced) {
        val before = previous
        previous = style
        val next = when {
            !active -> null
            before.theme != s.theme -> IslandEvent(
                when (s.theme) { "light" -> "浅色模式"; "dark" -> "深色模式"; else -> "跟随系统" }, "palette")
            before.palette != s.palette -> IslandEvent(
                NATIVE_PALETTES.firstOrNull { it.key == s.palette }?.label ?: "校园色", "palette")
            before.style != s.style -> IslandEvent(
                if (s.style == "modern") "简约界面" else "液态玻璃", "palette")
            else -> null
        }
        if (next == null) {
            event = null
            p.snapTo(0f)
            return@LaunchedEffect
        }
        event = next
        if (reduced) p.snapTo(1f) else {
            if (p.value > .8f) p.animateTo(.80f, tween(70))
            p.animateTo(1f, spring(.67f, 450f, .002f))
        }
        delay(1050)
        if (!reduced) p.animateTo(0f, tween(210, easing = CubicBezierEasing(.38f, 0f, .59f, 1f)))
        event = null
        p.snapTo(0f)
    }
    val slotHeight = maxOf(40.dp, (21f * LocalDensity.current.fontScale + 15f).dp)
    Box(modifier.heightIn(min = slotHeight), contentAlignment = Alignment.CenterEnd) {
        Box(if (event == null) Modifier else Modifier.clearAndSetSemantics {}.graphicsLayer {
            alpha = (1f - p.value * 4f).coerceIn(0f, 1f)
        }) { caption() }
        event?.let { item -> IslandSurface(item, p) }
    }
}

@Composable
private fun IslandSurface(item: IslandEvent, p: Animatable<Float, androidx.compose.animation.core.AnimationVector1D>) {
    val color = LocalNativeColors.current.brand
    val light = lerp(color, Color.White, .68f)
    Box(Modifier.padding(horizontal = 3.dp)
        .widthIn(max = 310.dp)
        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
        .drawWithCache {
            val ink = Brush.verticalGradient(listOf(lerp(Color(0xFF172131), color, .18f), Color(0xFF0A101B)))
            val specular = Brush.horizontalGradient(listOf(light.copy(alpha = 0f), light, light.copy(alpha = 0f)))
            onDrawBehind {
                val amount = p.value.coerceIn(0f, 1.065f)
                if (amount > 0f) {
                    val w = minOf(size.width, 33.dp.toPx())
                    val span = Size(w + (size.width - w) * amount,
                        size.height * (.38f + .62f * amount.coerceAtMost(1f)))
                    val origin = Offset((size.width - span.width) / 2, 0f)
                    val radius = CornerRadius(span.height / 2)
                    val alpha = (amount * 4f).coerceAtMost(1f)
                    drawRoundRect(Color.Black.copy(alpha = .105f * alpha), origin + Offset(0f, 3.dp.toPx()), span, radius)
                    drawRoundRect(ink, origin, span, radius, alpha = alpha)
                    drawLine(specular, origin + Offset(radius.x, 0f),
                        origin + Offset(span.width - radius.x, 0f), 1.dp.toPx(), alpha = alpha)
                }
            }
        }, contentAlignment = Alignment.Center,
    ) {
        Row(Modifier.heightIn(min = 40.dp).padding(horizontal = 14.dp, vertical = 7.dp)
            .graphicsLayer {
                alpha = ((p.value - .69f) / .26f).coerceIn(0f, 1f)
                translationY = (1f - p.value) * -size.height * .36f
            },
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            NativeIcon(item.icon, light, size = 16.dp, strokeWidth = 2.3f)
            NText(item.title, 14, bold = true, color = Color.White, maxLines = 1)
        }
    }
}
